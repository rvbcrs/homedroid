package dev.homedroid

// Compose `.env` parsing and ${VAR} interpolation, following docker compose's rules. No Android imports.

object ComposeEnvCore {
    /** code: var_required, var_syntax or env_syntax. variable is "" when no variable applies. */
    class Error(val code: String, val variable: String, override val message: String, val line: Int) :
        Exception(message)

    /** Deepest ${...} nesting accepted, matching YamlCore.MAX_DEPTH, so untrusted text cannot overflow the stack. */
    const val MAX_DEPTH = 32

    private fun isNameStart(c: Char) = c in 'A'..'Z' || c in 'a'..'z' || c == '_'
    private fun isNameChar(c: Char) = isNameStart(c) || c in '0'..'9'

    private fun normalize(text: String) = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')

    // ---- .env files ----

    /** Parses a compose .env file. Values interpolate from keys defined earlier in the same file. */
    fun parseEnvFile(text: String): LinkedHashMap<String, String> {
        val out = LinkedHashMap<String, String>()
        normalize(text).split('\n').forEachIndexed { index, raw ->
            val line = index + 1
            var s = raw.trim()
            if (s.isEmpty() || s.startsWith("#")) return@forEachIndexed
            if (s.startsWith("export") && s.length > 6 && s[6].isWhitespace()) s = s.substring(7).trimStart()
            val eq = s.indexOf('=')
            if (eq < 0) throw Error("env_syntax", "", "line has no '='", line)
            val key = s.substring(0, eq).trim()
            if (key.isEmpty() || key.any { it.isWhitespace() }) throw Error("env_syntax", "", "invalid key", line)
            out[key] = parseEnvValue(s.substring(eq + 1).trimStart(), out, line)
        }
        return out
    }

    private fun parseEnvValue(v: String, vars: Map<String, String>, line: Int): String {
        if (v.startsWith("'")) {
            val end = v.indexOf('\'', 1)
            if (end < 0) throw Error("env_syntax", "", "unterminated quote", line)
            requireTrailingComment(v, end + 1, line)
            return v.substring(1, end)
        }
        if (v.startsWith("\"")) {
            val sb = StringBuilder()
            var j = 1
            while (j < v.length && v[j] != '"') {
                val c = v[j]
                val n = if (j + 1 < v.length) v[j + 1] else ' '
                if (c == '\\' && (n == '"' || n == '\\')) { sb.append(n); j += 2 }
                else if (c == '\\' && n == 'n') { sb.append('\n'); j += 2 }
                else { sb.append(c); j++ }
            }
            if (j >= v.length) throw Error("env_syntax", "", "unterminated quote", line)
            requireTrailingComment(v, j + 1, line)
            return interpolate(sb.toString(), vars, line)
        }
        var end = v.length
        for (j in v.indices) {
            if (v[j] == '#' && (j == 0 || v[j - 1].isWhitespace())) { end = j; break }
        }
        return interpolate(v.substring(0, end).trim(), vars, line)
    }

    private fun requireTrailingComment(v: String, from: Int, line: Int) {
        val rest = v.substring(from).trim()
        if (rest.isNotEmpty() && !rest.startsWith("#")) throw Error("env_syntax", "", "text after closing quote", line)
    }

    // ---- interpolation ----

    /**
     * Expands $VAR, ${VAR}, ${VAR:-w}, ${VAR-w}, ${VAR:+w}, ${VAR+w}, ${VAR:?msg}, ${VAR?msg} and $$.
     * An unset variable with no default expands to "" and is reported through onUnset.
     */
    fun interpolate(
        value: String,
        vars: Map<String, String>,
        line: Int = 0,
        onUnset: (String) -> Unit = {},
    ): String {
        if (value.indexOf('$') < 0) return value
        return Expander(value, vars, line, onUnset).run()
    }

    private class Expander(
        val s: String,
        val vars: Map<String, String>,
        val line: Int,
        val onUnset: (String) -> Unit,
    ) {
        var pos = 0
        var depth = 0

        fun run(): String = expand(inBraces = false, eval = true)

        private fun syntax(name: String, msg: String) = Error("var_syntax", name, msg, line)

        /** Reads text up to the end of s, or (inBraces) up to the closing brace, which it consumes. */
        private fun expand(inBraces: Boolean, eval: Boolean): String {
            val sb = StringBuilder()
            while (pos < s.length) {
                val c = s[pos]
                if (inBraces && c == '}') { pos++; return sb.toString() }
                if (c != '$') { sb.append(c); pos++; continue }
                val n = if (pos + 1 < s.length) s[pos + 1] else ' '
                when {
                    pos + 1 >= s.length -> throw syntax("", "invalid template: '$' at end of value")
                    n == '$' -> { sb.append('$'); pos += 2 }
                    n == '{' -> { pos += 2; sb.append(braced(eval)) }
                    isNameStart(n) -> {
                        pos++
                        val name = readName()
                        sb.append(lookup(name, eval))
                    }
                    else -> throw syntax("", "invalid template: '$' must be followed by a name, '{' or '$'")
                }
            }
            if (inBraces) throw syntax("", "missing closing brace")
            return sb.toString()
        }

        private fun readName(): String {
            val start = pos
            while (pos < s.length && isNameChar(s[pos])) pos++
            return s.substring(start, pos)
        }

        private fun lookup(name: String, eval: Boolean): String {
            val v = vars[name]
            if (v != null) return v
            if (eval) onUnset(name)
            return ""
        }

        private fun braced(eval: Boolean): String {
            if (pos >= s.length || !isNameStart(s[pos])) throw syntax("", "invalid variable name")
            val name = readName()
            if (pos >= s.length) throw syntax(name, "missing closing brace")
            if (s[pos] == '}') { pos++; return lookup(name, eval) }
            val colon = s[pos] == ':'
            if (colon) pos++
            val op = if (pos < s.length) s[pos] else ' '
            if (op != '-' && op != '+' && op != '?') throw syntax(name, "unknown operator after '$name'")
            pos++
            val v = vars[name]
            val usable = v != null && (!colon || v.isNotEmpty())
            val takeWord = when (op) {
                '-' -> !usable
                '+' -> usable
                else -> !usable
            }
            if (++depth > MAX_DEPTH) throw syntax(name, "\${...} nested too deeply")
            val word = expand(inBraces = true, eval = eval && takeWord)
            depth--
            if (!eval) return ""
            return when (op) {
                '-' -> if (usable) v!! else word
                '+' -> if (usable) word else ""
                else -> if (usable) v!! else throw Error(
                    "var_required", name, word.ifEmpty { "$name is required" }, line,
                )
            }
        }
    }

    /** Interpolates every scalar value in the tree. Map keys, key lines and node lines never change. */
    fun interpolateTree(
        node: YNode,
        vars: Map<String, String>,
        onUnset: (name: String, line: Int) -> Unit = { _, _ -> },
    ): YNode = when (node) {
        is YScalar ->
            if (node.isNull) node
            else YScalar(interpolate(node.value, vars, node.line) { onUnset(it, node.line) }, false, node.line)
        is YList -> YList(node.items.map { interpolateTree(it, vars, onUnset) }, node.line)
        is YMap -> {
            val entries = LinkedHashMap<String, YEntry>()
            for ((k, e) in node.entries) entries[k] = YEntry(e.keyLine, interpolateTree(e.value, vars, onUnset))
            YMap(entries, node.line)
        }
    }
}
