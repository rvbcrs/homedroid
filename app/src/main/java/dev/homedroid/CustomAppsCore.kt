package dev.homedroid

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** A container image the user added as a module. */
class CustomApp(
    val id: String, val name: String, val image: String,
    val port: Int?, val web: Boolean,
    val volumes: List<String>, val env: Map<String, String>,
    val command: List<String>, val size: String,
)

/**
 * Model, validation and storage of user-defined image modules, kept free of Android so it can be
 * tested. Compose modules ([ComposeAppsCore]) share the file and its reader and writer.
 */
object CustomAppsCore {
    const val FILE = "custom-apps.json"
    /** Where [save] moves a [FILE] that is not a JSON array before it writes a new one. */
    const val BROKEN_SUFFIX = ".broken"
    const val ID_PREFIX = "custom-"
    const val FILES_DIR = "files"
    /** The most custom modules, image and compose together. */
    const val MAX_APPS = 32
    /**
     * The refusal of an entry that belongs to the other parser: an image module has no `kind`, a
     * compose module has `"kind": "compose"`. Loaders pass over it without a log line.
     */
    const val KIND_OTHER = "kind_other"
    /**
     * Ports built-in modules use besides their web UI port, hardcoded in their scripts: AdGuard
     * Home's DNS (1053, and 8443/8853 once encrypted DNS is set up), Fireshare's server (5010),
     * Immich's database and cache (5432, 6379), Romm's database, server and cache (3306, 5095,
     * 6380) and Syncthing's sync port (22000).
     */
    val BUILTIN_INTERNAL_PORTS = setOf(1053, 3306, 5010, 5095, 5432, 6379, 6380, 8443, 8853, 22000)

    private const val MAX_REF = 255
    internal const val MAX_NAME = 40
    private const val MAX_ID_BASE = 32
    private const val MAX_VOLUMES = 16
    private const val MAX_PATH = 255
    private const val MAX_ENV = 64
    private const val MAX_ENV_VALUE = 4096
    private const val MAX_ARGS = 32
    private const val MAX_ARG = 1024
    private const val MAX_SIZE = 32

    private val ID = Regex("custom-[a-z0-9]{1,$MAX_ID_BASE}")
    private val DIGEST = Regex("sha256:[0-9a-f]{64}")
    private val TAG = Regex("[A-Za-z0-9_][A-Za-z0-9_.-]{0,127}")
    private val REF_NAME = Regex("[A-Za-z0-9._:/-]+")
    private val ENV_KEY = Regex("[A-Za-z_][A-Za-z0-9_]{0,63}")

    /** [code] is what the dashboard translates; [detail] is optional context for the English fallback. */
    class Invalid(val code: String, val detail: String = "") : Exception(code)

    /**
     * Accepts `[registry/]repo:tag` and `...@sha256:<hex>`. Tag and registry are split the way
     * [Oci] does it: a colon is a tag separator only after the last `/`.
     */
    fun checkRef(ref: String) {
        if (ref.isEmpty() || ref.length > MAX_REF || ref.any { it.isWhitespace() || it.isISOControl() }) throw Invalid("ref_bad")
        val at = ref.indexOf('@')
        val name = if (at >= 0) ref.substring(0, at) else ref
        if (!REF_NAME.matches(name)) throw Invalid("ref_bad")
        val colon = name.lastIndexOf(':')
        val tagged = colon > name.lastIndexOf('/')
        val repo = if (tagged) name.substring(0, colon) else name
        // Only the first segment (the registry) may carry a port; the rest end up in a URL path.
        val segments = repo.split('/')
        if (segments.any { it.isEmpty() || it == "." || it == ".." } || segments.drop(1).any { ':' in it }) throw Invalid("ref_bad")
        if (at >= 0) {
            // A tag next to a digest would end up in the repository name when pulled.
            if (tagged || !DIGEST.matches(ref.substring(at + 1))) throw Invalid("ref_bad")
            return
        }
        if (!tagged) throw Invalid("ref_floating")
        val tag = name.substring(colon + 1)
        if (!TAG.matches(tag)) throw Invalid("ref_bad")
        if (tag == "latest") throw Invalid("ref_floating")
    }

    /** `custom-` plus the lower-cased alphanumerics of [name], numbered when [taken]. */
    fun idFor(name: String, taken: Set<String>): String {
        val base = name.lowercase().filter { it in 'a'..'z' || it in '0'..'9' }.take(MAX_ID_BASE).ifEmpty { "app" }
        var id = ID_PREFIX + base
        var n = 2
        while (id in taken) {
            val suffix = n++.toString()
            id = ID_PREFIX + base.take(MAX_ID_BASE - suffix.length) + suffix
        }
        return id
    }

    fun fromJson(o: JSONObject): CustomApp {
        if (o.has("kind")) throw Invalid(KIND_OTHER)
        val id = readId(o)
        val name = readName(o)
        val image = o.opt("image") as? String ?: throw Invalid("ref_bad")
        checkRef(image)
        val port = port(o.opt("port"))
        val web = port != null && o.optBoolean("web", false)
        return CustomApp(id, name, image, port, web, volumes(o.opt("volumes")), env(o.opt("env")),
            command(o.opt("command")), readSize(o.opt("size")))
    }

    /** The `id` of a stored module of either kind; throws [Invalid] `id_bad`. */
    internal fun readId(o: JSONObject): String {
        val id = o.opt("id") as? String ?: ""
        if (!ID.matches(id)) throw Invalid("id_bad")
        return id
    }

    /** The trimmed `name` of a stored module of either kind; throws [Invalid] `name_bad`. */
    internal fun readName(o: JSONObject): String {
        val name = (o.opt("name") as? String ?: "").trim()
        if (name.isEmpty() || name.length > MAX_NAME || name.any { it.isISOControl() }) throw Invalid("name_bad")
        return name
    }

    /** A stored size label, "" when absent; throws [Invalid] `size_bad`. */
    internal fun readSize(v: Any?): String {
        if (v == null || v == JSONObject.NULL) return ""
        if (v !is String || v.length > MAX_SIZE) throw Invalid("size_bad")
        return v
    }

    /**
     * Throws [Invalid] `port_internal` when [port] is picked inside [ComposeCore.INTERNAL_RANGE]
     * (see [ComposeCore.internalPortPicked]). [current] is the module's saved port on an edit.
     * Only create and edit call it: stored modules still load.
     */
    fun checkPickedPort(port: Int?, current: Int? = null) {
        if (port != null && ComposeCore.internalPortPicked(effectivePort(port), current?.let(::effectivePort))) throw Invalid("port_internal")
    }

    private fun port(v: Any?): Int? {
        if (v == null || v == JSONObject.NULL) return null
        if (v !is Int && v !is Long) throw Invalid("port_bad")
        val p = (v as Number).toLong()
        if (p < 1 || p > 65535) throw Invalid("port_bad")
        if (p < 1024) throw Invalid("port_low")
        return p.toInt()
    }

    private fun volumes(v: Any?): List<String> {
        if (v == null) return emptyList()
        if (v !is JSONArray || v.length() > MAX_VOLUMES) throw Invalid("volume_bad")
        val out = ArrayList<String>()
        for (i in 0 until v.length()) {
            val path = v.opt(i) as? String ?: throw Invalid("volume_bad")
            if (path.length > MAX_PATH || !path.startsWith("/") || path.endsWith("/") || path.any { it.isISOControl() || it == ':' }) throw Invalid("volume_bad")
            if (path.substring(1).split('/').any { it.isEmpty() || it == "." || it == ".." }) throw Invalid("volume_bad")
            out += path
        }
        if (out.map { volumeName(it) }.toSet().size != out.size) throw Invalid("volume_bad")
        return out
    }

    private fun env(v: Any?): Map<String, String> {
        if (v == null) return emptyMap()
        if (v !is JSONObject || v.length() > MAX_ENV) throw Invalid("env_bad")
        val out = LinkedHashMap<String, String>()
        for (k in v.keys()) {
            val value = v.opt(k) as? String ?: throw Invalid("env_bad")
            if (!ENV_KEY.matches(k) || value.length > MAX_ENV_VALUE || '\u0000' in value) throw Invalid("env_bad")
            out[k] = value
        }
        return out
    }

    private fun command(v: Any?): List<String> {
        if (v == null) return emptyList()
        if (v !is JSONArray || v.length() > MAX_ARGS) throw Invalid("command_bad")
        return (0 until v.length()).map {
            val arg = v.opt(it) as? String ?: throw Invalid("command_bad")
            if (arg.isEmpty() || arg.length > MAX_ARG || '\u0000' in arg) throw Invalid("command_bad")
            arg
        }
    }

    fun toJson(a: CustomApp): JSONObject = JSONObject().apply {
        put("id", a.id); put("name", a.name); put("image", a.image)
        if (a.port != null) put("port", a.port)
        put("web", a.web)
        put("volumes", JSONArray(a.volumes))
        put("env", JSONObject().also { e -> a.env.forEach { (k, v) -> e.put(k, v) } })
        put("command", JSONArray(a.command))
        put("size", a.size)
    }

    /** Never throws: a missing or damaged file means no custom modules, and bad entries are skipped. */
    fun load(file: File, log: (String) -> Unit = {}): List<CustomApp> = readEntries(file, log, ::fromJson) { it.id }

    /**
     * Writes [apps], then every entry of the old file that does not parse as a valid [CustomApp]
     * (a compose module, a hand edit, or an entry from an older or newer Homedroid), unchanged:
     * [load] skips those, so they are not in [apps], but they may still own an installed module,
     * data and an image. A kept image entry with the id of one of [apps] is dropped; a compose
     * entry never is. A file that is not a JSON array is moved to [BROKEN_SUFFIX] first; a file
     * that cannot be read throws [IOException] and stays as it is. Writes beside the target and
     * renames, so a crash never leaves half a file.
     */
    fun save(file: File, apps: List<CustomApp>, log: (String) -> Unit = {}) =
        writeEntries(file, apps.map(::toJson), ::fromJson, log)

    /**
     * Ids of the entries [save] keeps without loading them, compose modules among them; a new
     * module must not reuse one. Throws [IOException] when the file cannot be read.
     */
    fun preservedIds(file: File): Set<String> = keptEntries(file, ::fromJson).orEmpty().mapNotNullTo(HashSet(), ::rawId)

    /**
     * The entries of [file] that [parse] accepts, in file order, at most [MAX_APPS], the first of
     * each id. Never throws: a missing or damaged file gives none. An entry [parse] refuses is
     * logged and skipped, except one of the other kind ([KIND_OTHER]).
     */
    internal fun <T> readEntries(file: File, log: (String) -> Unit, parse: (JSONObject) -> T, id: (T) -> String): List<T> {
        val array = try {
            if (!file.isFile) return emptyList()
            JSONArray(file.readText())
        } catch (e: Exception) {
            log("${file.name}: unreadable (${e.javaClass.simpleName})")
            return emptyList()
        }
        val out = ArrayList<T>()
        for (i in 0 until array.length()) {
            if (out.size >= MAX_APPS) { log("${file.name}: more than $MAX_APPS entries, ignoring the rest"); break }
            val item = try {
                parse(array.optJSONObject(i) ?: throw Invalid("not_object"))
            } catch (e: Invalid) {
                if (e.code != KIND_OTHER) log("${file.name}: entry $i skipped (${e.code})")
                continue
            } catch (e: JSONException) {
                log("${file.name}: entry $i skipped (${e.javaClass.simpleName})")
                continue
            }
            if (out.any { id(it) == id(item) }) { log("${file.name}: entry $i skipped (duplicate ${id(item)})"); continue }
            out += item
        }
        return out
    }

    /**
     * The writer behind both savers: [entries] (each with its `id`), then every entry of the old
     * file that [parse] refuses, unchanged and in file order. A kept entry with the id and the
     * kind (its `kind`, or none) of one of [entries] is dropped; an entry of the other kind is
     * always kept, so an image save never removes a compose module, nor the other way round. See
     * [save]. Throws [IOException] when the file cannot be read or written; then a file that
     * could not be read is left as it was.
     */
    internal fun writeEntries(file: File, entries: List<JSONObject>, parse: (JSONObject) -> Any, log: (String) -> Unit) {
        file.absoluteFile.parentFile?.mkdirs()
        val kept = keptEntries(file, parse) ?: run {
            val broken = File(file.path + BROKEN_SUFFIX)
            broken.delete()
            if (!file.renameTo(broken)) throw IOException("cannot move ${file.name} aside")
            log("${file.name}: not a JSON array; moved to ${broken.name} and written afresh")
            emptyList()
        }
        val written = entries.mapNotNullTo(HashSet()) { e -> rawId(e)?.let { it to rawKind(e) } }
        val out = JSONArray(entries)
        kept.filter { e -> rawId(e)?.let { it to rawKind(e) } !in written }.forEach { out.put(it) }
        val tmp = File(file.path + ".tmp")
        tmp.writeText(out.toString())
        if (!tmp.renameTo(file)) throw IOException("cannot replace ${file.name}")
    }

    /**
     * Entries of [file] that [parse] refuses, in file order; null when the file is not a JSON
     * array. A file that cannot be read throws [IOException]: a read error is not proof that the
     * file is broken, so it must not be moved aside.
     */
    private fun keptEntries(file: File, parse: (JSONObject) -> Any): List<Any>? {
        if (!file.isFile) return emptyList()
        val text = file.readText()
        val array = try {
            JSONArray(text)
        } catch (e: JSONException) {
            return null
        }
        return (0 until array.length()).map { array.get(it) }.filter { entry ->
            entry !is JSONObject || try { parse(entry); false } catch (e: Exception) { true }
        }
    }

    private fun rawId(entry: Any): String? = (entry as? JSONObject)?.opt("id") as? String

    /** An entry's `kind` as text: "" for none (an image module), "compose" for a compose module. */
    private fun rawKind(entry: Any): String = (entry as? JSONObject)?.opt("kind")?.toString().orEmpty()

    /** `/app/data` becomes `app-data`: the folder name under the module's volume directory. */
    fun volumeName(guest: String): String {
        val name = guest.trimStart('/').lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        if (name.isEmpty()) throw Invalid("volume_bad")
        return name
    }

    /** Shell-like split: whitespace separates, quotes group, a backslash escapes outside single quotes. */
    fun splitCommand(line: String): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        var inToken = false
        var quote = ' '
        var i = 0
        while (i < line.length) {
            val c = line[i++]
            when {
                quote == '\'' -> if (c == '\'') quote = ' ' else cur.append(c)
                c == '\\' -> {
                    if (i >= line.length) throw Invalid("command_bad")
                    cur.append(line[i++]); inToken = true
                }
                quote == '"' -> if (c == '"') quote = ' ' else cur.append(c)
                c == '\'' || c == '"' -> { quote = c; inToken = true }
                c.isWhitespace() -> if (inToken) { out += cur.toString(); cur.setLength(0); inToken = false }
                else -> { cur.append(c); inToken = true }
            }
        }
        if (quote != ' ') throw Invalid("command_bad")
        if (inToken) out += cur.toString()
        return out
    }

    fun effectivePort(declared: Int): Int = declared

    /**
     * The definition as one apps.json entry for [Apps.parse]. Every volume lives under the module's
     * own `@data/files` folder, so nothing a definition says can reach another module's data.
     */
    fun toAppDefJson(a: CustomApp): JSONObject {
        val service = JSONObject().apply {
            put("name", "server"); put("image", "server")
            if (a.command.isNotEmpty()) put("run", JSONArray(a.command))
            put("env", JSONObject().also { e -> a.env.forEach { (k, v) -> e.put(k, v) } })
            put("binds", JSONArray(a.volumes.map { JSONArray(listOf("@data/$FILES_DIR/${volumeName(it)}", it)) }))
            put("lowPorts", (a.port ?: Int.MAX_VALUE) < 1024)
        }
        return JSONObject().apply {
            put("id", a.id); put("name", a.name); put("description", "")
            put("port", a.port?.let(::effectivePort) ?: 0)
            put("openable", a.web)
            put("size", a.size)
            put("arches", JSONArray())
            put("custom", true); put("filesDir", FILES_DIR)
            put("images", JSONObject().put("server", a.image))
            put("install", "true"); put("uninstall", "true")
            put("data", JSONArray()); put("run", JSONArray())
            put("services", JSONArray().put(service))
            put("update", JSONObject().put("kind", "oci"))
        }
    }

    /** File-browser root id for module [id]: "custom-kuma" -> "customkuma". */
    fun fileRootId(id: String) = id.filter { it in 'a'..'z' || it in '0'..'9' }

    /**
     * Owners of a taken port that have no name of their own: an internal port of a built-in module,
     * a port of Homedroid itself, and a port the bind probe found in use by another app on the
     * phone. The dashboard translates them; any other owner is a module or deployment name.
     */
    const val OWNER_BUILTIN = "builtin"
    const val OWNER_HOMEDROID = "homedroid"
    const val OWNER_PHONE = "phone"

    /** The owner of whatever already uses [port], or null. Callers leave the module being edited out of [taken]. */
    fun portConflict(port: Int, taken: Map<Int, String>): String? = taken[port]

    /** The English refusal for a taken [port], naming its [owner] (a name or an `OWNER_` code). */
    fun portTakenText(port: Int, owner: String): String {
        val who = when (owner) {
            OWNER_BUILTIN -> "a built-in module"
            OWNER_HOMEDROID -> "Homedroid"
            OWNER_PHONE -> "another app on this phone"
            else -> owner
        }
        return "Port $port is already used by $who. Many apps can listen on another port when you set an environment variable."
    }

    /**
     * Every port a custom module may not use, with its owner. A port with several owners keeps the
     * most specific one: built-in module names, deployments, image modules and every real port of
     * a [compose] module (internal ones too) before [OWNER_BUILTIN] and [OWNER_HOMEDROID].
     * [exceptId] (the module being edited, of either kind) is left out.
     */
    fun takenPorts(
        builtin: Map<Int, String>, deploys: Map<Int, String>, reserved: Set<Int>,
        custom: List<CustomApp>, exceptId: String?, compose: List<ComposeApp> = emptyList(),
    ): Map<Int, String> {
        val out = LinkedHashMap<Int, String>()
        fun add(port: Int, owner: String) { if (port !in out) out[port] = owner }
        builtin.forEach { (port, name) -> add(port, name) }
        deploys.forEach { (port, name) -> add(port, name) }
        custom.filter { it.id != exceptId }.forEach { c -> c.port?.let { add(effectivePort(it), c.name) } }
        compose.filter { it.id != exceptId }.forEach { c -> c.ports.values.forEach { add(it.real, c.name) } }
        BUILTIN_INTERNAL_PORTS.forEach { add(it, OWNER_BUILTIN) }
        reserved.forEach { add(it, OWNER_HOMEDROID) }
        return out
    }

    /** True when [images] image modules and [compose] compose modules leave no room for another ([MAX_APPS] in all). */
    fun limitReached(images: Int, compose: Int): Boolean = images + compose >= MAX_APPS

    /** What follows a saved edit: the update job, a reconcile, or nothing. */
    enum class EditAction { UPDATE, RECONCILE, NONE }

    /**
     * What saving an edit must do. [checkPort]: check the port against the taken list (a module
     * without a port has none to check). [probe]: also try to bind it. [inspect]: read the new image
     * again, for its size. [action]: after the save.
     */
    data class EditPlan(val checkPort: Boolean, val probe: Boolean, val inspect: Boolean, val action: EditAction)

    /**
     * The plan for saving [new] over [old]. Only a changed port is probed, and only while the
     * module is not running: its own process may hold the port, and an unchanged port was checked
     * when it was set. A changed image is read again; an installed module with a changed image is
     * updated. With the same image, reconcile restarts the module only when its Spec changed, and
     * re-syncs domains. A changed image on a module that is not installed needs neither: the next
     * install pulls it.
     */
    fun editPlan(old: CustomApp, new: CustomApp, installed: Boolean, running: Boolean): EditPlan {
        val checkPort = new.port != null
        val portChanged = new.port?.let(::effectivePort) != old.port?.let(::effectivePort)
        val imageChanged = new.image != old.image
        val action = when {
            !imageChanged -> EditAction.RECONCILE
            installed -> EditAction.UPDATE
            else -> EditAction.NONE
        }
        return EditPlan(checkPort, checkPort && portChanged && !running, imageChanged, action)
    }

    /**
     * The HTTP status for an [Oci.InspectError] code: 400 for a reference that is not valid, 502
     * when the registry could not be reached or is busy, and 422 for an image that cannot be used
     * (no_arch, not_found, auth_required, layer_unsupported) or a code this table does not know.
     */
    fun inspectStatus(code: String): Int = when (code) {
        "ref_bad", "ref_floating" -> 400
        "network", "try_later" -> 502
        else -> 422
    }

    /** Warning codes for the form, from what the image declares. */
    fun warnings(ports: List<Int>, volumes: List<String>, entrypoint: List<String>): List<String> = buildList {
        if (ports.isEmpty()) add("no_port")
        if (ports.size > 1) add("many_ports")
        if (ports.isNotEmpty() && ports[0] < 1024) add("low_port")
        if (volumes.isEmpty()) add("no_volumes")
        if (entrypoint.firstOrNull() == "/init") add("init_entrypoint")
    }

    /** `ghcr.io/louislam/uptime-kuma:1.23.16` becomes "Uptime Kuma": the last part of the repository name. */
    fun suggestName(ref: String): String {
        val name = ref.substringBefore('@')
        val repo = if (name.lastIndexOf(':') > name.lastIndexOf('/')) name.substringBeforeLast(':') else name
        return repo.substringAfterLast('/').split('-', '_', '.').filter { it.isNotEmpty() }
            .joinToString(" ") { word -> word.replaceFirstChar { it.uppercaseChar() } }
            .take(MAX_NAME).trim()
    }

    /**
     * The opposite of [splitCommand]: an argument that is empty or holds whitespace, a quote or a
     * backslash is put in double quotes, with `"` and `\` escaped.
     */
    fun joinCommand(args: List<String>): String = args.joinToString(" ") { arg ->
        if (arg.isNotEmpty() && arg.none { it.isWhitespace() || it == '"' || it == '\'' || it == '\\' }) arg
        else "\"" + arg.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    /**
     * A definition sent by the dashboard, given the [id] the server chose. An explicit null for
     * volumes, env or command means empty, and a `commandLine` string is split when no `command`
     * list is sent. Throws [Invalid] like [fromJson].
     */
    fun fromRequest(body: JSONObject, id: String): CustomApp {
        val o = JSONObject(body.toString())
        for (key in listOf("volumes", "env", "command")) if (o.isNull(key)) o.remove(key)
        val line = o.opt("commandLine")
        o.remove("commandLine")
        if (!o.has("command") && line != null && line != JSONObject.NULL) {
            o.put("command", JSONArray(splitCommand(line as? String ?: throw Invalid("command_bad"))))
        }
        o.put("id", id)
        return fromJson(o)
    }
}
