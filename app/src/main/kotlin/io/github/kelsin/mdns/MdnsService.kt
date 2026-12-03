package io.github.kelsin.mdns

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.database.ContentObserver
import android.net.ConnectivityManager
import android.net.ConnectivityManager.NetworkCallback.FLAG_INCLUDE_LOCATION_INFO
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import io.github.kelsin.mdns.adbwifi.Ssid
import io.github.kelsin.mdns.adbwifi.WirelessDebugKeeper
import io.github.kelsin.mdns.responder.MdnsResponder
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.NetworkInterface

/**
 * Foreground service that runs for as long as the responder is switched on, and runs the responder itself only while
 * WiFi is connected.
 *
 * The service stays up while WiFi is down because Android 12+ won't let a background app start a foreground service
 * when WiFi comes back: only the boot broadcast, an app update or the user opening the app may start it. So the
 * network callback lives here and starts and stops the responder and the multicast lock, not the service.
 *
 * Type `connectedDevice`: it serves other devices on the local network, uses CHANGE_WIFI_MULTICAST_STATE (one of the
 * permissions Android 14 requires for that type), may be started from BOOT_COMPLETED on Android 15+ (dataSync may not)
 * and has no run-time limit (dataSync is capped at 6 hours a day on Android 15+).
 */
class MdnsService : Service() {
    private lateinit var thread: HandlerThread
    private lateinit var handler: Handler
    private lateinit var connectivity: ConnectivityManager
    private lateinit var multicastLock: WifiManager.MulticastLock

    // Touched only on [handler]'s thread.
    private var wifi: Network? = null
    private var linkProperties: LinkProperties? = null
    private var responder: MdnsResponder? = null
    private var responderInterface: String? = null
    private var responderBaseLabel: String? = null

    private lateinit var wifiManager: WifiManager
    private lateinit var wirelessDebugKeeper: WirelessDebugKeeper

    // On Android 12+ the callback only sees the network name and access point when asked for location info (and the
    // app holds location); on Android 11 they come from WifiManager instead.
    private val networkCallback: ConnectivityManager.NetworkCallback =
        if (Build.VERSION.SDK_INT >= 31) {
            object : ConnectivityManager.NetworkCallback(FLAG_INCLUDE_LOCATION_INFO) {
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                    onWifiDetails(capabilities.transportInfo as? WifiInfo)
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = onWifiLink(network, properties)
                override fun onLost(network: Network) = onWifiLost(network)
            }
        } else {
            object : ConnectivityManager.NetworkCallback() {
                @Suppress("DEPRECATION")
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
                    onWifiDetails(wifiManager.connectionInfo)
                override fun onLinkPropertiesChanged(network: Network, properties: LinkProperties) = onWifiLink(network, properties)
                override fun onLost(network: Network) = onWifiLost(network)
            }
        }

    private fun onWifiDetails(info: WifiInfo?) {
        // 02:00:00:00:00:00 is what Android reports when it hides the access point.
        wirelessDebugKeeper.onWifi(Ssid.normalize(info?.ssid), info?.bssid?.takeUnless { it == HIDDEN_BSSID })
    }

    private fun onWifiLink(network: Network, properties: LinkProperties) {
        wifi = network
        linkProperties = properties
        refresh()
    }

    private fun onWifiLost(network: Network) {
        if (network != wifi) return
        wifi = null
        linkProperties = null
        wirelessDebugKeeper.onWifiLost()
        refresh()
    }

    private val nameObserver by lazy {
        object : ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) = refresh()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        if (!goForeground()) return
        thread = HandlerThread("mdns-control").apply { start() }
        handler = Handler(thread.looper)
        connectivity = getSystemService(ConnectivityManager::class.java)
        wifiManager = getSystemService(WifiManager::class.java)
        multicastLock = wifiManager.createMulticastLock(TAG).apply { setReferenceCounted(false) }
        wirelessDebugKeeper = WirelessDebugKeeper(this, handler)
        AppState.update { it.copy(phase = Status.Phase.WAITING_FOR_WIFI, error = null) }
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) // A LAN without internet is fine.
            .build()
        connectivity.registerNetworkCallback(request, networkCallback, handler)
        contentResolver.registerContentObserver(Settings.Global.getUriFor(DEVICE_NAME_SETTING), false, nameObserver)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Every startForegroundService() call must be followed by startForeground().
        if (!goForeground()) return START_NOT_STICKY
        if (intent?.action == ACTION_REFRESH && ::handler.isInitialized) {
            handler.post {
                refresh()
                wirelessDebugKeeper.refresh()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (::handler.isInitialized) {
            connectivity.unregisterNetworkCallback(networkCallback)
            contentResolver.unregisterContentObserver(nameObserver)
            handler.post {
                wirelessDebugKeeper.stop()
                stopResponder()
            }
            thread.quitSafely()
        }
        AppState.update { Status() }
        super.onDestroy()
    }

    /** Starts, updates or stops the responder to match the WiFi state and the chosen name. Runs on [handler]. */
    private fun refresh() {
        val properties = linkProperties
        val interfaceName = properties?.interfaceName
        val addresses = properties?.linkAddresses?.map { it.address }.orEmpty()
        val ipv4 = addresses.filterIsInstance<Inet4Address>()
        // Link-local fe80:: exists even when the network has no IPv6, and most tools can't use it without a scope, so
        // IPv6 counts as on only when the interface has a routable (global or ULA) address.
        val ipv6 = addresses.filterIsInstance<Inet6Address>().filterNot { it.isLinkLocalAddress }
        val baseLabel = chooseName(this).label

        if (interfaceName == null || (ipv4.isEmpty() && ipv6.isEmpty())) {
            stopResponder()
            AppState.update { it.copy(phase = Status.Phase.WAITING_FOR_WIFI, label = null, ipv4 = emptyList(), ipv6 = emptyList(), error = null) }
            updateNotification()
            return
        }
        AppState.update { it.copy(ipv4 = ipv4.map { a -> a.hostAddress.orEmpty() }, ipv6 = ipv6.map { a -> a.hostAddress.orEmpty() }) }

        val current = responder
        if (current != null && responderInterface == interfaceName && responderBaseLabel == baseLabel) {
            current.updateAddresses(ipv4, ipv6)
            updateNotification()
            return
        }

        stopResponder()
        val networkInterface = try {
            NetworkInterface.getByName(interfaceName)
        } catch (e: IOException) {
            null
        }
        if (networkInterface == null) {
            fail("WiFi interface $interfaceName not found", null)
            return
        }
        val network = wifi
        multicastLock.acquire()
        responderInterface = interfaceName
        responderBaseLabel = baseLabel
        responder = MdnsResponder(networkInterface, baseLabel, ipv4, ipv6, responderListener, configureSocket = { socket ->
            try {
                network?.bindSocket(socket)
            } catch (e: IOException) {
                Log.w(TAG, "Couldn't bind the socket to the WiFi network; relying on the multicast interface", e)
            }
        }).also { it.start() }
    }

    private fun stopResponder() {
        responder?.stop()
        responder = null
        responderInterface = null
        responderBaseLabel = null
        if (::multicastLock.isInitialized && multicastLock.isHeld) multicastLock.release()
    }

    private val responderListener = object : MdnsResponder.Listener {
        override fun onStateChanged(state: MdnsResponder.State, label: String) {
            val phase = when (state) {
                MdnsResponder.State.STARTING -> Status.Phase.STARTING
                MdnsResponder.State.PROBING -> Status.Phase.PROBING
                MdnsResponder.State.ANNOUNCED -> Status.Phase.ANSWERING
                MdnsResponder.State.STOPPED -> return
                MdnsResponder.State.FAILED -> Status.Phase.FAILED
            }
            AppState.update { it.copy(phase = phase, label = label) }
            updateNotification()
        }

        override fun onError(message: String, error: Throwable?) {
            Log.w(TAG, message, error)
            AppState.update { it.copy(error = message) }
        }
    }

    private fun fail(message: String, error: Throwable?) {
        Log.w(TAG, message, error)
        AppState.update { it.copy(phase = Status.Phase.FAILED, error = message) }
        updateNotification()
    }

    private fun goForeground(): Boolean = try {
        startForeground(NOTIFICATION_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        true
    } catch (e: RuntimeException) {
        // ForegroundServiceStartNotAllowedException (Android 12+) or a missing type permission (Android 14+).
        Log.e(TAG, "Couldn't start in the foreground", e)
        AppState.update { Status(phase = Status.Phase.FAILED, error = "Android refused the foreground service: ${e.message}") }
        stopSelf()
        false
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.channel_name), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun updateNotification() {
        getSystemService(NotificationManager::class.java).notify(NOTIFICATION_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val status = AppState.status
        val text = when (status.phase) {
            Status.Phase.ANSWERING -> getString(R.string.notification_answering, "${status.label}.local", status.ipv4.firstOrNull() ?: status.ipv6.firstOrNull().orEmpty())
            Status.Phase.STARTING, Status.Phase.PROBING -> getString(R.string.notification_probing, "${status.label ?: chooseName(this).label}.local")
            Status.Phase.FAILED -> status.error ?: getString(R.string.state_failed)
            else -> getString(R.string.notification_waiting)
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_notification)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
        // Android 12+ otherwise hides a new foreground service notification for up to 10 seconds.
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        return builder.build()
    }

    companion object {
        private const val TAG = "android-mdns"
        private const val CHANNEL_ID = "status"
        private const val NOTIFICATION_ID = 1
        const val ACTION_REFRESH = "io.github.kelsin.mdns.REFRESH"
        private const val HIDDEN_BSSID = "02:00:00:00:00:00"

        /** Only works while the app may start foreground services: from the UI, boot or an app update. */
        fun start(context: Context, refresh: Boolean = false) {
            val intent = Intent(context, MdnsService::class.java)
            if (refresh) intent.action = ACTION_REFRESH
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, MdnsService::class.java))
        }
    }
}
