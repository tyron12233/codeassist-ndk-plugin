package dev.codeassist.ndk.cmake

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * Reads a CMake project into a [CMakePlan]: which files are compiled with which flags, and what is linked from
 * them. The plugin's own build carries the plan out, so neither CMake nor ninja has to exist on the device.
 */
object CMakeProject {

    /**
     * The plan of [settings]'s script, or a [CMakeException] at the line that cannot be followed. Without
     * [programs] the ones it declares are left out, and so is anything only they need.
     */
    fun read(settings: CMakeSettings, programs: Boolean = true): CMakePlan {
        val run = CMakeInterpreter(settings)
        run.run()
        return CMakePlanner(settings, run).plan(programs)
    }

    internal val COMPILED = setOf("c", "cc", "cpp", "cxx", "c++", "s", "asm")

    /** A flags string as a shell would split it. */
    internal fun words(text: String): List<String> {
        val out = ArrayList<String>()
        val word = StringBuilder()
        var open = false
        var quote: Char? = null
        var i = 0
        while (i < text.length) {
            val c = text[i++]
            when {
                quote != null -> if (c == quote) quote = null else if (c == '\\' && quote == '"' && i < text.length) word.append(text[i++]) else word.append(c)
                c == '"' || c == '\'' -> { quote = c; open = true }
                c == '\\' && i < text.length -> { word.append(text[i++]); open = true }
                c.isWhitespace() -> { if (open) out += word.toString(); word.setLength(0); open = false }
                else -> { word.append(c); open = true }
            }
        }
        if (open) out += word.toString()
        return out
    }
}

/** Turns the targets a script declared into outputs, resolving what each one takes from those it links. */
internal class CMakePlanner(private val settings: CMakeSettings, private val run: CMakeInterpreter) {

    private val outputs = LinkedHashMap<String, CMakeOutput>()
    private val building = HashSet<String>()

    fun plan(programs: Boolean): CMakePlan {
        for (t in run.targets.values) {
            if (t.imported || t.excluded) continue
            if (t.kind == TargetKind.SHARED || (programs && t.kind == TargetKind.EXECUTABLE)) output(t)
        }
        outputs.values.filter { it.kind == CMakeOutputKind.SHARED }.groupBy { it.fileName }.values.firstOrNull { it.size > 1 }?.let { same ->
            error(run.find(same[1].name)!!, "builds ${same[1].fileName}, and so does ${same[0].name}")
        }
        return CMakePlan(outputs.values.toList(), run.scripts.toList(), run.messages)
    }

    private fun output(t: CMakeTarget): CMakeOutput {
        outputs[t.name]?.let { return it }
        if (!building.add(t.name)) error(t, "links itself through the targets it links")
        val kind = when (t.kind) {
            TargetKind.SHARED -> CMakeOutputKind.SHARED
            TargetKind.EXECUTABLE -> CMakeOutputKind.EXECUTABLE
            else -> CMakeOutputKind.OBJECTS
        }
        val units = units(t)
        val links = if (kind == CMakeOutputKind.OBJECTS) emptyList() else links(t)
        val base = property(t, when (t.kind) { TargetKind.SHARED -> "LIBRARY"; TargetKind.EXECUTABLE -> "RUNTIME"; else -> "ARCHIVE" } + "_OUTPUT_NAME") ?: property(t, "OUTPUT_NAME") ?: t.name
        val result = CMakeOutput(
            name = t.name,
            fileName = when (kind) {
                CMakeOutputKind.SHARED -> (t.properties["PREFIX"] ?: "lib") + base + (t.properties["SUFFIX"] ?: ".so")
                else -> base
            },
            kind = kind,
            units = units,
            links = links,
            linkFlags = if (kind == CMakeOutputKind.OBJECTS) emptyList() else linkFlags(t),
            cpp = units.any { it.cpp } || links.any { it is CMakeLink.Objects && outputs.getValue(it.name).cpp },
        )
        if (kind != CMakeOutputKind.OBJECTS && units.isEmpty() && links.none { it is CMakeLink.Objects }) error(t, "has no sources")
        building -= t.name
        outputs[t.name] = result
        return result
    }

    // ---- Compiling --------------------------------------------------------------------------------------

    private fun units(t: CMakeTarget): List<CMakeUnit> {
        val closure = closure(t)
        val sources = t.sources.filter { it.own }.map { it.value } + closure.flatMap { l -> l.sources.filter { it.users }.map { it.value } }
        val files = LinkedHashSet<Path>()
        for (s in sources.flatMap { items(it, t, null) }) {
            val file = Paths.get(s)
            if (!file.isAbsolute) { files.add(t.directory.source.resolve(file).normalize()); continue }
            files.add(file)
        }
        val flags = HashMap<Boolean, List<String>>()
        return files.mapNotNull { file ->
            val own = run.sourceSettings[file.toString()]
            val extension = file.fileName.toString().substringAfterLast('.', "").lowercase()
            if (own?.headerOnly == true || (extension !in CMakeProject.COMPILED && own?.language == null)) return@mapNotNull null
            if (!Files.isRegularFile(file)) error(t, "names the source $file, which is not there")
            val assembly = extension == "s" || extension == "asm"
            val cpp = own?.language?.let { it == "CXX" } ?: (extension != "c" && !assembly)
            val all = flags.getOrPut(cpp) { compileFlags(t, closure, cpp) }
            val first = if (assembly || own?.withoutPrecompiled == true) emptyList() else
                (t.precompiled.filter { it.own } + closure.flatMap { l -> l.precompiled.filter { it.users } })
                    .flatMap { items(it.value, t, cpp) }.distinct().flatMap { listOf("-include", it) }
            CMakeUnit(
                file, cpp,
                (if (assembly) all.filter { !it.startsWith("-std=") } else all) + first + listOfNotNull("-x".takeIf { own?.language != null && !assembly }, (if (cpp) "c++" else "c").takeIf { own?.language != null && !assembly }) +
                    own?.definitions.orEmpty().flatMap { items(it, t, cpp) }.map { "-D$it" } +
                    own?.includes.orEmpty().flatMap { items(it, t, cpp) }.map { "-I$it" } +
                    own?.options.orEmpty().flatMap { options(it, t, cpp) },
            )
        }
    }

    private fun compileFlags(t: CMakeTarget, closure: List<CMakeTarget>, cpp: Boolean): List<String> {
        val language = if (cpp) "CXX" else "C"
        val definitions = LinkedHashSet<String>()
        if (t.kind == TargetKind.SHARED) definitions += property(t, "DEFINE_SYMBOL") ?: t.name.replace(Regex("[^A-Za-z0-9_]"), "_") + "_EXPORTS"
        val includes = LinkedHashMap<String, Boolean>()
        val options = LinkedHashSet<String>()
        val shell = ArrayList<List<String>>()
        fun add(from: CMakeTarget, wanted: (Scoped<String>) -> Boolean) {
            from.definitions.filter(wanted).forEach { d -> definitions += items(d.value, t, cpp).map { it.removePrefix("-D") } }
            from.includes.filter(wanted).forEach { i ->
                items(i.value, t, cpp).forEach { d ->
                    val dir = t.directory.source.resolve(d).normalize().toString()
                    val system = i.value in from.system || (from.imported && from !== t)
                    includes[dir] = (includes[dir] ?: false) || system
                }
            }
            from.options.filter(wanted).forEach { o ->
                if (o.value.startsWith("SHELL:")) shell += options(o.value, t, cpp) else options += options(o.value, t, cpp)
            }
        }
        t.directory.definitions.forEach { d -> definitions += items(d, t, cpp) }
        add(t) { it.own }
        closure.forEach { l -> add(l) { it.users } }

        val features = options.filter { it.startsWith(CMakeInterpreter.FEATURE_STD) }
        options -= features.toSet()
        return buildList {
            add("-DANDROID"); add("-ffunction-sections"); add("-fdata-sections")
            definitions.forEach { add("-D$it") }
            includes.forEach { (dir, system) -> if (system) { add("-isystem"); add(dir) } else add("-I$dir") }
            addAll(CMakeProject.words(t.directory.variables["CMAKE_${language}_FLAGS"] ?: run.cached("CMAKE_${language}_FLAGS")))
            val type = (t.directory.variables["CMAKE_BUILD_TYPE"] ?: run.cached("CMAKE_BUILD_TYPE")).uppercase()
            if (type.isNotEmpty()) addAll(CMakeProject.words(t.directory.variables["CMAKE_${language}_FLAGS_$type"] ?: run.cached("CMAKE_${language}_FLAGS_$type")))
            add("-fPIC")
            property(t, "${language}_VISIBILITY_PRESET")?.let { add("-fvisibility=$it") }
            if (cpp && truthy(property(t, "VISIBILITY_INLINES_HIDDEN"))) add("-fvisibility-inlines-hidden")
            addAll(options)
            shell.forEach { addAll(it) }
            standard(t, language, features)?.let { add(it) }
        }
    }

    /**
     * The `-std` a target's settings come to, or null for the compiler's own default. A required feature
     * (`cxx_std_20`) only raises it: clang already compiles C and C++ to the 17 standards.
     */
    private fun standard(t: CMakeTarget, language: String, features: List<String>): String? {
        val asked = property(t, "${language}_STANDARD")?.toIntOrNull()
        val gnu = property(t, "${language}_EXTENSIONS")?.let(::truthy) ?: true
        val needed = features.mapNotNull { f -> f.removePrefix(CMakeInterpreter.FEATURE_STD).split(':').takeIf { it[0] == language }?.get(1)?.toIntOrNull() }
        fun age(n: Int) = if (n >= 90) n - 100 else n
        val chosen = (needed + listOfNotNull(asked)).maxByOrNull(::age) ?: return if (gnu) null else "-std=${prefix(language, false)}17"
        if (asked == null && age(chosen) <= 17) return if (gnu) null else "-std=${prefix(language, false)}17"
        if (gnu && chosen == 17 && language == "CXX") return null
        return "-std=${prefix(language, gnu)}${if (chosen == 98 && language == "CXX") "98" else "%02d".format(java.util.Locale.ROOT, chosen)}"
    }

    private fun prefix(language: String, gnu: Boolean) = (if (gnu) "gnu" else "c") + if (language == "CXX") "++" else ""

    // ---- Linking ----------------------------------------------------------------------------------------

    /**
     * The targets whose usage requirements reach [t]: what it links itself, and what those pass on. A static
     * library's private links are not among them; they matter to the link alone, see [links].
     */
    private fun closure(t: CMakeTarget): List<CMakeTarget> {
        val seen = LinkedHashSet<CMakeTarget>()
        fun visit(from: CMakeTarget, wanted: (Scoped<String>) -> Boolean) {
            for (l in from.links.filter(wanted)) for (name in items(l.value, t, null)) {
                if (name.startsWith(LINK_ONLY)) continue
                val target = run.find(name) ?: continue
                if (target !== t && seen.add(target)) visit(target) { it.users }
            }
        }
        visit(t) { it.own }
        return seen.toList()
    }

    /** The link line of [t]: what it names in the order it names it, and after that what those need. */
    private fun links(t: CMakeTarget): List<CMakeLink> {
        class Item(val link: CMakeLink, val from: CMakeTarget?)
        val items = ArrayList<Item>()
        val expanded = HashSet<CMakeTarget>()
        var level: List<Pair<CMakeTarget, (Scoped<String>) -> Boolean>> = listOf(t to { l: Scoped<String> -> l.own })
        while (level.isNotEmpty()) {
            val next = ArrayList<Pair<CMakeTarget, (Scoped<String>) -> Boolean>>()
            for ((from, wanted) in level) {
                var whole = false
                for (l in from.links.filter(wanted)) for (raw in items(l.value, t, null)) {
                    val name = raw.removePrefix(LINK_ONLY)
                    val target = run.find(name)
                    if (target == null) {
                        if (name == "-Wl,--whole-archive") whole = true
                        if (name == "-Wl,--no-whole-archive") whole = false
                        argument(from, name).forEach { items += Item(it, null) }
                        continue
                    }
                    if (target === t) continue
                    if (target.kind == TargetKind.EXECUTABLE) error(from, "links ${target.name}, which is a program")
                    if (target.imported) imported(target)?.let { items += Item(it, target) }
                    else when (target.kind) {
                        TargetKind.SHARED -> { output(target); items += Item(CMakeLink.Shared(target.name), target) }
                        TargetKind.STATIC -> { output(target); items += Item(CMakeLink.Objects(target.name, whole), target) }
                        // Its objects belong to the target that names it, and reach no further.
                        TargetKind.OBJECT -> if (from === t) { output(target); items += Item(CMakeLink.Objects(target.name, whole = true), target) }
                        else -> {}
                    }
                    if (expanded.add(target)) next += when {
                        // A static library is not linked by itself, so everything it links falls to its user.
                        target.kind == TargetKind.STATIC && !target.imported -> target to { _: Scoped<String> -> true }
                        else -> target to { l: Scoped<String> -> l.users }
                    }
                }
            }
            level = next
        }
        for (x in objectsIn(t)) items += Item(CMakeLink.Objects(x, whole = true), null)

        // The NDK links these into everything; the C++ driver would bring in only the first, and the C one neither.
        items += Item(CMakeLink.Argument("-latomic"), null)
        items += Item(CMakeLink.Argument("-lm"), null)
        if (!settings.atomic) items.removeAll { it.link == CMakeLink.Argument("-latomic") }

        val whole = items.mapNotNull { (it.link as? CMakeLink.Objects)?.takeIf(CMakeLink.Objects::whole)?.name }.toSet()
        val seen = HashSet<Any>()
        return items.map { it.link }.filter { l ->
            when (l) {
                is CMakeLink.Objects -> (l.whole || l.name !in whole) && seen.add(l)
                is CMakeLink.Shared, is CMakeLink.Prebuilt -> seen.add(l)
                // Flags may be there twice for a reason: --whole-archive opens and closes.
                is CMakeLink.Argument -> !l.text.startsWith("-l") || seen.add(l)
            }
        }
    }

    /** Object libraries [t] takes in through `$<TARGET_OBJECTS:name>` among its sources. */
    private fun objectsIn(t: CMakeTarget): List<String> =
        t.sources.mapNotNull { s -> OBJECTS_OF.matchEntire(s.value)?.groupValues?.get(1) }.map { name ->
            val target = run.find(name) ?: error(t, "takes the objects of $name, which is not a target")
            output(target).name
        }

    private fun argument(t: CMakeTarget, name: String): List<CMakeLink> = when {
        name == "-Wl,--whole-archive" || name == "-Wl,--no-whole-archive" -> listOf(CMakeLink.Argument(name))
        name.startsWith("-") -> CMakeProject.words(name).map { CMakeLink.Argument(it) }
        "::" in name -> error(t, "links $name, which no script here declares")
        '/' in name -> {
            val file = t.directory.source.resolve(name).normalize()
            if (!Files.isRegularFile(file)) error(t, "links $file, which is not there")
            listOf(if (file.toString().endsWith(".o")) CMakeLink.Argument(file.toString()) else CMakeLink.Prebuilt(file))
        }
        else -> listOf(CMakeLink.Argument("-l" + if (name.startsWith("lib") && (name.endsWith(".a") || name.endsWith(".so"))) name.substring(3).substringBeforeLast('.') else name))
    }

    private fun imported(t: CMakeTarget): CMakeLink? {
        if (t.kind == TargetKind.INTERFACE) return null
        val location = property(t, "IMPORTED_LOCATION") ?: property(t, "IMPORTED_LOCATION_RELEASE") ?: property(t, "IMPORTED_LOCATION_NOCONFIG")
            ?: error(t, "is imported but has no IMPORTED_LOCATION")
        val file = t.directory.source.resolve(location).normalize()
        if (!Files.isRegularFile(file)) error(t, "is imported from $file, which is not there")
        return CMakeLink.Prebuilt(file)
    }

    private fun linkFlags(t: CMakeTarget): List<String> {
        val closure = closure(t)
        val kind = if (t.kind == TargetKind.SHARED) "SHARED" else "EXE"
        fun of(pick: (CMakeTarget) -> List<Scoped<String>>): List<String> =
            pick(t).filter { it.own }.map { it.value } + closure.flatMap { l -> pick(l).filter { it.users }.map { it.value } }
        return buildList {
            add("-Wl,--gc-sections")
            addAll(CMakeProject.words(t.directory.variables["CMAKE_${kind}_LINKER_FLAGS"] ?: run.cached("CMAKE_${kind}_LINKER_FLAGS")))
            of { it.linkOptions }.distinct().forEach { o -> addAll(options(o, t, null)) }
            of { it.linkDirectories }.distinct().forEach { d -> items(d, t, null).forEach { add("-L$it") } }
        }
    }

    // ---- Values -----------------------------------------------------------------------------------------

    private fun property(t: CMakeTarget, name: String): String? =
        t.properties[name]?.let { items(it, t, null).joinToString(";") }?.takeIf { it.isNotEmpty() }

    private fun truthy(value: String?): Boolean = value != null && value.uppercase() !in setOf("", "0", "OFF", "NO", "FALSE", "N")

    /** [value] with its generator expressions worked out, as the list it then is. */
    private fun items(value: String, t: CMakeTarget, cpp: Boolean?): List<String> {
        if (OBJECTS_OF.matches(value)) return emptyList()
        return (if ("$<" in value) GeneratorExpression(value, t, cpp).value() else value).split(';').filter { it.isNotEmpty() }
    }

    private fun options(value: String, t: CMakeTarget, cpp: Boolean?): List<String> = items(value, t, cpp).flatMap { o ->
        when {
            o.startsWith("SHELL:") -> CMakeProject.words(o.removePrefix("SHELL:"))
            o.startsWith("LINKER:") -> listOf("-Wl," + o.removePrefix("LINKER:"))
            else -> listOf(o)
        }
    }

    private fun error(t: CMakeTarget, why: String): Nothing =
        throw CMakeException(t.file, t.line, "${t.name} $why")

    /** `$<...>`: evaluated for one target and language, as CMake does when it writes the build. */
    private inner class GeneratorExpression(private val text: String, private val t: CMakeTarget, private val cpp: Boolean?) {
        private var i = 0

        fun value(): String = until("")

        private fun until(stops: String): String {
            val sb = StringBuilder()
            while (i < text.length) {
                if (text.startsWith("$<", i)) { i += 2; sb.append(expression()); continue }
                if (text[i] in stops) return sb.toString()
                sb.append(text[i++])
            }
            if (stops.isNotEmpty()) error(t, "has the unfinished expression $text")
            return sb.toString()
        }

        private fun expression(): String {
            val name = until(":>")
            if (text[i] == '>') { i++; return constant(name) }
            i++
            // The text of a condition may hold commas; everything else takes them as separators.
            if (name == "0" || name == "1" || name in WHOLE) {
                val body = until(">")
                i++
                return if (name == "0") "" else apply(name, listOf(body))
            }
            val arguments = ArrayList<String>()
            while (true) {
                arguments += until(",>")
                if (text[i++] == '>') return apply(name, arguments)
            }
        }

        private fun constant(name: String): String = when (name) {
            "CONFIG" -> type()
            "PLATFORM_ID" -> "Android"
            "C_COMPILER_ID", "CXX_COMPILER_ID" -> "Clang"
            "C_COMPILER_VERSION", "CXX_COMPILER_VERSION" -> "18.1.8"
            "COMPILE_LANGUAGE" -> if (cpp == true) "CXX" else "C"
            "ANGLE-R" -> ">"
            "COMMA" -> ","
            "SEMICOLON" -> ";"
            "INSTALL_PREFIX" -> ""
            else -> unsupported(name)
        }

        private fun type() = t.directory.variables["CMAKE_BUILD_TYPE"] ?: run.cached("CMAKE_BUILD_TYPE")

        private fun bool(b: Boolean) = if (b) "1" else "0"

        private fun apply(name: String, a: List<String>): String = when (name) {
            "1" -> a[0]
            "BUILD_INTERFACE", "BUILD_LOCAL_INTERFACE", "GENEX_EVAL", "HOST_LINK", "COMPILE_ONLY" -> a[0]
            "INSTALL_INTERFACE", "DEVICE_LINK" -> ""
            "LINK_ONLY" -> LINK_ONLY + a[0]
            "NOT" -> bool(a[0] != "1")
            "AND" -> bool(a.all { it == "1" })
            "OR" -> bool(a.any { it == "1" })
            "BOOL" -> bool(truthy(a[0]) && !a[0].uppercase().endsWith("NOTFOUND") && a[0].uppercase() != "IGNORE")
            "IF" -> if (a[0] == "1") a[1] else a.getOrElse(2) { "" }
            "STREQUAL" -> bool(a[0] == a[1])
            "EQUAL" -> bool(a[0].toLongOrNull() == a[1].toLongOrNull())
            "IN_LIST" -> bool(a[0] in a[1].split(';'))
            "VERSION_LESS" -> bool(run.compareVersions(a[0], a[1]) < 0)
            "VERSION_GREATER" -> bool(run.compareVersions(a[0], a[1]) > 0)
            "VERSION_EQUAL" -> bool(run.compareVersions(a[0], a[1]) == 0)
            "VERSION_LESS_EQUAL" -> bool(run.compareVersions(a[0], a[1]) <= 0)
            "VERSION_GREATER_EQUAL" -> bool(run.compareVersions(a[0], a[1]) >= 0)
            "LOWER_CASE" -> a[0].lowercase()
            "UPPER_CASE" -> a[0].uppercase()
            "JOIN" -> a[0].split(';').joinToString(a[1])
            "CONFIG" -> bool(a.any { it.equals(type(), ignoreCase = true) })
            "PLATFORM_ID" -> bool("Android" in a)
            "C_COMPILER_ID", "CXX_COMPILER_ID" -> bool("Clang" in a)
            "COMPILE_LANGUAGE" -> bool((if (cpp == true) "CXX" else "C") in a)
            "COMPILE_LANG_AND_ID" -> bool(a[0] == (if (cpp == true) "CXX" else "C") && "Clang" in a.drop(1))
            "LINK_LANGUAGE" -> bool("CXX" in a)
            "TARGET_EXISTS" -> bool(run.find(a[0]) != null)
            "TARGET_NAME" -> a[0]
            "TARGET_NAME_IF_EXISTS" -> if (run.find(a[0]) != null) a[0] else ""
            else -> unsupported(name)
        }

        private fun unsupported(name: String): Nothing = error(t, "uses $<$name>, which is not supported")
    }

    private companion object {
        /** Marks a library that is linked without its include directories and definitions. */
        const val LINK_ONLY = "link-only:"
        val OBJECTS_OF = Regex("\\$<TARGET_OBJECTS:([^>]+)>")
        val WHOLE = setOf("BUILD_INTERFACE", "BUILD_LOCAL_INTERFACE", "INSTALL_INTERFACE", "GENEX_EVAL", "LINK_ONLY", "HOST_LINK", "DEVICE_LINK", "COMPILE_ONLY", "LOWER_CASE", "UPPER_CASE", "BOOL")
    }
}
