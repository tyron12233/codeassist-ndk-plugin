package dev.codeassist.ndk

import java.nio.file.Path
import java.nio.file.Paths

/**
 * The flags a module's C and C++ are compiled with, in ONE place, because the editor and the build have to
 * agree on them.
 *
 * They are the same compiler, so a flag the build passes and the editor does not shows up as an error that
 * is only in the editor -- a NativeActivity project reports `'android_native_app_glue.h' file not found` on
 * line 2 of a file that builds perfectly, which reads as the plugin being broken rather than as a missing
 * `-I`.
 */
internal object NdkFlags {

    /** What the editor asks clang with: everything that changes what PARSES, and nothing about codegen. */
    fun editor(file: Path, moduleDir: Path?, facet: NdkFacet, toolchain: NdkToolchain, cpp: Boolean): List<String> {
        val unit = moduleDir?.let { CMakeModules.current(it, facet, toolchain) }?.let { CMakeModules.unitFor(it, file, cpp) }
            ?: return declared(moduleDir, facet, toolchain, cpp, toolchain.hostAbi)
        return cmake(facet, unit.flags, toolchain.hostAbi)
    }

    /** The flags of one compile a CMake script asks for, with what the module's own settings add. */
    fun cmake(facet: NdkFacet, flags: List<String>, abi: NdkAbi): List<String> =
        listOf("--target=" + abi.targetFor(facet.minSdk)) + flags + facet.compilerFlags

    /** The flags the module's own settings come to. */
    private fun declared(moduleDir: Path?, facet: NdkFacet, toolchain: NdkToolchain, cpp: Boolean, abi: NdkAbi): List<String> = buildList {
        // After the toolchain's own --target, so this one, with the module's API level, is the one clang uses.
        add("--target=" + abi.targetFor(facet.minSdk))
        add("-std=" + if (cpp) facet.cppStandard else facet.cStandard)
        // The glue is a header the module includes and a source it compiles, both from the packaged
        // directory: without this the editor cannot see the header the build compiles against.
        if (facet.nativeActivity) toolchain.nativeAppGlueDir?.let { add("-I$it") }
        // Absolute: the compiler runs in the source's directory, and these are named from the module's.
        if (moduleDir != null) facet.includeDirs.forEach { add("-I" + moduleDir.resolve(it).normalize()) }
        // Last, so a user's own flag wins over anything derived above.
        addAll(facet.compilerFlags)
    }

    /** What the build adds on top: position independence and the optimization level. */
    fun build(moduleDir: Path, facet: NdkFacet, toolchain: NdkToolchain, cpp: Boolean, abi: NdkAbi): List<String> =
        listOf("-fPIC", facet.optimization) + declared(moduleDir, facet, toolchain, cpp, abi)

    // -----------------------------------------------------------------------------------------------
    // Reaching the facet from a place the host does not hand a Module
    // -----------------------------------------------------------------------------------------------

    private val byModuleDir = LinkedHashMap<String, NdkFacet>()

    /**
     * Record [facet] as the configuration for everything under [moduleDir].
     *
     * Completion reads the facet from `CompletionParams.module`, which arrived in SPI 3.1.0. On an older host
     * it has no way to ask which module its file belongs to (diagnostics, through `AnalysisTarget.module`,
     * does), and this is the seam between the two -- the diagnostics provider runs on every open C or C++
     * file, so by the time a popup is asked for in one, its module's facet has been seen.
     *
     * A miss is not a failure: [moduleFor] answers null and the caller uses the defaults, which is what a
     * module carrying no facet would give anyway.
     */
    @Synchronized
    fun remember(moduleDir: String, facet: NdkFacet) {
        byModuleDir[moduleDir.trimEnd('/')] = facet
    }

    /** A module as the editor needs it: where it is, and how its native code is configured. */
    class Configured(val dir: Path, val facet: NdkFacet)

    /** The module owning [file], or null when no module containing it has been seen. */
    @Synchronized
    fun moduleFor(file: Path): Configured? {
        val path = file.toString()
        // Longest prefix wins, so a nested module is not shadowed by the project root it sits in.
        return byModuleDir.entries
            .filter { path.startsWith(it.key + "/") }
            .maxByOrNull { it.key.length }
            ?.let { Configured(Paths.get(it.key), it.value) }
    }
}
