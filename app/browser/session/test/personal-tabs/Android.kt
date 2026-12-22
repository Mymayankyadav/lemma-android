@file:Suppress("unused", "UNUSED_PARAMETER", "PackageDirectoryMismatch")
package android.content

/** The few Android calls that the Personal tab registry makes. Everything else still comes from android.jar. */
open class Context { open val applicationContext: Context get() = this }
class MutableContextWrapper(var baseContext: Context) : Context()
