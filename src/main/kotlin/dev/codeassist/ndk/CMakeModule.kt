package dev.codeassist.ndk

import dev.codeassist.ndk.cmake.CMakeException
import dev.codeassist.ndk.cmake.CMakePlan
import dev.codeassist.ndk.cmake.CMakeProject
import dev.codeassist.ndk.cmake.CMakeQuestion
import dev.codeassist.ndk.cmake.CMakeSettings
import dev.codeassist.ndk.cmake.CMakeUnit
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/** Reads the CMake script a module names ([NdkFacet.cmake]) for the build, the editor and Run. */
internal object CMakeModules {

    /** `-DNAME=value`, `-DNAME:TYPE=value` or `-DNAME`, as cmake takes them. */
    internal fun definitions(arguments: List<String>): Map<String, String> =
        arguments.filter { it.startsWith("-D") && it.length > 2 }.associate { a ->
            val text = a.substring(2)
            text.substringBefore('=').substringBefore(':') to if ('=' in text) text.substringAfter('=') else "ON"
        }

    /** The C++ runtime: `-DANDROID_STL=` as Gradle projects write it, or else the module's own setting. */
    fun stl(facet: NdkFacet): String = definitions(facet.cmakeArguments)["ANDROID_STL"] ?: facet.stl

    private val buildDirs = ConcurrentHashMap<Path, Path>()

    /** Remember where [moduleDir] is built, so the editor sees the headers a build generated and the reverse. */
    fun remember(moduleDir: Path, buildDir: Path) { buildDirs[moduleDir] = buildDir }

    /** The script itself; a folder stands for the `CMakeLists.txt` in it. */
    private fun scriptOf(moduleDir: Path, facet: NdkFacet): Path =
        moduleDir.resolve(facet.cmake).normalize().let { if (Files.isDirectory(it)) it.resolve("CMakeLists.txt") else it }

    /** Kept apart from the objects, which are deleted whenever the flags change. */
    private fun binaryDir(moduleDir: Path, abi: NdkAbi): Path =
        (buildDirs[moduleDir] ?: moduleDir.resolve("build")).resolve("intermediates").resolve("ndk").resolve("cmake").resolve(abi.abiName)

    /**
     * What the module's script comes to for [abi], or a [CMakeException]. [programs] also plans the programs it
     * declares: a library's own tests and tools, which an app has no use for and which may need what is not here.
     */
    fun plan(moduleDir: Path, facet: NdkFacet, toolchain: NdkToolchain, abi: NdkAbi, programs: Boolean): CMakePlan {
        val script = scriptOf(moduleDir, facet)
        if (!Files.isRegularFile(script)) throw CMakeException(script.toString(), 1, "the cmake setting names this file, which is not there")
        val ready = toolchain.prepare() as? NdkToolchain.Status.Ready
        val binary = Files.createDirectories(binaryDir(moduleDir, abi)).toAbsolutePath().normalize()
        return CMakeProject.read(
            CMakeSettings(
                script = script.toAbsolutePath(),
                binaryDir = binary,
                abi = abi.abiName,
                is64Bit = abi.is64Bit,
                processor = when (abi) { NdkAbi.ARM64 -> "aarch64"; NdkAbi.ARM32 -> "armv7-a"; NdkAbi.X86 -> "i686"; else -> "x86_64" },
                apiLevel = facet.minSdk.coerceIn(NdkAbi.OLDEST_API, NdkToolchain.API_LEVEL),
                stl = stl(facet),
                definitions = definitions(facet.cmakeArguments),
                glueDir = toolchain.nativeAppGlueDir,
                sysroot = toolchain.sysroot,
                compilerIncludes = toolchain.compilerIncludes,
                optimization = facet.optimization,
                atomic = toolchain.hasAtomic(abi),
                compiler = ready?.let { Answers(binary, toolchain, it.version, abi, facet)::ask },
            ),
            programs,
        )
    }

    /** The compiler's answers to `check_symbol_exists` and its like, kept between builds: each costs a compile. */
    private class Answers(private val dir: Path, private val toolchain: NdkToolchain, private val version: String, private val abi: NdkAbi, private val facet: NdkFacet) {
        private val file = dir.resolve("compiler-answers.txt")
        private val known: MutableMap<String, Boolean> by lazy {
            runCatching { String(Files.readAllBytes(file)) }.getOrDefault("").lines()
                .filter { it.length > 2 }.associateTo(HashMap()) { it.substring(2) to (it[0] == '1') }
        }

        fun ask(q: CMakeQuestion): Boolean {
            val target = "--target=" + abi.targetFor(facet.minSdk)
            val key = MessageDigest.getInstance("SHA-256").digest("$version\n$target\n$q".toByteArray()).joinToString("") { "%02x".format(it) }
            known[key]?.let { return it }
            val work = Files.createTempDirectory(dir, "check")
            try {
                val source = work.resolve(if (q.cpp) "check.cpp" else "check.c")
                Files.write(source, q.source.toByteArray())
                val obj = work.resolve("check.o")
                var result = toolchain.compile(source, obj, q.cpp, listOf(target) + q.flags, abi = abi)
                if (result.ok && q.link != null) {
                    result = toolchain.linkExecutable(listOf(obj), work.resolve("check"), cpp = q.cpp, abi = abi, minSdk = facet.minSdk, flags = q.link)
                }
                // Only what the compiler said is worth keeping, not that it could not be started.
                if (result.ok || "error:" in result.output) {
                    known[key] = result.ok
                    runCatching { Files.write(file, known.entries.joinToString("\n") { (k, v) -> "${if (v) 1 else 0} $k" }.toByteArray()) }
                }
                return result.ok
            } finally {
                deleteTree(work)
            }
        }
    }

    // ---- The editor -------------------------------------------------------------------------------------

    /** [version] goes up whenever the plan comes out different, for whoever keeps something made from it. */
    private class Known(val facet: NdkFacet, val plan: CMakePlan?, val scripts: Map<Path, Long?>, val at: Long, val version: Int) {
        fun isFresh(): Boolean = now() - at < REFRESH_MS && scripts.all { (f, m) -> NativeIncremental.modified(f) == m }
    }

    private fun now() = System.nanoTime() / 1_000_000

    private val known = ConcurrentHashMap<Path, Known>()
    private val locks = ConcurrentHashMap<Path, Any>()
    private val refreshing = ConcurrentHashMap.newKeySet<Path>()

    /**
     * The module's plan for this device's ABI, read again when a script changes and now and then besides, since a
     * new file can match a pattern. A script that is broken for the moment keeps the last plan that worked.
     *
     * Reads the project and may start the compiler, so it is for a thread that can wait; others use [lastKnown].
     */
    fun current(moduleDir: Path, facet: NdkFacet, toolchain: NdkToolchain): CMakePlan? {
        if (facet.cmake.isEmpty()) return null
        known[moduleDir]?.takeIf { it.facet == facet && it.isFresh() }?.let { return it.plan }
        synchronized(locks.getOrPut(moduleDir) { Any() }) {
            val last = known[moduleDir]?.takeIf { it.facet == facet }
            if (last?.isFresh() == true) return last.plan
            fun read(programs: Boolean) = runCatching { plan(moduleDir, facet, toolchain, toolchain.hostAbi, programs) }.getOrNull()
            val read = read(true) ?: read(false)
            val scripts = read?.scripts ?: (last?.scripts?.keys.orEmpty() + scriptOf(moduleDir, facet))
            val plan = read ?: last?.plan
            val version = known[moduleDir]?.let { if (it.plan == plan) it.version else it.version + 1 } ?: 1
            known[moduleDir] = Known(facet, plan, scripts.associateWith { NativeIncremental.modified(it) }, now(), version)
            return plan
        }
    }

    /** The plan [current] last came to, at once; when it is missing or old, a new one is read in the background. */
    fun lastKnown(moduleDir: Path, facet: NdkFacet, toolchain: NdkToolchain): CMakePlan? {
        if (facet.cmake.isEmpty()) return null
        val last = known[moduleDir]?.takeIf { it.facet == facet }
        if (last?.isFresh() != true && refreshing.add(moduleDir)) {
            Thread({ try { current(moduleDir, facet, toolchain) } finally { refreshing.remove(moduleDir) } }, "ndk-cmake").apply { isDaemon = true }.start()
        }
        return last?.plan
    }

    /**
     * What an answer about the module's code depends on besides the code: its settings, and for a CMake project the
     * scripts as they are now. Cheap enough to ask on every keystroke.
     */
    fun stamp(moduleDir: Path?, facet: NdkFacet?): Any {
        val last = moduleDir?.let { known[it] }?.takeIf { it.facet == facet }
        return listOf(moduleDir, facet, last?.version, last?.scripts?.keys?.map { NativeIncremental.modified(it) })
    }

    /**
     * The compile whose flags fit [file]: its own, or for a header (and a file no target has yet) that of the
     * nearest source, one in the same language if there is any.
     */
    internal fun unitFor(plan: CMakePlan, file: Path, cpp: Boolean): CMakeUnit? {
        val units = plan.outputs.flatMap { it.units }
        units.firstOrNull { it.source == file }?.let { return it }
        fun shared(u: CMakeUnit): Int = u.source.zip(file).takeWhile { (a, b) -> a == b }.size
        return units.filter { it.cpp == cpp }.ifEmpty { units }.maxByOrNull(::shared)
    }

    private const val REFRESH_MS = 10_000L
}
