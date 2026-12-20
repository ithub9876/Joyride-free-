package inc.`fun`.joyride.skydive

import android.os.Bundle
import android.text.InputType
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import org.json.JSONObject

/**
 * Commit edits to the focused editor using API 30+ AccessibilityNodeInfo actions
 * (ACTION_SET_TEXT, ACTION_SET_SELECTION, ACTION_IME_ENTER). Never reads password fields.
 */
internal object SkydiveEditor {
    fun sensitive(type: Int) = when (type and (InputType.TYPE_MASK_CLASS or InputType.TYPE_MASK_VARIATION)) {
        0x81, 0x91, 0xe1, 0x12 -> true
        else -> false
    }

    fun navigation(key: String, options: Int): Int? {
        val action = options and EditorInfo.IME_MASK_ACTION
        return when (key.lowercase()) {
            "tab" -> EditorInfo.IME_ACTION_NEXT.takeIf {
                action == it || options and EditorInfo.IME_FLAG_NAVIGATE_NEXT != 0
            }
            "enter", "return" -> action.takeIf {
                options and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 &&
                    (it == EditorInfo.IME_ACTION_NEXT || it == EditorInfo.IME_ACTION_PREVIOUS)
            }
            else -> null
        }
    }

    fun apply(ax: SkydiveWindows, target: SkydiveWindows.Target, params: JSONObject, text: String?): Boolean {
        if (text != null && (text.isEmpty() || text.length > 8192)) return false
        val node = ax.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return false
        if (!node.refresh() || node.windowId != target.id || !node.isEnabled || !node.isFocused ||
            !node.isEditable || node.isPassword || sensitive(node.inputType)
        ) return false

        val existing = if (node.isShowingHintText) "" else node.text?.toString().orEmpty()
        val rawStart = node.textSelectionStart
        val rawEnd = node.textSelectionEnd
        val start = if (rawStart >= 0 && rawEnd >= 0) minOf(rawStart, rawEnd).coerceIn(0, existing.length) else existing.length
        val end = if (rawStart >= 0 && rawEnd >= 0) maxOf(rawStart, rawEnd).coerceIn(0, existing.length) else existing.length

        if (params.optBoolean("require_selection")) {
            if (params.optBoolean("after_delete")) {
                if (existing.isNotEmpty()) return false
            } else if (existing.isEmpty() || start != 0 || end != existing.length) return false
        }

        if (text != null) {
            val result = existing.replaceRange(start, end, text)
            val ok = setText(node, result)
            if (ok && end < existing.length) {
                setSelection(node, start + text.length, start + text.length)
            }
            return ok
        }

        val chord = params.getString("key").lowercase()
        return when (chord) {
            "ctrl+a" -> {
                if (existing.isEmpty()) false else setSelection(node, 0, existing.length)
            }
            "enter", "return" -> {
                if (node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)) {
                    true
                } else {
                    setText(node, existing.replaceRange(start, end, "\n"))
                }
            }
            "backspace" -> {
                when {
                    start < end -> setText(node, existing.removeRange(start, end)).also {
                        if (it) setSelection(node, start, start)
                    }
                    start > 0 -> setText(node, existing.removeRange(start - 1, start)).also {
                        if (it) setSelection(node, start - 1, start - 1)
                    }
                    else -> false
                }
            }
            "delete" -> {
                when {
                    start < end -> setText(node, existing.removeRange(start, end)).also {
                        if (it) setSelection(node, start, start)
                    }
                    end < existing.length -> setText(node, existing.removeRange(end, end + 1)).also {
                        if (it) setSelection(node, start, start)
                    }
                    else -> false
                }
            }
            "left" -> if (start > 0) setSelection(node, start - 1, start - 1) else false
            "right" -> if (end < existing.length) setSelection(node, end + 1, end + 1) else false
            "home" -> setSelection(node, 0, 0)
            "end" -> setSelection(node, existing.length, existing.length)
            "tab" -> node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
            else -> {
                if (chord.matches(Regex("[a-z0-9]"))) {
                    setText(node, existing.replaceRange(start, end, params.getString("key")))
                } else {
                    false
                }
            }
        }
    }

    private fun setText(node: AccessibilityNodeInfo, value: String): Boolean =
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_TEXT,
            Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
            }
        )

    private fun setSelection(node: AccessibilityNodeInfo, start: Int, end: Int): Boolean =
        node.performAction(
            AccessibilityNodeInfo.ACTION_SET_SELECTION,
            Bundle().apply {
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, start)
                putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, end)
            }
        )
}
