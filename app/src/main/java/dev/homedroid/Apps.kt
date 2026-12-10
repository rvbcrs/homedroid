package dev.homedroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * One process of a multi-service app. It runs in the pulled [image] (a key of
 * [AppDef.images]) or, without one, in Alpine. [run] replaces the image's own command;
 * [args] are appended to it. [binds] map "@data/<dir>" (kept in files/appdata/<app>/<dir>),
 * "@storage" (the app's data location), or "@helpers" (Homedroid helper scripts) onto guest
 * paths. Env values may use {{secret}}, a random per-app password.
 */
class ServiceDef(
    val name: String,
    val image: String?,
    val run: List<String>?,
    val args: List<String>,
    val env: Map<String, String>,
    val binds: List<Pair<String, String>>,
    val sysvipc: Boolean,
    /** Binds ports below 1024: proot then maps them to free high ones (`-p`). */
    val lowPorts: Boolean = false,
)

/** Declarative first-run login protection/setup driver for an app, e.g. "audiobookshelf". */
class AuthSetupSpec(
    val kind: String,
    val dataDir: String = "",
)

/** How an app's updates are detected: "apk", "oci", "stamp", "pypi", or "manual". */
class UpdateSpec(
    val kind: String,
    val packages: List<String> = emptyList(),
    val file: String? = null,
    val target: String? = null,
    val source: String? = null,
    val packageName: String? = null,
    val venv: String? = null,
)

/**
 * An installable app from assets/apps.json. Scripts and [run] execute inside Alpine.
 * [storagePath] is the directory in Alpine holding the app's bulk data, which the user can move
 * to another volume; it is described to them as [storageLabel].
 */
class AppDef(
    val id: String,
    val name: String,
    val description: String,
    val port: Int,
    val size: String,
    val install: String,
    val uninstall: String,
    /** Paths in Alpine with the app's settings and database, wiped by "clear data". */
    val data: List<String>,
    val run: List<String>,
    val env: Map<String, String>,
    val storagePath: String?,
    val storageLabel: String?,
    /** Apps with the same value share one data folder, e.g. Jellyfin and qBittorrent. */
    val storageShared: String?,
    /** A log line worth surfacing (like a generated password): regex plus text with $1. */
    val noticePattern: Regex?,
    val noticeText: String?,
    /** Container images to pull, by key, for [services]. */
    val images: Map<String, String>,
    /** Processes to run; empty means one process: [run] in Alpine. */
    val services: List<ServiceDef>,
    /** Registry architectures the app supports; empty means all. */
    val arches: List<String>,
    val update: UpdateSpec = UpdateSpec(if (images.isNotEmpty()) "oci" else "manual"),
    /** Whether the app can be opened directly via http://<host>:<port>. */
    val openable: Boolean = true,
    val authSetup: AuthSetupSpec? = null,
    /** Connection credentials for services without their own web UI. */
    val connection: ModuleConnection? = null,
    /** The first-run wizard makes the first visitor the admin: show a dismissible "finish setup" notice. */
    val setupNotice: Boolean = false,
    /** A container image the user added, not part of the shipped catalog. */
    val custom: Boolean = false,
    /** Folder under the app's data directory holding the bind sources of a [custom] app. */
    val filesDir: String? = null,
) {
    /** Supervisor names of this app's processes. */
    val serviceNames get() = if (services.isEmpty()) listOf(id) else services.map { "$id-${it.name}" }

    /** Settings key and folder name for this app's data location. */
    val storageKey get() = storageShared ?: id
    val storageFolder get() = storageShared ?: name
}

/** The app directory: what can be installed, and what is. */
class Apps(ctx: Context, private val paths: Paths) {
    private val builtin: List<AppDef> = ctx.assets.open("apps.json").bufferedReader().use { parse(it.readText()) }

    /** Built-in apps plus the user's custom ones; the custom file is re-read when it changes. */
    val catalog: List<AppDef> get() = CustomCatalog.get(customFile(paths.root), builtin, ::logCustom)

    fun custom(): List<CustomApp> = CustomCatalog.load(customFile(paths.root), ::logCustom)

    fun saveCustom(list: List<CustomApp>) = CustomCatalog.save(customFile(paths.root), list, ::logCustom)

    /** Ids in the custom file that [custom] skips but [saveCustom] keeps; a new module must not take one. */
    fun preservedCustomIds(): Set<String> = CustomCatalog.preservedIds(customFile(paths.root))

    private fun logCustom(message: String) { android.util.Log.w("Homedroid", message) }

    private val dir = File(paths.root, "apps").also { it.mkdirs() }

    /** Where [app]'s image [key] is unpacked. */
    fun imageDir(app: AppDef, key: String) = File(paths.root, "images/${app.id}-$key")

    /** Persistent data of [app] that lives outside Alpine and its images. */
    fun dataDir(app: AppDef) = File(paths.root, "appdata/${app.id}")

    /** A random password for [app], created on first use. */
    fun secret(app: AppDef): String {
        val f = File(dataDir(app).also { it.mkdirs() }, ".secret")
        if (!f.exists()) {
            val rnd = java.security.SecureRandom()
            val alphabet = "abcdefghijkmnopqrstuvwxyzABCDEFGHJKLMNPQRSTUVWXYZ23456789"
            f.writeText((1..24).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString(""))
        }
        return f.readText().trim()
    }

    /** The folder with [app]'s library (media, photos), wherever the user put it; null if it has none. */
    fun libraryDir(app: AppDef, cfg: Config, alpine: Alpine): File? {
        val path = app.storagePath ?: return null
        return cfg.storageDir(app)?.let(::File)
            ?: if (app.services.isEmpty()) File(alpine.root, path.trimStart('/')) else File(dataDir(app), "storage")
    }

    /**
     * What moves with [app] to another phone: its settings and database folders and, with
     * [library], its library. The parts are named by position, so both phones must run the same
     * catalog (the cluster requires the same Homedroid version).
     */
    fun archiveRoots(app: AppDef, cfg: Config, alpine: Alpine, library: Boolean): List<AppArchive.Root> {
        val lib = libraryDir(app, cfg, alpine)
        return buildList {
            app.data.forEachIndexed { i, p -> add(AppArchive.Root("data$i", File(alpine.root, p.trim('/')), lib)) }
            add(AppArchive.Root("appdata", dataDir(app), lib))
            if (library && lib != null) add(AppArchive.Root("library", lib))
        }
    }

    /** Other installed apps using the same library as [app]. */
    fun sharing(app: AppDef) = installed().filter { it.id != app.id && app.storageShared != null && it.storageKey == app.storageKey }

    fun isInstalled(app: AppDef) = File(dir, app.id).exists()

    fun installed() = catalog.filter(::isInstalled)

    fun markInstalled(app: AppDef, on: Boolean) {
        val marker = File(dir, app.id)
        if (on) marker.writeText("") else marker.delete()
    }

    companion object {
        fun customFile(root: File) = File(root, CustomAppsCore.FILE)

        /**
         * The other apps of [catalog] that use [app]'s data location. Compared by id: a custom
         * module's [AppDef] is built again on every read of the catalog.
         */
        fun storageSiblings(catalog: List<AppDef>, app: AppDef) = catalog.filter { it.storageKey == app.storageKey && it.id != app.id }

        /** [builtin] followed by [custom]; a definition carrying a built-in id never replaces it. */
        fun merge(builtin: List<AppDef>, custom: List<CustomApp>): List<AppDef> {
            val taken = builtin.mapTo(HashSet()) { it.id }
            return builtin + custom.filter { it.id !in taken }
                .map { parse(JSONArray().put(CustomAppsCore.toAppDefJson(it)).toString()).single() }
        }

        fun parse(json: String): List<AppDef> {
            val arr = JSONArray(json)
            return (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                val images = o.optJSONObject("images")?.toMap().orEmpty()
                AppDef(
                    id = o.getString("id"),
                    name = o.getString("name"),
                    description = o.getString("description"),
                    port = o.getInt("port"),
                    size = o.optString("size"),
                    install = o.getString("install"),
                    uninstall = o.optString("uninstall", "true"),
                    data = o.optJSONArray("data")?.strings().orEmpty(),
                    run = o.getJSONArray("run").let { a -> (0 until a.length()).map(a::getString) },
                    env = o.optJSONObject("env")?.toMap().orEmpty(),
                    storagePath = o.optJSONObject("storage")?.getString("path"),
                    storageLabel = o.optJSONObject("storage")?.optString("label"),
                    storageShared = o.optJSONObject("storage")?.optString("shared")?.ifEmpty { null },
                    noticePattern = o.optJSONObject("notice")?.getString("pattern")?.let(::Regex),
                    noticeText = o.optJSONObject("notice")?.getString("text"),
                    images = images,
                    services = o.optJSONArray("services")?.let { a -> (0 until a.length()).map { service(a.getJSONObject(it)) } }.orEmpty(),
                    arches = o.optJSONArray("arches")?.strings().orEmpty(),
                    update = updateSpec(o.optJSONObject("update"), images),
                    openable = o.optBoolean("openable", true),
                    authSetup = authSetupSpec(o.optJSONObject("authSetup")),
                    setupNotice = o.optBoolean("setupNotice", false),
                    custom = o.optBoolean("custom", false),
                    filesDir = o.optString("filesDir").ifEmpty { null },
                    connection = o.optJSONObject("connection")?.let { connection ->
                        ModuleConnection(connection.getString("username"), connection.getString("passwordFile"))
                    },
                )
            }
        }

        private fun authSetupSpec(o: JSONObject?): AuthSetupSpec? {
            if (o == null) return null
            val kind = o.optString("kind").trim()
            if (kind.isEmpty()) return null
            return AuthSetupSpec(
                kind = kind,
                dataDir = o.optString("dataDir").trim().trim('/'),
            )
        }

        private fun updateSpec(o: JSONObject?, images: Map<String, String>): UpdateSpec {
            if (o == null) return UpdateSpec(if (images.isNotEmpty()) "oci" else "manual")
            return UpdateSpec(
                kind = o.optString("kind").ifEmpty { if (images.isNotEmpty()) "oci" else "manual" },
                packages = o.optJSONArray("packages")?.strings().orEmpty(),
                file = o.optString("file").ifEmpty { null },
                target = o.optString("target").ifEmpty { null },
                source = o.optString("source").ifEmpty { null },
                packageName = o.optString("package").ifEmpty { null },
                venv = o.optString("venv").ifEmpty { null },
            )
        }

        private fun service(o: JSONObject) = ServiceDef(
            name = o.getString("name"),
            image = o.optString("image").ifEmpty { null },
            run = o.optJSONArray("run")?.strings(),
            args = o.optJSONArray("args")?.strings().orEmpty(),
            env = o.optJSONObject("env")?.toMap().orEmpty(),
            binds = o.optJSONArray("binds")?.let { a ->
                (0 until a.length()).map { a.getJSONArray(it).let { b -> b.getString(0) to b.getString(1) } }
            }.orEmpty(),
            sysvipc = o.optBoolean("sysvipc"),
            lowPorts = o.optBoolean("lowPorts"),
        )

        private fun JSONArray.strings() = (0 until length()).map(::getString)

        private fun JSONObject.toMap(): Map<String, String> = keys().asSequence().associateWith(::getString)
    }
}

/**
 * The merged catalog, shared by every [Apps] in the process and kept per custom file. It is re-read
 * when the file's mtime or length differ from the last read (edits from outside the process) or when
 * [save] ran since (a rewrite of the same length within one mtime tick). Free of Android for testing.
 */
object CustomCatalog {
    private class Entry(val modified: Long, val length: Long, val generation: Long, val apps: List<AppDef>)

    private val lock = Any()
    private val entries = HashMap<String, Entry>()
    private var generation = 0L

    /** [builtin] plus the custom definitions in [file]; any failure reading them yields [builtin]. */
    fun get(
        file: File, builtin: List<AppDef>, log: (String) -> Unit = {},
        loader: (File, (String) -> Unit) -> List<CustomApp> = { f, l -> CustomAppsCore.load(f, l) },
    ): List<AppDef> = synchronized(lock) {
        val key = file.absolutePath
        val modified = file.lastModified()
        val length = file.length()
        entries[key]?.takeIf { it.modified == modified && it.length == length && it.generation == generation }?.let { return it.apps }
        val apps = try {
            Apps.merge(builtin, loader(file, log))
        } catch (e: Exception) {
            log("${file.name}: custom modules not loaded (${e.javaClass.simpleName}: ${e.message})")
            builtin
        }
        entries[key] = Entry(modified, length, generation, apps)
        apps
    }

    fun load(file: File, log: (String) -> Unit = {}): List<CustomApp> = synchronized(lock) { CustomAppsCore.load(file, log) }

    fun save(file: File, list: List<CustomApp>, log: (String) -> Unit = {}) = synchronized(lock) {
        CustomAppsCore.save(file, list, log)
        generation++
    }

    fun preservedIds(file: File): Set<String> = synchronized(lock) { CustomAppsCore.preservedIds(file) }
}
