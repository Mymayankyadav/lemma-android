package io.github.mymayankyadav.lemma.browser.features

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.Intent
import android.net.Uri
import android.os.PersistableBundle
import android.widget.Toast

internal object LemmaCaptures {
    private const val APP_LINK = "https://mymayankyadav.github.io/lemma/#"
    // Core's first-party App Link parser bounds the encoded route before dispatch.
    private const val MAX_ROUTE_LENGTH = 2048
    internal const val WORKSPACE_ACTIVITY = "io.github.mymayankyadav.lemma.MainActivity"

    fun makeCard(activity: Activity, text: String, address: String, title: String) {
        if (text.isBlank()) return
        val route = Uri.Builder().path("/cards")
            .appendQueryParameter("new", "1")
            .appendQueryParameter("front", text)
            .appendQueryParameter("back", "")
        if (!openDraft(activity, route, address, title)) {
            Toast.makeText(activity, "Couldn’t open the card draft.", Toast.LENGTH_LONG).show()
        }
    }

    fun saveToNotes(activity: Activity, text: String, address: String, title: String): Boolean {
        if (text.isBlank()) return false
        val route = Uri.Builder().path("/notes/new").appendQueryParameter("text", text)
        return openDraft(activity, route, address, title)
    }

    private fun openDraft(activity: Activity, route: Uri.Builder, address: String, title: String): Boolean {
        if (activity.baseContext == null || activity.isFinishing || activity.isDestroyed) return false
        val fragment = route.appendQueryParameter("source", address)
            .appendQueryParameter("title", title).build().toString()
        if (fragment.length > MAX_ROUTE_LENGTH) return false
        // Keep auth and navigation in the same first-party App Link handler used by Capture.
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(APP_LINK + fragment))
            .setClassName(activity.packageName, WORKSPACE_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return try {
            activity.startActivity(intent)
            true
        } catch (_: ActivityNotFoundException) {
            false
        } catch (_: SecurityException) {
            false
        }
    }

    internal fun cardClip(text: String, address: String, title: String): ClipData {
        val content = listOf(text, title, address).filter(String::isNotBlank).joinToString("\n\n")
        return ClipData.newPlainText("Lemma card", content).apply {
            description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
    }
}
