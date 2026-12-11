package dev.homedroid

import org.junit.Assert.*
import org.junit.Test
import java.io.File

class TailscaleTest {
    @Test fun localPortDenyIsTheInternalComposeRange() {
        assertEquals("20000-20999", Tailscale.LOCAL_PORT_DENY)
        val (first, last) = Tailscale.LOCAL_PORT_DENY.split("-").map(String::toInt)
        assertEquals(ComposeCore.INTERNAL_RANGE, first..last)
    }

    @Test fun localPortDenyLeavesReplacementPortsReachable() {
        val (first, last) = Tailscale.LOCAL_PORT_DENY.split("-").map(String::toInt)
        assertTrue(ComposeCore.REPLACEMENT_RANGE.none { it in first..last })
    }

    @Test fun patchedTailscaledReadsLocalPortDeny() {
        val patch = listOf(
            File("../native/patches/tailscale-local-port-map.patch"),
            File("native/patches/tailscale-local-port-map.patch"),
        ).first(File::isFile).readText()
        assertTrue(patch.contains("envknob.String(\"TS_LOCAL_PORT_DENY\")"))
    }
}
