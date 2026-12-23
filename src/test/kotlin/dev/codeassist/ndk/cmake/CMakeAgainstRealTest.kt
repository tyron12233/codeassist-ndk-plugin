package dev.codeassist.ndk.cmake

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.DynamicTest
import org.junit.jupiter.api.TestFactory
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.io.path.readText

/**
 * The reader against CMake itself: both read the same project, and have to agree on what is compiled with what and
 * linked to what. Runs when `ANDROID_NDK_HOME` names an NDK and `CMAKE_EXE` a CMake; `CMAKE_PROJECTS` adds
 * real libraries as `target=folder`, separated by `:`.
 */
class CMakeAgainstRealTest {

    @TempDir
    lateinit var dir: Path

    @TestFactory
    fun `both read the same build`(): List<DynamicTest> {
        val ndk = System.getenv("ANDROID_NDK_HOME")?.let { Paths.get(it) }
        val cmake = System.getenv("CMAKE_EXE")
        assumeTrue(ndk != null && cmake != null)
        val fixtures = (CMakeFixtures.ALL + dev.codeassist.ndk.GENERATED.mapValues { (_, make) ->
            make().files.filterKeys { "/cpp/" in it }.mapKeys { it.key.substringAfter("/cpp/") }
        }).map { (name, files) -> name to CMakeFixtures.write(Files.createDirectories(dir.resolve(name)), files) }
        val real = System.getenv("CMAKE_PROJECTS").orEmpty().split(':').filter { it.isNotEmpty() }.map { entry ->
            // `target=folder`: a library somebody else wrote, used the way an app uses one.
            val (target, folder) = entry.split('=')
            val name = target.replace(':', '_')
            name to CMakeFixtures.write(Files.createDirectories(dir.resolve(name)), mapOf("app.cpp" to "int f();", "CMakeLists.txt" to """
                cmake_minimum_required(VERSION 3.22)
                project(app C CXX)
                add_subdirectory(dependency)
                add_library(app SHARED app.cpp)
                target_link_libraries(app PRIVATE $target)
            """)).also { Paths.get(folder).toFile().copyRecursively(it.resolve("dependency").toFile()) }
        }
        return (fixtures + real).map { (name, root) -> DynamicTest.dynamicTest(name) { compare(name, root.toRealPath(), ndk!!, cmake!!) } }
    }

    private class Seen(val definitions: Set<String>, val includes: List<String>, val std: String?, val options: Set<String>)

    private fun compare(name: String, root: Path, ndk: Path, cmake: String) {
        val theirs = Files.createDirectories(dir.resolve("$name-cmake")).toRealPath()
        val ours = Files.createDirectories(dir.resolve("$name-ours")).toRealPath()
        val arguments = System.getenv("CMAKE_ARGS_${name.uppercase().replace('-', '_')}").orEmpty().split(' ').filter { it.isNotEmpty() }
        val p = ProcessBuilder(
            listOf(cmake, "-G", "Unix Makefiles", "-S", "$root", "-B", "$theirs", "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake",
                "-DANDROID_ABI=arm64-v8a", "-DANDROID_PLATFORM=android-26", "-DCMAKE_BUILD_TYPE=Release", "-DBUILD_TESTING=OFF", "-DCMAKE_EXPORT_COMPILE_COMMANDS=ON") + arguments,
        ).redirectErrorStream(true).start()
        val output = p.inputStream.readBytes().decodeToString()
        assertEquals(0, p.waitFor(), output)

        val settings = CMakeSettings(
            script = root.resolve("CMakeLists.txt"), binaryDir = ours, abi = "arm64-v8a", is64Bit = true, processor = "aarch64", apiLevel = 26,
            stl = "c++_static", atomic = true, glueDir = ndk.resolve("sources/android/native_app_glue"),
            sysroot = Files.list(ndk.resolve("toolchains/llvm/prebuilt")).use { it.findFirst().get() }.resolve("sysroot"),
            compiler = { q ->
                val f = Files.write(dir.resolve("probe." + if (q.cpp) "cpp" else "c"), q.source.toByteArray())
                val bin = Files.list(ndk.resolve("toolchains/llvm/prebuilt")).use { it.findFirst().get() }.resolve("bin")
                ProcessBuilder(listOf("$bin/clang" + if (q.cpp) "++" else "", "--target=aarch64-linux-android26") + q.flags + (if (q.link == null) listOf("-c") else emptyList()) + "$f" + q.link.orEmpty() + listOf("-o", "$dir/probe.out"))
                    .redirectErrorStream(true).start().let { p -> p.inputStream.readBytes(); p.waitFor() == 0 }
            },
            definitions = arguments.associate { it.removePrefix("-D").substringBefore('=').substringBefore(':') to it.substringAfter('=') },
        )
        val plan = CMakeProject.read(settings)
        fun String.neutral() = (if (startsWith("/")) Paths.get(this).normalize().toString() else this).replace("$ours", "BIN").replace("$theirs", "BIN").replace("$ndk/sources/android/native_app_glue", "GLUE")

        // target -> source -> flags. Targets CMake would also build but nothing here needs are left out.
        val expected = compileCommands(theirs).mapKeys { it.key.neutral() }
        val actual = plan.outputs.flatMap { o -> o.units.map { "${o.name} ${it.source}".neutral() to seen(it.flags) } }.toMap()
        val wanted = expected.filterKeys { k -> plan.outputs.any { it.name == k.substringBefore(' ') } }
        assertEquals(wanted.keys.toSortedSet(), actual.keys.toSortedSet(), "sources")
        for ((k, e) in wanted) {
            val a = actual.getValue(k)
            assertEquals(e.definitions.map { it.neutral() }.toSortedSet(), a.definitions.map { it.neutral() }.toSortedSet(), "definitions of $k")
            assertEquals(e.includes.map { it.neutral() }, a.includes.map { it.neutral() }, "include folders of $k")
            assertEquals(e.std, a.std, "standard of $k")
            assertEquals(e.options.toSortedSet(), a.options.toSortedSet(), "options of $k")
        }

        // What each program and library is linked from.
        val links = linkLines(theirs)
        val linked = plan.outputs.filter { it.kind != CMakeOutputKind.OBJECTS }
        assertEquals(links.keys.toSortedSet(), linked.map { it.name }.toSortedSet(), "linked targets")
        val objects = plan.outputs.associateBy { it.name }
        for (o in linked) {
            val mine = o.links.mapNotNull { l ->
                when (l) {
                    is CMakeLink.Objects -> l.name.takeIf { !(l.whole && objects.getValue(it).let { x -> isObjectLibrary(theirs, x.name) }) }?.let { "lib:" + objects.getValue(it).fileName }
                    is CMakeLink.Shared -> "lib:" + objects.getValue(l.name).fileName.removePrefix("lib").removeSuffix(".so")
                    is CMakeLink.Prebuilt -> "file:" + l.path.fileName
                    is CMakeLink.Argument -> l.text
                }
            }.toSortedSet()
            assertEquals(links.getValue(o.name), mine, "libraries of ${o.name}")
            // CMake puts the compile flags on the link line as well, where they say nothing.
            val compile = o.units.flatMap { it.flags }.toSet()
            assertEquals(linkOptions(theirs, o.name).map { it.neutral() }.filter { it !in compile }.toSortedSet(), o.linkFlags.map { it.neutral() }.filter { it !in compile }.toSortedSet(), "link options of ${o.name}")
        }
        // Generated headers.
        Files.walk(ours).use { w -> w.filter { Files.isRegularFile(it) && it.fileName.toString().substringAfterLast('.') in setOf("h", "hpp", "cpp", "c") }.toList() }.forEach {
            val expected = theirs.resolve(ours.relativize(it)).readText().neutral().lines()
            val read = it.readText().neutral().lines()
            assertEquals(expected.zip(read).filter { (a, b) -> a != b }.take(5).map { p -> p.first }, expected.zip(read).filter { (a, b) -> a != b }.take(5).map { p -> p.second }, "$it")
            assertEquals(expected.size, read.size, "$it")
        }
        println("$name: ${wanted.size} sources, ${linked.size} linked")
    }

    private fun isObjectLibrary(build: Path, name: String) =
        Files.walk(build).use { w -> w.noneMatch { it.fileName.toString() == "link.txt" && it.parent.fileName.toString() == "$name.dir" } }

    private fun seen(flags: List<String>): Seen {
        val definitions = LinkedHashSet<String>(); val includes = ArrayList<String>(); var std: String? = null; val options = LinkedHashSet<String>()
        var i = 0
        while (i < flags.size) {
            val f = flags[i++]
            when {
                f.startsWith("-D") -> definitions += f.substring(2)
                f == "-isystem" -> includes += "system " + flags[i++]
                f.startsWith("-I") -> includes += f.substring(2)
                f.startsWith("-std=") -> std = f
                f in TOOLCHAIN || f.startsWith("--target") || f.startsWith("--sysroot") -> {}
                f == "-O2" || f == "-O3" -> {} // Release here is the module's own optimization level.
                else -> options += f
            }
        }
        definitions -= setOf("ANDROID", "_FORTIFY_SOURCE=2")
        // Folders the script names are ordinary to clang whichever way round -I and -isystem stand.
        return Seen(definitions, includes.filter { !it.startsWith("system ") } + includes.filter { it.startsWith("system ") }, std, options)
    }

    private fun compileCommands(build: Path): Map<String, Seen> {
        val json = build.resolve("compile_commands.json").takeIf { Files.exists(it) }?.readText().orEmpty()
        return Regex("\"command\": \"((?:[^\"\\\\]|\\\\.)*)\",\\s*\"file\": \"([^\"]*)\"").findAll(json).associate { m ->
            val words = CMakeProject.words(m.groupValues[1].replace("\\\"", "\"").replace("\\\\", "\\"))
            val o = words.indexOf("-o")
            val target = words[o + 1].substringAfter("CMakeFiles/").substringBefore(".dir/")
            "$target ${m.groupValues[2]}" to seen(words.subList(1, o))
        }
    }

    private fun linkOptions(build: Path, target: String): List<String> {
        val file = Files.walk(build).use { w -> w.filter { it.fileName.toString() == "link.txt" && it.parent.fileName.toString() == "$target.dir" }.toList() }.single()
        val words = CMakeProject.words(file.readText().lines().first())
        return words.subList(1, words.indexOf("-o")).filter { it !in LINKING && !it.endsWith(".o") && it !in TOOLCHAIN && !it.startsWith("--target") && !it.startsWith("--sysroot") && !it.startsWith("-Wl,-soname") && it !in setOf("-O3", "-DNDEBUG") }
    }

    private fun linkLines(build: Path): Map<String, java.util.SortedSet<String>> =
        Files.walk(build).use { w -> w.filter { it.fileName.toString() == "link.txt" && "CMakeTmp" !in it.toString() }.toList() }
            .filter { "-o" in it.readText().split(' ') }
            .associate { f ->
                val words = CMakeProject.words(f.readText().lines().first())
                val out = words.indexOf("-o") + 1
                f.parent.fileName.toString().removeSuffix(".dir") to words.drop(out + 1)
                    .filter { !it.endsWith(".o") && !it.startsWith("-Wl,-rpath") }
                    .map { v ->
                        if (v.startsWith("-") ) v
                        // The same system library, which CMake's find_library answers with a path.
                        else if ("/sysroot/" in v) "-l" + v.substringAfterLast("/lib").substringBeforeLast('.')
                        else if (v.startsWith("/") && !v.startsWith("$build")) "file:" + v.substringAfterLast('/')
                        else "lib:" + v.substringAfterLast('/').removePrefix("lib").substringBeforeLast('.')
                    }.toSortedSet()
            }

    private companion object {
        /** Link options the toolchain file adds, and those every link here has. */
        val LINKING = setOf(
            "-Wl,--build-id=sha1", "-Wl,--no-rosegment", "-Wl,--no-undefined-version", "-Wl,--fatal-warnings", "-Wl,--no-undefined",
            "-Qunused-arguments", "-shared", "-static-libstdc++",
        )

        /** What the NDK's toolchain file adds by itself, and what the plan always has. */
        val TOOLCHAIN = setOf(
            "-g", "-DANDROID", "-fdata-sections", "-ffunction-sections", "-funwind-tables", "-fstack-protector-strong", "-no-canonical-prefixes",
            "-D_FORTIFY_SOURCE=2", "-Wformat", "-Werror=format-security", "-fPIC", "-fPIE", "-fno-limit-debug-info",
        )
    }
}
