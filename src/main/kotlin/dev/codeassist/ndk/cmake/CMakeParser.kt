package dev.codeassist.ndk.cmake

/** A problem in a CMake script, at the place the user has to look. */
class CMakeException(val file: String, val line: Int, val reason: String) : Exception("$file:$line: $reason")

/** One argument as written: variables are expanded when the command runs. A bracket argument is taken as is. */
internal class CMakeArg(val text: String, val quoted: Boolean, val bracket: Boolean = false)

internal class CMakeCommand(val name: String, val args: List<CMakeArg>, val file: String, val line: Int)

/** Splits a CMake script into its commands. Parentheses inside a command's arguments are arguments themselves. */
internal class CMakeParser(private val text: String, private val file: String) {
    private var i = 0
    private var line = 1

    fun parse(): List<CMakeCommand> {
        val out = ArrayList<CMakeCommand>()
        while (true) {
            skipBlank()
            if (i >= text.length) return out
            val at = line
            val start = i
            while (i < text.length && (text[i].isLetterOrDigit() || text[i] == '_')) i++
            if (i == start) fail("expected a command, found '${text[i]}'")
            val name = text.substring(start, i).lowercase()
            skipBlank()
            if (i >= text.length || text[i] != '(') fail("expected '(' after $name")
            next()
            out += CMakeCommand(name, arguments(name), file, at)
        }
    }

    private fun arguments(name: String): List<CMakeArg> {
        val out = ArrayList<CMakeArg>()
        var depth = 0
        while (true) {
            skipBlank()
            if (i >= text.length) fail("$name( is never closed")
            when (val c = text[i]) {
                '(' -> { depth++; out += CMakeArg("(", false); next() }
                ')' -> { next(); if (depth-- == 0) return out; out += CMakeArg(")", false) }
                '"' -> out += CMakeArg(quoted(), true)
                else -> {
                    val body = if (c == '[') bracket() else null
                    out += if (body != null) CMakeArg(body, quoted = true, bracket = true) else CMakeArg(unquoted(), false)
                }
            }
        }
    }

    private fun quoted(): String {
        next()
        val sb = StringBuilder()
        while (i < text.length && text[i] != '"') {
            if (text[i] == '\\' && i + 1 < text.length) {
                // A backslash before a line break joins the lines; any other escape is resolved on expansion.
                if (text[i + 1] == '\n') { next(); next(); continue }
                sb.append(text[i]); next()
            }
            sb.append(text[i]); next()
        }
        if (i >= text.length) fail("a string is never closed")
        next()
        return sb.toString()
    }

    private fun unquoted(): String {
        val start = i
        // `$<...>` and `${...}` may hold characters that would otherwise end the argument.
        while (i < text.length) {
            val c = text[i]
            if (c == '\\' && i + 1 < text.length) { next(); next(); continue }
            if (c == '"') { quoted(); continue }
            if (c.isWhitespace() || c == '(' || c == ')' || c == '#') break
            next()
        }
        return text.substring(start, i)
    }

    /** `[[...]]` or `[=[...]=]`, or null (consuming nothing) when this bracket opens no such thing. */
    private fun bracket(): String? {
        var j = i + 1
        while (j < text.length && text[j] == '=') j++
        if (j >= text.length || text[j] != '[') return null
        val close = "]" + "=".repeat(j - i - 1) + "]"
        val end = text.indexOf(close, j + 1)
        if (end < 0) fail("a bracket argument is never closed")
        val body = text.substring(j + 1, end).removePrefix("\n")
        while (i < end + close.length) next()
        return body
    }

    private fun skipBlank() {
        while (i < text.length) {
            if (text[i] == '#') {
                next()
                if (i < text.length && text[i] == '[' && bracket() != null) continue
                while (i < text.length && text[i] != '\n') next()
            } else if (text[i].isWhitespace() || text[i] == '\uFEFF') next()
            else return
        }
    }

    private fun next() { if (text[i++] == '\n') line++ }

    private fun fail(why: String): Nothing = throw CMakeException(file, line, why)
}
