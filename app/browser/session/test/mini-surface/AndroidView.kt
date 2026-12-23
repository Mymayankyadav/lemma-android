@file:Suppress("PackageDirectoryMismatch")
package android.view

import android.graphics.SurfaceTexture

open class View

open class ViewGroup : View() {
    interface OnHierarchyChangeListener {
        fun onChildViewAdded(parent: View?, child: View?)
        fun onChildViewRemoved(parent: View?, child: View?)
    }

    private var hierarchy: OnHierarchyChangeListener? = null
    fun setOnHierarchyChangeListener(listener: OnHierarchyChangeListener?) { hierarchy = listener }
    fun addView(child: View) { hierarchy?.onChildViewAdded(this, child) }
}

class TextureView : View() {
    interface SurfaceTextureListener {
        fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int)
        fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int)
        fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean
        fun onSurfaceTextureUpdated(surface: SurfaceTexture)
    }

    var surfaceTextureListener: SurfaceTextureListener? = null
}
