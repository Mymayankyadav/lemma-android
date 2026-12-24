@file:Suppress("UNUSED_PARAMETER", "PackageDirectoryMismatch")
package org.lemma.browser.shell.chrome

import android.app.Activity
import android.app.Dialog
import android.view.View

object V12Tokens { fun palette(activity: Activity) = Unit }

fun v12SheetDialog(activity: Activity, palette: Unit, title: String, close: String, content: View, secure: Boolean) = Dialog(content)
