package dev.homedroid

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PortMapCoreTest {
    @Test fun optionSortsByGuestAndMarksLoopback() =
        assertEquals("80:8080,5432:20001:lo", PortMapCore.option(listOf(PortMapping(5432, 20001, true), PortMapping(80, 8080, false))))

    @Test fun emptyIsNull() = assertNull(PortMapCore.option(emptyList()))

    @Test(expected = IllegalArgumentException::class) fun duplicateGuestRefused() {
        PortMapCore.option(listOf(PortMapping(80, 8080, false), PortMapping(80, 8081, false)))
    }

    @Test(expected = IllegalArgumentException::class) fun outOfRangeRefused() {
        PortMapCore.option(listOf(PortMapping(0, 8080, false)))
    }

    @Test(expected = IllegalArgumentException::class) fun realOutOfRangeRefused() {
        PortMapCore.option(listOf(PortMapping(80, 65536, false)))
    }

    @Test fun sixtyFourEntriesAccepted() =
        assertEquals(64, PortMapCore.option((1..64).map { PortMapping(it, 20000 + it, true) })!!.split(",").size)

    @Test(expected = IllegalArgumentException::class) fun moreThanSixtyFourRefused() {
        PortMapCore.option((1..65).map { PortMapping(it, 20000 + it, true) })
    }
}
