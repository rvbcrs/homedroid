package dev.homedroid

import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.DigestInputStream
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

/** What an image needs to run: its default command, environment and working directory. */
class ImageConfig(
    val entrypoint: List<String>,
    val cmd: List<String>,
    val env: Map<String, String>,
    val workdir: String,
) {
    companion object {
        fun read(rootfs: File): ImageConfig? {
            val f = File(rootfs, Oci.CONFIG_FILE)
            if (!f.exists()) return null
            val c = JSONObject(f.readText())
            fun list(key: String) = c.optJSONArray(key)?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()
            val env = list("Env").associate { it.substringBefore('=') to it.substringAfter('=', "") }
            return ImageConfig(list("Entrypoint"), list("Cmd"), env, c.optString("WorkingDir").ifEmpty { "/" })
        }
    }
}

/** What the dashboard shows about an image before it is downloaded. */
class ImageInfo(
    val ports: List<Int>,
    val volumes: List<String>,
    val env: Map<String, String>,
    val entrypoint: List<String>,
    val cmd: List<String>,
    val bytes: Long,
) {
    /** Compressed download size, like "≈ 180 MB". */
    val size: String get() = "≈ ${maxOf(1L, bytes shr 20)} MB"
}

/**
 * Pulls container images (Docker Hub, ghcr.io, any registry with anonymous pulls) into a
 * directory, without a container runtime: layers are streamed through gunzip (or [zstd]) into
 * [Tar], which applies whiteouts and stays inside the rootfs. Each layer's digest is verified.
 */
class Oci(
    private val arch: String,
    private val zstd: ((InputStream) -> InputStream)? = null,
    /** "https" always; tests answer as a registry on loopback with "http". */
    private val scheme: String = "https",
) {
    /** Pulls [ref] (like ghcr.io/org/app:tag) into [dest], replacing what is there. */
    fun pull(ref: String, dest: File, log: (String) -> Unit) {
        val image = parse(ref)
        log("Pulling $ref")
        var manifest = fetchJson(image, "manifests/${image.reference}", MANIFEST_TYPES)
        var resolvedDigest: String? = null
        if (manifest.has("manifests")) {
            resolvedDigest = pickManifest(manifest, arch) ?: throw IOException("$ref has no linux/$arch image")
            manifest = fetchJson(image, "manifests/$resolvedDigest", MANIFEST_TYPES)
        }
        val configDigest = manifest.getJSONObject("config").getString("digest")
        val config = fetchJson(image, "blobs/$configDigest", "*/*")
        if (resolvedDigest == null) {
            // Without an index, only the config says which CPU the image is for.
            checkConfigArch(config, arch, ref)
            resolvedDigest = configDigest
        }

        val partial = partialDir(dest)
        partial.deleteRecursivelyNoFollow()
        val tar = Tar(partial, oci = true)
        val layers = manifest.getJSONArray("layers")
        for (i in 0 until layers.length()) {
            val layer = layers.getJSONObject(i)
            val digest = layer.getString("digest")
            val type = layer.optString("mediaType")
            if (!supportsLayer(type)) throw IOException("unsupported layer type $type")
            log("  layer ${i + 1}/${layers.length()}: ${layer.optLong("size") shr 20} MB")
            open(image, "blobs/$digest", "*/*").use { raw ->
                extractLayer(raw, type, digest, tar::extract, zstd)
            }
        }
        File(partial, CONFIG_FILE).writeText(config.getJSONObject("config").toString())
        writeMeta(partial, ref, resolvedDigest ?: configDigest)
        dest.deleteRecursivelyNoFollow()
        if (!partial.renameTo(dest)) throw IOException("could not move image into place")
        log("  done")
    }

    /** Why [inspect] gave up; [code] is stable for the dashboard, the message is for logs. */
    class InspectError(val code: String, message: String) : IOException(message)

    /** Time left for one [inspect] call. */
    private class Bound(private val deadlineAt: Long) {
        /** Timeout for the next request; throws once the deadline has passed. */
        fun timeout(): Int {
            val left = deadlineAt - System.currentTimeMillis()
            if (left <= 0) throw InspectError("network", "timed out")
            return minOf(REQUEST_TIMEOUT_MS, left).toInt()
        }
    }

    /**
     * Reads [ref]'s manifest and config only (no layers), within [deadlineMs]. Meant for a
     * request thread: short timeouts, no waiting on rate limits.
     */
    fun inspect(ref: String, deadlineMs: Long = 20_000): ImageInfo = bounded(ref, deadlineMs) { image, bound ->
        var manifest = fetchJson(image, "manifests/${image.reference}", MANIFEST_TYPES, bound)
        val index = manifest.has("manifests")
        if (index) {
            val digest = pickManifest(manifest, arch) ?: throw InspectError("no_arch", "$ref has no linux/$arch image")
            manifest = fetchJson(image, "manifests/$digest", MANIFEST_TYPES, bound)
        }
        val layers = manifest.optJSONArray("layers")
        for (i in 0 until (layers?.length() ?: 0)) {
            val type = layers!!.getJSONObject(i).optString("mediaType")
            if (!supportsLayer(type)) throw InspectError("layer_unsupported", "unsupported layer type $type")
        }
        val configDigest = manifest.getJSONObject("config").getString("digest")
        val config = fetchJson(image, "blobs/$configDigest", "*/*", bound)
        if (!index) checkConfigArch(config, arch, ref)
        imageInfo(manifest, config.optJSONObject("config") ?: JSONObject())
    }

    /**
     * The digest [ref]'s tag points to, as `<repository as written>@sha256:<hex>` ([pinnedRef]):
     * the hash of the index or manifest the registry serves for it, so one pin covers every CPU
     * ([inspect] and [pull] choose the architecture later). A reference that already carries a
     * digest is returned with that digest, without a request. Within [deadlineMs]; throws
     * [InspectError] like [inspect].
     */
    fun resolve(ref: String, deadlineMs: Long = 20_000): String = bounded(ref, deadlineMs) { image, bound ->
        if (DIGEST.matches(image.reference)) {
            pinnedRef(ref, image.reference)
        } else {
            // HEAD first: it costs no manifest download, and Docker Hub does not count it against its pull limit.
            val header = try {
                connect(image, "manifests/${image.reference}", MANIFEST_TYPES, bound, "HEAD").let { c ->
                    try { digestFromHeader(c.getHeaderField("Docker-Content-Digest")) } finally { c.disconnect() }
                }
            } catch (e: InspectError) {
                null   // refused or unreadable: the GET below decides, with the same error mapping
            } catch (e: IOException) {
                null
            }
            if (header != null) {
                pinnedRef(ref, header)
            } else {
                val bytes = fetchBytes(image, "manifests/${image.reference}", MANIFEST_TYPES, bound)
                JSONObject(String(bytes, Charsets.UTF_8))   // a manifest or an index, not some other page
                pinnedRef(ref, digestOf(bytes))
            }
        }
    }

    /**
     * Runs [block] for [ref] within [deadlineMs]: a reference that cannot be parsed is `ref_bad`,
     * and any other failure that is not already an [InspectError] is `network`.
     */
    private fun <T> bounded(ref: String, deadlineMs: Long, block: (ImageRef, Bound) -> T): T {
        val bound = Bound(System.currentTimeMillis() + deadlineMs)
        val image = try {
            if (ref.isEmpty() || ref.any { it.isWhitespace() || it.isISOControl() }) throw IllegalArgumentException(ref)
            parse(ref)
        } catch (e: RuntimeException) {
            throw InspectError("ref_bad", "bad image reference")
        }
        try {
            return block(image, bound)
        } catch (e: InspectError) {
            throw e
        } catch (e: IOException) {
            throw InspectError("network", e.message ?: "network error")
        } catch (e: JSONException) {
            throw InspectError("network", "unexpected registry response")
        } catch (e: RuntimeException) {
            throw InspectError("network", "unexpected registry response")
        }
    }

    private class ImageRef(val registry: String, val repo: String, val reference: String) {
        var token: String? = null
    }

    private fun parse(ref: String): ImageRef {
        var name = ref
        var reference = "latest"
        val at = name.indexOf('@')
        if (at >= 0) {
            reference = name.substring(at + 1)
            name = name.substring(0, at)
        } else {
            val colon = name.lastIndexOf(':')
            if (colon > name.lastIndexOf('/')) {
                reference = name.substring(colon + 1)
                name = name.substring(0, colon)
            }
        }
        val first = name.substringBefore('/')
        val hasRegistry = name.contains('/') && (first.contains('.') || first.contains(':') || first == "localhost")
        var registry = if (hasRegistry) first else "docker.io"
        var repo = if (hasRegistry) name.substringAfter('/') else name
        if (registry == "docker.io") {
            registry = "registry-1.docker.io"
            if (!repo.contains('/')) repo = "library/$repo"
        }
        return ImageRef(registry, repo, reference)
    }

    private fun fetchJson(image: ImageRef, path: String, accept: String, bound: Bound? = null) =
        JSONObject(fetchBytes(image, path, accept, bound).toString(Charsets.UTF_8))

    /** The response body as served: a manifest's digest is the hash of exactly these bytes. */
    private fun fetchBytes(image: ImageRef, path: String, accept: String, bound: Bound? = null): ByteArray =
        open(image, path, accept, bound).use { readBody(it, bound) }

    /** Reads a small response; with a [bound] it also stops at the deadline and at [MAX_BODY] bytes. */
    private fun readBody(input: InputStream, bound: Bound?): ByteArray {
        if (bound == null) return input.readBytes()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (true) {
            bound.timeout()
            val n = input.read(buf)
            if (n < 0) return out.toByteArray()
            out.write(buf, 0, n)
            if (out.size() > MAX_BODY) throw InspectError("network", "response too large")
        }
    }

    private fun open(image: ImageRef, path: String, accept: String, bound: Bound? = null): InputStream =
        connect(image, path, accept, bound).inputStream

    /**
     * [method] to the registry, handling anonymous token auth and blob redirects; the connection
     * of the first 200 answer, for the caller to read and disconnect.
     */
    private fun connect(image: ImageRef, path: String, accept: String, bound: Bound? = null, method: String = "GET"): HttpURLConnection {
        var url = URL("$scheme://${image.registry}/v2/${image.repo}/$path")
        var withAuth = true
        var retries = 0
        repeat(12) {
            val c = (url.openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                requestMethod = method
                if (bound == null) {
                    connectTimeout = 20_000
                    readTimeout = 120_000
                } else {
                    val t = bound.timeout()
                    connectTimeout = t
                    readTimeout = t
                }
                setRequestProperty("Accept", accept)
                setRequestProperty("User-Agent", USER_AGENT)
                if (withAuth) image.token?.let { setRequestProperty("Authorization", "Bearer $it") }
            }
            val status = c.responseCode
            if (bound != null) boundedError(status, image.repo, image.token != null || !withAuth)?.let { c.disconnect(); throw it }
            when (val code = status) {
                200 -> return c
                301, 302, 303, 307, 308 -> {
                    // Blob storage URLs are pre-signed; the registry token must not follow.
                    url = URL(url, c.getHeaderField("Location"))
                    withAuth = false
                    c.disconnect()
                }
                401 -> {
                    if (image.token != null || !withAuth) throw IOException("${image.repo}: not authorized")
                    try {
                        image.token = token(c.getHeaderField("WWW-Authenticate") ?: throw IOException("no auth challenge"), image, bound)
                    } finally {
                        c.disconnect()
                    }
                }
                429, 500, 502, 503, 504 -> {
                    // Rate limited or briefly unavailable: wait as asked, then retry.
                    if (++retries > 5) throw IOException("${image.repo} $path: HTTP $code, try again later")
                    val wait = c.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(1, 300) ?: (15L * retries)
                    c.disconnect()
                    Thread.sleep(wait * 1000)
                }
                else -> throw IOException("${image.repo} $path: HTTP $code")
            }
        }
        throw IOException("too many redirects or retries for ${image.repo}")
    }

    private fun token(challenge: String, image: ImageRef, bound: Bound? = null): String {
        val params = Regex("""(\w+)="([^"]*)"""").findAll(challenge).associate { it.groupValues[1] to it.groupValues[2] }
        val realm = params["realm"]
        if (bound != null && (!challenge.startsWith("Bearer", ignoreCase = true) || realm == null ||
                !(realm.startsWith("https://") || realm.startsWith("http://")))
        ) {
            throw InspectError("auth_required", "${image.repo}: unsupported auth challenge")
        }
        if (realm == null) throw IOException("bad auth challenge")
        val service = params["service"]?.let { "&service=$it" }.orEmpty()
        val scope = params["scope"] ?: "repository:${image.repo}:pull"
        val c = URL("$realm?scope=$scope$service").openConnection() as HttpURLConnection
        c.setRequestProperty("User-Agent", USER_AGENT)
        if (bound != null) {
            val t = bound.timeout()
            c.connectTimeout = t
            c.readTimeout = t
        }
        try {
            val status = c.responseCode
            if (status != 200) {
                if (bound != null) boundedError(status, image.repo, hasToken = true)?.let { throw it }
                throw IOException("token request failed: HTTP $status")
            }
            val o = JSONObject(c.inputStream.use { readBody(it, bound).toString(Charsets.UTF_8) })
            return o.optString("token").ifEmpty { o.getString("access_token") }
        } finally {
            c.disconnect()
        }
    }

    companion object {
        const val CONFIG_FILE = ".homedroid-image.json"
        const val META_FILE = ".homedroid-image-meta.json"

        /** Sent on every registry request: without it Android adds its own, with the phone's model and build. */
        private const val USER_AGENT = "Homedroid"

        /** Persists pulled image ref and resolved manifest/config digest alongside [CONFIG_FILE]. */
        fun writeMeta(dir: File, ref: String, digest: String) {
            File(dir, META_FILE).writeText(JSONObject().put("ref", ref).put("digest", digest).toString())
        }

        /** The image reference recorded when [rootfs] was pulled, or null for older installs. */
        fun installedRef(rootfs: File): String? {
            val f = File(rootfs, META_FILE)
            if (!f.isFile) return null
            return try {
                JSONObject(f.readText()).optString("ref").ifEmpty { null }
            } catch (_: Exception) {
                null
            }
        }

        /** `sha256:<hex>` of a manifest or index as the registry served it: its content digest. */
        internal fun digestOf(manifestBytes: ByteArray): String =
            "sha256:" + MessageDigest.getInstance("SHA-256").digest(manifestBytes).joinToString("") { "%02x".format(it) }

        /**
         * [written] pinned to [digest]: the tag (and any digest) dropped, the registry and repository
         * kept as written. `ghcr.io/a/b:release` becomes `ghcr.io/a/b@sha256:…`, `postgres` becomes
         * `postgres@sha256:…`; a registry port is not a tag.
         */
        fun pinnedRef(written: String, digest: String): String {
            val name = written.substringBefore('@')
            val colon = name.lastIndexOf(':')
            return (if (colon > name.lastIndexOf('/')) name.substring(0, colon) else name) + "@" + digest
        }

        private val DIGEST = Regex("sha256:[0-9a-f]{64}")

        /** The `Docker-Content-Digest` header value when it is a `sha256:<64 hex>` digest, else null. */
        internal fun digestFromHeader(value: String?): String? = value?.trim()?.takeIf { DIGEST.matches(it) }

        /** True when [dir] already holds [expectedRef] with an intact image config. */
        fun isUpToDate(dir: File, expectedRef: String): Boolean =
            File(dir, CONFIG_FILE).exists() && installedRef(dir) == expectedRef

        private const val REQUEST_TIMEOUT_MS = 8_000L
        private const val MAX_BODY = 4 shl 20

        /**
         * The [InspectError] for a bounded request's HTTP [code], or null to carry on (success,
         * redirect, or a first 401 that starts the token round). [hasToken] is true once a token
         * was sent or the request left the registry, so a 401 is final.
         */
        internal fun boundedError(code: Int, repo: String, hasToken: Boolean): InspectError? = when (code) {
            200, 301, 302, 303, 307, 308 -> null
            401 -> if (hasToken) InspectError("auth_required", "$repo: not authorized") else null
            403 -> InspectError("auth_required", "$repo: not authorized")
            404 -> InspectError("not_found", "$repo: not found")
            429, in 500..599 -> InspectError("try_later", "$repo: HTTP $code, try again later")
            else -> InspectError("network", "$repo: HTTP $code")
        }

        /** Digest of the linux/[arch] manifest in an index; null when there is none. */
        internal fun pickManifest(index: JSONObject, arch: String): String? {
            val list = index.optJSONArray("manifests") ?: return null
            for (i in 0 until list.length()) {
                val m = list.optJSONObject(i) ?: continue
                val p = m.optJSONObject("platform") ?: continue
                if (platformMatches(p, arch)) return m.optString("digest").ifEmpty { null }
            }
            return null
        }

        /**
         * Whether [p], an index entry's platform or an image config, is linux/[arch]. For arm only
         * v7 matches, and arm without a variant counts as v7.
         */
        private fun platformMatches(p: JSONObject, arch: String) =
            p.optString("os") == "linux" && p.optString("architecture") == arch &&
                (arch != "arm" || p.optString("variant", "v7") == "v7")

        /**
         * Refuses a single-platform image (no index) whose [config] blob names another CPU than
         * [arch], by the rule [pickManifest] applies to an index. A config that names no
         * architecture passes, so an unusual image is not broken.
         */
        internal fun checkConfigArch(config: JSONObject, arch: String, ref: String) {
            if (config.optString("architecture").isEmpty() || platformMatches(config, arch)) return
            throw InspectError("no_arch", "$ref has no linux/$arch image")
        }

        /** What [manifest] and the image [config] (its inner `config` object) say about the image. */
        internal fun imageInfo(manifest: JSONObject, config: JSONObject): ImageInfo {
            fun keys(key: String) = config.optJSONObject(key)?.keys()?.asSequence()?.toList().orEmpty()
            fun list(key: String) = config.optJSONArray(key)?.let { a -> (0 until a.length()).map(a::getString) }.orEmpty()
            val ports = keys("ExposedPorts").mapNotNull { k ->
                if (k.substringAfter('/', "tcp") == "tcp") k.substringBefore('/').toIntOrNull() else null
            }.distinct().sorted()
            val env = list("Env").associate { it.substringBefore('=') to it.substringAfter('=', "") }
            val layers = manifest.optJSONArray("layers")
            val bytes = (0 until (layers?.length() ?: 0)).sumOf { layers!!.getJSONObject(it).optLong("size") }
            return ImageInfo(ports, keys("Volumes").sorted(), env, list("Entrypoint"), list("Cmd"), bytes)
        }

        /** Whether [rootfs] has /usr/bin/env, as a file or a symlink (not followed). */
        fun hasEnv(rootfs: File): Boolean = hasFile(rootfs, "usr/bin/env")

        private fun hasFile(rootfs: File, path: String): Boolean {
            val f = File(rootfs, path).toPath()
            return Files.isSymbolicLink(f) || Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)
        }

        /** The asset [writeShims] puts in place of `setpriv`. */
        const val SETPRIV_SHIM = "setpriv-shim.sh"

        /** Suffix of the image's own tool, kept beside the shim that replaces it. */
        const val REAL_SUFFIX = ".homedroid-real"

        /**
         * Tools [writeShims] replaces. Of the privilege-drop tools checked under proot `-0`
         * (setpriv, gosu, su-exec, s6-setuidgid, chpst, runuser, su), only util-linux 2.33.1's
         * `setpriv` failed; the shim runs the image's own `setpriv` whenever it works.
         */
        private val SHIMMED = listOf("usr/bin/setpriv", "bin/setpriv")

        /**
         * Puts [shim] (the [SETPRIV_SHIM] asset) in place of each [SHIMMED] file of the unpacked
         * image [rootfs], keeping the original as `<path>`[REAL_SUFFIX] (never overwritten once
         * there). Needs the image's `/bin/sh`. The image is untrusted: a path that is a symlink,
         * or lies under a symlinked folder, is skipped, so nothing outside [rootfs] is written.
         * With a merged `/usr` (`bin` -> `usr/bin`) that leaves `usr/bin/setpriv`, the same file.
         * Returns the paths replaced by this call; a file already holding [shim] is left alone.
         */
        fun writeShims(rootfs: File, shim: String): List<String> {
            if (!hasFile(rootfs, "bin/sh")) return emptyList()
            val bytes = shim.toByteArray()
            val root = rootfs.toPath()
            val replaced = ArrayList<String>()
            for (path in SHIMMED) {
                val parts = path.split('/')
                val folders = (1 until parts.size).map { root.resolve(parts.take(it).joinToString("/")) }
                val target = root.resolve(path)
                if (!folders.all { Files.isDirectory(it, LinkOption.NOFOLLOW_LINKS) }) continue
                if (!Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)) continue
                if (Files.size(target) == bytes.size.toLong() &&
                    Files.newInputStream(target, LinkOption.NOFOLLOW_LINKS).use { it.readBytes() }.contentEquals(bytes)
                ) continue
                val real = target.resolveSibling(target.fileName.toString() + REAL_SUFFIX)
                if (Files.exists(real, LinkOption.NOFOLLOW_LINKS)) Files.delete(target) else Files.move(target, real)
                // CREATE_NEW never follows a link that might have appeared at the target since.
                Files.newOutputStream(target, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { it.write(bytes) }
                target.toFile().setExecutable(true, false)
                replaced += path
            }
            return replaced
        }

        internal fun supportsLayer(mediaType: String): Boolean =
            mediaType.endsWith("gzip") || mediaType.endsWith("zstd") || mediaType.endsWith(".tar")

        /** Decompresses (when needed) a single OCI layer blob into [extractTar] and checks [expectedDigest]. */
        internal fun extractLayer(
            raw: InputStream,
            mediaType: String,
            expectedDigest: String,
            extractTar: (InputStream) -> Unit,
            zstd: ((InputStream) -> InputStream)? = null,
        ) {
            if (!supportsLayer(mediaType)) throw IOException("unsupported layer type $mediaType")
            val md = MessageDigest.getInstance("SHA-256")
            val counted = DigestInputStream(raw.buffered(1 shl 16), md)
            if (mediaType.endsWith("zstd")) {
                val decompressor = zstd ?: throw IOException("zstd layer requires a zstd decompressor")
                val decoded = decompressor(counted)
                try {
                    extractTar(decoded)
                } catch (t: Throwable) {
                    runCatching { counted.close() }
                    runCatching { decoded.close() }
                    throw t
                }
                decoded.close()
            } else {
                val input: InputStream = if (mediaType.endsWith("gzip")) GZIPInputStream(counted, 1 shl 16) else counted
                extractTar(input)
            }
            // Finish reading so the digest covers the whole blob.
            val buf = ByteArray(1 shl 16)
            while (counted.read(buf) >= 0) Unit
            val actual = "sha256:" + md.digest().joinToString("") { "%02x".format(it) }
            if (actual != expectedDigest) throw IOException("layer $expectedDigest is corrupt")
        }

        private val MANIFEST_TYPES = listOf(
            "application/vnd.oci.image.index.v1+json",
            "application/vnd.docker.distribution.manifest.list.v2+json",
            "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.docker.distribution.manifest.v2+json",
        ).joinToString()

        /** Where [pull] unpacks an image before moving it to [dest]; a failed pull leaves it behind. */
        fun partialDir(dest: File) = File(dest.path + ".partial")

        /** Registry architecture name for the ABI the app runs as. */
        fun archFor(nativeLibDir: File) = when (nativeLibDir.name) {
            "arm64" -> "arm64"
            "arm" -> "arm"
            "x86_64" -> "amd64"
            else -> throw IOException("unsupported CPU ${nativeLibDir.name}")
        }

        private fun File.deleteRecursivelyNoFollow() {
            if (exists()) ProcessBuilder("/system/bin/rm", "-rf", path).start().waitFor()
        }
    }
}
