package dev.homedroid

import android.content.Context
import dev.homedroid.ComposeCore.ok
import org.json.JSONObject
import java.io.File

/**
 * The dashboard API for compose modules, under /api/modules/custom next to image modules and
 * reached through [CustomModules.handle]: Check, create, get, edit and delete. Check, create and
 * edit pin and read images from their registries within [ComposeAppsCore.CHECK_DEADLINE_MS];
 * the rules live in [ComposeAppsCore]. Nothing here is polled. Errors carry a `code` the dashboard
 * translates, with English text as the fallback; a compose file with refusals is 422
 * `compose_refused` with its report lines.
 */
class ComposeModules(
    private val ctx: Context,
    private val paths: Paths,
    private val apps: Apps,
    private val cfg: Config,
    private val alpine: Alpine,
    /** Held by create, edit and delete of either kind: they read, check and rewrite one file. */
    private val lock: Any,
    /** Every port a custom module may not use, leaving out the module `exceptId`. */
    private val takenPorts: (exceptId: String?) -> Map<Int, String>,
) {
    /** Whether [id] is a compose module this Homedroid can read. */
    fun has(id: String) = apps.composeApps().any { it.id == id }

    /** `{compose, files, id?, pins?}`: the report. With `id`, that module's pins are kept. */
    fun check(r: Request): Response {
        val body = r.json()
        val input = try {
            input(body)
        } catch (e: CustomAppsCore.Invalid) {
            return invalid(e)
        }
        if (Jobs.running) return busy()
        val id = body.opt("id")?.takeIf { it != JSONObject.NULL }
        val stored = if (id == null) null else apps.composeApps().firstOrNull { it.id == id } ?: return notFound(id.toString())
        val project = project(input.texts)
        return Response.json(report(project, pinImages(project, stored, input.pins), stored).json())
    }

    /** `{kind: "compose", name, compose, files, pins, uiPort, storeApp?}`: checks again with the pins, saves, installs. */
    fun create(r: Request): Response {
        val input = try {
            input(r.json(), named = true, storeApp = true)
        } catch (e: CustomAppsCore.Invalid) {
            return invalid(e)
        }
        if (Jobs.running) return busy()
        if (CustomAppsCore.limitReached(apps.custom().size, apps.composeApps().size)) return tooMany()
        val project = project(input.texts)
        if (!project.ok) return refused(project.lines)   // no registry calls for a file that cannot be added
        val images = pinImages(project, null, input.pins)
        synchronized(lock) {
            if (Jobs.running) return busy()
            val list = apps.composeApps()
            if (CustomAppsCore.limitReached(apps.custom().size, list.size)) return tooMany()
            val report = report(project, images, null)
            if (!report.ok) return refused(report.lines)
            if (input.uiPort != null && input.uiPort !in report.published) return invalid(CustomAppsCore.Invalid("ui_port_bad"))
            val name = input.name!!
            val app = report.app(CustomAppsCore.idFor(name, apps.takenCustomIds()), name, input.texts, input.uiPort, input.storeApp)
            val def = appDef(app) ?: return notTranslated()
            apps.saveCompose(list + app)
            ServerService.install(ctx, def)
            return Response.json(JSONObject().put("ok", true).put("id", app.id))
        }
    }

    /** The stored texts for the edit form. */
    fun get(id: String): Response {
        val app = apps.composeApps().firstOrNull { it.id == id } ?: return notFound(id)
        return Response.json(JSONObject()
            .put("id", app.id).put("kind", ComposeAppsCore.KIND).put("name", app.name)
            .put("compose", app.compose)
            .put("files", JSONObject().also { f -> app.files.forEach { (name, text) -> f.put(name, text) } })
            .put("uiPort", app.uiPort ?: JSONObject.NULL))
    }

    /**
     * As create, keeping the module's pins and real ports, then the update job or a reconcile
     * ([ComposeAppsCore.editAction]).
     */
    fun edit(id: String, r: Request): Response {
        val input = try {
            input(r.json(), named = true)
        } catch (e: CustomAppsCore.Invalid) {
            return invalid(e)
        }
        if (Jobs.running) return busy()
        val old = apps.composeApps().firstOrNull { it.id == id } ?: return notFound(id)
        val project = project(input.texts)
        if (!project.ok) return refused(project.lines)
        val images = pinImages(project, old, input.pins)
        synchronized(lock) {
            if (Jobs.running) return busy()
            val list = apps.composeApps()
            val current = list.firstOrNull { it.id == id } ?: return notFound(id)
            // Re-pinned by an update while the images were read: the kept pins are no longer its own.
            if (current.pins != old.pins || current.imagePorts != old.imagePorts) return busy()
            val report = report(project, images, current)
            if (!report.ok) return refused(report.lines)
            if (input.uiPort != null && input.uiPort !in report.published) return invalid(CustomAppsCore.Invalid("ui_port_bad"))
            val saved = report.app(id, input.name!!, input.texts, input.uiPort, current.storeApp)   // an edit body never changes it
            val def = appDef(saved) ?: return notTranslated()
            val action = ComposeAppsCore.editAction(current, saved, apps.isInstalled(id))
            apps.saveCompose(list.map { if (it.id == id) saved else it })
            when (action) {
                CustomAppsCore.EditAction.UPDATE -> ServerService.update(ctx, def, followTags = false)  // Save never moves another pin
                CustomAppsCore.EditAction.RECONCILE -> ServerService.reconcile(ctx)
                CustomAppsCore.EditAction.NONE -> Unit
            }
            return Response.json(JSONObject().put("ok", true).put("updating", action == CustomAppsCore.EditAction.UPDATE))
        }
    }

    /** As for image modules: the definition, then its data folder and every image folder of the id. */
    fun delete(id: String): Response = synchronized(lock) {
        if (Jobs.running) return busy()
        val list = apps.composeApps()
        val old = list.firstOrNull { it.id == id } ?: return notFound(id)
        if (apps.isInstalled(id)) return error(409, "installed", "Remove ${old.name} before deleting it")
        apps.saveCompose(list.filter { it.id != id })
        cfg.setDisabled(id, false)
        try {
            alpine.removeGuestHost(apps.dataDir(id))
            val images = apps.imagesDir()
            // Every <id>-<key> folder and unfinished pull, whatever keys the compose file had.
            for (name in ComposeCore.staleImageDirs(id, emptySet(), images.list().orEmpty().toList())) {
                alpine.removeGuestHost(File(images, name))
            }
        } catch (e: java.io.IOException) {
            return error(500, "delete_failed", "${old.name} was deleted, but some of its files could not be removed: ${e.message}")
        }
        Response.ok()
    }

    /** A request's texts and pins; with [named], also its name and Open button port. */
    private class Input(val texts: ComposeAppsCore.Texts, val pins: Map<String, Pin>, val name: String?, val uiPort: Int?, val storeApp: String? = null)

    /** [storeApp] (create only): an edit body never changes the stored value, so edit does not read it. */
    private fun input(body: JSONObject, named: Boolean = false, storeApp: Boolean = false) = Input(
        ComposeAppsCore.requestTexts(body), ComposeAppsCore.requestPins(body),
        if (named) CustomAppsCore.readName(body) else null,
        if (named) uiPort(body.opt("uiPort")) else null,
        if (storeApp) ComposeAppsCore.readStoreApp(body.opt("storeApp")) else null,
    )

    private fun uiPort(v: Any?): Int? {
        if (v == null || v == JSONObject.NULL) return null
        if (v !is Int && v !is Long) throw CustomAppsCore.Invalid("ui_port_bad")
        return (v as Number).toLong().takeIf { it in 1..65535 }?.toInt() ?: throw CustomAppsCore.Invalid("ui_port_bad")
    }

    private fun project(texts: ComposeAppsCore.Texts) = ComposeCore.project(texts.compose, texts.files, Oci.archFor(paths.libDir))

    /** Network I/O: up to [ComposeAppsCore.CHECK_DEADLINE_MS] across every image. */
    private fun pinImages(project: ComposeCore.Project, stored: ComposeApp?, requested: Map<String, Pin>): ComposeAppsCore.Images {
        val oci = Oci(Oci.archFor(paths.libDir))
        val deadline = System.currentTimeMillis() + ComposeAppsCore.CHECK_DEADLINE_MS
        fun left() = deadline - System.currentTimeMillis()
        return ComposeAppsCore.pinImages(project, stored, requested, { oci.resolve(it, left()) }, { oci.inspect(it, left()) })
    }

    /** The bind probe asks the phone; a running module's own ports are left to it. */
    private fun report(project: ComposeCore.Project, images: ComposeAppsCore.Images, stored: ComposeApp?) =
        ComposeAppsCore.report(project, images, stored, takenPorts(stored?.id), stored != null && running(stored.id),
            { !Dashboard.portFree(it) }, apps.adaptations)

    private fun running(id: String): Boolean {
        val names = apps.catalog.firstOrNull { it.id == id }?.serviceNames.orEmpty()
        return ServerService.supervisor?.daemons?.any { it.spec.name in names } == true
    }

    private fun appDef(app: ComposeApp): AppDef? =
        Apps.merge(emptyList(), emptyList(), listOf(app), apps.adaptations) { android.util.Log.w("Homedroid", it) }.singleOrNull()

    /** A refusal with English [message], the [code] the dashboard translates, and any [extra] fields. */
    private fun error(status: Int, code: String, message: String, extra: JSONObject.() -> Unit = {}) =
        Response.json(JSONObject().put("error", message).put("code", code).apply(extra), status)

    private fun busy() = error(409, "busy", "Another install is running; try again when it finishes")

    private fun tooMany() = error(409, "too_many", "You can add up to ${CustomAppsCore.MAX_APPS} custom modules")

    private fun notFound(id: String) = error(404, "not_found", "No custom module $id")

    private fun invalid(e: CustomAppsCore.Invalid) = error(400, e.code, INVALID[e.code] ?: "The module settings are not valid")

    private fun refused(lines: List<ComposeCore.Line>) =
        error(422, "compose_refused", "The compose file has problems that keep it from being added; check it again") {
            put("lines", ComposeAppsCore.linesJson(lines))
        }

    /** A clean report whose module still does not translate: a bug, never the user's input. */
    private fun notTranslated() = error(500, "compose_bad", "The compose module could not be prepared; check it again")

    private companion object {
        val INVALID = mapOf(
            "too_big" to "The compose file may be up to 64 KiB and each env file up to 16 KiB",
            "files_bad" to "The compose file and up to ${ComposeAppsCore.MAX_FILES} env files must be text, with relative file names",
            "pins_bad" to "The image pins sent with the request are not valid; check the file again",
            "name_bad" to "Enter a name of up to 40 characters",
            "store_app_bad" to "The store app this module comes from is not valid",
            "ui_port_bad" to "Choose a published port of the compose file for the Open button, or none",
        )
    }
}
