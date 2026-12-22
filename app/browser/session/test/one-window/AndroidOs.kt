@file:Suppress("unused", "UNUSED_PARAMETER", "PackageDirectoryMismatch")
package android.os

interface IBinder

/** In another process, or after this one ended, a Binder is only a [Proxy]. */
open class Binder : IBinder { class Proxy : IBinder }

class Bundle {
    val values = mutableMapOf<String, Any?>()
    fun putBinder(name: String, value: IBinder?) { values[name] = value }
    fun getBinder(name: String) = values[name] as? IBinder
    fun keySet(): Set<String> = values.keys
    fun size() = values.size
}

class Build {
    class VERSION { companion object { @JvmField var SDK_INT = 35 } }
    class VERSION_CODES { companion object { const val Q = 29 } }
}

class Looper { companion object { @JvmStatic fun getMainLooper() = Looper() } }
class Handler(looper: Looper) { fun postDelayed(task: Runnable, delay: Long) = true }

class SystemClock {
    companion object {
        @JvmField var now = 1_000L
        @JvmStatic fun elapsedRealtime() = now
    }
}
