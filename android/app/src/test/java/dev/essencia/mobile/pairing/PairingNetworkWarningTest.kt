package dev.essencia.mobile.pairing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pairing network gate (pure helper — the Compose screen itself needs
 * a host, so the decision logic is Android-free): with Wi-Fi off and
 * the relay opt-in disabled, initial pairing has no route to Desktop
 * and must warn honestly instead of timing out silently.
 */
class PairingNetworkWarningTest {

    @Test
    fun warnsOnlyWhenWifiOffAndRelayDisabled() {
        assertEquals(WIFI_PAIRING_WARNING, pairingWifiWarning(wifiConnected = false, allowRelay = false))
    }

    @Test
    fun staysQuietWhenPairingHasAPath() {
        assertNull(pairingWifiWarning(wifiConnected = true, allowRelay = false))
        assertNull(pairingWifiWarning(wifiConnected = false, allowRelay = true))
        assertNull(pairingWifiWarning(wifiConnected = true, allowRelay = true))
    }

    @Test
    fun warningNamesBothHonestRemedies() {
        val warning = WIFI_PAIRING_WARNING
        assertTrue("must name the Wi-Fi requirement", warning.contains("same Wi-Fi network"))
        assertTrue("must name the relay opt-in", warning.contains("Allow relay (VPN & 5G)"))
        assertTrue("must say where to enable relay", warning.contains("Settings"))
    }
}
