package dev.homedroid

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

        assertNull(AppStore.sniffIcon("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()))
        assertNull(AppStore.sniffIcon("<html><script>alert(1)</script></html>".toByteArray()))
        assertNull(AppStore.sniffIcon(png + ByteArray(StoreSourceCore.MAX_ICON + 1 - png.size)))
        assertNull(AppStore.sniffIcon(java.util.Random(7).let { r -> ByteArray(512).also { r.nextBytes(it); it[0] = 0x42 } }))
        assertNull(AppStore.sniffIcon("RIFF\u0014\u0000\u0000\u0000WAVEfmt ".toByteArray()))
        assertNull(AppStore.sniffIcon(png.copyOf(4)))
        assertNull(AppStore.sniffIcon(ByteArray(0)))
    }

    @Test fun stagedNamesAreIndexes() {
        val root = tmp.newFolder("store-root").let { File(it, "app-store") }
        val staged = AppStore.writeStaged(
            root, sid, meta("Evil"),
            listOf(recipe("../evil") to "compose evil", recipe("ok") to "compose ok"),
            mapOf("../evil" to png, "ok" to "<svg/>".toByteArray()),
        )
        assertEquals(root, staged.parentFile)
        assertEquals("compose evil", File(staged, "recipes/0.yml").readText())
        assertEquals("compose ok", File(staged, "recipes/1.yml").readText())
        assertTrue(png.contentEquals(File(staged, "icons/0").readBytes()))
        // An icon that is not a PNG, JPEG or WebP is not stored.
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
