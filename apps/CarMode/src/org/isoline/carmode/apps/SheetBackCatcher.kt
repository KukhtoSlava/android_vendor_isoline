/*
 * Copyright (C) 2026 The Isoline Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.isoline.carmode.apps

import android.content.Context
import android.graphics.PixelFormat
import android.util.Log
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.WindowManager
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher

/**
 * Back for the all-apps sheet. The car screen's window is not focusable (a tap on it would
 * raise its task over the map's, docs/car-mode-taskview.md 4.2), so keys go to the window
 * of the top task — the navigator's, or nobody's with an empty slot. Back would then go
 * through the hidden navigator's screens instead of closing the sheet. While the sheet is
 * up, a 1x1 invisible, untouchable system dialog window above the apps takes the key focus
 * and turns Back into closing the sheet; touches pass through it. TYPE_SYSTEM_DIALOG needs
 * INTERNAL_SYSTEM_WINDOW (held for the car screen's trusted overlay) and, unlike
 * TYPE_APPLICATION_OVERLAY, is not subject to the "display over other apps" app-op, which
 * can be off (low-RAM default, user, policy) and would hide the window silently. The car
 * screen closes the sheet whenever it leaves the screen, so the window never holds the
 * focus over another app.
 */
class SheetBackCatcher(
    context: Context,
    private val onBack: () -> Unit,
    /** System dialogs are being closed (ACTION_CLOSE_SYSTEM_DIALOGS): the sheet goes. */
    private val onDismiss: () -> Unit,
) {
    private val context = context.applicationContext
    private val wm = this.context.getSystemService(WindowManager::class.java)
    private var view: View? = null

    private val backCallback = OnBackInvokedCallback { onBack() }

    fun show() {
        if (view != null) return
        val v = object : View(context) {
            // Without the back-invoked dispatcher (legacy key path).
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode != KeyEvent.KEYCODE_BACK) return super.dispatchKeyEvent(event)
                if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) onBack()
                return true
            }

            // A plain View does nothing here; WindowManager calls it on the root of every
            // visible window when system dialogs are closed (Home, recents, ...).
            override fun onCloseSystemDialogs(reason: String?) = onDismiss()

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                findOnBackInvokedDispatcher()?.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_DEFAULT, backCallback)
            }

            override fun onDetachedFromWindow() {
                findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(backCallback)
                super.onDetachedFromWindow()
            }
        }.apply {
            isFocusable = true
            isFocusableInTouchMode = true
        }
        val lp = WindowManager.LayoutParams(
            1, 1,
            WindowManager.LayoutParams.TYPE_SYSTEM_DIALOG,
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            title = "CarMode apps sheet (Back)"
        }
        runCatching { wm.addView(v, lp) }
            .onSuccess {
                view = v
                v.requestFocus()
            }
            .onFailure { Log.w(TAG, "no Back for the sheet", it) }
    }

    fun hide() {
        val v = view ?: return
        view = null
        runCatching { wm.removeViewImmediate(v) }
    }

    private companion object {
        const val TAG = "CarMode"
    }
}
