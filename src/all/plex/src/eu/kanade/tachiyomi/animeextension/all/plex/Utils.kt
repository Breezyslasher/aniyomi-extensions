package eu.kanade.tachiyomi.animeextension.all.plex

import android.text.Editable
import android.text.TextWatcher
import android.widget.Button
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceScreen
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import okhttp3.Response

val JSON = Json {
    ignoreUnknownKeys = true
    explicitNulls = false
    coerceInputValues = true
}

inline fun <reified T> Response.parseAs(): T = use {
    if (!it.isSuccessful) {
        throw Exception("HTTP error ${it.code}")
    }
    JSON.decodeFromString(it.body.string())
}

fun Long.formatBytes(): String = when {
    this >= 1_000_000_000 -> "%.2f GB".format(this / 1_000_000_000.0)
    this >= 1_000_000 -> "%.2f MB".format(this / 1_000_000.0)
    this >= 1_000 -> "%.2f KB".format(this / 1_000.0)
    this > 1 -> "$this bytes"
    this == 1L -> "$this byte"
    else -> ""
}

/** Plex reports bitrates in kbps. */
fun Long.formatKbps(): String = when {
    this >= 1000 -> "%.1f Mbps".format(this / 1000.0)
    else -> "$this kbps"
}

fun Long.formatDuration(): String {
    val totalMinutes = this / 60_000
    val hours = totalMinutes / 60
    val minutes = totalMinutes % 60
    return if (hours > 0) "${hours}h ${minutes}m" else "${minutes}m"
}

/**
 * plex.direct host names encode the server's address in their first label
 * (https://192-168-1-28.<hash>.plex.direct:32400 -> 192.168.1.28). They only
 * resolve through public DNS, and many routers block them (DNS rebind
 * protection), so the LAN address is derived from the name itself as a
 * fallback. Returns null for anything that isn't a plex.direct IPv4 name.
 */
fun plexDirectFallbackUrl(uri: String): String? {
    val match = Regex("""^https?://(\d{1,3}(?:-\d{1,3}){3})\.[^.]+\.plex\.direct(?::(\d+))?""")
        .find(uri) ?: return null
    val octets = match.groupValues[1].split("-")
    if (octets.any { it.toInt() > 255 }) return null
    val port = match.groupValues[2].ifEmpty { "32400" }
    return "http://${octets.joinToString(".")}:$port"
}

fun PreferenceScreen.addEditTextPreference(
    title: String,
    default: String,
    summary: String,
    dialogMessage: String? = null,
    inputType: Int? = null,
    validate: ((String) -> Boolean)? = null,
    validationMessage: String? = null,
    key: String = title,
    restartRequired: Boolean = false,
    onComplete: () -> Unit = {},
) {
    EditTextPreference(context).apply {
        this.key = key
        this.title = title
        this.summary = summary
        this.setDefaultValue(default)
        dialogTitle = title
        this.dialogMessage = dialogMessage

        setOnBindEditTextListener { editText ->
            if (inputType != null) {
                editText.inputType = inputType
            }

            if (validate != null) {
                editText.addTextChangedListener(
                    object : TextWatcher {
                        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

                        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

                        override fun afterTextChanged(editable: Editable?) {
                            requireNotNull(editable)

                            val text = editable.toString()
                            val isValid = text.isBlank() || validate(text)

                            editText.error = if (!isValid) validationMessage else null
                            editText.rootView.findViewById<Button>(android.R.id.button1)
                                ?.isEnabled = editText.error == null
                        }
                    },
                )
            }
        }

        setOnPreferenceChangeListener { _, newValue ->
            try {
                val text = newValue as String
                val result = text.isBlank() || validate?.invoke(text) ?: true

                if (restartRequired && result) {
                    Toast.makeText(context, "Restart Aniyomi to apply new setting.", Toast.LENGTH_LONG).show()
                }

                if (result) onComplete()

                result
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }
        }
    }.also(::addPreference)
}

data class Quality(
    val height: Int,
    val width: Int,
    val videoBitrate: Int, // kbps
    val description: String,
)

object Constants {
    val QUALITIES_LIST = listOf(
        Quality(2160, 3840, 40000, "4K - 40 Mbps"),
        Quality(1080, 1920, 20000, "1080p - 20 Mbps"),
        Quality(1080, 1920, 12000, "1080p - 12 Mbps"),
        Quality(1080, 1920, 8000, "1080p - 8 Mbps"),
        Quality(720, 1280, 4000, "720p - 4 Mbps"),
        Quality(720, 1280, 3000, "720p - 3 Mbps"),
        Quality(480, 854, 1500, "480p - 1.5 Mbps"),
        Quality(360, 640, 720, "360p - 720 kbps"),
    )
}
