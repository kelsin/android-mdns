package io.github.kelsin.mdns.adbwifi

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Handler
import android.provider.Settings
import android.util.Log
import io.github.kelsin.mdns.AppState
import io.github.kelsin.mdns.Prefs
import io.github.kelsin.mdns.adbwifi.WirelessDebugPolicy.Decision

/** Reads and writes Android's wireless debugging switch, and checks what the app needs to manage it. */
object WirelessDebugging {
    /** Settings.Global.ADB_WIFI_ENABLED, which the SDK hides. */
    const val SETTING = "adb_wifi_enabled"

    fun canWriteSettings(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) == PackageManager.PERMISSION_GRANTED

    fun hasLocation(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** The service reads the network name from the background (it starts at boot), which needs this too. */
    fun hasBackgroundLocation(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.ACCESS_BACKGROUND_LOCATION) == PackageManager.PERMISSION_GRANTED

    fun isLocationEnabled(context: Context): Boolean =
        context.getSystemService(LocationManager::class.java).isLocationEnabled

    fun isOn(context: Context): Boolean = Settings.Global.getInt(context.contentResolver, SETTING, 0) == 1

    /** Android itself then checks the access point is trusted, and asks the user on the device if it isn't. */
    fun turnOn(context: Context): Boolean = try {
        Settings.Global.putInt(context.contentResolver, SETTING, 1)
    } catch (e: SecurityException) {
        Log.w(TAG, "Couldn't switch wireless debugging on", e)
        false
    }

    /** The current network's name, for the app's own screen (in the foreground, fine location is enough). */
    @Suppress("DEPRECATION") // getConnectionInfo still answers apps holding location; its replacement needs a callback.
    fun currentSsid(context: Context): String? =
        Ssid.normalize(context.getSystemService(WifiManager::class.java).connectionInfo?.ssid)

    private const val TAG = "android-mdns"
}

/**
 * Switches wireless debugging back on when WiFi connects or the device roams, on allowed networks only. Lives in
 * MdnsService and runs on its handler thread.
 *
 * It reacts only to connections and roams, never to the setting itself turning off: if the user taps Cancel on
 * Android's prompt, or switches wireless debugging off in Settings, it stays off until the next connect or roam.
 */
class WirelessDebugKeeper(private val context: Context, private val handler: Handler) {
    private var connected = false
    private var ssid: String? = null
    private var bssid: String? = null
    private val check = Runnable { check() }

    /** Called for every capabilities update; only a new connection or access point schedules a check. */
    fun onWifi(ssid: String?, bssid: String?) {
        if (connected && ssid == this.ssid && bssid == this.bssid) return
        connected = true
        this.ssid = ssid
        this.bssid = bssid
        // Android turns wireless debugging off on a roam from its own broadcast, which can land after ours, so wait
        // for that before switching it back on.
        schedule(SETTLE_MS)
    }

    fun onWifiLost() {
        connected = false
        ssid = null
        bssid = null
        schedule(0)
    }

    /** The user changed the feature or the allowlist. */
    fun refresh() = schedule(0)

    fun stop() = handler.removeCallbacks(check)

    private fun schedule(delayMs: Long) {
        handler.removeCallbacks(check)
        handler.postDelayed(check, delayMs)
    }

    private fun check() {
        val prefs = Prefs(context)
        var decision = WirelessDebugPolicy.decide(
            featureOn = prefs.keepWirelessDebugging,
            canWriteSettings = WirelessDebugging.canWriteSettings(context),
            wifiConnected = connected,
            ssid = ssid,
            allowlist = prefs.wirelessDebuggingNetworks,
            currentlyOn = WirelessDebugging.isOn(context),
        )
        if (decision == Decision.TURN_ON && !WirelessDebugging.turnOn(context)) decision = Decision.NO_SETTINGS_PERMISSION
        AppState.update { it.copy(wirelessDebugging = decision, wifiSsid = ssid) }
    }

    private companion object {
        const val SETTLE_MS = 3_000L
    }
}
