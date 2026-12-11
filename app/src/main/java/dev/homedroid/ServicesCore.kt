package dev.homedroid

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/** How a [ServiceDef] process is launched, kept free of Android for testing. */
object ServicesCore {
    /** A module's generated `/etc/hosts`, under its data folder; a fixed path keeps the `Spec` deterministic. */
    const val HOSTS_FILE = ".compose/hosts"

    /**
     * The guest command line: [ServiceDef.wrap], then [ServiceDef.run], or else the image's
     * entrypoint followed by [ServiceDef.cmd] (or else the image's command), then
     * [ServiceDef.args]. A given but empty `run` still replaces the image's command.
     */
    fun argv(svc: ServiceDef, image: ImageConfig?): List<String> =
        svc.wrap + (svc.run ?: (image?.entrypoint.orEmpty() + (svc.cmd ?: image?.cmd.orEmpty()))) + svc.args

    /**
     * [argv], or null when it is empty. Launched, an empty argv would leave proot a bare
     * `/usr/bin/env -i K=V...`, which prints the environment (secrets included) to the module log
     * and exits, again and again. [log] then gets one line naming the service, never its environment.
     */
    fun argvOrNull(appId: String, svc: ServiceDef, image: ImageConfig?, log: (String) -> Unit): List<String>? =
        argv(svc, image).ifEmpty {
            log("$appId/${svc.name}: nothing to run (empty entrypoint and command)")
            null
        }

    /**
     * [build]'s specs for one app or, when it throws, one spec per name in [names] that prints why
     * the app could not start and exits 1; [onError] gets the exception. The app then shows as
     * failing with the reason in its log, and every other app is built as usual. The same failure
     * gives the same specs, so a reconcile leaves them alone.
     */
    fun specsOrFailure(names: List<String>, onError: (Exception) -> Unit = {}, build: () -> List<Spec>): List<Spec> = try {
        build()
    } catch (e: Exception) {
        onError(e)
        val why = "Homedroid could not start this module: ${e.message ?: e.javaClass.simpleName}"
        names.map { Spec(it, listOf("/system/bin/sh", "-c", "printf '%s\\n' \"\$1\"; exit 1", "sh", why)) }
    }

    /** The guest working directory: [ServiceDef.workdir], else the image's, else `/root`. */
    fun workdir(svc: ServiceDef, image: ImageConfig?): String = svc.workdir ?: image?.workdir ?: "/root"

    /**
     * Writes [content] to [HOSTS_FILE] under [dataDir] unless it already holds exactly that, and
     * returns the file. The new content replaces the old in one rename, so a running service
     * never reads a half-written file. The guest can replace the file through its bind: a link
     * is replaced, never followed or read; a folder makes this throw, leaving nothing behind.
     */
    fun writeHosts(dataDir: File, content: String): File {
        val f = File(dataDir, HOSTS_FILE)
        val path = f.toPath()
        val bytes = content.toByteArray()
        if (Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) && Files.size(path) == bytes.size.toLong() &&
            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readBytes() }.contentEquals(bytes)
        ) return f
        f.parentFile!!.mkdirs()
        val part = File(f.path + ".partial")
        try {
            part.writeBytes(bytes)
            Files.move(part.toPath(), path, StandardCopyOption.ATOMIC_MOVE)
        } finally {
            part.delete()
        }
        return f
    }
}
