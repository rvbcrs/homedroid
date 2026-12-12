package dev.homedroid

import dev.homedroid.ComposeCore.ok
import org.json.JSONArray
import org.json.JSONObject

// Pure logic for the app store: reads one CasaOS-format docker-compose recipe, generates the
// `.env` its `$AppID`/`$PUID`/`$PGID`/`$TZ` variables expect, decides whether it can run as a
// module, and labels it. No Android imports.

data class Tested(val date: String, val abis: List<String>, val device: String, val notes: String)

data class StoreRecipe(
    val id: String,
    val title: String,
    val tagline: String,
    val category: String,
    val architectures: List<String>,
    val icon: String?,
    val portMap: Int?,
    val tested: Tested?,
)

object AppStoreCore {
    const val MAX_RECIPE = ComposeAppsCore.MAX_COMPOSE
    private const val MAX_TITLE = 100
    private const val MAX_TAGLINE = 500
    private const val MAX_CATEGORY = 40
    private const val MAX_ENV_ID = 50
    private val LOCALES = listOf("en_us", "en_US", "en")
    private val TRUE = setOf("true", "yes", "on", "1")

    enum class Skip { ARCH, REFUSED, PRIVILEGED, TOO_BIG, DOWNLOAD }

    /** The recipe's store metadata, or null when [compose] is not YAML, has no services or has no `x-casaos` map. */
    fun read(id: String, compose: String): StoreRecipe? {
        val root = parse(compose) as? YMap ?: return null
        if (root.entries["services"] == null) return null
        val casa = root.entries["x-casaos"]?.value as? YMap ?: return null
        val c = casa.entries
        return StoreRecipe(
            id = id,
            title = text(c["title"]?.value).ifEmpty { id }.take(MAX_TITLE),
            tagline = text(c["tagline"]?.value).take(MAX_TAGLINE),
            category = text(c["category"]?.value).take(MAX_CATEGORY),
            architectures = ((c["architectures"]?.value as? YList)?.items.orEmpty())
                .mapNotNull { (it as? YScalar)?.takeIf { s -> !s.isNull }?.value }.map(::casaArch),
            icon = scalar(c["icon"]?.value),
            portMap = scalar(c["port_map"]?.value)?.trim()?.toIntOrNull()?.takeIf { it in 1..65535 },
            tested = tested(root.entries["x-homedroid"]?.value),
        )
    }

    /** The `AppID` the recipe's bind paths use: lowercase `[a-z0-9-]`, at most 50 characters. */
    fun envId(id: String): String =
        id.replace("+", "-plus-").lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(MAX_ENV_ID).trim('-')
            .ifEmpty { "app" }

    fun env(id: String, timeZone: String): String = "AppID=${envId(id)}\nPUID=1000\nPGID=1000\nTZ=$timeZone\n"

    fun archOfAbi(abi: String): String = when (abi) {
        "arm64-v8a" -> "arm64"
        "armeabi-v7a" -> "arm"
        "x86_64" -> "amd64"
        else -> abi
    }

    fun casaArch(a: String): String = when (val l = a.trim().lowercase()) {
        "arm64", "aarch64" -> "arm64"
        "arm", "arm-7", "armv7", "armhf" -> "arm"
        "amd64", "x86_64" -> "amd64"
        else -> l
    }

    /** Why this recipe cannot be a module on [arch], or null to keep it. */
    fun skip(recipe: StoreRecipe, compose: String, arch: String, timeZone: String): Skip? {
        val env = env(recipe.id, timeZone)
        if (compose.toByteArray(Charsets.UTF_8).size > MAX_RECIPE || env.toByteArray(Charsets.UTF_8).size > ComposeAppsCore.MAX_FILE) {
            return Skip.TOO_BIG
        }
        if (recipe.architectures.isNotEmpty() && recipe.architectures.none { it == arch }) return Skip.ARCH
        val root = parse(compose) as? YMap ?: return Skip.REFUSED
        val services = root.entries["services"]?.value as? YMap
        if (services?.entries?.values?.any { privileged(it.value) } == true) return Skip.PRIVILEGED
        if (!ComposeCore.project(compose, mapOf(".env" to env), arch).ok) return Skip.REFUSED
        return null
    }

    /** `tested` for an own recipe checked on this arch, `homedroid` for any other own recipe, else `external`. */
    fun label(recipe: StoreRecipe, own: Boolean, arch: String): String = when {
        own && recipe.tested?.abis.orEmpty().any { archOfAbi(it) == arch } -> "tested"
        own -> "homedroid"
        else -> "external"
    }

    fun toJson(r: StoreRecipe): JSONObject = JSONObject().apply {
        put("id", r.id)
        put("title", r.title)
        put("tagline", r.tagline)
        put("category", r.category)
        put("architectures", JSONArray(r.architectures))
        r.icon?.let { put("icon", it) }
        r.portMap?.let { put("portMap", it) }
        r.tested?.let {
            put("tested", JSONObject().put("date", it.date).put("abis", JSONArray(it.abis)).put("device", it.device).put("notes", it.notes))
        }
    }

    /** What [toJson] wrote; null for a damaged entry. */
    fun fromJson(o: JSONObject): StoreRecipe? {
        val t = o.opt("tested")
        val tested = if (t == null) null else Tested(
            str(t, "date") ?: return null, strings((t as? JSONObject)?.opt("abis")) ?: return null,
            str(t, "device") ?: return null, str(t, "notes") ?: return null,
        )
        val port = o.opt("portMap")
        if (port != null && (port !is Int || port !in 1..65535)) return null
        return StoreRecipe(
            id = str(o, "id") ?: return null,
            title = str(o, "title") ?: return null,
            tagline = str(o, "tagline") ?: return null,
            category = str(o, "category") ?: return null,
            architectures = strings(o.opt("architectures")) ?: return null,
            icon = o.opt("icon")?.let { it as? String ?: return null },
            portMap = port as Int?,
            tested = tested,
        )
    }

    private fun str(o: Any?, key: String): String? = (o as? JSONObject)?.opt(key) as? String

    private fun strings(a: Any?): List<String>? {
        if (a !is JSONArray) return null
        return List(a.length()) { a.opt(it) as? String ?: return null }
    }

    private fun parse(text: String): YNode? = try { YamlCore.parse(text) } catch (_: YamlCore.Error) { null }

    private fun scalar(v: YNode?): String? = (v as? YScalar)?.takeIf { !it.isNull }?.value

    private fun privileged(service: YNode?): Boolean =
        scalar((service as? YMap)?.entries?.get("privileged")?.value)?.lowercase() in TRUE

    /** A string, or a map of locales: `en_us`, `en_US`, `en`, else the first value. */
    private fun text(v: YNode?): String = when (v) {
        is YScalar -> if (v.isNull) "" else v.value
        is YMap -> {
            val pick = LOCALES.firstNotNullOfOrNull { scalar(v.entries[it]?.value) }
                ?: v.entries.values.firstNotNullOfOrNull { scalar(it.value) }
            pick.orEmpty()
        }
        else -> ""
    }.trim()

    private fun tested(v: YNode?): Tested? {
        val m = (v as? YMap)?.entries ?: return null
        val date = scalar(m["tested"]?.value) ?: return null
        val abis = (m["abis"]?.value as? YList)?.items ?: return null
        val names = abis.map { scalar(it) ?: return null }
        return Tested(date, names, scalar(m["device"]?.value).orEmpty(), scalar(m["notes"]?.value).orEmpty())
    }
}
