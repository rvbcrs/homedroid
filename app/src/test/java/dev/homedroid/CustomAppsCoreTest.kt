package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
        val taken = mapOf(3000 to "AdGuard Home", 5432 to "a built-in module")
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
}
