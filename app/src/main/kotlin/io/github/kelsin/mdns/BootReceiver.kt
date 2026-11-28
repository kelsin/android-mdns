package io.github.kelsin.mdns

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * Starts the service after boot and after the app is updated (`adb install -r` kills the running service). Both
 * broadcasts are on Android 12's list of exemptions from the background foreground-service start ban, and
 * `connectedDevice` services may still be started from BOOT_COMPLETED on Android 15+.
 *
 * Android delivers BOOT_COMPLETED only to apps that have been opened at least once since install, and only after the
 * user unlocks the device if it has a lock screen.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!Prefs(context).enabled) return
        try {
            MdnsService.start(context)
        } catch (e: RuntimeException) {
            // ForegroundServiceStartNotAllowedException if an OEM or battery restriction blocks it.
            Log.e("android-mdns", "Couldn't start the responder after ${intent.action}", e)
        }
    }
}
