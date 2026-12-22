@file:Suppress("unused", "PackageDirectoryMismatch")
package android.content

import android.net.Uri
import android.os.Bundle

/** The Android calls between a start and a browser window. Phone.kt decides what each start does. */
data class ComponentName(val packageName: String, val className: String) {
    constructor(context: Context, type: Class<*>) : this(context.packageName, type.name)
}

class ActivityNotFoundException : RuntimeException()
class ClipData

abstract class Context {
    val packageName = "lemma"
    abstract fun startActivity(intent: Intent)
    abstract fun getSharedPreferences(name: String, mode: Int): SharedPreferences
    val resources = object : Resources { override fun getBoolean(id: Int) = true }
    interface Resources { fun getBoolean(id: Int): Boolean }

    companion object { const val MODE_PRIVATE = 0 }
}

class Intent(action: String?, data: Uri? = null) {
    constructor(context: Context, type: Class<*>) : this(null) { component = ComponentName(context, type) }

    private var actionName = action
    private var address = data
    private var own: String? = null
    var component: ComponentName? = null
    val action get() = actionName
    val data get() = address
    val dataString get() = address?.toString()
    val identifier get() = own
    var type: String? = null
    var clipData: ClipData? = null
    var selector: Intent? = null
    var flags = 0
    var extras: Bundle? = null
        private set

    fun setAction(value: String?): Intent { actionName = value; return this }
    fun setData(value: Uri?): Intent { address = value; return this }
    fun setIdentifier(value: String?): Intent { own = value; return this }
    fun addFlags(value: Int): Intent { flags = flags or value; return this }
    fun putExtras(value: Bundle): Intent { extras = (extras ?: Bundle()).also { it.values += value.values }; return this }
    fun putExtra(name: String, value: String?): Intent { extras = (extras ?: Bundle()).also { it.values[name] = value }; return this }
    fun getStringExtra(name: String) = extras?.values?.get(name) as? String

    companion object {
        const val ACTION_MAIN = "android.intent.action.MAIN"
        const val ACTION_VIEW = "android.intent.action.VIEW"
        const val FLAG_ACTIVITY_NO_ANIMATION = 0x00010000
        const val FLAG_ACTIVITY_CLEAR_TASK = 0x00008000
        const val FLAG_ACTIVITY_REORDER_TO_FRONT = 0x00020000
        const val FLAG_ACTIVITY_NO_USER_ACTION = 0x00040000
        const val FLAG_ACTIVITY_NEW_TASK = 0x10000000
        const val FLAG_ACTIVITY_SINGLE_TOP = 0x20000000
    }
}
