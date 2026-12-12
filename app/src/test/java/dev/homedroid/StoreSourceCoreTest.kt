package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

class StoreSourceCoreTest {
    // ---- tar fixture builder: ustar headers, pax x/g records, GNU L names, streamed through gzip ----

    private class Tar {
        private val bytes = ByteArrayOutputStream()
        private val gz = GZIPOutputStream(bytes)

        fun raw(b: ByteArray) = apply { gz.write(b) }

        private fun octal(v: Long, len: Int): ByteArray = "%0${len - 1}o".format(v).toByteArray() + 0

        fun header(
            name: String, size: Long, type: Char, link: String = "", prefix: String = "", sizeField: ByteArray? = null,
        ): ByteArray {
            val h = ByteArray(512)
            name.toByteArray().copyInto(h, 0, 0, minOf(100, name.toByteArray().size))
            octal(420, 8).copyInto(h, 100)
            octal(0, 8).copyInto(h, 108)
            octal(0, 8).copyInto(h, 116)
            (sizeField ?: octal(size, 12)).copyInto(h, 124)
            octal(0, 12).copyInto(h, 136)
            h[156] = type.code.toByte()
            link.toByteArray().copyInto(h, 157)
            "ustar".toByteArray().copyInto(h, 257)
            h[262] = 0
            "00".toByteArray().copyInto(h, 263)
            prefix.toByteArray().copyInto(h, 345)
            for (i in 148..155) h[i] = ' '.code.toByte()
            val sum = h.sumOf { it.toInt() and 0xff }.toLong()
            "%06o".format(sum).toByteArray().copyInto(h, 148)
            h[154] = 0
            h[155] = ' '.code.toByte()
            return h
        }

        fun entry(name: String, type: Char, body: ByteArray = ByteArray(0), link: String = "", prefix: String = "") = apply {
            gz.write(header(name, body.size.toLong(), type, link, prefix))
            gz.write(body)
            gz.write(ByteArray(((512 - body.size % 512) % 512)))
        }

        fun file(name: String, text: String = "services: {}\n") = entry(name, '0', text.toByteArray())

        fun pax(vararg kv: Pair<String, String>, type: Char = 'x') = entry("PaxHeader/x", type, kv.joinToString("") { rec(it.first, it.second) }.toByteArray())

        private fun rec(k: String, v: String): String {
            val body = " $k=$v\n"
            var len = body.toByteArray().size + 1
            while ("$len$body".toByteArray().size != len) len = "$len$body".toByteArray().size
            return "$len$body"
        }

        /** A regular entry with [size] zero body bytes, streamed. */
        fun zeros(name: String, size: Long) = apply {
            gz.write(header(name, size, '0'))
            var left = (size + 511) / 512 * 512
            val chunk = ByteArray(1 shl 16)
            while (left > 0) {
                val n = minOf(left, chunk.size.toLong()).toInt()
                gz.write(chunk, 0, n)
                left -= n
            }
        }

        fun finish(end: Boolean = true): ByteArray {
            if (end) gz.write(ByteArray(1024))
            gz.finish()
            return bytes.toByteArray()
        }
    }

    private fun tgz(end: Boolean = true, f: Tar.() -> Unit): ByteArray = Tar().apply(f).finish(end)
    private fun read(b: ByteArray) = StoreSourceCore.recipesFromTarGz(ByteArrayInputStream(b))
    private fun code(b: ByteArray) = assertThrows(StoreSourceCore.Invalid::class.java) { read(b) }.code

    // ---- URLs ----

    @Test fun githubUrls() {
        assertEquals("https://codeload.github.com/bigbeartechworld/big-bear-casaos/tar.gz/HEAD", StoreSourceCore.sourceUrl("https://github.com/bigbeartechworld/big-bear-casaos/"))
        assertEquals("https://codeload.github.com/o/r/tar.gz/refs/heads/main", StoreSourceCore.sourceUrl("https://github.com/o/r/tree/main"))
        assertEquals("https://codeload.github.com/o/r/tar.gz/refs/heads/feat/x", StoreSourceCore.sourceUrl("https://github.com/o/r/tree/feat/x/"))
        assertEquals("https://codeload.github.com/o/r/tar.gz/HEAD", StoreSourceCore.sourceUrl("  https://github.com/o/r.git "))
        assertEquals("https://casaos.app/store/index.json", StoreSourceCore.sourceUrl("https://casaos.app/store"))
        assertEquals("https://casaos.app/index.json", StoreSourceCore.sourceUrl("https://casaos.app"))
        assertThrows(StoreSourceCore.Invalid::class.java) { StoreSourceCore.sourceUrl("http://example.com/index.json") }
        assertEquals(12, StoreSourceCore.sourceId("https://github.com/o/r").length)
        assertEquals(StoreSourceCore.sourceId("https://github.com/o/r"), StoreSourceCore.sourceId("https://github.com/o/r/"))
        assertTrue(StoreSourceCore.sourceId("https://github.com/o/r").matches(Regex("[0-9a-f]{12}")))
    }

    @Test fun keptUrlsAndRefusals() {
        assertEquals("https://x.io/a/s.tar.gz", StoreSourceCore.sourceUrl("https://x.io/a/s.tar.gz"))
        assertEquals("https://x.io/a/apps.json", StoreSourceCore.sourceUrl("https://x.io/a/apps.json"))
        assertEquals("https://codeload.github.com/o/r/tar.gz/refs/heads/m", StoreSourceCore.sourceUrl("https://codeload.github.com/o/r/tar.gz/refs/heads/m"))
        for (bad in listOf("", "not a url", "ftp://x.io/i.json", "https://", "https:///x", "https://x.io/a b", "https://u:p@x.io/i.json", "https://github.com/o/r/tree/a/../b")) {
            assertEquals(bad, "store_url_bad", assertThrows(bad, StoreSourceCore.Invalid::class.java) { StoreSourceCore.sourceUrl(bad) }.code)
        }
    }

    @Test fun archiveDetection() {
        assertTrue(StoreSourceCore.isArchive("https://x.io/s.tar.gz"))
        assertTrue(StoreSourceCore.isArchive("https://codeload.github.com/o/r/tar.gz/HEAD"))
        assertFalse(StoreSourceCore.isArchive("https://x.io/index.json"))
        assertFalse(StoreSourceCore.isArchive("not a url"))
    }

    // ---- index.json ----

    @Test fun indexResolvesRelativeUrls() {
        val e = StoreSourceCore.parseIndex("""{"base_url":"https://x.io/s/","apps":[{"id":"web","compose_url":"/Apps/web/docker-compose.yml","icon":"assets/web.png"}]}""", "https://x.io/index.json")
        assertEquals(listOf(StoreSourceCore.IndexEntry("web", "https://x.io/s/Apps/web/docker-compose.yml", "https://x.io/s/assets/web.png")), e)
    }

    @Test fun indexWithoutBaseAndBareArray() {
        val e = StoreSourceCore.parseIndex("""[{"id":"a","compose_url":"Apps/a/c.yml"},{"id":"b","compose_url":"https://y.io/b.yml","icon":"https://y.io/b.png"}]""", "https://x.io/s/index.json")
        assertEquals(StoreSourceCore.IndexEntry("a", "https://x.io/s/Apps/a/c.yml", null), e[0])
        assertEquals(StoreSourceCore.IndexEntry("b", "https://y.io/b.yml", "https://y.io/b.png"), e[1])
        val noSlash = StoreSourceCore.parseIndex("""{"base_url":"https://x.io/s","apps":[{"id":"a","compose_url":"c.yml"}]}""", "https://z.io/i.json")
        assertEquals("https://x.io/s/c.yml", noSlash[0].composeUrl)
    }

    @Test fun badIconIsDroppedNotRefused() {
        val e = StoreSourceCore.parseIndex(
            """[{"id":"a","compose_url":"a.yml","icon":"http://x.io/a.png"},{"id":"b","compose_url":"b.yml","icon":"http://[bad"},{"id":"c","compose_url":"c.yml","icon":5}]""",
            "https://x.io/index.json",
        )
        assertEquals(listOf("a", "b", "c"), e.map { it.id })
        assertEquals(listOf(null, null, null), e.map { it.iconUrl })
        assertEquals("https://x.io/a.yml", e[0].composeUrl)
    }

    @Test fun indexRefusals() {
        fun code(json: String) = assertThrows(json, StoreSourceCore.Invalid::class.java) { StoreSourceCore.parseIndex(json, "https://x.io/index.json") }.code
        fun app(id: String, url: String = "a.yml") = """{"id":"$id","compose_url":"$url"}"""
        assertEquals("store_not_casaos", code("""{"apps":[${app("a")},${app("a")}]}"""))
        assertEquals("store_not_casaos", code("""{"apps":[${app("-bad")}]}"""))
        assertEquals("store_not_casaos", code("""{"apps":[${app("a b")}]}"""))
        assertEquals("store_not_casaos", code("""{"apps":[${app("a" + "b".repeat(128))}]}"""))
        assertEquals("store_not_casaos", code("""{"apps":[${app("a", "http://x.io/a.yml")}]}"""))
        assertEquals("store_not_casaos", code("""{"apps":[{"id":"a"}]}"""))
        assertEquals("store_not_casaos", code("""{"apps":[1]}"""))
        assertEquals("store_not_casaos", code("""{"nope":[]}"""))
        assertEquals("store_not_casaos", code("<html>"))
        assertEquals("store_not_casaos", code("5"))
        assertEquals("store_empty", code("""{"apps":[]}"""))
        assertEquals("store_empty", code("[]"))
        val many = (0..StoreSourceCore.MAX_APPS).joinToString(",", "[", "]") { app("a$it") }
        assertEquals("store_not_casaos", code(many))
        val max = (0 until StoreSourceCore.MAX_APPS).joinToString(",", "[", "]") { app("a$it") }
        assertEquals(StoreSourceCore.MAX_APPS, StoreSourceCore.parseIndex(max, "https://x.io/index.json").size)
    }

    // ---- tar.gz ----

    @Test fun githubArchiveWithPaxHeaders() {
        val long = "r".repeat(89) + "/Apps/uptime/docker-compose.yml"
        assertEquals(120, long.length)
        val b = tgz {
            pax("comment" to "0123456789abcdef", type = 'g')
            entry("repo-main/", '5')
            pax("path" to long, "mtime" to "1.5")
            file("rrrr/PaxHeader-truncated-name", "services: {a: 1}\n")
            file("repo-main/README.md", "hi")
        }
        val a = read(b)
        assertEquals(setOf("uptime"), a.recipes.keys)
        assertEquals("services: {a: 1}\n", a.recipes["uptime"])
        assertTrue(a.tooBig.isEmpty())
    }

    @Test fun gnuLongNameAndPrefixField() {
        val long = "d".repeat(95) + "/Apps/gnu/docker-compose.yaml"
        val b = tgz {
            entry("././@LongLink", 'L', (long + "\u0000").toByteArray())
            file("dddd-truncated")
            entry("pre/docker-compose.yml", '0', "services: {}\n".toByteArray(), prefix = "top/Apps")
            entry("Up/docker-compose.yml", '0', "x".toByteArray(), prefix = "top/apps")
        }
        assertEquals(setOf("gnu", "pre", "Up"), read(b).recipes.keys)
    }

    @Test fun paxPathAppliesToNextEntryOnly() {
        val b = tgz {
            pax("path" to "r/Apps/a/docker-compose.yml")
            file("r/junk")
            file("r/Apps/b/docker-compose.yml")
            pax("path" to "r/Apps/c/docker-compose.yml")
            entry("r/link", '2', link = "x")
            file("r/readme")
            entry("././@LongLink", 'L', "r/Apps/d/docker-compose.yml\u0000".toByteArray())
            entry("r/dir/", '5')
            file("r/Apps/e/docker-compose.yml")
        }
        assertEquals(setOf("a", "b", "e"), read(b).recipes.keys)
    }

    @Test fun paxSizeOverrideKeepsEntriesInSync() {
        val body = "services: {}\n"
        val b = tgz {
            pax("size" to body.length.toString())
            gzHeaderThenBody("r/Apps/a/docker-compose.yml", body)
            file("r/Apps/b/docker-compose.yml")
        }
        assertEquals(setOf("a", "b"), read(b).recipes.keys)
    }

    private fun Tar.gzHeaderThenBody(name: String, body: String) {
        // header says size 0, the preceding pax record says the real size
        raw(header(name, 0, '0'))
        val b = body.toByteArray()
        raw(b)
        raw(ByteArray((512 - b.size % 512) % 512))
    }

    @Test fun traversalAndLinksIgnored() {
        val b = tgz {
            file("r/Apps/../../etc/docker-compose.yml")
            entry("r/Apps/a/docker-compose.yml", '2', link = "/etc/passwd")
            entry("r/Apps/h/docker-compose.yml", '1', link = "r/Apps/ok/docker-compose.yml")
            file("/abs/Apps/b/docker-compose.yml")
            file("/Apps/abs/docker-compose.yml")
            file("r/Apps/../docker-compose.yml")
            file("r/Apps/./docker-compose.yml")
            file("r/Apps/a b/docker-compose.yml")
            file("r/Apps/x/y/docker-compose.yml")
            file("r/Apps/z/docker-compose.yml.bak")
            entry("r/Apps/dev/docker-compose.yml", '3')
            entry("r/Apps/blk/docker-compose.yml", '4')
            entry("r/Apps/fifo/docker-compose.yml", '6')
            entry("r/Apps/dir/docker-compose.yml", '5')
            file("r/Apps/ok/docker-compose.yml")
        }
        assertEquals(setOf("ok"), read(b).recipes.keys)
    }

    @Test fun linkWithBogusSizeDoesNotDesync() {
        val b = tgz {
            raw(Tar().header("r/Apps/h/docker-compose.yml", 100000, '1', link = "x"))
            file("r/Apps/ok/docker-compose.yml")
        }
        assertEquals(setOf("ok"), read(b).recipes.keys)
    }

    @Test fun firstOfDuplicateIdsWins() {
        val b = tgz {
            file("r/Apps/a/docker-compose.yml", "services: {first: 1}\n")
            file("s/apps/a/docker-compose.yaml", "services: {second: 1}\n")
        }
        assertEquals(mapOf("a" to "services: {first: 1}\n"), read(b).recipes)
    }

    @Test fun expandedLimit() {
        val big = "#".repeat(AppStoreCore.MAX_RECIPE + 1)
        val ok = "#".repeat(AppStoreCore.MAX_RECIPE)
        val a = read(tgz {
            file("r/Apps/big/docker-compose.yml", big)
            file("r/Apps/good/docker-compose.yml")
            file("r/Apps/edge/docker-compose.yml", ok)
        })
        assertEquals(setOf("good", "edge"), a.recipes.keys)
        assertEquals(setOf("big"), a.tooBig)
        // only an oversized recipe: still a result, not empty
        assertEquals(setOf("big"), read(tgz { file("r/Apps/big/docker-compose.yml", big) }).tooBig)

        assertEquals("store_not_casaos", code("this is not gzip at all".toByteArray()))
        assertEquals("store_not_casaos", code(ByteArray(0)))
        assertEquals("store_not_casaos", code(gzipOf("plain text, not a tar archive ".repeat(40).toByteArray())))
        assertEquals("store_empty", code(tgz { file("r/README.md") }))
        assertEquals("store_empty", code(tgz { }))
        assertEquals("store_empty", code(tgz(end = false) { }))

        val tooMuch = tgz {
            zeros("r/blob", StoreSourceCore.MAX_EXPANDED + 1)
            file("r/Apps/a/docker-compose.yml")
        }
        assertEquals("store_too_big", code(tooMuch))
    }

    private fun gzipOf(b: ByteArray): ByteArray {
        val o = ByteArrayOutputStream()
        GZIPOutputStream(o).use { it.write(b) }
        return o.toByteArray()
    }

    @Test fun everyByteCountsAgainstExpanded() {
        val max = StoreSourceCore.MAX_EXPANDED
        // blob header 512 + body, recipe header 512 + body 512, end block 512: exactly MAX
        val fits = tgz { zeros("r/blob", max - 2048); file("r/Apps/a/docker-compose.yml") }
        assertEquals(setOf("a"), read(fits).recipes.keys)
        // one more padded block than the limit allows, though the unpadded sizes are below it
        val pad = tgz { zeros("r/blob", max - 2048 + 1); file("r/Apps/a/docker-compose.yml") }
        assertEquals("store_too_big", code(pad))
        // an oversized recipe is skipped but its bytes still count
        val skipped = tgz { zeros("r/Apps/big/docker-compose.yml", max) }
        assertEquals("store_too_big", code(skipped))
    }

    @Test fun malformedArchives() {
        // a partial header
        assertEquals("store_not_casaos", code(gzipOf(ByteArray(100) { 1 })))
        // a header block with a wrong checksum
        val h = Tar().header("r/Apps/a/docker-compose.yml", 0, '0')
        h[10] = (h[10] + 1).toByte()
        assertEquals("store_not_casaos", code(gzipOf(h + ByteArray(1024))))
        // body shorter than the header says
        val short = Tar().header("r/Apps/a/docker-compose.yml", 600, '0')
        assertEquals("store_not_casaos", code(gzipOf(short + ByteArray(100))))
        // a size field that is not a number
        val junk = Tar().header("r/Apps/a/docker-compose.yml", 0, '0', sizeField = "zzzzzzzzzzz\u0000".toByteArray())
        assertEquals("store_not_casaos", code(gzipOf(junk + ByteArray(1024))))
        // a truncated gzip stream
        val whole = tgz { file("r/Apps/a/docker-compose.yml", "x".repeat(5000)) }
        assertEquals("store_not_casaos", code(whole.copyOf(whole.size / 2)))
        // a pax record whose length lies
        assertEquals("store_not_casaos", code(tgz { entry("p", 'x', "99 path=x\n".toByteArray()) }))
        // an enormous base-256 size is too big, never a crash
        val huge = ByteArray(12).also { it[0] = 0x80.toByte(); it[1] = 0x7f }
        val e = Tar().header("r/blob", 0, '0', sizeField = huge)
        assertEquals("store_too_big", code(gzipOf(e + ByteArray(2048))))
    }

    @Test fun paxLengthOverflow() {
        for (rec in listOf("6 a=b\n2147483647 x=y\n", "2147483647 a=b\n", "-5 a=b\n", "99999999999 a=b\n", "3 \n", "7 =x\n\n")) {
            assertEquals(rec, "store_not_casaos", code(tgz { entry("p", 'x', rec.toByteArray()) }))
        }
    }

    // ---- Summary ----

    @Test fun summaryJson() {
        val j = StoreSourceCore.Summary(5, 2, mapOf(AppStoreCore.Skip.ARCH to 3)).json()
        assertEquals(5, j.getInt("total"))
        assertEquals(2, j.getInt("kept"))
        val s = j.getJSONObject("skipped")
        assertEquals(setOf("arch", "refused", "privileged", "tooBig", "download"), s.keys().asSequence().toSet())
        assertEquals(3, s.getInt("arch"))
        for (k in listOf("refused", "privileged", "tooBig", "download")) assertEquals(k, 0, s.getInt(k))
        assertNull(JSONObject(j.toString()).optJSONObject("skipped")?.opt("nope"))
    }
}
