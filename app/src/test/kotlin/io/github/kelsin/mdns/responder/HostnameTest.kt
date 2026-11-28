package io.github.kelsin.mdns.responder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class HostnameTest {
    @Test
    fun `sanitizes to lowercase letters, digits and hyphens`() {
        assertEquals("retroid-pocket-nova", Hostname.sanitize("Retroid Pocket Nova"))
        assertEquals("rp5", Hostname.sanitize("rp5"))
        assertEquals("ayn-odin-2-mini", Hostname.sanitize("  AYN Odin_2 (Mini)! "))
        assertEquals("caf", Hostname.sanitize("Café"))
        assertEquals("a-b", Hostname.sanitize("a---b"))
        assertEquals("a".repeat(63), Hostname.sanitize("a".repeat(80)))
        assertEquals("a".repeat(62), Hostname.sanitize("a".repeat(62) + "-b"))
        assertNull(Hostname.sanitize("!!!"))
        assertNull(Hostname.sanitize(""))
        assertNull(Hostname.sanitize(null))
    }

    @Test
    fun `prefers the override, then device_name, then the model`() {
        assertEquals(ChosenName("handheld", NameSource.OVERRIDE), Hostname.choose("Handheld", "nova", "RP Nova"))
        assertEquals(ChosenName("nova", NameSource.DEVICE_NAME), Hostname.choose(null, "nova", "RP Nova"))
        assertEquals(ChosenName("nova", NameSource.DEVICE_NAME), Hostname.choose("  ", "nova", "RP Nova"))
        assertEquals(ChosenName("rp-nova", NameSource.MODEL), Hostname.choose(null, null, "RP Nova"))
        assertEquals(ChosenName("rp-nova", NameSource.MODEL), Hostname.choose(null, "???", "RP Nova"))
        assertEquals(ChosenName("android", NameSource.DEFAULT), Hostname.choose(null, null, ""))
    }
}
