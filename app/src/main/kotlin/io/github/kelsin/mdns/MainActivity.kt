package io.github.kelsin.mdns

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.widget.Button
import android.widget.EditText
import android.widget.Switch
import android.widget.TextView
import io.github.kelsin.mdns.responder.NameSource
import java.net.Inet4Address
import java.net.Inet6Address

/** The one screen: hostname, IP, service state, the on/off switch and the name override. */
class MainActivity : Activity() {
    private lateinit var prefs: Prefs
    private lateinit var hostname: TextView
    private lateinit var nameSource: TextView
    private lateinit var ipv4: TextView
    private lateinit var ipv6: TextView
    private lateinit var state: TextView
    private lateinit var enabled: Switch
    private lateinit var override: EditText

    private val listener: (Status) -> Unit = { render(it) }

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

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        // Opening the app is what lets Android deliver BOOT_COMPLETED to it, and the UI may always start the service.
        if (prefs.enabled) MdnsService.start(this)
    }

    override fun onStart() {
        super.onStart()
        AppState.addListener(listener)
    }

    override fun onStop() {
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
}
