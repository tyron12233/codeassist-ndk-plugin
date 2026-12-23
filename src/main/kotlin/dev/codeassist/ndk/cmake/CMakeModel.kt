package dev.codeassist.ndk.cmake

import java.nio.file.Path

internal enum class TargetKind { SHARED, STATIC, OBJECT, INTERFACE, EXECUTABLE }

/** A value with who sees it: the target itself, and whoever links the target. */
internal class Scoped<T>(val value: T, val own: Boolean, val users: Boolean)

/** A directory's settings, which its targets and its subdirectories start from. */
internal class CMakeDirectory(val source: Path, val binary: Path, parent: CMakeDirectory?) {
    val parentSource: String = parent?.source?.toString().orEmpty()
    val includes: MutableList<String> = ArrayList(parent?.includes.orEmpty())
    val definitions: MutableList<String> = ArrayList(parent?.definitions.orEmpty())
    val options: MutableList<String> = ArrayList(parent?.options.orEmpty())
    val linkOptions: MutableList<String> = ArrayList(parent?.linkOptions.orEmpty())
    val linkDirectories: MutableList<String> = ArrayList(parent?.linkDirectories.orEmpty())
    val linkLibraries: MutableList<String> = ArrayList(parent?.linkLibraries.orEmpty())
    val system: MutableSet<String> = HashSet(parent?.system.orEmpty())
    val targets = ArrayList<CMakeTarget>()
    var excluded: Boolean = parent?.excluded ?: false
    /** Read once the directory has run to its end, as CMake reads `CMAKE_CXX_FLAGS` and its like. */
    lateinit var variables: CMakeScope
}

/** A target as the script declared it; [CMakeProject] works out what it compiles and links. */
internal class CMakeTarget(val name: String, val kind: TargetKind, val imported: Boolean, val directory: CMakeDirectory, val file: String, val line: Int) {
    val sources = ArrayList<Scoped<String>>()
    val includes = ArrayList<Scoped<String>>()
    val definitions = ArrayList<Scoped<String>>()
    val options = ArrayList<Scoped<String>>()
    val linkOptions = ArrayList<Scoped<String>>()
    val linkDirectories = ArrayList<Scoped<String>>()
    val links = ArrayList<Scoped<String>>()
    val precompiled = ArrayList<Scoped<String>>()
    /** The [includes] whose headers are somebody else's: clang reports no warnings from them. */
    val system = HashSet<String>()
    var excluded = false
    val properties = HashMap<String, String>()
}

/** Variables, with the enclosing scope a function or a subdirectory was entered from. */
internal class CMakeScope(val parent: CMakeScope?) {
    private val values = HashMap<String, String?>()

    operator fun get(name: String): String? = if (name in values) values[name] else parent?.get(name)
    fun has(name: String): Boolean = name in values
    fun remove(name: String) { values.remove(name) }
    operator fun set(name: String, value: String?) { values[name] = value }
}

/** One source to compile, and the flags the script gives it. */
data class CMakeUnit(val source: Path, val cpp: Boolean, val flags: List<String>)

/** Flags given to single files with `set_source_files_properties`. */
internal class SourceSettings {
    val options = ArrayList<String>()
    val definitions = ArrayList<String>()
    val includes = ArrayList<String>()
    var language: String? = null
    var headerOnly = false
    var withoutPrecompiled = false
}

/** What goes on a link line, in order. */
sealed interface CMakeLink {
    /** The objects of another output of the plan. [whole] takes all of them, not only those something refers to. */
    data class Objects(val name: String, val whole: Boolean) : CMakeLink
    /** A shared library of the plan. */
    data class Shared(val name: String) : CMakeLink
    data class Argument(val text: String) : CMakeLink
    /** A library that is already built. A shared one has to be packaged with the app. */
    data class Prebuilt(val path: Path) : CMakeLink
}

/** What becomes of an output's objects. Those of a static library go straight into what links it. */
enum class CMakeOutputKind { SHARED, EXECUTABLE, OBJECTS }

/** One target, ready to build. [fileName], [links] and [linkFlags] matter to the kinds that are linked. */
data class CMakeOutput(
    val name: String,
    val fileName: String,
    val kind: CMakeOutputKind,
    val units: List<CMakeUnit>,
    val links: List<CMakeLink>,
    val linkFlags: List<String>,
    /** Whether anything in it is C++, so that the C++ runtime is linked. */
    val cpp: Boolean,
)

/** What a script comes to for one ABI: its outputs with every dependency before what needs it, and the scripts read. */
data class CMakePlan(val outputs: List<CMakeOutput>, val scripts: List<Path>, val messages: List<String>) {
    val libraries: List<CMakeOutput> get() = outputs.filter { it.kind == CMakeOutputKind.SHARED }
    val programs: List<CMakeOutput> get() = outputs.filter { it.kind == CMakeOutputKind.EXECUTABLE }

    /** [roots] and everything they are linked from, each after what it needs. */
    fun neededBy(roots: List<CMakeOutput>): List<CMakeOutput> {
        val names = HashSet<String>()
        val byName = outputs.associateBy { it.name }
        fun visit(o: CMakeOutput) {
            if (!names.add(o.name)) return
            for (l in o.links) when (l) {
                is CMakeLink.Objects -> visit(byName.getValue(l.name))
                is CMakeLink.Shared -> visit(byName.getValue(l.name))
                else -> {}
            }
        }
        roots.forEach(::visit)
        return outputs.filter { it.name in names }
    }
}

/** A program for the compiler to try. [link] is null when compiling it is enough. */
data class CMakeQuestion(val source: String, val cpp: Boolean, val flags: List<String>, val link: List<String>?)

/** What the plugin knows and a script asks for. */
data class CMakeSettings(
    val script: Path,
    val binaryDir: Path,
    val abi: String,
    val is64Bit: Boolean,
    val processor: String,
    val apiLevel: Int,
    val stl: String,
    /** `-DNAME=value` settings, by name; they win over a script's defaults as on CMake's command line. */
    val definitions: Map<String, String> = emptyMap(),
    /** The packaged `native_app_glue`, which scripts look for inside the NDK. */
    val glueDir: Path? = null,
    val sysroot: Path? = null,
    /** Where the compiler keeps its own headers. */
    val compilerIncludes: Path? = null,
    val optimization: String = "-O2",
    /** Whether the toolchain has `libatomic`, which the NDK links everything with. */
    val atomic: Boolean = false,
    /** Whether a small program compiles, and links when it is given libraries; for `check_symbol_exists` and its like. */
    val compiler: ((CMakeQuestion) -> Boolean)? = null,
)
