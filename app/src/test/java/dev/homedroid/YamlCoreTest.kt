package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class YamlCoreTest {
    private fun map(n: YNode): YMap = n as YMap
    private fun list(n: YNode): YList = n as YList
    private fun sc(n: YNode): YScalar = n as YScalar
    private fun YMap.at(key: String): YNode = entries[key]!!.value

    /** Compact rendering of a tree, optionally with line numbers, for tree equality checks. */
    private fun dump(n: YNode, lines: Boolean = false): String {
        val l = if (lines) "@${n.line}" else ""
        return when (n) {
            is YScalar -> (if (n.isNull) "~" else "'${n.value}'") + l
            is YList -> "[" + n.items.joinToString(",") { dump(it, lines) } + "]" + l
            is YMap -> "{" + n.entries.entries.joinToString(",") {
                "${it.key}${if (lines) "@${it.value.keyLine}" else ""}:${dump(it.value.value, lines)}"
            } + "}" + l
        }
    }

    private fun err(text: String): YamlCore.Error {
        try {
            YamlCore.parse(text)
        } catch (e: YamlCore.Error) {
            return e
        }
        fail("expected a YamlCore.Error")
        throw IllegalStateException()
    }

    private fun assertRefused(code: String, line: Int, text: String) {
        val e = err(text)
        assertEquals(code, e.code)
        assertEquals("line for $code", line, e.line)
    }

    @Test fun blockMapsAndLists() {
        val root = map(YamlCore.parse(
            "name: web\n" +
                "services:\n" +
                "  web:\n" +
                "    image: nginx\n" +
                "    ports:\n" +
                "      - \"80\"\n" +
                "      - 443\n" +
                "items:\n" +
                "  - - a\n" +
                "    - b\n" +
                "  - name: x\n" +
                "    image: y\n" +
                "  - plain\n"
        ))
        assertEquals(listOf("name", "services", "items"), root.entries.keys.toList())
        assertEquals("web", sc(root.at("name")).value)
        val web = map(map(root.at("services")).at("web"))
        assertEquals("nginx", sc(web.at("image")).value)
        assertEquals(listOf("80", "443"), list(web.at("ports")).items.map { sc(it).value })
        val items = list(root.at("items")).items
        assertEquals(3, items.size)
        assertEquals(listOf("a", "b"), list(items[0]).items.map { sc(it).value })
        val second = map(items[1])
        assertEquals("x", sc(second.at("name")).value)
        assertEquals("y", sc(second.at("image")).value)
        assertEquals("plain", sc(items[2]).value)
    }

    @Test fun sequenceAtKeyIndent() {
        val a = YamlCore.parse("ports:\n- \"80\"\n- 443\nnext: 1\n")
        val b = YamlCore.parse("ports:\n  - \"80\"\n  - 443\nnext: 1\n")
        assertEquals(dump(b), dump(a))
        assertEquals(listOf("80", "443"), list(map(a).at("ports")).items.map { sc(it).value })
        assertEquals("1", sc(map(a).at("next")).value)
        // Same inside a sequence item.
        val c = map(list(YamlCore.parse("- name: x\n  ports:\n  - a\n  image: y\n")).items[0])
        assertEquals(listOf("name", "ports", "image"), c.entries.keys.toList())
        assertEquals(listOf("a"), list(c.at("ports")).items.map { sc(it).value })
    }

    @Test fun flowCollections() {
        val root = map(YamlCore.parse("ports: [\"8080:80\", '443']\nenv: {A: 1, B: \"x y\"}\nnone: []\nnone2: {}\n"))
        assertEquals(listOf("8080:80", "443"), list(root.at("ports")).items.map { sc(it).value })
        val env = map(root.at("env"))
        assertEquals("1", sc(env.at("A")).value)
        assertEquals("x y", sc(env.at("B")).value)
        assertEquals(0, list(root.at("none")).items.size)
        assertEquals(0, map(root.at("none2")).entries.size)
        // Nested and multi-line flow collections.
        val nested = map(YamlCore.parse("k: [a, [b, c],\n  {d: e}]\n"))
        val items = list(nested.at("k")).items
        assertEquals(3, items.size)
        assertEquals("c", sc(list(items[1]).items[1]).value)
        assertEquals("e", sc(map(items[2]).at("d")).value)
    }

    @Test fun quotedScalars() {
        val root = map(YamlCore.parse(
            "a: 'it''s'\n" +
                "b: \"a\\tb\\u00e9\"\n" +
                "c: 22:22\n" +
                "d: \"line1\n" +
                "  line2\"\n" +
                "e: \"q # not a comment\"\n" +
                "'quoted key': v\n" +
                "\"other\": w\n"
        ))
        assertEquals("it's", sc(root.at("a")).value)
        assertEquals("a\tb\u00e9", sc(root.at("b")).value)
        assertEquals("22:22", sc(root.at("c")).value)
        assertEquals("line1 line2", sc(root.at("d")).value)
        assertEquals("q # not a comment", sc(root.at("e")).value)
        assertEquals("v", sc(root.at("quoted key")).value)
        assertEquals("w", sc(root.at("other")).value)
    }

    @Test fun blockScalars() {
        val root = map(YamlCore.parse(
            "a: |\n  x\n  y\n" +
                "b: |-\n  x\n  y\n" +
                "c: >\n  a\n  b\n\n  c\n" +
                "d: >-\n  a\n  b\n" +
                "e: |  # trailing comment\n  # not a comment\n    indented\n" +
                "f: |+\n  keep\n\n" +
                "g: 1\n"
        ))
        assertEquals("x\ny\n", sc(root.at("a")).value)
        assertEquals("x\ny", sc(root.at("b")).value)
        assertEquals("a b\nc\n", sc(root.at("c")).value)
        assertEquals("a b", sc(root.at("d")).value)
        assertEquals("# not a comment\n  indented\n", sc(root.at("e")).value)
        assertEquals("keep\n\n", sc(root.at("f")).value)
        assertEquals("1", sc(root.at("g")).value)
        // In a sequence item.
        val seq = list(YamlCore.parse("- |\n  one\n  two\n- next\n"))
        assertEquals("one\ntwo\n", sc(seq.items[0]).value)
        assertEquals("next", sc(seq.items[1]).value)
    }

    @Test fun comments() {
        val root = map(YamlCore.parse(
            "--- # x\n" +
                "# full line\n" +
                "key: v # c\n" +
                "  # indented comment\n" +
                "url: http://x/#frag\n" +
                "list: # after key\n" +
                "  - a # c\n" +
                "  # between\n" +
                "  - b\n"
        ))
        assertEquals("v", sc(root.at("key")).value)
        assertEquals("http://x/#frag", sc(root.at("url")).value)
        assertEquals(listOf("a", "b"), list(root.at("list")).items.map { sc(it).value })
    }

    @Test fun anchorsAliasesMerge() {
        val root = map(YamlCore.parse(
            "x-env: &env {A: \"1\", B: \"2\"}\n" +
                "web:\n" +
                "  <<: *env\n" +
                "  B: \"3\"\n" +
                "a: &a {K: from-a, X: \"1\"}\n" +
                "b: &b {K: from-b, Y: \"2\"}\n" +
                "c:\n" +
                "  <<: [*a, *b]\n" +
                "base: &base\n" +
                "  P: p\n" +
                "use:\n" +
                "  <<: *base\n" +
                "  Q: q\n" +
                "plain: *env\n"
        ))
        val web = map(root.at("web"))
        assertEquals(listOf("A", "B"), web.entries.keys.toList())
        assertEquals("1", sc(web.at("A")).value)
        assertEquals("3", sc(web.at("B")).value)
        val c = map(root.at("c"))
        assertEquals("from-a", sc(c.at("K")).value)
        assertEquals("1", sc(c.at("X")).value)
        assertEquals("2", sc(c.at("Y")).value)
        assertFalse(c.entries.containsKey("<<"))
        val use = map(root.at("use"))
        assertEquals("p", sc(use.at("P")).value)
        assertEquals("q", sc(use.at("Q")).value)
        assertEquals("2", sc(map(root.at("plain")).at("B")).value)
        // An explicit key before the merge also wins.
        val early = map(YamlCore.parse("t: &t {B: old}\nu:\n  B: new\n  <<: *t\n")).at("u")
        assertEquals("new", sc(map(early).at("B")).value)
        // Merge inside a flow map.
        val flow = map(YamlCore.parse("t: &t {A: 1}\nu: {<<: *t, B: 2}\n"))
        assertEquals("1", sc(map(flow.at("u")).at("A")).value)
    }

    @Test fun lineNumbers() {
        val root = map(YamlCore.parse("services:\n  web:\n    image: x\n"))
        assertEquals(1, root.line)
        assertEquals(1, root.entries["services"]!!.keyLine)
        val services = map(root.at("services"))
        assertEquals(2, services.line)
        assertEquals(2, services.entries["web"]!!.keyLine)
        val web = map(services.at("web"))
        assertEquals(3, web.entries["image"]!!.keyLine)
        assertEquals(3, sc(web.at("image")).line)

        val list = list(map(YamlCore.parse("a:\n  - x\n\n  # c\n  - y\n  - k: v\n")).let { it.at("a") })
        assertEquals(2, list.line)
        assertEquals(listOf(2, 5, 6), list.items.map { it.line })
        assertEquals(6, map(list.items[2]).entries["k"]!!.keyLine)
        // Flow collections report the line of the opening bracket.
        val flow = list(map(YamlCore.parse("a: 1\nb: [x,\n  y]\n")).at("b"))
        assertEquals(2, flow.line)
        assertEquals(listOf(2, 3), flow.items.map { it.line })
    }

    @Test fun nullValues() {
        val root = map(YamlCore.parse(
            "volumes:\n  db-data:\nq: \"null\"\nt: ~\nn: null\nN: Null\nU: NULL\nw: nullable\nsq: 'null'\ne: \"\"\n"
        ))
        assertTrue(sc(map(root.at("volumes")).at("db-data")).isNull)
        assertFalse(sc(root.at("q")).isNull)
        assertEquals("null", sc(root.at("q")).value)
        for (k in listOf("t", "n", "N", "U")) assertTrue(k, sc(root.at(k)).isNull)
        assertFalse(sc(root.at("w")).isNull)
        assertFalse(sc(root.at("sq")).isNull)
        assertFalse(sc(root.at("e")).isNull)
        assertEquals("", sc(root.at("e")).value)
    }

    @Test fun emptyDocuments() {
        for (text in listOf("", "\n\n", "# only a comment\n", "---\n", "--- # c\n# d\n")) {
            val n = sc(YamlCore.parse(text))
            assertTrue(text, n.isNull)
            assertEquals("", n.value)
            assertEquals(1, n.line)
        }
        assertEquals("hello", sc(YamlCore.parse("hello\n")).value)
        assertEquals("a b", sc(YamlCore.parse("a\n  b\n")).value)
    }

    @Test fun crlfAndBom() {
        val lf = "services:\n  web:\n    image: x # c\n    cmd: |\n      one\n      two\n    ports:\n    - \"80\"\n    env: {A: 1}\n    q: \"a\n      b\"\n"
        val crlf = "\uFEFF" + lf.replace("\n", "\r\n")
        val cr = lf.replace("\n", "\r")
        assertEquals(dump(YamlCore.parse(lf), true), dump(YamlCore.parse(crlf), true))
        assertEquals(dump(YamlCore.parse(lf), true), dump(YamlCore.parse(cr), true))
        assertEquals("one\ntwo\n", sc(map(map(map(YamlCore.parse(crlf)).at("services")).at("web")).at("cmd")).value)
    }

    @Test fun refusals() {
        assertRefused("yaml_tab", 2, "a:\n\tb: 1\n")
        assertRefused("yaml_indent", 3, "a:\n  b: 1\n c: 2\n")
        assertRefused("yaml_syntax", 2, "a: 1\nnot a key\n")
        assertRefused("yaml_syntax", 1, "a: |2\n  x\n")
        assertRefused("yaml_syntax", 1, "a: [1,, 2]\n")
        assertRefused("yaml_tag", 2, "a: 1\nb: !!str 2\n")
        assertRefused("yaml_multidoc", 2, "a: 1\n---\nb: 2\n")
        assertRefused("yaml_complex_key", 1, "? a\n: b\n")
        assertRefused("yaml_complex_key", 2, "x: 1\n[a, b]: c\n")
        assertRefused("yaml_dup_key", 4, "services:\n  web:\n    image: a\n    image: b\n")
        assertRefused("yaml_dup_key", 1, "a: {k: 1, k: 2}\n")
        assertRefused("yaml_alias", 2, "a: 1\nb: *nope\n")
        assertRefused("yaml_unterminated", 2, "a: 1\nb: \"abc\n")
        assertRefused("yaml_unterminated", 1, "a: [1, 2\n")

        // yaml_too_deep: 33 nested maps are refused on the 33rd, 32 are fine.
        fun nested(levels: Int) = (0 until levels).joinToString("") { "  ".repeat(it) + "a:\n" } + "  ".repeat(levels) + "z: 1\n"
        YamlCore.parse(nested(31))
        assertRefused("yaml_too_deep", 33, nested(32))
        assertRefused("yaml_too_deep", 1, "[".repeat(40) + "]".repeat(40))

        // yaml_too_many_nodes: nine levels of ten aliases each blow up long before the end.
        val sb = StringBuilder("a0: &a0 [x, x, x, x, x, x, x, x, x, x]\n")
        for (i in 1..9) {
            sb.append("a$i: &a$i [").append((1..10).joinToString(", ") { "*a${i - 1}" }).append("]\n")
        }
        assertRefused("yaml_too_many_nodes", 5, sb.toString())

        // yaml_too_big: exactly MAX_BYTES passes, one more byte is refused (counted in UTF-8 bytes).
        val atLimit = "a: " + "x".repeat(YamlCore.MAX_BYTES - 3)
        assertEquals(YamlCore.MAX_BYTES, atLimit.toByteArray(Charsets.UTF_8).size)
        assertEquals(YamlCore.MAX_BYTES - 3, sc(map(YamlCore.parse(atLimit)).at("a")).value.length)
        assertRefused("yaml_too_big", 1, "#".repeat(YamlCore.MAX_BYTES + 1))
        assertRefused("yaml_too_big", 1, "\u00e9".repeat(YamlCore.MAX_BYTES / 2 + 1))
    }

    @Test fun stackedAnchorsAreRefusedNotRecursed() {
        // Anchor-only lines would recurse once per line; a stacked anchor is refused on the second one.
        val block = "&a\n".repeat(20000) + "x\n"
        assertTrue(block.length < YamlCore.MAX_BYTES)
        assertRefused("yaml_syntax", 2, block)
        assertRefused("yaml_syntax", 1, "a: [" + "&a ".repeat(20000) + "x]\n")
        assertRefused("yaml_syntax", 1, "a: &x &y z\n")
        // A single anchor-only line followed by an anchored item is still fine.
        val ok = map(YamlCore.parse("a: &x\n  - &y v\n"))
        assertEquals("v", sc(list(ok.at("a")).items[0]).value)
    }

    @Test fun multiLineQuotedScalarsAsBlockValues() {
        val item = list(map(YamlCore.parse("a:\n  - \"line1\n    line2\"\n  - 'c\n    d'\n")).at("a"))
        assertEquals(listOf("line1 line2", "c d"), item.items.map { sc(it).value })
        assertEquals("line1 line2", sc(map(YamlCore.parse("a:\n  \"line1\n  line2\"\n")).at("a")).value)
        assertEquals("a b", sc(list(YamlCore.parse("- 'a\n  b'\n")).items[0]).value)
        assertEquals("x y", sc(YamlCore.parse("\"x\n y\"\n")).value)
        // A multi-line quoted scalar is never a key.
        assertRefused("yaml_syntax", 2, "\"a\n b\": c\n")
    }

    @Test fun errorMessageNamesCodeAndLine() {
        assertEquals("yaml_tab at line 2", err("a:\n\tb: 1\n").message)
    }

    @Test fun unusualButValidShapes() {
        // A tab after the key colon or inside a value is fine, only indentation tabs are refused.
        assertEquals("v\tw", sc(map(YamlCore.parse("a:\tv\tw\n")).at("a")).value)
        // Empty value followed by a sibling, and a trailing key with no value.
        val m = map(YamlCore.parse("a:\nb: 1\nc:\n"))
        assertTrue(sc(m.at("a")).isNull)
        assertEquals("1", sc(m.at("b")).value)
        assertTrue(sc(m.at("c")).isNull)
        // Sequence items that are null, and a colon inside a plain value.
        val l = list(YamlCore.parse("-\n- ~\n- a:b\n- 80:80\n"))
        assertTrue(sc(l.items[0]).isNull)
        assertTrue(sc(l.items[1]).isNull)
        assertEquals("a:b", sc(l.items[2]).value)
        assertEquals("80:80", sc(l.items[3]).value)
        // Anchor on an empty-valued nested block.
        val a = map(YamlCore.parse("x: &x\n  k: v\ny: *x\n"))
        assertEquals("v", sc(map(a.at("y")).at("k")).value)
        // Insertion order is kept.
        assertEquals(listOf("z", "a", "m"), map(YamlCore.parse("z: 1\na: 2\nm: 3\n")).entries.keys.toList())
    }
}
