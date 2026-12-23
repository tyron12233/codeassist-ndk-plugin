package dev.codeassist.ndk

import dev.ide.model.Facet
import dev.ide.model.FacetCodec
import dev.ide.model.FacetKey

/**
 * A module's native configuration, as a `[ndk]` table in its `module.toml`.
 *
 * This is the build configuration, declared rather than scripted: the plugin reads these fields and calls clang,
 * which is the only reason a C++ build can happen on a phone at all without shipping CMake and ninja alongside the
 * compiler. A project that has a CMakeLists.txt names it in [cmake], and the plugin reads that the same way.
 *
 * Everything has a default that builds something sensible, so a module that names the facet and nothing else
 * still compiles `src/main/cpp` into a shared library for this device's ABI.
 */
data class NdkFacet(
    /** Directories holding the module's C and C++ sources, relative to the module. */
    val sourceDirs: List<String> = listOf("src/main/cpp"),

    /**
     * The name of the library produced, without the `lib` prefix or the `.so` suffix, matching what
     * `System.loadLibrary` is given.
     */
    val libraryName: String = "native-lib",

    /**
     * ABIs to build for: any of [NdkAbi.names], since the bundled toolchain targets all four.
     *
     * One by default: each ABI is a full native build on the phone, so a module that names nothing gets the
     * one almost every device runs, and a build for release lists the others.
     */
    val abis: List<String> = listOf("arm64-v8a"),

    /**
     * The oldest Android API level the library has to run on: calling a function newer than it is an error. The
     * toolchain's own level (26) is the newest that can be targeted, and a higher value builds for that one.
     */
    val minSdk: Int = 26,

    val cppStandard: String = "c++17",

    /**
     * The standard `.c` files are compiled to, as `-std` takes it.
     *
     * Separate from [cppStandard] because clang refuses the other language's value outright: a `.c` compiled
     * with `-std=c++17` fails with "invalid argument ... not allowed with 'C'", and a module with one C file
     * in it (the NDK's own `android_native_app_glue.c`, for instance) would stop building.
     */
    val cStandard: String = "c17",

    /**
     * The C++ runtime: `c++_static` links it into the library, `c++_shared` packages `libc++_shared.so` beside
     * it, `none` links none (C, or C++ with no standard library). Static is the default because it is one
     * self-contained file, which is also what Android Studio's CMake defaults to; shared is for an app whose
     * several native libraries pass C++ objects between each other.
     */
    val stl: String = "c++_static",

    /** Optimization level passed to clang, as written (`-O2`, `-Oz`, `-O0`). */
    val optimization: String = "-O2",

    /** Extra flags, appended after everything the facet derives, so they win. */
    val compilerFlags: List<String> = emptyList(),

    /** Directories to look for headers in, relative to the module: a library's `include`, a sibling module's. */
    val includeDirs: List<String> = emptyList(),

    /** Libraries to link, named the way `-l` takes them: `log`, `android`, `GLESv2`. */
    val linkLibraries: List<String> = listOf("log"),

    /**
     * Extra flags for the link, as clang takes them: `-Wl,--gc-sections`,
     * `-Wl,--version-script=src/main/cpp/exports.map`. A path in one is relative to the module.
     */
    val linkerFlags: List<String> = emptyList(),

    /**
     * Libraries that are already built, `.so` or `.a`, relative to the module. `{abi}` stands for the ABI being
     * built: `libs/{abi}/libpng.so`. A shared one is linked against and packaged; a static one becomes part of
     * the module's own library.
     */
    val prebuiltLibraries: List<String> = emptyList(),

    /**
     * Build this module as a **NativeActivity**: an app with no Java at all, whose entry point is
     * `android_main` and whose manifest names `android.app.NativeActivity`.
     *
     * When set, the toolchain's packaged `android_native_app_glue` is compiled in and its header directory is
     * put on the include path. That glue is source rather than a library -- the NDK ships it to be compiled
     * into each app -- so there is nothing to link and nothing to find at runtime; it simply has to be built
     * alongside the module's own sources, which is what this switches on.
     *
     * The library name matters more here than elsewhere: the platform loads it by the name in the manifest's
     * `android.app.lib_name`, so [libraryName] and that value are one setting in two files.
     */
    val nativeActivity: Boolean = false,

    /**
     * A `CMakeLists.txt` that says what to build, relative to the module: `src/main/cpp/CMakeLists.txt`. Empty builds
     * every source under [sourceDirs] into one library.
     *
     * The plugin reads the script itself, the part of the language that names sources, flags and libraries (see
     * `cmake/CMakeProject.kt`), and anything it cannot follow fails the build at its line. Of the settings here,
     * [abis], [minSdk], [stl], [optimization] and [compilerFlags] still apply; the script decides the rest.
     */
    val cmake: String = "",

    /** What `cmake` would be given on its command line: `-DWITH_AUDIO=OFF`, `-DCMAKE_BUILD_TYPE=Debug`. */
    val cmakeArguments: List<String> = emptyList(),
) : Facet {
    override val key get() = KEY

    companion object {
        /**
         * Reference identity, like every [FacetKey]: the facet and its codec must name this same `val`, and
         * two keys sharing an id would still be two different keys.
         */
        val KEY = FacetKey<NdkFacet>("ndk")
    }
}

/**
 * Persists [NdkFacet] as the `[ndk]` table of `module.toml`.
 *
 * Decoding is forgiving on purpose: this table is meant to be edited by hand (there is no Module Settings
 * tab a plugin can add), so a missing key falls back to the default and a mistyped one is ignored rather
 * than failing the project's load. A value that is present but the wrong shape is the one case worth being
 * strict about, and even then it degrades to the default rather than throwing, because the alternative is a
 * project that will not open.
 */
object NdkFacetCodec : FacetCodec<NdkFacet> {
    override val key = NdkFacet.KEY
    override val tomlTable = "ndk"

    override fun encode(facet: NdkFacet): Map<String, Any?> = mapOf(
        "sourceDirs" to facet.sourceDirs,
        "libraryName" to facet.libraryName,
        "abis" to facet.abis,
        "minSdk" to facet.minSdk,
        "cppStandard" to facet.cppStandard,
        "cStandard" to facet.cStandard,
        "stl" to facet.stl,
        "optimization" to facet.optimization,
        "compilerFlags" to facet.compilerFlags,
        "includeDirs" to facet.includeDirs,
        "linkLibraries" to facet.linkLibraries,
        "linkerFlags" to facet.linkerFlags,
        "prebuiltLibraries" to facet.prebuiltLibraries,
        "nativeActivity" to facet.nativeActivity,
        "cmake" to facet.cmake,
        "cmakeArguments" to facet.cmakeArguments,
    )

    override fun decode(values: Map<String, Any?>): NdkFacet {
        val defaults = NdkFacet()
        return NdkFacet(
            sourceDirs = values.strings("sourceDirs", defaults.sourceDirs),
            libraryName = values.string("libraryName", defaults.libraryName),
            abis = values.strings("abis", defaults.abis),
            minSdk = values.int("minSdk", defaults.minSdk),
            cppStandard = values.string("cppStandard", defaults.cppStandard),
            cStandard = values.string("cStandard", defaults.cStandard),
            stl = values.string("stl", defaults.stl),
            optimization = values.string("optimization", defaults.optimization),
            compilerFlags = values.strings("compilerFlags", defaults.compilerFlags),
            includeDirs = values.strings("includeDirs", defaults.includeDirs),
            linkLibraries = values.strings("linkLibraries", defaults.linkLibraries),
            // Not split when written as one string: `-Wl,-z,defs` has commas of its own.
            linkerFlags = values.flags("linkerFlags"),
            prebuiltLibraries = values.strings("prebuiltLibraries", defaults.prebuiltLibraries),
            nativeActivity = values.bool("nativeActivity", defaults.nativeActivity),
            cmake = values.string("cmake", defaults.cmake),
            cmakeArguments = values.flags("cmakeArguments"),
        )
    }

    private fun Map<String, Any?>.bool(key: String, default: Boolean): Boolean = when (val v = this[key]) {
        is Boolean -> v
        // A hand-edited file often quotes it, and refusing `"true"` would be pedantry.
        is String -> v.trim().lowercase().toBooleanStrictOrNull() ?: default
        else -> default
    }

    private fun Map<String, Any?>.string(key: String, default: String): String =
        (this[key] as? String)?.takeIf { it.isNotBlank() } ?: default

    private fun Map<String, Any?>.int(key: String, default: Int): Int = when (val v = this[key]) {
        is Number -> v.toInt()
        // TOML gives a number, but a hand-edited file often quotes it, and refusing that would be pedantry.
        is String -> v.trim().toIntOrNull() ?: default
        else -> default
    }

    private fun Map<String, Any?>.flags(key: String): List<String> = when (val v = this[key]) {
        is String -> v.split(' ').filter(String::isNotEmpty)
        else -> strings(key, emptyList())
    }

    /**
     * A list of strings, tolerating a single bare string where a list was meant.
     *
     * An ABSENT key falls back to the default; a key that is present and empty does not. Those are
     * different statements: `linkLibraries = []` says to link nothing, and answering `["log"]` to it would
     * mean the one setting a user cannot express is the one they wrote down.
     */
    private fun Map<String, Any?>.strings(key: String, default: List<String>): List<String> {
        if (key !in this) return default
        return when (val v = this[key]) {
            is List<*> -> v.mapNotNull { (it as? String)?.takeIf(String::isNotBlank) }
            is String -> v.split(',').map(String::trim).filter(String::isNotEmpty)
            else -> default
        }
    }
}
