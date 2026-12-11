package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ComposeAppsCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val server = "ghcr.io/immich-app/immich-server:release"
    private val db = "ghcr.io/immich-app/postgres:14@sha256:" + "2".repeat(64)

    private fun app(id: String = "custom-immich", name: String = "Immich", uiPort: Int? = 2283) = ComposeApp(
        id = id, name = name,
        compose = "services:\n  server:\n    image: $server\n    ports: ['2283:2283']\n  db:\n    image: $db\n",
        files = linkedMapOf(".env" to "DB_PASSWORD=postgres\n", "./db.env" to "POSTGRES_USER=immich\n", "env/extra.env" to ""),
        pins = linkedMapOf(
            server to Pin("ghcr.io/immich-app/immich-server@sha256:" + "a".repeat(64), true),
            db to Pin("ghcr.io/immich-app/postgres@sha256:" + "2".repeat(64), false),
        ),
        imagePorts = linkedMapOf(server to listOf(2283, 8081), db to listOf(5432)),
        ports = linkedMapOf(2283 to PortAssignment(2283, 2283), 5432 to PortAssignment(20000, null), 8081 to PortAssignment(20001, null)),
        uiPort = uiPort, size = "≈ 1.9 GB",
    )

    private fun image(id: String = "custom-kuma", name: String = "Uptime Kuma") =
        CustomApp(id, name, "louislam/uptime-kuma:1.23.16", 3001, true, listOf("/app/data"), emptyMap(), emptyList(), "≈ 180 MB")

    private fun code(block: () -> Unit) = try { block(); "" } catch (e: CustomAppsCore.Invalid) { e.code }

    /** [ComposeAppsCore.toJson] of [app] with [pairs] replaced (a null value removes the key). */
    private fun def(vararg pairs: Pair<String, Any?>): JSONObject = ComposeAppsCore.toJson(app()).apply {
        for ((k, v) in pairs) if (v == null) remove(k) else put(k, v)
    }

    private fun entries(f: File): List<JSONObject> = JSONArray(f.readText()).let { a -> (0 until a.length()).map(a::getJSONObject) }
    private fun entryText(f: File, id: String): String = entries(f).single { it.optString("id") == id }.toString()

    @Test fun roundTrip() {
        for (a in listOf(app(), app(uiPort = null))) {
            val json = ComposeAppsCore.toJson(a)
            assertEquals(ComposeAppsCore.KIND, json.getString("kind"))
            // Through text, as load reads it: numbers come back as whatever the parser picks.
            val b = ComposeAppsCore.fromJson(JSONObject(json.toString()))
            assertEquals(a.id, b.id)
            assertEquals(a.name, b.name)
            assertEquals(a.compose, b.compose)
            assertEquals(a.files, b.files)
            assertEquals(a.pins, b.pins)
            assertEquals(a.imagePorts, b.imagePorts)
            assertEquals(a.ports, b.ports)
            assertEquals(a.uiPort, b.uiPort)
            assertEquals(a.size, b.size)
            assertEquals(a, b)
        }
        assertFalse("an absent UI port is left out", ComposeAppsCore.toJson(app(uiPort = null)).has("uiPort"))
        assertFalse("an internal port has no wanted host port", ComposeAppsCore.toJson(app()).getJSONObject("ports").getJSONObject("5432").has("wanted"))
        // A module without env files or published ports.
        val bare = app().copy(files = emptyMap(), imagePorts = emptyMap(), ports = emptyMap(), uiPort = null, size = "")
        assertEquals(bare, ComposeAppsCore.fromJson(ComposeAppsCore.toJson(bare)))
        // Absent maps read as empty.
        assertEquals(bare, ComposeAppsCore.fromJson(def("files" to null, "imagePorts" to null, "ports" to null, "uiPort" to null, "size" to "")))
    }

    @Test fun eachSaverKeepsTheOther() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        CustomAppsCore.save(f, listOf(image()))
        ComposeAppsCore.save(f, listOf(app()))
        assertEquals(listOf("custom-kuma"), CustomAppsCore.load(f).map { it.id })
        assertEquals(listOf(app()), ComposeAppsCore.load(f))

        // An image save keeps the compose entry byte for byte, and the other way round.
        val composeText = entryText(f, "custom-immich")
        CustomAppsCore.save(f, listOf(image(name = "Kuma")))
        assertTrue(f.readText().contains(composeText))
        assertEquals(composeText, entryText(f, "custom-immich"))
        assertEquals(listOf(app()), ComposeAppsCore.load(f))
        val imageText = entryText(f, "custom-kuma")
        ComposeAppsCore.save(f, listOf(app(name = "Photos")))
        assertTrue(f.readText().contains(imageText))
        assertEquals(listOf("Kuma"), CustomAppsCore.load(f).map { it.name })
        assertEquals(listOf("Photos"), ComposeAppsCore.load(f).map { it.name })

        // A compose entry neither kind can read (hand edit, newer Homedroid) survives both savers.
        val broken = def("id" to "custom-broken", "compose" to "", "future" to JSONObject().put("x", 1))
        f.writeText(JSONArray(entries(f) + broken).toString())
        val brokenText = entryText(f, "custom-broken")
        assertEquals(listOf("custom-kuma"), CustomAppsCore.load(f).map { it.id })
        assertEquals(listOf("custom-immich"), ComposeAppsCore.load(f).map { it.id })
        CustomAppsCore.save(f, listOf(image()))
        assertEquals(brokenText, entryText(f, "custom-broken"))
        ComposeAppsCore.save(f, listOf(app()))
        assertEquals(brokenText, entryText(f, "custom-broken"))
        assertTrue(f.readText().contains(brokenText))
        assertEquals(3, entries(f).size)
        // Compose ids are taken for new image modules, readable or not.
        assertEquals(setOf("custom-immich", "custom-broken"), CustomAppsCore.preservedIds(f))

        // Deleting every module of one kind leaves the other.
        CustomAppsCore.save(f, emptyList())
        assertEquals(listOf("custom-immich"), ComposeAppsCore.load(f).map { it.id })
        ComposeAppsCore.save(f, emptyList())
        assertEquals(listOf(brokenText), entries(f).map { it.toString() })
        assertFalse(File(tmp.root, CustomAppsCore.FILE + ".tmp").exists())
    }

    @Test fun invalidEntries() {
        // Each parser refuses the other kind, so neither saver drops the other's entries.
        assertEquals("kind_other", code { CustomAppsCore.fromJson(def()) })
        assertEquals("kind_other", code { ComposeAppsCore.fromJson(CustomAppsCore.toJson(image())) })
        assertEquals("kind_other", code { ComposeAppsCore.fromJson(def("kind" to "image")) })
        assertEquals("kind_other", code { ComposeAppsCore.fromJson(def("kind" to null)) })
        assertEquals("kind_other", code { CustomAppsCore.fromJson(CustomAppsCore.toJson(image()).put("kind", "image")) })

        for (id in listOf("immich", "custom-", "custom-Immich", "custom-" + "a".repeat(33), 7)) {
            assertEquals("$id", "id_bad", code { ComposeAppsCore.fromJson(def("id" to id)) })
        }
        assertEquals("id_bad", code { ComposeAppsCore.fromJson(def("id" to null)) })
        for (name in listOf("", "   ", "x".repeat(41), "a\nb", 5)) {
            assertEquals("$name", "name_bad", code { ComposeAppsCore.fromJson(def("name" to name)) })
        }

        for (compose in listOf("", " \n", "x".repeat(ComposeAppsCore.MAX_COMPOSE + 1), "é".repeat(ComposeAppsCore.MAX_COMPOSE / 2 + 1), 1)) {
            assertEquals("compose_bad", code { ComposeAppsCore.fromJson(def("compose" to compose)) })
        }
        assertEquals("compose_bad", code { ComposeAppsCore.fromJson(def("compose" to null)) })
        assertEquals("", code { ComposeAppsCore.fromJson(def("compose" to "x".repeat(ComposeAppsCore.MAX_COMPOSE))) })

        fun files(vararg pairs: Pair<String, Any>) = JSONObject().apply { for ((k, v) in pairs) put(k, v) }
        val tooMany = files(*(0..ComposeAppsCore.MAX_FILES).map { "f$it.env" to "" }.toTypedArray())
        val badFiles = listOf(
            tooMany, files(".env" to "x".repeat(ComposeAppsCore.MAX_FILE + 1)), files(".env" to 1),
            files("/etc/passwd" to ""), files("../x.env" to ""), files("env/../../x.env" to ""), files("./" to ""),
            files("" to ""), files("  " to ""), files("a\u0000.env" to ""), files("a\n.env" to ""),
            files("x.env" to "", "./x.env" to ""), files("x".repeat(256) to ""),
        )
        for (v in badFiles) assertEquals("$v", "files_bad", code { ComposeAppsCore.fromJson(def("files" to v)) })
        assertEquals("files_bad", code { ComposeAppsCore.fromJson(def("files" to JSONArray())) })
        val okFiles = files(*(1..ComposeAppsCore.MAX_FILES).map { "./dir/f$it.env" to "x".repeat(ComposeAppsCore.MAX_FILE) }.toTypedArray())
        assertEquals("", code { ComposeAppsCore.fromJson(def("files" to okFiles)) })
        assertEquals("", code { ComposeAppsCore.fromJson(def("files" to files(".env" to "", "app.env" to ""))) })

        fun pins(ref: String, digest: Any?, follow: Any? = true) =
            JSONObject().put(ref, JSONObject().put("digest", digest ?: JSONObject.NULL).put("follow", follow ?: JSONObject.NULL))
        val hex = "a".repeat(64)
        val badPins = listOf(
            pins(server, "ghcr.io/immich-app/immich-server"), pins(server, "ghcr.io/immich-app/immich-server:release"),
            pins(server, "ghcr.io/immich-app/immich-server:release@sha256:$hex"), pins(server, "ghcr.io/x@sha256:abc"),
            pins(server, "ghcr.io/x@sha256:" + "A".repeat(64)), pins(server, "@sha256:$hex"), pins(server, null),
            pins(server, "ghcr.io/x@sha256:$hex", follow = "yes"), pins(server, "ghcr.io/x@sha256:$hex", follow = null),
            pins("", "ghcr.io/x@sha256:$hex"), pins("a b:1", "ghcr.io/x@sha256:$hex"),
            JSONObject().put(server, "ghcr.io/x@sha256:$hex"), JSONArray(),
            JSONObject().apply { for (i in 0..ComposeAppsCore.MAX_SERVICES) put("r$i:1", JSONObject().put("digest", "r$i@sha256:$hex").put("follow", true)) },
        )
        for (v in badPins) assertEquals("$v", "pins_bad", code { ComposeAppsCore.fromJson(def("pins" to v)) })
        assertEquals("", code { ComposeAppsCore.fromJson(def("pins" to pins("postgres", "postgres@sha256:$hex", false))) })

        fun ports(key: String, real: Any?, wanted: Any? = null) =
            JSONObject().put(key, JSONObject().put("real", real ?: JSONObject.NULL).also { if (wanted != null) it.put("wanted", wanted) })
        val badPorts = listOf(
            ports("0", 8000), ports("65536", 8000), ports("080", 8000), ports("+80", 8000), ports("http", 8000),
            ports("80", 0), ports("80", 65536), ports("80", 70000), ports("80", "8000"), ports("80", 8000.5), ports("80", null),
            ports("80", 8000, wanted = 0), ports("80", 8000, wanted = "8000"),
            JSONObject().put("80", 8000), JSONArray(),
            JSONObject().apply { for (p in 1..PortMapCore.MAX_ENTRIES + 1) put("$p", JSONObject().put("real", 20000 + p)) },
        )
        for (v in badPorts) assertEquals("$v", "ports_bad", code { ComposeAppsCore.fromJson(def("ports" to v)) })
        assertEquals("", code { ComposeAppsCore.fromJson(def("ports" to ports("1", 65535, wanted = 1))) })
        for (v in listOf(0, 65536, "2283")) assertEquals("ports_bad", code { ComposeAppsCore.fromJson(def("uiPort" to v)) })
        for (v in listOf(JSONObject().put(server, JSONArray(listOf(0))), JSONObject().put(server, 2283), JSONObject().put("", JSONArray()),
            JSONObject().put(server, JSONArray((1..PortMapCore.MAX_ENTRIES + 1).toList())))) {
            assertEquals("$v", "ports_bad", code { ComposeAppsCore.fromJson(def("imagePorts" to v)) })
        }

        for (size in listOf("x".repeat(33), 5)) assertEquals("size_bad", code { ComposeAppsCore.fromJson(def("size" to size)) })
    }

    @Test fun loadSkipsBadEntriesAndSurvivesBrokenFiles() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        assertEquals(emptyList<ComposeApp>(), ComposeAppsCore.load(f))
        val logged = ArrayList<String>()
        for (text in listOf("{not json", "{}", "")) {
            f.writeText(text)
            assertEquals(text, emptyList<ComposeApp>(), ComposeAppsCore.load(f, logged::add))
        }
        assertEquals(3, logged.size)
        logged.clear()
        // Image entries are the other kind, not errors; a broken compose entry and a repeated id are logged.
        f.writeText(JSONArray().put(CustomAppsCore.toJson(image())).put(def("compose" to "")).put(def()).put(def("name" to "Again")).put("x").toString())
        assertEquals(listOf(app()), ComposeAppsCore.load(f, logged::add))
        assertEquals(3, logged.size)
        assertTrue(logged.toString(), logged.any { "compose_bad" in it } && logged.any { "duplicate" in it })
        // And the image loader passes over compose entries without a word.
        logged.clear()
        assertEquals(listOf("custom-kuma"), CustomAppsCore.load(f, logged::add).map { it.id })
        assertTrue(logged.toString(), logged.none { "kind_other" in it })
        // At most MAX_APPS of one kind are loaded.
        f.writeText(JSONArray((0..CustomAppsCore.MAX_APPS).map { ComposeAppsCore.toJson(app(id = "custom-c$it")) }).toString())
        assertEquals(CustomAppsCore.MAX_APPS, ComposeAppsCore.load(f).size)
    }

    @Test fun aComposeSaveMovesAFileThatIsNotAnArrayAside() {
        val f = File(tmp.root, CustomAppsCore.FILE).apply { writeText("{not json") }
        ComposeAppsCore.save(f, listOf(app()))
        assertEquals("{not json", File(tmp.root, CustomAppsCore.FILE + CustomAppsCore.BROKEN_SUFFIX).readText())
        assertEquals(listOf(app()), ComposeAppsCore.load(f))
    }

    @Test fun theServiceLimitIsTheProjectOne() {
        assertEquals(ComposeCore.MAX_SERVICES, ComposeAppsCore.MAX_SERVICES)
    }
}
