package dev.codeassist.ndk

import dev.ide.build.BuildDiagnostic
import dev.ide.build.BuildLogEntry
import dev.ide.build.BuildLogSink
import dev.ide.build.BuildSeverity
import dev.ide.build.DiagnosticSink
import dev.ide.build.TaskContext
import dev.ide.build.TaskName
import dev.ide.build.TaskResult
import dev.ide.model.Module
import dev.ide.platform.ProgressReporter
import dev.ide.platform.log.Log
import dev.ide.plugin.PluginRegistration
import dev.ide.vfs.VirtualFile
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.lang.reflect.Proxy
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Collections
import kotlin.io.path.readText
import kotlin.io.path.writeText

/** The build task end to end, with a shell script standing in for clang. */
class NdkCompileTaskTest {

    @TempDir
    lateinit var dir: Path

    private val moduleDir get() = dir.resolve("app")
    private val src get() = moduleDir.resolve("src/main/cpp")
    private val build get() = moduleDir.resolve("build")
    private val libs get() = build.resolve("lib")
    /** One line per compiler launch: `compile <source>` or `link`. */
    private val calls get() = dir.resolve("calls.txt")

    @BeforeEach
    fun toolchain() {
        assumeTrue(Files.isExecutable(Paths.get("/bin/sh")) && !Files.exists(Paths.get("/system/bin")))
        Files.createDirectories(src)
        val clang = dir.resolve("libllvmtools.so")
        clang.writeText(
            """
            #!/bin/sh
            shift
            [ "${'$'}1" = --version ] && { echo fake clang; exit 0; }
            all="${'$'}*"
            while [ ${'$'}# -gt 0 ]; do
              case "${'$'}1" in -c) in="${'$'}2";; -o) out="${'$'}2";; -MF) dep="${'$'}2";; esac
              shift
            done
            if [ -z "${'$'}in" ]; then echo "link ${'$'}all" >> "$calls"; echo so > "${'$'}out"; exit 0; fi
            echo "compile ${'$'}(basename "${'$'}in") ${'$'}all" >> "$calls"
            grep -q SLOW "${'$'}in" && exec sleep 20
            if grep -q BROKEN "${'$'}in"; then echo "${'$'}in:3:7: error: it is broken"; exit 1; fi
            echo o > "${'$'}out"; echo "${'$'}out: ${'$'}in" > "${'$'}dep"
            """.trimIndent()
        )
        clang.toFile().setExecutable(true)
        // As if already unpacked from this very driver.
        val root = Files.createDirectories(dir.resolve("data/toolchain"))
        root.resolve(".version").writeText("${NdkToolchain.LAYOUT_VERSION}-${Files.size(clang)}-${Files.getLastModifiedTime(clang).toMillis()}")
    }

    private val registration = fake<PluginRegistration> { name, args ->
        when (name) {
            // The scripted clang links by itself, so there any file does for the linker.
            "nativeLibrary" -> when (args[0]) {
                NdkToolchain.DRIVER_LIB -> dir.resolve("libllvmtools.so")
                NdkToolchain.LINKER_LIB -> dir.resolve("libld-gnu-lld.so")
                else -> null
            }
            "getDataDir" -> dir.resolve("data")
            else -> null
        }
    }

    private inline fun <reified T> fake(crossinline answer: (String, Array<Any?>) -> Any?): T =
        Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { _, m, args -> answer(m.name, args ?: emptyArray()) } as T

    private class Ctx(val cancelWhen: () -> Boolean = { false }) : TaskContext {
        val reported: MutableList<BuildDiagnostic> = Collections.synchronizedList(ArrayList())
        val log = ArrayList<String>()
        override val progress = object : ProgressReporter {
            override fun report(fraction: Double, message: String?) {}
            override fun checkCanceled() {}
            override val isCanceled = false
        }
        override fun checkCanceled() { if (cancelWhen()) throw InterruptedException("cancelled") }
        override fun logger(): (String) -> Unit = { log += it }
        override val diagnostics = object : DiagnosticSink { override fun report(diagnostic: BuildDiagnostic) { reported += diagnostic } }
    }

    private fun run(facet: NdkFacet = NdkFacet(), ctx: Ctx = Ctx(), toolchain: Boolean = true): TaskResult {
        val root = fake<VirtualFile> { name, _ -> if (name == "getPath") moduleDir.toString() else null }
        val module = fake<Module> { name, _ -> when (name) { "getName" -> "app"; "getDir" -> root; else -> null } }
        val log = Log.logger("test")
        val tc = if (toolchain) NdkToolchain(registration, log, null) else null
        return runBlocking { NdkCompileTask(TaskName(":app:compileNative"), module, facet, build, libs, { tc }, log).execute(ctx) }
    }

    private fun compiled(): List<String> =
        if (Files.exists(calls)) calls.readText().lines().filter { it.startsWith("compile ") }.map { it.split(' ')[1] }.sorted() else emptyList()

    private fun library(abi: String, name: String = "libnative-lib.so") = libs.resolve(abi).resolve(name)

    @Test
    fun `a failed first build keeps what it compiled`() {
        // Sorted, so the broken one is reached last however many run at once.
        for (n in listOf("a", "b", "c", "d", "e")) src.resolve("$n.cpp").writeText("int $n;")
        src.resolve("z.cpp").writeText("BROKEN")
        val ctx = Ctx()
        assertTrue(run(ctx = ctx) is TaskResult.Failed)
        val error = ctx.reported.single()
        assertEquals(BuildSeverity.ERROR, error.severity)
        assertEquals(listOf(src.resolve("z.cpp").toString(), 3, 7), error.location!!.let { listOf(it.path, it.line, it.column) })

        Files.delete(calls)
        src.resolve("z.cpp").writeText("int z;")
        assertEquals(TaskResult.Success, run())
        assertEquals(listOf("z.cpp"), compiled(), "only the file that failed is compiled again")
        assertTrue(Files.exists(library("arm64-v8a")))
    }

    @Test
    fun `changed flags compile everything again`() {
        src.resolve("a.cpp").writeText("int a;")
        run()
        Files.delete(calls)
        run()
        assertEquals(emptyList<String>(), compiled())
        run(NdkFacet(optimization = "-O0"))
        assertEquals(listOf("a.cpp"), compiled())
    }

    @Test
    fun `cancelling stops the compilers that are running`() {
        src.resolve("a.cpp").writeText("SLOW")
        val started = System.nanoTime()
        assertThrows(InterruptedException::class.java) { run(ctx = Ctx { compiled().isNotEmpty() }) }
        assertTrue((System.nanoTime() - started) / 1_000_000_000 < 10, "it did not wait for the compiler")
        assertFalse(Files.exists(library("arm64-v8a")))
    }

    @Test
    fun `libraries of a removed ABI or an old name are not left to be packaged`() {
        src.resolve("a.cpp").writeText("int a;")
        run(NdkFacet(abis = listOf("arm64-v8a", "x86_64"), libraryName = "old"))
        assertTrue(Files.exists(library("x86_64", "libold.so")))
        run(NdkFacet(abis = listOf("arm64-v8a"), libraryName = "new"))
        val left = Files.walk(libs).use { w -> w.filter { Files.isRegularFile(it) }.toList() }
        assertEquals(listOf(library("arm64-v8a", "libnew.so")), left)
        Files.delete(src.resolve("a.cpp"))
        run()
        assertFalse(Files.exists(library("arm64-v8a", "libnew.so")), "a module with no sources left packages nothing")
    }

    @Test
    fun `native code that cannot be compiled fails the build`() {
        assertEquals(TaskResult.Success, run(toolchain = false), "a module with no C or C++ yet needs no compiler")
        src.resolve("a.cpp").writeText("int a;")
        val ctx = Ctx()
        assertTrue(run(ctx = ctx, toolchain = false) is TaskResult.Failed)
        assertEquals(BuildSeverity.ERROR, ctx.reported.single().severity)
    }

    @Test
    fun `minSdk picks the target up to the level the toolchain has`() {
        src.resolve("a.cpp").writeText("int a;")
        fun targetFor(minSdk: Int): String {
            Files.deleteIfExists(calls)
            run(NdkFacet(minSdk = minSdk))
            return calls.readText().lines().first { it.startsWith("compile ") }.split(' ').last { it.startsWith("--target=") }
        }
        assertEquals("--target=aarch64-linux-android24", targetFor(24))
        assertEquals("--target=aarch64-linux-android21", targetFor(16))
        assertEquals("--target=aarch64-linux-android26", targetFor(33))
        run(NdkFacet(minSdk = 21))
        assertTrue("--hash-style=both" in calls.readText())
    }

    /** The flags against a real clang: set `ANDROID_NDK_HOME` to an NDK r27 to run it. */
    @Test
    fun `a real NDK builds for an older Android and refuses what it lacks`() {
        val prebuilt = System.getenv("ANDROID_NDK_HOME")?.let { Paths.get(it, "toolchains/llvm/prebuilt") }
        assumeTrue(prebuilt != null && Files.isDirectory(prebuilt))
        val ndk = Files.list(prebuilt!!).use { it.findFirst().get() }
        val clang = dir.resolve("libllvmtools.so")
        clang.writeText("#!/bin/sh\nshift\nexec '$ndk/bin/clang' \"${'$'}@\"\n")
        val lld = dir.resolve("libld-gnu-lld.so")
        lld.writeText("#!/bin/sh\nexec '$ndk/bin/ld.lld' \"${'$'}@\"\n")
        lld.toFile().setExecutable(true)
        val root = dir.resolve("data/toolchain")
        root.resolve(".version").writeText("${NdkToolchain.LAYOUT_VERSION}-${Files.size(clang)}-${Files.getLastModifiedTime(clang).toMillis()}")
        Files.createSymbolicLink(root.resolve("sysroot"), ndk.resolve("sysroot"))
        Files.createSymbolicLink(root.resolve("lib-clang"), ndk.resolve("lib/clang"))

        Files.createDirectories(moduleDir.resolve("src/main/include"))
        moduleDir.resolve("src/main/include/values.h").writeText("#pragma once\ninline int two() { return 2; }\n")
        src.resolve("a.cpp").writeText("#include <string>\n#include \"values.h\"\nint a() { return (int) std::string(\"x\").size() + two(); }\n")
        src.resolve("b.cpp").writeText("#include \"values.h\"\nint a();\nextern \"C\" int b() { return a() + two(); }\n")
        val facet = NdkFacet(minSdk = 21, abis = NdkAbi.names, compilerFlags = listOf("-I../include"))
        val ctx = Ctx()
        assertEquals(TaskResult.Success, run(facet, ctx), ctx.log.joinToString("\n") + ctx.reported)
        for (abi in NdkAbi.names) assertTrue(Files.size(library(abi)) > 0, abi)
        val deps = NativeIncremental.recordedDependencies(build)
        assertEquals(setOf("a.cpp", "b.cpp", "values.h"), deps.map { it.substringAfterLast('/') }.toSet())
        assertTrue(moduleDir.resolve("src/main/include/values.h").toString() in deps, deps.toString())

        moduleDir.resolve("src/main/include/values.h").writeText("#pragma once\n#include <android/sharedmem.h>\ninline int two() { return ASharedMemory_create(\"x\", 2); }\n")
        val broken = Ctx()
        assertTrue(run(facet.copy(abis = listOf("arm64-v8a")), broken) is TaskResult.Failed)
        val error = broken.reported.single { it.severity == BuildSeverity.ERROR }
        assertTrue("introduced in Android 26" in error.message, error.message)
        assertEquals(moduleDir.resolve("src/main/include/values.h").toString(), error.location!!.path)
        assertEquals(3, error.location!!.line)
        assertEquals(TaskResult.Success, run(facet.copy(abis = listOf("arm64-v8a"), minSdk = 26, linkLibraries = listOf("android"))))
    }

    @Test
    fun `as many compilers run as the cores and memory allow`() {
        assertEquals(4, ToolPool.workersFor(8, 6000))
        assertEquals(2, ToolPool.workersFor(8, 1300))
        assertEquals(1, ToolPool.workersFor(8, 200))
        assertEquals(1, ToolPool.workersFor(1, 6000))
        assertEquals(1, ToolPool.workersFor(8, null))
    }
}
