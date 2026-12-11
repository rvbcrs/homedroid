package dev.homedroid

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigTest {
    @Test fun sshPortRefusesTheInternalComposeRange() {
        val current = Config.DEFAULT_SSH_PORT
        assertTrue(Config.validSshPort(19999, current))
        assertFalse(Config.validSshPort(20000, current))
        assertFalse(Config.validSshPort(20999, current))
        assertTrue(Config.validSshPort(21000, current))
        // A port already in use for SSH is kept: existing settings are left alone.
        assertTrue(Config.validSshPort(20500, current = 20500))
        // The rules of validPort still apply.
        assertFalse(Config.validSshPort(1023, current))
        assertFalse(Config.validSshPort(8800, current))
        assertTrue(Config.validSshPort(current, current))
    }
}
