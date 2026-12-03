package io.github.kelsin.mdns.adbwifi

/**
 * Whether to switch Android's wireless debugging back on, with no Android types so it can be unit tested.
 *
 * Android turns wireless debugging off whenever WiFi drops or the device roams to another access point. With
 * WRITE_SECURE_SETTINGS (granted once over adb) the app may switch it back on, but only on networks in the user's
 * allowlist: Android then asks "Allow wireless debugging on this network?" once per access point not yet trusted, and
 * that prompt should never appear on a network the user doesn't want.
 */
object WirelessDebugPolicy {
    enum class Decision {
        /** Switch it on. */
        TURN_ON,

        /** It's already on: nothing to do. */
        ALREADY_ON,

        /** The user hasn't switched the feature on. */
        FEATURE_OFF,

        /** WRITE_SECURE_SETTINGS hasn't been granted over adb. */
        NO_SETTINGS_PERMISSION,

        /** Not connected to WiFi. */
        NO_WIFI,

        /** Connected, but Android hides the network name: location permission missing or Location switched off. */
        SSID_HIDDEN,

        /** Connected to a network that isn't in the allowlist. */
        NOT_ALLOWED,
    }

    fun decide(
        featureOn: Boolean,
        canWriteSettings: Boolean,
        wifiConnected: Boolean,
        ssid: String?,
        allowlist: Collection<String>,
        currentlyOn: Boolean,
    ): Decision = when {
        !featureOn -> Decision.FEATURE_OFF
        !canWriteSettings -> Decision.NO_SETTINGS_PERMISSION
        !wifiConnected -> Decision.NO_WIFI
        ssid == null -> Decision.SSID_HIDDEN
        ssid !in allowlist -> Decision.NOT_ALLOWED
        currentlyOn -> Decision.ALREADY_ON
        else -> Decision.TURN_ON
    }
}

/** Android's SSID strings: quoted when the name is UTF-8, `<unknown ssid>` when hidden from the caller. */
object Ssid {
    private const val UNKNOWN = "<unknown ssid>"

    /** The plain network name, or null when Android hid it or there is none. */
    fun normalize(raw: String?): String? {
        if (raw == null || raw == UNKNOWN) return null
        val name = if (raw.length >= 2 && raw.startsWith('"') && raw.endsWith('"')) raw.substring(1, raw.length - 1) else raw
        return name.ifEmpty { null }
    }

    /** One name per line; blank lines and duplicates dropped. SSIDs are case-sensitive, so case is kept. */
    fun parseList(text: String): List<String> = text.lines().map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    fun formatList(names: Collection<String>): String = names.joinToString("\n")
}
