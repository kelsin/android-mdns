package io.github.kelsin.mdns

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import io.github.kelsin.mdns.responder.ChosenName
import io.github.kelsin.mdns.responder.Hostname
import java.util.concurrent.CopyOnWriteArraySet

/** What the status screen and the notification show. Written by [MdnsService], read on the main thread. */
data class Status(
    val phase: Phase = Phase.STOPPED,
    /** The label in use, which can differ from the chosen one after a conflict (`nova-2`). */
    val label: String? = null,
    val ipv4: List<String> = emptyList(),
    val ipv6: List<String> = emptyList(),
    val error: String? = null,
) {
    enum class Phase { STOPPED, WAITING_FOR_WIFI, STARTING, PROBING, ANSWERING, FAILED }
}

object AppState {
    private val main = Handler(Looper.getMainLooper())
    private val listeners = CopyOnWriteArraySet<(Status) -> Unit>()

    @Volatile
    var status = Status()
        private set

    fun update(transform: (Status) -> Status) {
        synchronized(this) { status = transform(status) }
        main.post { listeners.forEach { it(status) } }
    }

    fun addListener(listener: (Status) -> Unit) {
        listeners += listener
        listener(status)
    }

    fun removeListener(listener: (Status) -> Unit) {
        listeners -= listener
    }
}

/** The two things the user can change: whether the responder runs, and a name override. */
class Prefs(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var enabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, true)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    var nameOverride: String?
        get() = prefs.getString(KEY_OVERRIDE, null)?.takeIf { it.isNotBlank() }
        set(value) = prefs.edit().putString(KEY_OVERRIDE, value?.trim()?.takeIf { it.isNotEmpty() }).apply()

    private companion object {
        const val KEY_ENABLED = "enabled"
        const val KEY_OVERRIDE = "name_override"
    }
}

/** Settings.Global key that sync-roms writes over adb (`settings put global device_name <name>`). */
const val DEVICE_NAME_SETTING = "device_name"

fun chooseName(context: Context): ChosenName = Hostname.choose(
    override = Prefs(context).nameOverride,
    deviceName = Settings.Global.getString(context.contentResolver, DEVICE_NAME_SETTING),
    model = android.os.Build.MODEL,
)
