package io.github.kelsin.mdns.adbwifi

import io.github.kelsin.mdns.adbwifi.WirelessDebugPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WirelessDebugPolicyTest {
    private fun decide(
        featureOn: Boolean = true,
        canWrite: Boolean = true,
        wifi: Boolean = true,
        ssid: String? = "Home",
        allowlist: List<String> = listOf("Home", "Home-IoT"),
        on: Boolean = false,
    ) = WirelessDebugPolicy.decide(featureOn, canWrite, wifi, ssid, allowlist, on)

    @Test
    fun `turns it on for an allowed network`() {
        assertEquals(Decision.TURN_ON, decide())
        assertEquals(Decision.TURN_ON, decide(ssid = "Home-IoT"))
    }

    @Test
    fun `leaves it alone when already on`() {
        assertEquals(Decision.ALREADY_ON, decide(on = true))
    }

    @Test
    fun `never turns it on for a network outside the allowlist`() {
        assertEquals(Decision.NOT_ALLOWED, decide(ssid = "Hotel Guest"))
        assertEquals(Decision.NOT_ALLOWED, decide(ssid = "home")) // SSIDs are case-sensitive
        assertEquals(Decision.NOT_ALLOWED, decide(allowlist = emptyList()))
    }

    @Test
    fun `needs the feature, the grant, WiFi and a readable name, checked in that order`() {
        assertEquals(Decision.FEATURE_OFF, decide(featureOn = false, canWrite = false, wifi = false, ssid = null))
        assertEquals(Decision.NO_SETTINGS_PERMISSION, decide(canWrite = false, wifi = false, ssid = null))
        assertEquals(Decision.NO_WIFI, decide(wifi = false, ssid = null))
        assertEquals(Decision.SSID_HIDDEN, decide(ssid = null))
    }

    @Test
    fun `normalizes Android's SSID strings`() {
        assertEquals("Home", Ssid.normalize("\"Home\""))
        assertEquals("Home", Ssid.normalize("Home"))
        assertEquals("My \"quoted\" net", Ssid.normalize("\"My \"quoted\" net\""))
        assertNull(Ssid.normalize("<unknown ssid>"))
        assertNull(Ssid.normalize("\"\""))
        assertNull(Ssid.normalize(null))
    }

    @Test
    fun `parses one network per line`() {
        assertEquals(listOf("Home", "Home 5G", "home"), Ssid.parseList("  Home \n\nHome 5G\nHome\nhome\n"))
        assertEquals(emptyList<String>(), Ssid.parseList(""))
        assertEquals("Home\nHome 5G", Ssid.formatList(listOf("Home", "Home 5G")))
    }
}
