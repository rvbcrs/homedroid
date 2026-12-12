package dev.homedroid

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import org.json.JSONTokener
import java.io.EOFException
import java.io.InputStream
import java.io.PushbackInputStream
import java.net.URI
import java.net.URISyntaxException
import java.security.MessageDigest
import java.util.zip.GZIPInputStream
import java.util.zip.ZipException
import java.util.zip.ZipInputStream

// Pure logic for reading an app store source: the URL rules, the `index.json` form and the
// recipes inside a `.tar.gz` (a GitHub repository archive) or a `.zip` (CasaOS's own store).
// The archive is read in memory only: nothing in it is ever used as a file path. No Android imports.

object StoreSourceCore {
    const val MAX_DOWNLOAD = 32L shl 20
    const val MAX_EXPANDED = 64L shl 20
    const val MAX_ALL_RECIPES = 16L shl 20
    const val MAX_APPS = 2000
    const val MAX_SOURCES = 20
    const val MAX_ICON = 256 * 1024

    private const val BAD_URL = "store_url_bad"
    private const val TOO_BIG = "store_too_big"
    private const val NOT_CASAOS = "store_not_casaos"
    private const val EMPTY = "store_empty"

    /** [code] is one of `store_url_bad`, `store_too_big`, `store_not_casaos`, `store_empty`. */
    class Invalid(val code: String) : Exception(code)

    data class IndexEntry(val id: String, val composeUrl: String, val iconUrl: String?)

    /** [recipes]: app id to compose text. [tooBig]: ids whose recipe is over [AppStoreCore.MAX_RECIPE] (body never read). */
    data class Archive(val recipes: Map<String, String>, val tooBig: Set<String>)

    data class Summary(val total: Int, val kept: Int, val skipped: Map<AppStoreCore.Skip, Int>) {
        fun json(): JSONObject {
            val s = JSONObject()
            for (k in AppStoreCore.Skip.values()) s.put(skipKey(k), skipped[k] ?: 0)
            return JSONObject().put("total", total).put("kept", kept).put("skipped", s)
        }

        private fun skipKey(k: AppStoreCore.Skip) = when (k) {
            AppStoreCore.Skip.ARCH -> "arch"
            AppStoreCore.Skip.REFUSED -> "refused"
            AppStoreCore.Skip.PRIVILEGED -> "privileged"
            AppStoreCore.Skip.TOO_BIG -> "tooBig"
            AppStoreCore.Skip.DOWNLOAD -> "download"
        }
    }

    // ---- URLs ----

    private val GITHUB = Regex("^/([\\w.-]+)/([\\w.-]+?)(?:\\.git)?(?:/tree/([\\w./-]+))?$")
    private val INDEX_ID = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,127}$")
    /** ASCII only, as [INDEX_ID] and `ComposeAppsCore.STORE_APP`: on Android (ICU) `\w` would also take letters such as `é`. */
    internal val RECIPE_ID = Regex("^[A-Za-z0-9_.+-]{1,110}$")

    private fun httpsUri(s: String): URI {
        val u = try {
            URI(s)
        } catch (e: URISyntaxException) {
            throw Invalid(BAD_URL)
        }
        if (!"https".equals(u.scheme, ignoreCase = true) || u.host.isNullOrEmpty() || u.rawUserInfo != null) throw Invalid(BAD_URL)
        return u
    }

    /** The URL to fetch for what the user typed: a store archive, an `index.json`, or a repository turned into its archive. */
    fun sourceUrl(input: String): String {
        val u = httpsUri(input.trim())
        val host = u.host.lowercase()
        val authority = if (u.port == -1) host else "$host:${u.port}"
        val path = u.rawPath.orEmpty()
        val query = u.rawQuery?.let { "?$it" }.orEmpty()
        if (host == "github.com" && u.port == -1) {
            val m = GITHUB.matchEntire(path.trimEnd('/'))
            if (m != null) {
                val (owner, repo, branch) = m.destructured
                val ref = if (branch.isEmpty()) "HEAD" else "refs/heads/$branch"
                if (branch.isEmpty() || branch.split('/').none { it.isEmpty() || it == ".." }) {
                    return "https://codeload.github.com/$owner/$repo/tar.gz/$ref"
                }
                throw Invalid(BAD_URL)
            }
        }
        if (path.endsWith(".tar.gz") || path.endsWith(".zip") || host == "codeload.github.com" || path.endsWith(".json")) {
            return "https://$authority$path$query"
        }
        return "https://$authority${path.trimEnd('/')}/index.json$query"
    }

    fun isArchive(url: String): Boolean {
        val u = try {
            URI(url.trim())
        } catch (e: URISyntaxException) {
            return false
        }
        val path = u.rawPath.orEmpty()
        return path.endsWith(".tar.gz") || path.endsWith(".zip") || u.host?.lowercase() == "codeload.github.com"
    }

    /**
     * Whether the archive at [url] is read as a `.zip`: its path ends in `.zip`, or it is a
     * codeload.github.com archive whose format segment (`/<owner>/<repo>/zip/<ref>`) is `zip`.
     * Every other archive is read as a tar.gz.
     */
    fun isZip(url: String): Boolean {
        val u = try {
            URI(url.trim())
        } catch (e: URISyntaxException) {
            return false
        }
        val path = u.rawPath.orEmpty()
        return path.endsWith(".zip") || (u.host?.lowercase() == "codeload.github.com" && path.split('/').getOrNull(3) == "zip")
    }

    /** A short stable id for a store: the first 12 hex characters of SHA-256 of [sourceUrl]. */
    fun sourceId(url: String): String =
        MessageDigest.getInstance("SHA-256").digest(sourceUrl(url).toByteArray()).joinToString("") { "%02x".format(it) }.take(12)

    // ---- index.json ----

    fun parseIndex(json: String, indexUrl: String): List<IndexEntry> {
        val root = try {
            JSONTokener(json).nextValue()
        } catch (e: JSONException) {
            throw Invalid(NOT_CASAOS)
        }
        val apps: JSONArray
        var baseUrl: String? = null
        when (root) {
            is JSONArray -> apps = root
            is JSONObject -> {
                apps = root.optJSONArray("apps") ?: throw Invalid(NOT_CASAOS)
                baseUrl = (root.opt("base_url") as? String)?.trim()?.takeIf { it.isNotEmpty() }
            }
            else -> throw Invalid(NOT_CASAOS)
        }
        if (apps.length() > MAX_APPS) throw Invalid(NOT_CASAOS)
        if (apps.length() == 0) throw Invalid(EMPTY)
        val index = try {
            URI(indexUrl)
        } catch (e: URISyntaxException) {
            throw Invalid(NOT_CASAOS)
        }
        val base = if (baseUrl == null) index else try {
            URI(index.resolve(baseUrl).toString().trimEnd('/') + "/")
        } catch (e: IllegalArgumentException) {
            throw Invalid(NOT_CASAOS)
        } catch (e: URISyntaxException) {
            throw Invalid(NOT_CASAOS)
        }
        val seen = HashSet<String>()
        val out = ArrayList<IndexEntry>(apps.length())
        for (i in 0 until apps.length()) {
            val o = apps.optJSONObject(i) ?: throw Invalid(NOT_CASAOS)
            val id = o.opt("id") as? String
            if (id == null || !INDEX_ID.matches(id) || !seen.add(id)) throw Invalid(NOT_CASAOS)
            val compose = o.opt("compose_url") as? String
            if (compose.isNullOrBlank()) throw Invalid(NOT_CASAOS)
            // icons are optional: one that is not https or does not resolve is dropped, the app stays
            val icon = (o.opt("icon") as? String)?.takeIf { it.isNotBlank() }
            out.add(IndexEntry(id, resolve(base, compose), icon?.let { try { resolve(base, it) } catch (e: Invalid) { null } }))
        }
        return out
    }

    private fun resolve(base: URI, ref: String): String {
        val u = try {
            base.resolve(ref.trim().removePrefix("/"))
        } catch (e: IllegalArgumentException) {
            throw Invalid(NOT_CASAOS)
        }
        if (!"https".equals(u.scheme, ignoreCase = true) || u.host.isNullOrEmpty()) throw Invalid(NOT_CASAOS)
        return u.toString()
    }

    // ---- tar.gz ----

    private const val BLOCK = 512
    private const val EXT_MAX = 1 shl 20

    /**
     * Reads the recipes of a store archive. Only regular-file entries whose path passes [recipeId]
     * are kept. Every byte read from the decompressed stream counts against [MAX_EXPANDED]. Closes [input].
     */
    fun recipesFromTarGz(input: InputStream): Archive {
        val recipes = LinkedHashMap<String, String>()
        val tooBig = LinkedHashSet<String>()
        try {
            GZIPInputStream(input).use { TarReader(it).read(recipes, tooBig) }
        } catch (e: ZipException) {
            throw Invalid(NOT_CASAOS)
        } catch (e: EOFException) {
            throw Invalid(NOT_CASAOS)
        } catch (e: RuntimeException) {
            // malformed header or pax input must never escape as an unclassified exception; stream IOExceptions still propagate
            throw Invalid(NOT_CASAOS)
        }
        if (recipes.isEmpty() && tooBig.isEmpty()) throw Invalid(EMPTY)
        return Archive(recipes, tooBig)
    }

    /**
     * The app id of a recipe path, else null. The path ends in `Apps/<id>/docker-compose.yml|yaml`
     * (also `apps`); the prefix before it may be any depth, also none (`<top>/` in a GitHub archive,
     * `build/sysroot/var/lib/casaos/appstore/default.new/` in CasaOS's `main.zip`). No segment may
     * be empty, `.` or `..`, and the id must be safe. Which entry of a duplicate id wins is the
     * reader's rule: the first.
     */
    internal fun recipeId(path: String): String? {
        val seg = path.split('/')
        val n = seg.size
        if (n < 3 || seg.any { it.isEmpty() || it == "." || it == ".." }) return null
        if (seg[n - 3] != "Apps" && seg[n - 3] != "apps") return null
        if (seg[n - 1] != "docker-compose.yml" && seg[n - 1] != "docker-compose.yaml") return null
        return seg[n - 2].takeIf { RECIPE_ID.matches(it) }
    }

    private fun cString(b: ByteArray, from: Int, to: Int): String {
        var end = from
        while (end < minOf(to, b.size) && b[end] != 0.toByte()) end++
        return String(b, from, end - from, Charsets.UTF_8)
    }

    /** A tar number field: octal text, or base-256 when the top bit is set. */
    private fun number(b: ByteArray, from: Int, len: Int): Long {
        if (b[from].toInt() and 0x80 != 0) {
            if (b[from].toInt() and 0x40 != 0) throw Invalid(NOT_CASAOS) // negative
            var v = (b[from].toInt() and 0x3f).toLong()
            for (i in 1 until len) {
                v = (v shl 8) or (b[from + i].toLong() and 0xff)
                if (v > 1L shl 50) return 1L shl 50 // far over every limit; keeps the arithmetic safe
            }
            return v
        }
        var v = 0L
        var digits = 0
        for (i in from until from + len) {
            val c = b[i].toInt()
            if (c == 0 || c == ' '.code) {
                if (digits > 0) break else continue
            }
            if (c < '0'.code || c > '7'.code) throw Invalid(NOT_CASAOS)
            v = v * 8 + (c - '0'.code)
            digits++
        }
        return v
    }

    private fun checkSum(h: ByteArray) {
        val want = number(h, 148, 8)
        var unsigned = 0L
        var signed = 0L
        for (i in h.indices) {
            val v = if (i in 148..155) ' '.code else h[i].toInt()
            unsigned += v and 0xff
            signed += v
        }
        if (want != unsigned && want != signed) throw Invalid(NOT_CASAOS)
    }

    private fun entryName(h: ByteArray): String {
        val name = cString(h, 0, 100)
        val posix = h[257] == 'u'.code.toByte() && h[258] == 's'.code.toByte() && h[259] == 't'.code.toByte() &&
            h[260] == 'a'.code.toByte() && h[261] == 'r'.code.toByte() && h[262] == 0.toByte()
        val prefix = if (posix) cString(h, 345, 500) else ""
        return if (prefix.isEmpty()) name else "$prefix/$name"
    }

    /** Pax records `"<len> <key>=<value>\n"`; [len] counts the whole record. */
    private fun paxRecords(b: ByteArray): List<Pair<String, String>> {
        val out = ArrayList<Pair<String, String>>()
        var pos = 0
        while (pos < b.size) {
            var sp = pos
            while (sp < b.size && b[sp] != ' '.code.toByte()) sp++
            val len = String(b, pos, sp - pos, Charsets.US_ASCII).toIntOrNull()
            if (sp >= b.size || len == null || len < sp - pos + 3 || len > b.size - pos || b[pos + len - 1] != '\n'.code.toByte()) {
                throw Invalid(NOT_CASAOS)
            }
            val rec = String(b, sp + 1, pos + len - 1 - (sp + 1), Charsets.UTF_8)
            val eq = rec.indexOf('=')
            if (eq < 1) throw Invalid(NOT_CASAOS)
            out.add(rec.substring(0, eq) to rec.substring(eq + 1))
            pos += len
        }
        return out
    }

    private class TarReader(private val src: InputStream) {
        private var expanded = 0L
        private val buf = ByteArray(64 * 1024)

        /** Reads up to [len] bytes into [b]; fewer only at end of stream. Counts every byte. */
        private fun fill(b: ByteArray, len: Int): Int {
            var n = 0
            while (n < len) {
                val r = src.read(b, n, len - n)
                if (r < 0) break
                n += r
                expanded += r
                if (expanded > MAX_EXPANDED) throw Invalid(TOO_BIG)
            }
            return n
        }

        private fun padded(size: Long) = (size + BLOCK - 1) / BLOCK * BLOCK

        /** Drops [bytes] bytes, counting them; refuses before reading when they would pass the limit. */
        private fun drop(bytes: Long) {
            var left = bytes
            if (expanded + left > MAX_EXPANDED) throw Invalid(TOO_BIG)
            while (left > 0) {
                val want = minOf(left, buf.size.toLong()).toInt()
                if (fill(buf, want) < want) throw Invalid(NOT_CASAOS)
                left -= want
            }
        }

        private fun skipBody(size: Long) = drop(padded(size))

        private fun readBody(size: Long): ByteArray {
            if (expanded + padded(size) > MAX_EXPANDED) throw Invalid(TOO_BIG)
            val body = ByteArray(size.toInt())
            if (fill(body, body.size) < body.size) throw Invalid(NOT_CASAOS)
            drop(padded(size) - size)
            return body
        }

        private fun readExt(size: Long): ByteArray {
            if (size > EXT_MAX) throw Invalid(TOO_BIG)
            return readBody(size)
        }

        fun read(recipes: MutableMap<String, String>, tooBig: MutableSet<String>) {
            val hdr = ByteArray(BLOCK)
            var nextPath: String? = null
            var nextSize: Long? = null
            var recipeBytes = 0L
            while (true) {
                val got = fill(hdr, BLOCK)
                if (got == 0) return
                if (got < BLOCK) throw Invalid(NOT_CASAOS)
                if (hdr.all { it == 0.toByte() }) return
                checkSum(hdr)
                val type = (hdr[156].toInt() and 0xff).toChar()
                val size = number(hdr, 124, 12)
                when (type) {
                    'x' -> for ((k, v) in paxRecords(readExt(size))) {
                        if (k == "path") nextPath = v
                        if (k == "size") nextSize = v.toLongOrNull()?.takeIf { it >= 0 } ?: throw Invalid(NOT_CASAOS)
                    }
                    'L' -> nextPath = cString(readExt(size), 0, Int.MAX_VALUE).takeIf { it.isNotEmpty() }
                    // pax globals and GNU long link names never name an entry
                    'g', 'K' -> skipBody(size)
                    else -> {
                        // a pax or GNU name and size apply to this entry only
                        val path = nextPath ?: entryName(hdr)
                        val bodySize = nextSize ?: size
                        nextPath = null
                        nextSize = null
                        val regular = type == '0' || type == '\u0000'
                        // links, directories and devices carry no body whatever their size field says
                        val hasBody = regular || type !in "123456"
                        val id = if (regular) recipeId(path) else null
                        if (id == null) {
                            if (hasBody) skipBody(bodySize)
                        } else if (id in recipes || id in tooBig) {
                            skipBody(bodySize)
                        } else {
                            if (recipes.size + tooBig.size >= MAX_APPS) throw Invalid(TOO_BIG)
                            if (bodySize > AppStoreCore.MAX_RECIPE) {
                                tooBig.add(id)
                                skipBody(bodySize)
                            } else {
                                recipeBytes += bodySize
                                if (recipeBytes > MAX_ALL_RECIPES) throw Invalid(TOO_BIG)
                                recipes[id] = String(readBody(bodySize), Charsets.UTF_8)
                            }
                        }
                    }
                }
            }
        }
    }

    // ---- zip ----

    /**
     * Reads the recipes of a `.zip` store (CasaOS's own `main.zip`) the way [recipesFromTarGz] reads
     * a tar.gz: the same path rule ([recipeId]), limits and codes, and the first entry of an id wins.
     * Every byte inflated counts against [MAX_EXPANDED], also those of skipped entries and
     * directories. Malformed, encrypted or unsupported entries are `store_not_casaos`; a stream
     * failure still propagates as an IOException. Closes [input].
     */
    fun recipesFromZip(input: InputStream): Archive {
        val recipes = LinkedHashMap<String, String>()
        val tooBig = LinkedHashSet<String>()
        try {
            input.use { src ->
                // ZipInputStream ends quietly at bytes that are not a local header, so a file of junk
                // would look like an empty store: it must start with an entry or be an empty archive.
                val head = PushbackInputStream(src, 4)
                val sig = ByteArray(4)
                var n = 0
                while (n < sig.size) {
                    val r = head.read(sig, n, sig.size - n)
                    if (r < 0) break
                    n += r
                }
                if (n < sig.size || !(zipSig(sig, 3, 4) || zipSig(sig, 5, 6))) throw Invalid(NOT_CASAOS)
                head.unread(sig, 0, n)
                ZipInputStream(head).use { ZipReader(it).read(recipes, tooBig) }
            }
        } catch (e: ZipException) {
            throw Invalid(NOT_CASAOS)
        } catch (e: EOFException) {
            throw Invalid(NOT_CASAOS)
        } catch (e: RuntimeException) {
            // a malformed name or header must never escape as an unclassified exception; stream IOExceptions still propagate
            throw Invalid(NOT_CASAOS)
        }
        if (recipes.isEmpty() && tooBig.isEmpty()) throw Invalid(EMPTY)
        return Archive(recipes, tooBig)
    }

    /** `PK` and two signature bytes: 3,4 a local file header, 5,6 the end record of an archive. */
    private fun zipSig(b: ByteArray, c: Int, d: Int) =
        b[0] == 'P'.code.toByte() && b[1] == 'K'.code.toByte() && b[2] == c.toByte() && b[3] == d.toByte()

    private class ZipReader(private val zip: ZipInputStream) {
        private var expanded = 0L
        private val buf = ByteArray(64 * 1024)

        /** Reads up to [len] bytes of the current entry into [b]; fewer only at its end. Counts every byte. */
        private fun fill(b: ByteArray, len: Int): Int {
            var n = 0
            while (n < len) {
                val r = zip.read(b, n, len - n)
                if (r < 0) break
                n += r
                expanded += r
                if (expanded > MAX_EXPANDED) throw Invalid(TOO_BIG)
            }
            return n
        }

        /** Reads the rest of the current entry, counting it: ZipInputStream would otherwise inflate it uncounted on the next entry. */
        private fun drain() {
            while (fill(buf, buf.size) == buf.size) Unit
        }

        fun read(recipes: MutableMap<String, String>, tooBig: MutableSet<String>) {
            val body = ByteArray(AppStoreCore.MAX_RECIPE + 1)
            var recipeBytes = 0L
            while (true) {
                val entry = zip.nextEntry ?: return
                val id = if (entry.isDirectory) null else recipeId(entry.name)
                if (id == null || id in recipes || id in tooBig) {
                    drain()
                    continue
                }
                if (recipes.size + tooBig.size >= MAX_APPS) throw Invalid(TOO_BIG)
                // The size in the header may be missing (-1, a data descriptor follows the body); what inflates decides.
                val n = if (entry.size > AppStoreCore.MAX_RECIPE) body.size else fill(body, body.size)
                if (n > AppStoreCore.MAX_RECIPE) {
                    tooBig.add(id)
                    drain()
                } else {
                    recipeBytes += n
                    if (recipeBytes > MAX_ALL_RECIPES) throw Invalid(TOO_BIG)
                    recipes[id] = String(body, 0, n, Charsets.UTF_8)
                }
            }
        }
    }
}
