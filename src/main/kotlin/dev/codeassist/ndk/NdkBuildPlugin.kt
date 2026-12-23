package dev.codeassist.ndk

import dev.codeassist.ndk.cmake.CMakeException
import dev.codeassist.ndk.cmake.CMakeLink
import dev.codeassist.ndk.cmake.CMakeOutput
import dev.codeassist.ndk.cmake.CMakeOutputKind
import dev.codeassist.ndk.cmake.CMakePlan
import dev.ide.build.BuildConfiguration
import dev.ide.build.BuildDiagnostic
import dev.ide.build.BuildGoal
import dev.ide.build.BuildPlugin
import dev.ide.build.BuildSeverity
import dev.ide.build.DiagnosticKind
import dev.ide.build.DiagnosticLocation
import dev.ide.build.Lifecycle
import dev.ide.build.Task
import dev.ide.build.TaskContext
import dev.ide.build.TaskInputs
import dev.ide.build.TaskInputsImpl
import dev.ide.build.TaskName
import dev.ide.build.TaskOutputs
import dev.ide.build.TaskOutputsImpl
import dev.ide.build.TaskResult
import dev.ide.lang.dom.Severity
import dev.ide.model.Module
import dev.ide.platform.log.Logger
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.util.concurrent.ConcurrentHashMap
import java.util.stream.Collectors
import kotlin.io.path.extension

/**
 * Compiles a module's C and C++ into the APK, as part of the ordinary build.
 *
 * One task per module that carries an [NdkFacet], wired ahead of the Android packaging merge. There is no
 * second build system involved: the facet says what to build and this calls clang directly, which is what
 * makes a native build possible on a device that has room for a compiler but not for CMake and ninja too.
 */
class NdkBuildPlugin(
    private val toolchain: () -> NdkToolchain?,
    private val log: Logger,
) : BuildPlugin {

    override val id = "ndk"

    override fun appliesTo(config: BuildConfiguration): Boolean =
        config.request.goal != BuildGoal.CLEAN &&
            config.project.modules.any { it.facets.get(NdkFacet.KEY) != null }

    override fun apply(config: BuildConfiguration) {
        // Declare the C/C++ directories to the model, here, because this is the earliest place the plugin is
        // handed real `Module`s and therefore the only place it can reach the WORKSPACE-scoped service that
        // does it. A project made from the template arrives with the root already declared and skips this.
        runCatching { NdkSourceRoots.ensureFor(config.project.modules, log) }
            .onFailure { log.warn("could not declare the native source roots", it) }

        val variant = config.request.variant.name
        for (module in config.project.modules) {
            dev.codeassist.ndk.jni.JniModules.remember(module)
            val facet = module.facets.get(NdkFacet.KEY) ?: continue
            val taskName = TaskName(":${module.name}:compileNative")
            val buildDir = config.env.buildDir(module)
            CMakeModules.remember(Paths.get(module.dir.path), buildDir)

            // The library is build output, so it goes under the build directory and is declared to whatever
            // packages it. A host older than SPI 3.1.0 has no such declaration and packages only the module's
            // own jniLibs roots, so there, and only there, it is written into `src/main/jniLibs`.
            val generated = buildDir.resolve("intermediates").resolve("ndk").resolve("lib")
            val libDir = if (declareNativeLibraries(config, module, generated, taskName)) generated
            else Paths.get(module.dir.path).resolve("src/main/jniLibs")

            config.tasks.register(taskName) {
                NdkCompileTask(taskName, module, facet, buildDir, libDir, toolchain, log)
            }

            // Where to hang it. Configuring a task no build system registered is silently ignored, so naming
            // all of these is how one plugin serves every pipeline without probing which is running.
            //
            // The Android merge is ordered after this task by the declaration above; naming it here as well
            // keeps that true on a host that predates the declaration. The assemble aggregates are the
            // backstop for a pipeline that packages no native code at all.
            config.tasks.named(TaskName(":${module.name}:mergeNativeLibs${variant.cap()}"))
                .configure { dependsOn(taskName) }
            config.tasks.named(Lifecycle.assemble(module.name)).configure { dependsOn(taskName) }
            config.tasks.named(Lifecycle.assemble(module.name, variant)).configure { dependsOn(taskName) }
        }
    }

    /**
     * Declare [dir] as [module]'s native libraries. False on a host older than SPI 3.1.0, where the call does
     * not link: the plugin is built against the newer SPI and still has to work on the IDE the user has.
     */
    private fun declareNativeLibraries(config: BuildConfiguration, module: Module, dir: Path, task: TaskName): Boolean =
        try {
            config.addNativeLibraries(module, dir, task)
            true
        } catch (e: LinkageError) {
            log.info("this IDE cannot package a build directory's native libraries; writing to src/main/jniLibs")
            false
        }

    private fun String.cap(): String = replaceFirstChar { it.uppercase() }
}

/**
 * Compiles every source the facet names and links them into one shared library at
 * `<libDir>/<abi>/lib<name>.so` -- or, with [executableDir], into a program at `<executableDir>/<abi>/<module>`
 * for Run. The two share their objects: everything is compiled `-fPIC`, which a position-independent
 * executable links as readily as a library does, so running a module after building it compiles nothing.
 *
 * Incremental per source: each object keeps the dependency file clang wrote beside it, and a source is only
 * compiled again when it, or a header it included, is newer than its object, or when the flags changed.
 * Objects are named after the source's path inside the module, so two `util.cpp` in different directories
 * are two objects rather than one overwriting the other.
 */
internal class NdkCompileTask(
    override val name: TaskName,
    private val module: Module,
    private val facet: NdkFacet,
    private val buildDir: Path,
    private val libDir: Path,
    private val toolchain: () -> NdkToolchain?,
    private val log: Logger,
    /** Link a program into this directory instead of the shared library; see [NdkRunTaskProvider]. */
    private val executableDir: Path? = null,
) : Task {

    private val moduleDir: Path get() = Paths.get(module.dir.path)

    private val executable: Boolean get() = executableDir != null

    /** Every C and C++ file under the facet's source directories. */
    private fun sources(): List<Path> = facet.sourceDirs
        .map { moduleDir.resolve(it) }
        .filter { Files.isDirectory(it) }
        .flatMap { dir ->
            Files.walk(dir).use { walk ->
                walk.filter { Files.isRegularFile(it) && it.extension.lowercase() in SOURCE_EXTENSIONS }
                    .collect(Collectors.toList())
            }
        }
        .sorted()

    /** Every header under the facet's source directories. */
    private fun headers(): List<Path> = facet.sourceDirs
        .map { moduleDir.resolve(it) }
        .filter { Files.isDirectory(it) }
        .flatMap { dir ->
            Files.walk(dir).use { walk ->
                walk.filter { Files.isRegularFile(it) && it.extension.lowercase() in HEADER_EXTENSIONS }.collect(Collectors.toList())
            }
        }
        .sorted()

    /** The module's prebuilt libraries for [abi], whether or not they are there. */
    private fun prebuilt(abi: String): List<Path> =
        facet.prebuiltLibraries.map { moduleDir.resolve(it.replace("{abi}", abi)).normalize() }.distinct()

    /** Where a shared prebuilt library is put to be packaged, or null when [library] is packaged already. */
    private fun packagedCopy(library: Path, abi: String): Path? {
        val name = library.fileName.toString()
        if (name.endsWith(".a")) return null
        // The Android merge takes the module's own jniLibs, and would find the library twice.
        if (!executable && Files.isRegularFile(moduleDir.resolve("src/main/jniLibs").resolve(abi).resolve(name))) return null
        return directoryFor(abi).resolve(name)
    }

    /** Files the linker flags name, such as a version script: changing one has to link again. */
    private fun linkerFiles(): List<Path> = facet.linkerFlags
        .flatMap { it.split(',', '=') }
        .filter { it.isNotEmpty() && !it.startsWith("-") }
        .mapNotNull { runCatching { moduleDir.resolve(it) }.getOrNull() }
        .filter { Files.isRegularFile(it) }

    private fun fingerprint(file: Path): String = "$file@${NativeIncremental.modified(file)}:${runCatching { Files.size(file) }.getOrNull()}"

    /** Where what is built for [abi] goes: the libraries to package, or the program with those it loads. */
    private fun directoryFor(abi: String): Path = (executableDir ?: libDir).resolve(abi)

    internal fun outputFor(abi: String): Path =
        directoryFor(abi).resolve(if (executable) module.name else "lib${facet.libraryName}.so")

    private fun outputFor(output: CMakeOutput, abi: String): Path =
        if (output.kind == CMakeOutputKind.EXECUTABLE) outputFor(abi) else directoryFor(abi).resolve(output.fileName)

    /** What the module's CMake script builds for [abi]: its libraries, or the one program Run starts. */
    private fun planned(toolchain: NdkToolchain, abi: NdkAbi): CMakePlan {
        // Asked for its inputs, its work and its outputs, a task would read the same scripts several times over.
        plans[abi]?.let { (plan, at) -> if (System.nanoTime() - at < PLAN_LIFE_NS) return plan }
        return readPlan(toolchain, abi).also { plans[abi] = it to System.nanoTime() }
    }

    private val plans = ConcurrentHashMap<NdkAbi, Pair<CMakePlan, Long>>()

    private fun readPlan(toolchain: NdkToolchain, abi: NdkAbi): CMakePlan {
        val plan = CMakeModules.plan(moduleDir, facet, toolchain, abi, programs = executable)
        val roots = if (executable) listOfNotNull(NativeMain.program(plan, facet)) else plan.libraries
        return plan.copy(outputs = plan.neededBy(roots))
    }

    private fun prebuilt(plan: CMakePlan): List<Path> =
        plan.outputs.flatMap { it.links }.mapNotNull { (it as? CMakeLink.Prebuilt)?.path }.distinct()

    /** The ABIs to build: a program (Run) only for the device it is started on. */
    private fun targets(toolchain: NdkToolchain): List<NdkAbi> =
        if (executable) listOf(toolchain.hostAbi) else facet.abis.mapNotNull { NdkAbi.byName(it) }.distinct()

    private val objRoot: Path get() = buildDir.resolve("intermediates").resolve("ndk").resolve("obj")

    override val inputs: TaskInputs
        get() = TaskInputsImpl().apply {
            if (facet.cmake.isNotEmpty()) toolchain()?.let { tc ->
                for (abi in targets(tc)) {
                    // A script that cannot be read is the task's to report; here it only has to differ from one that can.
                    val plan = runCatching { planned(tc, abi) }.getOrElse { property("cmake:${abi.abiName}", it.toString()); null } ?: continue
                    property("cmake:${abi.abiName}", plan.outputs.toString())
                    plan.outputs.flatMap { it.units }.forEach { property("src:${it.source}", NativeIncremental.modified(it.source)) }
                    prebuilt(plan).forEach { property("lib:$it", fingerprint(it)) }
                }
            }
            sources().forEach { property("src:$it", NativeIncremental.modified(it)) }
            // A header is an input as much as a source is: editing only `values.h` has to rebuild every file
            // that includes it, and without this the task is up to date and the APK keeps the old library.
            headers().forEach { property("h:$it", NativeIncremental.modified(it)) }
            // Headers outside the source directories (an `-I` in the flags, the glue, the toolchain's own)
            // are known from the last build's dependency files.
            property(
                "deps",
                NativeIncremental.recordedDependencies(objRoot)
                    .joinToString("\n") { "$it@${NativeIncremental.modified(Paths.get(it))}" }
                    .hashCode(),
            )
            // The configuration is an input too: changing the C++ standard or the optimization level has to
            // rebuild even though not a byte of source moved.
            property("facet", NdkFacetCodec.encode(facet).toString())
            facet.abis.flatMap(::prebuilt).plus(linkerFiles()).forEach { property("lib:$it", fingerprint(it)) }
            property("libDir", libDir.toString())
            property("executableDir", executableDir?.toString())
        }

    override val outputs: TaskOutputs
        get() = TaskOutputsImpl().apply {
            if (facet.cmake.isNotEmpty()) {
                val tc = toolchain() ?: return@apply
                for (abi in targets(tc)) {
                    val plan = runCatching { planned(tc, abi) }.getOrNull() ?: continue
                    plan.outputs.filter { it.kind != CMakeOutputKind.OBJECTS }.forEach { filePath("so:${abi.abiName}:${it.name}", outputFor(it, abi.abiName)) }
                }
                return@apply
            }
            facet.abis.forEach { abi ->
                filePath("so:$abi", outputFor(abi))
                prebuilt(abi).mapNotNull { packagedCopy(it, abi) }.forEach { filePath("lib:$abi:${it.fileName}", it) }
            }
        }

    override suspend fun execute(ctx: TaskContext): TaskResult {
        ctx.checkCanceled()
        val sources = if (facet.cmake.isEmpty()) sources() else emptyList()
        if (sources.isEmpty() && facet.cmake.isEmpty()) {
            // Not a failure: a module can carry the facet before anyone has written any C++ into it.
            ctx.logger()("ndk: no C or C++ sources under ${facet.sourceDirs.joinToString()} — nothing to build")
            removeStaleLibraries(ctx, emptyList())
            return TaskResult.Success
        }

        val toolchain = toolchain() ?: return cannotBuild(ctx, "the NDK plugin has no toolchain on this device")
        val version = when (val status = toolchain.prepare()) {
            is NdkToolchain.Status.Unavailable -> return cannotBuild(ctx, status.reason)
            is NdkToolchain.Status.Ready -> status.version.also { ctx.logger()("ndk: $it") }
        }

        // A library is built for every ABI the module asks for. A program (Run) is built for exactly one: the
        // device's own, because it is started here and nothing else can run. An ABI the toolchain does not know
        // is reported rather than dropped, so the user is not left wondering why the APK lacks a lib directory.
        val buildable = targets(toolchain)
        if (!executable) {
            facet.abis.filter { NdkAbi.byName(it) == null }.forEach {
                ctx.diagnostics.report(
                    BuildDiagnostic(
                        severity = BuildSeverity.WARNING,
                        message = "ndk: skipping unknown ABI '$it' — supported: ${NdkAbi.names.joinToString()}",
                        source = "ndk",
                        location = DiagnosticLocation(module.dir.path),
                    )
                )
            }
        }
        if (buildable.isEmpty()) return cannotBuild(ctx, "no ABI this toolchain can target")
        if (facet.minSdk > NdkToolchain.API_LEVEL) {
            ctx.logger()("ndk: building for API ${NdkToolchain.API_LEVEL}, the newest this toolchain has libraries for (minSdk is ${facet.minSdk}); functions added later are not available")
        }
        if (facet.cmake.isNotEmpty()) return buildCMake(ctx, toolchain, version, buildable)
        removeStaleLibraries(ctx, buildable.flatMap { abi -> listOf(outputFor(abi.abiName)) + prebuilt(abi.abiName).mapNotNull { packagedCopy(it, abi.abiName) } })

        for (abi in buildable) {
            ctx.checkCanceled()
            val result = buildAbi(ctx, toolchain, version, sources, abi)
            if (result != null) return result
            if (!executable) removeLegacyOutput(ctx, abi.abiName)
        }
        return TaskResult.Success
    }

    /**
     * Delete the library an older version of this plugin wrote into `src/main/jniLibs/<abi>/`.
     *
     * Leaving it would not be harmless: the Android merge reads the module's jniLibs before declared build
     * output and keeps the first library of a name, so the stale copy would be packaged and every later
     * change to the C++ would build and never reach the APK.
     */
    private fun removeLegacyOutput(ctx: TaskContext, abi: String) {
        val legacyDir = moduleDir.resolve("src/main/jniLibs")
        if (libDir.normalize() == legacyDir.normalize()) return
        val abiDir = legacyDir.resolve(abi)
        val stale = abiDir.resolve("lib${facet.libraryName}.so")
        if (!Files.isRegularFile(stale)) return
        runCatching {
            Files.delete(stale)
            ctx.logger()("ndk: removed src/main/jniLibs/$abi/${stale.fileName}, which an earlier version of the NDK plugin wrote; native output now goes to ${moduleDir.relativize(libDir)}")
            Files.newDirectoryStream(abiDir).use { if (!it.iterator().hasNext()) Files.delete(abiDir) }
            Files.newDirectoryStream(legacyDir).use { if (!it.iterator().hasNext()) Files.delete(legacyDir) }
        }.onFailure { log.warn("could not remove the stale $stale", it) }
    }

    /**
     * Delete the libraries an earlier configuration of the module left in the build directory, which are those not
     * among [current]: of an ABI it no longer names, or under an older [NdkFacet.libraryName]. Everything there is packaged, so a
     * library this build does not make would ship beside the one it does.
     */
    private fun removeStaleLibraries(ctx: TaskContext, current: List<Path>) {
        // On an old host the output goes to `src/main/jniLibs`, where a library may be the user's own.
        if (executable || writesToSources || !Files.isDirectory(libDir)) return
        val keep = current.toSet() + current.map { it.resolveSibling(CXX_SHARED) }
        val stale = Files.walk(libDir).use { walk -> walk.filter { Files.isRegularFile(it) && it !in keep }.collect(Collectors.toList()) }
        for (file in stale) {
            runCatching { Files.delete(file) }
                .onSuccess { ctx.logger()("ndk: removed ${libDir.relativize(file)}, which this module no longer builds") }
                .onFailure { log.warn("could not remove the stale $file", it) }
        }
    }

    private val writesToSources: Boolean get() = libDir.normalize() == moduleDir.resolve("src/main/jniLibs").normalize()

    /** Compile what changed and link one ABI; null on success, a failure result otherwise. */
    private fun buildAbi(
        ctx: TaskContext,
        toolchain: NdkToolchain,
        version: String,
        sources: List<Path>,
        target: NdkAbi,
    ): TaskResult? {
        val abi = target.abiName
        val objDir = objRoot.resolve(abi)

        val prebuilt = prebuilt(abi)
        prebuilt.firstOrNull { !Files.isRegularFile(it) }?.let {
            return cannotBuild(ctx, "prebuiltLibraries names ${moduleDir.relativize(it)}, which is not there. Add the $abi build of it, or take $abi out of abis")
        }
        prebuilt.firstOrNull { it.fileName == outputFor(abi).fileName }?.let {
            return cannotBuild(ctx, "the prebuilt library ${it.fileName} has the name of the one this module builds")
        }

        // The glue is compiled into the app rather than linked: the NDK ships it as source for exactly that.
        val glue = if (facet.nativeActivity) toolchain.nativeAppGlueDir?.resolve("android_native_app_glue.c") else null
        val flags = listOf(true, false).associateWith { NdkFlags.build(moduleDir, facet, toolchain, cpp = it, target) }
        val units = (sources.map { it to objectKey(it) } +
            listOfNotNull(glue?.takeIf { Files.isRegularFile(it) }?.let { it to "_glue/${it.fileName}" }))
            .map { (source, key) -> (source.extension.lowercase() != "c").let { cpp -> SourceUnit(source, key, cpp, flags.getValue(cpp)) } }

        val reported = HashSet<ClangDiagnostics.Located>()
        val compiled = compile(ctx, toolchain, version, target, objDir, units, reported)
        compiled.failure?.let { return it }
        val linked = link(
            ctx, toolchain, version, target, objDir, compiled, reported, outputFor(abi), program = executable,
            // Linking through the C++ driver is what brings the runtime in, so it follows the sources, not a flag.
            cpp = units.any { it.cpp }, stl = facet.stl, flags = facet.linkerFlags,
            inputs = prebuilt.flatMap { toolchain.prebuiltArguments(it) }, libraries = facet.linkLibraries, watched = prebuilt + linkerFiles(),
        )
        return linked ?: packagePrebuilt(ctx, prebuilt, abi)
    }

    /** Build what the module's CMake script declares, for every one of [abis]. */
    private fun buildCMake(ctx: TaskContext, toolchain: NdkToolchain, version: String, abis: List<NdkAbi>): TaskResult {
        val plans = LinkedHashMap<NdkAbi, CMakePlan>()
        for (abi in abis) {
            ctx.checkCanceled()
            plans[abi] = try {
                planned(toolchain, abi)
            } catch (e: CMakeException) {
                ctx.diagnostics.report(
                    BuildDiagnostic(
                        severity = BuildSeverity.ERROR,
                        message = "CMake: ${e.reason}",
                        source = "ndk",
                        location = DiagnosticLocation(e.file, e.line, 1),
                    )
                )
                return TaskResult.Failed("ndk: ${Paths.get(e.file).fileName}:${e.line}: ${e.reason}")
            }
        }
        plans.values.first().messages.forEach { ctx.logger()("cmake: $it") }
        removeStaleLibraries(ctx, plans.flatMap { (abi, plan) ->
            plan.libraries.map { outputFor(it, abi.abiName) } + prebuilt(plan).mapNotNull { packagedCopy(it, abi.abiName) }
        })
        if (plans.values.all { it.outputs.isEmpty() }) {
            if (executable) return cannotBuild(ctx, "${facet.cmake} declares no program to run")
            ctx.logger()("ndk: ${facet.cmake} declares no shared library, so there is nothing to package")
            return TaskResult.Success
        }
        for ((abi, plan) in plans) buildPlan(ctx, toolchain, version, abi, plan)?.let { return it }
        return TaskResult.Success
    }

    private fun buildPlan(ctx: TaskContext, toolchain: NdkToolchain, version: String, target: NdkAbi, plan: CMakePlan): TaskResult? {
        val abi = target.abiName
        val stl = CMakeModules.stl(facet)
        val targetsDir = objRoot.resolve(abi).resolve("cmake")
        // Each target has its own objects: two can compile one source with different flags.
        fun objectsOf(name: String) = targetsDir.resolve(name.replace(Regex("[^A-Za-z0-9._+-]"), "_"))
        val reported = HashSet<ClangDiagnostics.Located>()
        val compiled = HashMap<String, Compiled>()
        val byName = plan.outputs.associateBy { it.name }

        for (output in plan.outputs) {
            ctx.checkCanceled()
            val objDir = objectsOf(output.name)
            val units = output.units.map { SourceUnit(it.source, objectKey(it.source), it.cpp, NdkFlags.cmake(facet, it.flags, target)) }
            val own = compile(ctx, toolchain, version, target, objDir, units, reported)
            own.failure?.let { return it }
            compiled[output.name] = own
            if (output.kind == CMakeOutputKind.OBJECTS) continue

            val inputs = ArrayList<String>()
            val watched = ArrayList<Path>()
            var changed = own.changed
            for (l in output.links) when (l) {
                is CMakeLink.Objects -> {
                    val part = compiled.getValue(l.name)
                    changed = changed || part.changed
                    watched += part.objects
                    // As in an archive, an object between these is linked only if something refers to it.
                    if (!l.whole) inputs += "-Wl,--start-lib"
                    part.objects.forEach { inputs += it.toString() }
                    if (!l.whole) inputs += "-Wl,--end-lib"
                }
                is CMakeLink.Shared -> outputFor(byName.getValue(l.name), abi).let { watched.add(it); inputs += toolchain.prebuiltArguments(it) }
                is CMakeLink.Prebuilt -> { watched.add(l.path); inputs += toolchain.prebuiltArguments(l.path) }
                is CMakeLink.Argument -> inputs += l.text
            }
            val out = outputFor(output, abi)
            val program = output.kind == CMakeOutputKind.EXECUTABLE
            link(
                ctx, toolchain, version, target, objDir, Compiled(own.objects, changed), reported, out, program, output.cpp, stl,
                flags = output.linkFlags + if (program) emptyList() else listOf("-Wl,-soname,${out.fileName}"),
                inputs = inputs, libraries = emptyList(), watched = watched,
            )?.let { return it }
        }
        if (Files.isDirectory(targetsDir)) {
            // Run and the build have different targets of one script, so only what neither has is left over.
            writeStamp(targetsDir.resolve(if (executable) "run.targets" else "build.targets"), plan.outputs.joinToString("\n") { objectsOf(it.name).fileName.toString() })
            val current = listOf("run.targets", "build.targets").flatMap { readStamp(targetsDir.resolve(it)).orEmpty().lines() }.toSet()
            Files.list(targetsDir).use { it.collect(Collectors.toList()) }
                .filter { Files.isDirectory(it) && it.fileName.toString() !in current }.forEach(::deleteTree)
        }
        return packagePrebuilt(ctx, prebuilt(plan), abi)
    }

    /** One source to compile: [key] is where under the object directory its object goes. */
    private class SourceUnit(val source: Path, val key: String, val cpp: Boolean, val flags: List<String>)

    private class Compiled(val objects: List<Path>, val changed: Boolean, val failure: TaskResult? = null)

    /**
     * The flags [units] are compiled with, as text to compare with the last build's. Those most sources of a language
     * share are there once, so that adding a source does not compile the others again.
     */
    private fun flagsStamp(units: List<SourceUnit>): String = units.groupBy { it.cpp }.toSortedMap().values.joinToString("\n") { language ->
        val groups = language.groupBy { it.flags }
        val common = groups.maxByOrNull { it.value.size }!!.key
        (listOf(common.joinToString("\n")) + language.filter { it.flags != common }.map { it.key + "\n" + it.flags.joinToString("\n") }).joinToString("\n--\n")
    }

    /** Compile what changed of [units] into [objDir]. */
    private fun compile(
        ctx: TaskContext,
        toolchain: NdkToolchain,
        version: String,
        target: NdkAbi,
        objDir: Path,
        units: List<SourceUnit>,
        reported: MutableSet<ClangDiagnostics.Located>,
    ): Compiled {
        // Flags change what every object contains, so a different set of them invalidates all of them. The
        // compiler's version is part of it: an updated plugin brings an updated clang.
        val compileStamp = version + "\n" + flagsStamp(units)
        val compileStampFile = objDir.resolve("compile.stamp")
        if (readStamp(compileStampFile) != compileStamp) {
            deleteTree(objDir)
            Files.createDirectories(objDir)
            // Now, not once everything has compiled: whatever is in here from this point on was made with these
            // flags, so a build that fails or is cancelled part of the way keeps what it finished.
            writeStamp(compileStampFile, compileStamp)
        }

        val stale = units.filter { u ->
            val obj = objDir.resolve("${u.key}.o")
            NativeIncremental.isStale(u.source, obj, depFileFor(obj))
        }
        if (stale.isNotEmpty()) {
            ctx.logger()("ndk: compiling ${stale.size} of ${units.size} source(s) for ${target.abiName}")
            ctx.progress.report(0.0, "Compiling ${stale.first().source.fileName}")
        }
        var done = 0
        var failed: Path? = null
        ToolPool.run(
            stale, ToolPool.workers(), ctx::checkCanceled,
            work = { u, cancellation ->
                val obj = objDir.resolve("${u.key}.o")
                toolchain.compile(u.source, obj, u.cpp, u.flags, depFileFor(obj), target, cancellation)
            },
        ) { u, compiled ->
            done++
            // A real fraction rather than indeterminate: a native build is the slow part of an Android build
            // on a phone, and a bar that moves is the difference between waiting and wondering.
            ctx.progress.report(done.toDouble() / (stale.size + 1), "Compiled ${u.source.fileName}")
            report(ctx, compiled.output, u.source, reported)
            if (!compiled.ok) {
                // A failed compile can leave a partial object behind; without its dependency file the next
                // build treats it as stale either way, but there is no reason to keep it.
                val obj = objDir.resolve("${u.key}.o")
                runCatching { Files.deleteIfExists(obj); Files.deleteIfExists(depFileFor(obj)) }
                ctx.logger()("ndk: failed to compile ${u.source.fileName}")
                if (failed == null) failed = u.source
            }
            failed == null
        }
        failed?.let { return Compiled(emptyList(), true, TaskResult.Failed("ndk: ${it.fileName} did not compile")) }
        val objects = units.map { objDir.resolve("${it.key}.o") }
        removeOrphanObjects(objDir, objects.toSet())
        return Compiled(objects, stale.isNotEmpty())
    }

    /**
     * Link [compiled] into [out], unless it is up to date; null on success. [inputs] follow the objects on the link
     * line, and [watched] are the files besides the objects that a change to has to link again.
     */
    private fun link(
        ctx: TaskContext,
        toolchain: NdkToolchain,
        version: String,
        target: NdkAbi,
        objDir: Path,
        compiled: Compiled,
        reported: MutableSet<ClangDiagnostics.Located>,
        out: Path,
        program: Boolean,
        cpp: Boolean,
        stl: String,
        flags: List<String>,
        inputs: List<String>,
        libraries: List<String>,
        watched: List<Path>,
    ): TaskResult? {
        val abi = target.abiName
        val objects = compiled.objects
        val linkStamp = buildString {
            appendLine(version)
            objects.forEach { appendLine(it.toString()) }
            (flags + inputs + libraries).forEach { appendLine(it) }
            watched.forEach { appendLine(fingerprint(it)) }
            appendLine("cpp=$cpp stl=$stl minSdk=${facet.minSdk}")
        }
        // Separate stamps: linking the program must not make the library look up to date, or the reverse.
        val linkStampFile = objDir.resolve(if (executable) "link-exe.stamp" else "link.stamp")
        if (!NativeIncremental.needsLink(compiled.changed, out, objects, linkStamp, readStamp(linkStampFile))) {
            ctx.logger()("ndk: ${out.fileName} for $abi is up to date")
            return null
        }

        ctx.progress.report(0.95, "Linking ${out.fileName}")
        var link: NdkToolchain.ToolResult? = null
        ToolPool.run(
            listOf(out), workers = 1, ctx::checkCanceled,
            work = { _, cancellation ->
                if (program) toolchain.linkExecutable(objects, out, libraries, cpp, stl, target, facet.minSdk, flags, inputs, moduleDir, cancellation)
                else toolchain.linkShared(objects, out, libraries, cpp, stl, target, facet.minSdk, flags, inputs, moduleDir, cancellation)
            },
        ) { _, result -> link = result; true }
        val linked = link ?: return TaskResult.Failed("ndk: ${out.fileName} did not link")
        report(ctx, linked.output, null, reported)
        if (!linked.ok) {
            runCatching { Files.deleteIfExists(linkStampFile) }
            return TaskResult.Failed("ndk: ${out.fileName} did not link")
        }
        packageCxxRuntime(ctx, toolchain, cpp, stl, out, target)?.let { return it }
        writeStamp(linkStampFile, linkStamp)

        ctx.logger()("ndk: wrote ${out.fileName} (${runCatching { Files.size(out) }.getOrDefault(0L)} bytes) for $abi")
        return null
    }

    /**
     * Put `libc++_shared.so` beside the library when it links against it, since the APK must carry it and
     * nothing else packages it. With any other runtime, a copy this task left there earlier is removed, but
     * only from the build directory: in `src/main/jniLibs` the file may be the user's own.
     */
    private fun packageCxxRuntime(ctx: TaskContext, toolchain: NdkToolchain, cpp: Boolean, stl: String, out: Path, abi: NdkAbi): TaskResult? {
        val target = out.resolveSibling(CXX_SHARED)
        if (cpp && stl == "c++_shared") {
            val runtime = toolchain.sharedCxxRuntime(abi)
                ?: return TaskResult.Failed("ndk: stl = c++_shared, but the toolchain has no $CXX_SHARED for ${abi.abiName}")
            runCatching { Files.copy(runtime, target, StandardCopyOption.REPLACE_EXISTING) }
                .onFailure { return TaskResult.Failed("ndk: could not package $CXX_SHARED: ${it.message}", it) }
            ctx.logger()("ndk: packaged $CXX_SHARED")
        } else if (!writesToSources && stl != "c++_shared") {
            runCatching { Files.deleteIfExists(target) }
        }
        return null
    }

    /** Put the shared libraries among [libraries] beside the module's own, for the APK or for Run to find. */
    private fun packagePrebuilt(ctx: TaskContext, libraries: List<Path>, abi: String): TaskResult? {
        for (library in libraries) {
            val copy = packagedCopy(library, abi) ?: continue
            if (copy == library) continue
            if (Files.isRegularFile(copy) && Files.size(copy) == Files.size(library) &&
                NativeIncremental.modified(copy) == NativeIncremental.modified(library)
            ) continue
            runCatching {
                Files.copy(library, copy, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.COPY_ATTRIBUTES)
            }.onFailure { return TaskResult.Failed("ndk: could not package ${library.fileName}: ${it.message}", it) }
            ctx.logger()("ndk: packaged ${library.fileName}")
        }
        return null
    }

    private fun depFileFor(obj: Path): Path = obj.resolveSibling(obj.fileName.toString() + ".d")

    /**
     * Where under the object directory [source]'s object goes: its path inside the module. A source directory
     * outside the module (`../shared`) would climb out of the build directory, so `..` becomes `__`.
     */
    private fun objectKey(source: Path): String =
        moduleDir.relativize(source).toString().replace('\\', '/').split('/')
            .joinToString("/") { if (it == "..") "__" else it }

    /** Drop the objects of sources that were deleted or renamed, so they stop being linked in. */
    private fun removeOrphanObjects(objDir: Path, keep: Set<Path>) {
        Files.walk(objDir).use { walk ->
            walk.filter { Files.isRegularFile(it) && it.fileName.toString().endsWith(".o") && it !in keep }
                .collect(Collectors.toList())
        }.forEach { obj ->
            runCatching { Files.deleteIfExists(obj); Files.deleteIfExists(depFileFor(obj)) }
        }
    }

    private fun readStamp(file: Path): String? = runCatching { String(Files.readAllBytes(file)) }.getOrNull()

    private fun writeStamp(file: Path, text: String) {
        runCatching { Files.write(file, text.toByteArray()) }.onFailure { log.warn("could not write $file", it) }
    }

    /**
     * Surface the compiler's own output as structured diagnostics, each in the file and on the line clang named,
     * which for an error in a header is the header. [seen] holds what this ABI's build already reported: every
     * source that includes a broken header prints the same error.
     */
    private fun report(ctx: TaskContext, output: String, source: Path?, seen: MutableSet<ClangDiagnostics.Located>) {
        if (output.isBlank()) return
        val parsed = if (source == null) emptyList() else runCatching { ClangDiagnostics.parseLocated(output) }.getOrDefault(emptyList())
        if (parsed.isEmpty()) {
            // Nothing parseable: the linker's output, or a failure about the toolchain rather than the code.
            output.lineSequence().filter { it.isNotBlank() }.forEach { ctx.logger()("ndk: $it") }
            return
        }
        for (d in parsed) {
            if (!seen.add(d)) continue
            ctx.diagnostics.report(
                BuildDiagnostic(
                    severity = when (d.severity) {
                        Severity.ERROR -> BuildSeverity.ERROR
                        Severity.WARNING -> BuildSeverity.WARNING
                        else -> BuildSeverity.INFO
                    },
                    message = d.message,
                    kind = DiagnosticKind.COMPILER,
                    source = "ndk",
                    // The compiler ran in the source's directory, which a relative `-I` is named from.
                    location = DiagnosticLocation(source!!.resolveSibling(d.path).normalize().toString(), d.line, d.column),
                )
            )
        }
    }

    /**
     * Fail the build: the module has C or C++ and none of it can be compiled here. An APK without the library
     * would install and then crash in `System.loadLibrary`, a long way from the reason.
     */
    private fun cannotBuild(ctx: TaskContext, why: String): TaskResult {
        log.warn("ndk: cannot build the native code: $why")
        ctx.diagnostics.report(
            BuildDiagnostic(
                severity = BuildSeverity.ERROR,
                message = "ndk: cannot build this module's native code: $why",
                source = "ndk",
                location = DiagnosticLocation(module.dir.path),
            )
        )
        return TaskResult.Failed("ndk: $why")
    }

    private companion object {
        val SOURCE_EXTENSIONS = setOf("c", "cc", "cpp", "cxx", "c++")
        val HEADER_EXTENSIONS = setOf("h", "hh", "hpp", "hxx", "inl")
        const val CXX_SHARED = "libc++_shared.so"
        const val PLAN_LIFE_NS = 10_000_000_000L
    }
}
