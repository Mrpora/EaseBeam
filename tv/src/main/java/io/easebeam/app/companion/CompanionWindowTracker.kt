package io.easebeam.app.companion

import android.app.Activity
import android.app.Dialog
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.widget.EditText
import java.lang.ref.WeakReference

/**
 * 顶层活跃窗口跟踪器（解决 framework `AlertDialog` 独立 Window 问题）。
 *
 * `M3Dialogs.kt` 与 `AddServerDialog.kt` 均使用 `android.app.AlertDialog`，弹窗打开时
 * `activity.currentFocus` 为 `null` 且 `activity.dispatchKeyEvent` 无法送达弹窗。
 * 本类以弱引用栈记录当前 resumed Activity 与最顶层显示中的 Dialog，统一路由按键与文本直输。
 */
object CompanionWindowTracker {

    private var activeActivity: WeakReference<Activity>? = null
    private val dialogStack = ArrayList<WeakReference<Dialog>>()

    @Volatile
    var activeScreen: String = "HOME"

    @Volatile
    var onHomeStopRequest: (() -> Unit)? = null

    @Synchronized
    fun onActivityResumed(activity: Activity, screenName: String) {
        activeActivity = WeakReference(activity)
        activeScreen = screenName
    }

    @Synchronized
    fun onActivityPaused(activity: Activity) {
        if (activeActivity?.get() === activity) {
            activeActivity = null
        }
    }

    @Synchronized
    fun onDialogShown(dialog: Dialog) {
        dialogStack.removeAll { it.get() == null || it.get() === dialog }
        dialogStack.add(WeakReference(dialog))
    }

    @Synchronized
    fun onDialogDismissed(dialog: Dialog) {
        dialogStack.removeAll { it.get() == null || it.get() === dialog }
    }

    @Synchronized
    fun currentActivity(): Activity? = activeActivity?.get()?.takeUnless { it.isFinishing }

    @Synchronized
    fun topDialog(): Dialog? {
        while (dialogStack.isNotEmpty()) {
            val d = dialogStack.last().get()
            if (d != null && d.isShowing) return d
            dialogStack.removeAt(dialogStack.lastIndex)
        }
        return null
    }

    @Synchronized
    fun dismissAllDialogs() {
        val snapshot = dialogStack.mapNotNull { it.get() }
        dialogStack.clear()
        for (d in snapshot) {
            runCatching { if (d.isShowing) d.dismiss() }
        }
    }

    /** 当前顶层窗口内聚焦的 EditText（先查 Dialog Window，再查 Activity Window）。 */
    fun focusedEditText(): EditText? {
        val d = topDialog()
        val fromDialog = d?.window?.decorView?.findFocus()
        if (fromDialog is EditText) return fromDialog
        if (d != null && d.isShowing) return null // 弹窗在前台时不穿透到下层 Activity
        val act = currentActivity()
        return act?.currentFocus as? EditText
    }

    fun isPasswordInput(edit: EditText): Boolean {
        val variation = edit.inputType and InputType.TYPE_MASK_VARIATION
        val cls = edit.inputType and InputType.TYPE_MASK_CLASS
        return (cls == InputType.TYPE_CLASS_TEXT && (
            variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD ||
                variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
            )) ||
            (cls == InputType.TYPE_CLASS_NUMBER && variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD)
    }

    /**
     * 按键分发至顶层活跃窗口（先 Dialog，无 Dialog 再 Activity）。
     *
     * 直接调用 `superDispatchKeyEvent`/`Activity.dispatchKeyEvent` 会跳过 `ViewRootImpl`
     * 的方向焦点搜索阶段；若目标视图未直接消费 `DPAD_*`，在此补齐 `focusSearch` + `requestFocus`。
     */
    fun dispatchKeyCode(keyCode: Int): Boolean {
        val down = KeyEvent(KeyEvent.ACTION_DOWN, keyCode)
        val up = KeyEvent(KeyEvent.ACTION_UP, keyCode)
        val d = topDialog()
        if (d != null && d.isShowing) {
            val w = d.window ?: return false
            val handledDown = w.superDispatchKeyEvent(down)
            val handledUp = w.superDispatchKeyEvent(up)
            if (!handledDown && !handledUp) {
                moveFocusByDirection(w.decorView, keyCode)
            }
            return true
        }
        val act = currentActivity() ?: return false
        val handledDown = act.dispatchKeyEvent(down)
        val handledUp = act.dispatchKeyEvent(up)
        if (!handledDown && !handledUp) {
            moveFocusByDirection(act.window?.decorView, keyCode)
        }
        return true
    }

    private fun moveFocusByDirection(decor: View?, keyCode: Int) {
        if (decor == null) return
        val dir = when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> View.FOCUS_UP
            KeyEvent.KEYCODE_DPAD_DOWN -> View.FOCUS_DOWN
            KeyEvent.KEYCODE_DPAD_LEFT -> View.FOCUS_LEFT
            KeyEvent.KEYCODE_DPAD_RIGHT -> View.FOCUS_RIGHT
            else -> return
        }
        val focused = decor.findFocus()
        val next = focused?.focusSearch(dir) ?: decor.focusSearch(dir)
        if (next != null) {
            next.requestFocus(dir)
        }
    }

    /** 仅用于诊断判断当前是否有可视输入框焦点（供 /info 轮询）。 */
    fun textFocusSnapshot(): Pair<Boolean, Boolean> {
        val edit = runCatching { focusedEditText() }.getOrNull() ?: return false to false
        return true to isPasswordInput(edit)
    }

    /** 若 [view] 已挂在 window，返回其是否仍可见。 */
    fun isShowingDialog(): Boolean = topDialog() != null

    @Suppress("unused")
    private fun _anchor(v: View?) = v != null
}
