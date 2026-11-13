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

package org.isoline.carmode

import android.app.Activity
import android.app.ActivityManager
import android.app.ActivityTaskManager
import android.app.WindowConfiguration
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Outline
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.window.TaskSnapshotManager
import java.util.concurrent.Executors
import kotlin.math.abs

/**
 * The car mode recents carousel (step 17, plan S12): the recents button opens it instead of
 * Quickstep's Overview, which would animate to the regular home screen (the launcher fork
 * redirects every way to Overview here while car mode is on). Cards of the recent tasks,
 * most recent first, without the car screen, the settings and the navigator in the map
 * slot: tap — switch to the task, swipe up — close it. Back, a tap beside the cards or the
 * recents button again close the carousel.
 *
 * Protected by START_TASKS_FROM_RECENTS (signature|privileged|recents): the launcher holds
 * it as the recents component, other apps do not. Outside car mode it closes at once.
 */
class CarRecentsActivity : Activity() {
    private lateinit var row: LinearLayout
    private lateinit var empty: TextView
    private val loader = Executors.newSingleThreadExecutor()
    // Bumped by every reload: snapshot results of an older load are dropped.
    private var loadSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
    }

    // The recents button while the carousel is up: toggle.
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        Log.i(TAG, "recents again: closing the carousel")
        finish()
    }

    override fun onResume() {
        super.onResume()
        if (!CarModeController.isActive(this)) {
            Log.i(TAG, "not in car mode: no carousel")
            finish()
            return
        }
        reload()
    }

    override fun onPause() {
        super.onPause()
        // Anything that covers it (a task switched to, Home) ends it: the next press of the
        // button opens a fresh one.
        if (!isFinishing) finish()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Loads still running deliver into nothing (see reload).
        loadSeq++
        loader.shutdownNow()
    }

    private fun buildUi(): View {
        row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(GAP_DP.dp, 0, GAP_DP.dp, 0)
        }
        val scroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            clipToPadding = false
            addView(row, FrameLayout.LayoutParams(WRAP_CONTENT, MATCH_PARENT))
        }
        empty = TextView(this).apply {
            text = getString(R.string.recents_empty)
            setTextColor(getColor(R.color.car_on_surface))
            textSize = 18f
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        return FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.car_scrim))
            // A tap beside the cards closes the carousel.
            setOnClickListener { finish() }
            addView(scroll, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            // Above the cards: the "all apps" tile is there even with no recent tasks.
            addView(
                empty,
                FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP).apply {
                    topMargin = EMPTY_TOP_DP.dp
                },
            )
        }
    }

    private fun reload() {
        val seq = ++loadSeq
        row.removeAllViews()
        val tasks = recentTasks()
        empty.visibility = if (tasks.isEmpty()) View.VISIBLE else View.GONE
        addTasks(tasks, seq)
        // The last tile: all apps (plan, S12).
        row.addView(allAppsTile())
    }

    private fun addTasks(tasks: List<ActivityManager.RecentTaskInfo>, seq: Int) {
        val keyguard = getSystemService(android.app.KeyguardManager::class.java)
        for (task in tasks) {
            val card = Card(task)
            row.addView(card.view)
            // A locked profile (work profile with its own lock) shows no snapshot, like
            // Overview: the card keeps its plain background.
            if (keyguard?.isDeviceLocked(task.userId) == true) continue
            loader.execute {
                val bitmap = snapshot(task.taskId)
                runOnUiThread {
                    if (seq == loadSeq && !isDestroyed && bitmap != null) {
                        card.setSnapshot(bitmap)
                    } else {
                        bitmap?.recycle()
                    }
                }
            }
        }
    }

    /**
     * Recent tasks, most recent first: available ones (not of an uninstalled app); home,
     * recents, pinned and locked tasks are left out by the system already. Left out here:
     * this app's own tasks (car screen, settings, the carousel) and the map slot's — the task
     * the car screen embeds (CarSlot), or, while that is not known, a multi-window task of
     * the chosen navigator (the slot is multi-window).
     */
    private fun recentTasks(): List<ActivityManager.RecentTaskInfo> {
        val navigator = NavAppResolver.current(this)
        return runCatching {
            ActivityTaskManager.getInstance().getRecentTasks(
                MAX_TASKS,
                ActivityManager.RECENT_IGNORE_UNAVAILABLE,
                userId,
            )
        }.onFailure { Log.w(TAG, "cannot read the recent tasks", it) }
            .getOrDefault(emptyList())
            .filter { task ->
                val pkg = task.baseIntent?.component?.packageName
                    ?: task.baseActivity?.packageName
                val slot = CarSlot.taskId
                val inSlot = if (slot != -1) {
                    task.taskId == slot
                } else {
                    pkg == navigator &&
                        task.configuration.windowConfiguration.windowingMode ==
                        WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW
                }
                pkg != null && pkg != packageName && !inSlot
            }
    }

    // Background thread.
    private fun snapshot(taskId: Int): Bitmap? =
        runCatching {
            // Android 17: the snapshot's buffer is not handed out (getHardwareBuffer returns
            // null), only wrapped into a hardware bitmap. The bitmap keeps its own reference;
            // the snapshot's is closed right away, as ThumbnailData does.
            val snap = TaskSnapshotManager.getInstance()
                .getTaskSnapshot(taskId, TaskSnapshotManager.RESOLUTION_LOW)
                ?: return null
            try {
                snap.wrapToBitmap()
            } finally {
                snap.closeBuffer()
            }
        }.onFailure { Log.w(TAG, "no snapshot of task $taskId", it) }.getOrNull()

    private fun switchTo(task: ActivityManager.RecentTaskInfo) {
        Log.i(TAG, "switching to task ${task.taskId}")
        runCatching { ActivityTaskManager.getService().startActivityFromRecents(task.taskId, null) }
            .onFailure { Log.w(TAG, "cannot switch to task ${task.taskId}", it) }
        finish()
    }

    private fun close(card: Card) {
        Log.i(TAG, "closing task ${card.task.taskId}")
        runCatching { ActivityTaskManager.getInstance().removeTask(card.task.taskId) }
            .onFailure { Log.w(TAG, "cannot close task ${card.task.taskId}", it) }
        row.removeView(card.view)
        // Only the "all apps" tile left.
        if (row.childCount <= 1) empty.visibility = View.VISIBLE
    }

    /** The last tile: opens the car screen's all-apps sheet (step 19). */
    private fun allAppsTile(): View =
        LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(
                TextView(context).apply {
                    text = getString(R.string.apps_all)
                    setTextColor(getColor(R.color.car_on_surface))
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                    maxLines = 1
                    setPadding(0, (ICON_DP.dp - 20.dp) / 2, 0, 0)
                },
                LinearLayout.LayoutParams(MATCH_PARENT, ICON_DP.dp).apply { bottomMargin = 8.dp },
            )
            addView(
                FrameLayout(context).apply {
                    setBackgroundColor(getColor(R.color.car_surface))
                    outlineProvider = object : ViewOutlineProvider() {
                        override fun getOutline(view: View, outline: Outline) {
                            outline.setRoundRect(
                                0, 0, view.width, view.height, CORNER_DP.dp.toFloat())
                        }
                    }
                    clipToOutline = true
                    addView(
                        ImageView(context).apply {
                            setImageResource(R.drawable.ic_all_apps)
                            imageTintList = android.content.res.ColorStateList.valueOf(
                                getColor(R.color.car_on_surface))
                        },
                        FrameLayout.LayoutParams(48.dp, 48.dp, Gravity.CENTER),
                    )
                },
                LinearLayout.LayoutParams(CARD_DP.dp, tileHeight()),
            )
            setOnClickListener {
                Log.i(TAG, "all apps")
                startActivity(
                    Intent(this@CarRecentsActivity, CarHomeActivity::class.java)
                        .putExtra(CarHomeActivity.EXTRA_OPEN_APPS, true)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                finish()
            }
            layoutParams = LinearLayout.LayoutParams(CARD_DP.dp, WRAP_CONTENT).apply {
                marginStart = GAP_DP.dp / 2
                marginEnd = GAP_DP.dp / 2
            }
        }

    // As a task card's snapshot: the screen's proportions within the screen's height.
    private fun tileHeight(): Int {
        val dm = resources.displayMetrics
        val byWidth = CARD_DP.dp * dm.heightPixels / dm.widthPixels.coerceAtLeast(1)
        return byWidth.coerceAtMost(dm.heightPixels * 2 / 3)
    }

    /** One task: app icon and name, the task's snapshot. Tap — switch, swipe up — close. */
    private inner class Card(val task: ActivityManager.RecentTaskInfo) {
        private val thumb = ImageView(this@CarRecentsActivity).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            setBackgroundColor(getColor(R.color.car_surface))
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, CORNER_DP.dp.toFloat())
                }
            }
            clipToOutline = true
        }

        val view: View = LinearLayout(this@CarRecentsActivity).apply {
            orientation = LinearLayout.VERTICAL
            val pkg = task.baseIntent?.component?.packageName ?: task.baseActivity?.packageName
            val pm = packageManager
            val app = runCatching { pm.getApplicationInfo(pkg!!, 0) }.getOrNull()
            addView(
                LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    addView(
                        ImageView(context).apply {
                            app?.let { setImageDrawable(pm.getApplicationIcon(it)) }
                        },
                        LinearLayout.LayoutParams(ICON_DP.dp, ICON_DP.dp),
                    )
                    addView(
                        TextView(context).apply {
                            text = app?.let { pm.getApplicationLabel(it) } ?: pkg
                            setTextColor(getColor(R.color.car_on_surface))
                            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                            maxLines = 1
                            setPadding(8.dp, 0, 0, 0)
                        }
                    )
                },
                LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
                    bottomMargin = 8.dp
                },
            )
            addView(thumb, LinearLayout.LayoutParams(CARD_DP.dp, thumbHeight()))
            setOnTouchListener(SwipeUp())
        }.also {
            it.layoutParams = LinearLayout.LayoutParams(CARD_DP.dp, WRAP_CONTENT).apply {
                marginStart = GAP_DP.dp / 2
                marginEnd = GAP_DP.dp / 2
            }
        }

        fun setSnapshot(bitmap: Bitmap) = thumb.setImageBitmap(bitmap)

        // The card keeps the screen's proportions, within the screen's height.
        private fun thumbHeight(): Int {
            val dm = resources.displayMetrics
            val byWidth = CARD_DP.dp * dm.heightPixels / dm.widthPixels.coerceAtLeast(1)
            return byWidth.coerceAtMost(dm.heightPixels * 2 / 3)
        }

        /** Tap — switch; drag up past a third of the card's height (or a fling) — close. */
        private inner class SwipeUp : View.OnTouchListener {
            private val slop = ViewConfiguration.get(this@CarRecentsActivity).scaledTouchSlop
            private var downX = 0f
            private var downY = 0f
            private var dragging = false
            private var downTime = 0L

            override fun onTouch(v: View, e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = e.rawX
                        downY = e.rawY
                        downTime = e.eventTime
                        dragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dy = e.rawY - downY
                        if (!dragging && dy < -slop && abs(dy) > abs(e.rawX - downX)) {
                            dragging = true
                            // The horizontal scroll must not take the gesture now.
                            v.parent.requestDisallowInterceptTouchEvent(true)
                        }
                        if (dragging) {
                            v.translationY = dy.coerceAtMost(0f)
                            v.alpha = 1f + dy.coerceAtMost(0f) / v.height
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!dragging) {
                            if (abs(e.rawX - downX) < slop && abs(e.rawY - downY) < slop) {
                                switchTo(task)
                            }
                            return true
                        }
                        val dy = e.rawY - downY
                        val fast = (e.eventTime - downTime) < FLING_MS && dy < -2 * slop
                        if (-dy > v.height / 3 || fast) {
                            v.animate().translationY(-v.height.toFloat()).alpha(0f)
                                .setDuration(ANIM_MS).withEndAction { close(this@Card) }.start()
                        } else {
                            v.animate().translationY(0f).alpha(1f).setDuration(ANIM_MS).start()
                        }
                        return true
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        v.animate().translationY(0f).alpha(1f).setDuration(ANIM_MS).start()
                        return true
                    }
                }
                return false
            }
        }
    }

    private val Int.dp: Int
        get() = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, toFloat(), resources.displayMetrics).toInt()

    private companion object {
        const val TAG = "CarMode"
        const val MAX_TASKS = 20
        // Plan, section 3: cards of 130 dp, horizontal scroll.
        const val CARD_DP = 130
        const val GAP_DP = 24
        const val ICON_DP = 24
        const val CORNER_DP = 16
        const val ANIM_MS = 200L
        const val FLING_MS = 250L
        const val EMPTY_TOP_DP = 96
    }
}
