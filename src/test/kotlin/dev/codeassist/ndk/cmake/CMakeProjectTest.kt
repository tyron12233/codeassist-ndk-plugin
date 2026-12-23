package dev.codeassist.ndk.cmake

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** What scripts come to, with nothing but the reader; it runs on Android too, whose regular expressions differ. */
class CMakeProjectTest {

    @TempDir
    lateinit var dir: Path

    private val asked = ArrayList<CMakeQuestion>()

    private fun read(vararg files: Pair<String, String>, definitions: Map<String, String> = emptyMap(), programs: Boolean = true): CMakePlan {
        val root = Files.createDirectories(dir.resolve("src")).toRealPath()
        CMakeFixtures.write(root, files.associate { (n, t) -> n to t.replace('@', '$') })
        return CMakeProject.read(
            CMakeSettings(
                root.resolve("CMakeLists.txt"), Files.createDirectories(dir.resolve("bin")).toRealPath(), "arm64-v8a", true, "aarch64", 26, "c++_static",
                definitions, compiler = { asked += it; "fseeko" in it.source },
            ),
            programs,
        )
    }

    private fun CMakePlan.flags(target: String) = outputs.first { it.name == target }.units.first().flags

    /** Evaluate [script] and answer the variable R. */
    private fun value(script: String, definitions: Map<String, String> = emptyMap()): String =
        read("CMakeLists.txt" to "$script\nmessage(STATUS \"=@{R}\")", definitions = definitions).messages.last().removePrefix("=")

    @Test
    fun `every fixture is read`() {
        for ((name, files) in CMakeFixtures.ALL) {
            val root = CMakeFixtures.write(Files.createDirectories(dir.resolve(name)), files)
            val glue = Files.createDirectories(dir.resolve("glue"))
            Files.write(glue.resolve("android_native_app_glue.c"), "".toByteArray())
            val plan = CMakeProject.read(CMakeSettings(root.resolve("CMakeLists.txt"), Files.createDirectories(dir.resolve("$name-bin")), "arm64-v8a", true, "aarch64", 26, "c++_static", glueDir = glue))
            assertTrue(plan.libraries.isNotEmpty(), name)
            assertTrue(plan.outputs.all { o -> o.units.all { "-DNDEBUG" in it.flags } }, name)
        }
    }

    @Test
    fun `variables follow their scopes and the cache is shared`() {
        assertEquals("a;b;c", value("set(R a b)\nlist(APPEND R c)"))
        assertEquals("inner-outer", value("set(X outer)\nfunction(f)\nset(X inner)\nset(R \"@{X}\" PARENT_SCOPE)\nendfunction()\nf()\nstring(APPEND R -@{X})"))
        assertEquals("kept", value("function(f)\nset(R kept CACHE INTERNAL \"\")\nendfunction()\nf()"))
        assertEquals("OFF", value("option(R \"\" ON)", mapOf("R" to "OFF")))
        assertEquals("mine", value("cmake_minimum_required(VERSION 3.22)\nset(R mine)\noption(R \"\" ON)"))
        assertEquals("ON", value("cmake_minimum_required(VERSION 3.5)\nset(R mine)\noption(R \"\" ON)"))
    }

    @Test
    fun `conditions and loops and arithmetic`() {
        assertEquals("yes", value("if(NOT (A AND B) AND 3.10 VERSION_GREATER 3.9)\nset(R yes)\nelse()\nset(R no)\nendif()"))
        assertEquals("1;3", value("foreach(i RANGE 1 5)\nif(i EQUAL 2)\ncontinue()\nendif()\nif(i GREATER 3)\nbreak()\nendif()\nlist(APPEND R @{i})\nendforeach()"))
        assertEquals("14", value("math(EXPR R \"2 + 3 * (6 - 2)\")"))
        assertEquals("no", value("set(R no)\nset(V NOTFOUND)\nif(V)\nset(R yes)\nendif()"))
    }

    @Test
    fun `regular expressions mean what CMake means by them`() {
        assertEquals("1.2", value("string(REGEX REPLACE \"^v([0-9]+)\\\\.([0-9]+).*@\" \"\\\\1.\\\\2\" R \"v1.2-rc\")"))
        assertEquals("{x}", value("string(REGEX MATCH \"{[a-z]}\" R \"a{x}b\")"), "braces are only braces")
        assertEquals("a[b", value("string(REGEX MATCH \"[a[]+b\" R \"-a[b\")"), "and a bracket in a class is itself")
        assertEquals("arm64", value("if(ANDROID_ABI MATCHES \"^(arm64)-\")\nset(R @{CMAKE_MATCH_1})\nendif()"))
    }

    @Test
    fun `compiler checks ask the compiler`() {
        assertEquals("1/", value("include(CheckSymbolExists)\ncheck_symbol_exists(fseeko stdio.h A)\ncheck_symbol_exists(nope stdio.h B)\nset(R \"@{A}/@{B}\")"))
        assertEquals(2, asked.size)
        assertTrue("#include <stdio.h>" in asked[0].source)
    }

    @Test
    fun `public settings of a library reach what links it`() {
        val plan = read(
            "a.cpp" to "", "b.cpp" to "", "c.cpp" to "",
            "CMakeLists.txt" to """
                add_library(c STATIC c.cpp)
                target_compile_definitions(c PRIVATE C_OWN PUBLIC C_ALL INTERFACE C_USERS)
                add_library(b STATIC b.cpp)
                target_link_libraries(b PRIVATE c z)
                target_include_directories(b PUBLIC inc)
                add_library(a SHARED a.cpp)
                target_link_libraries(a b)
            """,
        )
        assertTrue(plan.flags("c").let { "-DC_OWN" in it && "-DC_ALL" in it && "-DC_USERS" !in it })
        assertTrue(plan.flags("b").let { "-DC_OWN" !in it && "-DC_ALL" in it && "-DC_USERS" in it })
        assertFalse(plan.flags("a").any { "C_" in it }, "b links c privately")
        val a = plan.outputs.last()
        assertEquals(listOf(CMakeLink.Objects("b", false), CMakeLink.Objects("c", false), CMakeLink.Argument("-lz"), CMakeLink.Argument("-lm")), a.links, "but a still needs it to link")
        assertEquals(listOf("c", "b", "a"), plan.outputs.map { it.name }.sortedByDescending { it }, "each after what it needs: ${plan.outputs.map { it.name }}")
    }

    @Test
    fun `a generated file is written once and only when it changes`() {
        val files = arrayOf("a.cpp" to "", "CMakeLists.txt" to "set(H @{CMAKE_BINARY_DIR}/gen.h)\nfile(WRITE @{H} \"int a;\")\nfile(APPEND @{H} \"int b;\")\nfile(READ @{H} T)\nmessage(STATUS @{T})\nadd_library(a SHARED a.cpp)\ntarget_precompile_headers(a PRIVATE <vector> pre.h)")
        val plan = read(*files)
        val header = dir.resolve("bin/gen.h")
        assertEquals("int a;int b;", String(Files.readAllBytes(header)))
        Files.setLastModifiedTime(header, java.nio.file.attribute.FileTime.fromMillis(1000))
        assertEquals(plan, read(*files))
        assertEquals(1000, Files.getLastModifiedTime(header).toMillis())
        val flags = plan.flags("a")
        assertEquals("vector", flags[flags.indexOf("-include") + 1])
        assertTrue(flags.last { it.endsWith("pre.h") }.startsWith("/"))
    }

    @Test
    fun `programs are planned only when asked for`() {
        val files = arrayOf("a.cpp" to "", "CMakeLists.txt" to "add_library(core STATIC a.cpp)\nadd_library(lib SHARED a.cpp)\nadd_executable(tool a.cpp)\ntarget_link_libraries(tool core)")
        assertEquals(listOf("lib"), read(*files, programs = false).outputs.map { it.name })
        val plan = read(*files)
        assertEquals(listOf("core", "tool"), plan.neededBy(plan.programs).map { it.name })
    }

    @Test
    fun `what cannot be followed is an error with its place`() {
        fun error(script: String): String = assertThrows(CMakeException::class.java) { read("a.cpp" to "", "CMakeLists.txt" to script) }.let { "${it.line}: ${it.reason}" }
        error("set(A 1)\nadd_custom_command(OUTPUT x)").let { assertTrue(it.startsWith("2: add_custom_command is not supported"), it) }
        error("find_package(OpenCV REQUIRED)").let { assertTrue(it.startsWith("1: the package OpenCV is not available"), it) }
        error("if(A)\nset(B 1)").let { assertTrue(it.startsWith("1: if( has no endif()"), it) }
        error("add_library(a SHARED gone.cpp)").let { assertTrue(it.startsWith("1: a names the source"), it) }
        error("while(TRUE)\nendwhile()").let { assertTrue(it.contains("does not"), it) }
        error("include(FetchContent)\nFetchContent_Declare(fmt URL x)\nFetchContent_MakeAvailable(fmt)").let { assertTrue(it.startsWith("3: fmt would be downloaded"), it) }
        error("file(WRITE @{CMAKE_SOURCE_DIR}/a.cpp x)").let { assertTrue(it.contains("outside the build directory"), it) }
        error("message(FATAL_ERROR \"no good\")").let { assertTrue(it.startsWith("1: no good"), it) }
        error("list(GET)").let { assertTrue(it.startsWith("1: "), it) }
    }
}
