@file:Suppress("unused", "UNUSED_PARAMETER", "PackageDirectoryMismatch")
package android.content

import android.net.Uri

/** The few Android calls between a tapped link and the browser. Everything else comes from android.jar. */
open class ComponentName(val name: String)
class ActivityNotFoundException : RuntimeException()

abstract class Context {
    open val applicationContext: Context get() = this
    abstract fun getSharedPreferences(name: String, mode: Int): SharedPreferences
    abstract fun startActivity(intent: Intent)
    abstract val resources: Resources
    interface Resources { fun getBoolean(id: Int): Boolean }

    companion object { const val MODE_PRIVATE = 0 }
}

class Intent(context: Context, private val target: Class<*>) {
    private var actionName: String? = null
    private var address: Uri? = null
    private val extras = mutableMapOf<String, String?>()
    var flags = 0
        private set
    fun setAction(value: String?): Intent { actionName = value; return this }
    fun getAction(): String? = actionName
    fun setData(value: Uri?): Intent { address = value; return this }
    fun getData(): Uri? = address
    fun addFlags(value: Int): Intent { flags = flags or value; return this }
    fun putExtra(name: String, value: String?): Intent { extras[name] = value; return this }
    fun getStringExtra(name: String): String? = extras[name]
    fun setIdentifier(value: String?): Intent = this
    fun target(): String = target.simpleName
    override fun toString() = "Intent($actionName, $address, $extras)"

    companion object {
        const val ACTION_MAIN = "android.intent.action.MAIN"
        const val ACTION_VIEW = "android.intent.action.VIEW"
        const val FLAG_ACTIVITY_NEW_TASK = 0x10000000
        const val FLAG_ACTIVITY_NO_ANIMATION = 0x00010000
    }
}
