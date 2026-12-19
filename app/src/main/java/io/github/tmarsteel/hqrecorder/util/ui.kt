package io.github.tmarsteel.hqrecorder.util

import android.content.Context
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.EditText
import android.widget.FrameLayout
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import com.google.android.material.snackbar.Snackbar
import io.github.tmarsteel.hqrecorder.R

inline fun <reified T> AdapterView<*>.setSelectedItemByPredicate(predicate: (T) -> Boolean) {
    for (optionIdx in 0 until count) {
        val item = getItemAtPosition(optionIdx) as T
        if (predicate(item)) {
            setSelection(optionIdx)
            return
        }
    }
}

fun <T> ArrayAdapter<T>.items(): Sequence<T> = sequence {
    for (position in 0 until count) {
        @Suppress("UNCHECKED_CAST")
        yield(getItem(position) as T)
    }
}

/**
 * Shows a dialog asking the user for a single line of text.
 * @param onConfirm invoked with the entered text when the user confirms
 */
fun Context.showTextInputDialog(
    @StringRes title: Int,
    initialValue: String,
    onConfirm: (String) -> Unit,
) {
    val input = EditText(this).apply {
        setText(initialValue)
        setHint(R.string.record_target_name_hint)
        isSingleLine = true
        imeOptions = EditorInfo.IME_ACTION_DONE
        selectAll()
    }
    val container = FrameLayout(this).apply {
        val padding = resources.getDimensionPixelSize(R.dimen.activity_horizontal_margin)
        setPadding(padding, 0, padding, 0)
        addView(input)
    }
    // a hardware enter key triggers the editor action more than once
    var confirmed = false
    val dialog = AlertDialog.Builder(this)
        .setTitle(title)
        .setView(container)
        .setPositiveButton(R.string.dialog_ok) { _, _ ->
            if (!confirmed) {
                confirmed = true
                onConfirm(input.text.toString())
            }
        }
        .setNegativeButton(R.string.dialog_cancel, null)
        .create()
    input.setOnEditorActionListener { _, actionId, _ ->
        if (actionId == EditorInfo.IME_ACTION_DONE) {
            if (dialog.isShowing) {
                dialog.getButton(AlertDialog.BUTTON_POSITIVE).performClick()
            }
            true
        } else false
    }
    dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    dialog.show()
    input.requestFocus()
}

/**
 * Like [Snackbar.make], but the message is shown above the bottom navigation of the main activity instead of being
 * covered by it.
 */
fun makeSnackbar(view: View, @StringRes text: Int, duration: Int): Snackbar {
    return makeSnackbar(view, view.resources.getText(text), duration)
}

fun makeSnackbar(view: View, text: CharSequence, duration: Int): Snackbar {
    return Snackbar.make(view, text, duration).setAnchorView(R.id.activity_main_bottom_nav)
}
