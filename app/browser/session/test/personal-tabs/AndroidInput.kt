@file:Suppress("PackageDirectoryMismatch", "UNUSED_PARAMETER")
package android.view.inputmethod

import android.os.Bundle
import android.view.KeyEvent

class EditorInfo
class InputContentInfo

/** The keyboard's calls that can change a page, as Android's wrapper passes them on. */
interface InputConnection

open class InputConnectionWrapper(target: InputConnection, mutable: Boolean) : InputConnection {
    open fun commitText(text: CharSequence?, newCursorPosition: Int) = true
    open fun commitText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?) = true
    open fun setComposingText(text: CharSequence?, newCursorPosition: Int) = true
    open fun setComposingText(text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?) = true
    open fun replaceText(start: Int, end: Int, text: CharSequence, newCursorPosition: Int, textAttribute: TextAttribute?) = true
    open fun deleteSurroundingText(beforeLength: Int, afterLength: Int) = true
    open fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int) = true
    open fun commitCompletion(text: CompletionInfo?) = true
    open fun commitCorrection(correctionInfo: CorrectionInfo?) = true
    open fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?) = true
    open fun sendKeyEvent(event: KeyEvent?) = true
    open fun performEditorAction(editorAction: Int) = true
    open fun performContextMenuAction(id: Int) = true
}
