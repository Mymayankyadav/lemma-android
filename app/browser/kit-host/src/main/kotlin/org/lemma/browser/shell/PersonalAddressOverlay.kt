package org.lemma.browser.shell

import android.app.Activity
import android.text.InputType
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import org.lemma.browser.shell.ask.AddressBarInput
import org.lemma.browser.shell.ask.addressBarSubmission
import org.lemma.browser.shell.history.HistoryControls
import org.lemma.browser.shell.history.HistoryStore

/** Opens the ordinary Personal address input and its history suggestions at the supplied card width. */
object PersonalAddressOverlay {
    fun open(activity: Activity, parent: FrameLayout, address: String, navigate: (String) -> Boolean): AutoCloseable {
        val input = EditText(activity).apply {
            id = R.id.browser_address
            setText(address)
            setHint(R.string.ask_address_hint)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO or EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            setSingleLine()
            setSelectAllOnFocus(true)
            importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
        }
        val history = HistoryControls(activity, HistoryStore.personal(activity)) { navigate(it) }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(input)
            addView(history.suggestionsView)
        }
        val ime = activity.getSystemService(InputMethodManager::class.java)
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(value: CharSequence?, start: Int, count: Int, after: Int) = Unit
            override fun onTextChanged(value: CharSequence?, start: Int, before: Int, count: Int) = history.suggest(value?.toString().orEmpty())
            override fun afterTextChanged(value: android.text.Editable?) = Unit
        })
        input.setOnEditorActionListener { _, action, event ->
            if (action != EditorInfo.IME_ACTION_GO && event?.keyCode != android.view.KeyEvent.KEYCODE_ENTER) false
            else {
                val target = addressBarSubmission(input.text.toString()) as? AddressBarInput.Web
                if (target == null || !navigate(target.address)) input.setError(activity.getString(R.string.invalid_address))
                true
            }
        }
        parent.addView(container)
        input.requestFocus()
        input.post { if (input.isShown && input.hasFocus()) ime?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT) }
        return AutoCloseable {
            history.close()
            ime?.hideSoftInputFromWindow(input.windowToken, 0)
            parent.removeView(container)
        }
    }
}
