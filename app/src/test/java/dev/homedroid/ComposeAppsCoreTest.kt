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

    @Test fun storeAppRoundTrips() {
        val a = app().copy(storeApp = "homedroid/uptime-kuma")
        val json = ComposeAppsCore.toJson(a)
        assertEquals("homedroid/uptime-kuma", json.getString("storeApp"))
        assertEquals(a, ComposeAppsCore.fromJson(JSONObject(json.toString())))
        assertEquals("homedroid/uptime-kuma", ComposeAppsCore.fromJson(JSONObject(json.toString())).storeApp)
        val plain = ComposeAppsCore.toJson(app())
        assertFalse(plain.has("storeApp"))
        assertEquals(null, ComposeAppsCore.fromJson(JSONObject(plain.toString())).storeApp)
    }

    @Test fun storeAppValidated() {
        for (bad in listOf("../x", "homedroid/", "ABC/x", "homedroid", "homedroid/a/b", "abc/x", "0123456789ab/x y", 5)) {
            assertEquals("store_app_bad for $bad", "store_app_bad", code { ComposeAppsCore.readStoreApp(bad) })
        }
        assertEquals("homedroid/uptime-kuma", ComposeAppsCore.readStoreApp("homedroid/uptime-kuma"))
        assertEquals("0123456789ab/Some.App.1+x-y", ComposeAppsCore.readStoreApp("0123456789ab/Some.App.1+x-y"))
        assertEquals(null, ComposeAppsCore.readStoreApp(null))
        assertEquals(null, ComposeAppsCore.readStoreApp(JSONObject.NULL))
        assertEquals("store_app_bad", code { ComposeAppsCore.fromJson(def("storeApp" to "../x")) })
    }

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

    @Test fun aSaveNeverDropsAnEntryOfTheOtherKindWithTheSameId() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        // New modules get an id no entry of either kind has; a hand edit or an older build can still repeat one.
        ComposeAppsCore.save(f, listOf(app(id = "custom-kuma")))
        val composeText = entryText(f, "custom-kuma")
        CustomAppsCore.save(f, listOf(image()))
        assertTrue(f.readText().contains(composeText))
        assertEquals(listOf(app(id = "custom-kuma")), ComposeAppsCore.load(f))
        assertEquals(listOf("custom-kuma"), CustomAppsCore.load(f).map { it.id })
        // And the other way round.
        val imageText = entries(f).single { it.optString("id") == "custom-kuma" && !it.has("kind") }.toString()
        ComposeAppsCore.save(f, listOf(app(id = "custom-kuma", name = "Photos")))
        assertTrue(f.readText().contains(imageText))
        assertEquals(listOf("Uptime Kuma"), CustomAppsCore.load(f).map { it.name })
        assertEquals(listOf("Photos"), ComposeAppsCore.load(f).map { it.name })
        assertEquals(2, entries(f).size)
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

    // ---- editing ----

    @Test fun editActionCases() {
        val old = app()
        fun action(new: ComposeApp, installed: Boolean = true) = ComposeAppsCore.editAction(old, new, installed)
        // Equal pins: reconcile restarts only services whose Spec changed (installed or not, as image modules).
        assertEquals(CustomAppsCore.EditAction.RECONCILE, action(old.copy(name = "Photos", files = mapOf(".env" to "DB_PASSWORD=other\n"))))
        assertEquals(CustomAppsCore.EditAction.RECONCILE, action(old.copy(ports = mapOf(2283 to PortAssignment(2284, 2284))), installed = false))
        // A changed pin starts the update job on an installed module; otherwise the next install pulls it.
        val repinned = old.copy(pins = old.pins + (server to Pin("ghcr.io/immich-app/immich-server@sha256:" + "b".repeat(64), true)))
        assertEquals(CustomAppsCore.EditAction.UPDATE, action(repinned))
        assertEquals(CustomAppsCore.EditAction.NONE, action(repinned, installed = false))
        // A service removed with its image, or a new image: the update job pulls and removes image folders.
        val fewer = old.copy(compose = "services:\n  server:\n    image: $server\n", pins = old.pins - db)
        assertEquals(CustomAppsCore.EditAction.UPDATE, action(fewer))
        assertEquals(CustomAppsCore.EditAction.NONE, action(fewer, installed = false))
    }

    @Test fun aRenamedServiceMovesItsImageFolderThroughTheUpdateJob() {
        // The image key is the service name, so the same pins under another name need a pull.
        val old = app()
        val renamed = old.copy(compose = old.compose.replace("  db:", "  database:"))
        assertEquals(old.pins, renamed.pins)
        assertEquals(CustomAppsCore.EditAction.UPDATE, ComposeAppsCore.editAction(old, renamed, installed = true))
        assertEquals(CustomAppsCore.EditAction.NONE, ComposeAppsCore.editAction(old, renamed, installed = false))
    }

    // ---- check ----

    private val hex = { c: Char -> c.toString().repeat(64) }
    private val vaultwarden = javaClass.classLoader!!.getResource("compose/vaultwarden/compose.yaml")!!.readText()
    private val vwRef = "vaultwarden/server:latest"
    private val vwPin = "vaultwarden/server@sha256:" + hex('a')

    private fun info(ports: List<Int>, mb: Long = 100, entrypoint: List<String> = listOf("/start.sh")) =
        ImageInfo(ports, listOf("/data"), emptyMap(), entrypoint, emptyList(), mb shl 20)

    /** A registry without a network: tags to pinned references, and what each pinned reference holds. */
    private class Registry(val tags: Map<String, String>, val images: Map<String, ImageInfo>, val errors: Map<String, String> = emptyMap()) {
        val resolved = ArrayList<String>()
        val inspected = ArrayList<String>()
        fun resolve(ref: String): String {
            resolved += ref
            errors[ref]?.let { throw Oci.InspectError(it, ref) }
            return tags[ref] ?: throw Oci.InspectError("not_found", ref)
        }
        fun inspect(ref: String): ImageInfo {
            inspected += ref
            errors[ref]?.let { throw Oci.InspectError(it, ref) }
            return images[ref] ?: throw Oci.InspectError("not_found", ref)
        }
    }

    private fun vwRegistry(errors: Map<String, String> = emptyMap()) = Registry(mapOf(vwRef to vwPin), mapOf(vwPin to info(listOf(80))), errors)

    private fun check(
        compose: String, registry: Registry, stored: ComposeApp? = null, requested: Map<String, Pin> = emptyMap(),
        taken: Map<Int, String> = emptyMap(), running: Boolean = false, probe: (Int) -> Boolean = { false },
        adaptations: List<ComposeCore.Adaptation> = emptyList(),
    ): ComposeAppsCore.Report {
        val project = ComposeCore.project(compose, stored?.files.orEmpty(), arch = "")
        val images = ComposeAppsCore.pinImages(project, stored, requested, registry::resolve, registry::inspect)
        return ComposeAppsCore.report(project, images, stored, taken, running, probe, adaptations)
    }

    @Test fun checkPinsEveryImageAndAssignsItsPorts() {
        val registry = vwRegistry()
        val r = check(vaultwarden, registry)
        assertTrue(r.lines.toString(), r.ok)
        assertEquals(listOf(vwRef), registry.resolved)
        assertEquals("the image is read by its digest", listOf(vwPin), registry.inspected)
        assertEquals(mapOf(vwRef to Pin(vwPin, true)), r.pins)
        assertEquals(mapOf(vwRef to listOf(80)), r.imagePorts)
        assertEquals(mapOf(80 to PortAssignment(8000, 8000)), r.assigned)
        assertEquals("vaultwarden", r.name)
        assertEquals("≈ 100 MB", r.size)
        assertEquals(80, r.uiPort)

        val json = JSONObject(r.json().toString())
        assertEquals(setOf("ok", "name", "size", "files", "services", "lines", "ports", "uiPort", "pins"), json.keys().asSequence().toSet())
        assertTrue(json.getBoolean("ok"))
        assertEquals(listOf(".env"), json.getJSONArray("files").let { a -> (0 until a.length()).map(a::getString) })
        val service = json.getJSONArray("services").getJSONObject(0)
        assertEquals("vaultwarden", service.getString("name")); assertEquals(vwRef, service.getString("image"))
        assertEquals(vwPin, service.getString("pinned")); assertEquals("≈ 100 MB", service.getString("size"))
        assertFalse(service.getBoolean("adapted"))
        val port = json.getJSONArray("ports").getJSONObject(0)
        assertEquals(80, port.getInt("guest")); assertEquals(8000, port.getInt("real")); assertEquals(8000, port.getInt("wanted"))
        assertTrue(port.getBoolean("published")); assertFalse(port.getBoolean("loopback")); assertEquals("vaultwarden", port.getString("service"))
        assertEquals(JSONObject().put("digest", vwPin).put("follow", true).toString(), json.getJSONObject("pins").getJSONObject(vwRef).toString())
        val line = json.getJSONArray("lines").getJSONObject(0)
        assertEquals(setOf("level", "code", "line", "service", "params"), line.keys().asSequence().toSet())

        // What a save stores.
        val saved = r.app("custom-vaultwarden", "Vault", ComposeAppsCore.Texts(vaultwarden, emptyMap()), uiPort = 80)
        assertEquals(ComposeApp("custom-vaultwarden", "Vault", vaultwarden, emptyMap(), r.pins, r.imagePorts, r.assigned, 80, "≈ 100 MB"), saved)
        assertEquals(saved, ComposeAppsCore.fromJson(JSONObject(ComposeAppsCore.toJson(saved).toString())))
    }

    @Test fun editingWithoutTouchingAnImageNeedsNoNetwork() {
        val stored = check(vaultwarden, vwRegistry()).app("custom-vaultwarden", "Vault", ComposeAppsCore.Texts(vaultwarden, emptyMap()), 80)
        val edited = vaultwarden.replace("https://vw.example.org", "https://vault.example.org")
        val offline = Registry(emptyMap(), emptyMap(), errors = mapOf(vwRef to "network", vwPin to "network"))
        // Its own ports are left out of the taken list, and every port is in use (its own process holds them).
        val taken = CustomAppsCore.takenPorts(emptyMap(), emptyMap(), emptySet(), emptyList(), stored.id, listOf(stored))
        val r = check(edited, offline, stored = stored, taken = taken, running = true, probe = { true })
        assertTrue(r.lines.toString(), r.ok)
        assertEquals(emptyList<String>(), offline.resolved)
        assertEquals(emptyList<String>(), offline.inspected)
        assertEquals(stored.pins, r.pins)
        assertEquals(stored.imagePorts, r.imagePorts)
        assertEquals(stored.ports, r.assigned)
        assertTrue(r.lines.none { it.code == "port_replaced" })
        assertEquals("the stored size is kept", stored.size, r.size)
        assertEquals("the stored name is suggested", "Vault", r.name)
        assertEquals(CustomAppsCore.EditAction.RECONCILE,
            ComposeAppsCore.editAction(stored, r.app(stored.id, stored.name, ComposeAppsCore.Texts(edited, emptyMap()), 80), installed = true))
        // A pin the client sends for the same reference does not replace the stored one.
        val other = Pin("vaultwarden/server@sha256:" + hex('b'), true)
        assertEquals(stored.pins, check(edited, offline, stored = stored, requested = mapOf(vwRef to other)).pins)
        assertEquals(emptyList<String>(), offline.inspected)
    }

    @Test fun aRunningModulesOwnPortsAreNotInUse() {
        val stored = check(vaultwarden, vwRegistry()).app("custom-vaultwarden", "Vault", ComposeAppsCore.Texts(vaultwarden, emptyMap()), 80)
        // The app now listens on 8080; the module's own 8000 is free for it while the module runs.
        val moved = vaultwarden.replace("- 8000:80", "- 8000:8080")
        val probed = ArrayList<Int>()
        val r = check(moved, vwRegistry(), stored = stored, running = true, probe = { probed += it; true })
        assertEquals(PortAssignment(8000, 8000), r.assigned[8080])
        assertFalse("its own port is not probed", 8000 in probed)
        // Stopped, the probe decides: something else holds 8000 now.
        val stopped = check(moved, vwRegistry(), stored = stored, running = false, probe = { it == 8000 })
        assertEquals(PortAssignment(21000, 8000), stopped.assigned[8080])
        assertTrue(stopped.lines.any { it.code == "port_replaced" && it.params["owner"] == CustomAppsCore.OWNER_PHONE })
    }

    @Test fun aRequestPinIsReadByDigestWhenItsRepositoryMatches() {
        val reviewed = "vaultwarden/server@sha256:" + hex('b')
        val registry = Registry(mapOf(vwRef to vwPin), mapOf(vwPin to info(listOf(80)), reviewed to info(listOf(80), mb = 90)))
        // follow comes from the reference as written, not from the request.
        val r = check(vaultwarden, registry, requested = mapOf(vwRef to Pin(reviewed, false)))
        assertEquals(emptyList<String>(), registry.resolved)
        assertEquals(listOf(reviewed), registry.inspected)
        assertEquals(mapOf(vwRef to Pin(reviewed, true)), r.pins)
        assertEquals("≈ 90 MB", r.size)
        // The same repository written another way matches.
        val qualified = "docker.io/vaultwarden/server@sha256:" + hex('b')
        val q = Registry(emptyMap(), mapOf(qualified to info(listOf(80))))
        assertEquals(Pin(qualified, true), check(vaultwarden, q, requested = mapOf(vwRef to Pin(qualified, true))).pins[vwRef])
        // Another repository is never trusted: the tag is resolved again.
        val evil = Registry(mapOf(vwRef to vwPin), mapOf(vwPin to info(listOf(80))))
        val e = check(vaultwarden, evil, requested = mapOf(vwRef to Pin("evil/server@sha256:" + hex('c'), true)))
        assertEquals(listOf(vwRef), evil.resolved)
        assertEquals(listOf(vwPin), evil.inspected)
        assertEquals(mapOf(vwRef to Pin(vwPin, true)), e.pins)
    }

    @Test fun aRequestPinNeverReplacesADigestWrittenInTheFile() {
        val written = "vaultwarden/server@sha256:" + hex('d')
        val compose = vaultwarden.replace(vwRef, written)
        val other = "vaultwarden/server@sha256:" + hex('b')
        val registry = Registry(mapOf(written to written), mapOf(written to info(listOf(80)), other to info(listOf(80), mb = 90)))
        // Same repository, another digest: the request is ignored, the file's digest is pinned.
        val r = check(compose, registry, requested = mapOf(written to Pin(other, true)))
        assertTrue(r.lines.toString(), r.ok)
        assertEquals(mapOf(written to Pin(written, false)), r.pins)
        assertEquals(listOf(written), registry.inspected)
        assertEquals("≈ 100 MB", r.size)
    }

    @Test fun inspectErrorsAreLinesOnTheImageLine() {
        for (code in listOf("no_arch", "not_found", "auth_required", "layer_unsupported", "network", "try_later")) {
            val r = check(vaultwarden, vwRegistry(errors = mapOf(vwRef to code)))
            assertFalse(r.ok)
            assertEquals(code, listOf(ComposeCore.Line(ComposeCore.LEVEL_REFUSE, "inspect_$code", 4, "vaultwarden")),
                r.lines.filter { it.code.startsWith("inspect_") })
            assertTrue(code, "inspect_$code" in ComposeCore.CODES)
            assertEquals(emptyMap<String, Pin>(), r.pins)
            // The digest resolved, then the image could not be read: no pin either.
            val late = check(vaultwarden, vwRegistry(errors = mapOf(vwPin to code)))
            assertEquals(listOf("inspect_$code"), late.lines.filter { it.level == ComposeCore.LEVEL_REFUSE }.map { it.code })
            assertEquals(emptyMap<String, Pin>(), late.pins)
            assertEquals(null, JSONObject(late.json().toString()).getJSONArray("services").getJSONObject(0).opt("pinned").takeIf { it != JSONObject.NULL })
        }
        // A reference Oci cannot read is the compose file's image_bad; a code Oci may add later reads as a network problem.
        assertEquals("image_bad", ComposeAppsCore.inspectCode("ref_bad"))
        assertEquals("inspect_network", ComposeAppsCore.inspectCode("something_new"))
        for (code in listOf("ref_bad", "something_new", "no_arch", "not_found", "auth_required", "layer_unsupported", "network", "try_later")) {
            assertTrue(code, ComposeAppsCore.inspectCode(code) in ComposeCore.CODES)
        }
    }

    private val stack = "services:\n  app:\n    image: ghcr.io/example/app:2\n    ports: ['8080:3000']\n  db:\n    image: postgres:16\n"
    private val appRef = "ghcr.io/example/app:2"
    private val appPin = "ghcr.io/example/app@sha256:" + hex('d')
    private val pg16 = "postgres@sha256:" + hex('e')
    private val pg17 = "postgres@sha256:" + hex('f')
    private fun stackRegistry() = Registry(
        mapOf(appRef to appPin, "postgres:16" to pg16, "postgres:17" to pg17),
        mapOf(appPin to info(listOf(3000), mb = 300), pg16 to info(listOf(5432), mb = 150), pg17 to info(listOf(5432), mb = 160)),
    )

    @Test fun aChangedImageIsPinnedAndTheOthersAreReadByDigestForTheTotal() {
        val first = check(stack, stackRegistry())
        assertTrue(first.lines.toString(), first.ok)
        assertEquals(mapOf(3000 to PortAssignment(8080, 8080), 5432 to PortAssignment(20000, null)), first.assigned)
        assertEquals("≈ 450 MB", first.size)
        val stored = first.app("custom-stack", "Stack", ComposeAppsCore.Texts(stack, emptyMap()), 3000)

        val registry = stackRegistry()
        val edited = stack.replace("postgres:16", "postgres:17")
        val r = check(edited, registry, stored = stored)
        assertEquals("only the new reference is resolved", listOf("postgres:17"), registry.resolved)
        assertEquals("the kept pin is read by its digest, never by its tag", setOf(appPin, pg17), registry.inspected.toSet())
        assertEquals(mapOf(appRef to stored.pins.getValue(appRef), "postgres:17" to Pin(pg17, true)), r.pins)
        assertEquals("≈ 460 MB", r.size)
        assertEquals(stored.ports, r.assigned)
        assertEquals(CustomAppsCore.EditAction.UPDATE,
            ComposeAppsCore.editAction(stored, r.app(stored.id, stored.name, ComposeAppsCore.Texts(edited, emptyMap()), 3000), installed = true))
        // The second service row knows both sizes; the report lists services in start order.
        val services = JSONObject(r.json().toString()).getJSONArray("services")
        assertEquals(listOf("app", "db"), (0 until services.length()).map { services.getJSONObject(it).getString("name") })
        assertEquals(listOf("≈ 300 MB", "≈ 160 MB"), (0 until services.length()).map { services.getJSONObject(it).getString("size") })
        // A kept pin is read for the total only: a digest the publisher pruned, or a busy registry,
        // is never a refusal. The pin and ports stay, and the total falls back to the stored size.
        for (code in listOf("not_found", "try_later", "network")) {
            val pruned = Registry(mapOf("postgres:17" to pg17), mapOf(pg17 to info(listOf(5432), mb = 160)), errors = mapOf(appPin to code))
            val p = check(edited, pruned, stored = stored)
            assertTrue("$code: ${p.lines}", p.ok)
            assertTrue(code, p.lines.none { it.code.startsWith("inspect_") })
            assertEquals(code, mapOf(appRef to stored.pins.getValue(appRef), "postgres:17" to Pin(pg17, true)), p.pins)
            assertEquals(code, stored.imagePorts.getValue(appRef), p.imagePorts.getValue(appRef))
            assertEquals(code, stored.ports, p.assigned)
            assertEquals(code, stored.size, p.size)
            val rows = JSONObject(p.json().toString()).getJSONArray("services")
            assertTrue(code, rows.getJSONObject(0).isNull("size"))
            assertEquals(code, "≈ 160 MB", rows.getJSONObject(1).getString("size"))
        }
        // Offline, only the new image that could not be read is a line; the stored pin stays.
        val offline = Registry(emptyMap(), emptyMap(), errors = mapOf("postgres:17" to "network", appPin to "network"))
        val o = check(edited, offline, stored = stored)
        assertEquals(listOf(6 to "db"), o.lines.filter { it.level == ComposeCore.LEVEL_REFUSE }.map { it.line to it.service })
        assertEquals("inspect_network", o.lines.single { it.level == ComposeCore.LEVEL_REFUSE }.code)
        assertEquals(mapOf(appRef to stored.pins.getValue(appRef)), o.pins)
    }

    @Test fun adaptedServicesAndPublishedPortsAreReported() {
        val pg = ComposeCore.Adaptation("postgres", listOf("docker.io/library/postgres"), true, emptyList(), emptyList(), false)
        val r = check(stack, stackRegistry(), adaptations = listOf(pg))
        val services = JSONObject(r.json().toString()).getJSONArray("services")
        assertEquals(listOf(false, true), (0 until services.length()).map { services.getJSONObject(it).getBoolean("adapted") })
        val ports = JSONObject(r.json().toString()).getJSONArray("ports")
        val internal = (0 until ports.length()).map(ports::getJSONObject).single { it.getInt("guest") == 5432 }
        assertEquals(20000, internal.getInt("real")); assertFalse(internal.getBoolean("published"))
        assertTrue(internal.getBoolean("loopback")); assertTrue(internal.isNull("wanted")); assertEquals("db", internal.getString("service"))
        assertEquals(listOf(3000), r.published)
        // The db_latest warning of a known database on latest comes with the report.
        val latest = check(stack.replace("postgres:16", "postgres"), Registry(mapOf(appRef to appPin, "postgres:latest" to pg16),
            mapOf(appPin to info(listOf(3000)), pg16 to info(listOf(5432)))), adaptations = listOf(pg))
        assertTrue(latest.lines.toString(), latest.lines.any { it.code == "db_latest" && it.service == "db" })
        assertEquals(Pin(pg16, true), latest.pins["postgres"])
        // The first published port is suggested; a stored UI port that is still published stays the suggestion.
        val two = stack + "    ports: ['5433:5432']\n"
        val both = check(two, stackRegistry())
        assertEquals(listOf(3000, 5432), both.published)
        assertEquals(3000, both.uiPort)
        val stored = both.app("custom-stack", "Stack", ComposeAppsCore.Texts(two, emptyMap()), uiPort = 5432)
        assertEquals(5432, check(two, stackRegistry(), stored = stored).uiPort)
        assertEquals(3000, check(stack, stackRegistry(), stored = stored).uiPort)
        val bare = check(stack.replace("    ports: ['8080:3000']\n", ""), stackRegistry())
        assertEquals(null, bare.uiPort)
        assertTrue(JSONObject(bare.json().toString()).isNull("uiPort"))
    }

    @Test fun warnsAboutInitEntrypointsAndBigImages() {
        val big = Registry(mapOf(vwRef to vwPin), mapOf(vwPin to info(listOf(80), mb = 1024, entrypoint = listOf("/init"))))
        val r = check(vaultwarden, big)
        assertTrue(r.ok)
        for (code in listOf("init_entrypoint", "big_image")) {
            assertEquals(code, listOf(ComposeCore.Line(ComposeCore.LEVEL_WARN, code, 4, "vaultwarden")), r.lines.filter { it.code == code })
            assertTrue(code in ComposeCore.CODES)
        }
        assertEquals("≈ 1.0 GB", r.size)
        // Just under a GiB, and an entrypoint the compose file replaces: no warnings.
        val small = Registry(mapOf(vwRef to vwPin), mapOf(vwPin to ImageInfo(listOf(80), emptyList(), emptyMap(), listOf("/init"), emptyList(), (1L shl 30) - 1)))
        val own = check(vaultwarden.replace("    restart:", "    entrypoint: [\"/start.sh\"]\n    restart:"), small)
        assertTrue(own.lines.none { it.code == "init_entrypoint" || it.code == "big_image" })
    }

    @Test fun everyCodeACheckSendsIsKnown() {
        val runs = listOf(
            check(vaultwarden, vwRegistry()), check(vaultwarden, vwRegistry(errors = mapOf(vwRef to "ref_bad"))),
            check(stack, stackRegistry(), taken = mapOf(8080 to "Other")),
            check("services:\n  web:\n    build: .\n", vwRegistry()),
        )
        for (r in runs) for (line in r.lines) assertTrue(line.code, line.code in ComposeCore.CODES)
        assertTrue(runs[2].lines.any { it.code == "port_replaced" && it.params["owner"] == "Other" })
        // A service without an image is not looked up.
        assertEquals(emptyMap<String, Pin>(), runs[3].pins)
    }

    @Test fun requestShape() {
        fun texts(body: JSONObject) = try { ComposeAppsCore.requestTexts(body); "" } catch (e: CustomAppsCore.Invalid) { e.code }
        fun body(compose: Any?, files: Any? = null) = JSONObject().put("compose", compose ?: JSONObject.NULL).also { if (files != null) it.put("files", files) }
        assertEquals("", texts(body(vaultwarden)))
        assertEquals("", texts(body("x".repeat(ComposeAppsCore.MAX_COMPOSE), JSONObject().put(".env", "x".repeat(ComposeAppsCore.MAX_FILE)))))
        assertEquals("too_big", texts(body("x".repeat(ComposeAppsCore.MAX_COMPOSE + 1))))
        assertEquals("too_big", texts(body("é".repeat(ComposeAppsCore.MAX_COMPOSE / 2 + 1))))
        assertEquals("too_big", texts(body(vaultwarden, JSONObject().put(".env", "x".repeat(ComposeAppsCore.MAX_FILE + 1)))))
        for (files in listOf(JSONArray(), "x", JSONObject().put(".env", 1), JSONObject().put("../x.env", ""),
            JSONObject().apply { for (i in 0..ComposeAppsCore.MAX_FILES) put("f$i.env", "") })) {
            assertEquals("$files", "files_bad", texts(body(vaultwarden, files)))
        }
        assertEquals("files_bad", texts(body(5)))
        assertEquals("files_bad", texts(body(null)))
        val t = ComposeAppsCore.requestTexts(body(vaultwarden, JSONObject().put(".env", "A=1\n").put("./app.env", "")))
        assertEquals(vaultwarden, t.compose)
        assertEquals(mapOf(".env" to "A=1\n", "./app.env" to ""), t.files)
        assertEquals(emptyMap<String, String>(), ComposeAppsCore.requestTexts(body(vaultwarden, JSONObject.NULL)).files)

        fun pins(body: JSONObject) = try { ComposeAppsCore.requestPins(body); "" } catch (e: CustomAppsCore.Invalid) { e.code }
        assertEquals(emptyMap<String, Pin>(), ComposeAppsCore.requestPins(JSONObject()))
        assertEquals(emptyMap<String, Pin>(), ComposeAppsCore.requestPins(JSONObject().put("pins", JSONObject.NULL)))
        val sent = JSONObject().put(vwRef, JSONObject().put("digest", vwPin).put("follow", true))
        assertEquals(mapOf(vwRef to Pin(vwPin, true)), ComposeAppsCore.requestPins(JSONObject().put("pins", sent)))
        for (bad in listOf(JSONArray(), JSONObject().put(vwRef, vwPin), JSONObject().put(vwRef, JSONObject().put("digest", vwRef).put("follow", true)))) {
            assertEquals("$bad", "pins_bad", pins(JSONObject().put("pins", bad)))
        }
    }
    // ---- following floating tags ----

    private val newServer = "ghcr.io/immich-app/immich-server@sha256:" + "b".repeat(64)

    @Test fun repinReplacesPinsAndImagePortsOnly() {
        val a = app()
        val pins = linkedMapOf(server to Pin(newServer, true), db to a.pins.getValue(db))
        val ports = linkedMapOf(server to listOf(2283, 9000), db to listOf(5432))
        val b = ComposeAppsCore.repin(a, pins, ports, "≈ 2.0 GB")
        assertEquals(pins, b.pins)
        assertEquals(ports, b.imagePorts)
        assertEquals("≈ 2.0 GB", b.size)
        assertEquals("the real ports are not touched", a.ports, b.ports)
        assertEquals(a.copy(pins = pins, imagePorts = ports, size = "≈ 2.0 GB"), b)
    }

    @Test fun refollowRepinsTheFollowedImageAndGivesOnlyNewGuestPortsARealPort() {
        val a = app()
        val inspected = ArrayList<String>()
        val b = ComposeAppsCore.refollow(a, mapOf(server to newServer), { ref ->
            inspected += ref
            info(listOf(2283, 8081, 9000), mb = 50)
        }, emptyMap(), { false })
        assertEquals(listOf(newServer), inspected)
        assertEquals(Pin(newServer, true), b.pins.getValue(server))
        assertEquals("a digest pin is left alone", a.pins.getValue(db), b.pins.getValue(db))
        assertEquals(listOf(2283, 8081, 9000), b.imagePorts.getValue(server))
        assertEquals(a.imagePorts.getValue(db), b.imagePorts.getValue(db))
        for ((guest, port) in a.ports) assertEquals("stored port of $guest stays", port, b.ports.getValue(guest))
        assertEquals(setOf(2283, 5432, 8081, 9000), b.ports.keys)
        assertEquals(PortAssignment(20002, null), b.ports.getValue(9000))
        assertEquals("the size is kept while another image was not read", a.size, b.size)
        assertEquals(a.copy(pins = b.pins, imagePorts = b.imagePorts, ports = b.ports), b)
    }

    @Test fun refollowIgnoresReferencesTheModuleDoesNotFollow() {
        val a = app()
        // A digest reference is never followed; a reference the module no longer has is stale.
        val b = ComposeAppsCore.refollow(a, mapOf(db to newServer, "other/image:1" to newServer), { error("no read") }, emptyMap(), { false })
        assertEquals(a, b)
    }

    @Test fun refollowRefusedPortFailsWithAnEnglishMessage() {
        val e = try {
            ComposeAppsCore.refollow(app(), mapOf(server to newServer), { info(listOf(2283, 8081, 9000)) }, emptyMap(), { true })
            null
        } catch (e: java.io.IOException) { e }
        assertEquals("No free port for port 9000 of Immich; free a port and update again", e?.message)
    }

    @Test fun refollowKeepsInspectErrors() {
        val code = try {
            ComposeAppsCore.refollow(app(), mapOf(server to newServer), { throw Oci.InspectError("try_later", "busy") }, emptyMap(), { false })
            ""
        } catch (e: Oci.InspectError) { e.code }
        assertEquals("try_later", code)
    }

    @Test fun refollowRecomputesTheSizeWhenEveryImageWasRead() {
        val a = app().let { it.copy(pins = it.pins.mapValues { (_, p) -> p.copy(follow = true) }) }
        val b = ComposeAppsCore.refollow(a, mapOf(server to newServer, db to "ghcr.io/immich-app/postgres@sha256:" + "3".repeat(64)),
            { info(listOf(1), mb = 100) }, emptyMap(), { false })
        assertEquals("≈ 200 MB", b.size)
    }
}
