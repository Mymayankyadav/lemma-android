@file:Suppress("unused", "PackageDirectoryMismatch")
package android.os

class Build {
    class VERSION { companion object { @JvmField var SDK_INT = 35 } }
    class VERSION_CODES { companion object { const val Q = 29 } }
}

class SystemClock {
    companion object {
        @JvmField var now = 1_000L
        @JvmStatic fun elapsedRealtime() = now
    }
}
