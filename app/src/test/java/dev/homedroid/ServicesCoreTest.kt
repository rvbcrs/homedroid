package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.file.Files

class ServicesCoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val image = ImageConfig(
        entrypoint = listOf("/entry.sh"),
        cmd = listOf("serve", "--port", "80"),
        env = emptyMap(),
        workdir = "/app",
    )

    private fun svc(
        run: List<String>? = null,
        args: List<String> = emptyList(),
        cmd: List<String>? = null,
        workdir: String? = null,
        wrap: List<String> = emptyList(),
        image: String? = "main",
        name: String = "web",
    ) = ServiceDef(
        name = name, image = image, run = run, args = args, env = emptyMap(), binds = emptyList(),
        sysvipc = false, cmd = cmd, workdir = workdir, wrap = wrap,
    )

    @Test fun runWinsOverTheImageAndCmd() =
        assertEquals(listOf("/bin/app", "-v"), ServicesCore.argv(svc(run = listOf("/bin/app", "-v"), cmd = listOf("ignored")), image))

    @Test fun anEmptyRunStillReplacesTheImageCommand() =
        assertEquals(listOf("--flag"), ServicesCore.argv(svc(run = emptyList(), args = listOf("--flag")), image))

    @Test fun cmdReplacesOnlyTheImageCmd() =
        assertEquals(listOf("/entry.sh", "worker", "-q"), ServicesCore.argv(svc(cmd = listOf("worker", "-q")), image))

    @Test fun anEmptyCmdKeepsTheEntrypointAlone() =
        assertEquals(listOf("/entry.sh"), ServicesCore.argv(svc(cmd = emptyList()), image))

    @Test fun withoutRunOrCmdTheImageCommandRuns() =
        assertEquals(listOf("/entry.sh", "serve", "--port", "80"), ServicesCore.argv(svc(), image))

    @Test fun wrapIsPrefixedAndArgsAppended() = assertEquals(
        listOf("/bin/sh", "-ec", "exec \"$@\" </dev/null", "sh", "/entry.sh", "serve", "--port", "80", "--extra"),
        ServicesCore.argv(svc(wrap = listOf("/bin/sh", "-ec", "exec \"$@\" </dev/null", "sh"), args = listOf("--extra")), image),
    )

    @Test fun wrapAlsoPrefixesRun() =
        assertEquals(listOf("w", "/bin/app", "a"), ServicesCore.argv(svc(wrap = listOf("w"), run = listOf("/bin/app"), args = listOf("a")), image))

    @Test fun withoutAnImageRunAndArgsRun() {
        assertEquals(listOf("/usr/bin/redis-server", "--port", "6380"),
            ServicesCore.argv(svc(run = listOf("/usr/bin/redis-server"), args = listOf("--port", "6380"), image = null), null))
        assertEquals(emptyList<String>(), ServicesCore.argv(svc(image = null), null))
        assertEquals(listOf("go"), ServicesCore.argv(svc(cmd = listOf("go"), image = null), null))
    }

    @Test fun workdirPrecedence() {
        assertEquals("/srv", ServicesCore.workdir(svc(workdir = "/srv"), image))
        assertEquals("/srv", ServicesCore.workdir(svc(workdir = "/srv", image = null), null))
        assertEquals("/app", ServicesCore.workdir(svc(), image))
        assertEquals("/root", ServicesCore.workdir(svc(image = null), null))
    }

    /**
     * Built-in and image-module services set none of wrap, cmd, workdir or portMap: their command
     * line and working directory must stay what `Services.serviceSpec` built before compose modules.
     */
    @Test fun builtinServicesLaunchExactlyAsBefore() {
        fun oldArgv(s: ServiceDef, img: ImageConfig?) = (s.run ?: img?.let { it.entrypoint + it.cmd }.orEmpty()) + s.args
        fun oldWorkdir(img: ImageConfig?) = img?.workdir ?: "/root"
        val noEntry = ImageConfig(emptyList(), listOf("node", "server.js"), emptyMap(), "/")
        val runs = listOf(null, emptyList(), listOf("/usr/bin/postgres", "-D", "/var/lib/postgresql/data"))
        val argss = listOf(emptyList(), listOf("--listen", "0.0.0.0"))
        for (img in listOf(image, noEntry, null)) for (run in runs) for (args in argss) {
            val s = svc(run = run, args = args, image = if (img == null) null else "main")
            assertEquals("run=$run args=$args img=${img?.entrypoint}", oldArgv(s, img), ServicesCore.argv(s, img))
            assertEquals(oldWorkdir(img), ServicesCore.workdir(s, img))
            assertNull(PortMapCore.option(s.portMap))   // no --port-map option for proot
        }
    }

    @Test fun hostsFileIsWrittenUnderTheDataFolder() {
        val data = File(tmp.root, "appdata/custom-blog")
        val f = ServicesCore.writeHosts(data, "127.0.0.1 localhost db\n")
        assertEquals(File(data, ".compose/hosts"), f)
        assertEquals("127.0.0.1 localhost db\n", f.readText())
    }

    @Test fun hostsFileIsRewrittenOnlyWhenItsContentDiffers() {
        val data = tmp.newFolder("appdata", "custom-blog")
        val f = ServicesCore.writeHosts(data, "a\n")
        f.setLastModified(1_000_000L)
        ServicesCore.writeHosts(data, "a\n")
        assertEquals(1_000_000L, f.lastModified())
        ServicesCore.writeHosts(data, "b\n")
        assertEquals("b\n", f.readText())
        assertNotEquals(1_000_000L, f.lastModified())
        assertEquals(listOf("hosts"), File(data, ".compose").list()!!.toList())   // no temp file left
    }

    @Test fun aHostsFileTheGuestTurnedIntoAFolderFailsWithoutLeavingAnything() {
        val data = tmp.newFolder("appdata", "custom-blog")
        val dir = File(data, ".compose/hosts").apply { mkdirs() }
        File(dir, "x").writeText("guest")
        assertThrows(IOException::class.java) { ServicesCore.writeHosts(data, "a\n") }
        assertEquals("guest", File(dir, "x").readText())
        assertEquals(listOf("hosts"), File(data, ".compose").list()!!.toList())   // no temp file left
    }

    @Test fun aHostsFileTheGuestTurnedIntoALinkIsReplacedNeverFollowed() {
        val outside = tmp.newFile("host-file").apply { writeText("a\n") }   // even with the same content
        val data = tmp.newFolder("appdata", "custom-blog")
        File(data, ".compose").mkdirs()
        Files.createSymbolicLink(File(data, ".compose/hosts").toPath(), outside.toPath())
        val f = ServicesCore.writeHosts(data, "a\n")
        assertFalse(Files.isSymbolicLink(f.toPath()))
        assertEquals("a\n", f.readText())
        assertEquals("a\n", outside.readText())
    }

    private val good = listOf(Spec("custom-a-web", listOf("proot", "a")))

    @Test fun anAppWhoseSpecsBuildKeepsThem() =
        assertEquals(good, ServicesCore.specsOrFailure(listOf("custom-a-web")) { good })

    @Test fun oneAppThatCannotBeBuiltNeverRemovesTheOthers() {
        val logged = ArrayList<String>()
        val apps = listOf("custom-a" to false, "custom-b" to true, "custom-c" to false)
        val specs = apps.flatMap { (id, broken) ->
            ServicesCore.specsOrFailure(listOf("$id-web", "$id-db"), { e -> logged += "$id: ${e.message}" }) {
                if (broken) throw IOException("No space left on device")
                listOf(Spec("$id-web", listOf("proot", id)), Spec("$id-db", listOf("proot", id)))
            }
        }
        assertEquals(listOf("custom-a-web", "custom-a-db", "custom-b-web", "custom-b-db", "custom-c-web", "custom-c-db"), specs.map { it.name })
        assertEquals(listOf("proot", "custom-a"), specs[0].command)
        assertEquals(listOf("proot", "custom-c"), specs[5].command)
        assertEquals(listOf("custom-b: No space left on device"), logged)
    }

    /** The broken app's services stay in the list, so its card shows the failure and its log the reason. */
    @Test fun aBrokenAppsServicesPrintWhyAndExit() {
        val specs = ServicesCore.specsOrFailure(listOf("custom-b-web"), {}) { throw IllegalArgumentException("guest port mapped twice: 80") }
        val s = specs.single()
        assertEquals("custom-b-web", s.name)
        assertEquals("/system/bin/sh", s.command.first())
        // The same failure gives the same Spec, so a reconcile leaves the failing service alone.
        assertEquals(s, ServicesCore.specsOrFailure(listOf("custom-b-web"), {}) { throw IllegalArgumentException("guest port mapped twice: 80") }.single())
        val p = ProcessBuilder(listOf("/bin/sh") + s.command.drop(1)).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertEquals(1, p.waitFor())
        assertEquals("Homedroid could not start this module: guest port mapped twice: 80\n", out)
    }

    /** Launched, an empty argv would leave proot a bare `env -i K=V...`: the environment, secrets included, in the log. */
    @Test fun aServiceWithNothingToRunIsLeftOutAndNamedWithoutItsEnvironment() {
        val bare = ImageConfig(emptyList(), listOf("nginx"), emptyMap(), "/")
        val web = ServiceDef(
            name = "web", image = "web", run = null, args = emptyList(), env = mapOf("DB_PASSWORD" to "s3cret-value"),
            binds = emptyList(), sysvipc = false, cmd = emptyList(),   // compose `command: []`, image without ENTRYPOINT
        )
        val db = svc(run = listOf("/usr/local/bin/docker-entrypoint.sh", "postgres"), name = "db")
        val logged = ArrayList<String>()
        val launched = listOf(web, db).mapNotNull { s -> ServicesCore.argvOrNull("custom-blog", s, bare) { logged += it }?.let { s.name to it } }
        assertEquals(listOf("db" to listOf("/usr/local/bin/docker-entrypoint.sh", "postgres")), launched)
        assertEquals(listOf("custom-blog/web: nothing to run (empty entrypoint and command)"), logged)
        assertFalse(logged.single().contains("s3cret"))
        assertFalse(logged.single().contains("DB_PASSWORD"))
    }

    @Test fun aServiceWithSomethingToRunLogsNothing() {
        val logged = ArrayList<String>()
        assertEquals(listOf("/entry.sh", "serve", "--port", "80"), ServicesCore.argvOrNull("custom-blog", svc(), image) { logged += it })
        assertEquals(emptyList<String>(), logged)
    }
}
