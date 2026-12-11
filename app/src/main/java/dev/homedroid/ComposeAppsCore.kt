package dev.homedroid

// The stored definition of a compose module (an entry with "kind": "compose" in custom-apps.json).
// Model only; ComposeCore translates it into the apps.json shape. No Android imports.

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
