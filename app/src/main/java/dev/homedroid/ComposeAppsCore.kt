package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// The stored definition of a compose module (an entry with "kind": "compose" in custom-apps.json):
// model, validation and storage. ComposeCore translates it into the apps.json shape. No Android imports.

/**
 * The image a written reference is pinned to. [digest] is `<repo as written>@sha256:<64 hex>`;
 * [follow] is true when the reference was written with a tag, so the update check follows it.
 */
data class Pin(val digest: String, val follow: Boolean)

/** The real port of one guest port. [wanted] is the host port the compose file asks for, or null. */
data class PortAssignment(val real: Int, val wanted: Int?)

/**
 * A compose module. [compose] and [files] (env files by name) are the texts as the user saved
 * them. [pins] and [imagePorts] are keyed by image reference as written after interpolation;
 * [ports] by guest port. [uiPort] is the guest port of the Open button, or null. [size] is the
 * total download, as shown.
 */
data class ComposeApp(
    val id: String, val name: String, val compose: String, val files: Map<String, String>,
    val pins: Map<String, Pin>, val imagePorts: Map<String, List<Int>>,
    val ports: Map<Int, PortAssignment>, val uiPort: Int?, val size: String,
)

/**
 * Validation and storage of compose modules. They share [CustomAppsCore.FILE] with image modules
 * and its reader and writer: each saver keeps the entries it cannot parse, so neither drops the
 * other's modules. Validation checks each field's shape and limits; whether the texts still give
 * a project and every image and port has a pin and a real port is checked when the catalog is
 * built ([Apps.merge]).
 */
object ComposeAppsCore {
    const val KIND = "compose"
    const val MAX_COMPOSE = 65536
    const val MAX_FILES = 8
    const val MAX_FILE = 16384
    const val MAX_SERVICES = ComposeCore.MAX_SERVICES
    private const val MAX_FILE_NAME = 255
    private const val MAX_REF = 255

    private val PORT_KEY = Regex("[1-9][0-9]{0,4}")

    /** Throws [CustomAppsCore.Invalid]; an entry without `"kind": "compose"` is [CustomAppsCore.KIND_OTHER]. */
    fun fromJson(o: JSONObject): ComposeApp {
        if (o.opt("kind") != KIND) throw CustomAppsCore.Invalid(CustomAppsCore.KIND_OTHER)
        val id = CustomAppsCore.readId(o)
        val name = CustomAppsCore.readName(o)
        val compose = o.opt("compose") as? String
        if (compose == null || compose.isBlank() || tooBig(compose, MAX_COMPOSE)) bad("compose_bad")
        return ComposeApp(id, name, compose, files(o.opt("files")), pins(o.opt("pins")), imagePorts(o.opt("imagePorts")),
            ports(o.opt("ports")), optPort(o.opt("uiPort")), CustomAppsCore.readSize(o.opt("size")))
    }

    fun toJson(a: ComposeApp): JSONObject = JSONObject().apply {
        put("id", a.id); put("kind", KIND); put("name", a.name)
        put("compose", a.compose)
        put("files", JSONObject().also { f -> a.files.forEach { (name, text) -> f.put(name, text) } })
        put("pins", JSONObject().also { p ->
            a.pins.forEach { (ref, pin) -> p.put(ref, JSONObject().put("digest", pin.digest).put("follow", pin.follow)) }
        })
        put("imagePorts", JSONObject().also { p -> a.imagePorts.forEach { (ref, ports) -> p.put(ref, JSONArray(ports)) } })
        put("ports", JSONObject().also { p ->
            a.ports.toSortedMap().forEach { (guest, port) ->
                p.put(guest.toString(), JSONObject().put("real", port.real).also { if (port.wanted != null) it.put("wanted", port.wanted) })
            }
        })
        if (a.uiPort != null) put("uiPort", a.uiPort)
        put("size", a.size)
    }

    /** Never throws: a missing or damaged file means no compose modules, and bad entries are skipped. */
    fun load(file: File, log: (String) -> Unit = {}): List<ComposeApp> = CustomAppsCore.readEntries(file, log, ::fromJson) { it.id }

    /** Writes [apps] and keeps every entry this kind cannot parse, image modules among them; see [CustomAppsCore.save]. */
    fun save(file: File, apps: List<ComposeApp>, log: (String) -> Unit = {}) =
        CustomAppsCore.writeEntries(file, apps.map(::toJson), ::fromJson, log)

    private fun bad(code: String): Nothing = throw CustomAppsCore.Invalid(code)

    private fun tooBig(text: String, max: Int) = text.length > max || text.toByteArray(Charsets.UTF_8).size > max

    /**
     * Env files by name as written. Names are compared the way [ComposeCore.project] looks them
     * up (`./x` is `x`), so two names for one file are refused; a name must be `.env` or a
     * relative path without `..`.
     */
    private fun files(v: Any?): Map<String, String> {
        if (v == null) return emptyMap()
        if (v !is JSONObject || v.length() > MAX_FILES) bad("files_bad")
        val out = LinkedHashMap<String, String>()
        val keys = HashSet<String>()
        for (name in v.keys()) {
            val text = v.opt(name) as? String ?: bad("files_bad")
            val key = ComposeCore.fileKey(name)
            val path = key.isNotEmpty() && !key.startsWith("/") && key.split('/').none { it == ".." }
            if (!path || name.length > MAX_FILE_NAME || name.any { it.isISOControl() } || !keys.add(key) || tooBig(text, MAX_FILE)) {
                bad("files_bad")
            }
            out[name] = text
        }
        return out
    }

    /** A key of [ComposeApp.pins] and [ComposeApp.imagePorts]: an image reference as written. */
    private fun ref(s: String) = s.isNotEmpty() && s.length <= MAX_REF && s.none { it.isWhitespace() || it.isISOControl() }

    private fun pins(v: Any?): Map<String, Pin> {
        if (v == null) return emptyMap()
        if (v !is JSONObject || v.length() > MAX_SERVICES) bad("pins_bad")
        val out = LinkedHashMap<String, Pin>()
        for (ref in v.keys()) {
            val pin = v.opt(ref) as? JSONObject ?: bad("pins_bad")
            val digest = pin.opt("digest") as? String ?: bad("pins_bad")
            val follow = pin.opt("follow") as? Boolean ?: bad("pins_bad")
            if (!ref(ref) || !pinned(digest)) bad("pins_bad")
            out[ref] = Pin(digest, follow)
        }
        return out
    }

    /** `<repo>@sha256:<64 hex>`, with no tag. */
    private fun pinned(digest: String): Boolean {
        if ('@' !in digest) return false
        return try {
            CustomAppsCore.checkRef(digest)
            true
        } catch (e: CustomAppsCore.Invalid) {
            false
        }
    }

    private fun imagePorts(v: Any?): Map<String, List<Int>> {
        if (v == null) return emptyMap()
        if (v !is JSONObject || v.length() > MAX_SERVICES) bad("ports_bad")
        val out = LinkedHashMap<String, List<Int>>()
        for (ref in v.keys()) {
            val list = v.opt(ref) as? JSONArray ?: bad("ports_bad")
            if (!ref(ref) || list.length() > PortMapCore.MAX_ENTRIES) bad("ports_bad")
            out[ref] = (0 until list.length()).map { port(list.opt(it)) }
        }
        return out
    }

    /** Real ports by guest port; at most one proot port map's worth. */
    private fun ports(v: Any?): Map<Int, PortAssignment> {
        if (v == null) return emptyMap()
        if (v !is JSONObject || v.length() > PortMapCore.MAX_ENTRIES) bad("ports_bad")
        val out = LinkedHashMap<Int, PortAssignment>()
        for (key in v.keys()) {
            if (!PORT_KEY.matches(key)) bad("ports_bad")
            val guest = key.toInt().takeIf { it <= 65535 } ?: bad("ports_bad")
            val a = v.opt(key) as? JSONObject ?: bad("ports_bad")
            out[guest] = PortAssignment(port(a.opt("real")), optPort(a.opt("wanted")))
        }
        return out
    }

    /** Absent and null are no port. */
    private fun optPort(v: Any?): Int? = if (v == null || v == JSONObject.NULL) null else port(v)

    private fun port(v: Any?): Int {
        if (v !is Int && v !is Long) bad("ports_bad")
        val p = (v as Number).toLong()
        if (p < 1 || p > 65535) bad("ports_bad")
        return p.toInt()
    }
}
