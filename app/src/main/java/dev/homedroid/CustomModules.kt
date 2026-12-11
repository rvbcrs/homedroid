package dev.homedroid

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * The dashboard API for container images the user adds as modules, under /api/modules/custom.
 * Compose modules share the calls; [ComposeModules] answers for them. Install, update, enable,
 * disable, remove and clear use the ordinary module actions. Errors carry a `code` the dashboard
 * translates, with English text as the fallback. Only [inspect], a changed image and the compose
 * calls that read images do network I/O; nothing here is polled.
 */
class CustomModules(
    private val ctx: Context,
    private val paths: Paths,
    private val apps: Apps,
    private val deploys: Deploys,
    private val cfg: Config,
) {
    private val alpine = Alpine(ctx, paths)
    private val compose = ComposeModules(ctx, paths, apps, cfg, alpine, LOCK, ::takenPorts)

    /** [seg] is what follows "modules/custom". A module id answers for its own kind. */
    fun handle(r: Request, seg: List<String>): Response = when {
        r.method == "POST" && seg == listOf("compose", "check") -> compose.check(r)
        r.method == "POST" && seg == listOf("inspect") -> inspect(r)
        r.method == "POST" && seg.isEmpty() -> if (r.json().opt("kind") == ComposeAppsCore.KIND) compose.create(r) else create(r)
        r.method == "GET" && seg.size == 1 -> if (compose.has(seg[0])) compose.get(seg[0]) else get(seg[0])
        r.method == "POST" && seg.size == 1 -> if (compose.has(seg[0])) compose.edit(seg[0], r) else edit(seg[0], r)
        r.method == "POST" && seg.size == 2 && seg[1] == "delete" -> if (compose.has(seg[0])) compose.delete(seg[0]) else delete(seg[0])
        else -> Response.error(404, "no such endpoint")
    }

    private fun inspect(r: Request): Response {
        val image = (r.json().opt("image") as? String).orEmpty().trim()
        try {
            CustomAppsCore.checkRef(image)
        } catch (e: CustomAppsCore.Invalid) {
            return invalid(e)
        }
        val info = try {
            oci().inspect(image)
        } catch (e: Oci.InspectError) {
            return inspectError(e)
        }
        return Response.json(JSONObject()
            .put("image", image)
            .put("name", CustomAppsCore.suggestName(image))
            .put("ports", JSONArray(info.ports))
            .put("port", info.ports.firstOrNull() ?: JSONObject.NULL)
            .put("volumes", JSONArray(info.volumes))
            .put("env", JSONObject().also { e -> info.env.forEach { (k, v) -> e.put(k, v) } })
            .put("size", info.size)
            .put("warnings", JSONArray(CustomAppsCore.warnings(info.ports, info.volumes, info.entrypoint))))
    }

    private fun create(r: Request): Response = synchronized(LOCK) {
        if (Jobs.running) return busy()
        val body = r.json()
        val list = apps.custom()
        // Image and compose modules count together.
        if (CustomAppsCore.limitReached(list.size, apps.composeApps().size)) {
            return error(409, "too_many", "You can add up to ${CustomAppsCore.MAX_APPS} custom modules")
        }
        val app = try {
            CustomAppsCore.checkRef(body.opt("image") as? String ?: "")
            // An entry the phone cannot read keeps its id: its installed marker and data may still exist.
            val id = CustomAppsCore.idFor((body.opt("name") as? String).orEmpty().trim(), apps.takenCustomIds())
            CustomAppsCore.fromRequest(body, id).also { CustomAppsCore.checkPickedPort(it.port) }
        } catch (e: CustomAppsCore.Invalid) {
            return invalid(e)
        }
        portRefusal(app, exceptId = null, probe = true)?.let { return it }
        val saved = if (app.size.isNotEmpty()) app else try {
            app.withSize(oci().inspect(app.image).size)
        } catch (e: Oci.InspectError) {
            return inspectError(e)
        }
        apps.saveCustom(list + saved)
        ServerService.install(ctx, appDef(saved))
        Response.json(JSONObject().put("ok", true).put("id", saved.id))
    }

    private fun get(id: String): Response {
        val app = apps.custom().firstOrNull { it.id == id } ?: return notFound(id)
        return Response.json(CustomAppsCore.toJson(app).put("commandLine", CustomAppsCore.joinCommand(app.command)))
    }

    /** The size label follows the image: kept, or read again when the image changes. */
    private fun edit(id: String, r: Request): Response = synchronized(LOCK) {
        if (Jobs.running) return busy()
        val body = r.json()
        val list = apps.custom()
        val old = list.firstOrNull { it.id == id } ?: return notFound(id)
        val app = try {
            CustomAppsCore.fromRequest(body, id).also { CustomAppsCore.checkPickedPort(it.port, old.port) }
        } catch (e: CustomAppsCore.Invalid) {
            return invalid(e)
        }
        val def = appDef(old)
        val running = def.serviceNames.any { name -> ServerService.supervisor?.daemons?.any { it.spec.name == name } == true }
        val plan = CustomAppsCore.editPlan(old, app, apps.isInstalled(def), running)
        if (plan.checkPort) portRefusal(app, exceptId = id, probe = plan.probe)?.let { return it }
        val saved = if (!plan.inspect) app.withSize(old.size) else try {
            app.withSize(oci().inspect(app.image).size)
        } catch (e: Oci.InspectError) {
            return inspectError(e)
        }
        apps.saveCustom(list.map { if (it.id == id) saved else it })
        when (plan.action) {
            CustomAppsCore.EditAction.UPDATE -> ServerService.update(ctx, def)
            CustomAppsCore.EditAction.RECONCILE -> ServerService.reconcile(ctx)
            CustomAppsCore.EditAction.NONE -> Unit
        }
        Response.json(JSONObject().put("ok", true).put("updating", plan.action == CustomAppsCore.EditAction.UPDATE))
    }

    /** Removes the definition, then its data and image folders; guest files may defy a plain delete. */
    private fun delete(id: String): Response = synchronized(LOCK) {
        if (Jobs.running) return busy()
        val list = apps.custom()
        val old = list.firstOrNull { it.id == id } ?: return notFound(id)
        val def = appDef(old)
        if (apps.isInstalled(def)) return error(409, "installed", "Remove ${old.name} before deleting it")
        apps.saveCustom(list.filter { it.id != id })
        cfg.setDisabled(id, false)
        try {
            alpine.removeGuestHost(apps.dataDir(def))
            for (key in def.images.keys) {
                alpine.removeGuestHost(apps.imageDir(def, key))
                // A failed pull's folder; the next pull would clear it, but this id may never return.
                alpine.removeGuestHost(Oci.partialDir(apps.imageDir(def, key)))
            }
        } catch (e: java.io.IOException) {
            return error(500, "delete_failed", "${old.name} was deleted, but some of its files could not be removed: ${e.message}")
        }
        Response.ok()
    }

    /**
     * A refusal when [app]'s port belongs to something else, or null. [probe] also tries to bind it.
     * The refusal carries the `port` and its `owner`: a module or deployment name, or an owner code
     * of [CustomAppsCore] that the dashboard translates.
     */
    private fun portRefusal(app: CustomApp, exceptId: String?, probe: Boolean): Response? {
        val port = CustomAppsCore.effectivePort(app.port ?: return null)
        val owner = CustomAppsCore.portConflict(port, takenPorts(exceptId))
            ?: CustomAppsCore.OWNER_PHONE.takeIf { probe && !Dashboard.portFree(port) }
            ?: return null
        return error(409, "port_taken", CustomAppsCore.portTakenText(port, owner)) { put("port", port).put("owner", owner) }
    }

    /**
     * Every port a custom module may not use, with its owner: built-in UI and internal ports,
     * deployments, Homedroid's own, and the ports of image and compose modules, except [exceptId]'s.
     */
    private fun takenPorts(exceptId: String?): Map<Int, String> = takenPorts(apps, deploys, cfg, exceptId)

    private fun oci() = Oci(Oci.archFor(paths.libDir))

    private fun appDef(app: CustomApp) = Apps.merge(emptyList(), listOf(app)).single()

    private fun CustomApp.withSize(size: String) = CustomApp(id, name, image, port, web, volumes, env, command, size)

    /** A refusal with English [message], the [code] the dashboard translates, and any [extra] fields. */
    private fun error(status: Int, code: String, message: String, extra: JSONObject.() -> Unit = {}) =
        Response.json(JSONObject().put("error", message).put("code", code).apply(extra), status)

    private fun busy() = error(409, "busy", "Another install is running; try again when it finishes")

    private fun notFound(id: String) = error(404, "not_found", "No custom module $id")

    /** `port_internal` also carries the range, for the dashboard's text. */
    private fun invalid(e: CustomAppsCore.Invalid) = error(400, e.code, INVALID[e.code] ?: "The module settings are not valid") {
        if (e.code == "port_internal") put("first", ComposeCore.INTERNAL_RANGE.first).put("last", ComposeCore.INTERNAL_RANGE.last)
    }

    private fun inspectError(e: Oci.InspectError): Response {
        val status = CustomAppsCore.inspectStatus(e.code)
        val message = when (e.code) {
            "ref_bad" -> INVALID.getValue("ref_bad")
            "no_arch" -> "This image has no version for this phone's CPU (${Oci.archFor(paths.libDir)})"
            "not_found" -> "The registry has no such image or version"
            "auth_required" -> "The registry did not find this image, or it asks for a login; only public images can be added"
            "layer_unsupported" -> "The image uses a layer format Homedroid cannot unpack"
            "try_later" -> "The registry is busy; try again later"
            else -> "Could not reach the registry; check the connection and try again"
        }
        return error(status, e.code, message)
    }

    companion object {
        /** Create, edit and delete read, check and rewrite one file; one at a time. */
        private val LOCK = Any()

        /**
         * Every port a custom module may not use, with its owner: built-in UI and internal ports,
         * deployments, Homedroid's own, and the ports of image and compose modules, except [exceptId]'s.
         */
        fun takenPorts(apps: Apps, deploys: Deploys, cfg: Config, exceptId: String?): Map<Int, String> {
            val builtin = apps.catalog.filter { !it.custom && it.port > 0 }.associate { it.port to it.name }
            val deployPorts = deploys.all().flatMap { d -> listOfNotNull(d.port to d.name, d.balance?.let { it.port to d.name }) }.toMap()
            return CustomAppsCore.takenPorts(builtin, deployPorts, Deploys.RESERVED_PORTS + OWN_PORTS + cfg.sshPort,
                apps.custom(), exceptId, apps.composeApps())
        }

        /**
         * Homedroid's own ports besides [Deploys.RESERVED_PORTS]: the Cloudflare solver, the Wi-Fi
         * repeater's HTTP, proxy auto-configuration and SOCKS5 proxies, and Tailscale's local proxy.
         */
        private val OWN_PORTS = setOf(SolverCore.PORT, RepeaterCore.HTTP_PORT, RepeaterCore.PAC_PORT, RepeaterCore.SOCKS_PORT, Tailscale.PROXY_PORT)

        private val INVALID = mapOf(
            "ref_bad" to "That is not an image reference like ghcr.io/org/app:1.2.3",
            "ref_floating" to "Use a fixed version tag or a digest, not latest or no tag",
            "id_bad" to "That module id is not valid",
            "name_bad" to "Enter a name of up to 40 characters",
            "port_bad" to "Enter a port between 1024 and 65535, or none",
            "port_low" to "Ports below 1024 are not supported; most apps can listen on another port through an environment variable",
            "port_internal" to "Ports ${ComposeCore.INTERNAL_RANGE.first}–${ComposeCore.INTERNAL_RANGE.last} are reserved for the internal ports of compose modules, which the tailnet cannot reach; choose another port",
            "volume_bad" to "Data folders must be absolute paths like /data, each with its own name",
            "env_bad" to "Environment names use letters, digits and _, and values must be text",
            "command_bad" to "The start command is not valid; check its quotes",
            "size_bad" to "The size label is not valid",
        )
    }
}
