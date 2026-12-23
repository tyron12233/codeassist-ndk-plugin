package dev.codeassist.ndk.cmake

import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.stream.Collectors

/**
 * Runs a project's CMake scripts and collects the targets they declare.
 *
 * It reads the part of the language that says what to compile and link. A command that would need CMake itself
 * (running programs, downloading, generating sources) is an error naming the command, never skipped: a build that
 * ignored one would fail later, or worse succeed, for a reason nobody could see.
 */
internal class CMakeInterpreter(private val settings: CMakeSettings) {

    val targets = LinkedHashMap<String, CMakeTarget>()
    val aliases = HashMap<String, String>()
    val scripts = LinkedHashSet<Path>()
    val messages = ArrayList<String>()

    private class Function(val parameters: List<String>, val body: List<CMakeCommand>, val macro: Boolean)
    private class Return : RuntimeException(null, null, false, false)
    private class Break : RuntimeException(null, null, false, false)
    private class Continue : RuntimeException(null, null, false, false)

    private val functions = HashMap<String, Function>()
    private val cache = HashMap<String, String>()
    private val guarded = HashSet<Path>()
    private lateinit var scope: CMakeScope
    private lateinit var directory: CMakeDirectory
    private lateinit var at: CMakeCommand
    private var depth = 0
    private var excludeNext = false
    private val globals = HashMap<String, String>()
    val sourceSettings = HashMap<String, SourceSettings>()
    private val checkStates = ArrayList<Map<String, String?>>()
    private var steps = 0

    private val root: Path = settings.script.parent

    fun run() {
        cache.putAll(settings.definitions)
        val top = CMakeScope(null)
        for ((k, v) in builtIns()) if (k !in cache) top[k] = v
        runDirectory(settings.script, root, settings.binaryDir, null, top)
        flush()
    }

    private fun builtIns(): Map<String, String> = mapOf(
        "ANDROID" to "1", "UNIX" to "1", "CMAKE_VERSION" to "3.22.1",
        "CMAKE_MAJOR_VERSION" to "3", "CMAKE_MINOR_VERSION" to "22", "CMAKE_PATCH_VERSION" to "1",
        "CMAKE_SYSTEM_NAME" to "Android", "CMAKE_SYSTEM_VERSION" to "${settings.apiLevel}",
        "CMAKE_SYSTEM_PROCESSOR" to settings.processor, "CMAKE_CROSSCOMPILING" to "TRUE",
        "CMAKE_HOST_SYSTEM_NAME" to "Android",
        "ANDROID_ABI" to settings.abi, "CMAKE_ANDROID_ARCH_ABI" to settings.abi,
        "ANDROID_PLATFORM" to "android-${settings.apiLevel}", "ANDROID_PLATFORM_LEVEL" to "${settings.apiLevel}",
        "ANDROID_NATIVE_API_LEVEL" to "${settings.apiLevel}", "ANDROID_STL" to settings.stl,
        "ANDROID_NDK" to NDK, "CMAKE_ANDROID_NDK" to NDK,
        "CMAKE_SYSROOT" to settings.sysroot?.toString().orEmpty(),
        "CMAKE_SIZEOF_VOID_P" to if (settings.is64Bit) "8" else "4",
        "CMAKE_BUILD_TYPE" to "Release",
        "CMAKE_C_FLAGS_RELEASE" to "${settings.optimization} -DNDEBUG", "CMAKE_CXX_FLAGS_RELEASE" to "${settings.optimization} -DNDEBUG",
        "CMAKE_C_FLAGS_DEBUG" to "-g", "CMAKE_CXX_FLAGS_DEBUG" to "-g",
        "CMAKE_C_FLAGS_RELWITHDEBINFO" to "-O2 -g -DNDEBUG", "CMAKE_CXX_FLAGS_RELWITHDEBINFO" to "-O2 -g -DNDEBUG",
        "CMAKE_C_FLAGS_MINSIZEREL" to "-Os -DNDEBUG", "CMAKE_CXX_FLAGS_MINSIZEREL" to "-Os -DNDEBUG",
        "CMAKE_C_COMPILE_FEATURES" to listOf(90, 99, 11, 17, 23).joinToString(";") { "c_std_%02d".format(it) },
        "CMAKE_CXX_COMPILE_FEATURES" to listOf(98, 11, 14, 17, 20, 23).joinToString(";") { "cxx_std_$it" },
        "CMAKE_POSITION_INDEPENDENT_CODE" to "TRUE", "BUILD_TESTING" to "OFF",
        "CMAKE_C_COMPILER_ID" to "Clang", "CMAKE_CXX_COMPILER_ID" to "Clang", "CLANG" to "1",
        "CMAKE_C_COMPILER_VERSION" to "18.1.8", "CMAKE_CXX_COMPILER_VERSION" to "18.1.8",
        "CMAKE_SOURCE_DIR" to root.toString(), "CMAKE_BINARY_DIR" to settings.binaryDir.toString(),
        "CMAKE_SHARED_LIBRARY_PREFIX" to "lib", "CMAKE_SHARED_LIBRARY_SUFFIX" to ".so",
        "CMAKE_STATIC_LIBRARY_PREFIX" to "lib", "CMAKE_STATIC_LIBRARY_SUFFIX" to ".a",
        "CMAKE_DL_LIBS" to "dl", "CMAKE_INSTALL_PREFIX" to "/usr/local",
    )

    // ---- Running ----------------------------------------------------------------------------------------

    /** A variable: the nearest scope that has it, or else the cache, which every scope shares. */
    private fun variable(name: String): String? = scope[name] ?: cache[name]

    fun cached(name: String): String = cache[name].orEmpty()

    fun compareVersions(a: String, b: String): Int = version(a, b)

    /** Whether a policy is in its new behaviour, which a script asks for with the CMake version it requires. */
    private fun policy(name: String, since: String): Boolean =
        when (variable("POLICY_$name") ?: variable("CMAKE_POLICY_DEFAULT_$name")) {
            "NEW" -> true
            "OLD" -> false
            else -> version(variable("CMAKE_MINIMUM_REQUIRED_VERSION").orEmpty(), since) >= 0
        }

    private fun runDirectory(script: Path, source: Path, binary: Path, parent: CMakeDirectory?, variables: CMakeScope) {
        val outerScope = if (parent == null) null else scope
        val dir = CMakeDirectory(source, binary, parent)
        dir.variables = variables
        if (excludeNext) dir.excluded = true
        excludeNext = false
        directory = dir
        scope = variables
        variables["CMAKE_CURRENT_SOURCE_DIR"] = source.toString()
        variables["CMAKE_CURRENT_BINARY_DIR"] = binary.toString()
        try {
            runFile(script)
        } finally {
            if (parent != null) { directory = parent; scope = outerScope!! }
        }
    }

    private fun runFile(script: Path) {
        val text = try {
            String(contents(script))
        } catch (e: java.io.IOException) {
            if (::at.isInitialized) fail("cannot read $script") else throw CMakeException(script.toString(), 1, "cannot read this file")
        }
        scripts.add(script)
        val commands = CMakeParser(text, script.toString()).parse()
        val variables = scope
        val file = variables["CMAKE_CURRENT_LIST_FILE"]
        val dir = variables["CMAKE_CURRENT_LIST_DIR"]
        variables["CMAKE_CURRENT_LIST_FILE"] = script.toString()
        variables["CMAKE_CURRENT_LIST_DIR"] = script.parent.toString()
        try {
            if (++depth > MAX_DEPTH) fail("scripts include each other without end")
            block(commands)
        } catch (_: Return) {
        } finally {
            depth--
            variables["CMAKE_CURRENT_LIST_FILE"] = file
            variables["CMAKE_CURRENT_LIST_DIR"] = dir
        }
    }

    private fun block(commands: List<CMakeCommand>) {
        var i = 0
        while (i < commands.size) {
            val c = commands[i]
            at = c
            if (++steps > MAX_STEPS) fail("this script does not come to an end")
            when (c.name) {
                "if" -> i = runIf(commands, i)
                "foreach", "while", "function", "macro" -> {
                    val end = matching(commands, i, "end" + c.name)
                    val body = commands.subList(i + 1, end)
                    when (c.name) {
                        "foreach" -> foreach(expand(c.args), body)
                        "while" -> while (condition(c.args)) { if (++steps > MAX_STEPS) fail("this loop does not end"); if (!iteration(body)) break }
                        else -> {
                            val a = expand(c.args)
                            if (a.isEmpty()) fail("${c.name} needs a name")
                            functions[a[0].lowercase()] = Function(a.drop(1), body, c.name == "macro")
                        }
                    }
                    i = end
                }
                else -> call(c)
            }
            i++
        }
    }

    /** Run the branch that holds, and answer where the matching `endif` is. */
    private fun runIf(commands: List<CMakeCommand>, start: Int): Int {
        val end = matching(commands, start, "endif")
        var level = 0
        var from = start
        val branches = ArrayList<IntRange>()
        for (j in start + 1..end) {
            val n = commands[j].name
            if (n == "if") level++
            if (level == 0 && (n == "elseif" || n == "else" || j == end)) { branches += from until j; from = j }
            if (n == "endif") level--
        }
        for (b in branches) {
            val head = commands[b.first]
            at = head
            if (head.name == "else" || condition(head.args)) { block(commands.subList(b.first + 1, b.last + 1)); break }
        }
        return end
    }

    private fun matching(commands: List<CMakeCommand>, start: Int, end: String): Int {
        val open = commands[start].name
        var level = 0
        for (j in start until commands.size) {
            if (commands[j].name == open) level++
            if (commands[j].name == end && --level == 0) return j
        }
        fail("$open( has no $end()")
    }

    /** One pass over a loop's body: false once it was left with `break()`. */
    private fun iteration(body: List<CMakeCommand>): Boolean {
        try { block(body) } catch (_: Break) { return false } catch (_: Continue) { }
        return true
    }

    private fun foreach(a: List<String>, body: List<CMakeCommand>) {
        if (a.isEmpty()) fail("foreach needs a variable")
        val items: List<String> = when (a.getOrNull(1)) {
            "RANGE" -> {
                val n = a.drop(2).map { it.toIntOrNull() ?: fail("foreach(RANGE) needs numbers") }
                when (n.size) {
                    1 -> (0..n[0])
                    2 -> (n[0]..n[1])
                    3 -> (n[0]..n[1] step n[2].coerceAtLeast(1))
                    else -> fail("foreach(RANGE) needs a stop")
                }.map { it.toString() }
            }
            "IN" -> {
                var lists = false
                a.drop(2).flatMap {
                    when {
                        it == "LISTS" -> { lists = true; emptyList() }
                        it == "ITEMS" -> { lists = false; emptyList() }
                        it == "ZIP_LISTS" -> fail("foreach(ZIP_LISTS) is not supported")
                        lists -> list(variable(it))
                        else -> listOf(it)
                    }
                }
            }
            else -> a.drop(1)
        }
        val before = scope[a[0]]
        for (item in items) { scope[a[0]] = item; if (!iteration(body)) break }
        scope[a[0]] = before
    }

    private fun call(c: CMakeCommand) {
        val f = functions[c.name]
        val args = expand(c.args)
        if (f == null) {
            // A script's mistake (an argument short, a word where a number goes) shows as one of these.
            val problem = try { builtin(c.name, args); return } catch (e: IndexOutOfBoundsException) { e }
            catch (e: NoSuchElementException) { e } catch (e: IllegalArgumentException) { e }
            catch (e: java.io.IOException) { e } catch (e: java.io.UncheckedIOException) { e }
            at = c
            fail("cannot run ${c.name}(${args.joinToString(" ").take(80)}): ${problem.message}")
        }
        if (args.size < f.parameters.size) fail("${c.name} needs ${f.parameters.size} arguments")
        val bound = LinkedHashMap<String, String>()
        f.parameters.forEachIndexed { i, p -> bound[p] = args[i] }
        args.forEachIndexed { i, v -> bound["ARGV$i"] = v }
        bound["ARGC"] = "${args.size}"
        bound["ARGV"] = args.joinToString(";")
        bound["ARGN"] = args.drop(f.parameters.size).joinToString(";")
        if (++depth > MAX_DEPTH) fail("${c.name} calls itself without end")
        val outer = scope
        try {
            if (f.macro) {
                // A macro's parameters are pasted into its text, not set as variables; it runs in the caller's scope.
                block(f.body.map { b -> CMakeCommand(b.name, b.args.map { arg ->
                    if (arg.bracket) arg else CMakeArg(bound.entries.fold(arg.text) { t, (k, v) -> t.replace("\${$k}", v) }, arg.quoted)
                }, b.file, b.line) })
            } else {
                scope = CMakeScope(outer)
                for ((k, v) in bound) scope[k] = v
                block(f.body)
            }
        } catch (e: Return) {
            if (f.macro) throw e
        } finally {
            scope = outer
            depth--
        }
    }

    // ---- Expansion --------------------------------------------------------------------------------------

    private fun expand(args: List<CMakeArg>): List<String> = args.flatMap { a ->
        when {
            a.bracket -> listOf(a.text)
            // An escaped semicolon stays escaped, until the text is taken apart as a list.
            a.quoted -> listOf(substitute(a.text))
            else -> list(substitute(a.text))
        }
    }

    /** The items of a list, which is text with semicolons; empty items of an unquoted argument vanish. */
    private fun list(text: String?): List<String> {
        if (text.isNullOrEmpty()) return emptyList()
        val out = ArrayList<String>()
        val item = StringBuilder()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length && text[i + 1] == ';') { item.append(';'); i += 2; continue }
            if (c == ';') { if (item.isNotEmpty()) out += item.toString(); item.setLength(0) } else item.append(c)
            i++
        }
        if (item.isNotEmpty()) out += item.toString()
        return out
    }

    private fun substitute(text: String): String {
        if ('$' !in text && '\\' !in text) return text
        var i = 0
        fun upTo(close: Char?): String {
            val sb = StringBuilder()
            while (i < text.length) {
                val c = text[i]
                if (close != null && c == close) { i++; return sb.toString() }
                if (c == '\\' && i + 1 < text.length) {
                    when (val e = text[i + 1]) { 'n' -> sb.append('\n'); 't' -> sb.append('\t'); 'r' -> sb.append('\r'); ';' -> sb.append("\\;"); else -> sb.append(e) }
                    i += 2
                } else if (text.startsWith("\${", i)) { i += 2; sb.append(variable(upTo('}')).orEmpty()) }
                else if (text.startsWith("\$ENV{", i)) {
                    i += 5
                    val name = upTo('}')
                    sb.append(if (name == "ANDROID_NDK" || name == "ANDROID_NDK_HOME") NDK else System.getenv(name).orEmpty())
                } else if (text.startsWith("\$CACHE{", i)) { i += 7; sb.append(cache[upTo('}')].orEmpty()) }
                else { sb.append(c); i++ }
            }
            if (close != null) fail("a variable reference is never closed")
            return sb.toString()
        }
        return upTo(null)
    }

    // ---- Conditions -------------------------------------------------------------------------------------

    private class Word(val text: String, val quoted: Boolean)

    private fun condition(args: List<CMakeArg>): Boolean {
        val w = args.flatMap { a ->
            when {
                a.bracket -> listOf(Word(a.text, true))
                a.quoted -> listOf(Word(substitute(a.text), true))
                else -> list(substitute(a.text)).map { Word(it, false) }
            }
        }
        var i = 0
        fun peek(s: String) = i < w.size && !w[i].quoted && w[i].text == s
        lateinit var or: () -> Boolean
        fun value(x: Word) = if (x.quoted) x.text else variable(x.text) ?: x.text
        fun primary(): Boolean {
            if (i >= w.size) fail("an incomplete condition")
            if (peek("NOT")) { i++; return !primary() }
            if (peek("(")) { i++; val r = or(); if (!peek(")")) fail("a condition is missing its ')'"); i++; return r }
            if (!w[i].quoted && i + 1 < w.size && w[i].text in UNARY && (i + 2 >= w.size || w[i + 1].text !in BINARY)) {
                val op = w[i].text
                val x = w[i + 1].text
                i += 2
                return when (op) {
                    "DEFINED" -> when {
                        x.startsWith("ENV{") -> System.getenv(x.substring(4).removeSuffix("}")) != null
                        x.startsWith("CACHE{") -> x.substring(6).removeSuffix("}") in cache
                        else -> variable(x) != null
                    }
                    "TARGET" -> x in targets || x in aliases
                    "COMMAND" -> x.lowercase() in functions || x.lowercase() in KNOWN
                    "POLICY" -> true
                    "EXISTS" -> ndkPath(resolve(x, directory.source)).let { it in written || Files.exists(it) }
                    "IS_DIRECTORY" -> Files.isDirectory(ndkPath(resolve(x, directory.source)))
                    "IS_ABSOLUTE" -> x.startsWith("/")
                    else -> false
                }
            }
            val left = w[i++]
            if (i < w.size && !w[i].quoted && w[i].text in BINARY) {
                val op = w[i].text
                val right = w.getOrNull(i + 1) ?: fail("$op needs something on its right")
                i += 2
                val a = value(left)
                val b = value(right)
                fun numbers(test: (Double, Double) -> Boolean): Boolean = test(a.toDoubleOrNull() ?: return false, b.toDoubleOrNull() ?: return false)
                return when (op) {
                    "MATCHES" -> regex(right.text).find(a)?.also(::remember) != null
                    "IN_LIST" -> a in list(variable(right.text))
                    "STREQUAL" -> a == b
                    "STRLESS" -> a < b
                    "STRGREATER" -> a > b
                    "STRLESS_EQUAL" -> a <= b
                    "STRGREATER_EQUAL" -> a >= b
                    "EQUAL" -> numbers { x, y -> x == y }
                    "LESS" -> numbers { x, y -> x < y }
                    "GREATER" -> numbers { x, y -> x > y }
                    "LESS_EQUAL" -> numbers { x, y -> x <= y }
                    "GREATER_EQUAL" -> numbers { x, y -> x >= y }
                    "VERSION_EQUAL" -> version(a, b) == 0
                    "VERSION_LESS" -> version(a, b) < 0
                    "VERSION_GREATER" -> version(a, b) > 0
                    "VERSION_LESS_EQUAL" -> version(a, b) <= 0
                    else -> version(a, b) >= 0
                }
            }
            return truth(left)
        }
        fun and(): Boolean { var r = primary(); while (peek("AND")) { i++; val x = primary(); r = r && x }; return r }
        or = { var r = and(); while (peek("OR")) { i++; val x = and(); r = r || x }; r }
        if (w.isEmpty()) return false
        val result = or()
        if (i < w.size) fail("cannot read this condition from '${w[i].text}' on")
        return result
    }

    private fun truth(w: Word): Boolean = constant(w.text) ?: if (w.quoted) false else variable(w.text)?.let { constant(it) ?: true } ?: false

    /** Whether [text] is one of CMake's words for true or false; null when it is neither. */
    private fun constant(text: String): Boolean? = when (text.uppercase()) {
        "1", "ON", "YES", "TRUE", "Y" -> true
        "", "0", "OFF", "NO", "FALSE", "N", "IGNORE", "NOTFOUND" -> false
        else -> if (text.uppercase().endsWith("-NOTFOUND")) false else text.toDoubleOrNull()?.let { it != 0.0 }
    }

    private fun version(a: String, b: String): Int {
        fun parts(v: String) = v.split('.').map { p -> p.takeWhile(Char::isDigit).toIntOrNull() ?: 0 }
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) (x.getOrElse(i) { 0 }).compareTo(y.getOrElse(i) { 0 }).let { if (it != 0) return it }
        return 0
    }

    private fun regex(pattern: String): Regex = try {
        Regex(translate(pattern))
    } catch (e: IllegalArgumentException) {
        fail("cannot read the regular expression '$pattern'")
    }

    /** CMake's regular expressions have no counted repeats and no classes by letter: braces are only braces. */
    private fun translate(pattern: String): String = buildString {
        var i = 0
        while (i < pattern.length) {
            val c = pattern[i++]
            when (c) {
                '\\' -> if (i < pattern.length) { val e = pattern[i++]; if (!e.isLetterOrDigit()) append('\\'); append(e) } else append("\\\\")
                '{', '}' -> append('\\').append(c)
                '[' -> {
                    append('[')
                    if (i < pattern.length && pattern[i] == '^') { append('^'); i++ }
                    val first = i
                    while (i < pattern.length && (pattern[i] != ']' || i == first)) {
                        if (pattern[i] in "[]\\&^") append('\\')
                        append(pattern[i++])
                    }
                    if (i < pattern.length) { append(']'); i++ }
                }
                else -> append(c)
            }
        }
    }

    private fun remember(m: MatchResult) {
        for (n in 0..9) scope["CMAKE_MATCH_$n"] = m.groupValues.getOrNull(n).orEmpty()
        scope["CMAKE_MATCH_COUNT"] = "${m.groupValues.size - 1}"
    }

    // ---- Commands ---------------------------------------------------------------------------------------

    /**
     * Arguments with every generator expression in one piece: a list expanded inside one was split into several.
     */
    private fun rejoin(a: List<String>): List<String> {
        if (a.none { "$<" in it }) return a
        val out = ArrayList<String>()
        var open = 0
        for (v in a) {
            if (open > 0) out[out.size - 1] = out.last() + ";" + v else out += v
            var i = 0
            while (i < v.length) {
                if (v.startsWith("$<", i)) { open++; i++ } else if (v[i] == '>' && open > 0) open--
                i++
            }
        }
        return out
    }

    private fun builtin(name: String, arguments: List<String>) {
        val a = if (name.startsWith("target_") || name == "add_library" || name == "add_executable") rejoin(arguments) else arguments
        fun arg(i: Int) = a.getOrNull(i) ?: fail("$name needs more arguments")
        when (name) {
            "set" -> set(a)
            "unset" -> if (a.getOrNull(1) == "PARENT_SCOPE") scope.parent?.set(arg(0), null) else { scope[arg(0)] = null; cache.remove(arg(0)) }
            "option" -> if (scope[arg(0)] == null || !policy("CMP0077", "3.13")) {
                scope.remove(arg(0))
                cache.getOrPut(arg(0)) { a.getOrNull(2) ?: "OFF" }
            }
            "project" -> project(a)
            "list" -> list(a)
            "string" -> string(a)
            "math" -> scope[arg(1)] = "${Arithmetic(arg(2)) { fail("cannot work out '${arg(2)}'") }.value()}"
            "file" -> file(a)
            "get_filename_component" -> filename(a)
            "message" -> message(a)
            "include" -> include(a)
            "include_guard" -> if (!guarded.add(Paths.get(scope["CMAKE_CURRENT_LIST_FILE"]!!))) throw Return()
            "add_subdirectory" -> {
                val source = resolve(arg(0), directory.source)
                val script = source.resolve("CMakeLists.txt")
                if (!Files.isRegularFile(script)) fail("${arg(0)} has no CMakeLists.txt")
                val binary = a.drop(1).firstOrNull { it != "EXCLUDE_FROM_ALL" && it != "SYSTEM" }?.let { resolve(it, directory.binary) }
                    ?: if (source.startsWith(directory.source)) directory.binary.resolve(directory.source.relativize(source))
                    else fail("${arg(0)} is outside this directory, so add_subdirectory needs a second argument: a name for its build directory")
                excludeNext = "EXCLUDE_FROM_ALL" in a
                if (++depth > MAX_DEPTH) fail("directories include each other without end")
                try { runDirectory(script, source, binary, directory, CMakeScope(scope)) } finally { depth-- }
            }
            "return" -> throw Return()
            "break" -> throw Break()
            "continue" -> throw Continue()
            "configure_file" -> configureFile(a)
            "cmake_parse_arguments" -> parseArguments(a)
            "find_library" -> findLibrary(a)
            "find_package" -> findPackage(a)
            "fetchcontent_declare" -> {}
            "cmake_push_check_state", "cmake_reset_check_state" -> {
                if (name == "cmake_push_check_state") checkStates += REQUIRED.associateWith { scope[it] }
                if (name == "cmake_reset_check_state" || "RESET" in a) REQUIRED.forEach { scope.remove(it) }
            }
            "cmake_pop_check_state" -> checkStates.removeAt(checkStates.size - 1).forEach { (k, v) -> scope[k] = v }
            "fetchcontent_makeavailable" -> a.forEach(::makeAvailable)
            "find_package_handle_standard_args" -> scope["${arg(0)}_FOUND"] = "FALSE"
            "pkg_check_modules", "pkg_search_module" -> {
                if ("REQUIRED" in a) fail("there are no packages for pkg-config on this device")
                cache["${arg(0)}_FOUND"] = ""
            }
            "find_path", "find_file", "find_program" -> {
                if ("REQUIRED" in a) fail("$name(${arg(0)}) cannot search this device")
                if (variable(arg(0)) == null) cache[arg(0)] = "${arg(0)}-NOTFOUND"
            }

            "include_directories" -> {
                val dirs = a.filter { it != "AFTER" && it != "BEFORE" && it != "SYSTEM" }.map(::here)
                if ("SYSTEM" in a) directory.system += dirs
                if ("BEFORE" in a) directory.includes.addAll(0, dirs) else directory.includes += dirs
                // Targets this directory already has get them too.
                for (t in directory.targets) {
                    if ("SYSTEM" in a) t.system += dirs
                    t.includes.addAll(if ("BEFORE" in a) 0 else t.includes.size, dirs.map { Scoped(it, own = true, users = false) })
                }
            }
            "add_definitions" -> for (d in a) if (d.startsWith("-D")) directory.definitions += d.substring(2) else directory.options += d
            "remove_definitions" -> directory.definitions -= a.map { it.removePrefix("-D") }.toSet()
            "add_compile_definitions" -> directory.definitions += a.map { it.removePrefix("-D") }
            "add_compile_options" -> directory.options += a
            "add_link_options" -> directory.linkOptions += a
            "link_directories" -> directory.linkDirectories += a.filter { it != "BEFORE" && it != "AFTER" }.map(::here)
            "link_libraries" -> directory.linkLibraries += withoutDebug(a)

            "add_library" -> addLibrary(a)
            "add_executable" -> {
                if (a.getOrNull(1) == "ALIAS") { aliases[arg(0)] = arg(2); return }
                if ("IMPORTED" in a) fail("an imported program cannot run in this build")
                declare(arg(0), TargetKind.EXECUTABLE, a.drop(1).filter { it != "WIN32" && it != "MACOSX_BUNDLE" && it != "EXCLUDE_FROM_ALL" }, excluded = "EXCLUDE_FROM_ALL" in a)
            }
            "target_sources" -> scoped(name, a) { t, v, own, users ->
                if (v == "FILE_SET") fail("target_sources(FILE_SET) is not supported")
                t.sources += Scoped(source(v), own, users)
            }
            "target_include_directories" -> {
                val first = "BEFORE" in a
                scoped(name, a.filter { it != "BEFORE" && it != "AFTER" && it != "SYSTEM" }) { t, v, own, users ->
                    val s = Scoped(here(v), own, users)
                    if ("SYSTEM" in a) t.system += s.value
                    if (first) t.includes.add(0, s) else t.includes += s
                }
            }
            "target_compile_definitions" -> scoped(name, a) { t, v, own, users -> t.definitions += Scoped(v.removePrefix("-D"), own, users) }
            "target_compile_options" -> scoped(name, a.filter { it != "BEFORE" }) { t, v, own, users -> t.options += Scoped(v, own, users) }
            "target_link_options" -> scoped(name, a.filter { it != "BEFORE" }) { t, v, own, users -> t.linkOptions += Scoped(v, own, users) }
            "target_link_directories" -> scoped(name, a.filter { it != "BEFORE" }) { t, v, own, users -> t.linkDirectories += Scoped(here(v), own, users) }
            "target_link_libraries" -> scoped(name, withoutDebug(a)) { t, v, own, users -> t.links += Scoped(v, own, users) }
            "target_compile_features" -> scoped(name, a) { t, v, own, users ->
                val std = STANDARD.matchEntire(v)
                if (std != null) t.options += Scoped("$FEATURE_STD${if (std.groupValues[1] == "cxx") "CXX" else "C"}:${std.groupValues[2]}", own, users)
            }
            // Included ahead of every source, as CMake does; the precompiling itself is only for speed.
            "target_precompile_headers" -> if (a.getOrNull(1) == "REUSE_FROM") target(arg(0)).precompiled += target(arg(2)).precompiled
            else scoped(name, a) { t, v, own, users ->
                val header = if (v.startsWith("<") && v.endsWith(">")) v.substring(1, v.length - 1) else if (v.startsWith("\"")) v.trim('"') else here(v)
                t.precompiled += Scoped(header, own, users)
            }
            "set_target_properties" -> {
                val split = a.indexOf("PROPERTIES")
                if (split < 1) fail("set_target_properties needs PROPERTIES")
                for (n in a.take(split)) a.drop(split + 1).chunked(2).forEach { p -> property(target(n), p[0], listOf(p.getOrElse(1) { "" }), append = false) }
            }
            "set_source_files_properties" -> {
                val split = a.indexOf("PROPERTIES")
                if (split < 1) fail("set_source_files_properties needs PROPERTIES")
                for (f in a.take(split)) a.drop(split + 1).chunked(2).forEach { p -> sourceProperty(f, p[0], p.getOrElse(1) { "" }) }
            }
            "set_property" -> setProperty(a)
            "get_property" -> {
                val value = when (arg(1)) {
                    "GLOBAL" -> globals[a.last()]
                    else -> fail("get_property(${arg(1)}) is not supported")
                }
                if (value != null) scope[arg(0)] = value else scope.remove(arg(0))
            }
            "get_directory_property" -> scope[arg(0)] = when (a.last()) {
                "PARENT_DIRECTORY" -> if (directory.source == root) "" else directory.parentSource
                "INCLUDE_DIRECTORIES" -> directory.includes.joinToString(";")
                "COMPILE_DEFINITIONS" -> directory.definitions.joinToString(";")
                else -> fail("get_directory_property(${a.last()}) is not supported")
            }
            "set_directory_properties" -> a.dropWhile { it != "PROPERTIES" }.drop(1).chunked(2)
                .forEach { p -> directoryProperty(p[0], list(p.getOrElse(1) { "" })) }
            "cmake_dependent_option" -> {
                val holds = list(arg(3)).all { condition(CMakeParser("if($it)", at.file).parse().single().args) }
                if (holds) cache.getOrPut(arg(0)) { arg(2) } else scope[arg(0)] = arg(4)
            }
            "get_target_property" -> {
                val t = target(arg(1))
                scope[arg(0)] = when (arg(2)) {
                    "INCLUDE_DIRECTORIES" -> t.includes.filter { it.own }.joinToString(";") { it.value }
                    "INTERFACE_INCLUDE_DIRECTORIES" -> t.includes.filter { it.users }.joinToString(";") { it.value }
                    "SOURCES" -> t.sources.filter { it.own }.joinToString(";") { it.value }
                    "NAME" -> t.name
                    "TYPE" -> when (t.kind) { TargetKind.INTERFACE -> "INTERFACE_LIBRARY"; TargetKind.STATIC -> "STATIC_LIBRARY"; TargetKind.OBJECT -> "OBJECT_LIBRARY"; TargetKind.EXECUTABLE -> "EXECUTABLE"; else -> "SHARED_LIBRARY" }
                    else -> t.properties[arg(2)] ?: "${arg(0)}-NOTFOUND"
                }
            }
            "cmake_minimum_required" -> {
                val needed = arg(1).substringBefore("...")
                if (version(needed, "4.0") >= 0) fail("this project needs CMake $needed")
                // `3.10...3.25` asks for the behaviour of the newer one.
                scope["CMAKE_MINIMUM_REQUIRED_VERSION"] = arg(1).substringAfter("...")
            }
            "cmake_policy" -> when (arg(0)) {
                "SET" -> scope["POLICY_${arg(1)}"] = arg(2)
                "VERSION" -> scope["CMAKE_MINIMUM_REQUIRED_VERSION"] = arg(1).substringAfter("...")
            }

            // Nothing in these says what a library is made of.
            "define_property", "enable_language", "enable_testing", "add_test", "set_tests_properties", "install", "export",
            "source_group", "mark_as_advanced", "add_dependencies", "cmake_host_system_information",
            "include_external_msproject", "include_regular_expression", "variable_watch", "write_basic_package_version_file",
            "configure_package_config_file", "site_name" -> {}

            in PROBES.keys -> {
                val variable = arg(PROBES.getValue(name))
                if (variable(variable) == null) cache[variable] = probe(name, a)
                if (name == "check_type_size") cache["HAVE_$variable"] = if (variable(variable).isNullOrEmpty()) "" else "1"
            }
            "add_custom_target" -> messages += where("the custom target ${a.firstOrNull()} is not run")
            else -> fail("$name is not supported by the NDK plugin's CMake reader")
        }
    }

    private fun set(a: List<String>) {
        val name = a.firstOrNull() ?: fail("set needs a variable")
        if (name.startsWith("ENV{")) return
        val cached = a.indexOf("CACHE")
        when {
            cached >= 1 -> if (name !in cache || "FORCE" in a.drop(cached) || a.getOrNull(cached + 1) == "INTERNAL") {
                cache[name] = a.subList(1, cached).joinToString(";")
                if (!policy("CMP0126", "3.21")) scope.remove(name)
            }
            a.last() == "PARENT_SCOPE" && a.size > 1 -> (scope.parent ?: scope)[name] = a.subList(1, a.size - 1).joinToString(";").takeIf { a.size > 2 }
            a.size == 1 -> scope[name] = null
            else -> scope[name] = a.drop(1).joinToString(";")
        }
    }

    private fun project(a: List<String>) {
        val name = a.firstOrNull() ?: fail("project needs a name")
        val source = directory.source.toString()
        val top = directory.source == root
        scope["PROJECT_NAME"] = name
        if (top) cache["CMAKE_PROJECT_NAME"] = name
        scope["PROJECT_IS_TOP_LEVEL"] = if (top) "ON" else "OFF"
        scope["PROJECT_SOURCE_DIR"] = source
        scope["PROJECT_BINARY_DIR"] = directory.binary.toString()
        // Other directories find a project by these.
        cache["${name}_SOURCE_DIR"] = source
        cache["${name}_BINARY_DIR"] = directory.binary.toString()
        val v = a.indexOf("VERSION").takeIf { it > 0 }?.let { a.getOrNull(it + 1) }.orEmpty()
        val parts = v.split('.')
        for (p in listOf("PROJECT", name)) {
            scope["${p}_VERSION"] = v
            listOf("MAJOR", "MINOR", "PATCH", "TWEAK").forEachIndexed { i, s -> scope["${p}_VERSION_$s"] = parts.getOrElse(i) { "" } }
        }
    }

    private fun list(a: List<String>) {
        val op = a.firstOrNull() ?: fail("list needs an operation")
        val name = a.getOrNull(1) ?: fail("list($op) needs a list")
        val items = list(variable(name)).toMutableList()
        val rest = a.drop(2)
        fun store() { scope[name] = items.joinToString(";") }
        fun index(s: String) = (s.toIntOrNull() ?: fail("list($op) needs a number")).let { if (it < 0) items.size + it else it }
        when (op) {
            "APPEND" -> { items += rest; store() }
            "PREPEND" -> { items.addAll(0, rest); store() }
            "INSERT" -> { items.addAll(index(rest.first()).coerceIn(0, items.size), rest.drop(1)); store() }
            "REMOVE_ITEM" -> { items.removeAll(rest.toSet()); store() }
            "REMOVE_AT" -> { val drop = rest.map(::index).toSet(); scope[name] = items.filterIndexed { i, _ -> i !in drop }.joinToString(";") }
            "REMOVE_DUPLICATES" -> scope[name] = items.distinct().joinToString(";")
            "REVERSE" -> { items.reverse(); store() }
            "SORT" -> { items.sort(); store() }
            "FILTER" -> {
                val r = regex(rest.getOrNull(2) ?: fail("list(FILTER) needs a pattern"))
                scope[name] = items.filter { r.containsMatchIn(it) == (rest[0] == "INCLUDE") }.joinToString(";")
            }
            "LENGTH" -> scope[rest.first()] = "${items.size}"
            "GET" -> scope[rest.last()] = rest.dropLast(1).joinToString(";") { items.getOrNull(index(it)) ?: fail("list(GET) is out of range") }
            "FIND" -> scope[rest.last()] = "${items.indexOf(rest.first())}"
            "JOIN" -> scope[rest.last()] = items.joinToString(rest.first())
            "SUBLIST" -> {
                val from = index(rest[0]).coerceIn(0, items.size)
                val n = rest[1].toIntOrNull() ?: -1
                scope[rest[2]] = items.subList(from, if (n < 0) items.size else minOf(items.size, from + n)).joinToString(";")
            }
            "TRANSFORM" -> {
                val out = rest.indexOf("OUTPUT_VARIABLE").takeIf { it >= 0 }?.let { rest[it + 1] } ?: name
                scope[out] = items.joinToString(";") {
                    when (rest.firstOrNull()) {
                        "PREPEND" -> rest[1] + it
                        "APPEND" -> it + rest[1]
                        "TOLOWER" -> it.lowercase()
                        "TOUPPER" -> it.uppercase()
                        "STRIP" -> it.trim()
                        "REPLACE" -> replaceAll(rest[1], it, rest[2])
                        else -> fail("list(TRANSFORM ${rest.firstOrNull()}) is not supported")
                    }
                }
            }
            else -> fail("list($op) is not supported")
        }
    }

    private fun replaceAll(pattern: String, text: String, by: String): String =
        regex(pattern).replace(text) { m -> BACK_REFERENCE.replace(by) { m.groupValues.getOrNull(it.groupValues[1].toInt()).orEmpty() } }

    private fun string(a: List<String>) {
        fun at(i: Int) = a.getOrNull(i) ?: fail("string(${a.firstOrNull()}) needs more arguments")
        when (at(0)) {
            "TOUPPER" -> scope[at(2)] = at(1).uppercase()
            "TOLOWER" -> scope[at(2)] = at(1).lowercase()
            "STRIP" -> scope[at(2)] = at(1).trim()
            "LENGTH" -> scope[at(2)] = "${at(1).toByteArray().size}"
            "APPEND" -> scope[at(1)] = variable(at(1)).orEmpty() + a.drop(2).joinToString("")
            "PREPEND" -> scope[at(1)] = a.drop(2).joinToString("") + variable(at(1)).orEmpty()
            "CONCAT" -> scope[at(1)] = a.drop(2).joinToString("")
            "JOIN" -> scope[at(2)] = a.drop(3).joinToString(at(1))
            "REPLACE" -> scope[at(3)] = a.drop(4).joinToString("").replace(at(1), at(2))
            "FIND" -> scope[at(3)] = "${if ("REVERSE" in a) at(1).lastIndexOf(at(2)) else at(1).indexOf(at(2))}"
            "SUBSTRING" -> {
                val from = at(2).toInt().coerceIn(0, at(1).length)
                val n = at(3).toInt()
                scope[at(4)] = at(1).substring(from, if (n < 0) at(1).length else minOf(at(1).length, from + n))
            }
            "REGEX" -> {
                val r = regex(at(2))
                when (at(1)) {
                    "MATCH" -> { val m = r.find(a.drop(4).joinToString("")); m?.let(::remember); scope[at(3)] = m?.value.orEmpty() }
                    "MATCHALL" -> scope[at(3)] = r.findAll(a.drop(4).joinToString("")).joinToString(";") { it.value }
                    "REPLACE" -> scope[at(4)] = replaceAll(at(2), a.drop(5).joinToString(""), at(3))
                    else -> fail("string(REGEX ${at(1)}) is not supported")
                }
            }
            "COMPARE" -> {
                val (x, y) = at(2) to at(3)
                scope[at(4)] = if (when (at(1)) { "EQUAL" -> x == y; "NOTEQUAL" -> x != y; "LESS" -> x < y; "GREATER" -> x > y; else -> fail("string(COMPARE ${at(1)}) is not supported") }) "1" else "0"
            }
            else -> fail("string(${at(0)}) is not supported")
        }
    }

    private fun file(a: List<String>) {
        fun at(i: Int) = a.getOrNull(i) ?: fail("file(${a.firstOrNull()}) needs more arguments")
        when (val op = at(0)) {
            "GLOB", "GLOB_RECURSE" -> {
                var i = 2
                var relative: Path? = null
                var directories = op == "GLOB"
                while (i < a.size) {
                    when (a[i]) {
                        "CONFIGURE_DEPENDS", "FOLLOW_SYMLINKS" -> i++
                        "RELATIVE" -> { relative = resolve(at(i + 1), directory.source); i += 2 }
                        "LIST_DIRECTORIES" -> { directories = constant(at(i + 1)) == true; i += 2 }
                        else -> break
                    }
                }
                val found = sortedSetOf<String>()
                for (pattern in a.drop(i)) found += glob(resolve(pattern, directory.source).toString(), op == "GLOB_RECURSE", directories)
                scope[at(1)] = found.joinToString(";") { f -> relative?.relativize(Paths.get(f))?.toString() ?: f }
            }
            "READ" -> {
                var bytes = contents(resolve(at(1), directory.source))
                var limit = Int.MAX_VALUE
                for ((option, value) in a.drop(3).chunked(2).map { it[0] to it.getOrNull(1)?.toInt() }) when {
                    option == "OFFSET" && value != null -> bytes = bytes.copyOfRange(value.coerceAtMost(bytes.size), bytes.size)
                    option == "LIMIT" && value != null -> limit = value
                    else -> fail("file(READ $option) is not supported")
                }
                scripts.add(resolve(at(1), directory.source))
                scope[at(2)] = String(bytes.copyOf(minOf(limit, bytes.size)))
            }
            "STRINGS" -> {
                val file = resolve(at(1), directory.source)
                val pattern = a.indexOf("REGEX").takeIf { it > 0 }?.let { regex(at(it + 1)) }
                a.drop(3).firstOrNull { it in setOf("LENGTH_MAXIMUM", "LENGTH_MINIMUM", "LIMIT_INPUT", "LIMIT_OUTPUT", "NEWLINE_CONSUME", "NO_HEX_CONVERSION", "ENCODING") }
                    ?.let { fail("file(STRINGS $it) is not supported") }
                val limit = a.indexOf("LIMIT_COUNT").takeIf { it > 0 }?.let { at(it + 1).toInt() } ?: Int.MAX_VALUE
                scripts.add(file)
                scope[at(2)] = String(contents(file)).split('\n').map { it.trimEnd('\r') }
                    .filter { it.isNotEmpty() && pattern?.containsMatchIn(it) != false }.take(limit)
                    .joinToString(";") { it.replace(";", "\\;") }
            }
            // Written for whoever installs the library; a generated source would be missed when it is compiled.
            "GENERATE" -> messages += where("file(GENERATE) is not run")
            "TO_CMAKE_PATH", "TO_NATIVE_PATH" -> scope[at(2)] = at(1).replace('\\', '/')
            "RELATIVE_PATH" -> scope[at(1)] = resolve(at(2), directory.source).relativize(resolve(at(3), directory.source)).toString()
            "MAKE_DIRECTORY" -> a.drop(1).forEach { Files.createDirectories(inBuild(it)) }
            "WRITE" -> write(inBuild(at(1)), a.drop(2).joinToString(""))
            "APPEND" -> inBuild(at(1)).let { f -> write(f, (if (isFile(f)) String(contents(f)) else "") + a.drop(2).joinToString("")) }
            else -> fail("file($op) is not supported")
        }
    }

    private fun glob(pattern: String, recurse: Boolean, directories: Boolean): List<String> {
        val parts = pattern.split('/').filter { it.isNotEmpty() }
        val fixed = parts.dropLast(1).takeWhile { p -> p.none { it in "*?[" } }
        val base = Paths.get("/" + fixed.joinToString("/"))
        if (!Files.isDirectory(base)) return emptyList()
        val rest = parts.drop(fixed.size)
        val matchers = rest.map { p -> Regex(globRegex(p)) }
        return Files.walk(base, if (recurse) 64 else rest.size).use { it.collect(Collectors.toList()) }
            .filter { directories || Files.isRegularFile(it) }
            .filter { f ->
                val names = base.relativize(f).map { it.toString() }
                if (f == base || names.size < matchers.size || (!recurse && names.size != matchers.size)) return@filter false
                // The directories of the pattern from the top, the file itself at any depth below them.
                matchers.dropLast(1).withIndex().all { (i, m) -> m.matches(names[i]) } && matchers.last().matches(names.last())
            }
            .map { it.toString() }
    }

    private fun globRegex(p: String): String = buildString {
        for (c in p) when (c) {
            '*' -> append(".*")
            '?' -> append('.')
            '[', ']' -> append(c)
            else -> { if (!c.isLetterOrDigit() && c != '-') append('\\'); append(c) }
        }
    }

    private fun filename(a: List<String>) {
        if (a.size < 3) fail("get_filename_component needs a variable, a path and a mode")
        val base = a.indexOf("BASE_DIR").takeIf { it > 0 }?.let { resolve(a[it + 1], directory.source) } ?: directory.source
        val name = a[1].substringAfterLast('/')
        scope[a[0]] = when (a[2]) {
            "DIRECTORY", "PATH" -> a[1].substringBeforeLast('/', "")
            "NAME" -> name
            "EXT" -> name.indexOf('.').let { if (it < 0) "" else name.substring(it) }
            "LAST_EXT" -> name.lastIndexOf('.').let { if (it < 0) "" else name.substring(it) }
            "NAME_WE" -> name.substringBefore('.')
            "NAME_WLE" -> name.substringBeforeLast('.')
            "ABSOLUTE", "REALPATH" -> resolve(a[1], base).toString()
            else -> fail("get_filename_component(${a[2]}) is not supported")
        }
    }

    private fun message(a: List<String>) {
        val mode = a.firstOrNull() ?: return
        val text = a.drop(1).joinToString("")
        when (mode) {
            "FATAL_ERROR", "SEND_ERROR" -> fail(text)
            "WARNING", "AUTHOR_WARNING", "DEPRECATION" -> messages += where(text)
            "STATUS", "NOTICE", "VERBOSE", "DEBUG", "TRACE", "CHECK_START", "CHECK_PASS", "CHECK_FAIL" -> messages += text
            else -> messages += a.joinToString("")
        }
    }

    private fun include(a: List<String>) {
        val name = a.firstOrNull() ?: fail("include needs a file")
        val candidates = buildList {
            add(resolve(name, directory.source))
            for (d in list(variable("CMAKE_MODULE_PATH"))) add(resolve("$name.cmake", resolve(d, directory.source)))
        }
        val script = candidates.firstOrNull(::isFile)
        when {
            script != null -> runFile(script)
            name == "GNUInstallDirs" -> mapOf("BINDIR" to "bin", "LIBDIR" to "lib", "INCLUDEDIR" to "include", "DATADIR" to "share").forEach { (k, v) -> scope["CMAKE_INSTALL_$k"] = v }
            name == "AndroidNdkModules" || name in MODULES || "OPTIONAL" in a -> {}
            name == "ExternalProject" -> fail("ExternalProject builds with another build system, which is not supported. Put the sources in the project and use add_subdirectory")
            else -> fail("include($name) is not supported by the NDK plugin's CMake reader")
        }
    }

    private fun configureFile(a: List<String>) {
        if (a.size < 2) fail("configure_file needs an input and an output")
        val input = resolve(a[0], directory.source)
        val text = runCatching { String(contents(input)) }.getOrElse { fail("cannot read ${a[0]}") }
        scripts.add(input)
        val out = inBuild(a[1])
        if ("COPYONLY" in a) { write(out, text); return }
        val lines = text.split("\n").map { line ->
            val m = DEFINE.matchEntire(line.trimEnd('\r')) ?: return@map line
            val on = variable(m.groupValues[2])?.let { constant(it) ?: true } ?: false
            when {
                m.groupValues[1] == "01" -> "#define ${m.groupValues[2]} ${if (on) 1 else 0}"
                on -> "#define ${m.groupValues[2]}${m.groupValues[3]}"
                else -> "/* #undef ${m.groupValues[2]} */"
            }
        }
        var result = AT_VARIABLE.replace(lines.joinToString("\n")) { variable(it.groupValues[1]).orEmpty() }
        if ("@ONLY" !in a) result = BRACED_VARIABLE.replace(result) { variable(it.groupValues[1]).orEmpty() }
        write(out, if (result.endsWith("\n")) result else result + "\n")
    }

    /**
     * What the script generates, held back until it has run: a header written and then appended to would otherwise
     * change twice in every evaluation, and everything that includes it would compile again.
     */
    private val written = LinkedHashMap<Path, ByteArray>()

    private fun write(file: Path, text: String) { written[file] = text.toByteArray() }

    private fun contents(file: Path): ByteArray = written[file] ?: Files.readAllBytes(file)

    private fun isFile(file: Path): Boolean = file in written || Files.isRegularFile(file)

    private fun flush() {
        for ((file, bytes) in written) {
            if (Files.isRegularFile(file) && Files.readAllBytes(file).contentEquals(bytes)) continue
            Files.createDirectories(file.parent)
            // Whole or not at all: the editor reads these files while a build writes them.
            val part = Files.createTempFile(file.parent, "cmake", ".tmp")
            Files.write(part, bytes)
            Files.move(part, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING, java.nio.file.StandardCopyOption.ATOMIC_MOVE)
        }
    }

    /** A file a script writes, which may only be under the build directory: evaluating a project must not edit it. */
    private fun inBuild(path: String): Path {
        val file = resolve(path, directory.binary)
        if (!file.startsWith(settings.binaryDir)) fail("this writes to $file, outside the build directory")
        return file
    }

    private fun parseArguments(a: List<String>) {
        if (a.firstOrNull() == "PARSE_ARGV") fail("cmake_parse_arguments(PARSE_ARGV) is not supported")
        if (a.size < 4) fail("cmake_parse_arguments needs a prefix and three keyword lists")
        val prefix = a[0]
        val options = list(a[1])
        val single = list(a[2])
        val multi = list(a[3])
        for (o in options) scope["${prefix}_$o"] = "FALSE"
        for (o in single + multi) scope["${prefix}_$o"] = null
        val rest = ArrayList<String>()
        var key: String? = null
        val values = LinkedHashMap<String, MutableList<String>>()
        for (v in a.drop(4)) when {
            v in options -> { scope["${prefix}_$v"] = "TRUE"; key = null }
            v in single || v in multi -> { key = v; values.getOrPut(v) { ArrayList() } }
            key != null -> { values.getValue(key).add(v); if (key in single) key = null }
            else -> rest += v
        }
        for ((k, v) in values) if (v.isNotEmpty()) scope["${prefix}_$k"] = v.joinToString(";")
        scope["${prefix}_UNPARSED_ARGUMENTS"] = rest.joinToString(";").ifEmpty { null }
    }

    /** `find_library(log-lib log)`: the system's own libraries are linked by name, a project's are looked for. */
    private fun findLibrary(a: List<String>) {
        val variable = a.firstOrNull() ?: fail("find_library needs a variable")
        if (variable(variable)?.endsWith("-NOTFOUND") == false) return
        val words = a.drop(1)
        fun section(vararg names: String): List<String> = words.indexOfFirst { it in names }.takeIf { it >= 0 }
            ?.let { i -> words.drop(i + 1).takeWhile { it !in FIND_KEYWORDS } }.orEmpty()
        val names = if (words.firstOrNull() == "NAMES") section("NAMES") else words.takeWhile { it !in FIND_KEYWORDS }.take(1)
        val dirs = section("PATHS", "HINTS") + if ("NAMES" in words || "PATHS" in words || "HINTS" in words) emptyList() else words.drop(1).filter { it !in FIND_KEYWORDS }
        for (d in dirs) for (n in names) for (f in listOf("lib$n.so", "lib$n.a", n)) {
            val file = resolve(d, directory.source).resolve(f)
            if (Files.isRegularFile(file)) { cache[variable] = file.toString(); return }
        }
        val system = names.firstOrNull { it in SYSTEM_LIBRARIES }
        if (system == null && "REQUIRED" in words) fail("no library named ${names.joinToString(" or ")} here")
        cache[variable] = system ?: "$variable-NOTFOUND"
    }

    private fun findPackage(a: List<String>) {
        val name = a.firstOrNull() ?: fail("find_package needs a name")
        val root = variable("${name}_DIR")
        val config = root?.let { d -> listOf("${name}Config.cmake", "${name.lowercase()}-config.cmake").map { resolve(d, directory.source).resolve(it) }.firstOrNull(::isFile) }
        when {
            config != null -> { runFile(config); if (variable("${name}_FOUND") == null) scope["${name}_FOUND"] = "1" }
            // pthreads are part of Android's libc.
            name == "Threads" -> {
                scope["Threads_FOUND"] = "TRUE"
                scope["CMAKE_THREAD_LIBS_INIT"] = ""
                if ("Threads::Threads" !in targets) {
                    val threads = CMakeTarget("Threads::Threads", TargetKind.INTERFACE, true, directory, at.file, at.line)
                    threads.options += Scoped("-pthread", own = false, users = true)
                    threads.links += Scoped("-pthread", own = false, users = true)
                    targets[threads.name] = threads
                }
            }
            // The one library of its kind that Android has for every app.
            name == "ZLIB" -> {
                scope["ZLIB_FOUND"] = "TRUE"
                scope["ZLIB_LIBRARIES"] = "z"
                scope["ZLIB_INCLUDE_DIRS"] = ""
                if ("ZLIB::ZLIB" !in targets && "ZLIB::ZLIB" !in aliases) targets["ZLIB::ZLIB"] =
                    CMakeTarget("ZLIB::ZLIB", TargetKind.INTERFACE, true, directory, at.file, at.line).also { it.links += Scoped("z", own = false, users = true) }
            }
            "REQUIRED" in a -> fail("the package $name is not available. Add its sources with add_subdirectory, or set ${name}_DIR to a folder with ${name}Config.cmake")
            else -> scope["${name}_FOUND"] = "FALSE"
        }
    }

    // ---- Targets ----------------------------------------------------------------------------------------

    private fun addLibrary(a: List<String>) {
        val name = a.firstOrNull() ?: fail("add_library needs a name")
        if (a.getOrNull(1) == "ALIAS") { aliases[name] = a.getOrNull(2) ?: fail("ALIAS needs a target"); return }
        val kind = when (a.getOrNull(1)) {
            "SHARED", "MODULE" -> TargetKind.SHARED
            "STATIC" -> TargetKind.STATIC
            "OBJECT" -> TargetKind.OBJECT
            "INTERFACE" -> TargetKind.INTERFACE
            "UNKNOWN" -> TargetKind.STATIC
            else -> null
        }
        val rest = a.drop(if (kind == null) 1 else 2)
        val shared = variable("BUILD_SHARED_LIBS")?.let { constant(it) ?: true } ?: false
        declare(name, kind ?: if (shared) TargetKind.SHARED else TargetKind.STATIC, rest.filter { it !in setOf("IMPORTED", "GLOBAL", "EXCLUDE_FROM_ALL") }, "IMPORTED" in rest, "EXCLUDE_FROM_ALL" in rest)
    }

    private fun declare(name: String, kind: TargetKind, sources: List<String>, imported: Boolean = false, excluded: Boolean = false) {
        if (name in targets) fail("there is already a target named $name")
        val t = CMakeTarget(name, kind, imported, directory, at.file, at.line)
        t.sources += sources.map { Scoped(source(it), own = true, users = false) }
        t.excluded = excluded || directory.excluded
        // An imported target describes a finished library: how this directory compiles has no part in it.
        if (!imported && kind != TargetKind.INTERFACE) {
            t.system += directory.system
            directory.includes.forEach { t.includes += Scoped(it, own = true, users = false) }
            directory.options.forEach { t.options += Scoped(it, own = true, users = false) }
            directory.linkOptions.forEach { t.linkOptions += Scoped(it, own = true, users = false) }
            directory.linkDirectories.forEach { t.linkDirectories += Scoped(it, own = true, users = false) }
            directory.targets += t
        }
        for ((variable, property) in INITIAL_PROPERTIES) variable(variable)?.let { t.properties[property] = it }
        if (!imported && kind != TargetKind.INTERFACE) directory.linkLibraries.forEach { t.links += Scoped(it, own = true, users = true) }
        targets[name] = t
    }

    fun find(name: String): CMakeTarget? = targets[aliases[name] ?: name]

    private fun target(name: String): CMakeTarget = find(name) ?: fail("there is no target named $name")

    private fun scoped(command: String, a: List<String>, each: (CMakeTarget, String, Boolean, Boolean) -> Unit) {
        val t = target(a.firstOrNull() ?: fail("$command needs a target"))
        var own = true
        var users = true
        for (v in a.drop(1)) when (v) {
            "PRIVATE", "LINK_PRIVATE" -> { own = true; users = false }
            "PUBLIC", "LINK_PUBLIC" -> { own = true; users = true }
            "INTERFACE", "LINK_INTERFACE_LIBRARIES" -> { own = false; users = true }
            else -> each(t, v, own, users)
        }
    }

    /** [a] without the libraries only a debug build links: `debug name` pairs, and the words that mark the others. */
    private fun withoutDebug(a: List<String>): List<String> =
        a.filterIndexed { i, v -> v != "general" && v != "optimized" && v != "debug" && a.getOrNull(i - 1) != "debug" }

    /** The answer to a `check_...` command, from the compiler that will build the project. */
    private fun probe(name: String, a: List<String>): String {
        fun yes(b: Boolean) = if (b) "1" else ""
        val cpp = "cxx" in name || a[0] == "CXX"
        val required = variable("CMAKE_REQUIRED_DEFINITIONS")?.let(::list).orEmpty() +
            CMakeProject.words(variable("CMAKE_REQUIRED_FLAGS").orEmpty()) + variable("CMAKE_REQUIRED_INCLUDES")?.let(::list).orEmpty().map { "-I$it" }
        val libraries = variable("CMAKE_REQUIRED_LIBRARIES")?.let(::list).orEmpty().map { if (it.startsWith("-")) it else "-l$it" }
        fun ask(source: String, flags: List<String> = emptyList(), link: List<String>? = libraries): Boolean {
            val question = CMakeQuestion(source, cpp, required + flags, link)
            val ask = settings.compiler ?: run {
                messages += where("$name is answered with no: there is no compiler to ask")
                return false
            }
            return ask(question)
        }
        fun includes(files: String) = list(files).joinToString("") { "#include <$it>\n" }
        val main = "int main(void) { return 0; }\n"
        return when (name) {
            "check_include_file", "check_include_files", "check_include_file_cxx" -> yes(if (required.isEmpty() && list(a[0]).all(::hasHeader)) true else ask(includes(a[0]) + main, link = null))
            "check_c_compiler_flag", "check_cxx_compiler_flag" -> yes(ask(main, listOf("-Werror") + CMakeProject.words(a[0]), link = null))
            "check_linker_flag" -> yes(ask(main, link = CMakeProject.words(a[1].replace("LINKER:", "-Wl,"))))
            "check_c_source_compiles", "check_cxx_source_compiles" -> yes(ask(a[0]))
            "check_function_exists" -> yes(ask("char ${a[0]}(void);\nint main(void) { return ${a[0]}(); }\n", listOf("-fno-builtin")))
            "check_library_exists" -> yes(ask("char ${a[1]}(void);\nint main(void) { return ${a[1]}(); }\n", listOf("-fno-builtin"), libraries + "-l${a[0]}"))
            "check_symbol_exists", "check_cxx_symbol_exists" ->
                yes(ask(includes(a[1]) + "int main(int argc, char** argv) {\n  (void)argv;\n#ifndef ${a[0]}\n  return ((int*)(&${a[0]}))[argc];\n#else\n  return 0;\n#endif\n}\n"))
            "check_struct_has_member" -> yes(ask(includes(a[2]) + "int main(void) { (void)sizeof(((${a[0]} *)0)->${a[1]}); return 0; }\n", link = null))
            "check_type_size" -> {
                val head = includes("sys/types.h;stdint.h;stddef.h;" + variable("CMAKE_EXTRA_INCLUDE_FILES").orEmpty())
                listOf(4, 8, 1, 2, 16, 12).firstOrNull { ask("${head}char size[sizeof(${a[0]}) == $it ? 1 : -1];\n$main", link = null) }?.toString().orEmpty()
            }
            else -> ""
        }
    }

    /** Pull a dependency's sources from where `-DFETCHCONTENT_SOURCE_DIR_NAME=` says they are; nothing is downloaded. */
    private fun makeAvailable(name: String) {
        val folder = variable("FETCHCONTENT_SOURCE_DIR_${name.uppercase()}")?.takeIf { it.isNotEmpty() }
            ?: fail("$name would be downloaded, which is not supported. Put its sources in the project and use add_subdirectory, or name their folder with -DFETCHCONTENT_SOURCE_DIR_${name.uppercase()}=")
        val source = resolve(folder, root)
        cache["${name.lowercase()}_SOURCE_DIR"] = source.toString()
        cache["${name.lowercase()}_BINARY_DIR"] = settings.binaryDir.resolve("_deps/$name-build").toString()
        if (Files.isRegularFile(source.resolve("CMakeLists.txt"))) builtin("add_subdirectory", listOf(source.toString(), settings.binaryDir.resolve("_deps/$name-build").toString()))
    }

    private fun hasHeader(name: String): Boolean =
        listOfNotNull(
            settings.sysroot?.resolve("usr/include"), settings.sysroot?.resolve("usr/include/c++/v1"), settings.compilerIncludes,
        ).any { Files.isRegularFile(it.resolve(name)) }

    private fun sourceProperty(file: String, name: String, value: String) {
        val s = sourceSettings.getOrPut(source(file)) { SourceSettings() }
        when (name) {
            "COMPILE_FLAGS" -> s.options += "SHELL:$value"
            "COMPILE_OPTIONS" -> s.options += list(value)
            "COMPILE_DEFINITIONS" -> s.definitions += list(value)
            "INCLUDE_DIRECTORIES" -> s.includes += list(value).map(::here)
            "LANGUAGE" -> s.language = value
            "SKIP_PRECOMPILE_HEADERS" -> s.withoutPrecompiled = constant(value) == true
            "HEADER_FILE_ONLY" -> s.headerOnly = constant(value) == true
        }
    }

    private fun directoryProperty(name: String, values: List<String>) {
        when (name) {
            "INCLUDE_DIRECTORIES" -> directory.includes += values.map(::here)
            "COMPILE_DEFINITIONS" -> directory.definitions += values
            "COMPILE_OPTIONS" -> directory.options += values
            "LINK_OPTIONS" -> directory.linkOptions += values
        }
    }

    private fun setProperty(a: List<String>) {
        val split = a.indexOf("PROPERTY")
        if (split < 0) fail("set_property needs PROPERTY")
        val append = "APPEND" in a.take(split) || "APPEND_STRING" in a.take(split)
        val name = a.getOrNull(split + 1) ?: fail("set_property needs a property")
        val values = a.drop(split + 2)
        when (a.first()) {
            "TARGET" -> a.subList(1, split).filter { !it.startsWith("APPEND") }.forEach { property(target(it), name, values, append) }
            "DIRECTORY" -> directoryProperty(name, values)
            "SOURCE" -> a.subList(1, split).filter { !it.startsWith("APPEND") }.forEach { sourceProperty(it, name, values.joinToString(";")) }
            "GLOBAL" -> {
                val before = globals[name].takeIf { append }
                globals[name] = (listOfNotNull(before?.ifEmpty { null }) + values).joinToString(";")
            }
            "CACHE", "TEST", "INSTALL" -> {}
            else -> fail("set_property(${a.first()}) is not supported")
        }
    }

    private fun property(t: CMakeTarget, name: String, values: List<String>, append: Boolean) {
        val items = values.flatMap { list(it) }
        fun <T> put(to: MutableList<Scoped<T>>, users: Boolean, v: List<T>) {
            if (!append) to.removeAll { it.users == users && it.own != users }
            to += v.map { Scoped(it, own = !users, users = users) }
        }
        when (name) {
            "INCLUDE_DIRECTORIES" -> put(t.includes, false, items.map(::here))
            "INTERFACE_INCLUDE_DIRECTORIES", "INTERFACE_SYSTEM_INCLUDE_DIRECTORIES" -> put(t.includes, true, items.map(::here))
            "COMPILE_DEFINITIONS" -> put(t.definitions, false, items)
            "INTERFACE_COMPILE_DEFINITIONS" -> put(t.definitions, true, items)
            "COMPILE_OPTIONS" -> put(t.options, false, items)
            "INTERFACE_COMPILE_OPTIONS" -> put(t.options, true, items)
            "LINK_OPTIONS" -> put(t.linkOptions, false, items)
            "LINK_LIBRARIES" -> put(t.links, false, items)
            "INTERFACE_LINK_LIBRARIES" -> put(t.links, true, items)
            "COMPILE_FLAGS" -> t.options += Scoped("SHELL:" + values.joinToString(" "), own = true, users = false)
            "LINK_FLAGS" -> t.linkOptions += Scoped("SHELL:" + values.joinToString(" "), own = true, users = false)
            else -> t.properties[name] = if (append && t.properties[name] != null) t.properties[name] + ";" + values.joinToString(";") else values.joinToString(";")
        }
    }

    // ---- Paths and errors -------------------------------------------------------------------------------

    /** A source: beside the script unless it says otherwise, or in the build directory when a script made it there. */
    private fun source(path: String): String {
        if (path.startsWith("$<")) return path
        val file = ndkPath(resolve(path, directory.source))
        if (!Files.exists(file)) resolve(path, directory.binary).takeIf { it in written || Files.exists(it) }?.let { return it.toString() }
        return file.toString()
    }

    /** An include or link directory, with a generator expression left for later. */
    private fun here(path: String): String =
        if (path.startsWith("$<")) path else ndkPath(resolve(path, directory.source)).toString()

    private fun resolve(path: String, base: Path): Path = base.resolve(path).normalize()

    private fun ndkPath(path: Path): Path = settings.ndkPath(path)

    fun where(text: String) = "${Paths.get(at.file).fileName}:${at.line}: $text"

    fun fail(why: String): Nothing = throw CMakeException(at.file, at.line, why)

    companion object {
        /** Stands for the NDK in a script: the plugin has no NDK folder, only the parts [ndkPath] finds. */
        const val NDK = "/android-ndk"
        const val FEATURE_STD = "std:"
        private const val MAX_DEPTH = 200
        private const val MAX_STEPS = 2_000_000

        fun CMakeSettings.ndkPath(path: Path): Path {
            val glue = "$NDK/sources/android/native_app_glue"
            val text = path.toString()
            return if (glueDir != null && (text == glue || text.startsWith("$glue/"))) glueDir.resolve(text.removePrefix(glue).trimStart('/')) else path
        }

        private val UNARY = setOf("DEFINED", "TARGET", "COMMAND", "POLICY", "EXISTS", "IS_DIRECTORY", "IS_ABSOLUTE", "IS_SYMLINK")
        private val BINARY = setOf(
            "MATCHES", "IN_LIST", "STREQUAL", "STRLESS", "STRGREATER", "STRLESS_EQUAL", "STRGREATER_EQUAL",
            "EQUAL", "LESS", "GREATER", "LESS_EQUAL", "GREATER_EQUAL",
            "VERSION_EQUAL", "VERSION_LESS", "VERSION_GREATER", "VERSION_LESS_EQUAL", "VERSION_GREATER_EQUAL",
        )
        /** Commands that try the compiler, and which argument names the variable for the answer. */
        private val PROBES = mapOf(
            "check_c_compiler_flag" to 1, "check_cxx_compiler_flag" to 1,
            "check_include_file" to 1, "check_include_files" to 1, "check_include_file_cxx" to 1,
            "check_function_exists" to 1, "check_symbol_exists" to 2, "check_cxx_symbol_exists" to 2,
            "check_library_exists" to 3, "check_type_size" to 1, "check_c_source_compiles" to 1, "check_cxx_source_compiles" to 1,
            "check_ipo_supported" to 1, "check_struct_has_member" to 3, "check_linker_flag" to 2,
        )
        private val MODULES = setOf(
            "CheckCCompilerFlag", "CheckCXXCompilerFlag", "CheckIncludeFile", "CheckIncludeFiles", "CheckIncludeFileCXX",
            "CheckFunctionExists", "CheckSymbolExists", "CheckCXXSymbolExists", "CheckLibraryExists", "CheckTypeSize",
            "CheckCSourceCompiles", "CheckCXXSourceCompiles", "CheckIPOSupported", "CheckStructHasMember", "CheckLinkerFlag",
            "CMakeParseArguments", "CMakePackageConfigHelpers", "CMakeDependentOption", "CMakePushCheckState", "FetchContent", "FindPkgConfig", "FindPackageHandleStandardArgs", "CTest", "CPack", "FeatureSummary", "CheckCSourceRuns", "InstallRequiredSystemLibraries",
        )
        private val KNOWN = setOf("add_library", "add_executable", "set", "target_sources", "target_link_libraries")
        private val FIND_KEYWORDS = setOf("NAMES", "PATHS", "HINTS", "PATH_SUFFIXES", "DOC", "REQUIRED", "NO_DEFAULT_PATH", "NO_CMAKE_FIND_ROOT_PATH", "CMAKE_FIND_ROOT_PATH_BOTH")
        private val SYSTEM_LIBRARIES = setOf(
            "log", "android", "c", "m", "dl", "z", "EGL", "GLESv1_CM", "GLESv2", "GLESv3", "vulkan", "jnigraphics",
            "OpenSLES", "OpenMAXAL", "aaudio", "mediandk", "camera2ndk", "neuralnetworks", "sync", "stdc++", "nativewindow",
        )
        private val REQUIRED = listOf("DEFINITIONS", "FLAGS", "INCLUDES", "LIBRARIES", "LINK_OPTIONS").map { "CMAKE_REQUIRED_$it" }
        private val STANDARD = Regex("(cxx|c)_std_(\\d+)")
        private val BACK_REFERENCE = Regex("\\\\(\\d)")
        private val DEFINE = Regex("\\s*#\\s*cmakedefine(01)?\\s+(\\w+)(.*)")
        private val AT_VARIABLE = Regex("@(\\w+)@")
        private val BRACED_VARIABLE = Regex("\\$\\{(\\w+)\\}")

        private val INITIAL_PROPERTIES = mapOf(
            "CMAKE_CXX_STANDARD" to "CXX_STANDARD", "CMAKE_C_STANDARD" to "C_STANDARD",
            "CMAKE_CXX_EXTENSIONS" to "CXX_EXTENSIONS", "CMAKE_C_EXTENSIONS" to "C_EXTENSIONS",
            "CMAKE_CXX_VISIBILITY_PRESET" to "CXX_VISIBILITY_PRESET", "CMAKE_C_VISIBILITY_PRESET" to "C_VISIBILITY_PRESET",
            "CMAKE_VISIBILITY_INLINES_HIDDEN" to "VISIBILITY_INLINES_HIDDEN",
        )
    }
}

/** `math(EXPR)`: integers with the usual operators and parentheses. */
private class Arithmetic(private val text: String, private val fail: () -> Nothing) {
    private var i = 0

    fun value(): Long = level(0).also { blank(); if (i < text.length) fail() }

    private fun level(n: Int): Long {
        if (n == LEVELS.size) return unary()
        var left = level(n + 1)
        while (true) {
            blank()
            val op = LEVELS[n].firstOrNull { text.startsWith(it, i) } ?: return left
            i += op.length
            val right = level(n + 1)
            if ((op == "/" || op == "%") && right == 0L) fail()
            left = when (op) {
                "|" -> left or right; "^" -> left xor right; "&" -> left and right
                "<<" -> left shl right.toInt(); ">>" -> left shr right.toInt()
                "+" -> left + right; "-" -> left - right
                "*" -> left * right; "/" -> left / right; else -> left % right
            }
        }
    }

    private fun unary(): Long {
        blank()
        if (i >= text.length) fail()
        when (text[i]) {
            '-' -> { i++; return -unary() }
            '+' -> { i++; return unary() }
            '~' -> { i++; return unary().inv() }
            '(' -> { i++; val v = level(0); blank(); if (i >= text.length || text[i] != ')') fail(); i++; return v }
        }
        val start = i
        while (i < text.length && text[i].isLetterOrDigit()) i++
        val word = text.substring(start, i)
        return (if (word.startsWith("0x")) word.substring(2).toLongOrNull(16) else word.toLongOrNull()) ?: fail()
    }

    private fun blank() { while (i < text.length && text[i].isWhitespace()) i++ }

    private companion object {
        val LEVELS = listOf(listOf("|"), listOf("^"), listOf("&"), listOf("<<", ">>"), listOf("+", "-"), listOf("*", "/", "%"))
    }
}
