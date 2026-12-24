@file:Suppress("PackageDirectoryMismatch")
package android.util

/** Every line that Lemma writes, so that a test can look for an address in them. */
class Log {
    companion object {
        val lines = mutableListOf<String>()
        @JvmStatic fun w(tag: String, text: String): Int { lines += "$tag $text"; return 0 }
    }
}
