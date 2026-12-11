package dev.homedroid

import dev.homedroid.ComposeCore.Bind
import dev.homedroid.ComposeCore.Line
import dev.homedroid.ComposeCore.LEVEL_INFO
import dev.homedroid.ComposeCore.LEVEL_REFUSE
import dev.homedroid.ComposeCore.LEVEL_WARN
import dev.homedroid.ComposeCore.Port
import dev.homedroid.ComposeCore.ok
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ComposeCoreTest {
    /** Every Line.code this instance produced, for codesComplete. */
    private val seen = HashSet<String>()

    private fun project(compose: String, files: Map<String, String> = emptyMap(), arch: String = ""): ComposeCore.Project =
        ComposeCore.project(compose, files, arch).also { p -> p.lines.forEach { seen += it.code } }

    /** One service `web` (image nginx:1); the first line of [body] is line 4. [top] follows the body. */
    private fun web(body: String, top: String = "", files: Map<String, String> = emptyMap(), arch: String = "") =
        project("services:\n  web:\n    image: nginx:1\n" + body.trimIndent().prependIndent("    ") + "\n" + top, files, arch)

    private fun ComposeCore.Project.svc(name: String = "web") = services.single { it.name == name }

    private fun resource(path: String): String =
        javaClass.classLoader!!.getResource("compose/$path")!!.readText()

    private fun assertLine(
        p: ComposeCore.Project, level: String, code: String, line: Int, service: String?,
        params: Map<String, String>? = null,
    ) {
        val match = p.lines.firstOrNull { it.code == code && it.line == line && it.service == service }
        assertNotNull("expected $code at line $line ($service) in ${p.lines}", match)
        assertEquals("level of $code", level, match!!.level)
        if (params != null) assertEquals("params of $code", params, match.params)
    }

    private fun assertNoCode(p: ComposeCore.Project, code: String) =
        assertTrue("unexpected $code in ${p.lines}", p.lines.none { it.code == code })

    private fun assertInsideData(p: ComposeCore.Project) {
        for (s in p.services) for (b in s.binds) {
            assertTrue("host ${b.host}", b.host == "@data/files" || b.host.startsWith("@data/files/") || b.host.startsWith("@data/volumes/"))
            assertTrue("host ${b.host}", b.host.split('/').none { it == ".." || it == "." || it.isEmpty() })
            assertTrue("guest ${b.guest}", b.guest.startsWith("/") && b.guest != "/")
        }
    }

    private val adaptations: List<ComposeCore.Adaptation> by lazy {
        val file = listOf(File("src/main/assets/compose-adaptations.json"), File("app/src/main/assets/compose-adaptations.json"))
            .first(File::isFile)
        ComposeCore.parseAdaptations(file.readText())
    }

    private fun assign(
        p: ComposeCore.Project, imagePorts: Map<String, List<Int>> = emptyMap(),
        stored: Map<Int, PortAssignment> = emptyMap(), taken: Map<Int, String> = emptyMap(),
        inUse: (Int) -> Boolean = { false },
    ): ComposeCore.Assigned =
        ComposeCore.assignPorts(p, imagePorts, stored, taken, inUse).also { a -> a.lines.forEach { seen += it.code } }

    private fun adaptLines(p: ComposeCore.Project): List<Line> =
        ComposeCore.adaptationLines(p, adaptations).also { l -> l.forEach { seen += it.code } }

    /** Pins as the API stores them: the repository as written, with the written digest or a made-up one. */
    private fun pinsFor(p: ComposeCore.Project): Map<String, Pin> =
        p.services.map { it.image }.distinct().withIndex().associate { (i, ref) ->
            val name = ref.substringBefore('@')
            val repo = if (name.lastIndexOf(':') > name.lastIndexOf('/')) name.substringBeforeLast(':') else name
            val digest = if ('@' in ref) ref.substringAfter('@') else "sha256:" + "%064x".format(i + 10)
            ref to Pin("$repo@$digest", ComposeCore.followed(ref))
        }

    private fun composeApp(p: ComposeCore.Project, imagePorts: Map<String, List<Int>> = emptyMap(), uiPort: Int? = null) =
        ComposeApp("custom-test", "Test", "", emptyMap(), pinsFor(p), imagePorts, assign(p, imagePorts).ports, uiPort, "≈ 1 MB")

    private fun translate(p: ComposeCore.Project, imagePorts: Map<String, List<Int>> = emptyMap()): JSONObject =
        ComposeCore.toAppDefJson(composeApp(p, imagePorts), p, adaptations)

    private fun JSONObject.services(): List<JSONObject> = getJSONArray("services").let { a -> (0 until a.length()).map(a::getJSONObject) }
    private fun JSONObject.service(name: String): JSONObject = services().single { it.getString("name") == name }
    private fun JSONArray.strings(): List<String> = (0 until length()).map(::getString)

    // ---- fixtures ----

    @Test fun immichFixture() {
        val p = project(resource("immich/compose.yaml"), mapOf(".env" to resource("immich/env")), "arm64")
        assertTrue(p.lines.toString(), p.ok)
        assertEquals("immich", p.name)
        assertEquals(listOf("immich-machine-learning", "redis", "database", "immich-server"), p.services.map { it.name })
        val server = p.svc("immich-server")
        assertTrue(server.binds.contains(Bind("@data/files/library", "/data")))
        assertEquals(listOf(Bind("@data/files/library", "/data")), server.binds)
        assertLine(p, LEVEL_INFO, "localtime_skipped", 13, "immich-server")
        assertNoCode(p, "readonly_ignored")
        assertNoCode(p, "var_unset")
        assertTrue(p.aliases.containsAll(listOf("database", "redis", "immich_postgres", "immich_redis")))
        assertEquals("ghcr.io/immich-app/immich-server:release", server.image)
        assertTrue(ComposeCore.followed(server.image))
        assertEquals(listOf(Port(2283, 2283, false, true, 17)), server.ports)
        assertEquals("postgres", server.env["DB_PASSWORD"])
        val redis = p.svc("redis")
        assertEquals(
            "docker.io/valkey/valkey@sha256:1111111111111111111111111111111111111111111111111111111111111111",
            ComposeCore.pullRef(redis.image),
        )
        assertFalse(ComposeCore.followed(redis.image))
        val db = p.svc("database")
        assertEquals(listOf(Bind("@data/files/postgres", "/var/lib/postgresql/data")), db.binds)
        assertEquals("postgres", db.env["POSTGRES_PASSWORD"])
        assertEquals("immich", db.env["POSTGRES_DB"])
        assertEquals("--data-checksums", db.env["POSTGRES_INITDB_ARGS"])
        assertEquals(listOf(Bind("@data/volumes/model-cache", "/cache")), p.svc("immich-machine-learning").binds)
        assertLine(p, LEVEL_INFO, "ignored_key", 53, "database", mapOf("key" to "shm_size"))
        assertLine(p, LEVEL_INFO, "ignored_key", 8, "immich-server", mapOf("key" to "container_name"))
        assertEquals(listOf(".env"), p.envFiles)
        assertInsideData(p)
    }

    @Test fun giteaFixture() {
        val p = project(resource("gitea/compose.yaml"), emptyMap(), "arm64")
        assertTrue(p.lines.toString(), p.ok)
        assertEquals(listOf("db", "server"), p.services.map { it.name })
        val server = p.svc("server")
        assertEquals(listOf(Port(3000, 3000, false, true, 26), Port(22, 222, false, true, 27)), server.ports)
        assertEquals(listOf(Bind("@data/files/gitea", "/data")), server.binds)
        assertEquals("db:5432", server.env["GITEA__database__HOST"])
        assertEquals(listOf(Bind("@data/files/postgres", "/var/lib/postgresql/data")), p.svc("db").binds)
        assertTrue(p.aliases.containsAll(listOf("server", "db", "gitea")))
        assertInsideData(p)
    }

    @Test fun vaultwardenFixture() {
        val p = project(resource("vaultwarden/compose.yaml"), emptyMap(), "arm64")
        assertTrue(p.lines.toString(), p.ok)
        val vw = p.svc("vaultwarden")
        assertEquals(listOf(Port(80, 8000, false, true, 12)), vw.ports)
        assertEquals(listOf(Bind("@data/files/vw-data", "/data")), vw.binds)
        assertEquals("https://vw.example.org", vw.env["DOMAIN"])
        assertTrue(ComposeCore.followed(vw.image))
        assertEquals("vaultwarden/server:latest", ComposeCore.pullRef(vw.image))
        assertNull(p.name)
    }

    // ---- service fields ----

    @Test fun commandForms() {
        web("command: npm start").svc().let {
            assertEquals(listOf("npm", "start"), it.command)
            assertNull(it.entrypoint)
        }
        // An empty entrypoint clears the image's Cmd too: without a command there is nothing to run.
        for (body in listOf("entrypoint: []", "entrypoint: \"\"", "entrypoint: []\ncommand: []", "entrypoint: []\ncommand: \"\"")) {
            web(body).let {
                assertFalse(body, it.ok)
                assertLine(it, LEVEL_REFUSE, "command_bad", 4, "web")
                assertEquals(body, emptyList<String>(), it.svc().entrypoint)
            }
        }
        web("entrypoint: []\ncommand: npm start").let {
            assertTrue(it.lines.toString(), it.ok)
            assertEquals(emptyList<String>(), it.svc().entrypoint)
            assertEquals(listOf("npm", "start"), it.svc().command)
        }
        web("entrypoint: [\"/bin/sh\", \"-c\"]\ncommand: \"echo 'a b'\"\nworking_dir: /srv").svc().let {
            assertEquals(listOf("/bin/sh", "-c"), it.entrypoint)
            assertEquals(listOf("echo", "a b"), it.command)
            assertEquals("/srv", it.workdir)
        }
        web("command:").svc().let { assertNull(it.command); assertNull(it.workdir) }
    }

    @Test fun envPrecedence() {
        web("env_file: a.env\nenvironment:\n  A: 2", files = mapOf("a.env" to "A=1\nB=x\n")).let {
            assertTrue(it.ok)
            assertEquals(mapOf("A" to "2", "B" to "x"), it.svc().env)
        }
        assertEquals("v", web("environment:\n  - KEY", files = mapOf(".env" to "KEY=v\n")).svc().env["KEY"])
        assertFalse("KEY" in web("environment:\n  - KEY").svc().env)
        // A bare key without a .env value leaves an env_file value alone.
        assertEquals("1", web("env_file: a.env\nenvironment: [A]", files = mapOf("a.env" to "A=1")).svc().env["A"])
        // Later files win; ./x and x are the same file; .env is listed first and once.
        web("env_file: [./a.env, .env, b.env]", files = mapOf("a.env" to "A=1", ".env" to "C=3", "./b.env" to "A=2")).let {
            assertTrue(it.lines.toString(), it.ok)
            assertEquals(mapOf("A" to "2", "C" to "3"), it.svc().env)
            assertEquals(listOf(".env", "./a.env", "b.env"), it.envFiles)
        }
        // A missing file is still listed, so the dialog can ask for it.
        web("env_file: stack.env").let {
            assertFalse(it.ok)
            assertEquals(listOf(".env", "stack.env"), it.envFiles)
        }
        // environment values are interpolated from .env only.
        assertEquals("x-1", web("environment:\n  A: x-\${N}", files = mapOf(".env" to "N=1", "n.env" to "N=2")).svc().env["A"])
    }

    @Test fun serviceNames() {
        project("services:\n  immich_server:\n    image: a:1\n  Web.App:\n    image: b:1\n").let { p ->
            assertTrue(p.ok)
            assertEquals(listOf("immich-server", "web-app"), p.services.map { it.name })
            assertEquals(listOf("immich_server", "Web.App"), p.services.map { it.original })
            assertTrue(p.aliases.containsAll(listOf("immich_server", "Web.App")))
        }
        project("services:\n  web_app:\n    image: a:1\n  web-app:\n    image: b:1\n").let { p ->
            assertFalse(p.ok)
            assertLine(p, LEVEL_REFUSE, "name_clash", 4, "web-app", mapOf("name" to "web_app"))
        }
    }

    @Test fun volumePaths() {
        fun vol(spec: String) = web("volumes:\n  - '$spec'", top = "volumes:\n  model-cache:\n")
        val all = ArrayList<ComposeCore.Project>()
        for ((spec, host) in listOf(
            "./library:/data" to "@data/files/library",
            "./a/./b//c/:/x" to "@data/files/a/b/c",
            ".:/app" to "@data/files",
            "model-cache:/cache" to "@data/volumes/model-cache",
        )) {
            val p = vol(spec).also { all += it }
            assertTrue("$spec ${p.lines}", p.ok)
            assertEquals(spec, host, p.svc().binds.single().host)
            assertNoCode(p, "host_path_rerooted")
        }
        for ((spec, host) in listOf(
            "~/x:/x" to "@data/files/home/x",
            "../up:/x" to "@data/files/up",
            "./a/../../b:/x" to "@data/files/b",
            "/srv/media:/media" to "@data/files/srv/media",
            "/:/host" to "@data/files",
        )) {
            val p = vol(spec).also { all += it }
            assertTrue("$spec ${p.lines}", p.ok)
            assertEquals(spec, host, p.svc().binds.single().host)
            assertLine(p, LEVEL_WARN, "host_path_rerooted", 5, "web",
                mapOf("path" to spec.substringBeforeLast(':'), "to" to host.removePrefix("@data/")))
        }
        for (spec in listOf(
            "C:\\data:/data", "C:/data:/data", "./x:/", "./x:/a/..", "./x:rel", "a:b:c:d", "./x:/x:ro:z",
            "bad name!:/x", "data/sub:/x", ":/x", "./x:",
        )) {
            val p = vol(spec).also { all += it }
            assertLine(p, LEVEL_REFUSE, "volume_bad", 5, "web")
            assertTrue(spec, p.svc().binds.isEmpty())
        }
        // Long syntax maps the same way.
        web("volumes:\n  - type: bind\n    source: ../../etc\n    target: /etc2\n  - type: volume\n    source: model-cache\n    target: /cache/\n  - type: bind\n    source: data\n    target: /d",
            top = "volumes:\n  model-cache:\n").also { all += it }.let { p ->
            assertTrue(p.lines.toString(), p.ok)
            assertEquals(listOf(Bind("@data/files/etc", "/etc2"), Bind("@data/volumes/model-cache", "/cache"), Bind("@data/files/data", "/d")), p.svc().binds)
            assertLine(p, LEVEL_WARN, "host_path_rerooted", 5, "web", mapOf("path" to "../../etc", "to" to "files/etc"))
        }
        web("volumes:\n  - type: bind\n    source: ./a\n    target: \"/a:b\"\n  - type: npipe\n    source: x\n    target: /x\n  - type: bind\n    target: /y").also { all += it }.let { p ->
            assertLine(p, LEVEL_REFUSE, "volume_bad", 5, "web")
            assertLine(p, LEVEL_REFUSE, "volume_bad", 8, "web")
            assertLine(p, LEVEL_REFUSE, "volume_bad", 11, "web")
            assertTrue(p.svc().binds.isEmpty())
        }
        // An anonymous volume gets a data volume of its own, with a note (anonymousVolumes).
        vol("/app/node_modules").also { all += it }.let {
            assertTrue(it.lines.toString(), it.ok)
            assertEquals("@data/volumes/_anon-web-" + sha256("/app/node_modules").take(8), it.svc().binds.single().host)
            assertLine(it, LEVEL_INFO, "volume_anonymous", 5, "web", mapOf("path" to "/app/node_modules"))
        }
        all.forEach(::assertInsideData)
    }

    private fun sha256(s: String) =
        java.security.MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    @Test fun anonymousVolumes() {
        // Short and long form: a volume of its own under @data/volumes, so an image update keeps its data.
        val short = web("volumes:\n  - /app/node_modules\n  - /var/lib/x/")
        val long = web("volumes:\n  - type: volume\n    target: /app/node_modules\n  - target: /var/lib/x\n    read_only: true")
        for (p in listOf(short, long)) {
            assertTrue(p.lines.toString(), p.ok)
            val binds = p.svc().binds
            assertEquals(listOf("/app/node_modules", "/var/lib/x"), binds.map { it.guest })
            assertEquals(listOf("@data/volumes/_anon-web-" + sha256("/app/node_modules").take(8),
                "@data/volumes/_anon-web-" + sha256("/var/lib/x").take(8)), binds.map { it.host })
            assertEquals("two targets get two folders", 2, binds.map { it.host }.toSet().size)
            assertInsideData(p)
        }
        assertLine(short, LEVEL_INFO, "volume_anonymous", 5, "web", mapOf("path" to "/app/node_modules"))
        assertLine(short, LEVEL_INFO, "volume_anonymous", 6, "web", mapOf("path" to "/var/lib/x"))
        assertLine(long, LEVEL_INFO, "volume_anonymous", 5, "web", mapOf("path" to "/app/node_modules"))
        assertLine(long, LEVEL_INFO, "volume_anonymous", 7, "web", mapOf("path" to "/var/lib/x"))
        assertLine(long, LEVEL_INFO, "readonly_ignored", 7, "web")
        // Stable: the same compose text gives the same folder, and so does the same target written another way.
        assertEquals(short.svc().binds, web("volumes:\n  - /app/node_modules\n  - /var/lib/x/").svc().binds)
        assertEquals(short.svc().binds, web("volumes:\n  - /app/./node_modules/\n  - //var/lib/x").svc().binds)
        // The folder carries the normalized service name: one target in two services is two folders.
        val two = project("services:\n  a:\n    image: x:1\n    volumes: ['/data']\n  B_2:\n    image: x:1\n    volumes: ['/data']\n")
        val hash = sha256("/data").take(8)
        assertEquals("@data/volumes/_anon-a-$hash", two.svc("a").binds.single().host)
        assertEquals("@data/volumes/_anon-b-2-$hash", two.svc("b-2").binds.single().host)
        assertInsideData(two)
        // One path segment of safe characters that a compose file cannot declare as a volume name,
        // so it never meets a named volume.
        for (p in listOf(short, two)) for (s in p.services) for (b in s.binds) {
            val name = b.host.removePrefix("@data/volumes/")
            assertTrue(name, Regex("_anon-[a-z0-9-]+-[0-9a-f]{8}").matches(name))
        }
        val declared = "_anon-web-" + sha256("/x").take(8)
        assertLine(web("volumes:\n  - $declared:/x", top = "volumes:\n  $declared:\n"), LEVEL_REFUSE, "volume_bad", 5, "web")
        // Targets that are not absolute container paths are still refused.
        for (target in listOf("rel", "/", "/a:b")) {
            assertLine(web("volumes:\n  - type: volume\n    target: \"$target\""), LEVEL_REFUSE, "volume_bad", 5, "web")
        }
    }

    @Test fun secretsAndConfigs() {
        val top = "secrets:\n  db:\n    file: ./db_password.txt\n  up:\n    file: ../up.txt\nconfigs:\n  app:\n    file: ./app.yml\n"
        web("secrets:\n  - db\n  - source: up\n    target: up_pw\nconfigs:\n  - app\n  - source: app\n    target: /etc/app.yml", top = top).let { p ->
            assertEquals(listOf(
                Bind("@data/files/db_password.txt", "/run/secrets/db"),
                Bind("@data/files/up.txt", "/run/secrets/up_pw"),
                Bind("@data/files/app.yml", "/app"),
                Bind("@data/files/app.yml", "/etc/app.yml"),
            ), p.svc().binds)
            assertLine(p, LEVEL_WARN, "host_path_rerooted", 6, "web", mapOf("path" to "../up.txt", "to" to "files/up.txt"))
            assertTrue(p.ok)
            assertInsideData(p)
        }
        web("secrets: [nope]").let { assertLine(it, LEVEL_REFUSE, "secret_source", 4, "web", mapOf("name" to "nope")) }
    }

    @Test fun ports() {
        web("ports:\n  - \"127.0.0.1:8080:80\"\n  - \"3000\"\n  - \"8000-8003:8000-8003\"\n  - target: 90\n    published: \"9090\"\n    host_ip: 127.0.0.1\n  - \"53:53/tcp\"\n  - \"53:53/udp\"\n  - \"[::1]::81\"").let { p ->
            assertTrue(p.lines.toString(), p.ok)
            assertEquals(listOf(
                Port(80, 8080, true, true, 5),
                Port(3000, null, false, true, 6),
                Port(8000, 8000, false, true, 7), Port(8001, 8001, false, true, 7),
                Port(8002, 8002, false, true, 7), Port(8003, 8003, false, true, 7),
                Port(90, 9090, true, true, 8),
                Port(53, 53, false, true, 11),
                Port(81, null, true, true, 13),
            ), p.svc().ports)
        }
        web("ports:\n  - 8080").let { assertEquals(listOf(Port(8080, null, false, true, 5)), it.svc().ports) }
        web("ports:\n  - \"9000-9015:9000-9015\"").let { assertTrue(it.ok); assertEquals(16, it.svc().ports.size) }
        web("ports:\n  - \"9000-9016:9000-9016\"").let { assertLine(it, LEVEL_REFUSE, "port_range_big", 5, "web") }
        web("ports:\n  - 8080:80\n  - 8081:80").let {
            assertLine(it, LEVEL_REFUSE, "port_twice", 6, "web", mapOf("port" to "80"))
            assertEquals(listOf(Port(80, 8080, false, true, 5)), it.svc().ports)
        }
        web("ports:\n  - 8080:80\n  - 8080:81").let { assertLine(it, LEVEL_REFUSE, "port_twice", 6, "web", mapOf("port" to "8080")) }
        project("services:\n  a:\n    image: x:1\n    ports: [\"80\"]\n  b:\n    image: x:1\n    ports: [\"80\"]\n").let {
            assertLine(it, LEVEL_REFUSE, "port_twice", 7, "b", mapOf("port" to "80"))
        }
        for (bad in listOf("abc", "80/icmp", "70000:80", "0:80", "8003-8000:80", "1:2:3:4", "8000-8001:80-82")) {
            web("ports: [\"$bad\"]").let { assertLine(it, LEVEL_REFUSE, "port_bad", 4, "web") }
        }
        web("ports: [\"8000-8010:80\"]").let { assertEquals(listOf(Port(80, null, false, true, 4)), it.svc().ports) }
        web("expose:\n  - \"9000\"\n  - 9100-9101/tcp\n  - 9200").let {
            assertTrue(it.ok)
            assertEquals(listOf(9000, 9100, 9101, 9200), it.svc().expose)
            assertTrue(it.svc().ports.isEmpty())
        }
    }

    @Test fun aliasesAndHosts() {
        val p = project(
            "services:\n  web:\n    image: nginx:1\n    hostname: www\n    links: [\"db:database\"]\n" +
                "    networks:\n      front:\n        aliases: [site]\n" +
                "    extra_hosts:\n      - \"host.docker.internal:host-gateway\"\n      - \"v6=::1\"\n" +
                "  db:\n    image: postgres:16\n    container_name: pg\n    networks: [front]\n",
        )
        assertTrue(p.lines.toString(), p.ok)
        assertEquals(setOf("web", "www", "db", "database", "site", "pg"), p.aliases)
        assertEquals(listOf("host.docker.internal" to "127.0.0.1", "v6" to "::1"), p.extraHosts)
        web("extra_hosts: [\"no-separator\"]").let { assertLine(it, LEVEL_REFUSE, "name_bad", 4, "web") }
    }

    @Test fun platform() {
        web("platform: linux/amd64", arch = "arm64").let {
            assertFalse(it.ok)
            assertLine(it, LEVEL_REFUSE, "platform_mismatch", 4, "web", mapOf("platform" to "linux/amd64"))
        }
        assertTrue(web("platform: linux/amd64", arch = "").lines.isEmpty())
        assertTrue(web("platform: linux/arm64/v8", arch = "arm64").lines.isEmpty())
        assertTrue(web("platform: linux/arm/v7", arch = "arm").lines.isEmpty())
        assertTrue(web("platform: linux/x86_64", arch = "amd64").lines.isEmpty())
        assertLine(web("platform: windows/amd64", arch = "amd64"), LEVEL_REFUSE, "platform_mismatch", 4, "web")
    }

    @Test fun pullRefAndFollowed() {
        val digest = "sha256:" + "a".repeat(64)
        assertEquals("redis:latest", ComposeCore.pullRef("redis"))
        assertEquals("redis:7", ComposeCore.pullRef("redis:7"))
        assertEquals("localhost:5000/foo:latest", ComposeCore.pullRef("localhost:5000/foo"))
        assertEquals("localhost:5000/foo:1", ComposeCore.pullRef("localhost:5000/foo:1"))
        assertEquals("ghcr.io/a/b@$digest", ComposeCore.pullRef("ghcr.io/a/b:1@$digest"))
        assertEquals("ghcr.io/a/b@$digest", ComposeCore.pullRef("ghcr.io/a/b@$digest"))
        assertTrue(ComposeCore.followed("redis"))
        assertTrue(ComposeCore.followed("redis:latest"))
        assertFalse(ComposeCore.followed("redis:7@$digest"))
    }

    // ---- report codes ----

    @Test fun refusalsAndIgnores() {
        val r = LEVEL_REFUSE
        val w = LEVEL_WARN
        val i = LEVEL_INFO

        // YAML errors: a refusal on the parser's line, no service.
        val bomb = StringBuilder("a0: &a0 [x, x, x, x, x, x, x, x, x, x]\n")
        for (n in 1..9) bomb.append("a$n: &a$n [").append((1..10).joinToString(", ") { "*a${n - 1}" }).append("]\n")
        for ((code, line, text) in listOf(
            Triple("yaml_tab", 2, "services:\n\tweb: {}\n"),
            Triple("yaml_indent", 3, "a:\n  b: 1\n c: 2\n"),
            Triple("yaml_syntax", 2, "a: 1\nnot a key\n"),
            Triple("yaml_tag", 2, "a: 1\nb: !!str 2\n"),
            Triple("yaml_multidoc", 2, "a: 1\n---\nb: 2\n"),
            Triple("yaml_complex_key", 1, "? a\n: b\n"),
            Triple("yaml_dup_key", 4, "services:\n  web:\n    image: a\n    image: b\n"),
            Triple("yaml_alias", 2, "a: 1\nb: *nope\n"),
            Triple("yaml_unterminated", 2, "a: 1\nb: \"abc\n"),
            Triple("yaml_too_deep", 1, "[".repeat(40) + "]".repeat(40)),
            Triple("yaml_too_many_nodes", 5, bomb.toString()),
            Triple("yaml_too_big", 1, "#".repeat(YamlCore.MAX_BYTES + 1)),
        )) {
            val p = project(text)
            assertFalse(code, p.ok)
            assertLine(p, r, code, line, null)
            assertTrue(p.services.isEmpty())
        }

        // Interpolation and env file errors.
        assertLine(project("services:\n  web:\n    image: \${IMG:?set IMG}\n"), r, "var_required", 3, null,
            mapOf("name" to "IMG", "message" to "set IMG"))
        assertLine(project("services:\n  web:\n    image: nginx:\${}\n"), r, "var_syntax", 3, null)
        assertLine(web("", files = mapOf(".env" to "A=1\nbad line\n")), r, "env_syntax", 2, null, mapOf("file" to ".env"))
        assertLine(web("env_file: db.env", files = mapOf("db.env" to "bad\n")), r, "env_syntax", 1, "web", mapOf("file" to "db.env"))
        assertLine(web("env_file: ./db.env"), r, "env_file_missing", 4, "web", mapOf("file" to "./db.env"))
        assertTrue(web("env_file:\n  - path: ./opt.env\n    required: false").ok)

        // Project shape.
        assertLine(project("name: x\n"), r, "no_services", 1, null)
        assertLine(project("services: {}\n"), r, "no_services", 1, null)
        assertLine(project("services:\n" + (1..9).joinToString("") { "  s$it:\n    image: nginx:1\n" }), r, "too_many_services", 1, null)
        assertLine(project("include:\n  - other.yaml\nservices:\n  web:\n    image: nginx:1\n"), r, "include", 1, null)

        // Service refusals.
        assertLine(project("services:\n  web:\n    build: .\n"), r, "build_only", 3, "web")
        assertLine(web("pull_policy: build"), r, "build_only", 4, "web")
        assertLine(web("volumes:\n  - /var/run/docker.sock:/var/run/docker.sock"), r, "docker_socket", 5, "web")
        assertLine(
            project("services:\n  web:\n    image: nginx:1\n    depends_on:\n      migrate:\n        condition: service_completed_successfully\n  migrate:\n    image: app:1\n"),
            r, "one_shot", 6, "migrate",
        )
        assertLine(web("extends:\n  service: base"), r, "extends", 4, "web")
        project("services:\n  a:\n    image: x:1\n    depends_on: [b]\n  b:\n    image: x:1\n    depends_on: [a]\n  c:\n    image: x:1\n    depends_on: [a]\n").let {
            assertLine(it, r, "depends_cycle", 4, "a")
            assertLine(it, r, "depends_cycle", 7, "b")
            assertTrue("c only depends on the cycle", it.lines.none { l -> l.service == "c" })
            assertEquals(listOf("a", "b", "c"), it.services.map { s -> s.name })
        }
        assertLine(web("depends_on: [nope]"), r, "depends_unknown", 4, "web", mapOf("name" to "nope"))
        assertTrue(web("depends_on:\n  nope:\n    required: false").ok)
        assertLine(project("services:\n  ___:\n    image: x:1\n"), r, "name_bad", 2, "___")
        assertLine(project("services:\n  \"my app\":\n    image: x:1\n"), r, "name_bad", 2, "my app")
        assertLine(web("container_name: \"bad name\""), r, "name_bad", 4, "web")
        assertLine(project("services:\n  web:\n    image: \"Not A Ref!\"\n"), r, "image_bad", 3, "web")
        assertLine(project("services:\n  web:\n    restart: always\n"), r, "image_bad", 2, "web")
        assertLine(web("ports: [\"abc\"]"), r, "port_bad", 4, "web")
        assertLine(web("volumes:\n  - data:/data"), r, "volume_undeclared", 5, "web", mapOf("name" to "data"))
        assertLine(web("volumes_from: [other]"), r, "volumes_from", 4, "web")
        assertLine(web("secrets: [token]", top = "secrets:\n  token:\n    environment: TOKEN\n"), r, "secret_source", 4, "web",
            mapOf("name" to "token"))
        assertLine(web("command: \"echo 'open\""), r, "command_bad", 4, "web")

        // Warnings.
        web("build: .").let { assertTrue(it.ok); assertLine(it, w, "build_ignored", 4, "web") }
        assertLine(web("privileged: true"), w, "privileged", 4, "web")
        assertTrue(web("privileged: false").lines.isEmpty())
        assertLine(web("cap_add: [NET_ADMIN]"), w, "cap_add", 4, "web")
        assertLine(web("devices:\n  - /dev/ttyUSB0:/dev/ttyUSB0"), w, "devices", 4, "web")
        assertLine(web("sysctls:\n  net.core.somaxconn: 1024"), w, "sysctls", 4, "web")
        assertLine(web("security_opt: [\"no-new-privileges:true\"]"), w, "security_opt", 4, "web")
        assertLine(web("network_mode: none"), w, "network_none", 4, "web")
        assertTrue(web("network_mode: host").lines.isEmpty())
        assertLine(web("volumes:\n  - /srv/media:/media"), w, "host_path_rerooted", 5, "web",
            mapOf("path" to "/srv/media", "to" to "files/srv/media"))
        web("volumes:\n  - /proc:/host/proc:ro").let {
            assertLine(it, w, "system_path_skipped", 5, "web", mapOf("path" to "/proc"))
            assertNoCode(it, "readonly_ignored")
            assertTrue(it.svc().binds.isEmpty())
        }
        web("deploy:\n  replicas: 3").let {
            assertLine(it, w, "replicas", 5, "web")
            assertLine(it, i, "ignored_key", 4, "web", mapOf("key" to "deploy"))
        }
        assertLine(web("scale: 2"), w, "replicas", 4, "web")

        // Info: ignored keys.
        for (body in listOf(
            "restart: always", "healthcheck:\n  test: [CMD, \"true\"]", "user: \"1000:1000\"", "labels: [a=b]",
            "logging:\n  driver: none", "deploy:\n  resources: {}", "container_name: web1", "shm_size: 128mb",
            "ulimits:\n  nofile: 1024", "init: true", "tty: true", "stdin_open: true", "stop_signal: SIGINT",
            "stop_grace_period: 1m", "cap_drop: [ALL]", "dns: [1.1.1.1]", "dns_search: [example.org]",
            "dns_opt: [use-vc]", "pull_policy: always", "mem_limit: 1g", "cpus: 0.5", "x-note: hi", "frobnicate: yes",
        )) {
            val p = web(body)
            assertTrue(body, p.ok)
            assertLine(p, i, "ignored_key", 4, "web", mapOf("key" to body.substringBefore(':')))
        }
        assertTrue("web1" in web("container_name: web1").aliases)
        project("version: \"3.8\"\nx-common: &c {}\nservices:\n  web:\n    image: nginx:1\n").let {
            assertLine(it, i, "ignored_key", 1, null, mapOf("key" to "version"))
            assertLine(it, i, "ignored_key", 2, null, mapOf("key" to "x-common"))
        }

        // Info: skipped or relaxed.
        web("volumes:\n  - /etc/localtime:/etc/localtime:ro\n  - /etc/timezone:/etc/timezone:ro").let {
            assertLine(it, i, "localtime_skipped", 5, "web")
            assertLine(it, i, "localtime_skipped", 6, "web")
            assertNoCode(it, "readonly_ignored")
            assertTrue(it.svc().binds.isEmpty())
        }
        assertLine(web("tmpfs: /run"), i, "tmpfs_skipped", 4, "web")
        assertLine(web("volumes:\n  - type: tmpfs\n    target: /cache"), i, "tmpfs_skipped", 5, "web")
        web("volumes:\n  - ./conf:/conf:ro").let {
            assertLine(it, i, "readonly_ignored", 5, "web")
            assertEquals(listOf(Bind("@data/files/conf", "/conf")), it.svc().binds)
        }
        assertLine(web("read_only: true"), i, "readonly_ignored", 4, "web")
        project("services:\n  web:\n    image: nginx:1\n  debug:\n    image: busybox:1\n    profiles: [debug]\n    build: .\n").let {
            assertTrue(it.lines.toString(), it.ok)
            assertEquals(listOf("web"), it.services.map { s -> s.name })
            assertLine(it, i, "profile_skipped", 6, "debug")
            assertFalse("debug" in it.aliases)
        }
        // Every service skipped by a profile leaves nothing to run.
        project("services:\n  web:\n    image: nginx:1\n    profiles: [prod]\n").let {
            assertFalse(it.lines.toString(), it.ok)
            assertTrue(it.services.isEmpty())
            assertLine(it, i, "profile_skipped", 4, "web")
            assertLine(it, r, "no_services", 1, null)
        }
        web("environment:\n  A: \${UNSET_X}").let {
            assertLine(it, i, "var_unset", 5, null, mapOf("name" to "UNSET_X"))
            assertEquals("", it.svc().env["A"])
        }
    }

    @Test fun neverThrows() {
        for (text in listOf("", "~", "- a\n- b\n", "services: 3\n", "services:\n  web: 3\n", "services:\n  web:\n    ports: 80\n    volumes: x\n    expose: {}\n    environment: 3\n    env_file: {}\n    depends_on: x\n    command: {a: b}\n    secrets: {}\n    extra_hosts: x\n    networks: x\n    links: x\n")) {
            val p = project(text)
            assertFalse(text, p.ok)
        }
        // Every truncation of the fixtures, cut at line ends and inside lines, gives a report.
        val env = resource("immich/env")
        for (name in listOf("immich/compose.yaml", "gitea/compose.yaml", "vaultwarden/compose.yaml")) {
            val text = resource(name)
            for (end in text.indices) if (text[end] == '\n' || end % 3 == 0) project(text.substring(0, end), mapOf(".env" to env), "arm64")
        }
        for (end in env.indices) project(resource("immich/compose.yaml"), mapOf(".env" to env.substring(0, end)), "arm64")
    }

    // ---- port assignment ----

    @Test fun assignPublishedFree() {
        val a = assign(web("ports: [\"8000:80\"]"), mapOf("nginx:1" to listOf(80)))
        assertEquals(mapOf(80 to PortAssignment(8000, 8000)), a.ports)
        assertTrue(a.lines.toString(), a.lines.isEmpty())
    }

    @Test fun assignReplacedWithOwner() {
        val a = assign(web("ports: [\"2283:2283\"]"), taken = mapOf(2283 to "Immich"))
        assertEquals(mapOf(2283 to PortAssignment(21000, 2283)), a.ports)
        assertEquals(
            listOf(Line(LEVEL_WARN, "port_replaced", 4, "web", mapOf("wanted" to "2283", "real" to "21000", "owner" to "Immich"))),
            a.lines,
        )
    }

    @Test fun assignLowAndProbe() {
        // A port below 1024 is never probed: Android refuses the bind anyway.
        val probes = ArrayList<Int>()
        assign(web("ports: [\"80:80\"]"), inUse = { probes += it; false }).let {
            assertEquals(PortAssignment(21000, 80), it.ports[80])
            assertEquals(mapOf("wanted" to "80", "real" to "21000", "owner" to ComposeCore.OWNER_LOW), it.lines.single().params)
            assertEquals(listOf(21000), probes)
        }
        assign(web("ports: [\"8000:80\"]"), inUse = { it == 8000 }).let {
            assertEquals(PortAssignment(21000, 8000), it.ports[80])
            assertEquals(mapOf("wanted" to "8000", "real" to "21000", "owner" to CustomAppsCore.OWNER_PHONE), it.lines.single().params)
        }
        // A replacement skips taken and probed ports of its range.
        assign(web("ports: [\"8000:80\"]"), taken = mapOf(8000 to "A", 21000 to "B"), inUse = { it == 21001 }).let {
            assertEquals(PortAssignment(21002, 8000), it.ports[80])
            assertEquals("A", it.lines.single().params["owner"])
        }
    }

    @Test fun assignInternalRangeReplaced() {
        // A host port inside the internal range would be refused from the tailnet: replaced, never probed.
        val p = web("ports: [\"20005:80\"]")
        val probes = ArrayList<Int>()
        assign(p, inUse = { probes += it; false }).let {
            assertEquals(mapOf(80 to PortAssignment(21000, 20005)), it.ports)
            assertEquals(
                listOf(Line(LEVEL_WARN, "port_replaced", 4, "web", mapOf("wanted" to "20005", "real" to "21000", "owner" to ComposeCore.OWNER_RESERVED))),
                it.lines,
            )
            assertEquals(listOf(21000), probes)
        }
        // A stored assignment that used it as written is evaluated again; a stored replacement stays.
        assign(p, stored = mapOf(80 to PortAssignment(20005, 20005))).let {
            assertEquals(mapOf(80 to PortAssignment(21000, 20005)), it.ports)
            assertEquals(ComposeCore.OWNER_RESERVED, it.lines.single().params["owner"])
        }
        assign(p, stored = mapOf(80 to PortAssignment(21003, 20005))).let {
            assertEquals(mapOf(80 to PortAssignment(21003, 20005)), it.ports)
            assertTrue(it.lines.isEmpty())
        }
    }

    @Test fun assignKeepsStored() {
        val p = web("ports: [\"8000:80\"]")
        assign(p, stored = mapOf(80 to PortAssignment(21003, 8000))).let {
            assertEquals(mapOf(80 to PortAssignment(21003, 8000)), it.ports)
            assertTrue(it.lines.isEmpty())
        }
        assign(p, stored = mapOf(80 to PortAssignment(8000, 8000)), taken = mapOf(8000 to "Other")).let {
            assertEquals(mapOf(80 to PortAssignment(8000, 8000)), it.ports)
            assertTrue(it.lines.isEmpty())
        }
        // A changed host port is evaluated again; a port no longer in the file is dropped.
        assign(p, stored = mapOf(80 to PortAssignment(21003, 9000), 81 to PortAssignment(21004, null))).let {
            assertEquals(mapOf(80 to PortAssignment(8000, 8000)), it.ports)
        }
        // Without a host port, and for internal ports, the stored real port stays.
        assign(web("ports: [\"80\"]\nexpose: [9000]"), stored = mapOf(80 to PortAssignment(21007, null), 9000 to PortAssignment(20005, null))).let {
            assertEquals(mapOf(80 to PortAssignment(21007, null), 9000 to PortAssignment(20005, null)), it.ports)
        }
        // A stored real port from the other range is not kept: internal ports stay refused from the tailnet.
        assign(web("expose: [9000]"), stored = mapOf(9000 to PortAssignment(21007, null))).let {
            assertEquals(mapOf(9000 to PortAssignment(20000, null)), it.ports)
        }
        assign(web("ports: [\"80\"]"), stored = mapOf(80 to PortAssignment(20005, null))).let {
            assertEquals(mapOf(80 to PortAssignment(21000, null)), it.ports)
        }
        // New ports never take a real port the module already uses.
        assign(web("ports: [\"80\", \"21000:81\"]\nexpose: [9000]"), stored = mapOf(9000 to PortAssignment(20000, null))).let {
            assertEquals(mapOf(80 to PortAssignment(21001, null), 81 to PortAssignment(21000, 21000), 9000 to PortAssignment(20000, null)), it.ports)
            assertTrue(it.lines.isEmpty())
        }
    }

    @Test fun assignInternal() {
        val p = project("services:\n  db:\n    image: postgres:16\n")
        val a = assign(p, mapOf("postgres:16" to listOf(5432)))
        assertEquals(mapOf(5432 to PortAssignment(20000, null)), a.ports)
        assertTrue(a.lines.isEmpty())
        val o = ComposeCore.toAppDefJson(composeApp(p, mapOf("postgres:16" to listOf(5432))), p, adaptations)
        assertEquals("[[5432,20000,true]]", o.service("db").getJSONArray("portMap").toString())
        // The same image port in two services is one entry; expose adds its own.
        val two = project("services:\n  a:\n    image: postgres:16\n    expose: [\"8080\"]\n  b:\n    image: postgres:16\n")
        assertEquals(
            mapOf(5432 to PortAssignment(20000, null), 8080 to PortAssignment(20001, null)),
            assign(two, mapOf("postgres:16" to listOf(5432))).ports,
        )
        // A published port is not internal, even when the image exposes it too; loopback follows the compose file.
        val pub = web("ports: [\"127.0.0.1:8080:80\"]")
        assertEquals("[[80,8080,true],[443,20000,true]]",
            translate(pub, mapOf("nginx:1" to listOf(80, 443))).service("web").getJSONArray("portMap").toString())
    }

    @Test fun exhausted() {
        val p = project("services:\n  db:\n    image: postgres:16\n")
        val a = assign(p, mapOf("postgres:16" to listOf(5432)), taken = ComposeCore.INTERNAL_RANGE.associateWith { "x" })
        assertEquals(listOf(Line(LEVEL_REFUSE, "ports_exhausted", 2, "db", mapOf("port" to "5432"))), a.lines)
        assertTrue(a.ports.isEmpty())
        // The replacement range runs out the same way.
        val b = assign(web("ports: [\"80\"]"), inUse = { it in ComposeCore.REPLACEMENT_RANGE })
        assertEquals("ports_exhausted", b.lines.single().code)
        // proot's map holds at most PortMapCore.MAX_ENTRIES ports.
        val many = web("expose: [\"9000-9015\", \"9100-9115\", \"9200-9215\", \"9300-9315\", \"9400\"]")
        assign(many).let {
            assertEquals(PortMapCore.MAX_ENTRIES, it.ports.size)
            assertEquals(listOf(Line(LEVEL_REFUSE, "ports_exhausted", 2, "web", mapOf("port" to "9400"))), it.lines)
        }
    }

    // ---- translation ----

    @Test fun translationImmich() {
        // A worker sharing the server's image, as Romm's services do.
        val compose = resource("immich/compose.yaml").replace(
            "\n  redis:\n",
            "\n  immich-worker:\n    image: ghcr.io/immich-app/immich-server:\${IMMICH_VERSION:-release}\n" +
                "    depends_on: [immich-server]\n\n  redis:\n",
        )
        val p = project(compose, mapOf(".env" to resource("immich/env")), "arm64")
        assertTrue(p.lines.toString(), p.ok)
        val server = "ghcr.io/immich-app/immich-server:release"
        val ml = "ghcr.io/immich-app/immich-machine-learning:release"
        val imagePorts = mapOf(
            server to listOf(2283), ml to listOf(3003),
            p.svc("redis").image to listOf(6379), p.svc("database").image to listOf(5432),
        )
        val app = composeApp(p, imagePorts, uiPort = 2283)
        val o = ComposeCore.toAppDefJson(app, p, adaptations)

        assertEquals("custom-test", o.getString("id"))
        assertEquals("Test", o.getString("name"))
        assertEquals("", o.getString("description"))
        assertEquals(2283, o.getInt("port"))
        assertTrue(o.getBoolean("openable"))
        assertEquals("≈ 1 MB", o.getString("size"))
        assertEquals(0, o.getJSONArray("arches").length())
        assertTrue(o.getBoolean("custom"))
        assertTrue(o.getBoolean("compose"))
        assertEquals("files", o.getString("filesDir"))
        assertEquals("true", o.getString("install"))
        assertEquals("true", o.getString("uninstall"))
        assertEquals(0, o.getJSONArray("data").length())
        assertEquals(0, o.getJSONArray("run").length())
        assertEquals(ComposeCore.hostsFile(p), o.getString("hosts"))

        // Two services, one image: one key, named after the first service using it.
        val images = o.getJSONObject("images")
        assertEquals(setOf("immich-machine-learning", "redis", "database", "immich-server"), images.keys().asSequence().toSet())
        assertEquals(app.pins.getValue(server).digest, images.getString("immich-server"))
        assertEquals("docker.io/valkey/valkey@sha256:" + "1".repeat(64), images.getString("redis"))
        assertEquals(listOf("immich-machine-learning", "redis", "database", "immich-server", "immich-worker"), o.services().map { it.getString("name") })
        assertEquals("immich-server", o.service("immich-worker").getString("image"))

        o.service("immich-server").let { s ->
            assertFalse(s.has("cmd"))
            assertFalse(s.has("run"))
            assertFalse(s.has("workdir"))
            assertFalse(s.getBoolean("sysvipc"))
            assertEquals(emptyList<String>(), s.getJSONArray("args").strings())
            assertEquals(emptyList<String>(), s.getJSONArray("wrap").strings())
            assertEquals("[[\"@data/files/library\",\"/data\"]]", s.getJSONArray("binds").toString())
        }
        val pg = adaptations.single { it.family == "postgres" }
        o.service("database").let { s ->
            assertTrue(s.getBoolean("sysvipc"))
            assertEquals(listOf("-c", "dynamic_shared_memory_type=mmap"), s.getJSONArray("args").strings())
            assertEquals(pg.wrap, s.getJSONArray("wrap").strings())
            assertEquals("postgres", s.getJSONObject("env").getString("POSTGRES_PASSWORD"))
        }
        o.service("redis").let { s ->
            assertFalse(s.getBoolean("sysvipc"))
            assertEquals(emptyList<String>(), s.getJSONArray("wrap").strings())
        }

        val portMaps = o.services().map { it.getJSONArray("portMap").toString() }.toSet()
        assertEquals(setOf("[[2283,2283,false],[3003,20000,true],[5432,20001,true],[6379,20002,true]]"), portMaps)

        val hosts = o.getString("hosts").lines()
        assertTrue(hosts.toString(), hosts.any { l -> l.split(' ').let { it[0] == "127.0.0.1" && "database" in it && "immich_postgres" in it } })
        assertEquals(listOf("::1 localhost"), hosts.filter { it.startsWith("::1 ") })

        val update = o.getJSONObject("update")
        assertEquals("oci", update.getString("kind"))
        val follow = update.getJSONObject("follow")
        assertEquals(mapOf("immich-machine-learning" to ml, "immich-server" to server),
            follow.keys().asSequence().associateWith(follow::getString))

        for (s in o.services()) {
            val binds = s.getJSONArray("binds")
            for (i in 0 until binds.length()) {
                val host = binds.getJSONArray(i).getString(0)
                assertTrue(host, host.startsWith("@data/"))
            }
        }
        // Valkey runs without a password; the database is pinned, so no db_latest.
        assertEquals(listOf(Line(LEVEL_WARN, "cache_no_password", p.svc("redis").line, "redis")), adaptLines(p))
    }

    @Test fun commandsInTranslation() {
        val p = project(
            "services:\n  a:\n    image: x:1\n    entrypoint: [\"/bin/sh\", \"-c\"]\n    command: \"echo hi\"\n    working_dir: /srv\n" +
                "  b:\n    image: x:1\n    command: npm start\n  c:\n    image: x:1\n    entrypoint: /init\n" +
                "  d:\n    image: x:1\n    volumes: [\".:/app\"]\n",
        )
        assertTrue(p.lines.toString(), p.ok)
        val o = translate(p)
        assertEquals(listOf("/bin/sh", "-c", "echo", "hi"), o.service("a").getJSONArray("run").strings())
        assertFalse(o.service("a").has("cmd"))
        assertEquals("/srv", o.service("a").getString("workdir"))
        assertEquals(listOf("npm", "start"), o.service("b").getJSONArray("cmd").strings())
        assertFalse(o.service("b").has("run"))
        assertEquals(listOf("/init"), o.service("c").getJSONArray("run").strings())
        // The project folder itself is a valid bind source.
        assertEquals("[[\"@data/files\",\"/app\"]]", o.service("d").getJSONArray("binds").toString())
        // No published port: no Open button, an empty map.
        assertEquals(0, o.getInt("port"))
        assertFalse(o.getBoolean("openable"))
        assertEquals("[]", o.service("a").getJSONArray("portMap").toString())
        assertEquals(setOf("a"), o.getJSONObject("images").keys().asSequence().toSet())
        assertEquals(listOf("a", "a", "a", "a"), o.services().map { it.getString("image") })
        assertEquals("x:1", o.getJSONObject("update").getJSONObject("follow").getString("a"))
        // A stored module without a pin or a real port it needs is not translated.
        val app = composeApp(p)
        for (broken in listOf(app.copy(pins = emptyMap()), app.copy(uiPort = 80))) {
            assertThrows(IllegalArgumentException::class.java) { ComposeCore.toAppDefJson(broken, p, adaptations) }
        }
    }

    @Test fun entrypointOverrideSkipsAdaptation() {
        val p = project("services:\n  db:\n    image: postgres:16\n    entrypoint: [docker-entrypoint.sh]\n    command: [postgres]\n")
        assertEquals(listOf(Line(LEVEL_WARN, "adapt_skipped", 2, "db")), adaptLines(p))
        assertNull(ComposeCore.adaptationFor(p.svc("db"), adaptations))
        translate(p).service("db").let { s ->
            assertFalse(s.getBoolean("sysvipc"))
            assertEquals(emptyList<String>(), s.getJSONArray("args").strings())
            assertEquals(emptyList<String>(), s.getJSONArray("wrap").strings())
            assertEquals(listOf("docker-entrypoint.sh", "postgres"), s.getJSONArray("run").strings())
        }
        // A command alone keeps the adaptation; its args follow the command.
        val q = project("services:\n  db:\n    image: docker.io/library/postgres:16\n    command: [postgres, -c, max_connections=50]\n")
        assertTrue(adaptLines(q).isEmpty())
        assertEquals("postgres", ComposeCore.adaptationFor(q.svc("db"), adaptations)?.family)
        translate(q).service("db").let { s ->
            assertTrue(s.getBoolean("sysvipc"))
            assertEquals(listOf("postgres", "-c", "max_connections=50"), s.getJSONArray("cmd").strings())
            assertEquals(listOf("-c", "dynamic_shared_memory_type=mmap"), s.getJSONArray("args").strings())
        }
        // Other images run as they are.
        assertNull(ComposeCore.adaptationFor(project("services:\n  web:\n    image: nginx:1\n").svc("web"), adaptations))
        assertNull(ComposeCore.adaptationFor(project("services:\n  db:\n    image: example.org/postgres:16\n").svc("db"), adaptations))
        assertEquals("mariadb", ComposeCore.adaptationFor(project("services:\n  db:\n    image: mysql:8\n").svc("db"), adaptations)?.family)
        assertEquals("postgres", ComposeCore.adaptationFor(
            project("services:\n  db:\n    image: pgvector/pgvector:pg16@sha256:${"a".repeat(64)}\n").svc("db"), adaptations)?.family)
    }

    @Test fun cacheWithoutPassword() {
        val p = project("services:\n  cache:\n    image: redis:7\n")
        assertEquals(listOf(Line(LEVEL_WARN, "cache_no_password", 2, "cache")), adaptLines(p))
        assertTrue(adaptLines(project("services:\n  cache:\n    image: redis:7\n    command: redis-server --requirepass s3cret\n")).isEmpty())
        assertTrue(adaptLines(project("services:\n  cache:\n    image: valkey/valkey:8\n    environment:\n      VALKEY_PASSWORD: x\n")).isEmpty())
        assertTrue(adaptLines(project("services:\n  cache:\n    image: redis:7\n    environment:\n      redis_password: x\n")).isEmpty())
        // Not a cache: no line.
        assertTrue(adaptLines(project("services:\n  db:\n    image: mariadb:11\n")).isEmpty())
    }

    @Test fun dbOnLatest() {
        for (image in listOf("postgres", "postgres:latest", "docker.io/library/mariadb")) {
            val p = project("services:\n  db:\n    image: $image\n")
            assertEquals(image, listOf(Line(LEVEL_WARN, "db_latest", 2, "db")), adaptLines(p))
        }
        for (image in listOf("postgres:16", "postgres:latest@sha256:${"b".repeat(64)}")) {
            assertTrue(image, adaptLines(project("services:\n  db:\n    image: $image\n")).isEmpty())
        }
    }

    @Test fun postgresTrustWarns() {
        val trust = "services:\n  db:\n    image: postgres:16\n    environment:\n      POSTGRES_HOST_AUTH_METHOD: trust\n"
        assertEquals(listOf(Line(LEVEL_WARN, "db_trust", 2, "db")), adaptLines(project(trust)))
        assertTrue(adaptLines(project(trust.replace("trust\n", "scram-sha-256\n"))).isEmpty())
        // The wrap keeps trust, so the warning holds; without the adaptation only adapt_skipped is reported.
        assertTrue(adaptations.single { it.family == "postgres" }.wrap[2].contains("\"\${POSTGRES_HOST_AUTH_METHOD:-}\" != trust"))
        assertEquals(listOf("adapt_skipped"), adaptLines(project(trust + "    entrypoint: [docker-entrypoint.sh]\n")).map { it.code })
        // Only the PostgreSQL family reads that variable.
        assertTrue(adaptLines(project("services:\n  db:\n    image: mariadb:11\n    environment:\n      POSTGRES_HOST_AUTH_METHOD: trust\n")).isEmpty())
    }

    @Test fun extraHosts() {
        val p = web("extra_hosts:\n  - \"host.docker.internal:host-gateway\"\n  - \"nas=192.168.1.5\"\ncontainer_name: site")
        val lines = ComposeCore.hostsFile(p).lines()
        assertTrue(lines.toString(), "127.0.0.1 host.docker.internal" in lines)
        assertTrue(lines.toString(), "192.168.1.5 nas" in lines)
        assertTrue(lines.toString(), "127.0.0.1 localhost" in lines)
        assertTrue(lines.toString(), "::1 localhost" in lines)
        assertTrue(lines.toString(), "127.0.0.1 web site" in lines)
        // Aliases are on 127.0.0.1 only: ::1 carries localhost alone.
        assertEquals(listOf("::1 localhost"), lines.filter { it.startsWith("::1 ") })
        assertTrue(ComposeCore.hostsFile(p).endsWith("\n"))
        // Long alias lists are split, so musl's 512-byte line buffer reads every name.
        val names = (1..8).map { "s$it-" + "x".repeat(60) }
        val big = project("services:\n" + names.joinToString("") { "  $it:\n    image: x:1\n    hostname: h$it\n" })
        val hostLines = ComposeCore.hostsFile(big).lines().filter { it.isNotEmpty() }
        assertTrue(hostLines.all { it.length < 512 })
        assertEquals(big.aliases, hostLines.filter { it.startsWith("127.0.0.1 ") }.flatMap { it.split(' ').drop(1) }.toSet() - "localhost")
        assertEquals(listOf("::1 localhost"), hostLines.filter { it.startsWith("::1 ") })
    }

    @Test fun adaptationsAssetParses() {
        assertEquals(listOf("postgres", "mariadb", "redis", "gitea"), adaptations.map { it.family })
        for (a in adaptations) for (repo in a.repos) {
            assertEquals(repo, ComposeCore.repository(repo))
            // Written with the registry, as repository() gives it (docker.gitea.com/gitea has one path part).
            assertTrue(repo, '.' in repo.substringBefore('/') && '/' in repo)
        }
        assertTrue(adaptations.filter { it.family != "gitea" }.all { it.database && it.env.isEmpty() })
        val pg = adaptations[0]
        assertTrue(pg.sysvipc)
        assertEquals(listOf("-c", "dynamic_shared_memory_type=mmap"), pg.args)
        assertEquals(listOf("/bin/sh", "-ec"), pg.wrap.take(2))
        assertEquals("sh", pg.wrap[3])
        assertTrue(pg.wrap[2].trimEnd().endsWith("exec \"\$@\""))
        assertTrue("docker.io/tensorchord/pgvecto-rs" in pg.repos)
        val maria = adaptations[1]
        assertFalse(maria.sysvipc)
        assertEquals(listOf("--innodb-use-native-aio=0", "--skip-name-resolve"), maria.args)
        assertEquals(4, maria.wrap.size)
        assertTrue(maria.wrap[2].contains("IF(@@hostname='localhost','',@@hostname)"))
        val redis = adaptations[2]
        assertTrue(redis.cache)
        assertTrue(redis.args.isEmpty() && redis.wrap.isEmpty() && !redis.sysvipc)
        assertEquals(listOf("docker.io/library/redis", "docker.io/valkey/valkey"), redis.repos)
        assertEquals(listOf("docker.io/library/postgres", "docker.io/library/redis", "ghcr.io/x/y", "localhost:5000/a"),
            listOf("postgres:16", "docker.io/redis@sha256:${"c".repeat(64)}", "ghcr.io/x/y:1", "localhost:5000/a").map(ComposeCore::repository))
    }

    @Test fun adaptationEnv() {
        val list = ComposeCore.parseAdaptations(
            """[{"family": "x", "repos": ["docker.io/library/x"], "env": {"B": "2", "A": "1"}},
                {"family": "y", "repos": ["docker.io/library/y"]}]""",
        )
        assertEquals(listOf("A" to "1", "B" to "2"), list[0].env.toList())
        assertEquals(emptyMap<String, String>(), list[1].env)
        assertTrue(list.all { it.database })
        // Not a map of variable names to strings: the asset is refused.
        for (bad in listOf("""{"B": 2}""", """{"": "x"}""", """{"A=B": "x"}""", """{"1A": "x"}""", "[]", "null")) {
            assertThrows(bad, Exception::class.java) {
                ComposeCore.parseAdaptations("""[{"family": "x", "repos": ["docker.io/library/x"], "env": $bad}]""")
            }
        }
        // Under the compose file's env: its value wins; the adaptation's names come first, sorted.
        val p = project("services:\n  x:\n    image: x:1\n    environment:\n      D: user\n      B: mine\n")
        assertEquals(listOf("A" to "1", "B" to "mine", "D" to "user"), ComposeCore.serviceEnv(p.svc("x"), list).toList())
        val e = ComposeCore.toAppDefJson(composeApp(p), p, list).service("x").getJSONObject("env")
        assertEquals(mapOf("A" to "1", "B" to "mine", "D" to "user"), e.keys().asSequence().associateWith(e::getString))
        assertEquals(ComposeCore.toAppDefJson(composeApp(p), p, list).toString(), ComposeCore.toAppDefJson(composeApp(p), p, list).toString())
        // A skipped adaptation (the entrypoint is overridden) adds no env; neither does an unknown image.
        val q = project("services:\n  x:\n    image: x:1\n    entrypoint: [run]\n    environment:\n      C: user\n")
        assertEquals(mapOf("C" to "user"), ComposeCore.serviceEnv(q.svc("x"), list))
        assertEquals(mapOf("C" to "user"), ComposeCore.serviceEnv(web("environment:\n  C: user").svc(), list))
    }

    @Test fun giteaGitConfig() {
        // proot's --link2symlink turns git's link() into a symlink into receive-pack's quarantine, which
        // is deleted after the push: every pushed object dangles ("bad pack"). Gitea writes [git.config]
        // into the gitconfig its git commands use, so objects are renamed into place instead.
        val key = "GITEA__git_0X2E_config__core_0X2E_createObject"
        val gitea = adaptations.single { it.family == "gitea" }
        assertEquals(mapOf(key to "rename"), gitea.env)
        assertFalse(gitea.sysvipc || gitea.cache || gitea.database)
        assertTrue(gitea.args.isEmpty() && gitea.wrap.isEmpty())
        for (image in listOf(
            "gitea/gitea:1.24", "docker.io/gitea/gitea:1.24-rootless", "docker.gitea.com/gitea:28.4.0",
            "codeberg.org/forgejo/forgejo:18", "codeberg.org/forgejo/forgejo:18-rootless", "data.forgejo.org/forgejo/forgejo:18",
        )) {
            val p = project("services:\n  server:\n    image: $image\n")
            assertEquals(image, "gitea", ComposeCore.adaptationFor(p.svc("server"), adaptations)?.family)
            translate(p).service("server").let { s ->
                assertEquals(image, "rename", s.getJSONObject("env").getString(key))
                assertFalse(s.getBoolean("sysvipc"))
                assertEquals(emptyList<String>(), s.getJSONArray("args").strings())
                assertEquals(emptyList<String>(), s.getJSONArray("wrap").strings())
            }
            // No report line of its own: the service is only marked adapted.
            assertTrue(image, adaptLines(p).isEmpty())
        }
        // Gitea is not a database: following latest gets no db_latest line.
        for (image in listOf("gitea/gitea:latest", "gitea/gitea")) {
            assertTrue(image, adaptLines(project("services:\n  server:\n    image: $image\n")).isEmpty())
        }
        // The compose file's own value wins.
        val own = project("services:\n  server:\n    image: gitea/gitea:1\n    environment:\n      $key: link\n      USER_UID: \"1000\"\n")
        assertEquals(mapOf(key to "link", "USER_UID" to "1000"), ComposeCore.serviceEnv(own.svc("server"), adaptations))
        // Other images from those registries are not Gitea.
        assertNull(ComposeCore.adaptationFor(project("services:\n  r:\n    image: codeberg.org/forgejo/runner:6\n").svc("r"), adaptations))
        assertNull(ComposeCore.adaptationFor(project("services:\n  r:\n    image: docker.gitea.com/act_runner:0.2\n").svc("r"), adaptations))
    }

    @Test fun sizeLabels() {
        assertEquals("≈ 520 MB", ComposeCore.sizeLabel(545259520))
        assertEquals("≈ 1.9 GB", ComposeCore.sizeLabel(2040109466))
        assertEquals("≈ 1 MB", ComposeCore.sizeLabel(0))
        assertEquals("≈ 1023 MB", ComposeCore.sizeLabel((1L shl 30) - 1))
        assertEquals("≈ 1.0 GB", ComposeCore.sizeLabel(1L shl 30))
    }

    @Test fun staleDirs() {
        assertEquals(
            listOf("custom-imm-old"),
            ComposeCore.staleImageDirs("custom-imm", setOf("server", "database"), listOf("custom-imm-server", "custom-imm-old", "custom-other-x")),
        )
        // A partial pull belongs to its key.
        assertEquals(
            listOf("custom-imm-gone.partial"),
            ComposeCore.staleImageDirs("custom-imm", setOf("server"), listOf("custom-imm-server.partial", "custom-imm-gone.partial", "custom-immich-server")),
        )
    }

    /** Runs every other test in this class, then checks that each code they produced is in CODES. */
    @Test fun codesComplete() {
        for (m in javaClass.declaredMethods) {
            if (m.isAnnotationPresent(Test::class.java) && m.name != "codesComplete") m.invoke(this)
        }
        assertTrue(seen.size > 40)
        assertEquals(emptySet<String>(), seen - ComposeCore.CODES)
    }

    @Test fun internalPortsCannotBePickedOutsideCompose() {
        val r = ComposeCore.INTERNAL_RANGE
        assertFalse(ComposeCore.internalPortPicked(r.first - 1))
        assertTrue(ComposeCore.internalPortPicked(r.first))
        assertTrue(ComposeCore.internalPortPicked(r.last))
        assertFalse(ComposeCore.internalPortPicked(r.last + 1))
        assertEquals(19999 to 21000, r.first - 1 to r.last + 1)
        // A port the saved settings already use is kept: existing settings are left alone.
        assertFalse(ComposeCore.internalPortPicked(20500, current = 20500))
        assertTrue(ComposeCore.internalPortPicked(20501, current = 20500))
        assertTrue(ComposeCore.internalPortPicked(20500, current = 8080))
    }
}
