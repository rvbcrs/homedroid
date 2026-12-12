package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Collections

class AppStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val sid = "0123456789ab"

    private fun recipe(id: String) = StoreRecipe(id, "Title $id", "Tagline", "Media", listOf("arm64"), null, 8080, null)

    private fun meta(name: String) = JSONObject().put("name", name).put("url", "https://example.com/store").put("checkedAt", 1_765_500_000L)
        .put("summary", StoreSourceCore.Summary(2, 1, mapOf(AppStoreCore.Skip.ARCH to 1)).json())

    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte(), 0x0d, 0x0a, 0x1a, 0x0a) + ByteArray(24)

    private fun swapFails(root: File, staged: File) {
        try {
            AppStore.swapIn(root, sid, staged)
            fail("swapIn accepted a damaged store")
        } catch (_: IOException) {
        }
    }

    @Test fun failedRefreshKeepsOldStore() {
        val root = tmp.newFolder("app-store")
        AppStore.swapIn(root, sid, AppStore.writeStaged(root, sid, meta("Old"), listOf(recipe("a") to "compose a"), emptyMap()))
        val live = File(root, sid)

        // The download died before anything was staged.
        swapFails(root, File(root, "$sid.staged"))
        // A half-written staged copy.
        val broken = File(root, "$sid.staged").apply { mkdirs() }
        File(broken, "source.json").writeText(meta("New").toString())
        File(broken, "apps.json").writeText("[{\"id\": \"b\"")
        swapFails(root, broken)

        val old = AppStore.readSource(live)!!
        assertEquals("Old", old.meta.getString("name"))
        assertEquals(listOf("a"), old.apps.map { it.id })
        assertEquals("compose a", File(live, "recipes/0.yml").readText())

        // A good refresh replaces it and leaves nothing beside it.
        AppStore.swapIn(root, sid, AppStore.writeStaged(root, sid, meta("New"), listOf(recipe("b") to "compose b"), emptyMap()))
        val now = AppStore.readSource(live)!!
        assertEquals("New", now.meta.getString("name"))
        assertEquals(listOf("b"), now.apps.map { it.id })
        assertEquals(listOf(sid), root.list()!!.toList())
    }

    @Test fun iconSniffing() {
        assertEquals("image/png", AppStore.sniffIcon(png))
        assertEquals("image/jpeg", AppStore.sniffIcon(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte()) + ByteArray(16)))
        val webp = "RIFF".toByteArray() + byteArrayOf(20, 0, 0, 0) + "WEBPVP8 ".toByteArray() + ByteArray(8)
        assertEquals("image/webp", AppStore.sniffIcon(webp))
        assertEquals("image/png", AppStore.sniffIcon(png + ByteArray(StoreSourceCore.MAX_ICON - png.size)))

        assertEquals("image/svg+xml", AppStore.sniffIcon("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()))
        assertEquals("image/svg+xml", AppStore.sniffIcon(("\uFEFF<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<!-- logo -->\n" +
            "<!DOCTYPE svg PUBLIC \"-//W3C//DTD SVG 1.1//EN\" \"http://www.w3.org/Graphics/SVG/1.1/DTD/svg11.dtd\">\n" +
            "<!-- -> not the end -->\n<svg\n viewBox=\"0 0 1 1\"></svg>").toByteArray()))
        assertNull(AppStore.sniffIcon("<svgx/>".toByteArray()))
        assertNull(AppStore.sniffIcon("<svg".toByteArray()))
        assertNull(AppStore.sniffIcon("logo <svg/>".toByteArray()))
        assertNull(AppStore.sniffIcon("<html><svg/></html>".toByteArray()))
        assertNull(AppStore.sniffIcon("<!-- unclosed <svg/>".toByteArray()))
        // An internal DTD subset can declare entities that expand without bound: refused.
        assertNull(AppStore.sniffIcon("<!DOCTYPE svg [<!ENTITY a \"aaaa\">]><svg>&a;</svg>".toByteArray()))
        // Linear on hostile input: a quarter MiB of comments before no root still answers at once.
        assertNull(AppStore.sniffIcon("<!---->".repeat(StoreSourceCore.MAX_ICON / 7).toByteArray()))
        assertNull(AppStore.sniffIcon("<html><script>alert(1)</script></html>".toByteArray()))
        assertNull(AppStore.sniffIcon(png + ByteArray(StoreSourceCore.MAX_ICON + 1 - png.size)))
        assertNull(AppStore.sniffIcon(java.util.Random(7).let { r -> ByteArray(512).also { r.nextBytes(it); it[0] = 0x42 } }))
        assertNull(AppStore.sniffIcon("RIFF\u0014\u0000\u0000\u0000WAVEfmt ".toByteArray()))
        assertNull(AppStore.sniffIcon(png.copyOf(4)))
        assertNull(AppStore.sniffIcon(ByteArray(0)))
    }

    @Test fun iconsAreServedSandboxed() {
        // An SVG opened on its own must not run script on the dashboard's origin, nor fetch anything.
        val csp = AppStore.ICON_CSP
        assertTrue(csp, csp.startsWith("sandbox;"))
        assertTrue(csp, "default-src 'none'" in csp)
        assertFalse(csp, "script-src" in csp)
        assertFalse(csp, "allow-scripts" in csp)
    }

    @Test fun stagedNamesAreIndexes() {
        val root = tmp.newFolder("store-root").let { File(it, "app-store") }
        val staged = AppStore.writeStaged(
            root, sid, meta("Evil"),
            listOf(recipe("../evil") to "compose evil", recipe("ok") to "compose ok"),
            mapOf("../evil" to png, "ok" to "<html>not an image</html>".toByteArray()),
        )
        assertEquals(root, staged.parentFile)
        assertEquals("compose evil", File(staged, "recipes/0.yml").readText())
        assertEquals("compose ok", File(staged, "recipes/1.yml").readText())
        assertTrue(png.contentEquals(File(staged, "icons/0").readBytes()))
        // An icon that is not a PNG, JPEG, WebP or SVG is not stored.
        assertFalse(File(staged, "icons/1").exists())
        val names = tmp.root.walkTopDown().map { it.name }.toList()
        assertFalse(names.any { "evil" in it })

        val read = AppStore.readSource(staged)!!
        assertEquals(listOf("../evil", "ok"), read.apps.map { it.id })
        assertEquals("Evil", read.meta.getString("name"))

        try {
            AppStore.writeStaged(root, "../x", meta("Bad"), listOf(recipe("a") to "a"), emptyMap())
            fail("writeStaged took a source id that is not 12 hex characters")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test fun readSourceSkipsDamaged() {
        val root = tmp.newFolder("app-store")
        val dir = AppStore.writeStaged(root, sid, meta("Fine"), listOf(recipe("a") to "a"), emptyMap())
        assertNotNull(AppStore.readSource(dir))
        val apps = File(dir, "apps.json")
        val source = File(dir, "source.json")
        val good = apps.readText()

        apps.writeText("{not json")
        assertNull(AppStore.readSource(dir))
        apps.writeText("{\"apps\": []}")
        assertNull(AppStore.readSource(dir))
        apps.writeText("[{\"id\": \"a\"}]")
        assertNull(AppStore.readSource(dir))
        apps.writeText(good)

        source.writeText("[]")
        assertNull(AppStore.readSource(dir))
        source.writeText("{\"url\": \"https://example.com\"}")
        assertNull(AppStore.readSource(dir))
        source.delete()
        assertNull(AppStore.readSource(dir))
        assertNull(AppStore.readSource(File(root, "missing")))
    }

    @Test fun recipesAreFiltered() {
        val ok = "services:\n  web:\n    image: nginx:1.27\nx-casaos:\n  title: Web\n  architectures: [arm64]\n"
        assertEquals("Web", AppStore.filter("web", ok, "arm64", "UTC").first?.title)
        assertEquals(AppStoreCore.Skip.ARCH, AppStore.filter("web", ok, "amd64", "UTC").second)
        // Not a CasaOS recipe at all: refused, like a recipe the compose check refuses.
        assertEquals(AppStoreCore.Skip.REFUSED, AppStore.filter("web", "just: text\n", "arm64", "UTC").second)
        // Over the recipe limit counts as too big, never as unreadable.
        val big = ok + "# " + "x".repeat(AppStoreCore.MAX_RECIPE) + "\n"
        assertEquals(AppStoreCore.Skip.TOO_BIG, AppStore.filter("web", big, "arm64", "UTC").second)
    }

    @Test fun transportFailuresEndTheImport() {
        // The connection itself failed: the import stops and the old copy stays.
        val transport = listOf(
            java.net.UnknownHostException("store.example"),
            java.net.ConnectException("Connection refused"),
            java.net.SocketTimeoutException("Read timed out"),
            javax.net.ssl.SSLHandshakeException("certificate expired"),
            java.net.SocketException("Connection reset"),
            java.io.EOFException("unexpected end of stream"),
            AppStore.Late(),
        )
        for (e in transport) assertTrue(e.toString(), AppStore.transportFailure(e))
        // One app's server answered, just not with its recipe: that app is skipped.
        assertFalse(AppStore.transportFailure(AppStore.Refused("HTTP 404 from example.com")))
        assertFalse(AppStore.transportFailure(AppStore.Refused("more than 5 redirects")))
        assertFalse(AppStore.transportFailure(AppStore.TooBig()))
    }

    // ---- The import job (AppStore.runImport), with a stand-in network ----

    /**
     * Answers by URL: a String or ByteArray is the body, an [IOException] is thrown, an [StoreSourceCore.Archive]
     * is an archive's recipes, and any other URL is an HTTP 404. [onAsk] runs before each answer.
     */
    private class FakeNet(private val answers: Map<String, Any>, private val onAsk: (String) -> Unit = {}) : AppStore.Net {
        val asked: MutableList<String> = Collections.synchronizedList(ArrayList())

        private fun answer(url: String): Any {
            asked.add(url)
            onAsk(url)
            val a = answers[url] ?: throw AppStore.Refused("HTTP 404 from ${URI(url).host}")
            if (a is IOException) throw a
            return a
        }

        override fun bytes(url: String, cap: Long, deadline: Long): Pair<ByteArray, String> = when (val a = answer(url)) {
            is String -> a.toByteArray() to url
            is ByteArray -> a to url
            else -> error("not a body: $url")
        }

        override fun archive(url: String, deadline: Long) = answer(url) as StoreSourceCore.Archive
    }

    private val indexUrl = "https://store.example/index.json"
    private val indexSid = StoreSourceCore.sourceId(indexUrl)

    /** A recipe that passes the import filter on arm64, unless [arch] or [privileged] say otherwise. */
    private fun casa(title: String, arch: String = "arm64", privileged: Boolean = false, tested: Boolean = false) =
        "services:\n  web:\n    image: nginx:1.27\n" + (if (privileged) "    privileged: true\n" else "") +
            "x-casaos:\n  title: $title\n  architectures: [$arch]\n" +
            (if (tested) "x-homedroid:\n  tested: \"2026-12-12\"\n  abis: [arm64-v8a]\n  device: a phone\n" else "")

    /** index.json for [ids], each with `<id>.yml` and `<id>.png` beside it. */
    private fun index(vararg ids: String) =
        JSONObject().put("apps", JSONArray(ids.map { JSONObject().put("id", it).put("compose_url", "$it.yml").put("icon", "$it.png") })).toString()

    private fun at(name: String) = "https://store.example/$name"

    private fun run(root: File, net: AppStore.Net, refresh: Boolean = false, url: String = indexUrl, log: MutableList<String> = ArrayList()) =
        AppStore.runImport(root, AppStore.Target(StoreSourceCore.sourceId(url), url, "Example", refresh), "arm64", "UTC", net, { log.add(it) })

    private fun importFails(root: File, net: AppStore.Net, refresh: Boolean = false, url: String = indexUrl): String = try {
        run(root, net, refresh, url)
        fail("the import did not fail")
        ""
    } catch (e: AppStore.ImportError) {
        e.code
    }

    /** The store as it is listed: its app ids and titles. */
    private fun listed(root: File, sid: String = indexSid) = AppStore.readSource(File(root, sid))!!.apps.map { "${it.id}:${it.title}" }

    /** A store of a, b and c, as a first import leaves it. */
    private fun oldStore(root: File) {
        run(root, FakeNet(mapOf(indexUrl to index("a", "b", "c"), at("a.yml") to casa("A"), at("b.yml") to casa("B"), at("c.yml") to casa("C"))))
        assertEquals(listOf("a:A", "b:B", "c:C"), listed(root))
    }

    @Test fun networkDropMidImportKeepsOldStore() {
        val root = tmp.newFolder("app-store")
        oldStore(root)
        val before = File(root, "$indexSid/source.json").readText()
        // The refresh: the second app's download drops the connection.
        val net = FakeNet(mapOf(
            indexUrl to index("a", "b", "c"),
            at("a.yml") to casa("A2"), at("b.yml") to SocketException("Connection reset"), at("c.yml") to casa("C2"),
        ))
        assertEquals("store_network", importFails(root, net, refresh = true))
        assertEquals(listOf("a:A", "b:B", "c:C"), listed(root))
        assertEquals(before, File(root, "$indexSid/source.json").readText())
        assertEquals("compose old", "A", AppStoreCore.read("a", File(root, "$indexSid/recipes/0.yml").readText())!!.title)
        assertEquals(listOf(indexSid), root.list()!!.toList())
        // The same for a timeout and for the deadline.
        for (e in listOf(SocketTimeoutException("Read timed out"), AppStore.Late())) {
            val n = FakeNet(mapOf(indexUrl to index("a", "b"), at("a.yml") to casa("A3"), at("b.yml") to e))
            assertEquals(e.toString(), "store_network", importFails(root, n, refresh = true))
            assertEquals(listOf("a:A", "b:B", "c:C"), listed(root))
        }
    }

    @Test fun skipsAreCountedPerBucket() {
        val root = tmp.newFolder("app-store")
        val log = ArrayList<String>()
        val net = FakeNet(mapOf(
            indexUrl to index("ok", "gone", "x86", "root", "huge", "junk"),
            at("ok.yml") to casa("Ok"), // gone.yml answers HTTP 404
            at("x86.yml") to casa("X86", arch = "amd64"), at("root.yml") to casa("Root", privileged = true),
            at("huge.yml") to AppStore.TooBig(), at("junk.yml") to "just: text\n",
        ))
        run(root, net, log = log)
        assertEquals(listOf("ok:Ok"), listed(root))
        val summary = AppStore.readSource(File(root, indexSid))!!.meta.getJSONObject("summary")
        assertEquals(6, summary.getInt("total"))
        assertEquals(1, summary.getInt("kept"))
        val skipped = summary.getJSONObject("skipped")
        assertEquals(listOf(1, 1, 1, 1, 1), listOf("arch", "refused", "privileged", "tooBig", "download").map(skipped::getInt))
        assertTrue(log.toString(), log.contains("Imported 1 of 6 apps. 5 skipped: 1 not for this processor, 1 refused by the compose check, " +
            "1 privileged, 1 too big, 1 could not be downloaded."))
        // Every recipe was asked for once, past the 404 and the oversized one.
        assertEquals(6, net.asked.count { it.endsWith(".yml") })
    }

    @Test fun noKeptAppIsStoreEmptyAndKeepsOldStore() {
        val root = tmp.newFolder("app-store")
        oldStore(root)
        val net = FakeNet(mapOf(indexUrl to index("a", "b"), at("a.yml") to casa("A2", arch = "amd64"), at("b.yml") to casa("B2", privileged = true)))
        assertEquals("store_empty", importFails(root, net, refresh = true))
        assertEquals(listOf("a:A", "b:B", "c:C"), listed(root))
        // An add that keeps nothing leaves nothing behind.
        val other = "https://other.example/index.json"
        val empty = FakeNet(mapOf(other to "{\"apps\": [{\"id\": \"a\", \"compose_url\": \"a.yml\"}]}", "https://other.example/a.yml" to casa("A", arch = "amd64")))
        assertEquals("store_empty", importFails(root, empty, url = other))
        assertEquals(listOf(indexSid), root.list()!!.toList())
    }

    @Test fun refreshOfRemovedStoreIsStoreMissing() {
        val root = tmp.newFolder("app-store")
        oldStore(root)
        // The user removes the store while its refresh downloads.
        val net = FakeNet(mapOf(indexUrl to index("a"), at("a.yml") to casa("A2"))) { url ->
            if (url == indexUrl) assertTrue(AppStore.remove(root, indexSid))
        }
        assertEquals("store_missing", importFails(root, net, refresh = true))
        assertFalse(File(root, indexSid).exists())
        assertEquals(emptyList<String>(), root.list()!!.filter { it.startsWith(indexSid) })
        // An add of the same address after that is a new store.
        run(root, FakeNet(mapOf(indexUrl to index("a"), at("a.yml") to casa("A3"))))
        assertEquals(listOf("a:A3"), listed(root))
    }

    @Test fun externalTestedClaimIsStripped() {
        val claim = casa("Claims", tested = true)
        assertNotNull("the fixture carries a Tested record", AppStoreCore.read("a", claim)!!.tested)
        val root = tmp.newFolder("app-store")
        run(root, FakeNet(mapOf(indexUrl to index("a"), at("a.yml") to claim)))
        val kept = AppStore.readSource(File(root, indexSid))!!.apps.single()
        assertNull(kept.tested)
        assertEquals("external", AppStoreCore.label(kept, false, "arm64"))
        // The recipe text itself is kept as the store sent it.
        assertEquals(claim, File(root, "$indexSid/recipes/0.yml").readText())
        // The same through an archive.
        val archiveUrl = "https://store.example/store.tar.gz"
        val sid = StoreSourceCore.sourceId(archiveUrl)
        run(root, FakeNet(mapOf(archiveUrl to StoreSourceCore.Archive(mapOf("a" to claim, "b" to casa("B")), setOf("big")))), url = archiveUrl)
        val fromArchive = AppStore.readSource(File(root, sid))!!
        assertEquals(listOf(null, null), fromArchive.apps.map { it.tested })
        assertEquals(1, fromArchive.meta.getJSONObject("summary").getJSONObject("skipped").getInt("tooBig"))
    }

    /** Ruling R21: the store's own address answering with an HTTP status is not a store; a dropped connection is the network. */
    @Test fun storeAddressRefusalIsNotCasaos() {
        val root = tmp.newFolder("app-store")
        val archiveUrl = "https://github.com/someone/no-such-repo"
        assertEquals("store_not_casaos", importFails(root, FakeNet(emptyMap()), url = indexUrl))
        assertEquals("store_not_casaos", importFails(root, FakeNet(emptyMap()), url = archiveUrl))
        assertEquals("store_not_casaos", importFails(root, FakeNet(mapOf(indexUrl to AppStore.Refused("more than 5 redirects")))))
        val codeload = StoreSourceCore.sourceUrl(archiveUrl)
        for (e in listOf(UnknownHostException("store.example"), SocketException("Connection reset"), AppStore.Late())) {
            assertEquals(e.toString(), "store_network", importFails(root, FakeNet(mapOf(indexUrl to e))))
            assertEquals(e.toString(), "store_network", importFails(root, FakeNet(mapOf(codeload to e)), url = archiveUrl))
        }
        assertEquals("store_too_big", importFails(root, FakeNet(mapOf(indexUrl to AppStore.TooBig()))))
        assertEquals(emptyList<String>(), root.list()!!.toList())
    }

    @Test fun refreshKeepsIconsItCouldNotFetch() {
        val root = tmp.newFolder("app-store")
        val png2 = png.copyOf().also { it[20] = 2 }
        val jpeg = byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte(), 0xe0.toByte()) + ByteArray(16)
        run(root, FakeNet(mapOf(
            indexUrl to index("a", "b", "c"), at("a.yml") to casa("A"), at("b.yml") to casa("B"), at("c.yml") to casa("C"),
            at("a.png") to png, at("b.png") to png, at("c.png") to jpeg,
        )))
        val live = File(root, indexSid)
        assertTrue(png.contentEquals(File(live, "icons/0").readBytes()))
        // The refresh: a's icon misses the deadline, b's is new, c's is now not an image, and d is new without one.
        val log = ArrayList<String>()
        run(root, FakeNet(mapOf(
            indexUrl to index("d", "a", "b", "c"), at("a.yml") to casa("A"), at("b.yml") to casa("B"), at("c.yml") to casa("C"), at("d.yml") to casa("D"),
            at("a.png") to AppStore.Late(), at("b.png") to png2, at("c.png") to "<html>not an image</html>", at("d.png") to SocketTimeoutException("Read timed out"),
        )), refresh = true, log = log)
        assertEquals(listOf("d:D", "a:A", "b:B", "c:C"), listed(root))
        assertFalse("d had no icon to keep", File(live, "icons/0").exists())
        assertTrue("a keeps its icon", png.contentEquals(File(live, "icons/1").readBytes()))
        assertTrue("b gets its new icon", png2.contentEquals(File(live, "icons/2").readBytes()))
        assertTrue("c keeps its last good icon", jpeg.contentEquals(File(live, "icons/3").readBytes()))
        assertTrue(log.toString(), log.contains("Icons: 3 of 4, 2 kept from the last copy"))
        // A first import has no copy to keep icons from: an icon past the deadline is left out.
        val other = "https://other.example/index.json"
        val sid = StoreSourceCore.sourceId(other)
        run(root, FakeNet(mapOf(other to index("a"), "https://other.example/a.yml" to casa("A"), "https://other.example/a.png" to AppStore.Late())), url = other)
        assertFalse(File(root, "$sid/icons/0").exists())
    }

    @Test fun storeNames() {
        assertEquals("CasaOS-AppStore", AppStore.storeName("https://github.com/IceWhaleTech/CasaOS-AppStore"))
        assertEquals("big-bear-casaos", AppStore.storeName("https://codeload.github.com/bigbeartechworld/big-bear-casaos/tar.gz/HEAD"))
        assertEquals("apps.example.com", AppStore.storeName("https://apps.example.com/store/index.json"))
        assertEquals("example.com", AppStore.storeName("https://example.com/releases/store.tar.gz"))
        assertEquals("casaos.app", AppStore.storeName("https://casaos.app/store/main.zip"))
    }

    @Test fun summaryText() {
        val s = StoreSourceCore.Summary(380, 212, mapOf(
            AppStoreCore.Skip.ARCH to 94, AppStoreCore.Skip.REFUSED to 51, AppStoreCore.Skip.PRIVILEGED to 23,
        ))
        assertEquals(
            "Imported 212 of 380 apps. 168 skipped: 94 not for this processor, 51 refused by the compose check, " +
                "23 privileged, 0 too big, 0 could not be downloaded.",
            AppStore.summaryText(s),
        )
    }
}
