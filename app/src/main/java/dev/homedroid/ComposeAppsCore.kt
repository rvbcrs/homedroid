package dev.homedroid

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

// The stored definition of a compose module (an entry with "kind": "compose" in custom-apps.json):
// model, validation and storage, the edit rule, and the Check that pins images and builds the
// report (registry calls passed in). ComposeCore translates it into the apps.json shape. No Android imports.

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
 * total download, as shown. [storeApp] is `<source>/<id>` of the store app the module was made
 * from, or null for a module the user wrote.
 */
data class ComposeApp(
    val id: String, val name: String, val compose: String, val files: Map<String, String>,
    val pins: Map<String, Pin>, val imagePorts: Map<String, List<Int>>,
    val ports: Map<Int, PortAssignment>, val uiPort: Int?, val size: String,
    val storeApp: String? = null,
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
    /** One Check, across all its images, takes at most this long; each request keeps [Oci]'s own timeout. */
    const val CHECK_DEADLINE_MS = 90_000L
    /** The compressed size from which an image gets a `big_image` warning. */
    const val BIG_IMAGE = 1L shl 30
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
            ports(o.opt("ports")), optPort(o.opt("uiPort")), CustomAppsCore.readSize(o.opt("size")),
            readStoreApp(o.opt("storeApp")))
    }

    private val STORE_APP = Regex("(homedroid|[a-f0-9]{12})/[A-Za-z0-9._+-]{1,128}")

    /** `<source>/<id>` of a store app; null or absent is null. Throws `store_app_bad` for anything else. */
    fun readStoreApp(v: Any?): String? {
        if (v == null || v == JSONObject.NULL) return null
        if (v !is String || !STORE_APP.matches(v)) bad("store_app_bad")
        return v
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
        if (a.storeApp != null) put("storeApp", a.storeApp)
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

    // ---- editing ----

    /**
     * What follows saving [new] over [old]. The same images (the same pins, stored under the same
     * keys): a reconcile, which restarts only services whose Spec changed. Another image on an
     * [installed] module: the update job, which pulls what changed and removes image folders no
     * longer used. An image key follows the first service using the image, so a renamed or
     * removed service counts. Another image on a module that is not installed: nothing, the next
     * install pulls it.
     */
    fun editAction(old: ComposeApp, new: ComposeApp, installed: Boolean): CustomAppsCore.EditAction = when {
        old.pins == new.pins && imageKeys(old) == imageKeys(new) -> CustomAppsCore.EditAction.RECONCILE
        installed -> CustomAppsCore.EditAction.UPDATE
        else -> CustomAppsCore.EditAction.NONE
    }

    /** Image key to pinned reference, as [ComposeCore.toAppDefJson] names them. */
    private fun imageKeys(app: ComposeApp): Map<String, String?> {
        val out = LinkedHashMap<String, String?>()
        val seen = HashSet<String>()
        for (s in ComposeCore.project(app.compose, app.files, arch = "").services) {
            if (seen.add(s.image)) out[s.name] = app.pins[s.image]?.digest
        }
        return out
    }

    /**
     * [app] re-pinned: [newPins] and [imagePorts] (both by written reference) replace its own,
     * and [size] its size. Real ports, texts and every other field stay.
     */
    fun repin(app: ComposeApp, newPins: Map<String, Pin>, imagePorts: Map<String, List<Int>>, size: String): ComposeApp =
        app.copy(pins = newPins, imagePorts = imagePorts, size = size)

    /**
     * What the update of a followed tag does to [app], before anything is pulled. [available]
     * maps written references to the pinned reference their tag points to now; only references the
     * module pins with `follow` count. Each new image is read by [inspect] for its ports (throws
     * [Oci.InspectError]), the pins move, and [ComposeCore.assignPorts] runs with the stored real
     * ports, so only guest ports the new images add get one. A port that cannot be given a real
     * port, or a compose file that no longer reads, is an [java.io.IOException] with an English
     * message. The size is added up again only when every image was read.
     */
    fun refollow(
        app: ComposeApp, available: Map<String, String>, inspect: (String) -> ImageInfo,
        taken: Map<Int, String>, inUse: (Int) -> Boolean,
    ): ComposeApp {
        val moving = available.filter { (ref, _) -> app.pins[ref]?.follow == true }
        if (moving.isEmpty()) return app
        val pins = LinkedHashMap(app.pins)
        val imagePorts = LinkedHashMap(app.imagePorts)
        val bytes = HashMap<String, Long>()
        for ((ref, digest) in moving) {
            val info = inspect(digest)
            pins[ref] = Pin(digest, true)
            imagePorts[ref] = info.ports
            bytes[ref] = info.bytes
        }
        val size = if (pins.keys.all { it in bytes }) ComposeCore.sizeLabel(bytes.values.sum()) else app.size
        val repinned = repin(app, pins, imagePorts, size)
        val project = ComposeCore.project(app.compose, app.files, arch = "")
        if (project.lines.any { it.level == ComposeCore.LEVEL_REFUSE }) throw java.io.IOException("The compose file of ${app.name} no longer reads; edit it and update again")
        val assigned = ComposeCore.assignPorts(project, imagePorts, app.ports, taken, inUse)
        assigned.lines.firstOrNull { it.level == ComposeCore.LEVEL_REFUSE }?.let { line ->
            throw java.io.IOException("No free port for port ${line.params["port"]} of ${app.name}; free a port and update again")
        }
        return repinned.copy(ports = assigned.ports)
    }

    // ---- requests ----

    /** The texts of a dashboard request: the compose file, and env files by name as written. */
    class Texts(val compose: String, val files: Map<String, String>)

    /**
     * The `compose` and `files` of a request (`files` absent or null: none). Throws
     * [CustomAppsCore.Invalid]: `too_big` for a text over its limit, `files_bad` for any other
     * shape problem (a compose that is not text, too many files, a name [fromJson] refuses).
     */
    fun requestTexts(body: JSONObject): Texts {
        val compose = body.opt("compose") as? String ?: bad("files_bad")
        if (tooBig(compose, MAX_COMPOSE)) bad("too_big")
        val v = body.opt("files").takeIf { it != JSONObject.NULL }
        if (v is JSONObject) for (name in v.keys()) (v.opt(name) as? String)?.let { if (tooBig(it, MAX_FILE)) bad("too_big") }
        return Texts(compose, files(v))
    }

    /** The `pins` of a request by written reference (absent or null: none); throws `pins_bad`. */
    fun requestPins(body: JSONObject): Map<String, Pin> = pins(body.opt("pins").takeIf { it != JSONObject.NULL })

    // ---- check ----

    /** Refusals after which a service has no image to look up. */
    private val NO_IMAGE = setOf("image_bad", "build_only")

    /** What the image step of a check found, by written reference. [bytes]: the images read in this check. */
    class Images(
        val pins: Map<String, Pin>, val imagePorts: Map<String, List<Int>>, val bytes: Map<String, Long>,
        val lines: List<ComposeCore.Line>,
    )

    /**
     * Pins every image of [project], once per written reference. A reference that [stored] has a
     * pin for keeps it and its stored ports, without the network, so an edit never moves a pin
     * and works offline. Any other reference takes the [requested] pin (the one the user saw in
     * the report) when it is written with a tag and no digest ([ComposeCore.followed]) and the
     * pin's repository is the reference's, else what [resolve] gives for its tag or digest,
     * and its image is read by that digest with [inspect]. When a check reads an image anyway, it
     * also tries to read the kept pins by digest, for the total size and the warnings (a digest is
     * content-addressed: nothing moves). That read is best effort: a kept pin whose image cannot
     * be read (a pruned digest, a busy registry) gets no line, and the total falls back to the
     * stored size, so an edit is never refused over an image it does not change. [resolve] and
     * [inspect] throw [Oci.InspectError]; for any other reference a failure is a refusal
     * ([inspectCode]) on the image line of the first service using it, and it gets no pin.
     * Services [ComposeCore.project] refused an image for are skipped. Warns `big_image` for an
     * image of [BIG_IMAGE] or more, and `init_entrypoint` for a service that starts the image's `/init`.
     */
    fun pinImages(
        project: ComposeCore.Project, stored: ComposeApp?, requested: Map<String, Pin>,
        resolve: (String) -> String, inspect: (String) -> ImageInfo,
    ): Images {
        val unusable = project.lines.filter { it.level == ComposeCore.LEVEL_REFUSE && it.code in NO_IMAGE }.mapTo(HashSet()) { it.service }
        val first = LinkedHashMap<String, ComposeCore.Service>()   // written reference → the first service using it
        for (s in project.services) if (s.image.isNotEmpty() && s.name !in unusable) first.putIfAbsent(s.image, s)
        val online = first.keys.any { stored?.pins?.get(it) == null }
        val pins = LinkedHashMap<String, Pin>()
        val imagePorts = LinkedHashMap<String, List<Int>>()
        val bytes = HashMap<String, Long>()
        val entrypoints = HashMap<String, List<String>>()
        val lines = ArrayList<ComposeCore.Line>()
        for ((ref, s) in first) {
            val kept = stored?.pins?.get(ref)
            if (kept != null) {
                pins[ref] = kept
                imagePorts[ref] = stored.imagePorts[ref].orEmpty()
                if (!online) continue
            }
            try {
                // A digest written in the file is never replaced: a requested pin applies to a tag only.
                val digest = kept?.digest
                    ?: requested[ref]?.digest?.takeIf { ComposeCore.followed(ref) && ComposeCore.repository(it) == ComposeCore.repository(ref) }
                    ?: resolve(ComposeCore.pullRef(ref))
                val info = inspect(digest)
                if (kept == null) {
                    pins[ref] = Pin(digest, ComposeCore.followed(ref))
                    imagePorts[ref] = info.ports
                }
                bytes[ref] = info.bytes
                entrypoints[ref] = info.entrypoint
                if (info.bytes >= BIG_IMAGE) lines += ComposeCore.Line(ComposeCore.LEVEL_WARN, "big_image", s.imageLine, s.name)
            } catch (e: Oci.InspectError) {
                // A kept pin stays as stored, read or not: Check and Save never move it.
                if (kept == null) lines += ComposeCore.Line(ComposeCore.LEVEL_REFUSE, inspectCode(e.code), s.imageLine, s.name)
            }
        }
        for (s in project.services) {
            val image = entrypoints[s.image] ?: continue
            if ((s.entrypoint ?: image).firstOrNull() == "/init") {
                lines += ComposeCore.Line(ComposeCore.LEVEL_WARN, "init_entrypoint", s.imageLine, s.name)
            }
        }
        return Images(pins, imagePorts, bytes, lines)
    }

    /**
     * The report code of an [Oci.InspectError] code: `inspect_<code>`. A reference [Oci] cannot
     * parse is the compose file's `image_bad`; a code this list does not know reads as
     * `inspect_network`.
     */
    fun inspectCode(code: String): String =
        if (code == "ref_bad") "image_bad" else "inspect_$code".takeIf { it in ComposeCore.CODES } ?: "inspect_network"

    /** A service as the report lists it: its written [image] (null without one), [pinned] reference, image [size]. */
    data class ServiceRow(val name: String, val image: String?, val pinned: String?, val size: String?, val adapted: Boolean)

    /**
     * What Check returns, and what create and edit save. [assigned]: real ports by guest port;
     * [ports]: the same as report rows. [uiPort] is the suggested Open button port.
     */
    class Report(
        val name: String, val size: String, val files: List<String>, val services: List<ServiceRow>,
        val lines: List<ComposeCore.Line>, val ports: List<ComposeCore.PortRow>, val uiPort: Int?,
        val pins: Map<String, Pin>, val imagePorts: Map<String, List<Int>>, val assigned: Map<Int, PortAssignment>,
    ) {
        /** No refusal: the module can be saved. */
        val ok: Boolean get() = lines.none { it.level == ComposeCore.LEVEL_REFUSE }

        /** Guest ports the Open button may use. */
        val published: List<Int> get() = ports.filter { it.published }.map { it.guest }

        /** The module a save stores. */
        fun app(id: String, name: String, texts: Texts, uiPort: Int?, storeApp: String? = null) =
            ComposeApp(id, name, texts.compose, texts.files, pins, imagePorts, assigned, uiPort, size, storeApp)

        fun json(): JSONObject = JSONObject()
            .put("ok", ok).put("name", name).put("size", size)
            .put("files", JSONArray(files))
            .put("services", JSONArray(services.map { s ->
                JSONObject().put("name", s.name).put("image", s.image ?: JSONObject.NULL).put("pinned", s.pinned ?: JSONObject.NULL)
                    .put("size", s.size ?: JSONObject.NULL).put("adapted", s.adapted)
            }))
            .put("lines", linesJson(lines))
            .put("ports", JSONArray(ports.map { p ->
                JSONObject().put("guest", p.guest).put("real", p.real).put("wanted", p.wanted ?: JSONObject.NULL)
                    .put("published", p.published).put("loopback", p.loopback).put("service", p.service)
            }))
            .put("uiPort", uiPort ?: JSONObject.NULL)
            .put("pins", JSONObject().also { o ->
                pins.forEach { (ref, pin) -> o.put(ref, JSONObject().put("digest", pin.digest).put("follow", pin.follow)) }
            })
    }

    /** Report lines as JSON: `{level, code, line, service, params}`, service null for the whole file. */
    fun linesJson(lines: List<ComposeCore.Line>): JSONArray = JSONArray(lines.map { l ->
        JSONObject().put("level", l.level).put("code", l.code).put("line", l.line).put("service", l.service ?: JSONObject.NULL)
            .put("params", JSONObject().also { p -> l.params.forEach { (k, v) -> p.put(k, v) } })
    })

    /**
     * The report for [project] with its [images]. [stored] is the module being edited, or null:
     * its real ports stay ([ComposeCore.assignPorts]), its name and a still published UI port are
     * suggested, and its size stands when no image was read. [taken] leaves the module out.
     * [probe] says whether something on the phone holds a port; while the module is [running],
     * its own real ports are not asked about (its processes hold them). The suggested UI port is
     * otherwise the first published guest port; the name is the compose `name:`, else the first
     * service's name in the file.
     */
    fun report(
        project: ComposeCore.Project, images: Images, stored: ComposeApp?, taken: Map<Int, String>,
        running: Boolean, probe: (Int) -> Boolean, adaptations: List<ComposeCore.Adaptation>,
    ): Report {
        val own = if (running && stored != null) stored.ports.values.mapTo(HashSet()) { it.real } else emptySet()
        val assigned = ComposeCore.assignPorts(project, images.imagePorts, stored?.ports.orEmpty(), taken) { it !in own && probe(it) }
        val rows = ComposeCore.portRows(project, images.imagePorts, assigned.ports)
        val published = rows.filter { it.published }.map { it.guest }
        val services = project.services.map { s ->
            ServiceRow(s.name, s.image.ifEmpty { null }, images.pins[s.image]?.digest,
                images.bytes[s.image]?.let(ComposeCore::sizeLabel), ComposeCore.adaptationFor(s, adaptations) != null)
        }
        val size = when {
            images.pins.isEmpty() -> ""
            images.pins.keys.all { it in images.bytes } -> ComposeCore.sizeLabel(images.pins.keys.sumOf { images.bytes.getValue(it) })
            else -> stored?.size.orEmpty()
        }
        val name = stored?.name
            ?: (project.name ?: project.services.minByOrNull { it.line }?.original).orEmpty().trim().take(CustomAppsCore.MAX_NAME).trim()
        return Report(
            name, size, project.envFiles, services,
            project.lines + ComposeCore.adaptationLines(project, adaptations) + images.lines + assigned.lines,
            rows, stored?.uiPort?.takeIf { it in published } ?: published.firstOrNull(),
            images.pins, images.imagePorts, assigned.ports,
        )
    }
}
