package dev.homedroid

import java.io.File
import java.nio.file.Files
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

    /** The guest working directory: [ServiceDef.workdir], else the image's, else `/root`. */
    fun workdir(svc: ServiceDef, image: ImageConfig?): String = svc.workdir ?: image?.workdir ?: "/root"

    /**
     * Writes [content] to [HOSTS_FILE] under [dataDir] unless it already holds exactly that, and
     * returns the file. The new content replaces the old in one rename, so a running service
     * never reads a half-written file.
     */
    fun writeHosts(dataDir: File, content: String): File {
        val f = File(dataDir, HOSTS_FILE)
        if (f.isFile && f.readText() == content) return f
        f.parentFile!!.mkdirs()
        val part = File(f.path + ".partial")
        part.writeText(content)
        Files.move(part.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        return f
    }
}
