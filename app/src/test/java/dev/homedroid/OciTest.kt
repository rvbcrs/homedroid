package dev.homedroid

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.security.MessageDigest

class OciTest {
    @get:Rule val tmp = TemporaryFolder()

    @Test fun writeMetaAndInstalledRefHandleValidMissingAndInvalidFiles() {
        val dir = tmp.newFolder("rootfs")
        assertNull(Oci.installedRef(dir))

        val ref = "ghcr.io/seerr-team/seerr:v3.5.2"
        Oci.writeMeta(dir, ref, "sha256:deadbeef")
        assertEquals(ref, Oci.installedRef(dir))
        val meta = JSONObject(File(dir, Oci.META_FILE).readText())
        assertEquals("sha256:deadbeef", meta.getString("digest"))

        File(dir, Oci.META_FILE).writeText("""{"ref":""}""")
        assertNull(Oci.installedRef(dir))

        File(dir, Oci.META_FILE).writeText("{not json")
        assertNull(Oci.installedRef(dir))
    }

    @Test fun imageConfigReadsAlongsideMetaAndIsUpToDateRequiresBoth() {
        val dir = tmp.newFolder("img")
        val ref = "ghcr.io/immich-app/immich-server:v3.2.4"

        // Missing config -> not up to date even if meta exists.
        Oci.writeMeta(dir, ref, "sha256:1234")
        assertFalse(Oci.isUpToDate(dir, ref))

        // Config present alongside meta -> ImageConfig reads cleanly and isUpToDate checks exact ref.
        File(dir, Oci.CONFIG_FILE).writeText(
            """{"Entrypoint":["/bin/start"],"Cmd":["--port","2283"],"Env":["PORT=2283"],"WorkingDir":"/app"}"""
        )
        val cfg = ImageConfig.read(dir)
        assertNotNull(cfg)
        assertEquals(listOf("/bin/start"), cfg!!.entrypoint)
        assertEquals(listOf("--port", "2283"), cfg.cmd)
        assertEquals(mapOf("PORT" to "2283"), cfg.env)
        assertEquals("/app", cfg.workdir)

        assertTrue(Oci.isUpToDate(dir, ref))
        assertFalse(Oci.isUpToDate(dir, "ghcr.io/immich-app/immich-server:v3.3.0"))

        // Legacy install without META_FILE -> never treated as up to date.
        File(dir, Oci.META_FILE).delete()
        assertFalse(Oci.isUpToDate(dir, ref))
    }

    @Test fun archForMapsSupportedAbisAndRejectsUnknown() {
        assertEquals("arm64", Oci.archFor(File("/data/app/lib/arm64")))
        assertEquals("arm", Oci.archFor(File("/data/app/lib/arm")))
        assertEquals("amd64", Oci.archFor(File("/data/app/lib/x86_64")))
        assertThrows(IOException::class.java) { Oci.archFor(File("/data/app/lib/mips")) }
    }

    @Test fun extractLayerSupportsZstdStreamsAndVerifiesDigest() {
        val rawBytes = "hello-zstd-tar-payload".toByteArray()
        val digest = "sha256:" + MessageDigest.getInstance("SHA-256").digest(rawBytes)
            .joinToString("") { "%02x".format(it) }
        var extracted = ""
        Oci.extractLayer(
            raw = ByteArrayInputStream(rawBytes),
            mediaType = "application/vnd.oci.image.layer.v1.tar+zstd",
            expectedDigest = digest,
            extractTar = { input ->
                // Simulate Tar stopping before trailing padding; close() drains the rest.
                val buf = ByteArray(5)
                val n = input.read(buf)
                extracted = String(buf, 0, n)
            },
            zstd = { input ->
                object : FilterInputStream(input) {
                    override fun close() {
                        val rest = ByteArray(64)
                        while (`in`.read(rest) >= 0) Unit
                    }
                }
            },
        )
        assertEquals("hello", extracted)
    }

    @Test fun extractLayerRejectsMissingOrFailingZstdAndCorruptDigest() {
        val rawBytes = "payload".toByteArray()
        val digest = "sha256:" + MessageDigest.getInstance("SHA-256").digest(rawBytes)
            .joinToString("") { "%02x".format(it) }

        assertThrows(IOException::class.java) {
            Oci.extractLayer(
                raw = ByteArrayInputStream(rawBytes),
                mediaType = "application/vnd.oci.image.layer.v1.tar+zstd",
                expectedDigest = digest,
                extractTar = {},
                zstd = null,
            )
        }

        assertThrows(IOException::class.java) {
            Oci.extractLayer(
                raw = ByteArrayInputStream(rawBytes),
                mediaType = "application/vnd.oci.image.layer.v1.tar+zstd",
                expectedDigest = "sha256:" + "0".repeat(64),
                extractTar = { it.readBytes() },
                zstd = { input -> object : FilterInputStream(input) { override fun close() {} } },
            )
        }

        assertThrows(IOException::class.java) {
            Oci.extractLayer(
                raw = ByteArrayInputStream(rawBytes),
                mediaType = "application/vnd.oci.image.layer.v1.tar+zstd",
                expectedDigest = digest,
                extractTar = { it.readBytes() },
                zstd = { input ->
                    object : FilterInputStream(input) {
                        override fun close(): Unit = throw IOException("zstd exited with 1")
                    }
                },
            )
        }
    }

    @Test fun pickManifestMatchesPlatform() {
        val index = JSONObject("""{"manifests":[
          {"digest":"sha256:amd","platform":{"os":"linux","architecture":"amd64"}},
          {"digest":"sha256:arm6","platform":{"os":"linux","architecture":"arm","variant":"v6"}},
          {"digest":"sha256:arm7","platform":{"os":"linux","architecture":"arm","variant":"v7"}},
          {"digest":"sha256:att","platform":{"os":"unknown","architecture":"unknown"}},
          {"digest":"sha256:arm64","platform":{"os":"linux","architecture":"arm64"}}]}""")
        assertEquals("sha256:arm64", Oci.pickManifest(index, "arm64"))
        assertEquals("sha256:arm7", Oci.pickManifest(index, "arm"))
        assertNull(Oci.pickManifest(index, "riscv64"))
        assertNull(Oci.pickManifest(JSONObject("""{"manifests":[{"digest":"sha256:x"}]}"""), "arm64"))
    }

    @Test fun pickManifestTreatsArmWithoutVariantAsV7() {
        val index = JSONObject("""{"manifests":[
          {"digest":"sha256:arm6","platform":{"os":"linux","architecture":"arm","variant":"v6"}},
          {"digest":"sha256:armx","platform":{"os":"linux","architecture":"arm"}}]}""")
        assertEquals("sha256:armx", Oci.pickManifest(index, "arm"))
    }

    @Test fun aSingleManifestImageMustBeForThisPhonesCpu() {
        fun code(config: String, arch: String) =
            try { Oci.checkConfigArch(JSONObject(config), arch, "example/app:1"); "" } catch (e: Oci.InspectError) { e.code }
        assertEquals("", code("""{"os":"linux","architecture":"arm64","config":{}}""", "arm64"))
        assertEquals("", code("""{"os":"linux","architecture":"amd64"}""", "amd64"))
        assertEquals("no_arch", code("""{"os":"linux","architecture":"amd64"}""", "arm64"))
        assertEquals("no_arch", code("""{"os":"linux","architecture":"arm64"}""", "amd64"))
        assertEquals("no_arch", code("""{"os":"windows","architecture":"amd64"}""", "amd64"))
        // The variant rule of an index applies: arm means v7, and arm without a variant counts as v7.
        assertEquals("", code("""{"os":"linux","architecture":"arm","variant":"v7"}""", "arm"))
        assertEquals("", code("""{"os":"linux","architecture":"arm"}""", "arm"))
        assertEquals("no_arch", code("""{"os":"linux","architecture":"arm","variant":"v6"}""", "arm"))
        assertEquals("", code("""{"os":"linux","architecture":"arm64","variant":"v8"}""", "arm64"))
        // A config that names no CPU is let through rather than breaking an unusual image.
        assertEquals("", code("""{"config":{}}""", "arm64"))
        assertEquals("", code("""{"os":"linux","architecture":""}""", "arm64"))
    }

    @Test fun boundedErrorMapsHttpStatusToInspectCodes() {
        fun code(status: Int, hasToken: Boolean = false) = Oci.boundedError(status, "lib/app", hasToken)?.code
        for (ok in listOf(200, 301, 302, 303, 307, 308)) assertNull("$ok", code(ok))
        assertNull(code(401))                       // first 401: token round
        assertEquals("auth_required", code(401, hasToken = true))
        assertEquals("auth_required", code(403))
        assertEquals("not_found", code(404))
        for (s in listOf(429, 500, 502, 503, 504)) assertEquals("$s", "try_later", code(s))
        for (s in listOf(400, 418)) assertEquals("$s", "network", code(s))
    }

    @Test fun imageInfoReadsPortsVolumesEnvAndSize() {
        val manifest = JSONObject("""{"layers":[{"size":104857600},{"size":83886080}]}""")
        val config = JSONObject("""{"ExposedPorts":{"8080/tcp":{},"53/udp":{},"3001/tcp":{},"9000":{}},
          "Volumes":{"/data":{},"/app/config":{}},"Env":["PATH=/bin","A=b=c","EMPTY"],
          "Entrypoint":["/init"],"Cmd":["run"]}""")
        val info = Oci.imageInfo(manifest, config)
        assertEquals(listOf(3001, 8080, 9000), info.ports)
        assertEquals(listOf("/app/config", "/data"), info.volumes)
        assertEquals(mapOf("PATH" to "/bin", "A" to "b=c", "EMPTY" to ""), info.env)
        assertEquals(listOf("/init"), info.entrypoint); assertEquals(listOf("run"), info.cmd)
        assertEquals(188743680L, info.bytes); assertEquals("≈ 180 MB", info.size)
    }

    @Test fun imageInfoToleratesMissingAndNullMembers() {
        for (cfg in listOf("{}", """{"ExposedPorts":null,"Volumes":null,"Env":null,"Entrypoint":null,"Cmd":null}""",
            """{"ExposedPorts":{"53/udp":{}}}""")) {
            val info = Oci.imageInfo(JSONObject("{}"), JSONObject(cfg))
            assertEquals(cfg, emptyList<Int>(), info.ports); assertEquals(emptyList<String>(), info.volumes)
            assertEquals(emptyMap<String, String>(), info.env); assertEquals("≈ 1 MB", info.size)
        }
    }

    @Test fun hasEnvSeesFilesAndSymlinksButNotAnEmptyRootfs() {
        val real = tmp.newFolder("real"); File(real, "usr/bin").mkdirs(); File(real, "usr/bin/env").writeText("")
        assertTrue(Oci.hasEnv(real))
        val linked = tmp.newFolder("linked"); File(linked, "usr/bin").mkdirs()
        java.nio.file.Files.createSymbolicLink(File(linked, "usr/bin/env").toPath(), java.nio.file.Paths.get("/bin/busybox"))
        assertTrue(Oci.hasEnv(linked))          // absolute guest link: dangling on the host, valid in the image
        assertFalse(Oci.hasEnv(tmp.newFolder("scratch")))
    }

    private val shim = "#!/bin/sh\nexec \"\$@\"\n"

    /** An unpacked image with `/bin/sh` and, at [setpriv] (relative), a fake `setpriv` binary. */
    private fun rootfs(name: String, setpriv: String? = "usr/bin/setpriv", sh: Boolean = true): File {
        val root = tmp.newFolder(name)
        File(root, "bin").mkdirs(); File(root, "usr/bin").mkdirs()
        if (sh) File(root, "bin/sh").writeText("ELF sh")
        if (setpriv != null) File(root, setpriv).apply { writeBytes(byteArrayOf(0x7f, 'E'.code.toByte(), 1, 2, 3)); setExecutable(true, false) }
        return root
    }

    @Test fun writeShimsReplacesSetprivAndKeepsTheImagesOwnBesideIt() {
        val root = rootfs("img")
        val original = File(root, "usr/bin/setpriv").readBytes()
        assertEquals(listOf("usr/bin/setpriv"), Oci.writeShims(root, shim))
        val target = File(root, "usr/bin/setpriv")
        assertEquals(shim, target.readText())
        assertTrue(target.canExecute())
        val real = File(root, "usr/bin/setpriv.homedroid-real")
        assertArrayEquals(original, real.readBytes())
        assertTrue(real.canExecute())
    }

    @Test fun writeShimsTwiceChangesNothing() {
        val root = rootfs("img")
        val original = File(root, "usr/bin/setpriv").readBytes()
        Oci.writeShims(root, shim)
        assertEquals(emptyList<String>(), Oci.writeShims(root, shim))
        assertEquals(shim, File(root, "usr/bin/setpriv").readText())
        assertArrayEquals(original, File(root, "usr/bin/setpriv.homedroid-real").readBytes())
        assertEquals(listOf("setpriv", "setpriv.homedroid-real"), File(root, "usr/bin").list()!!.sorted())
    }

    @Test fun aNewerShimReplacesTheOldOneButNeverTheKeptOriginal() {
        val root = rootfs("img")
        val original = File(root, "usr/bin/setpriv").readBytes()
        Oci.writeShims(root, shim)
        val newer = shim + "# v2\n"
        assertEquals(listOf("usr/bin/setpriv"), Oci.writeShims(root, newer))
        assertEquals(newer, File(root, "usr/bin/setpriv").readText())
        assertArrayEquals(original, File(root, "usr/bin/setpriv.homedroid-real").readBytes())
    }

    @Test fun writeShimsNeedsTheImagesShell() {
        val root = rootfs("nosh", sh = false)
        assertEquals(emptyList<String>(), Oci.writeShims(root, shim))
        assertFalse(File(root, "usr/bin/setpriv.homedroid-real").exists())
        assertNotEquals(shim, File(root, "usr/bin/setpriv").readText())
    }

    @Test fun aShellSymlinkCounts() {
        val root = rootfs("alpine", setpriv = "bin/setpriv", sh = false)
        java.nio.file.Files.createSymbolicLink(File(root, "bin/sh").toPath(), java.nio.file.Paths.get("/bin/busybox"))
        assertEquals(listOf("bin/setpriv"), Oci.writeShims(root, shim))
    }

    @Test fun withoutSetprivNothingIsReplaced() {
        val root = rootfs("plain", setpriv = null)
        assertEquals(emptyList<String>(), Oci.writeShims(root, shim))
        assertEquals(listOf("sh"), File(root, "bin").list()!!.toList())
        assertEquals(emptyList<String>(), File(root, "usr/bin").list()!!.toList())
    }

    @Test fun bothSetprivPathsAreReplacedWhenBothAreFiles() {
        val root = rootfs("split")
        File(root, "bin/setpriv").writeText("other")
        assertEquals(listOf("usr/bin/setpriv", "bin/setpriv"), Oci.writeShims(root, shim))
        assertEquals("other", File(root, "bin/setpriv.homedroid-real").readText())
    }

    @Test fun aMergedUsrImageGetsOneShimThroughUsrBin() {
        val root = tmp.newFolder("merged")
        File(root, "usr/bin").mkdirs()
        File(root, "usr/bin/sh").writeText("ELF sh")
        File(root, "usr/bin/setpriv").writeText("ELF setpriv")
        java.nio.file.Files.createSymbolicLink(File(root, "bin").toPath(), java.nio.file.Paths.get("usr/bin"))
        assertEquals(listOf("usr/bin/setpriv"), Oci.writeShims(root, shim))
        assertEquals(shim, File(root, "bin/setpriv").readText())   // same file, through the link
    }

    @Test fun aSymlinkedSetprivIsNeverFollowedOutOfTheImage() {
        val outside = tmp.newFile("host-file").apply { writeText("host data") }
        val root = rootfs("evil", setpriv = null)
        java.nio.file.Files.createSymbolicLink(File(root, "usr/bin/setpriv").toPath(), outside.toPath())
        assertEquals(emptyList<String>(), Oci.writeShims(root, shim))
        assertEquals("host data", outside.readText())
        assertTrue(java.nio.file.Files.isSymbolicLink(File(root, "usr/bin/setpriv").toPath()))
        assertFalse(File(root, "usr/bin/setpriv.homedroid-real").exists())
        assertEquals(listOf("host-file"), tmp.root.list()!!.filter { it.startsWith("host-file") })
    }

    @Test fun aKeptOriginalNameTheImageMadeALinkIsNeverWrittenThrough() {
        val outside = tmp.newFile("host-real").apply { writeText("host data") }
        val root = rootfs("planted")
        java.nio.file.Files.createSymbolicLink(File(root, "usr/bin/setpriv.homedroid-real").toPath(), outside.toPath())
        assertEquals(listOf("usr/bin/setpriv"), Oci.writeShims(root, shim))
        assertEquals("host data", outside.readText())
        assertTrue(java.nio.file.Files.isSymbolicLink(File(root, "usr/bin/setpriv.homedroid-real").toPath()))
    }

    @Test fun aSymlinkedFolderOnTheWayIsNeverFollowedOutOfTheImage() {
        val outside = tmp.newFolder("host-bin")
        File(outside, "setpriv").writeText("host setpriv")
        val root = tmp.newFolder("evil-dir")
        File(root, "bin").mkdirs(); File(root, "bin/sh").writeText("ELF sh")
        File(root, "usr").mkdirs()
        java.nio.file.Files.createSymbolicLink(File(root, "usr/bin").toPath(), outside.toPath())
        assertEquals(emptyList<String>(), Oci.writeShims(root, shim))
        assertEquals(listOf("setpriv"), outside.list()!!.toList())
        assertEquals("host setpriv", File(outside, "setpriv").readText())
    }

    @Test fun digestOf() {
        assertEquals("sha256:ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", Oci.digestOf("abc".toByteArray()))
        assertEquals("sha256:e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", Oci.digestOf(ByteArray(0)))
    }

    @Test fun pinnedRef() {
        val d = "sha256:" + "a".repeat(64)
        assertEquals("ghcr.io/a/b@$d", Oci.pinnedRef("ghcr.io/a/b:release", d))
        assertEquals("postgres@$d", Oci.pinnedRef("postgres", d))
        // A registry port is not a tag, and a written digest gives way to the new one.
        assertEquals("localhost:5000/team/app@$d", Oci.pinnedRef("localhost:5000/team/app:1", d))
        assertEquals("localhost:5000/app@$d", Oci.pinnedRef("localhost:5000/app", d))
        assertEquals("postgres@$d", Oci.pinnedRef("postgres:16@sha256:" + "b".repeat(64), d))
    }

    @Test fun resolveKeepsAWrittenDigestWithoutAskingTheRegistry() {
        val d = "sha256:" + "c".repeat(64)
        // No network in unit tests: a request would fail with "network".
        assertEquals("postgres@$d", Oci("arm64").resolve("postgres@$d"))
        assertEquals("ghcr.io/a/b@$d", Oci("arm64").resolve("ghcr.io/a/b@$d"))
        for (bad in listOf("", "a b:1", "x\n:1")) {
            val code = try { Oci("arm64").resolve(bad); "" } catch (e: Oci.InspectError) { e.code }
            assertEquals(bad, "ref_bad", code)
        }
    }

    @Test fun aPullsUnfinishedFolderSitsBesideTheImage() {
        val dest = File(tmp.root, "images/custom-kuma-server")
        val partial = Oci.partialDir(dest)
        assertEquals(dest.parentFile, partial.parentFile)
        assertEquals("custom-kuma-server.partial", partial.name)
        assertNotEquals(dest, partial)
    }
    // ---- resolve: HEAD first ----

    /** A registry on loopback; [handler] gets each request (method, path, headers) and answers it. */
    private class FakeRegistry(val handler: (com.sun.net.httpserver.HttpExchange) -> Unit) : AutoCloseable {
        val requests = java.util.Collections.synchronizedList(ArrayList<String>())
        val accepts = java.util.Collections.synchronizedList(ArrayList<String?>())
        val auths = java.util.Collections.synchronizedList(ArrayList<String?>())
        val agents = java.util.Collections.synchronizedList(ArrayList<String?>())
        private val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getLoopbackAddress(), 0), 0)
        val host get() = "127.0.0.1:${server.address.port}"
        init {
            server.createContext("/") { ex ->
                requests += "${ex.requestMethod} ${ex.requestURI.path}"
                accepts += ex.requestHeaders.getFirst("Accept")
                auths += ex.requestHeaders.getFirst("Authorization")
                agents += ex.requestHeaders.getFirst("User-Agent")
                handler(ex)
                ex.close()
            }
            server.start()
        }
        override fun close() = server.stop(0)
    }

    private fun com.sun.net.httpserver.HttpExchange.reply(code: Int, body: ByteArray = ByteArray(0), vararg headers: Pair<String, String>) {
        headers.forEach { (k, v) -> responseHeaders.add(k, v) }
        // A HEAD answer has no body, whatever its length says.
        sendResponseHeaders(code, if (requestMethod == "HEAD") -1L else if (body.isEmpty()) -1L else body.size.toLong())
        if (requestMethod != "HEAD" && body.isNotEmpty()) responseBody.write(body)
    }

    private val manifestBody = """{"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[]}""".toByteArray()
    private val manifestDigest = Oci.digestOf(manifestBody)

    @Test fun resolveTakesTheDigestFromAHeadResponseWithoutReadingTheManifest() {
        FakeRegistry { ex -> ex.reply(200, manifestBody, "Docker-Content-Digest" to manifestDigest) }.use { reg ->
            val pinned = Oci("arm64", scheme = "http").resolve("${reg.host}/app/img:release")
            assertEquals("${reg.host}/app/img@$manifestDigest", pinned)
            assertEquals(listOf("HEAD /v2/app/img/manifests/release"), reg.requests)
            assertTrue(reg.accepts.single()!!.contains("application/vnd.oci.image.index.v1+json"))
        }
    }

    @Test fun resolveFallsBackToGetWhenHeadIsRefusedOrHasNoUsableDigest() {
        val cases = mapOf<String, (com.sun.net.httpserver.HttpExchange) -> Unit>(
            "405" to { ex -> if (ex.requestMethod == "HEAD") ex.reply(405) else ex.reply(200, manifestBody) },
            "404" to { ex -> if (ex.requestMethod == "HEAD") ex.reply(404) else ex.reply(200, manifestBody) },
            "no header" to { ex -> ex.reply(200, manifestBody) },
            "not a digest" to { ex -> ex.reply(200, manifestBody, "Docker-Content-Digest" to "sha256:abc") },
            "another algorithm" to { ex -> ex.reply(200, manifestBody, "Docker-Content-Digest" to "sha512:" + "a".repeat(64)) },
        )
        for ((name, handler) in cases) FakeRegistry(handler).use { reg ->
            val pinned = Oci("arm64", scheme = "http").resolve("${reg.host}/app/img:release")
            assertEquals(name, "${reg.host}/app/img@$manifestDigest", pinned)
            assertEquals(name, listOf("HEAD /v2/app/img/manifests/release", "GET /v2/app/img/manifests/release"), reg.requests)
            assertEquals(name, reg.accepts[0], reg.accepts[1])
        }
    }

    @Test fun resolveStillMapsAMissingTagAndANonManifestPage() {
        FakeRegistry { ex -> ex.reply(404) }.use { reg ->
            val e = try { Oci("arm64", scheme = "http").resolve("${reg.host}/app/img:gone"); null } catch (e: Oci.InspectError) { e }
            assertEquals("not_found", e?.code)
            assertEquals(listOf("HEAD /v2/app/img/manifests/gone", "GET /v2/app/img/manifests/gone"), reg.requests)
        }
        FakeRegistry { ex -> ex.reply(200, "<html>".toByteArray()) }.use { reg ->
            val e = try { Oci("arm64", scheme = "http").resolve("${reg.host}/app/img:x"); null } catch (e: Oci.InspectError) { e }
            assertEquals("network", e?.code)
        }
    }

    @Test fun resolveAsksForATokenOnceAndKeepsItForTheFallback() {
        lateinit var realm: String
        FakeRegistry { ex ->
            when {
                ex.requestURI.path == "/token" -> ex.reply(200, """{"token":"t0k"}""".toByteArray())
                ex.requestHeaders.getFirst("Authorization") != "Bearer t0k" ->
                    ex.reply(401, ByteArray(0), "WWW-Authenticate" to """Bearer realm="$realm",service="reg"""")
                ex.requestMethod == "HEAD" -> ex.reply(405)
                else -> ex.reply(200, manifestBody)
            }
        }.use { reg ->
            realm = "http://${reg.host}/token"
            val pinned = Oci("arm64", scheme = "http").resolve("${reg.host}/app/img:release")
            assertEquals("${reg.host}/app/img@$manifestDigest", pinned)
            assertEquals(
                listOf("HEAD /v2/app/img/manifests/release", "GET /token", "HEAD /v2/app/img/manifests/release", "GET /v2/app/img/manifests/release"),
                reg.requests,
            )
            assertEquals("Bearer t0k", reg.auths.last())
        }
    }

    @Test fun everyRegistryRequestSendsOnlyAGenericUserAgent() {
        // The JVM and Android add their own agent (the device model and build on a phone) unless one is set.
        lateinit var realm: String
        FakeRegistry { ex ->
            when {
                ex.requestURI.path == "/token" -> ex.reply(200, """{"token":"t0k"}""".toByteArray())
                ex.requestHeaders.getFirst("Authorization") != "Bearer t0k" ->
                    ex.reply(401, ByteArray(0), "WWW-Authenticate" to """Bearer realm="$realm",service="reg"""")
                ex.requestMethod == "HEAD" -> ex.reply(405)
                else -> ex.reply(200, manifestBody)
            }
        }.use { reg ->
            realm = "http://${reg.host}/token"
            Oci("arm64", scheme = "http").resolve("${reg.host}/app/img:release")
            assertEquals(4, reg.requests.size)   // HEAD 401, token, HEAD 405, GET 200
            assertEquals(reg.requests.toString(), List(reg.requests.size) { "Homedroid" }, reg.agents.toList())
        }
    }

    @Test fun digestHeaderMustBeASha256Digest() {
        val d = "sha256:" + "0123456789abcdef".repeat(4)
        assertEquals(d, Oci.digestFromHeader(d))
        assertEquals(d, Oci.digestFromHeader(" $d "))
        for (bad in listOf(null, "", "sha256:abc", "sha256:" + "A".repeat(64), "sha256:" + "a".repeat(65), "md5:" + "a".repeat(64), "$d, $d")) {
            assertNull("$bad", Oci.digestFromHeader(bad))
        }
    }
}
