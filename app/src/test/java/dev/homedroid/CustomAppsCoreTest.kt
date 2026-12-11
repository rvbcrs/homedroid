package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class CustomAppsCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun def(vararg pairs: Pair<String, Any?>) = JSONObject(mapOf(
        "id" to "custom-kuma", "name" to "Uptime Kuma", "image" to "louislam/uptime-kuma:1.23.16",
        "port" to 3001, "web" to true, "volumes" to JSONArray(listOf("/app/data")),
        "env" to JSONObject(), "command" to JSONArray(), "size" to "≈ 180 MB") + pairs)

    private fun code(block: () -> Unit) = try { block(); "" } catch (e: CustomAppsCore.Invalid) { e.code }

    @Test fun refAcceptsPinnedTagsAndDigests() {
        listOf("louislam/uptime-kuma:1.23.16", "ghcr.io/org/app:v2", "localhost:5000/a/b:1",
            "nginx@sha256:" + "a".repeat(64)).forEach { assertEquals(it, "", code { CustomAppsCore.checkRef(it) }) }
    }
    @Test fun refRefusesFloatingAndMalformed() {
        assertEquals("ref_floating", code { CustomAppsCore.checkRef("nginx") })
        assertEquals("ref_floating", code { CustomAppsCore.checkRef("ghcr.io/org/app:latest") })
        assertEquals("ref_floating", code { CustomAppsCore.checkRef("localhost:5000/app") })
        listOf("", "a b:1", "nginx:", "nginx@sha256:abc", "x".repeat(256) + ":1").forEach {
            assertEquals(it, "ref_bad", code { CustomAppsCore.checkRef(it) })
        }
    }
    @Test fun roundTripsAValidDefinition() {
        val a = CustomAppsCore.fromJson(def())
        assertEquals(listOf("/app/data"), a.volumes); assertEquals(3001, a.port); assertTrue(a.web)
        assertEquals(a.image, CustomAppsCore.fromJson(CustomAppsCore.toJson(a)).image)
    }
    @Test fun portIsOptionalAndTurnsWebOff() {
        val a = CustomAppsCore.fromJson(def("port" to JSONObject.NULL, "web" to true))
        assertNull(a.port); assertFalse(a.web)
    }
    @Test fun refusesBadFields() {
        assertEquals("id_bad", code { CustomAppsCore.fromJson(def("id" to "custom-a-b")) })
        assertEquals("id_bad", code { CustomAppsCore.fromJson(def("id" to "immich")) })
        assertEquals("name_bad", code { CustomAppsCore.fromJson(def("name" to "  ")) })
        assertEquals("name_bad", code { CustomAppsCore.fromJson(def("name" to "x".repeat(41))) })
        assertEquals("port_low", code { CustomAppsCore.fromJson(def("port" to 80)) })
        assertEquals("port_bad", code { CustomAppsCore.fromJson(def("port" to 70000)) })
        assertEquals("env_bad", code { CustomAppsCore.fromJson(def("env" to JSONObject(mapOf("A=B" to "1")))) })
        assertEquals("env_bad", code { CustomAppsCore.fromJson(def("env" to JSONObject(mapOf("A" to "a\u0000b")))) })
        assertEquals("command_bad", code { CustomAppsCore.fromJson(def("command" to JSONArray(listOf("")))) })
    }
    @Test fun refusesVolumePathTricks() {
        listOf("/", "relative", "/a/../b", "/a//b", "/a/", "/a/./b").forEach {
            assertEquals(it, "volume_bad", code { CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf(it)))) })
        }
        assertEquals("volume_bad", code { CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf("/app/data", "/app-data")))) })
        assertEquals("volume_bad", code { CustomAppsCore.fromJson(def("volumes" to JSONArray((1..17).map { "/v$it" }))) })
    }
    @Test fun derivesNamesAndIds() {
        assertEquals("app-data", CustomAppsCore.volumeName("/app/data"))
        assertEquals("custom-uptimekuma", CustomAppsCore.idFor("Uptime Kuma", emptySet()))
        assertEquals("custom-uptimekuma2", CustomAppsCore.idFor("Uptime Kuma", setOf("custom-uptimekuma")))
        assertEquals("custom-app", CustomAppsCore.idFor("!!!", emptySet()))
        assertTrue(CustomAppsCore.idFor("x".repeat(60), emptySet()).length <= 39)
    }
    @Test fun splitsCommandLines() {
        assertEquals(listOf("node", "server.js", "--name", "a b"), CustomAppsCore.splitCommand("""node server.js --name "a b""""))
        assertEquals(listOf("sh", "-c", "echo 'x'"), CustomAppsCore.splitCommand("""sh -c "echo 'x'""""))
        assertEquals(emptyList<String>(), CustomAppsCore.splitCommand("  "))
        assertEquals("command_bad", code { CustomAppsCore.splitCommand("""sh -c "oops""") })
    }
    @Test fun portConflictNamesTheOwner() {
        val taken = mapOf(3000 to "AdGuard Home", 5432 to "builtin")
        assertEquals("AdGuard Home", CustomAppsCore.portConflict(3000, taken))
        assertNull(CustomAppsCore.portConflict(3001, taken))
    }
    @Test fun saveThenLoadAndSurviveBrokenFiles() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        assertEquals(0, CustomAppsCore.load(f).size)
        CustomAppsCore.save(f, listOf(CustomAppsCore.fromJson(def())))
        assertEquals("custom-kuma", CustomAppsCore.load(f).single().id)
        assertFalse(File(tmp.root, CustomAppsCore.FILE + ".tmp").exists())
        val logged = ArrayList<String>()
        f.writeText(JSONArray(listOf(def(), def("id" to "custom-bad", "port" to 70000), def())).toString())
        assertEquals(1, CustomAppsCore.load(f, logged::add).size)   // one invalid, one duplicate id
        assertEquals(2, logged.size)
        for (broken in listOf("{not json", "{}", "[1,2]", "")) { f.writeText(broken); assertEquals(broken, 0, CustomAppsCore.load(f).size) }
    }

    @Test fun saveKeepsEntriesThatDoNotParseAfterTheValidOnes() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        // From a newer Homedroid, a downgrade or a hand edit: load skips them, save must not drop them.
        val future = def("id" to "custom-future", "name" to "Future", "port" to 70000, "db" to JSONObject(mapOf("kind" to "postgres")))
        val noId = JSONObject(mapOf("name" to "No id"))
        f.writeText(JSONArray().put(future).put(def()).put("not an object").put(JSONObject.NULL).put(noId).put(5).toString())
        assertEquals(listOf("custom-kuma"), CustomAppsCore.load(f).map { it.id })
        CustomAppsCore.save(f, listOf(CustomAppsCore.fromJson(def("name" to "Kuma"))))
        val written = JSONArray(f.readText())
        assertEquals(6, written.length())
        assertEquals("Kuma", written.getJSONObject(0).getString("name"))
        val kept = written.getJSONObject(1)
        assertEquals(future.keys().asSequence().toSet(), kept.keys().asSequence().toSet())
        assertEquals(70000, kept.getInt("port")); assertEquals("postgres", kept.getJSONObject("db").getString("kind"))
        assertEquals("not an object", written.get(2)); assertEquals(JSONObject.NULL, written.get(3))
        assertEquals("No id", written.getJSONObject(4).getString("name")); assertEquals(5, written.get(5))
        assertEquals(listOf("custom-kuma"), CustomAppsCore.load(f).map { it.id })
        // A delete writes the rest and still keeps them.
        CustomAppsCore.save(f, emptyList())
        assertEquals(5, JSONArray(f.readText()).length())
        assertFalse(File(tmp.root, CustomAppsCore.FILE + CustomAppsCore.BROKEN_SUFFIX).exists())
    }
    @Test fun aWrittenIdReplacesAKeptEntryWithTheSameId() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        f.writeText(JSONArray().put(def("port" to 70000)).put(def("id" to "custom-other", "port" to 80000)).toString())
        assertEquals(0, CustomAppsCore.load(f).size)
        CustomAppsCore.save(f, listOf(CustomAppsCore.fromJson(def())))
        val written = JSONArray(f.readText())
        assertEquals(2, written.length())
        assertEquals(3001, written.getJSONObject(0).getInt("port"))
        assertEquals("custom-other", written.getJSONObject(1).getString("id"))
        assertEquals(listOf("custom-kuma"), CustomAppsCore.load(f).map { it.id })
    }
    @Test fun idsOfKeptEntriesAreTakenForNewModules() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        assertEquals(emptySet<String>(), CustomAppsCore.preservedIds(f))
        f.writeText(JSONArray().put(def("id" to "custom-uptimekuma", "port" to 70000)).put(def())
            .put(def("id" to 7, "port" to 70000)).put("x").toString())
        // Only entries that do not parse: valid ones are in the loaded list already.
        val kept = CustomAppsCore.preservedIds(f)
        assertEquals(setOf("custom-uptimekuma"), kept)
        assertEquals("custom-uptimekuma2", CustomAppsCore.idFor("Uptime Kuma", kept))
        f.writeText("{not json")
        assertEquals(emptySet<String>(), CustomAppsCore.preservedIds(f))
    }
    @Test fun aFileThatIsNotAnArrayIsMovedAsideBeforeTheFirstWrite() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        val broken = File(tmp.root, CustomAppsCore.FILE + CustomAppsCore.BROKEN_SUFFIX)
        assertEquals("custom-apps.json.broken", broken.name)
        broken.writeText("an older broken file")
        for (text in listOf("{not json", "{}")) {
            f.writeText(text)
            val logged = ArrayList<String>()
            CustomAppsCore.save(f, listOf(CustomAppsCore.fromJson(def())), logged::add)
            assertEquals(text, broken.readText())
            assertEquals(listOf("custom-kuma"), CustomAppsCore.load(f).map { it.id })
            assertEquals(1, logged.size)
        }
        // A readable file is rewritten in place; the .broken copy stays as it was.
        CustomAppsCore.save(f, emptyList())
        assertEquals("{}", broken.readText())
        assertEquals("[]", f.readText())
    }
    @Test fun aFileThatCannotBeReadIsNeitherMovedAsideNorRewritten() {
        val f = File(tmp.root, CustomAppsCore.FILE)
        val broken = File(tmp.root, CustomAppsCore.FILE + CustomAppsCore.BROKEN_SUFFIX)
        CustomAppsCore.save(f, listOf(CustomAppsCore.fromJson(def())))
        val text = f.readText()
        assertTrue(f.setReadable(false))
        try {
            Assume.assumeFalse("the file is still readable (running as root?)", f.canRead())
            // A read error is not a parse error: the save fails and leaves the file alone.
            assertThrows(IOException::class.java) { CustomAppsCore.save(f, emptyList()) }
            assertThrows(IOException::class.java) { CustomAppsCore.preservedIds(f) }
            assertFalse(broken.exists())
            // Loading still skips the file without throwing, as before.
            val logged = ArrayList<String>()
            assertEquals(0, CustomAppsCore.load(f, logged::add).size)
            assertTrue(logged.toString(), logged.single().contains("unreadable"))
        } finally {
            f.setReadable(true)
        }
        assertEquals(text, f.readText())
        assertEquals(listOf("custom-kuma"), CustomAppsCore.load(f).map { it.id })
    }

    @Test fun refRefusesOddPathsAndTagPlusDigest() {
        listOf("a/../b:1", "a/./b:1", "a//b:1", "/a:1", "a/b:c/d:1", "a/b/:1",
            "nginx:1@sha256:" + "a".repeat(64)).forEach {
            assertEquals(it, "ref_bad", code { CustomAppsCore.checkRef(it) })
        }
    }
    @Test fun refusesColonAndNonAsciiVolumes() {
        assertEquals("volume_bad", code { CustomAppsCore.volumeName("/\u00e9") })
        assertEquals("volume_bad", code { CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf("/\u00e9")))) })
        assertEquals("volume_bad", code { CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf("/a:/etc")))) })
    }
    @Test fun capsTheSizeLabel() {
        assertEquals("", CustomAppsCore.fromJson(def().apply { remove("size") }).size)
        assertEquals("x".repeat(32), CustomAppsCore.fromJson(def("size" to "x".repeat(32))).size)
        assertEquals("size_bad", code { CustomAppsCore.fromJson(def("size" to "x".repeat(33))) })
    }
    @Test fun splitCommandEscapes() {
        assertEquals("command_bad", code { CustomAppsCore.splitCommand("echo a\\") })
        assertEquals(listOf("echo", "a\"b"), CustomAppsCore.splitCommand("""echo "a\"b""""))
    }
    @Test fun numberedIdsStayWithinTheLimit() {
        val taken = CustomAppsCore.idFor("x".repeat(60), emptySet())
        assertEquals(39, taken.length)
        val next = CustomAppsCore.idFor("x".repeat(60), setOf(taken))
        assertEquals(39, next.length); assertTrue(next.endsWith("2")); assertTrue(next != taken)
    }

    @Test fun derivesAnAppDefThroughTheRealParser() {
        val app = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(CustomAppsCore.fromJson(def()))).toString()).single()
        assertEquals("custom-kuma", app.id); assertTrue(app.custom); assertEquals("files", app.filesDir)
        assertEquals(3001, app.port); assertTrue(app.openable); assertEquals("oci", app.update.kind)
        assertEquals(mapOf("server" to "louislam/uptime-kuma:1.23.16"), app.images)
        val svc = app.services.single()
        assertEquals(listOf("@data/files/app-data" to "/app/data"), svc.binds)
        assertNull(svc.run); assertFalse(svc.lowPorts)
        assertEquals(listOf("custom-kuma-server"), app.serviceNames)
    }
    @Test fun everyBindStaysUnderTheModuleFilesFolder() {
        val a = CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf("/config", "/var/lib/app", "/data.d"))))
        val binds = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(a)).toString()).single().services.single().binds
        assertEquals(3, binds.size)
        assertTrue(binds.all { Regex("@data/files/[a-z0-9-]+").matches(it.first) })
    }
    @Test fun portlessModuleIsNotOpenableAndCommandReplacesRun() {
        val a = CustomAppsCore.fromJson(def("port" to JSONObject.NULL, "command" to JSONArray(listOf("node", "bot.js"))))
        val app = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(a)).toString()).single()
        assertEquals(0, app.port); assertFalse(app.openable)
        assertEquals(listOf("node", "bot.js"), app.services.single().run)
    }
    @Test fun lowPortsFollowsTheDeclaredPortAndEnvIsPassedThrough() {
        val low = CustomApp("custom-web", "Web", "a/b:1", 80, true, emptyList(), mapOf("A" to "1"), emptyList(), "")
        val svc = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(low)).toString()).single().services.single()
        assertTrue(svc.lowPorts); assertEquals(mapOf("A" to "1"), svc.env)
        val none = CustomAppsCore.fromJson(def("port" to JSONObject.NULL))
        assertFalse(Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(none)).toString()).single().services.single().lowPorts)
    }
    @Test fun warningsFollowWhatTheImageDeclares() {
        fun w(ports: List<Int>, volumes: List<String>, ep: List<String>) = CustomAppsCore.warnings(ports, volumes, ep)
        assertEquals(emptyList<String>(), w(listOf(3001), listOf("/data"), listOf("node")))
        assertEquals(listOf("no_port", "no_volumes"), w(emptyList(), emptyList(), emptyList()))
        assertEquals(listOf("many_ports", "low_port", "init_entrypoint"), w(listOf(80, 443), listOf("/config"), listOf("/init")))
    }
    @Test fun suggestsAReadableName() {
        assertEquals("Uptime Kuma", CustomAppsCore.suggestName("ghcr.io/louislam/uptime-kuma:1.23.16"))
        assertEquals("Nginx", CustomAppsCore.suggestName("nginx@sha256:" + "a".repeat(64)))
        assertEquals("My App", CustomAppsCore.suggestName("localhost:5000/team/my_app:2"))
    }
    @Test fun takenPortsListsEveryOwnerExceptTheModuleBeingEdited() {
        val kuma = CustomAppsCore.fromJson(def())
        val taken = CustomAppsCore.takenPorts(
            builtin = mapOf(3000 to "AdGuard Home"), deploys = mapOf(4000 to "blog"),
            reserved = setOf(8800), custom = listOf(kuma), exceptId = null)
        assertEquals("AdGuard Home", taken[3000]); assertEquals("blog", taken[4000])
        assertEquals("homedroid", taken[8800]); assertEquals("builtin", taken[5432])
        assertEquals("Uptime Kuma", taken[3001])
        assertNull(CustomAppsCore.takenPorts(emptyMap(), emptyMap(), emptySet(), listOf(kuma), exceptId = "custom-kuma")[3001])
    }
    @Test fun joinCommandRoundTrips() {
        for (args in listOf(listOf("node", "server.js"), listOf("sh", "-c", "echo \"a b\" 'c'"), listOf("a\\b", ""), emptyList())) {
            if (args.none { it.isEmpty() }) assertEquals(args, CustomAppsCore.splitCommand(CustomAppsCore.joinCommand(args)))
        }
    }
    @Test fun joinCommandQuotesOnlyWhatNeedsIt() {
        assertEquals("node server.js", CustomAppsCore.joinCommand(listOf("node", "server.js")))
        assertEquals("sh -c \"echo \\\"a b\\\"\"", CustomAppsCore.joinCommand(listOf("sh", "-c", "echo \"a b\"")))
        assertEquals("", CustomAppsCore.joinCommand(emptyList()))
        val odd = listOf("a\\b", "it's", "tab\there", "", "\\")
        assertEquals(odd, CustomAppsCore.splitCommand(CustomAppsCore.joinCommand(odd)))
    }
    @Test fun takenPortsKeepsTheMostSpecificOwner() {
        val taken = CustomAppsCore.takenPorts(
            builtin = mapOf(2283 to "Immich"), deploys = mapOf(9000 to "blog"),
            reserved = setOf(2283, 5432, 8022), custom = emptyList(), exceptId = null)
        assertEquals("Immich", taken[2283]); assertEquals("builtin", taken[5432])
        assertEquals("homedroid", taken[8022]); assertEquals("blog", taken[9000])
        val other = CustomApp("custom-other", "Other", "a/b:1", null, false, emptyList(), emptyMap(), emptyList(), "")
        assertFalse("Other" in CustomAppsCore.takenPorts(emptyMap(), emptyMap(), emptySet(), listOf(other), null).values)
    }
    @Test fun takenPortsIncludesCompose() {
        val photos = ComposeApp("custom-photos", "Photos", "services: {}", emptyMap(), emptyMap(), emptyMap(),
            mapOf(8080 to PortAssignment(12283, 2283), 5432 to PortAssignment(20000, null), 3000 to PortAssignment(21000, null)),
            uiPort = 8080, size = "")
        val kuma = CustomAppsCore.fromJson(def())
        val taken = CustomAppsCore.takenPorts(
            builtin = mapOf(2283 to "Immich"), deploys = emptyMap(), reserved = setOf(8800),
            custom = listOf(kuma), exceptId = null, compose = listOf(photos))
        // Every real port, internal ones too, owned by the module's name; guest ports are not taken.
        assertEquals("Photos", taken[12283]); assertEquals("Photos", taken[20000]); assertEquals("Photos", taken[21000])
        assertEquals("Immich", taken[2283]); assertEquals("builtin", taken[5432]); assertNull(taken[8080])
        assertEquals("Uptime Kuma", taken[3001])
        // The module being edited is left out, whichever kind it is.
        val editing = CustomAppsCore.takenPorts(mapOf(2283 to "Immich"), emptyMap(), emptySet(), listOf(kuma), "custom-photos", listOf(photos))
        for (port in listOf(12283, 20000, 21000)) assertNull("$port", editing[port])
        assertEquals("Uptime Kuma", editing[3001])
        assertEquals("Photos", CustomAppsCore.takenPorts(emptyMap(), emptyMap(), emptySet(), listOf(kuma), "custom-kuma", listOf(photos))[20000])
        // A compose module's port that is also a built-in internal port keeps the module's name.
        val onBuiltin = photos.copy(ports = mapOf(6379 to PortAssignment(6379, 6379)))
        assertEquals("Photos", CustomAppsCore.takenPorts(emptyMap(), emptyMap(), emptySet(), emptyList(), null, listOf(onBuiltin))[6379])
    }
    @Test fun theModuleLimitCountsBothKinds() {
        assertFalse(CustomAppsCore.limitReached(images = 0, compose = 0))
        assertFalse(CustomAppsCore.limitReached(images = CustomAppsCore.MAX_APPS - 1, compose = 0))
        assertFalse(CustomAppsCore.limitReached(images = 0, compose = CustomAppsCore.MAX_APPS - 1))
        assertFalse(CustomAppsCore.limitReached(images = 16, compose = 15))
        assertTrue(CustomAppsCore.limitReached(images = 16, compose = 16))
        assertTrue(CustomAppsCore.limitReached(images = CustomAppsCore.MAX_APPS, compose = 0))
        assertTrue(CustomAppsCore.limitReached(images = 0, compose = CustomAppsCore.MAX_APPS))
        assertTrue(CustomAppsCore.limitReached(images = 20, compose = 20))
    }
    @Test fun theOwnerCodesAreWhatTheDashboardTranslates() {
        assertEquals("builtin", CustomAppsCore.OWNER_BUILTIN)
        assertEquals("homedroid", CustomAppsCore.OWNER_HOMEDROID)
        assertEquals("phone", CustomAppsCore.OWNER_PHONE)
    }
    @Test fun portTakenTextNamesTheOwnerInEnglish() {
        val hint = " Many apps can listen on another port when you set an environment variable."
        assertEquals("Port 3001 is already used by Uptime Kuma.$hint", CustomAppsCore.portTakenText(3001, "Uptime Kuma"))
        assertEquals("Port 5432 is already used by a built-in module.$hint", CustomAppsCore.portTakenText(5432, "builtin"))
        assertEquals("Port 8800 is already used by Homedroid.$hint", CustomAppsCore.portTakenText(8800, "homedroid"))
        assertEquals("Port 9000 is already used by another app on this phone.$hint", CustomAppsCore.portTakenText(9000, "phone"))
    }
    @Test fun requestBodiesTreatNullAsEmptyAndSplitTheCommandLine() {
        val nulls = CustomAppsCore.fromRequest(def("id" to "custom-ignored", "volumes" to JSONObject.NULL,
            "env" to JSONObject.NULL, "command" to JSONObject.NULL), "custom-kuma")
        assertEquals("custom-kuma", nulls.id)
        assertEquals(emptyList<String>(), nulls.volumes); assertEquals(emptyMap<String, String>(), nulls.env)
        assertEquals(emptyList<String>(), nulls.command)
        val line = CustomAppsCore.fromRequest(def("command" to JSONObject.NULL, "commandLine" to "node \"my app.js\""), "custom-kuma")
        assertEquals(listOf("node", "my app.js"), line.command)
        val both = CustomAppsCore.fromRequest(def("command" to JSONArray(listOf("a")), "commandLine" to "b c"), "custom-kuma")
        assertEquals(listOf("a"), both.command)
        val body = def("commandLine" to "x").apply { remove("command") }
        assertEquals(listOf("x"), CustomAppsCore.fromRequest(body, "custom-kuma").command)
        assertFalse(body.has("command"))
        assertEquals("command_bad", code { CustomAppsCore.fromRequest(def("commandLine" to 5).apply { remove("command") }, "custom-kuma") })
        assertEquals("command_bad", code { CustomAppsCore.fromRequest(def("commandLine" to "a \"b").apply { remove("command") }, "custom-kuma") })
        assertEquals("volume_bad", code { CustomAppsCore.fromRequest(def("volumes" to "/data"), "custom-kuma") })
    }
    private fun kuma(image: String = "louislam/uptime-kuma:1.23.16", port: Int? = 3001, name: String = "Uptime Kuma") =
        CustomApp("custom-kuma", name, image, port, port != null, listOf("/app/data"), emptyMap(), emptyList(), "≈ 180 MB")

    @Test fun anEditProbesOnlyANewPortTheModuleIsNotRunningOn() {
        fun plan(old: CustomApp, new: CustomApp, running: Boolean) = CustomAppsCore.editPlan(old, new, installed = true, running = running)
        val old = kuma()
        // An unchanged port is checked against the list but never probed: the module's own process may hold it.
        for (running in listOf(true, false)) {
            val same = plan(old, kuma(name = "Kuma"), running)
            assertTrue(same.checkPort); assertFalse(same.probe)
        }
        // A new port is also probed, unless the module is running.
        assertTrue(plan(old, kuma(port = 3002), running = false).let { it.checkPort && it.probe })
        assertFalse(plan(old, kuma(port = 3002), running = true).probe)
        assertTrue(plan(kuma(port = null), kuma(), running = false).probe)
        // Without a port there is nothing to check or probe.
        for (running in listOf(true, false)) {
            val none = plan(old, kuma(port = null), running)
            assertFalse(none.checkPort); assertFalse(none.probe)
        }
    }
    @Test fun anEditUpdatesAnInstalledModuleWhoseImageChangedAndReconcilesOtherwise() {
        val old = kuma(); val newer = kuma(image = "louislam/uptime-kuma:1.23.17")
        assertEquals(CustomAppsCore.EditPlan(checkPort = true, probe = false, inspect = true, action = CustomAppsCore.EditAction.UPDATE),
            CustomAppsCore.editPlan(old, newer, installed = true, running = true))
        // Not installed: the new image is read for its size, and the next install pulls it.
        assertEquals(CustomAppsCore.EditPlan(checkPort = true, probe = false, inspect = true, action = CustomAppsCore.EditAction.NONE),
            CustomAppsCore.editPlan(old, newer, installed = false, running = false))
        // The same image: reconcile restarts the module only when its Spec changed, and re-syncs domains.
        for (installed in listOf(true, false)) {
            assertEquals(CustomAppsCore.EditPlan(checkPort = true, probe = false, inspect = false, action = CustomAppsCore.EditAction.RECONCILE),
                CustomAppsCore.editPlan(old, kuma(name = "Kuma"), installed = installed, running = false))
        }
    }
    @Test fun inspectErrorsMapToHttpStatuses() {
        for (code in listOf("ref_bad", "ref_floating")) assertEquals(code, 400, CustomAppsCore.inspectStatus(code))
        for (code in listOf("no_arch", "not_found", "auth_required", "layer_unsupported")) assertEquals(code, 422, CustomAppsCore.inspectStatus(code))
        for (code in listOf("network", "try_later")) assertEquals(code, 502, CustomAppsCore.inspectStatus(code))
        assertEquals(422, CustomAppsCore.inspectStatus("something_new"))
    }
    @Test fun fileRootIdFitsTheMcpPattern() {
        assertEquals("customkuma", CustomAppsCore.fileRootId("custom-kuma"))
        val longest = CustomAppsCore.fileRootId("custom-" + "a".repeat(32))
        assertTrue(Regex("^[a-z0-9]{1,40}$").matches(longest))
    }
    @Test fun filesFolderHoldsEveryVolumeAndNothingElse() {
        val a = CustomAppsCore.fromJson(def("volumes" to JSONArray(listOf("/config", "/data"))))
        val app = Apps.parse(JSONArray().put(CustomAppsCore.toAppDefJson(a)).toString()).single()
        assertEquals(CustomAppsCore.FILES_DIR, app.filesDir)
        assertTrue(app.services.single().binds.all { it.first.startsWith("@data/${app.filesDir}/") })
    }

    @Test fun pickedPortRefusesTheInternalComposeRange() {
        assertEquals("", code { CustomAppsCore.checkPickedPort(19999) })
        assertEquals("port_internal", code { CustomAppsCore.checkPickedPort(20000) })
        assertEquals("port_internal", code { CustomAppsCore.checkPickedPort(20999) })
        assertEquals("", code { CustomAppsCore.checkPickedPort(21000) })
        assertEquals("", code { CustomAppsCore.checkPickedPort(null) })
        // An edit that keeps the module's port is not refused; one that moves into the range is.
        assertEquals("", code { CustomAppsCore.checkPickedPort(20500, current = 20500) })
        assertEquals("port_internal", code { CustomAppsCore.checkPickedPort(20500, current = 3001) })
        assertEquals("port_internal", code { CustomAppsCore.checkPickedPort(20501, current = 20500) })
        // Stored entries still load: the check is for a picked port only, not for custom-apps.json.
        assertEquals(20500, CustomAppsCore.fromJson(def("port" to 20500)).port)
    }
}
