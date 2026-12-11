package dev.homedroid

// Pure-Kotlin parser for the YAML subset that docker-compose files use. No Android imports.
// Scalars are always strings (isNull marks empty / ~ / null). Anchors, aliases and `<<` merges
// are expanded while counting nodes, so alias bombs hit MAX_NODES instead of memory.

sealed class YNode { abstract val line: Int }
class YScalar(val value: String, val isNull: Boolean, override val line: Int) : YNode()
class YList(val items: List<YNode>, override val line: Int) : YNode()
class YEntry(val keyLine: Int, val value: YNode)
class YMap(val entries: Map<String, YEntry>, override val line: Int) : YNode()

object YamlCore {
    class Error(val code: String, val line: Int) : Exception("$code at line $line")

    const val MAX_BYTES = 65536
    const val MAX_DEPTH = 32
    const val MAX_NODES = 20000

    /** Parses one YAML document. Lines in nodes and errors are 1-based. */
    fun parse(text: String): YNode {
        if (text.length > MAX_BYTES || text.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            throw Error("yaml_too_big", 1)
        }
        val normalized = text.removePrefix("\uFEFF").replace("\r\n", "\n").replace('\r', '\n')
        return YamlParser(normalized).parseDocument()
    }
}

private class YamlParser(private val src: String) {
    private class Anchor(val node: YNode, val size: Int, val height: Int)
    private class Key(val name: String, val valueCol: Int, val merge: Boolean)

    private val lines = src.split('\n')
    private val lineStarts = IntArray(lines.size).also {
        var offset = 0
        for (i in lines.indices) { it[i] = offset; offset += lines[i].length + 1 }
    }
    private val anchors = HashMap<String, Anchor>()

    private var pos = 0       // scanner offset into src (flow collections and quoted scalars)
    private var ln = 0        // next line index the block reader has not consumed yet
    private var nodes = 0
    private var depth = 0     // collections currently open
    private var deepest = 0   // deepest collection level seen, used for anchor heights

    private fun err(code: String, line: Int) = YamlCore.Error(code, line)

    // ---- document ----

    fun parseDocument(): YNode {
        val first = nextContent(0, allowStart = true)
        if (first == -1) return YScalar("", true, 1)
        val t = lines[first]
        val rootIndent: Int
        val root: YNode
        if (isMarker(t, "---")) {
            val c = skipWs(t, 3)
            if (c >= t.length || isCommentAt(t, c)) {
                val nx = nextContent(first + 1)
                if (nx == -1) return YScalar("", true, 1)
                rootIndent = indentOf(lines[nx])
                root = parseInline(nx, rootIndent, -1, BLOCK)
            } else {
                rootIndent = c
                root = parseInline(first, c, -1, BLOCK)
            }
        } else {
            rootIndent = indentOf(lines[first])
            root = parseInline(first, rootIndent, -1, BLOCK)
        }
        val rest = nextContent(ln)
        if (rest != -1) {
            throw err(if (indentOf(lines[rest]) == rootIndent) "yaml_syntax" else "yaml_indent", rest + 1)
        }
        return root
    }

    // ---- block structure ----

    // [anchorAbove]: the value on an earlier line was an anchor-only line; a second anchor on the
    // same node is refused, which also stops anchor-only lines from recursing without a depth.
    private fun parseInline(line: Int, col: Int, parentIndent: Int, ctx: Int, anchorAbove: Boolean = false): YNode {
        val t = lines[line]
        var c = skipWs(t, col)
        var anchor: String? = null
        while (c < t.length) {
            if (t[c] == '&') {
                val name = readName(t, c + 1)
                if (anchor != null || anchorAbove || name.isEmpty()) throw err("yaml_syntax", line + 1)
                anchor = name
                c = skipWs(t, c + 1 + name.length)
            } else if (t[c] == '!') {
                throw err("yaml_tag", line + 1)
            } else break
        }
        return withAnchor(anchor) { inlineBody(line, t, c, parentIndent, ctx, anchor != null) }
    }

    private fun inlineBody(line: Int, t: String, c: Int, parentIndent: Int, ctx: Int, anchored: Boolean): YNode {
        if (c >= t.length || isCommentAt(t, c)) return nested(line, parentIndent, ctx, anchored)
        when (t[c]) {
            '*' -> {
                val name = readName(t, c + 1)
                if (name.isEmpty()) throw err("yaml_syntax", line + 1)
                val rest = skipWs(t, c + 1 + name.length)
                if (anchored || (rest < t.length && !isCommentAt(t, rest))) throw err("yaml_syntax", line + 1)
                ln = line + 1
                return alias(name, line + 1)
            }
            '|', '>' -> return blockScalar(line, c, parentIndent)
        }
        if (ctx == BLOCK) {
            if (isDash(t, c)) {
                if (anchored) throw err("yaml_syntax", line + 1)
                return parseSeq(line, c)
            }
            if (t[c] == '?' && (c + 1 >= t.length || t[c + 1] == ' ' || t[c + 1] == '\t')) {
                throw err("yaml_complex_key", line + 1)
            }
            val key = findKey(line, c)
            if (key != null) {
                if (anchored) throw err("yaml_syntax", line + 1)
                return parseMap(line, c, key)
            }
        }
        return when (t[c]) {
            '[', '{' -> {
                pos = lineStarts[line] + c
                finishLine(flowValue(line + 1))
            }
            '"', '\'' -> {
                pos = lineStarts[line] + c
                finishLine(quoted())
            }
            else -> plainScalar(line, c, parentIndent)
        }
    }

    /** A value that starts on a later line (or is null when nothing nested follows). */
    private fun nested(line: Int, parentIndent: Int, ctx: Int, anchored: Boolean): YNode {
        ln = line + 1
        val nx = nextContent(line + 1)
        if (nx != -1) {
            val ind = indentOf(lines[nx])
            if (ind > parentIndent) return parseInline(nx, ind, parentIndent, BLOCK, anchored)
            if (ctx == MAPVAL && ind == parentIndent && isDash(lines[nx], ind)) return parseSeq(nx, ind)
        }
        return scalar("", true, line + 1)
    }

    private fun parseSeq(line: Int, indent: Int): YNode {
        tick(line + 1)
        enter(line + 1)
        val items = ArrayList<YNode>()
        var cur = line
        while (true) {
            items += parseInline(cur, indent + 1, indent, BLOCK)
            val nx = nextContent(ln)
            if (nx == -1) break
            val ind = indentOf(lines[nx])
            if (ind < indent) break
            if (ind > indent) throw err("yaml_indent", nx + 1)
            if (!isDash(lines[nx], indent)) break
            cur = nx
        }
        depth--
        return YList(items, line + 1)
    }

    private fun parseMap(line: Int, indent: Int, firstKey: Key): YNode {
        tick(line + 1)
        enter(line + 1)
        val b = MapBuilder()
        var cur = line
        var key = firstKey
        while (true) {
            val value = parseInline(cur, key.valueCol, indent, MAPVAL)
            if (key.merge) b.merge(value) else b.put(key.name, cur + 1, value)
            val nx = nextContent(ln)
            if (nx == -1) break
            val ind = indentOf(lines[nx])
            if (ind < indent) break
            if (ind > indent) throw err("yaml_indent", nx + 1)
            key = findKey(nx, indent) ?: throw keyError(nx, indent)
            cur = nx
        }
        depth--
        return YMap(b.entries, line + 1)
    }

    /** Error for a map line that has no `key:`; a flow collection or `?` used as a key is a complex key. */
    private fun keyError(line: Int, col: Int): YamlCore.Error {
        val t = lines[line]
        if (t[col] == '?' && (col + 1 >= t.length || t[col + 1] == ' ' || t[col + 1] == '\t')) {
            return err("yaml_complex_key", line + 1)
        }
        if (t[col] == '[' || t[col] == '{') {
            pos = lineStarts[line] + col
            flowValue(line + 1)
            var p = pos
            while (p < src.length && (src[p] == ' ' || src[p] == '\t')) p++
            if (p < src.length && src[p] == ':') return err("yaml_complex_key", line + 1)
        }
        return err("yaml_syntax", line + 1)
    }

    /** `key:` at [col] of [line], or null when the text there is a plain value instead. */
    private fun findKey(line: Int, col: Int): Key? {
        val t = lines[line]
        val first = t[col]
        if (first == '[' || first == '{' || first == '*' || first == '&' || first == '|' || first == '>') return null
        if (first == '"' || first == '\'') {
            pos = lineStarts[line] + col
            val name = quotedText()
            if (lineOf(pos) != line) return null // a multi-line quoted scalar is never a key
            val off = pos - lineStarts[line]
            val c = skipWs(t, off)
            if (c < t.length && t[c] == ':' && (c + 1 >= t.length || t[c + 1] == ' ' || t[c + 1] == '\t')) {
                return Key(name, c + 1, false)
            }
            return null
        }
        var i = col
        while (i < t.length) {
            val ch = t[i]
            if (ch == '#' && i > col && (t[i - 1] == ' ' || t[i - 1] == '\t')) return null
            if (ch == ':' && (i + 1 >= t.length || t[i + 1] == ' ' || t[i + 1] == '\t')) {
                val name = t.substring(col, i).trimEnd()
                if (name.isEmpty()) throw err("yaml_syntax", line + 1)
                return Key(name, i + 1, name == "<<")
            }
            i++
        }
        return null
    }

    private fun plainScalar(line: Int, c: Int, parentIndent: Int): YNode {
        val t = lines[line]
        val sb = StringBuilder(t.substring(c, commentStart(t, c)).trimEnd())
        if (hasMappingColon(sb)) throw err("yaml_syntax", line + 1)
        var next = line + 1
        // Continuation lines of a multi-line plain scalar (folded with single spaces).
        while (next < lines.size && commentStart(t, c) == t.length) {
            val l = lines[next]
            val k = skipWs(l, 0)
            if (k >= l.length || l[k] == '#' || indentOf(l) <= parentIndent || isMarker(l, "---") || isMarker(l, "...")) break
            val piece = l.substring(k, commentStart(l, k)).trimEnd()
            if (hasMappingColon(piece)) throw err("yaml_indent", next + 1)
            sb.append(' ').append(piece)
            next++
            if (commentStart(l, k) != l.length) break
        }
        ln = next
        val v = sb.toString()
        return scalar(v, v == "~" || v == "null" || v == "Null" || v == "NULL" || v.isEmpty(), line + 1)
    }

    private fun blockScalar(line: Int, c: Int, parentIndent: Int): YNode {
        val t = lines[line]
        val folded = t[c] == '>'
        var i = c + 1
        if (i < t.length && t[i].isDigit()) throw err("yaml_syntax", line + 1)
        var chomp = ' '
        if (i < t.length && (t[i] == '-' || t[i] == '+')) { chomp = t[i]; i++ }
        if (i < t.length && t[i].isDigit()) throw err("yaml_syntax", line + 1)
        i = skipWs(t, i)
        if (i < t.length && !isCommentAt(t, i)) throw err("yaml_syntax", line + 1)

        val body = ArrayList<String>()
        var contentIndent = -1
        var next = line + 1
        while (next < lines.size) {
            val l = lines[next]
            if (skipWs(l, 0) >= l.length) { body += ""; next++; continue }
            val ind = indentOf(l)
            if (contentIndent == -1) {
                if (ind <= parentIndent) break
                contentIndent = ind
            } else if (ind < contentIndent) break
            body += l.substring(contentIndent)
            next++
        }
        ln = next
        var trailing = 0
        while (body.isNotEmpty() && body.last().isEmpty()) { body.removeAt(body.size - 1); trailing++ }
        val text = if (folded) fold(body) else body.joinToString("\n")
        val value = when {
            body.isEmpty() -> if (chomp == '+') "\n".repeat(trailing) else ""
            chomp == '-' -> text
            chomp == '+' -> text + "\n".repeat(trailing + 1)
            else -> text + "\n"
        }
        return scalar(value, false, line + 1)
    }

    private fun fold(body: List<String>): String {
        val sb = StringBuilder()
        var prev: String? = null
        var blanks = 0
        for (l in body) {
            if (l.isEmpty()) { blanks++; continue }
            val p = prev
            if (p == null) {
                sb.append("\n".repeat(blanks))
            } else {
                val special = l[0] == ' ' || l[0] == '\t' || p[0] == ' ' || p[0] == '\t'
                if (blanks == 0) sb.append(if (special) "\n" else " ")
                else sb.append("\n".repeat(blanks)).append(if (special) "\n" else "")
            }
            sb.append(l)
            prev = l
            blanks = 0
        }
        return sb.toString()
    }

    // ---- line helpers ----

    /** Next non-blank, non-comment line at or after [from], or -1. Refuses tabs and extra documents. */
    private fun nextContent(from: Int, allowStart: Boolean = false): Int {
        var i = from
        while (i < lines.size) {
            val l = lines[i]
            val k = skipWs(l, 0)
            if (k >= l.length || l[k] == '#') { i++; continue }
            if (l.substring(0, k).indexOf('\t') >= 0) throw err("yaml_tab", i + 1)
            if (isMarker(l, "---")) {
                if (allowStart) return i
                throw err("yaml_multidoc", i + 1)
            }
            if (isMarker(l, "...")) {
                for (j in i + 1 until lines.size) {
                    val r = lines[j]
                    val rk = skipWs(r, 0)
                    if (rk < r.length && r[rk] != '#') throw err("yaml_multidoc", j + 1)
                }
                return -1
            }
            return i
        }
        return -1
    }

    private fun isMarker(l: String, m: String) = l.startsWith(m) && (l.length == 3 || l[3] == ' ' || l[3] == '\t')
    private fun isDash(t: String, c: Int) = c < t.length && t[c] == '-' && (c + 1 >= t.length || t[c + 1] == ' ' || t[c + 1] == '\t')
    private fun isCommentAt(t: String, c: Int) = t[c] == '#' && (c == 0 || t[c - 1] == ' ' || t[c - 1] == '\t')
    private fun skipWs(t: String, from: Int): Int { var c = from; while (c < t.length && (t[c] == ' ' || t[c] == '\t')) c++; return c }
    private fun indentOf(t: String): Int { var c = 0; while (c < t.length && t[c] == ' ') c++; return c }

    private fun commentStart(t: String, from: Int): Int {
        for (i in from until t.length) if (t[i] == '#' && i > 0 && (t[i - 1] == ' ' || t[i - 1] == '\t')) return i
        return t.length
    }

    private fun hasMappingColon(s: CharSequence): Boolean {
        for (i in s.indices) if (s[i] == ':' && (i + 1 >= s.length || s[i + 1] == ' ' || s[i + 1] == '\t')) return true
        return false
    }

    private fun readName(t: String, from: Int): String {
        var i = from
        while (i < t.length && " \t,[]{}".indexOf(t[i]) < 0 && t[i] != '\n') i++
        return t.substring(from, i)
    }

    private fun lineOf(off: Int): Int {
        var lo = 0
        var hi = lineStarts.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) / 2
            if (lineStarts[mid] <= off) lo = mid else hi = mid - 1
        }
        return lo
    }

    // ---- node bookkeeping ----

    private fun tick(line: Int) {
        if (++nodes > YamlCore.MAX_NODES) throw err("yaml_too_many_nodes", line)
    }

    private fun enter(line: Int) {
        if (++depth > YamlCore.MAX_DEPTH) throw err("yaml_too_deep", line)
        if (depth > deepest) deepest = depth
    }

    private fun scalar(value: String, isNull: Boolean, line: Int): YScalar {
        tick(line)
        return YScalar(value, isNull, line)
    }

    private fun withAnchor(name: String?, body: () -> YNode): YNode {
        if (name == null) return body()
        val nodesBefore = nodes
        val savedDeepest = deepest
        deepest = depth
        val node = body()
        anchors[name] = Anchor(node, nodes - nodesBefore, deepest - depth)
        deepest = maxOf(savedDeepest, deepest)
        return node
    }

    /** Aliases share the anchored node; their expanded size counts toward the node and depth limits. */
    private fun alias(name: String, line: Int): YNode {
        val a = anchors[name] ?: throw err("yaml_alias", line)
        nodes += a.size
        if (nodes > YamlCore.MAX_NODES) throw err("yaml_too_many_nodes", line)
        if (depth + a.height > YamlCore.MAX_DEPTH) throw err("yaml_too_deep", line)
        deepest = maxOf(deepest, depth + a.height)
        return a.node
    }

    private inner class MapBuilder {
        val entries = LinkedHashMap<String, YEntry>()
        private val explicit = HashSet<String>()

        fun put(key: String, keyLine: Int, value: YNode) {
            if (!explicit.add(key)) throw err("yaml_dup_key", keyLine)
            entries[key] = YEntry(keyLine, value)
        }

        fun merge(value: YNode) {
            when (value) {
                is YMap -> mergeMap(value)
                is YList -> for (item in value.items) mergeMap(item as? YMap ?: throw err("yaml_syntax", item.line))
                else -> throw err("yaml_syntax", value.line)
            }
        }

        private fun mergeMap(m: YMap) {
            for ((k, e) in m.entries) if (!entries.containsKey(k)) entries[k] = e
        }
    }

    // ---- scanner: flow collections and quoted scalars ----

    /** After a flow collection or quoted scalar the rest of the line may only hold a comment. */
    private fun finishLine(node: YNode): YNode {
        var p = pos
        while (p < src.length && (src[p] == ' ' || src[p] == '\t')) p++
        val line = lineOf(minOf(p, src.length))
        if (p < src.length && src[p] != '\n') {
            if (src[p] == '#' && p > pos) {
                // comment
            } else if (src[p] == ':' && node !is YScalar) {
                throw err("yaml_complex_key", line + 1)
            } else {
                throw err("yaml_syntax", line + 1)
            }
        }
        ln = line + 1
        return node
    }

    private fun skipFlowWs() {
        while (pos < src.length) {
            val ch = src[pos]
            if (ch == ' ' || ch == '\t' || ch == '\n') pos++
            else if (ch == '#' && (pos == 0 || " \t\n".indexOf(src[pos - 1]) >= 0)) {
                while (pos < src.length && src[pos] != '\n') pos++
            } else break
        }
    }

    private fun flowValue(ctxLine: Int): YNode {
        skipFlowWs()
        if (pos >= src.length) throw err("yaml_unterminated", ctxLine)
        return when (src[pos]) {
            '[' -> flowSeq()
            '{' -> flowMap()
            '"', '\'' -> quoted()
            '*' -> {
                val line = lineOf(pos) + 1
                val name = readName(src, pos + 1)
                if (name.isEmpty()) throw err("yaml_syntax", line)
                pos += 1 + name.length
                alias(name, line)
            }
            '&' -> {
                val line = lineOf(pos) + 1
                val name = readName(src, pos + 1)
                if (name.isEmpty()) throw err("yaml_syntax", line)
                pos += 1 + name.length
                skipFlowWs()
                if (pos < src.length && src[pos] == '&') throw err("yaml_syntax", lineOf(pos) + 1)
                withAnchor(name) { flowValue(ctxLine) }
            }
            '!' -> throw err("yaml_tag", lineOf(pos) + 1)
            else -> {
                val line = lineOf(pos) + 1
                val v = flowPlainText(line)
                scalar(v, v == "~" || v == "null" || v == "Null" || v == "NULL", line)
            }
        }
    }

    private fun flowPlainText(line: Int): String {
        val start = pos
        while (pos < src.length) {
            val ch = src[pos]
            if (ch == ',' || ch == '[' || ch == ']' || ch == '{' || ch == '}' || ch == '\n') break
            if (ch == ':' && (pos + 1 >= src.length || " \t\n,[]{}".indexOf(src[pos + 1]) >= 0)) break
            if (ch == '#' && pos > start && (src[pos - 1] == ' ' || src[pos - 1] == '\t')) break
            pos++
        }
        val v = src.substring(start, pos).trim()
        if (v.isEmpty()) throw err("yaml_syntax", line)
        return v
    }

    private fun flowSeq(): YNode {
        val startLine = lineOf(pos) + 1
        tick(startLine)
        enter(startLine)
        pos++
        val items = ArrayList<YNode>()
        while (true) {
            skipFlowWs()
            if (pos >= src.length) throw err("yaml_unterminated", startLine)
            if (src[pos] == ']') { pos++; break }
            items += flowValue(startLine)
            skipFlowWs()
            if (pos >= src.length) throw err("yaml_unterminated", startLine)
            when (src[pos]) {
                ',' -> pos++
                ']' -> {}
                else -> throw err("yaml_syntax", lineOf(pos) + 1)
            }
        }
        depth--
        return YList(items, startLine)
    }

    private fun flowMap(): YNode {
        val startLine = lineOf(pos) + 1
        tick(startLine)
        enter(startLine)
        pos++
        val b = MapBuilder()
        while (true) {
            skipFlowWs()
            if (pos >= src.length) throw err("yaml_unterminated", startLine)
            if (src[pos] == '}') { pos++; break }
            val keyLine = lineOf(pos) + 1
            val ch = src[pos]
            val key: String
            var merge = false
            when {
                ch == '"' || ch == '\'' -> key = quotedText()
                ch == '[' || ch == '{' -> throw err("yaml_complex_key", keyLine)
                ch == '?' && pos + 1 < src.length && " \t\n".indexOf(src[pos + 1]) >= 0 -> throw err("yaml_complex_key", keyLine)
                else -> { key = flowPlainText(keyLine); merge = key == "<<" }
            }
            skipFlowWs()
            if (pos >= src.length) throw err("yaml_unterminated", startLine)
            val value: YNode
            if (src[pos] == ':') {
                pos++
                skipFlowWs()
                if (pos >= src.length) throw err("yaml_unterminated", startLine)
                value = if (src[pos] == ',' || src[pos] == '}') scalar("", true, keyLine) else flowValue(startLine)
            } else {
                value = scalar("", true, keyLine)
            }
            if (merge) b.merge(value) else b.put(key, keyLine, value)
            skipFlowWs()
            if (pos >= src.length) throw err("yaml_unterminated", startLine)
            when (src[pos]) {
                ',' -> pos++
                '}' -> {}
                else -> throw err("yaml_syntax", lineOf(pos) + 1)
            }
        }
        depth--
        return YMap(b.entries, startLine)
    }

    private fun quoted(): YScalar {
        val line = lineOf(pos) + 1
        return scalar(quotedText(), false, line)
    }

    /** Reads a quoted scalar at [pos]; leaves [pos] just past the closing quote. */
    private fun quotedText(): String {
        val startLine = lineOf(pos) + 1
        val q = src[pos]
        pos++
        val sb = StringBuilder()
        var protectedLen = 0
        while (true) {
            if (pos >= src.length) throw err("yaml_unterminated", startLine)
            val ch = src[pos]
            if (ch == q) {
                if (q == '\'' && pos + 1 < src.length && src[pos + 1] == '\'') {
                    sb.append('\''); pos += 2; protectedLen = sb.length
                    continue
                }
                pos++
                return sb.toString()
            }
            if (ch == '\n') {
                while (sb.length > protectedLen && (sb.last() == ' ' || sb.last() == '\t')) sb.setLength(sb.length - 1)
                var breaks = 0
                while (pos < src.length && (src[pos] == '\n' || src[pos] == ' ' || src[pos] == '\t')) {
                    if (src[pos] == '\n') breaks++
                    pos++
                }
                sb.append(if (breaks == 1) " " else "\n".repeat(breaks - 1))
                protectedLen = sb.length
                continue
            }
            if (ch == '\\' && q == '"') {
                pos++
                if (pos >= src.length) throw err("yaml_unterminated", startLine)
                escape(sb, startLine)
                protectedLen = sb.length
                continue
            }
            sb.append(ch)
            pos++
        }
    }

    private fun escape(sb: StringBuilder, startLine: Int) {
        val bad = err("yaml_syntax", lineOf(pos) + 1)
        val e = src[pos]
        pos++
        when (e) {
            'n' -> sb.append('\n')
            't', '\t' -> sb.append('\t')
            'r' -> sb.append('\r')
            '0' -> sb.append('\u0000')
            'a' -> sb.append('\u0007')
            'b' -> sb.append('\b')
            'e' -> sb.append('\u001b')
            'f' -> sb.append('\u000c')
            'v' -> sb.append('\u000b')
            ' ', '"', '/', '\\' -> sb.append(e)
            'N' -> sb.append('\u0085')
            '_' -> sb.append('\u00A0')
            'L' -> sb.append('\u2028')
            'P' -> sb.append('\u2029')
            '\n' -> {
                while (pos < src.length && (src[pos] == ' ' || src[pos] == '\t')) pos++
            }
            'x', 'u', 'U' -> {
                val n = when (e) { 'x' -> 2; 'u' -> 4; else -> 8 }
                if (pos + n > src.length) throw err("yaml_unterminated", startLine)
                val hex = src.substring(pos, pos + n)
                val cp = hex.toLongOrNull(16)
                if (cp == null || hex.any { !it.isLetterOrDigit() } || cp > 0x10FFFF || cp in 0xD800..0xDFFF) throw bad
                sb.appendCodePoint(cp.toInt())
                pos += n
            }
            else -> throw bad
        }
    }

    private companion object {
        const val MAPVAL = 0   // value of `key:`; may not start a nested inline block
        const val BLOCK = 1    // sequence item, nested block or document root
    }
}
