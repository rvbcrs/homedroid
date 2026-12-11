package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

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
    ) = ServiceDef(
        name = "web", image = image, run = run, args = args, env = emptyMap(), binds = emptyList(),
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
}
