package io.github.mymayankyadav.lemma.browser.features

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.widget.Toast

internal object LemmaCaptures {
    private const val CAPTURE_URL = "https://mymayankyadav.github.io/lemma/#/?capture=1"
    internal const val WORKSPACE_ACTIVITY = "io.github.mymayankyadav.lemma.MainActivity"

    fun makeCard(activity: Activity, text: String, address: String, title: String) {
        val clipboard = activity.getSystemService(ClipboardManager::class.java)
        if (text.isBlank() || clipboard == null) return
        val clip = ClipData.newPlainText("Lemma card", listOf(text, title, address).filter(String::isNotBlank).joinToString("\n\n"))
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        try {
            clipboard.setPrimaryClip(clip)
        } catch (_: RuntimeException) {
            Toast.makeText(activity, "Couldn’t copy the text for a card.", Toast.LENGTH_LONG).show()
            return
        }
        // The Capture tile and launcher shortcut use this exact first-party App Link.
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(CAPTURE_URL))
            .setClassName(activity.packageName, WORKSPACE_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val message = try {
            activity.startActivity(intent)
            "Copied for your card. Choose Card in Capture, then paste."
        } catch (_: ActivityNotFoundException) {
            "Copied for your card. Open Capture, choose Card, then paste."
        }
        Toast.makeText(activity, message, Toast.LENGTH_LONG).show()
    }

    // Native text shares open an editable Capture draft. They cannot confirm a saved note.
    @Suppress("UNUSED_PARAMETER")
    fun saveToNotes(activity: Activity, text: String, address: String, title: String): Boolean = false
}
