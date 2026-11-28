package io.github.kelsin.mdns.responder

enum class NameSource { OVERRIDE, DEVICE_NAME, MODEL, DEFAULT }

data class ChosenName(val label: String, val source: NameSource)

/** Picks the `.local` label: the user's override, else the global `device_name` setting, else the model. */
object Hostname {
    const val DEFAULT_LABEL = "android"
    private const val MAX_LABEL = 63

    /** Lowercases and maps anything outside `[a-z0-9-]` to `-` ("Retroid Pocket Nova" -> "retroid-pocket-nova"). */
    fun sanitize(raw: String?): String? {
        if (raw == null) return null
        val label = raw.lowercase()
            .replace(Regex("[^a-z0-9-]+"), "-")
            .replace(Regex("-{2,}"), "-")
            .trim('-')
            .take(MAX_LABEL)
            .trimEnd('-')
        return label.ifEmpty { null }
    }

    fun choose(override: String?, deviceName: String?, model: String?): ChosenName {
        sanitize(override)?.let { return ChosenName(it, NameSource.OVERRIDE) }
        sanitize(deviceName)?.let { return ChosenName(it, NameSource.DEVICE_NAME) }
        sanitize(model)?.let { return ChosenName(it, NameSource.MODEL) }
        return ChosenName(DEFAULT_LABEL, NameSource.DEFAULT)
    }
}
