package dev.homedroid

import android.content.Context
import java.io.File

object Services {
    private const val TAG = "Homedroid"

    private const val WAIT_FOR_DIR =
        "[ -d \"\$1\" ] && [ -w \"\$1\" ] || " +
            "{ echo \"Storage \$1 is not available (card or drive removed?)\"; exit 1; }; shift; exec \"\$@\""

    /**
     * Checked on every (re)start, so an app whose card was removed waits for it to come back
     * instead of writing somewhere else.
     */
    private fun waitFor(dir: String?, command: List<String>) =
        if (dir == null) command else listOf("/system/bin/sh", "-c", WAIT_FOR_DIR, "sh", dir) + command

    /**
     * One process of a multi-service app, in its image's rootfs or in Alpine, or null when it has
     * nothing to run. An app with [AppDef.hosts] (a compose module) gets that file, kept in its
     * data folder, as `/etc/hosts`.
     */
    private fun serviceSpec(
        app: AppDef, svc: ServiceDef, apps: Apps, alpine: Alpine, p: Paths, storageDir: String?,
        procEnv: Map<String, String>,
    ): Spec? {
        val rootfs = svc.image?.let { apps.imageDir(app, it) } ?: alpine.root
        val image = svc.image?.let { ImageConfig.read(rootfs) }
        val argv = ServicesCore.argvOrNull(app.id, svc, image) { android.util.Log.w(TAG, it) } ?: return null
        val secret = if (svc.env.values.any { "{{secret}}" in it }) apps.secret(app) else ""
        val env = svc.env.mapValues { it.value.replace("{{secret}}", secret) }
        // Before the service's own binds, so one of them onto /etc/hosts still wins (proot keeps the last).
        val hosts = app.hosts?.let { listOf(ServicesCore.writeHosts(apps.dataDir(app), it).path to "/etc/hosts") }.orEmpty()
        val binds = hosts + svc.binds.map { (host, guest) ->
            val path = when {
                host == "@storage" -> storageDir ?: File(apps.dataDir(app), "storage").path
                host == "@helpers" -> alpine.helpersDir.path
                host.startsWith("@data/") -> File(apps.dataDir(app), host.removePrefix("@data/")).path
                else -> host
            }
            File(path).mkdirs()
            path to guest
        }
        val usesStorage = svc.binds.any { it.first == "@storage" }
        val command = alpine.command(
            argv, env, binds,
            rootfs = rootfs,
            workdir = ServicesCore.workdir(svc, image),
            baseEnv = image?.env ?: Alpine.BASE_ENV,
            sysvipc = svc.sysvipc,
            portSwitch = svc.lowPorts,
            portMap = PortMapCore.option(svc.portMap),
        )
        return Spec("${app.id}-${svc.name}", waitFor(storageDir.takeIf { usesStorage }, command), procEnv)
    }

    fun enabled(ctx: Context, p: Paths, c: Config, skipAppIds: Set<String> = emptySet()): List<Spec> = buildList {
        // sshd also serves the dashboard's terminal, so it runs even with SSH off: then it only
        // listens on loopback, on a port picked by the system.
        add(
            Spec(
                "sshd", listOf(
                    p.exe("sshd"),
                    "-listen", if (c.sshEnabled) ":${c.sshPort}" else "127.0.0.1:0",
                    "-hostkey", p.hostKey.path,
                    "-authorized-keys", p.authorizedKeys.path,
                    "-home", p.home.path,
                ) + LogStoreCore.sshdSessionLogArgs(p.sessionLog.path, c.memoryOnlyLogs) + listOf(
                    "-terminal-listen", "127.0.0.1:${Terminal.port(c.sshPort)}",
                ),
                mapOf("HOMEDROID_TERMINAL_TOKEN" to Terminal.token),
            )
        )
        if (c.webEnabled) add(
            Spec(
                "caddy",
                CaddyConfigCore.launch(p.caddyAdminSocket.path, listOf(p.exe("caddy"), "run", "--config", p.caddyfile.path, "--adapter", "caddyfile")),
                CaddyConfigCore.env(p.caddyAdminSocket.path),
            )
        )
        if (c.tunnelToken.isNotEmpty() && !c.isDisabled("tunnel")) add(
            // Token goes through the environment so it doesn't show up in `ps`.
            Spec(
                "cloudflared",
                listOf(p.exe("cloudflared"), "tunnel", "--no-autoupdate", "run"),
                mapOf("TUNNEL_TOKEN" to c.tunnelToken),
            )
        )
        if (c.tailscaleEnabled) add(Tailscale(p, c).spec())
        // llama.cpp is built for Android itself (LlamaRuntime), so it needs no Alpine.
        Ai.spec(ctx)?.let(::add)
        val alpine = Alpine(ctx, p)
        if (alpine.installed) {
            val deploys = Deploys(ctx, p)
            for (d in deploys.all()) deploys.spec(d, alpine)?.let(::add)
            val procEnv = alpine.processEnv()
            val apps = Apps(ctx, p)
            for (app in apps.installed().filterNot { c.isDisabled(it.id) || it.id in skipAppIds }) {
                // One app that cannot be built (say, its hosts file cannot be written) never stops the others.
                val specs = ServicesCore.specsOrFailure(app.serviceNames, { android.util.Log.w(TAG, "${app.id} not started: $it") }) {
                    val dir = app.storagePath?.let { c.storageDir(app) }
                    if (app.services.isEmpty()) {
                        val binds = if (dir != null) listOf(dir to app.storagePath!!) else emptyList()
                        listOf(Spec(app.id, waitFor(dir, alpine.command(app.run, app.env, binds)), procEnv))
                    } else {
                        app.services.mapNotNull { serviceSpec(app, it, apps, alpine, p, dir, procEnv) }
                    }
                }
                addAll(specs)
            }
        }
    }
}
