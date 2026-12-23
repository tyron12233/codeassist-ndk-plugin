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

    private var moduleName = "app"
    private val moduleDir get() = dir.resolve(moduleName)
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

    private fun run(facet: NdkFacet = NdkFacet(), ctx: Ctx = Ctx(), toolchain: Boolean = true, program: Boolean = false): TaskResult {
        val root = fake<VirtualFile> { name, _ -> if (name == "getPath") moduleDir.toString() else null }
        val module = fake<Module> { name, _ -> when (name) { "getName" -> "app"; "getDir" -> root; else -> null } }
        val log = Log.logger("test")
        val tc = if (toolchain) NdkToolchain(registration, log, null) else null
        return runBlocking { NdkCompileTask(TaskName(":app:compileNative"), module, facet, build, libs, { tc }, log, if (program) build.resolve("bin") else null).execute(ctx) }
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

    @Test
    fun `include folders and linker flags and prebuilt libraries reach the compiler and the APK`() {
        src.resolve("a.cpp").writeText("int a;")
        for (abi in listOf("arm64-v8a", "x86_64")) {
            val d = Files.createDirectories(moduleDir.resolve("libs/$abi"))
            d.resolve("libpng.so").writeText("png $abi"); d.resolve("libz2.a").writeText("z2")
        }
        val map = moduleDir.resolve("exports.map").apply { writeText("{};") }
        val facet = NdkFacet(
            abis = listOf("arm64-v8a", "x86_64"), includeDirs = listOf("libs/include"),
            linkerFlags = listOf("-Wl,--version-script=exports.map"),
            prebuiltLibraries = listOf("libs/{abi}/libpng.so", "libs/{abi}/libz2.a"),
        )
        assertEquals(TaskResult.Success, run(facet))
        val lines = calls.readText().lines()
        assertTrue("-I$moduleDir/libs/include" in lines.first { it.startsWith("compile ") })
        val link = lines.first { it.startsWith("link ") }
        assertTrue("-Wl,--version-script=exports.map" in link)
        assertTrue("-L$moduleDir/libs/arm64-v8a -l:libpng.so $moduleDir/libs/arm64-v8a/libz2.a -llog" in link, link)
        assertEquals("png x86_64", library("x86_64", "libpng.so").readText())
        assertFalse(Files.exists(library("x86_64", "libz2.a")))

        fun links(): Int { Files.deleteIfExists(calls); assertEquals(TaskResult.Success, run(facet)); return if (Files.exists(calls)) calls.readText().lines().count { it.startsWith("link ") } else 0 }
        assertEquals(0, links(), "nothing changed")
        map.writeText("{ local: *; };")
        assertEquals(2, links(), "a version script is part of the link")
        moduleDir.resolve("libs/x86_64/libpng.so").writeText("png of another size")
        assertEquals(1, links(), "only the ABI whose library changed")
        assertEquals("png of another size", library("x86_64", "libpng.so").readText())

        Files.createDirectories(moduleDir.resolve("src/main/jniLibs/arm64-v8a")).resolve("libpng.so").writeText("the user's")
        run(facet)
        assertFalse(Files.exists(library("arm64-v8a", "libpng.so")), "already packaged from jniLibs")
        run(facet.copy(prebuiltLibraries = emptyList()))
        assertFalse(Files.exists(library("x86_64", "libpng.so")))
    }

    @Test
    fun `a prebuilt library missing for an ABI fails with its path`() {
        src.resolve("a.cpp").writeText("int a;")
        val ctx = Ctx()
        assertTrue(run(NdkFacet(prebuiltLibraries = listOf("libs/{abi}/libpng.so")), ctx) is TaskResult.Failed)
        assertTrue("libs/arm64-v8a/libpng.so" in ctx.reported.single().message)
    }

    /** Put a real clang in place of the script, or skip the test; answers its bin directory. */
    private fun realNdk(): Path {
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
        return ndk.resolve("bin")
    }

    @Test
    fun `a real linker records a prebuilt library by its name`() {
        val bin = realNdk()
        src.resolve("a.cpp").writeText("#include <png.h>\nint png(); int arc();\nextern \"C\" int a() { return png() + arc() + PNG; }\n")
        Files.createDirectories(moduleDir.resolve("libs/include")).resolve("png.h").writeText("#define PNG 1\n")
        val d = Files.createDirectories(moduleDir.resolve("libs/arm64-v8a"))
        fun sh(vararg c: String): String {
            val p = ProcessBuilder(*c).redirectErrorStream(true).start()
            return p.inputStream.readBytes().decodeToString().also { assertEquals(0, p.waitFor(), it) }
        }
        for (n in listOf("png", "arc")) d.resolve("$n.cpp").writeText("int $n() { return 1; }\n")
        val target = "--target=aarch64-linux-android26"
        sh("$bin/clang++", target, "-shared", "-fPIC", "$d/png.cpp", "-o", "$d/libpng.so")
        sh("$bin/clang++", target, "-c", "-fPIC", "$d/arc.cpp", "-o", "$d/arc.o")
        sh("$bin/llvm-ar", "rcs", "$d/libarc.a", "$d/arc.o")
        moduleDir.resolve("exports.map").writeText("{ global: a; local: *; };")
        val ctx = Ctx()
        val facet = NdkFacet(includeDirs = listOf("libs/include"), linkerFlags = listOf("-Wl,--version-script=exports.map"),
            prebuiltLibraries = listOf("libs/{abi}/libpng.so", "libs/{abi}/libarc.a"))
        assertEquals(TaskResult.Success, run(facet, ctx), ctx.log.joinToString("\n") + ctx.reported)
        val dynamic = sh("$bin/llvm-readelf", "-d", "--dyn-syms", library("arm64-v8a").toString())
        assertTrue("[libpng.so]" in dynamic, dynamic)
        assertFalse("_Z3arcv" in dynamic, "the version script hides everything but a")
    }

    @Test
    fun `deleting a folder leaves what its links point at`() {
        val kept = Files.createDirectories(dir.resolve("kept")).resolve("file").apply { writeText("x") }
        val doomed = Files.createDirectories(dir.resolve("doomed/sub"))
        Files.createSymbolicLink(doomed.resolve("link"), kept.parent)
        deleteTree(dir.resolve("doomed"))
        assertFalse(Files.exists(dir.resolve("doomed")))
        assertEquals("x", kept.readText())
    }

    private val cmake = NdkFacet(cmake = "src/main/cpp/CMakeLists.txt")

    private fun script(text: String) = src.resolve("CMakeLists.txt").writeText(text.trimIndent().replace('@', '$'))

    @Test
    fun `a CMake project compiles only what changed`() {
        for (n in listOf("a", "b", "util")) src.resolve("$n.cpp").writeText("int $n;")
        script("""
            file(GLOB APP ?.cpp)
            add_library(util STATIC util.cpp)
            target_compile_definitions(util PRIVATE LEVEL=1)
            add_library(app SHARED @{APP})
            target_link_libraries(app util log)
            add_executable(tool a.cpp missing.cpp)
        """)
        fun built(facet: NdkFacet = cmake): List<String> { Files.deleteIfExists(calls); val c = Ctx(); assertEquals(TaskResult.Success, run(facet, c), "${c.reported} ${c.log}"); return compiled() }
        assertEquals(listOf("a.cpp", "b.cpp", "util.cpp"), built(), "the program is not built, so its missing source does not matter")
        assertTrue(Files.exists(library("arm64-v8a", "libapp.so")))
        val link = calls.readText().lines().single { it.startsWith("link ") }
        assertTrue(Regex("-Wl,--start-lib [^ ]*util.cpp.o -Wl,--end-lib -llog").containsMatchIn(link), link)
        assertEquals(emptyList<String>(), built())
        assertFalse(Files.exists(calls), "nothing is linked again either")

        src.resolve("c.cpp").writeText("int c;")
        assertEquals(listOf("c.cpp"), built(), "a new file the pattern matches")
        src.resolve("CMakeLists.txt").let { it.writeText(it.readText().replace("LEVEL=1", "LEVEL=2")) }
        assertEquals(listOf("util.cpp"), built(), "only the target whose flags changed")
        assertTrue(calls.readText().lines().any { it.startsWith("link ") }, "and what it goes into is linked again")
        assertEquals(4, built(cmake.copy(compilerFlags = listOf("-Wall"))).size)
    }

    @Test
    fun `a CMake script that cannot be followed fails at its line`() {
        src.resolve("a.cpp").writeText("int a;")
        script("add_library(app SHARED a.cpp)\n\nadd_custom_command(OUTPUT x COMMAND y)")
        val ctx = Ctx()
        assertTrue(run(cmake, ctx) is TaskResult.Failed)
        val error = ctx.reported.single()
        assertEquals(src.resolve("CMakeLists.txt").toRealPath().toString() to 3, Paths.get(error.location!!.path).toRealPath().toString() to error.location!!.line)
        assertTrue("add_custom_command" in error.message, error.message)
    }

    @Test
    fun `Run links the program and the libraries it loads side by side`() {
        for (n in listOf("main", "core")) src.resolve("$n.cpp").writeText("int $n;")
        script("add_library(core SHARED core.cpp)\nadd_executable(tool main.cpp)\ntarget_link_libraries(tool core)")
        assertEquals(TaskResult.Success, run(cmake, program = true))
        assertTrue(Files.exists(build.resolve("bin/arm64-v8a/app")), "named after the module, which is what Run starts")
        assertTrue(Files.exists(build.resolve("bin/arm64-v8a/libcore.so")))
    }

    @Test
    fun `a real NDK builds a CMake project for every ABI`() {
        val bin = realNdk()
        for (d in listOf("core", "cfg")) Files.createDirectories(src.resolve(d))
        src.resolve("core/core.h").writeText("#pragma once\n#include <string>\nstd::string core();\n")
        src.resolve("core/core.cpp").writeText("#include \"core.h\"\n#include \"config.h\"\n#include \"inner.h\"\nstd::string core() { return VERSION + std::to_string(inner()); }\n")
        src.resolve("core/inner.h").writeText("#pragma once\nint inner();\n")
        src.resolve("core/inner.cpp").writeText("#include <zlib.h>\nint inner() { return (int) zlibCompileFlags(); }\n")
        src.resolve("core/plugin.cpp").writeText("extern \"C\" __attribute__((visibility(\"default\"))) int registered() { return 1; }\n")
        src.resolve("cfg/config.h.in").writeText("#define VERSION \"@@PROJECT_VERSION@@\"\n#cmakedefine HAVE_MMAP\n#cmakedefine HAVE_NOT_THERE\n#ifndef HAVE_MMAP\n#error mmap exists\n#endif\n#ifdef HAVE_NOT_THERE\n#error does not exist\n#endif\n")
        src.resolve("app.cpp").writeText("#include <core.h>\n#include <android/log.h>\nextern \"C\" int app() { return __android_log_print(4, \"x\", \"%s\", core().c_str()); }\n")
        script("""
            cmake_minimum_required(VERSION 3.22)
            project(real VERSION 2.5 LANGUAGES C CXX)
            set(CMAKE_CXX_STANDARD 20)
            include(CheckSymbolExists)
            check_symbol_exists(mmap sys/mman.h HAVE_MMAP)
            check_symbol_exists(no_such_call sys/mman.h HAVE_NOT_THERE)
            configure_file(cfg/config.h.in config.h)
            add_library(inner STATIC core/inner.cpp)
            target_link_libraries(inner PRIVATE z)
            add_library(core STATIC core/core.cpp)
            target_include_directories(core PUBLIC core PRIVATE @{CMAKE_CURRENT_BINARY_DIR})
            target_link_libraries(core PRIVATE inner)
            add_library(plugins STATIC core/plugin.cpp)
            add_library(app SHARED app.cpp)
            find_library(log-lib log)
            target_link_libraries(app core -Wl,--whole-archive plugins -Wl,--no-whole-archive @{log-lib})
        """.replace("@@", "%%")).also { src.resolve("cfg/config.h.in").let { f -> f.writeText(f.readText().replace("@@", "@")) } }
        val ctx = Ctx()
        assertEquals(TaskResult.Success, run(cmake.copy(abis = NdkAbi.names, minSdk = 24), ctx), ctx.log.joinToString("\n") + ctx.reported)
        for (abi in NdkAbi.names) {
            val p = ProcessBuilder("$bin/llvm-readelf", "-d", "--dyn-syms", library(abi, "libapp.so").toString()).start()
            val text = p.inputStream.readBytes().decodeToString()
            assertTrue(listOf(" app", " registered", "[libz.so]", "[liblog.so]", "soname: [libapp.so]").all { it in text }, "$abi\n$text")
        }
    }

    @Test
    fun `a real NDK links C that uses math and keeps a NativeActivity's entry point`() {
        val bin = realNdk()
        val glue = Files.createDirectories(dir.resolve("data/toolchain/native_app_glue"))
        val ndkGlue = Paths.get(System.getenv("ANDROID_NDK_HOME"), "sources/android/native_app_glue")
        for (f in listOf("android_native_app_glue.c", "android_native_app_glue.h")) Files.copy(ndkGlue.resolve(f), glue.resolve(f))
        src.resolve("m.c").writeText("#include <math.h>\nfloat f(float x) { return sinf(x); }\n")
        src.resolve("main.cpp").writeText("#include <android_native_app_glue.h>\nextern \"C\" void android_main(android_app*) {}\n")
        script("""
            cmake_minimum_required(VERSION 3.22)
            project(x C CXX)
            add_library(cmath SHARED m.c)
            add_library(native_app_glue STATIC @{ANDROID_NDK}/sources/android/native_app_glue/android_native_app_glue.c)
            add_library(game SHARED main.cpp)
            target_include_directories(game PRIVATE @{ANDROID_NDK}/sources/android/native_app_glue)
            set(CMAKE_SHARED_LINKER_FLAGS "@{CMAKE_SHARED_LINKER_FLAGS} -u ANativeActivity_onCreate")
            target_link_libraries(game native_app_glue android log)
        """)
        val ctx = Ctx()
        assertEquals(TaskResult.Success, run(cmake, ctx), ctx.log.joinToString("\n") + ctx.reported)
        val p = ProcessBuilder("$bin/llvm-readelf", "--dyn-syms", library("arm64-v8a", "libgame.so").toString()).start()
        val symbols = p.inputStream.readBytes().decodeToString()
        assertTrue(Regex("GLOBAL +DEFAULT +\\d+ ANativeActivity_onCreate").containsMatchIn(symbols), symbols)
        val before = Files.getLastModifiedTime(library("arm64-v8a", "libgame.so"))
        val again = Ctx()
        run(cmake, again)
        assertEquals(before, Files.getLastModifiedTime(library("arm64-v8a", "libgame.so")), again.log.joinToString("\n"))
    }

    @org.junit.jupiter.api.TestFactory
    fun `a real NDK builds what each template writes`(): List<org.junit.jupiter.api.DynamicTest> = GENERATED.map { (name, make) ->
        org.junit.jupiter.api.DynamicTest.dynamicTest(name) {
            // A folder of its own, and nothing deleted: the toolchain here is links into the installed NDK.
            if (moduleName == "app") {
                realNdk()
                val ndkGlue = Paths.get(System.getenv("ANDROID_NDK_HOME"), "sources/android/native_app_glue")
                val glue = Files.createDirectories(dir.resolve("data/toolchain/native_app_glue"))
                for (f in listOf("android_native_app_glue.c", "android_native_app_glue.h")) Files.copy(ndkGlue.resolve(f), glue.resolve(f))
            }
            val bin = Files.list(Paths.get(System.getenv("ANDROID_NDK_HOME"), "toolchains/llvm/prebuilt")).use { it.findFirst().get() }.resolve("bin")
            moduleName = name
            val made = make()
            for ((file, text) in made.files) if (file.startsWith("app/")) {
                Files.createDirectories(moduleDir.resolve(file.removePrefix("app/")).parent)
                moduleDir.resolve(file.removePrefix("app/")).writeText(text)
            }
            // A file added later is built without the script naming it, whatever its extension.
            moduleDir.resolve("src/main/cpp/more.c++").writeText("extern \"C\" int added_later() { return 1; }\n")
            val facet = NdkFacetCodec.decode(made.module().facets.getValue("ndk"))
            val program = "console" in name
            val ctx = Ctx()
            assertEquals(TaskResult.Success, run(facet, ctx, program = program), ctx.log.joinToString("\n") + ctx.reported)
            val built = if (program) build.resolve("bin/arm64-v8a/app") else library("arm64-v8a", "lib${facet.libraryName}.so")
            val symbols = ProcessBuilder("$bin/llvm-readelf", if (program) "--syms" else "--dyn-syms", built.toString())
                .start().inputStream.readBytes().decodeToString()
            if (!program) assertTrue(" added_later" in symbols, symbols)
            if ("activity" in name) assertTrue(Regex("GLOBAL +DEFAULT +\\d+ ANativeActivity_onCreate").containsMatchIn(symbols), symbols)
            if (program) assertEquals(TaskResult.Success, run(facet), "assembling a program module has nothing to package, and that is fine")
        }
    }

    @Test
    fun `the editor gives a file the flags its target has and a header those of its neighbour`() {
        src.resolve("a.cpp").writeText("int a;"); Files.createDirectories(src.resolve("lib")).resolve("b.cpp").writeText("int b;")
        script("add_library(b STATIC lib/b.cpp)\ntarget_compile_definitions(b PRIVATE IN_B)\nadd_library(a SHARED a.cpp)\ntarget_link_libraries(a b)")
        val tc = NdkToolchain(registration, Log.logger("test"), null)
        fun flags(name: String) = NdkFlags.editor(src.resolve(name), moduleDir, cmake, tc, cpp = true)
        assertTrue("-DIN_B" in flags("lib/b.cpp"))
        assertTrue("-DIN_B" in flags("lib/b.h"))
        assertFalse("-DIN_B" in flags("a.cpp"))
        val before = CMakeModules.stamp(moduleDir, cmake)
        assertEquals(before, CMakeModules.stamp(moduleDir, cmake))
        script("add_library(a SHARED a.cpp lib/b.cpp)\ntarget_compile_definitions(a PRIVATE NOW)")
        Files.setLastModifiedTime(src.resolve("CMakeLists.txt"), java.nio.file.attribute.FileTime.fromMillis(5000))
        assertFalse(before == CMakeModules.stamp(moduleDir, cmake), "what was cached under the old script is not used")
        assertTrue("-DNOW" in flags("a.cpp"))
        script("add_library(")
        assertTrue("-DNOW" in flags("a.cpp"), "a script being typed keeps the last plan that worked")
    }

    /** `CMAKE_PROJECTS=target=folder:...` builds real libraries into an app, as `CMakeAgainstRealTest` reads them. */
    @org.junit.jupiter.api.TestFactory
    fun `a real NDK builds real libraries`(): List<org.junit.jupiter.api.DynamicTest> =
        System.getenv("CMAKE_PROJECTS").orEmpty().split(':').filter { it.isNotEmpty() }.map { entry ->
            val (target, folder) = entry.split('=')
            org.junit.jupiter.api.DynamicTest.dynamicTest(target) {
                // A folder of its own, and nothing deleted: the toolchain here is links into the installed NDK.
                if (moduleName == "app") realNdk()
                moduleName = target
                Files.createDirectories(src)
                Paths.get(folder).toFile().copyRecursively(src.resolve("dependency").toFile())
                src.resolve("app.cpp").writeText("int app() { return 0; }")
                script("cmake_minimum_required(VERSION 3.22)\nproject(app C CXX)\nadd_subdirectory(dependency)\nadd_library(app SHARED app.cpp)\ntarget_link_libraries(app PRIVATE -Wl,--whole-archive $target -Wl,--no-whole-archive)")
                val ctx = Ctx()
                val started = System.nanoTime()
                assertEquals(TaskResult.Success, run(cmake, ctx), ctx.log.takeLast(30).joinToString("\n") + ctx.reported.filter { it.severity == BuildSeverity.ERROR }.take(5))
                println("$target: ${Files.size(library("arm64-v8a", "libapp.so"))} bytes in ${(System.nanoTime() - started) / 1_000_000} ms")
            }
        }

    /** The flags against a real clang: set `ANDROID_NDK_HOME` to an NDK r27 to run it. */
    @Test
    fun `a real NDK builds for an older Android and refuses what it lacks`() {
        realNdk()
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
