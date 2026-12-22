@file:Suppress("PackageDirectoryMismatch")
package android.app

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Bundle
import io.github.mymayankyadav.lemma.browser.Phone

open class Activity : Context() {
    lateinit var phone: Phone
    private lateinit var launched: Intent
    var intent: Intent
        get() = launched
        set(value) { launched = value }
    val isTaskRoot get() = phone.taskOf(this)?.records?.first { !it.finishing }?.activity === this
    val taskId get() = phone.taskOf(this)?.id ?: -1
    var isFinishing = false
        private set

    protected open fun onCreate(savedInstanceState: Bundle?) = Unit
    protected open fun onNewIntent(intent: Intent) = Unit
    protected open fun onDestroy() = Unit
    open fun finish() { isFinishing = true; phone.finish(this) }
    override fun startActivity(intent: Intent) = phone.start(intent, this)
    override fun getSharedPreferences(name: String, mode: Int): SharedPreferences = phone.preferences

    fun create(phone: Phone, intent: Intent, saved: Bundle?) { this.phone = phone; this.intent = intent; onCreate(saved) }
    fun again(intent: Intent) = onNewIntent(intent)
    fun destroy() = onDestroy()
}
