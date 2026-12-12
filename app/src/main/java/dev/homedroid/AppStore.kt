package dev.homedroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.MalformedURLException
import java.net.URI
import java.net.URISyntaxException
import java.net.URL
import java.util.EnumMap
import java.util.TimeZone
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The dashboard API for the app store, under /api/store: Homedroid's own recipes, shipped in the
 * APK, and the CasaOS stores the user added, kept under `<filesDir>/app-store/<source id>/`.
 * Listing, recipes and icons come from assets and disk only. The network is used only by
 * [importStore], which runs as a job on [ServerService]'s installer queue when the user adds or
 * refreshes a store. Errors carry a `code` the dashboard translates, with English text as fallback.
 */
class AppStore(private val ctx: Context, private val paths: Paths, private val apps: Apps) {
    private val root = File(paths.root, DIR)
    private val arch by lazy { Oci.archFor(paths.libDir) }

    /** A store folder as read from disk: `source.json` and the recipes of `apps.json`, in file-index order. */
    data class SourceDir(val meta: JSONObject, val apps: List<StoreRecipe>)

    /** An own recipe that can run on this phone, with its compose text. */
    private class Own(val recipe: StoreRecipe, val compose: String)

    /** The own store for one time zone; the assets only change with the APK. */
    @Volatile private var ownCache: Pair<String, List<Own>>? = null

    /** [seg] is what follows "store". */
    fun handle(r: Request, seg: List<String>): Response {
        val s = if (seg == listOf("")) emptyList() else seg
        return when {
            r.method == "GET" && s.isEmpty() -> list()
            r.method == "GET" && s.size == 3 && s[0] == "app" -> app(s[1], s[2])
            r.method == "GET" && s.size == 3 && s[0] == "icon" -> icon(s[1], s[2])
            r.method == "POST" && s == listOf("sources") -> add(r)
            r.method == "POST" && s.size == 3 && s[0] == "sources" && s[2] == "refresh" -> refresh(s[1])
            r.method == "DELETE" && s.size == 2 && s[0] == "sources" -> delete(s[1])
            else -> Response.error(404, "no such endpoint")
        }
    }

    // ---- Reading (assets and disk only) ----

    private fun list(): Response {
        val installed = apps.composeApps().mapNotNull { it.storeApp }.toSet()
        val sources = JSONArray()
        val tiles = JSONArray()
        val own = own()
        sources.put(JSONObject().put("id", OWN).put("name", OWN_NAME).put("builtin", true).put("count", own.size))
        for (o in own) tiles.put(tile(o.recipe, OWN, AppStoreCore.label(o.recipe, true, arch), installed))
        for ((sid, s) in external()) {
            sources.put(JSONObject().put("id", sid).put("name", s.meta.getString("name")).put("url", s.meta.getString("url"))
                .put("builtin", false).put("count", s.apps.size).apply {
                    (s.meta.opt("checkedAt") as? Number)?.let { put("checkedAt", it.toLong()) }
                    s.meta.optJSONObject("summary")?.let { put("summary", it) }
                })
            for (recipe in s.apps) tiles.put(tile(recipe, sid, AppStoreCore.label(recipe, false, arch), installed))
        }
        return Response.json(JSONObject().put("sources", sources).put("apps", tiles))
    }

    private fun tile(r: StoreRecipe, source: String, label: String, installed: Set<String>) = JSONObject()
        .put("id", r.id).put("source", source).put("title", r.title).put("tagline", r.tagline).put("category", r.category)
        .put("label", label).put("installed", "$source/${r.id}" in installed)
        .apply { r.portMap?.let { put("portMap", it) } }

    private fun app(source: String, id: String): Response {
        val (recipe, compose) = find(source, id) ?: return error(404, "store_app_missing", "No such app in the store")
        return Response.json(JSONObject()
            .put("title", recipe.title)
            .put("compose", compose)
            .put("files", JSONObject().put(".env", AppStoreCore.env(recipe.id, timeZone())))
            .apply { recipe.portMap?.let { put("portMap", it) } }
            .put("storeApp", "$source/${recipe.id}"))
    }

    /** Icons by their bytes ([sniffIcon]), never by a name or a type the store gave. */
    private fun icon(source: String, id: String): Response {
        val bytes = when {
            source == OWN -> if (own().none { it.recipe.id == id }) null else try {
                ctx.assets.open("$OWN_ICONS/$id.png").use { readAtMost(it, StoreSourceCore.MAX_ICON) }
            } catch (_: IOException) {
                null
            }
            SID.matches(source) -> synchronized(LOCK) {
                val dir = File(root, source)
                val n = source(dir)?.apps?.indexOfFirst { it.id == id } ?: -1
                if (n < 0) null else readFile(File(dir, "$ICONS/$n"), StoreSourceCore.MAX_ICON)
            }
            else -> null
        }
        val type = bytes?.let(::sniffIcon) ?: return error(404, "store_app_missing", "No icon")
        // Http sends X-Content-Type-Options: nosniff with every answer, this one included.
        return Response(200, bytes, type, mapOf("Cache-Control" to "max-age=86400", "Content-Security-Policy" to ICON_CSP))
    }

    /** One app's recipe and compose text, or null. */
    private fun find(source: String, id: String): Pair<StoreRecipe, String>? {
        if (source == OWN) return own().firstOrNull { it.recipe.id == id }?.let { it.recipe to it.compose }
        if (!SID.matches(source)) return null
        synchronized(LOCK) {
            val dir = File(root, source)
            val s = source(dir) ?: return null
            val n = s.apps.indexOfFirst { it.id == id }
            if (n < 0) return null
            val text = readFile(File(dir, "$RECIPES/$n.yml"), AppStoreCore.MAX_RECIPE) ?: return null
            return s.apps[n] to String(text, Charsets.UTF_8)
        }
    }

    /** The own recipes that pass the import filter on this phone, read from the APK. */
    private fun own(): List<Own> {
        val tz = timeZone()
        ownCache?.let { if (it.first == tz) return it.second }
        val ids = try {
            ctx.assets.list(OWN_APPS).orEmpty().sorted()
        } catch (_: IOException) {
            emptyList()
        }
        val list = ids.mapNotNull { id ->
            val text = ownRecipe(id) ?: return@mapNotNull null
            filter(id, text, arch, tz).first?.let { Own(it, text) }
        }
        ownCache = tz to list
        return list
    }

    private fun ownRecipe(id: String): String? {
        for (name in RECIPE_NAMES) {
            val bytes = try {
                ctx.assets.open("$OWN_APPS/$id/$name").use { readAtMost(it, AppStoreCore.MAX_RECIPE) }
            } catch (_: IOException) {
                continue
            }
            return bytes?.let { String(it, Charsets.UTF_8) }
        }
        return null
    }

    /** The external stores on disk that can be read, by name. */
    private fun external(): List<Pair<String, SourceDir>> = synchronized(LOCK) {
        root.listFiles().orEmpty().filter { it.isDirectory && SID.matches(it.name) }
            .mapNotNull { d -> source(d)?.let { d.name to it } }
            .sortedWith(compareBy({ it.second.meta.getString("name").lowercase() }, { it.first }))
    }

    // ---- Sources ----

    private fun add(r: Request): Response {
        val typed = ((try { r.json() } catch (_: JSONException) { null })?.opt("url") as? String)?.trim().orEmpty()
        val sid = try {
            if (typed.length > MAX_URL) throw StoreSourceCore.Invalid(BAD_URL)
            StoreSourceCore.sourceId(typed)
        } catch (_: StoreSourceCore.Invalid) {
            return error(400, BAD_URL, MESSAGES.getValue(BAD_URL))
        }
        val known = external()
        if (known.any { it.first == sid }) return error(409, "store_duplicate", "That store is already added")
        if (known.size >= StoreSourceCore.MAX_SOURCES) return error(409, LIMIT, MESSAGES.getValue(LIMIT))
        if (Jobs.running) return busy()
        ServerService.importStore(ctx, typed, null)
        return Response.json(JSONObject().put("ok", true), 202)
    }

    private fun refresh(sid: String): Response {
        if (!SID.matches(sid) || synchronized(LOCK) { source(File(root, sid)) } == null) return missing()
        if (Jobs.running) return busy()
        ServerService.importStore(ctx, null, sid)
        return Response.json(JSONObject().put("ok", true), 202)
    }

    private fun delete(sid: String): Response {
        if (!SID.matches(sid) || !remove(root, sid)) return missing()
        return Response.ok()
    }

    private fun missing() = error(404, MISSING, MESSAGES.getValue(MISSING))

    private fun busy() = error(409, "busy", "Another install is running; try again when it finishes")

    private fun error(status: Int, code: String, message: String) =
        Response.json(JSONObject().put("error", message).put("code", code), status)

    // ---- Import (the job) ----

    /** A body over its byte cap. */
    internal class TooBig : IOException("too big")

    /** The import's deadline passed. */
    internal class Late : IOException("the import took longer than 5 minutes")

    /** The server answered, but not with the body: an HTTP status, or a redirect that is not followed. */
    internal class Refused(message: String) : IOException(message)

    /** What an import job fetches: [url] as the user typed it, into the folder of [sid]. */
    class Target(val sid: String, val url: String, val name: String, val refresh: Boolean)

    /** Why an import failed: [code] for the dashboard, the message in English for the job log. */
    class ImportError(val code: String, message: String) : Exception(message) {
        val text get() = "$code: $message"
    }

    /** The store a job adds ([url]) or refreshes ([sourceId]); checked again, as the request was answered earlier. */
    fun target(url: String?, sourceId: String?): Target {
        if (sourceId != null) {
            val s = if (SID.matches(sourceId)) synchronized(LOCK) { source(File(root, sourceId)) } else null
            s ?: throw ImportError(MISSING, MESSAGES.getValue(MISSING))
            return Target(sourceId, s.meta.getString("url"), s.meta.getString("name"), refresh = true)
        }
        val typed = url?.trim().orEmpty()
        val sid = try {
            StoreSourceCore.sourceId(typed)
        } catch (e: StoreSourceCore.Invalid) {
            throw ImportError(e.code, MESSAGES[e.code] ?: e.code)
        }
        val known = external()
        if (known.none { it.first == sid } && known.size >= StoreSourceCore.MAX_SOURCES) {
            throw ImportError(LIMIT, MESSAGES.getValue(LIMIT))
        }
        return Target(sid, typed, storeName(typed), refresh = false)
    }

    /**
     * Downloads [t], keeps the recipes that can run on this phone and swaps them in as the store's
     * new copy; see [runImport].
     */
    fun importStore(t: Target, log: (String) -> Unit) = runImport(root, t, arch, timeZone(), Web(paths.tmp), log)

    /** The network side of an import: [Web] on the phone, a stand-in in the JVM tests. */
    interface Net {
        /** [url]'s body, at most [cap] bytes, and the URL it came from after redirects. */
        fun bytes(url: String, cap: Long, deadline: Long): Pair<ByteArray, String>

        /** The recipes of the store archive at [url]. */
        fun archive(url: String, deadline: Long): StoreSourceCore.Archive
    }

    /** https GETs through [connect]; an archive goes to a temporary file under [tmp] first. */
    private class Web(private val tmp: File) : Net {
        override fun bytes(url: String, cap: Long, deadline: Long) = fetchBytes(url, cap, deadline)
        override fun archive(url: String, deadline: Long) = readArchive(tmp, url, deadline)
    }

    companion object {
        /** The own store's source id; external ones are 12 hex characters ([StoreSourceCore.sourceId]). */
        const val OWN = "homedroid"
        private const val OWN_NAME = "Homedroid"
        private const val DIR = "app-store"
        private const val OWN_APPS = "app-store/Apps"
        private const val OWN_ICONS = "app-store/icons"
        private val RECIPE_NAMES = listOf("docker-compose.yml", "docker-compose.yaml")
        private const val SOURCE_FILE = "source.json"
        private const val APPS_FILE = "apps.json"
        private const val RECIPES = "recipes"
        private const val ICONS = "icons"
        private val SID = Regex("^[a-f0-9]{12}$")

        private const val USER_AGENT = "Homedroid"
        private const val THREADS = 4
        private const val MAX_REDIRECTS = 5
        private const val DEADLINE_MS = 5 * 60_000L
        private const val REQUEST_TIMEOUT_MS = 30_000L
        private const val MAX_URL = 2048
        /** An index.json; 2000 apps of metadata fit with room to spare. */
        private const val MAX_INDEX = 8L shl 20
        /** All icons of one store on disk; past it the remaining tiles show their first letter. */
        private const val MAX_ALL_ICONS = 64L shl 20

        private const val BAD_URL = "store_url_bad"
        private const val TOO_BIG_CODE = "store_too_big"
        private const val EMPTY = "store_empty"
        private const val LIMIT = "store_limit"
        private const val MISSING = "store_missing"
        private const val NETWORK = "store_network"
        private const val NOT_CASAOS = "store_not_casaos"
        private const val FAILED = "store_failed"
        private val MESSAGES = mapOf(
            BAD_URL to "Enter an https address for the store",
            TOO_BIG_CODE to "The store is larger than Homedroid accepts",
            NOT_CASAOS to "This address does not hold a CasaOS app store",
            EMPTY to "No app in this store can run on this phone",
            LIMIT to "You can add up to ${StoreSourceCore.MAX_SOURCES} stores",
            MISSING to "No such store",
        )

        /** Guards the store folders: a reader never sees a store half swapped or half removed. */
        private val LOCK = Any()
        /** Parsed stores by folder, so one icon request does not parse a 2000-app list; dropped on swap and remove. */
        private val cache = HashMap<String, SourceDir>()

        /** [dir]'s store, cached; call under [LOCK]. */
        private fun source(dir: File): SourceDir? = cache[dir.path] ?: readSource(dir)?.also { cache[dir.path] = it }

        /** A store folder as [writeStaged] wrote it, or null when anything in it is missing or damaged. */
        fun readSource(dir: File): SourceDir? {
            try {
                val meta = JSONObject(File(dir, SOURCE_FILE).readText())
                if (meta.opt("name") !is String || meta.opt("url") !is String) return null
                val list = JSONArray(File(dir, APPS_FILE).readText())
                // One damaged entry would shift every index after it, so the whole store is unreadable.
                val apps = List(list.length()) { i -> AppStoreCore.fromJson(list.optJSONObject(i) ?: return null) ?: return null }
                return SourceDir(meta, apps)
            } catch (_: IOException) {
                return null
            } catch (_: JSONException) {
                return null
            }
        }

        /**
         * Writes a new copy of store [sid] beside the live one: `source.json`, `apps.json`, and each
         * recipe and icon under its index in [apps]. Nothing the store sent is used as a file name.
         * [icons] are keyed by recipe id; one that is not PNG, JPEG or WebP is left out.
         */
        fun writeStaged(
            root: File, sid: String, meta: JSONObject, apps: List<Pair<StoreRecipe, String>>, icons: Map<String, ByteArray>,
        ): File {
            require(SID.matches(sid)) { "not a store id" }
            val staged = File(root, "$sid.staged")
            if (staged.exists() && !staged.deleteRecursively()) throw IOException("could not clear ${staged.name}")
            val recipes = File(staged, RECIPES)
            val iconDir = File(staged, ICONS)
            if (!recipes.mkdirs() || !iconDir.mkdirs()) throw IOException("could not create ${staged.name}")
            val list = JSONArray()
            apps.forEachIndexed { n, (recipe, compose) ->
                list.put(AppStoreCore.toJson(recipe))
                File(recipes, "$n.yml").writeText(compose)
                icons[recipe.id]?.takeIf { sniffIcon(it) != null }?.let { File(iconDir, "$n").writeBytes(it) }
            }
            File(staged, APPS_FILE).writeText(list.toString())
            File(staged, SOURCE_FILE).writeText(meta.toString())
            return staged
        }

        /**
         * Makes [staged] the live copy of store [sid]: the old copy moves aside, the new one in, and
         * the old one is deleted. A [staged] copy that cannot be read, or a failed move, throws and
         * keeps the old copy live.
         */
        fun swapIn(root: File, sid: String, staged: File) = synchronized(LOCK) {
            require(SID.matches(sid)) { "not a store id" }
            readSource(staged) ?: throw IOException("the new copy of store $sid is incomplete")
            val live = File(root, sid)
            val old = File(root, "$sid.old")
            if (old.exists()) old.deleteRecursively()
            val hadOld = live.exists()
            if (hadOld && !live.renameTo(old)) throw IOException("could not move the old copy of store $sid aside")
            cache.remove(live.path)
            if (!staged.renameTo(live)) {
                if (hadOld && !old.renameTo(live)) throw IOException("could not restore the old copy of store $sid")
                throw IOException("could not move the new copy of store $sid into place")
            }
            old.deleteRecursively()
        }

        /** Removes store [sid]; false when there is none. */
        fun remove(root: File, sid: String): Boolean = synchronized(LOCK) {
            require(SID.matches(sid)) { "not a store id" }
            val live = File(root, sid)
            if (!live.isDirectory) return false
            cache.remove(live.path)
            // Out of sight first, so a delete that stops half-way never leaves a half store listed.
            val gone = File(root, "$sid.deleted")
            if (gone.exists()) gone.deleteRecursively()
            if (live.renameTo(gone)) gone.deleteRecursively() else live.deleteRecursively()
            true
        }

        /**
         * `image/png`, `image/jpeg`, `image/webp` or `image/svg+xml` by the content, for at most [StoreSourceCore.MAX_ICON]
         * bytes; else null. An SVG is only ever shown through `<img>` (no script, no fetches) and served under [ICON_CSP].
         */
        fun sniffIcon(bytes: ByteArray): String? {
            if (bytes.size > StoreSourceCore.MAX_ICON) return null
            return when {
                bytes.startsWith(PNG) -> "image/png"
                bytes.startsWith(JPEG) -> "image/jpeg"
                bytes.startsWith(RIFF) && bytes.startsWith(WEBP, 8) -> "image/webp"
                isSvg(String(bytes, Charsets.UTF_8)) -> "image/svg+xml"
                else -> null
            }
        }

        /** Every icon answer: a store's SVG opened on its own runs no script on this origin and fetches nothing. */
        const val ICON_CSP = "sandbox; default-src 'none'; img-src data:; style-src 'unsafe-inline'"

        /**
         * The root element is `<svg`, after at most an XML declaration, comments, whitespace and a DOCTYPE without an
         * internal subset (whose entities could expand without bound). One linear pass, no regex backtracking.
         */
        private fun isSvg(text: String): Boolean {
            val s = text.removePrefix("\uFEFF")
            var i = 0
            while (true) {
                while (i < s.length && s[i].isWhitespace()) i++
                i = when {
                    s.startsWith("<?xml", i) -> s.indexOf("?>", i).takeIf { it >= 0 }?.plus(2) ?: return false
                    s.startsWith("<!--", i) -> s.indexOf("-->", i + 4).takeIf { it >= 0 }?.plus(3) ?: return false
                    s.startsWith("<!DOCTYPE", i) -> {
                        val end = s.indexOf('>', i)
                        if (end < 0 || s.hasChar('[', i, end)) return false
                        end + 1
                    }
                    else -> return s.startsWith("<svg", i) && i + 4 < s.length && s[i + 4].let { it.isWhitespace() || it == '>' || it == '/' }
                }
            }
        }

        private fun String.hasChar(c: Char, from: Int, until: Int): Boolean = (from until until).any { this[it] == c }

        private val PNG = intArrayOf(0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
        private val JPEG = intArrayOf(0xff, 0xd8, 0xff)
        private val RIFF = intArrayOf(0x52, 0x49, 0x46, 0x46)
        private val WEBP = intArrayOf(0x57, 0x45, 0x42, 0x50)

        private fun ByteArray.startsWith(magic: IntArray, at: Int = 0) =
            size >= at + magic.size && magic.indices.all { this[at + it] == magic[it].toByte() }

        /** The recipe to keep, or why [compose] is skipped. A recipe over the size limit is too big, never unreadable. */
        fun filter(id: String, compose: String, arch: String, timeZone: String): Pair<StoreRecipe?, AppStoreCore.Skip?> {
            if (compose.toByteArray(Charsets.UTF_8).size > AppStoreCore.MAX_RECIPE) return null to AppStoreCore.Skip.TOO_BIG
            return try {
                val recipe = AppStoreCore.read(id, compose) ?: return null to AppStoreCore.Skip.REFUSED
                AppStoreCore.skip(recipe, compose, arch, timeZone)?.let { null to it } ?: (recipe to null)
            } catch (_: RuntimeException) {
                null to AppStoreCore.Skip.REFUSED
            }
        }

        /** A store's name: the repository of a GitHub archive, else the host. */
        fun storeName(url: String): String {
            val u = URI(StoreSourceCore.sourceUrl(url))
            val host = u.host.lowercase()
            if (host == "codeload.github.com") u.rawPath.split('/').getOrNull(2)?.takeIf { it.isNotEmpty() }?.let { return it }
            return host
        }

        /** The import result for the job log, in English. */
        fun summaryText(s: StoreSourceCore.Summary): String {
            fun n(k: AppStoreCore.Skip) = s.skipped[k] ?: 0
            return "Imported ${s.kept} of ${s.total} app${if (s.total == 1) "" else "s"}. ${s.skipped.values.sum()} skipped: " +
                "${n(AppStoreCore.Skip.ARCH)} not for this processor, ${n(AppStoreCore.Skip.REFUSED)} refused by the compose check, " +
                "${n(AppStoreCore.Skip.PRIVILEGED)} privileged, ${n(AppStoreCore.Skip.TOO_BIG)} too big, " +
                "${n(AppStoreCore.Skip.DOWNLOAD)} could not be downloaded."
        }

        private fun timeZone(): String = TimeZone.getDefault().id

        /**
         * True when [e] is a failure of the connection itself (DNS, connect, TLS, timeout, reset,
         * the deadline), which ends an import; false for one app's answer: an HTTP status, a refused
         * redirect, or a body over its cap.
         */
        fun transportFailure(e: IOException): Boolean = e !is Refused && e !is TooBig

        // ---- Import: the job's body, with the network behind [Net] so the JVM tests can run it ----

        /**
         * Downloads [t] through [net], keeps the recipes that can run on [arch] and swaps them in as
         * the store's new copy under [root]. Any failure throws [ImportError] and leaves the previous
         * copy as it was: a transport failure ends the import, while one app's HTTP status or
         * oversized recipe only skips that app. An HTTP status or a refused redirect for the store's
         * own address means that address holds no store (`store_not_casaos`).
         */
        fun runImport(
            root: File, t: Target, arch: String, timeZone: String, net: Net, log: (String) -> Unit,
            deadline: Long = System.currentTimeMillis() + DEADLINE_MS,
        ) {
            val skipped = EnumMap<AppStoreCore.Skip, Int>(AppStoreCore.Skip::class.java)
            val kept = ArrayList<Pair<StoreRecipe, String>>()
            val iconUrls = HashMap<String, String>()
            fun take(id: String, compose: String, iconUrl: String?) {
                val (recipe, skip) = filter(id, compose, arch, timeZone)
                if (recipe == null) {
                    skipped.merge(skip!!, 1, Int::plus)
                    return
                }
                // Only an own recipe can be Tested; an external store's claim is not kept.
                kept.add(recipe.copy(tested = null) to compose)
                (iconUrl ?: recipe.icon?.let(::httpsUrl)?.toString())?.let { iconUrls[id] = it }
            }
            fun <T> storeAddress(fetch: () -> T): T = try {
                fetch()
            } catch (e: Refused) {
                throw ImportError(NOT_CASAOS, "${MESSAGES.getValue(NOT_CASAOS)} (${e.message})")
            }
            val total = try {
                val url = StoreSourceCore.sourceUrl(t.url)
                log("Downloading $url")
                if (StoreSourceCore.isArchive(url)) {
                    val archive = storeAddress { net.archive(url, deadline) }
                    log("Checking ${archive.recipes.size + archive.tooBig.size} recipes")
                    if (archive.tooBig.isNotEmpty()) skipped[AppStoreCore.Skip.TOO_BIG] = archive.tooBig.size
                    for ((id, text) in archive.recipes) take(id, text, null)
                    archive.recipes.size + archive.tooBig.size
                } else {
                    val (body, finalUrl) = storeAddress { net.bytes(url, MAX_INDEX, deadline) }
                    val entries = StoreSourceCore.parseIndex(String(body, Charsets.UTF_8), finalUrl)
                    log("Downloading ${entries.size} recipes")
                    val got = downloadRecipes(entries, deadline, net)
                    entries.forEachIndexed { i, e ->
                        val g = got[i]
                        if (g.text == null) skipped.merge(g.skip!!, 1, Int::plus) else take(e.id, g.text, e.iconUrl)
                    }
                    entries.size
                }
            } catch (e: StoreSourceCore.Invalid) {
                throw ImportError(e.code, MESSAGES[e.code] ?: e.code)
            } catch (e: TooBig) {
                throw ImportError(TOO_BIG_CODE, MESSAGES.getValue(TOO_BIG_CODE))
            } catch (e: IOException) {
                throw ImportError(NETWORK, "Could not download the store: ${e.message ?: e.javaClass.simpleName}")
            }
            val summary = StoreSourceCore.Summary(total, kept.size, skipped)
            log(summaryText(summary))
            if (kept.isEmpty()) throw ImportError(EMPTY, MESSAGES.getValue(EMPTY))
            val meta = JSONObject().put("name", t.name).put("url", t.url)
                .put("checkedAt", System.currentTimeMillis() / 1000).put("summary", summary.json())
            var staged: File? = null
            try {
                // Icons go straight to disk after the recipes: up to 2000 of them would not fit in memory.
                staged = writeStaged(root, t.sid, meta, kept, emptyMap())
                downloadIcons(root, t.sid, staged, kept, iconUrls, deadline, net, log)
                synchronized(LOCK) {
                    if (t.refresh && !File(root, t.sid).isDirectory) throw ImportError(MISSING, "The store was removed during the import")
                    swapIn(root, t.sid, staged)
                }
            } catch (e: IOException) {
                throw ImportError(FAILED, "Could not save the store: ${e.message}")
            } finally {
                if (staged?.exists() == true) staged.deleteRecursively()
            }
        }

        /** One index app's recipe text, or why it was skipped. */
        private class Got(val text: String?, val skip: AppStoreCore.Skip?)

        /**
         * The recipes of an index, 4 at a time. An app whose server refuses it or whose recipe is too big
         * is skipped; a transport failure, the deadline or the store's total size ends the whole import,
         * so a connection that drops half-way never replaces a full copy with a partial one.
         */
        private fun downloadRecipes(entries: List<StoreSourceCore.IndexEntry>, deadline: Long, net: Net): List<Got> {
            val bytes = AtomicLong()
            val stop = AtomicReference<IOException?>()
            val got = parallel(entries) { e ->
                if (stop.get() != null) return@parallel Got(null, AppStoreCore.Skip.DOWNLOAD)
                try {
                    val (body, _) = net.bytes(e.composeUrl, AppStoreCore.MAX_RECIPE.toLong(), deadline)
                    if (bytes.addAndGet(body.size.toLong()) > StoreSourceCore.MAX_ALL_RECIPES) {
                        stop.compareAndSet(null, TooBig())
                        Got(null, AppStoreCore.Skip.DOWNLOAD)
                    } else {
                        Got(String(body, Charsets.UTF_8), null)
                    }
                } catch (x: IOException) {
                    if (transportFailure(x)) stop.compareAndSet(null, x)
                    Got(null, if (x is TooBig) AppStoreCore.Skip.TOO_BIG else AppStoreCore.Skip.DOWNLOAD)
                } catch (x: RuntimeException) {
                    Got(null, AppStoreCore.Skip.DOWNLOAD)
                }
            }
            stop.get()?.let { throw it }
            return got
        }

        /**
         * Fetches the kept apps' icons into [staged]. A missing, failed or non-raster icon is left
         * out, as is any past the deadline, unless the live copy of store [sid] has an icon for the
         * same app id: a refresh that fails to fetch an icon keeps the one it had.
         */
        private fun downloadIcons(
            root: File, sid: String, staged: File, kept: List<Pair<StoreRecipe, String>>, urls: Map<String, String>,
            deadline: Long, net: Net, log: (String) -> Unit,
        ) {
            val wanted = kept.mapIndexedNotNull { n, (recipe, _) -> urls[recipe.id]?.let { Triple(n, recipe.id, it) } }
            if (wanted.isEmpty()) return
            log("Downloading ${wanted.size} icons")
            val previous = synchronized(LOCK) {
                val live = File(root, sid)
                source(live)?.apps?.withIndex()?.associate { (n, r) -> r.id to File(live, "$ICONS/$n") }
            }.orEmpty()
            val bytes = AtomicLong()
            val reused = AtomicLong()
            val saved = parallel(wanted) { (n, id, url) ->
                val fetched = try {
                    if (bytes.get() > MAX_ALL_ICONS) null
                    else net.bytes(url, StoreSourceCore.MAX_ICON.toLong(), deadline).first.takeIf { sniffIcon(it) != null }
                } catch (_: IOException) {
                    null
                } catch (_: RuntimeException) {
                    null
                }
                val icon = fetched ?: previous[id]?.let { f -> synchronized(LOCK) { readFile(f, StoreSourceCore.MAX_ICON) } }
                    ?.takeIf { sniffIcon(it) != null }?.also { reused.incrementAndGet() }
                if (icon == null || bytes.addAndGet(icon.size.toLong()) > MAX_ALL_ICONS) return@parallel false
                try {
                    File(staged, "$ICONS/$n").writeBytes(icon)
                    true
                } catch (_: IOException) {
                    false
                }
            }
            log("Icons: ${saved.count { it }} of ${wanted.size}" + if (reused.get() > 0) ", ${reused.get()} kept from the last copy" else "")
        }

        private fun <T, R> parallel(items: List<T>, work: (T) -> R): List<R> {
            if (items.isEmpty()) return emptyList()
            val pool = Executors.newFixedThreadPool(THREADS) { r -> Thread(r, "app-store-import").apply { isDaemon = true } }
            try {
                return pool.invokeAll(items.map { Callable { work(it) } }).map { it.get() }
            } finally {
                pool.shutdownNow()
            }
        }

        /**
         * Downloads the archive to a temporary file under [tmp] first, so a dropped connection is a network error, not a bad
         * archive. A `.zip` (CasaOS's own store, a codeload zip) is read as a zip, every other archive as a tar.gz.
         */
        private fun readArchive(tmp: File, url: String, deadline: Long): StoreSourceCore.Archive {
            val zip = StoreSourceCore.isZip(url)
            val file = try {
                tmp.mkdirs()
                File.createTempFile("app-store-", if (zip) ".zip" else ".tar.gz", tmp)
            } catch (e: IOException) {
                throw ImportError(FAILED, "Could not save the download: ${e.message}")
            }
            try {
                val (c, _) = connect(url, deadline)
                try {
                    file.outputStream().use { disk ->
                        // A full disk is not a network error.
                        val out = object : OutputStream() {
                            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)
                            override fun write(b: ByteArray, off: Int, len: Int) = try {
                                disk.write(b, off, len)
                            } catch (e: IOException) {
                                throw ImportError(FAILED, "Could not save the download: ${e.message}")
                            }
                        }
                        copyCapped(c, out, StoreSourceCore.MAX_DOWNLOAD, deadline)
                    }
                } finally {
                    c.disconnect()
                }
                val body = file.inputStream().buffered()
                return if (zip) StoreSourceCore.recipesFromZip(body) else StoreSourceCore.recipesFromTarGz(body)
            } finally {
                file.delete()
            }
        }

        // ---- HTTP: https only, at most 5 redirects, byte caps while reading, one deadline per import ----

        /** An https URL with a host and no user info, or null. */
        private fun httpsUrl(s: String): URL? = try {
            val u = URI(s.trim())
            if ("https".equals(u.scheme, ignoreCase = true) && !u.host.isNullOrEmpty() && u.rawUserInfo == null) u.toURL() else null
        } catch (_: URISyntaxException) {
            null
        } catch (_: MalformedURLException) {
            null
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun timeout(deadline: Long): Int {
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) throw Late()
            return minOf(left, REQUEST_TIMEOUT_MS).toInt()
        }

        /** GET [url], following at most 5 redirects, each to https; the connection of the 200 answer and its URL. */
        private fun connect(url: String, deadline: Long): Pair<HttpURLConnection, String> {
            var at = url
            repeat(MAX_REDIRECTS + 1) {
                val u = httpsUrl(at) ?: throw Refused("not an https address")
                val c = u.openConnection() as HttpURLConnection
                c.instanceFollowRedirects = false
                c.useCaches = false
                val t = timeout(deadline)
                c.connectTimeout = t
                c.readTimeout = t
                // The only header beyond the protocol's own: nothing that identifies the phone or its user.
                c.setRequestProperty("User-Agent", USER_AGENT)
                val status = try {
                    c.responseCode
                } catch (e: IOException) {
                    c.disconnect()
                    throw e
                }
                when (status) {
                    200 -> return c to at
                    301, 302, 303, 307, 308 -> {
                        val location = c.getHeaderField("Location")
                        c.disconnect()
                        if (location.isNullOrBlank()) throw Refused("HTTP $status without a location")
                        at = try {
                            URL(u, location.trim()).toString()
                        } catch (_: MalformedURLException) {
                            throw Refused("a redirect to a bad address")
                        }
                    }
                    else -> {
                        c.disconnect()
                        throw Refused("HTTP $status from ${u.host}")
                    }
                }
            }
            throw Refused("more than $MAX_REDIRECTS redirects")
        }

        /** Copies the body to [out], refusing more than [cap] bytes and stopping at the deadline. */
        private fun copyCapped(c: HttpURLConnection, out: OutputStream, cap: Long, deadline: Long) {
            if (c.contentLengthLong > cap) throw TooBig()
            var total = 0L
            val buf = ByteArray(64 * 1024)
            c.inputStream.use { input ->
                while (true) {
                    timeout(deadline)
                    val n = input.read(buf)
                    if (n < 0) return
                    total += n
                    if (total > cap) throw TooBig()
                    out.write(buf, 0, n)
                }
            }
        }

        /** [url]'s body, at most [cap] bytes, and the URL it came from after redirects. */
        private fun fetchBytes(url: String, cap: Long, deadline: Long): Pair<ByteArray, String> {
            val (c, at) = connect(url, deadline)
            try {
                val out = ByteArrayOutputStream()
                copyCapped(c, out, cap, deadline)
                return out.toByteArray() to at
            } finally {
                c.disconnect()
            }
        }

        /** At most [max] bytes of [input], or null when it holds more. */
        private fun readAtMost(input: InputStream, max: Int): ByteArray? {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) return out.toByteArray()
                out.write(buf, 0, n)
                if (out.size() > max) return null
            }
        }

        private fun readFile(f: File, max: Int): ByteArray? = try {
            if (!f.isFile || f.length() > max) null else f.readBytes()
        } catch (_: IOException) {
            null
        }
    }
}
