@file:Suppress("PackageDirectoryMismatch")
package android.net

class Uri private constructor(private val value: String) {
    override fun toString() = value
    override fun equals(other: Any?) = other is Uri && other.value == value
    override fun hashCode() = value.hashCode()
    companion object { @JvmStatic fun parse(value: String) = Uri(value) }
}
