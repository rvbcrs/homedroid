package dev.homedroid

/**
 * One entry of proot's `--port-map`: a port the guest binds or connects to, the port the phone
 * really uses for it, and whether it is bound to loopback only.
 */
data class PortMapping(val guest: Int, val real: Int, val loopback: Boolean)

/** The `--port-map` option value for proot (`native/patches/proot-port-map.patch`), kept free of Android. */
object PortMapCore {
    /** The most entries the proot extension accepts. */
    const val MAX_ENTRIES = 64

    /**
     * `GUEST:REAL[:lo],...` sorted by guest port, so the same entries always give the same
     * string (it ends up in a supervisor `Spec`), or null when there is nothing to map. Throws
     * [IllegalArgumentException] for input the extension would refuse.
     */
    fun option(entries: List<PortMapping>): String? {
        if (entries.isEmpty()) return null
        require(entries.size <= MAX_ENTRIES) { "more than $MAX_ENTRIES port-map entries" }
        for (e in entries) require(e.guest in 1..65535 && e.real in 1..65535) { "port out of range: ${e.guest}:${e.real}" }
        val dup = entries.groupBy { it.guest }.filterValues { it.size > 1 }.keys
        require(dup.isEmpty()) { "guest port mapped twice: ${dup.sorted().joinToString()}" }
        return entries.sortedBy { it.guest }.joinToString(",") { "${it.guest}:${it.real}" + if (it.loopback) ":lo" else "" }
    }
}
