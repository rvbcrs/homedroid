package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class ComposeEnvCoreTest {
    private val vars = mapOf("A" to "a", "E" to "")

    private fun i(s: String, line: Int = 0) = ComposeEnvCore.interpolate(s, vars, line)

    private fun errorOf(block: () -> Unit): ComposeEnvCore.Error {
        try { block() } catch (e: ComposeEnvCore.Error) { return e }
        fail("expected ComposeEnvCore.Error")
        throw AssertionError()
    }

    @Test fun forms() {
        assertEquals("a", i("\${A:-d}"))
        assertEquals("d", i("\${E:-d}"))
        assertEquals("", i("\${E-d}"))
        assertEquals("d", i("\${U-d}"))
        assertEquals("x", i("\${A:+x}"))
        assertEquals("", i("\${E:+x}"))
        assertEquals("x", i("\${E+x}"))
        assertEquals("", i("\${U+x}"))
        assertEquals("a", i("\$A"))
        assertEquals("ab", i("\${A}b"))
        assertEquals("\$A", i("\$\$A"))
        assertEquals("a", i("\${U:-\${A:-z}}"))
        assertEquals("z", i("\${U:-\${V:-z}}"))
        assertEquals("a-a", i("\$A-\${A}"))
    }

    @Test fun requiredMissing() {
        val e = errorOf { i("\${U:?set U}", 7) }
        assertEquals("var_required", e.code)
        assertEquals("U", e.variable)
        assertEquals("set U", e.message)
        assertEquals(7, e.line)
        assertEquals("", i("\${E?x}"))
        assertEquals("var_required", errorOf { i("\${E:?x}") }.code)
        assertEquals("var_required", errorOf { i("\${U?x}") }.code)
        assertEquals("U is required", errorOf { i("\${U:?}") }.message)
        assertEquals("U is required", errorOf { i("\${U?}") }.message)
    }

    @Test fun badSyntax() {
        assertEquals("var_syntax", errorOf { i("\${A", 3) }.code)
        assertEquals(3, errorOf { i("\${A", 3) }.line)
        assertEquals("var_syntax", errorOf { i("\${}") }.code)
        assertEquals("var_syntax", errorOf { i("\${1A}") }.code)
        assertEquals("var_syntax", errorOf { i("\${A:x}") }.code)
        assertEquals("var_syntax", errorOf { i("\${A=x}") }.code)
        assertEquals("var_syntax", errorOf { i("\${A:-\${B}") }.code)
        assertEquals("var_syntax", errorOf { i("cost \$5") }.code)
        assertEquals("var_syntax", errorOf { i("end\$") }.code)
        assertEquals("var_syntax", errorOf { i("\${A:-\$}") }.code)
    }

    @Test fun unsetReported() {
        val seen = ArrayList<String>()
        assertEquals("", ComposeEnvCore.interpolate("\${U}", vars) { seen.add(it) })
        assertEquals(listOf("U"), seen)
        seen.clear()
        assertEquals("", ComposeEnvCore.interpolate("\$U", vars) { seen.add(it) })
        assertEquals(listOf("U"), seen)
        seen.clear()
        // handled by a default / alternative, or not selected: no report
        assertEquals("d", ComposeEnvCore.interpolate("\${U:-d}", vars) { seen.add(it) })
        assertEquals("a", ComposeEnvCore.interpolate("\${A:-\${U}}", vars) { seen.add(it) })
        assertEquals("", ComposeEnvCore.interpolate("\${U+\${V}}", vars) { seen.add(it) })
        assertTrue(seen.isEmpty())
        // an unset variable in a selected default is reported
        assertEquals("", ComposeEnvCore.interpolate("\${U:-\${V}}", vars) { seen.add(it) })
        assertEquals(listOf("V"), seen)
    }

    @Test fun envFileRules() {
        val m = ComposeEnvCore.parseEnvFile(
            "# comment\n\n" +
                "export A=1\n" +
                "B=\"x # y\"\n" +
                "C=v # c\n" +
                "D='\$A'\n" +
                "E=\n" +
                "F=  pad  \n" +
                "G=\"\${A}2\"\n" +
                "  # indented comment\n" +
                "A=3\n"
        )
        assertEquals("3", m["A"])
        assertEquals("x # y", m["B"])
        assertEquals("v", m["C"])
        assertEquals("\$A", m["D"])
        assertEquals("", m["E"])
        assertEquals("pad", m["F"])
        assertEquals("12", m["G"])
        assertEquals(listOf("A", "B", "C", "D", "E", "F", "G"), m.keys.toList())
    }

    @Test fun envFileQuotesAndInterpolation() {
        val m = ComposeEnvCore.parseEnvFile(
            "A=a\n" +
                "B=\"q\\\"u\\\\o\\nte\" # trailing\n" +
                "C='lit\\n' \n" +
                "D=\$A-\${A}-\${U}-\${U:-dd}\n" +
                "E=h#ash\n" +
                "F= # only comment\n"
        )
        assertEquals("q\"u\\o\nte", m["B"])
        assertEquals("lit\\n", m["C"])
        assertEquals("a-a--dd", m["D"])
        assertEquals("h#ash", m["E"])
        assertEquals("", m["F"])
    }

    @Test fun envFileErrors() {
        fun code(text: String) = errorOf { ComposeEnvCore.parseEnvFile(text) }
        val noEq = code("A=1\nbad line\n")
        assertEquals("env_syntax", noEq.code)
        assertEquals(2, noEq.line)
        assertEquals("", noEq.variable)
        assertEquals("env_syntax", code("=x").code)
        assertEquals("env_syntax", code("A B=x").code)
        assertEquals("env_syntax", code("A=\"open").code)
        assertEquals("env_syntax", code("A='open").code)
        assertEquals("env_syntax", code("A=\"x\" y").code)
        assertEquals("env_syntax", code("A='x'y").code)
        assertEquals("env_syntax", code("A=\"multi\nline\"").code)
        val syn = code("\n\nA=\${B").also { assertEquals("var_syntax", it.code) }
        assertEquals(3, syn.line)
        assertEquals("var_syntax", code("A=\$5").code)
    }

    @Test fun envFileCrlfBom() {
        val m = ComposeEnvCore.parseEnvFile("\uFEFFA=1\r\nB=\"two\"\r\r\nC=\${A}3\r\n")
        assertEquals("1", m["A"])
        assertEquals("two", m["B"])
        assertEquals("13", m["C"])
        assertEquals(3, m.size)
        assertEquals(0, ComposeEnvCore.parseEnvFile("").size)
    }

    @Test fun treeValuesOnly() {
        val tree = YamlCore.parse("\"\${A}\": \"\${A}\"\nlist:\n  - \$A\n  - plain\nnul:\nn: 5\n")
        val seen = ArrayList<Pair<String, Int>>()
        val out = ComposeEnvCore.interpolateTree(tree, vars) { n, l -> seen.add(n to l) } as YMap
        assertEquals(listOf("\${A}", "list", "nul", "n"), out.entries.keys.toList())
        val first = out.entries["\${A}"]!!
        assertEquals("a", (first.value as YScalar).value)
        assertEquals(1, first.keyLine)
        assertEquals(1, first.value.line)
        val list = out.entries["list"]!!.value as YList
        assertEquals("a", (list.items[0] as YScalar).value)
        assertEquals("plain", (list.items[1] as YScalar).value)
        assertEquals(3, list.items[0].line)
        val nul = out.entries["nul"]!!.value as YScalar
        assertTrue(nul.isNull)
        assertFalse((first.value as YScalar).isNull)
        assertNotNull(out.entries["n"])
        assertEquals("5", (out.entries["n"]!!.value as YScalar).value)
        assertTrue(seen.isEmpty())
    }

    @Test fun treeReportsUnsetWithLineAndErrorsCarryLine() {
        val tree = YamlCore.parse("a: x\nb: \${U}\nc: \${U:?need}\n")
        val seen = ArrayList<Pair<String, Int>>()
        val e = errorOf { ComposeEnvCore.interpolateTree(tree, vars) { n, l -> seen.add(n to l) } }
        assertEquals("var_required", e.code)
        assertEquals(3, e.line)
        assertEquals(listOf("U" to 2), seen)
    }

    private fun nested(levels: Int) = "\${A:-".repeat(levels) + "x" + "}".repeat(levels)

    @Test fun nestingDepthIsCapped() {
        // 32 levels are fine, 33 are refused with a typed error rather than a stack overflow.
        assertEquals("a", i(nested(32)))
        val e = errorOf { i(nested(33), 4) }
        assertEquals("var_syntax", e.code)
        assertEquals(4, e.line)
        assertTrue(e.message.contains("nested too deeply"))
        // about 65 KB of nesting, far beyond what the call stack could take
        assertEquals("var_syntax", errorOf { i(nested(13000)) }.code)
        // unselected branches and unterminated input are capped too
        assertEquals("var_syntax", errorOf { i("\${A:-".repeat(13000)) }.code)
        assertEquals("var_syntax", errorOf { i("\${U:?" .repeat(13000) + "x" + "}".repeat(13000)) }.code)
    }

    @Test fun envFileNestingDepthIsCapped() {
        val text = "A=" + nested(2300) + "\n"
        assertTrue(text.length < 16384)
        val e = errorOf { ComposeEnvCore.parseEnvFile(text) }
        assertEquals("var_syntax", e.code)
        assertEquals(1, e.line)
        val quoted = "A=\"" + nested(2300) + "\"\n"
        assertEquals("var_syntax", errorOf { ComposeEnvCore.parseEnvFile(quoted) }.code)
    }
}
