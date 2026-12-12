package dev.homedroid

import org.junit.Assert.*
import org.json.JSONArray
import org.junit.Test
import java.io.File

class AppsTest {
    @get:org.junit.Rule val tmp = org.junit.rules.TemporaryFolder()

    @Test fun parsesRealCatalogWithValidUpdateSpecs() {
        val file = listOf(File("src/main/assets/apps.json"), File("app/src/main/assets/apps.json")).first(File::isFile)
        val catalog = Apps.parse(file.readText())
        assertEquals(21, catalog.size)

        val byId = catalog.associateBy { it.id }
        assertEquals("apk", byId.getValue("jellyfin").update.kind)
        assertEquals(listOf("jellyfin", "jellyfin-web", "jellyfin-ffmpeg", "fontconfig", "font-dejavu", "harfbuzz"), byId.getValue("jellyfin").update.packages)
        assertEquals("apk", byId.getValue("qbittorrent").update.kind)
        assertEquals("apk", byId.getValue("adguard").update.kind)

        val aria2 = byId.getValue("aria2")
        assertEquals(6800, aria2.port)
        assertFalse(aria2.openable)
        assertEquals("apk", aria2.update.kind)
        assertEquals(listOf("aria2"), aria2.update.packages)

        val mosquitto = byId.getValue("mosquitto")
        assertEquals(18830, mosquitto.port)
        assertFalse(mosquitto.openable)
        assertEquals("apk", mosquitto.update.kind)
        assertEquals(listOf("mosquitto", "mosquitto-clients"), mosquitto.update.packages)
        assertEquals("homedroid", mosquitto.connection?.username)

        val minecraft = byId.getValue("minecraft")
        assertEquals(25565, minecraft.port)
        assertFalse(minecraft.openable)
        assertEquals(setOf("arm64", "amd64"), minecraft.arches.toSet())
        assertEquals("/srv/minecraft", minecraft.storagePath)
        assertEquals("manual", minecraft.update.kind)
        assertNotNull(minecraft.noticePattern!!.find("Review https://aka.ms/MinecraftEULA and set eula=true in the Minecraft folder."))

        val syncthing = byId.getValue("syncthing")
        assertEquals("apk", syncthing.update.kind)
        assertEquals(listOf("syncthing"), syncthing.update.packages)
        assertEquals("/sync", syncthing.storagePath)
        assertNull(syncthing.storageShared)
        assertEquals("s3cret", syncthing.noticePattern!!.find("Syncthing login: admin / s3cret")!!.groupValues[1])

        for (id in listOf("prowlarr", "radarr", "sonarr")) {
            val u = byId.getValue(id).update
            assertEquals("homedroid", byId.getValue(id).connection?.username)
            assertEquals("stamp", u.kind)
            assertEquals("media-stack", u.source)
            assertTrue(u.file!!.startsWith("/opt/"))
        }

        val stalwart = byId.getValue("stalwart").update
        assertEquals("stamp", stalwart.kind)
        assertEquals("/usr/local/share/stalwart.version", stalwart.file)
        assertFalse(stalwart.target.isNullOrEmpty())

        val filex = byId.getValue("filex")
        assertEquals("stamp", filex.update.kind)
        assertEquals("/usr/local/share/filex.version", filex.update.file)
        assertEquals(listOf("arm64", "amd64"), filex.arches)
        assertEquals("/srv/filex", filex.storagePath)
        assertEquals(listOf("/var/lib/filex"), filex.data)
        assertEquals("/var/lib/filex", filex.env["FILEX_DATA_DIR"])
        assertEquals("/srv/filex", filex.env["FILEX_DEFAULT_STORAGE_PATH"])
        assertEquals("admin", filex.connection?.username)
        assertNull(filex.noticePattern)

        assertEquals("oci", byId.getValue("seerr").update.kind)
        val immich = byId.getValue("immich")
        assertEquals("oci", immich.update.kind)
        val valkey = immich.services.single { it.name == "valkey" }
        assertEquals(listOf("/bin/sh", "-ec"), valkey.run!!.take(2))
        val valkeyScript = valkey.run[2]
        assertTrue(valkeyScript.contains("mkdir -p /var/lib/valkey"))
        assertTrue(valkeyScript.contains("valkey-server --check-system"))
        assertTrue(valkeyScript.contains("grep -Eq '^\\[madvise-free-fork-bug\\]\\.\\.\\.(WARNING:|skipped)$'"))
        assertTrue(valkeyScript.contains("requirepass %s"))
        assertEquals("{{secret}}", valkey.env["VALKEY_PASSWORD"])
        assertTrue(valkeyScript.contains("exec valkey-server /var/lib/valkey/valkey.conf --bind 127.0.0.1 --port 6379 --dir /var/lib/valkey --save '' --appendonly no --shutdown-on-sigterm save --ignore-warnings ARM64-COW-BUG"))
        assertTrue(valkeyScript.contains("exec valkey-server /var/lib/valkey/valkey.conf --bind 127.0.0.1 --port 6379 --dir /var/lib/valkey --save '60 1'"))

        val abs = byId.getValue("audiobookshelf")
        assertEquals("oci", abs.update.kind)
        assertTrue(abs.openable)
        assertEquals(listOf("arm64", "amd64"), abs.arches)
        assertEquals("/media", abs.storagePath)
        assertNull(abs.storageShared)
        assertEquals("audiobookshelf", abs.authSetup?.kind)
        assertEquals("config", abs.authSetup?.dataDir)
        assertEquals("msg", abs.noticePattern!!.find("Homedroid audiobookshelf: msg")!!.groupValues[1])
        assertEquals("$1", abs.noticeText)
        val server = abs.services.single()
        assertEquals(abs.port.toString(), server.env["PORT"])
        assertTrue(abs.images.containsKey(server.image))
        assertTrue(server.run!!.any { "audiobookshelf-bootstrap.cjs" in it })
        assertEquals(
            mapOf(
                "@data/config" to "/config",
                "@data/metadata" to "/metadata",
                "@storage" to "/media",
                "@helpers" to "/usr/local/lib/homedroid",
            ),
            server.binds.toMap(),
        )

        // No armv7 wheels for Alpine's Python 3.14 on HA's wheel index: every dependency would build from source (#177).
        assertEquals(listOf("arm64", "amd64"), byId.getValue("homeassistant").arches)
        val ha = byId.getValue("homeassistant").update
        assertEquals("pypi", ha.kind)
        assertEquals("homeassistant", ha.packageName)
        assertEquals("/opt/homeassistant", ha.venv)

        val vw = byId.getValue("vaultwarden")
        assertEquals(8000, vw.port)
        assertFalse(vw.openable)
        assertTrue(byId.getValue("jellyfin").openable)
        assertEquals(listOf("/var/lib/vaultwarden"), vw.data)
        assertEquals("/var/lib/vaultwarden", vw.env["DATA_FOLDER"])
        assertEquals("true", vw.env["WEB_VAULT_ENABLED"])
        assertEquals("/usr/share/webapps/vaultwarden-web", vw.env["WEB_VAULT_FOLDER"])
        assertEquals("127.0.0.1", vw.env["ROCKET_ADDRESS"])
        assertEquals("8000", vw.env["ROCKET_PORT"])
        assertEquals("apk", vw.update.kind)
        assertEquals(listOf("vaultwarden", "vaultwarden-web-vault"), vw.update.packages)
        assertNotNull(vw.noticePattern!!.find("[2026-12-02][start][INFO] Rocket has launched from http://127.0.0.1:8000"))
        assertFalse(vw.run.any { ".admin-token" in it })

        val n8n = byId.getValue("n8n")
        assertEquals(5678, n8n.port)
        assertTrue(n8n.openable)
        assertEquals(listOf("arm64", "amd64"), n8n.arches)
        assertEquals("n8nio/n8n:3.4.5", n8n.images["server"])
        assertEquals("oci", n8n.update.kind)
        assertEquals("admin@homedroid.local", n8n.connection?.username)
        assertEquals("@data/n8n/.homedroid-password", n8n.connection?.passwordPath)
        assertNull(n8n.noticePattern)
        val n8nSvc = n8n.services.single { it.name == "server" }
        assertEquals("false", n8nSvc.env["N8N_DIAGNOSTICS_ENABLED"])
        assertEquals("false", n8nSvc.env["N8N_SECURE_COOKIE"])
        assertEquals("0.0.0.0", n8nSvc.env["N8N_LISTEN_ADDRESS"])
        assertEquals("{{secret}}", n8nSvc.env["N8N_ENCRYPTION_KEY"])
        assertEquals(listOf("@data/n8n" to "/home/node/.n8n"), n8nSvc.binds)

        val romm = byId.getValue("romm")
        assertEquals(8095, romm.port)
        assertTrue(romm.openable)
        assertEquals(listOf("arm64", "amd64"), romm.arches)
        assertEquals("rommapp/romm:5.5.2", romm.images["server"])
        assertEquals("mariadb:11.4.8", romm.images["db"])
        assertEquals("oci", romm.update.kind)
        assertNull(romm.connection)
        assertEquals(listOf("db", "valkey", "api", "worker", "web"), romm.services.map { it.name })
        assertEquals(listOf("romm-db", "romm-valkey", "romm-api", "romm-worker", "romm-web"), romm.serviceNames)
        assertEquals("/romm/library", romm.storagePath)
        val rommDb = romm.services.single { it.name == "db" }
        assertEquals(listOf("@data/romm-db" to "/var/lib/mysql"), rommDb.binds)
        assertTrue("MariaDB must not use native AIO under proot", rommDb.args.any { "innodb-use-native-aio=0" in it })
        val rommApi = romm.services.single { it.name == "api" }
        assertEquals("3306", rommApi.env["DB_PORT"])
        assertEquals("6380", rommApi.env["REDIS_PORT"])
        assertEquals("{{secret}}", rommApi.env["DB_PASSWD"])
        assertTrue(rommApi.binds.contains("@storage" to "/romm/library"))
        val rommWeb = romm.services.single { it.name == "web" }
        assertEquals(romm.port.toString(), rommWeb.env["ROMM_PORT"])
        val rommWorker = romm.services.single { it.name == "worker" }
        assertEquals(rommApi.env["DB_PASSWD"], rommWorker.env["DB_PASSWD"])
        assertEquals("apk add --no-cache valkey", romm.install)

        val fireshare = byId.getValue("fireshare")
        assertEquals(8010, fireshare.port)
        assertEquals(listOf("arm64", "amd64"), fireshare.arches)
        assertEquals("shaneisrael/fireshare:1.9.8-lite", fireshare.images["server"])
        assertEquals("oci", fireshare.update.kind)
        assertEquals("admin", fireshare.connection?.username)
        assertEquals("@data/fireshare/.homedroid-password", fireshare.connection?.passwordPath)
        assertEquals("/videos", fireshare.storagePath)
        assertEquals(listOf("api", "web"), fireshare.services.map { it.name })
        val fireshareApi = fireshare.services.single { it.name == "api" }
        assertEquals("8010", fireshareApi.env["FIRESHARE_PORT"])
        assertEquals("true", fireshareApi.env["FIRESHARE_LITE"])
        assertEquals("false", fireshareApi.env["ENABLE_TRANSCODING"])
        assertEquals(listOf("@data/fireshare" to "/data", "@storage" to "/videos",
            "@data/fireshare-images" to "/images", "@data/fireshare-processed" to "/processed"), fireshareApi.binds)
        assertTrue(fireshareApi.run!!.joinToString(" ").contains("flask db upgrade"))
        assertTrue("gunicorn's heartbeat file cannot live in Android's /dev/shm",
            fireshareApi.run!!.joinToString(" ").contains("--worker-tmp-dir /tmp"))
        val fireshareWeb = fireshare.services.single { it.name == "web" }
        assertEquals(fireshare.port.toString(), fireshareWeb.env["FIRESHARE_PORT"])

        val sync = byId.getValue("opentubex-sync")
        assertFalse(sync.openable)
        assertEquals(listOf("arm64", "amd64"), sync.arches)
        assertTrue(sync.images.getValue("server").startsWith("ghcr.io/opentubex/sync-server@sha256:"))
        assertEquals("oci", sync.update.kind)
        assertEquals(listOf("opentubex-sync-server"), sync.serviceNames)
        val syncSvc = sync.services.single()
        assertTrue("Caddy always owns 8080, the server's default port", sync.port != 8080)
        assertEquals(sync.port.toString(), syncSvc.env["PORT"])
        assertEquals(listOf("@data/db" to "/app/data"), syncSvc.binds)
        assertTrue("the database must live in the bound data folder", syncSvc.env.getValue("DATABASE_URL").startsWith("/app/data/"))
    }

    @Test fun omitsUpdateFallsBackToOciOrManual() {
        val json = """
            [
              {
                "id": "custom-oci", "name": "OCI App", "description": "d", "port": 8000,
                "install": "true", "run": [], "images": {"server": "ghcr.io/example/app:v1.0.0"}
              },
              {
                "id": "custom-plain", "name": "Plain App", "description": "d", "port": 8001,
                "install": "true", "run": ["/usr/bin/plain"]
              }
            ]
        """.trimIndent()
        val apps = Apps.parse(json)
        assertEquals("oci", apps[0].update.kind)
        assertEquals("manual", apps[1].update.kind)
    }

    private fun catalogFile() = listOf(File("src/main/assets/apps.json"), File("app/src/main/assets/apps.json")).first(File::isFile)

    @Test fun builtInIdsNeverUseTheCustomPrefixAndCarryNoCustomFields() {
        val catalog = Apps.parse(catalogFile().readText())
        assertTrue(catalog.none { it.id.startsWith(CustomAppsCore.ID_PREFIX) || it.id == "custom" })
        assertTrue(catalog.none { it.custom || it.filesDir != null })
        assertTrue(catalog.flatMap { it.services }.none { it.lowPorts })
        assertTrue(catalog.none { it.compose || it.hosts != null || it.update.follow.isNotEmpty() })
        assertTrue(catalog.flatMap { it.services }.none { it.cmd != null || it.workdir != null || it.wrap.isNotEmpty() || it.portMap.isNotEmpty() })
    }
    @Test fun mergeAppendsCustomAndDropsIdClashes() {
        val builtin = Apps.parse(catalogFile().readText())
        val kuma = CustomAppsCore.fromJson(org.json.JSONObject("""{"id":"custom-kuma","name":"Kuma","image":"a/b:1","port":3001,"web":true}"""))
        val merged = Apps.merge(builtin, listOf(kuma))
        assertEquals(builtin.size + 1, merged.size)
        assertEquals("custom-kuma", merged.last().id)
        assertEquals(builtin.map { it.id }, merged.dropLast(1).map { it.id })
        // A definition that somehow carries a built-in id (hand-edited file) never replaces the built-in.
        val clash = CustomApp("immich", "Fake", "a/b:1", 2283, true, emptyList(), emptyMap(), emptyList(), "")
        assertEquals(builtin.map { it.id }, Apps.merge(builtin, listOf(clash)).map { it.id })
    }

    private val adaptations: List<ComposeCore.Adaptation> by lazy {
        val file = listOf(File("src/main/assets/compose-adaptations.json"), File("app/src/main/assets/compose-adaptations.json")).first(File::isFile)
        ComposeCore.parseAdaptations(file.readText())
    }

    private fun composeResource(path: String) = javaClass.classLoader!!.getResource("compose/$path")!!.readText()

    /** The Immich fixture as Check and Save store it: pins, image ports and real ports filled in. */
    private fun immichCompose(id: String = "custom-immich"): Pair<ComposeApp, ComposeCore.Project> {
        // A command and a working directory, so the parser's cmd and workdir are exercised too.
        val compose = composeResource("immich/compose.yaml").replace(
            "immich-machine-learning:\${IMMICH_VERSION:-release}\n",
            "immich-machine-learning:\${IMMICH_VERSION:-release}\n    command: [\"python\", \"-m\", \"immich_ml\"]\n    working_dir: /usr/src\n",
        )
        val files = mapOf(".env" to composeResource("immich/env"))
        val p = ComposeCore.project(compose, files, "")
        val hex = "a".repeat(64)
        val pins = p.services.map { it.image }.distinct().associateWith { ref ->
            val repo = ref.substringBefore('@').let { n -> if (n.lastIndexOf(':') > n.lastIndexOf('/')) n.substringBeforeLast(':') else n }
            Pin("$repo@" + if ('@' in ref) ref.substringAfter('@') else "sha256:$hex", ComposeCore.followed(ref))
        }
        val imagePorts = mapOf(
            "ghcr.io/immich-app/immich-server:release" to listOf(2283),
            "ghcr.io/immich-app/immich-machine-learning:release" to listOf(3003),
            p.services.single { it.name == "redis" }.image to listOf(6379),
            p.services.single { it.name == "database" }.image to listOf(5432),
        )
        val ports = ComposeCore.assignPorts(p, imagePorts, emptyMap(), emptyMap()) { false }.ports
        return ComposeApp(id, "Immich", compose, files, pins, imagePorts, ports, 2283, "≈ 2.1 GB") to p
    }

    @Test fun mergeCompose() {
        val builtin = Apps.parse(catalogFile().readText())
        val (immich, project) = immichCompose()
        val f = File(tmp.root, "custom-apps.json")
        CustomAppsCore.save(f, listOf(custom("custom-kuma")))
        ComposeAppsCore.save(f, listOf(immich))
        val catalog = CustomCatalog.get(f, builtin, adaptations = adaptations)
        assertEquals(builtin.map { it.id } + listOf("custom-kuma", "custom-immich"), catalog.map { it.id })
        assertFalse(catalog.single { it.id == "custom-kuma" }.compose)

        val def = catalog.last()
        assertTrue(def.compose)
        assertTrue(def.custom)
        assertEquals("files", def.filesDir)
        assertEquals(2283, def.port)
        assertTrue(def.openable)
        assertEquals("≈ 2.1 GB", def.size)
        assertEquals(listOf("immich-machine-learning", "redis", "database", "immich-server"), def.services.map { it.name })
        assertEquals(def.services.map { "custom-immich-${it.name}" }, def.serviceNames)
        assertEquals(setOf("immich-machine-learning", "redis", "database", "immich-server"), def.images.keys)
        assertEquals(immich.pins.getValue("ghcr.io/immich-app/immich-server:release").digest, def.images["immich-server"])

        // One port map for every service: each guest port with its real port, sorted, internal ones on loopback.
        val portMap = immich.ports.toSortedMap().map { (guest, a) -> PortMapping(guest, a.real, loopback = guest != 2283) }
        assertEquals(listOf(2283, 3003, 5432, 6379), portMap.map { it.guest })
        assertEquals(PortMapping(2283, 2283, false), portMap.first())
        for (s in def.services) assertEquals(s.name, portMap, s.portMap)

        assertEquals(ComposeCore.hostsFile(project), def.hosts)
        assertTrue(def.hosts!!.lines().any { it.startsWith("127.0.0.1 ") && "immich_postgres" in it.split(' ') && "database" in it.split(' ') })
        assertEquals("oci", def.update.kind)
        assertEquals(
            mapOf("immich-machine-learning" to "ghcr.io/immich-app/immich-machine-learning:release",
                "immich-server" to "ghcr.io/immich-app/immich-server:release"),
            def.update.follow,
        )

        val ml = def.services.single { it.name == "immich-machine-learning" }
        assertEquals(listOf("python", "-m", "immich_ml"), ml.cmd)
        assertEquals("/usr/src", ml.workdir)
        assertNull(ml.run)
        val server = def.services.single { it.name == "immich-server" }
        assertNull(server.cmd); assertNull(server.run); assertNull(server.workdir)
        assertEquals(emptyList<String>(), server.wrap)
        assertEquals(listOf("@data/files/library" to "/data"), server.binds)
        val database = def.services.single { it.name == "database" }
        val pg = adaptations.single { it.family == "postgres" }
        assertTrue(database.sysvipc)
        assertEquals(listOf("-c", "dynamic_shared_memory_type=mmap"), database.args)
        assertEquals(pg.wrap, database.wrap)
        assertEquals("postgres", database.env["POSTGRES_PASSWORD"])

        // A stored entry whose project is refused is skipped and logged; built-ins and image modules stay.
        val refused = immichCompose("custom-refused").first.copy(compose = "services:\n  web:\n    build: .\n")
        ComposeAppsCore.save(f, listOf(refused, immich))
        val logs = ArrayList<String>()
        assertEquals(builtin.map { it.id } + listOf("custom-kuma", "custom-immich"), CustomCatalog.get(f, builtin, logs::add, adaptations = adaptations).map { it.id })
        assertTrue(logs.toString(), logs.single().contains("custom-refused") && logs.single().contains("build_only"))
        assertEquals(builtin.map { it.id } + "custom-kuma", Apps.merge(builtin, listOf(custom("custom-kuma")), listOf(refused), adaptations).map { it.id })
    }

    /**
     * The store app a compose module came from reaches its catalog entry, which the polled module rows are built from:
     * the dashboard's Installed tile finds the module by it without another read of the custom file.
     */
    @Test fun composeModuleKeepsItsStoreApp() {
        val builtin = Apps.parse(catalogFile().readText())
        val (immich, _) = immichCompose()
        val fromStore = immichCompose("custom-store").first.copy(storeApp = "0123456789ab/immich")
        val f = File(tmp.root, "custom-apps.json")
        ComposeAppsCore.save(f, listOf(immich, fromStore))
        val catalog = CustomCatalog.get(f, builtin, adaptations = adaptations)
        assertEquals("0123456789ab/immich", catalog.single { it.id == "custom-store" }.storeApp)
        assertNull(catalog.single { it.id == "custom-immich" }.storeApp)
        assertTrue(builtin.all { it.storeApp == null })
        assertNull(custom("custom-kuma").let { Apps.merge(emptyList(), listOf(it)).single().storeApp })
    }

    @Test fun aComposeEntryThatCannotBeTranslatedIsSkippedAndLogged() {
        val builtin = Apps.parse(catalogFile().readText())
        val kuma = custom("custom-kuma")
        val (immich, _) = immichCompose()
        val noPin = immichCompose("custom-nopin").first.let { it.copy(pins = it.pins - "ghcr.io/immich-app/immich-server:release") }
        val noPort = immichCompose("custom-noport").first.copy(uiPort = 9999)
        // An id a built-in or an image module already has never replaces it.
        val clashes = listOf(immichCompose("custom-kuma").first, immichCompose("immich").first)
        val logs = ArrayList<String>()
        val merged = Apps.merge(builtin, listOf(kuma), listOf(noPin, immich, noPort) + clashes, adaptations, logs::add)
        assertEquals(builtin.map { it.id } + listOf("custom-kuma", "custom-immich"), merged.map { it.id })
        assertFalse(merged.single { it.id == "custom-kuma" }.compose)
        assertFalse(merged.single { it.id == "immich" }.compose)
        assertEquals(4, logs.size)
        for (id in listOf("custom-nopin", "custom-noport", "custom-kuma", "immich")) assertTrue("$id in $logs", logs.any { "module $id skipped" in it })
        // Without compose entries the merge is what it was.
        assertEquals(builtin.map { it.id } + "custom-kuma", Apps.merge(builtin, listOf(kuma)).map { it.id })
    }

    @Test fun internalPortListCoversThePortsBuiltInScriptsUse() {
        val text = catalogFile().readText()
        // 5432 never appears in apps.json: it is the implicit default port of immich's "postgres" service.
        for (p in CustomAppsCore.BUILTIN_INTERNAL_PORTS - 5432) assertTrue("$p", Regex("\\b$p\\b").containsMatchIn(text))
        assertTrue(Apps.parse(text).single { it.id == "immich" }.services.any { it.name == "postgres" })
        assertTrue(5432 in CustomAppsCore.BUILTIN_INTERNAL_PORTS)
        // Each internal port is listed, and still used by the module that has it.
        val entries = org.json.JSONArray(text).let { a -> (0 until a.length()).associate { a.getJSONObject(it).getString("id") to a.getJSONObject(it).toString() } }
        val owners = mapOf("adguard" to listOf(1053, 8443, 8853), "fireshare" to listOf(5010), "immich" to listOf(6379),
            "romm" to listOf(3306, 5095, 6380), "syncthing" to listOf(22000))
        for ((id, ports) in owners) for (p in ports) {
            assertTrue("$id $p", p in CustomAppsCore.BUILTIN_INTERNAL_PORTS)
            assertTrue("$id $p", Regex("\\b$p\\b").containsMatchIn(entries.getValue(id)))
        }
        assertEquals(owners.values.flatten().toSet() + 5432, CustomAppsCore.BUILTIN_INTERNAL_PORTS)
    }
    @Test fun brokenCustomFileLeavesBuiltInsIntact() {
        val builtin = Apps.parse(catalogFile().readText())
        val f = File.createTempFile("custom", ".json").apply { writeText("{not json"); deleteOnExit() }
        assertEquals(builtin.map { it.id }, Apps.merge(builtin, CustomAppsCore.load(f)).map { it.id })
    }

    private fun custom(id: String) = CustomApp(id, "App", "a/b:1", 3001, true, emptyList(), emptyMap(), emptyList(), "")

    @Test fun catalogCacheDoesNotRereadAnUnchangedFile() {
        val builtin = Apps.parse(catalogFile().readText())
        val f = File(tmp.root, "custom-apps.json"); CustomAppsCore.save(f, listOf(custom("custom-aaaa")))
        var loads = 0
        val loader = { file: File, log: (String) -> Unit -> loads++; CustomAppsCore.load(file, log) }
        val first = CustomCatalog.get(f, builtin, loader = loader)
        assertSame(first, CustomCatalog.get(f, builtin, loader = loader))
        assertEquals(1, loads)
        assertEquals("custom-aaaa", first.last().id)
    }
    @Test fun catalogCacheReloadsWhenTheFileChangesFromOutside() {
        val builtin = Apps.parse(catalogFile().readText())
        val f = File(tmp.root, "custom-apps.json"); CustomAppsCore.save(f, listOf(custom("custom-aaaa")))
        assertEquals("custom-aaaa", CustomCatalog.get(f, builtin).last().id)
        f.writeText(JSONArray().put(CustomAppsCore.toJson(custom("custom-bbbbb"))).toString())
        assertEquals("custom-bbbbb", CustomCatalog.get(f, builtin).last().id)
        f.delete()
        assertEquals(builtin.map { it.id }, CustomCatalog.get(f, builtin).map { it.id })
    }
    @Test fun catalogCacheFallsBackToBuiltInsOnMalformedFilesAndFailures() {
        val builtin = Apps.parse(catalogFile().readText())
        val f = File(tmp.root, "custom-apps.json").apply { writeText("{not json") }
        val logs = ArrayList<String>()
        assertEquals(builtin.map { it.id }, CustomCatalog.get(f, builtin, { logs += it }).map { it.id })
        assertTrue(logs.any { "unreadable" in it })
        val g = File(tmp.root, "other.json").apply { writeText("[]") }
        val failing = { _: File, _: (String) -> Unit -> throw IllegalStateException("boom") }
        assertSame(builtin, CustomCatalog.get(g, builtin, { logs += it }, failing))
        assertTrue(logs.any { "boom" in it })
    }
    @Test fun anUnreadableCustomFileLeavesBuiltInsIntactAndIsKept() {
        val builtin = Apps.parse(catalogFile().readText())
        val f = File(tmp.root, "custom-apps.json"); CustomAppsCore.save(f, listOf(custom("custom-aaaa")))
        val text = f.readText()
        assertTrue(f.setReadable(false))
        try {
            org.junit.Assume.assumeFalse("the file is still readable (running as root?)", f.canRead())
            val logs = ArrayList<String>()
            assertEquals(builtin.map { it.id }, CustomCatalog.get(f, builtin, { logs += it }).map { it.id })
            assertTrue(logs.toString(), logs.any { "unreadable" in it })
            // Saving fails instead of moving the file aside.
            assertThrows(java.io.IOException::class.java) { CustomCatalog.saveCompose(f, emptyList()) }
            assertThrows(java.io.IOException::class.java) { CustomCatalog.save(f, emptyList()) }
            assertFalse(File(tmp.root, "custom-apps.json" + CustomAppsCore.BROKEN_SUFFIX).exists())
        } finally {
            f.setReadable(true)
        }
        assertEquals(text, f.readText())
        assertEquals(listOf("custom-aaaa"), CustomCatalog.load(f).map { it.id })
    }
    @Test fun catalogCacheLogsSkippedEntries() {
        val builtin = Apps.parse(catalogFile().readText())
        val f = File(tmp.root, "custom-apps.json").apply { writeText("""[{"id":"x"},""" + CustomAppsCore.toJson(custom("custom-aaaa")) + "]") }
        val logs = ArrayList<String>()
        assertEquals("custom-aaaa", CustomCatalog.get(f, builtin, { logs += it }).last().id)
        assertTrue(logs.single().contains("skipped"))
    }
    @Test fun storageSiblingsLeaveTheAppItselfOutByIdNotByInstance() {
        val text = catalogFile().readText()
        val catalog = Apps.parse(text)
        // The app comes from an earlier read of the catalog: equal ids, other instances.
        val jellyfin = Apps.parse(text).single { it.id == "jellyfin" }
        val siblings = Apps.storageSiblings(catalog, jellyfin).map { it.id }
        assertFalse("jellyfin" in siblings)
        assertTrue("qbittorrent" in siblings)
        val kuma = CustomAppsCore.fromJson(org.json.JSONObject("""{"id":"custom-kuma","name":"Kuma","image":"a/b:1","port":3001}"""))
        assertEquals(emptyList<AppDef>(), Apps.storageSiblings(Apps.merge(catalog, listOf(kuma)), Apps.merge(emptyList(), listOf(kuma)).single()))
    }
    @Test fun catalogSaveKeepsEntriesItCannotLoadAndReportsTheirIds() {
        val f = File(tmp.root, "custom-apps.json").apply { writeText("""[{"id":"custom-old","port":"x"}]""") }
        CustomCatalog.save(f, listOf(custom("custom-aaaa")))
        assertEquals(listOf("custom-aaaa"), CustomCatalog.load(f).map { it.id })
        assertEquals(setOf("custom-old"), CustomCatalog.preservedIds(f))
    }
    @Test fun aSaveInvalidatesEvenWhenLengthAndMtimeAreUnchanged() {
        val builtin = Apps.parse(catalogFile().readText())
        val f = File(tmp.root, "custom-apps.json")
        CustomCatalog.save(f, listOf(custom("custom-aaaa")))
        assertEquals("custom-aaaa", CustomCatalog.get(f, builtin).last().id)
        val stamp = f.lastModified(); val length = f.length()
        CustomCatalog.save(f, listOf(custom("custom-bbbb")))
        f.setLastModified(stamp)
        assertEquals(length, f.length()); assertEquals(stamp, f.lastModified())
        assertEquals("custom-bbbb", CustomCatalog.get(f, builtin).last().id)
    }
}
