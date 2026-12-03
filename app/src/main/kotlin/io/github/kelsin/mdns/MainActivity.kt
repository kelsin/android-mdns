package io.github.kelsin.mdns

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import io.github.kelsin.mdns.adbwifi.Ssid
import io.github.kelsin.mdns.adbwifi.WirelessDebugPolicy.Decision
import io.github.kelsin.mdns.adbwifi.WirelessDebugging
import io.github.kelsin.mdns.responder.NameSource
import java.net.Inet4Address
import java.net.Inet6Address

/**
 * The one screen: hostname, IP, service state, the on/off switch and the name override, then the optional "keep
 * wireless debugging on" switch with its network allowlist.
 */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var hostname: TextView
    private lateinit var nameSource: TextView
    private lateinit var ipv4: TextView
    private lateinit var ipv6: TextView
    private lateinit var state: TextView
    private lateinit var enabled: Switch
    private lateinit var override: EditText
    private lateinit var adbKeep: Switch
    private lateinit var adbStatus: TextView
    private lateinit var adbNetworks: EditText

    private val listener: (Status) -> Unit = { render(it) }

    // Re-render when wireless debugging turns on or off, from this app, Settings or Android itself.
    private val adbObserver = object : ContentObserver(Handler(Looper.getMainLooper())) {
        override fun onChange(selfChange: Boolean) = render(AppState.status)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        prefs = Prefs(this)
        hostname = findViewById(R.id.hostname)
        nameSource = findViewById(R.id.name_source)
        ipv4 = findViewById(R.id.ipv4)
        ipv6 = findViewById(R.id.ipv6)
        state = findViewById(R.id.state)
        enabled = findViewById(R.id.enabled)
        override = findViewById(R.id.name_override)
        adbKeep = findViewById(R.id.adb_keep)
        adbStatus = findViewById(R.id.adb_status)
        adbNetworks = findViewById(R.id.adb_networks)

        // Target SDK 35+ draws edge to edge; keep the content clear of the system bars.
        findViewById<View>(R.id.root).setOnApplyWindowInsetsListener { view, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            WindowInsets.CONSUMED
        }

        override.setText(prefs.nameOverride.orEmpty())
        enabled.isChecked = prefs.enabled
        enabled.setOnCheckedChangeListener { _, on ->
            prefs.enabled = on
            if (on) MdnsService.start(this) else MdnsService.stop(this)
            render(AppState.status)
        }
        findViewById<Button>(R.id.save_name).setOnClickListener {
            prefs.nameOverride = override.text.toString()
            override.setText(prefs.nameOverride.orEmpty())
            if (prefs.enabled) MdnsService.start(this, refresh = true)
            render(AppState.status)
        }

        adbNetworks.setText(Ssid.formatList(prefs.wirelessDebuggingNetworks))
        adbKeep.isChecked = prefs.keepWirelessDebugging
        adbKeep.setOnCheckedChangeListener { _, on ->
            prefs.keepWirelessDebugging = on
            if (on) {
                if (!WirelessDebugging.hasLocation(this)) {
                    // Fine and coarse together, as Android 12+ requires; background location can't be asked for in the
                    // same dialog, so the status line gives the adb command for it.
                    requestPermissions(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION), REQUEST_LOCATION)
                }
                // The list starts with the network the device is on when the feature is first switched on.
                if (prefs.wirelessDebuggingNetworks.isEmpty()) addCurrentNetwork()
            }
            refreshService()
            render(AppState.status)
        }
        findViewById<Button>(R.id.adb_add_current).setOnClickListener {
            saveNetworks()
            addCurrentNetwork()
            refreshService()
            render(AppState.status)
        }
        findViewById<Button>(R.id.adb_save).setOnClickListener {
            saveNetworks()
            refreshService()
            render(AppState.status)
        }

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        // Opening the app is what lets Android deliver BOOT_COMPLETED to it, and the UI may always start the service.
        if (prefs.enabled) MdnsService.start(this)
    }

    override fun onStart() {
        super.onStart()
        contentResolver.registerContentObserver(Settings.Global.getUriFor(WirelessDebugging.SETTING), false, adbObserver)
        AppState.addListener(listener)
    }

    override fun onStop() {
        contentResolver.unregisterContentObserver(adbObserver)
        AppState.removeListener(listener)
        super.onStop()
    }

    private fun render(status: Status) {
        val chosen = chooseName(this)
        val running = status.phase != Status.Phase.STOPPED
        hostname.text = getString(R.string.hostname_value, status.label.takeIf { running } ?: chosen.label)
        val source = getString(
            when (chosen.source) {
                NameSource.OVERRIDE -> R.string.source_override
                NameSource.DEVICE_NAME -> R.string.source_device_name
                NameSource.MODEL -> R.string.source_model
                NameSource.DEFAULT -> R.string.source_default
            },
        )
        nameSource.text = if (running && status.label != null && status.label != chosen.label) {
            getString(R.string.source_renamed, chosen.label, source)
        } else {
            source
        }

        val (v4, v6) = if (running) status.ipv4 to status.ipv6 else wifiAddresses()
        ipv4.text = v4.joinToString("\n").ifEmpty { getString(R.string.none) }
        ipv6.text = v6.joinToString("\n").ifEmpty { getString(R.string.ipv6_off) }

        val phase = getString(
            when (status.phase) {
                Status.Phase.STOPPED -> R.string.state_stopped
                Status.Phase.WAITING_FOR_WIFI -> R.string.state_waiting
                Status.Phase.STARTING, Status.Phase.PROBING -> R.string.state_probing
                Status.Phase.ANSWERING -> R.string.state_answering
                Status.Phase.FAILED -> R.string.state_failed
            },
        )
        state.text = status.error?.let { getString(R.string.state_with_error, phase, it) } ?: phase
        if (enabled.isChecked != prefs.enabled) enabled.isChecked = prefs.enabled
        adbStatus.text = wirelessDebuggingStatus(status, running)
    }

    /** What the keep-on feature still needs, then whether wireless debugging is on and, if not, why. */
    private fun wirelessDebuggingStatus(status: Status, running: Boolean): String {
        val lines = mutableListOf<String>()
        fun grant(permission: String) = getString(R.string.adb_needs, "adb shell pm grant $packageName android.permission.$permission")
        if (!WirelessDebugging.canWriteSettings(this)) lines += grant("WRITE_SECURE_SETTINGS")
        if (!WirelessDebugging.hasLocation(this)) lines += grant("ACCESS_FINE_LOCATION")
        if (!WirelessDebugging.hasBackgroundLocation(this)) lines += grant("ACCESS_BACKGROUND_LOCATION")
        if (!WirelessDebugging.isLocationEnabled(this)) lines += getString(R.string.adb_location_off)
        lines += getString(if (WirelessDebugging.isOn(this)) R.string.adb_on else R.string.adb_off)
        if (prefs.keepWirelessDebugging) {
            when {
                !running -> lines += getString(R.string.adb_service_off)
                status.wirelessDebugging == Decision.NOT_ALLOWED -> lines += getString(R.string.adb_not_allowed, status.wifiSsid.orEmpty())
                status.wirelessDebugging == Decision.SSID_HIDDEN -> lines += getString(R.string.adb_ssid_hidden)
                status.wirelessDebugging == Decision.NO_WIFI -> lines += getString(R.string.adb_no_wifi)
            }
        }
        return lines.joinToString("\n")
    }

    private fun addCurrentNetwork() {
        val ssid = WirelessDebugging.currentSsid(this)
        if (ssid == null) {
            adbStatus.text = getString(R.string.adb_ssid_unknown)
            return
        }
        prefs.wirelessDebuggingNetworks = prefs.wirelessDebuggingNetworks + ssid
        adbNetworks.setText(Ssid.formatList(prefs.wirelessDebuggingNetworks))
    }

    private fun saveNetworks() {
        prefs.wirelessDebuggingNetworks = Ssid.parseList(adbNetworks.text.toString())
        adbNetworks.setText(Ssid.formatList(prefs.wirelessDebuggingNetworks))
    }

    private fun refreshService() {
        if (prefs.enabled) MdnsService.start(this, refresh = true)
    }

    @Deprecated("Activity's own callback; this app uses no AndroidX")
    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_LOCATION || !WirelessDebugging.hasLocation(this)) return
        if (prefs.keepWirelessDebugging && prefs.wirelessDebuggingNetworks.isEmpty()) addCurrentNetwork()
        refreshService()
        render(AppState.status)
    }

    /** The WiFi addresses when the service isn't running, using the same IPv6 rule as the service. */
    private fun wifiAddresses(): Pair<List<String>, List<String>> {
        val cm = getSystemService(ConnectivityManager::class.java)
        val network = cm.activeNetwork ?: return emptyList<String>() to emptyList()
        if (cm.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true) {
            return emptyList<String>() to emptyList()
        }
        val addresses = cm.getLinkProperties(network)?.linkAddresses?.map { it.address }.orEmpty()
        return addresses.filterIsInstance<Inet4Address>().map { it.hostAddress.orEmpty() } to
            addresses.filterIsInstance<Inet6Address>().filterNot { it.isLinkLocalAddress }.map { it.hostAddress.orEmpty() }
    }

    private companion object {
        const val REQUEST_LOCATION = 1
    }
}
