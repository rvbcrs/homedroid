package dev.homedroid

import dev.homedroid.ComposeCore.Bind
import dev.homedroid.ComposeCore.LEVEL_INFO
import dev.homedroid.ComposeCore.LEVEL_REFUSE
import dev.homedroid.ComposeCore.LEVEL_WARN
import dev.homedroid.ComposeCore.Port
import dev.homedroid.ComposeCore.ok
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
        web("entrypoint: []").svc().let {
            assertEquals(emptyList<String>(), it.entrypoint)
            assertNull(it.command)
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
        // An anonymous volume keeps the image's own folder: no bind, no line.
        vol("/app/node_modules").also { all += it }.let { assertTrue(it.lines.isEmpty()); assertTrue(it.svc().binds.isEmpty()) }
        all.forEach(::assertInsideData)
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

    /** Runs every other test in this class, then checks that each code they produced is in CODES. */
    @Test fun codesComplete() {
        for (m in javaClass.declaredMethods) {
            if (m.isAnnotationPresent(Test::class.java) && m.name != "codesComplete") m.invoke(this)
        }
        assertTrue(seen.size > 40)
        assertEquals(emptySet<String>(), seen - ComposeCore.CODES)
    }
}
