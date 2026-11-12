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

package org.isoline.taskviewlab

import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Region
import android.os.Bundle
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.ViewTreeObserver
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.ScrollView
import android.widget.TextView
import kotlin.math.abs

/**
 * TaskView lab client: the "car screen" side of the car mode plan.
 *
 * Owns a SurfaceView slot (2/3 of the screen, or all of it when expanded) and asks
 * SystemUI's TaskViewLabService to run another app's activity in it. Everything that
 * happens is logged with tag "TaskViewLab" (uptime ms) so it can be read from logcat.
 *
 * adb control (all optional, the buttons do the same):
 *   am broadcast -a org.isoline.taskviewlab.CMD -p org.isoline.taskviewlab --es cmd <cmd>
 *   start:<package>[/<activity>][:multi]  expand  collapse  toggle  intercept:on|off
 *   visible:on|off  reorder:on|off  autoraise:on|off  nofocus:on|off  trusted:on|off
 *   veil:on|off  anim:fade|slide
 *   remove  release  dump  orient:land|port|free  radius:<px>
 */
class LabActivity : Activity() {

    private lateinit var root: FrameLayout
    private lateinit var slot: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var catcher: View
    private lateinit var collapseButton: Button
    private lateinit var panel: LinearLayout
    private lateinit var logView: TextView
    private lateinit var interceptButton: Button

    private var host: ITaskViewLabHost? = null
    private var surfaceReady = false
    private var expanded = false
    private var resumed = false
    private var autoStarted = false
    // A session exists on the server for this client (created, not released).
    private var sessionLive = false
    // The current session's binder (from ITaskViewLabHost.create); all calls go through it.
    private var session: ITaskViewLabSession? = null
    // Transition token: every delayed step of a state animation checks it, so a step of an
    // abandoned transition (setExpandedNow, onPause) cannot overwrite the newer state.
    private var animToken = 0
    private var animTarget = false
    private var bound = false
    private lateinit var picker: View
    private var panelShown = true
    private var animating = false
    private var pendingExpanded: Boolean? = null
    private var intercept = true
    private var lastBounds = Rect()
    private var lastStart: String = "org.lineageos.jelly"
    private var taskId = -1
    // Working configuration found by the experiments (docs/car-mode-taskview.md, 4.2-4.8):
    // without it a tap on this window raises its task over the embedded one, and touches
    // to the embedded task are dropped as untrusted.
    private var autoRaise = true
    // Snapshot veil over the task while it grows (no black area during the app's redraw).
    private var veilEnabled = true
    // "fade": fade-through the background color (default); "slide": panel slide + snapshot veil.
    private var animMode = "fade"

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                log("connected to $name")
                val h = ITaskViewLabHost.Stub.asInterface(binder)
                host = h
                createSession(h)
            }

            override fun onServiceDisconnected(name: ComponentName) {
                log("disconnected (SystemUI died?)")
                // Callbacks of the dead session still queued on the UI thread must not
                // touch the state the reconnect starts from.
                clientGen++
                host = null
                session = null
                sessionLive = false
                // The task went away with SystemUI's task organizer (4.15), and the dead
                // server may not have reported it. On reconnect the new session's
                // onInitialized starts the slot app again.
                taskId = -1
                autoStarted = false
                lastRefill = 0L
            }
        }

    // Generation of the current session's callbacks (see Callbacks).
    private var clientGen = 0

    /**
     * Callbacks of one session. Called on binder threads; hop to the UI thread. Each session
     * gets its own instance: oneway callbacks carry no session id, so a callback of an
     * older session that is still queued (onSessionReleased after a quick release and
     * re-create) is recognised by its generation and dropped.
     */
    private inner class Callbacks(private val gen: Int) : ITaskViewLabClient.Stub() {
        private fun cb(block: () -> Unit) = ui { if (gen == clientGen) block() }

            override fun onInitialized() = cb {
                log("cb onInitialized")
                // The app chosen last time goes into the slot by itself, once per activity.
                if (!autoStarted) {
                    autoStarted = true
                    refillSlot("auto-start")
                }
            }

            override fun onExternalLaunch(id: Int) = cb {
                log("cb onExternalLaunch $id -> expand")
                if (resumed) setExpanded(true) else setExpandedNow(true)
            }

            override fun onTaskCreated(id: Int, name: ComponentName) = cb {
                taskId = id
                log("cb onTaskCreated $id ${name.flattenToShortString()}")
            }

            override fun onTaskVisibilityChanged(id: Int, visible: Boolean) = cb {
                log("cb onTaskVisibilityChanged $id $visible")
            }

            override fun onTaskInfoChanged(id: Int, bounds: Rect, mode: Int, summary: String) =
                cb {
                    val match = if (bounds == lastBounds) "==slot" else "!=slot $lastBounds"
                    log("cb onTaskInfoChanged $summary [$match]")
                }

            override fun onTaskRemovalStarted(id: Int) = cb {
                log("cb onTaskRemovalStarted $id")
                if (id == taskId) taskId = -1
            }

            override fun onBackPressedOnTaskRoot(id: Int) = cb {
                log("cb onBackPressedOnTaskRoot $id -> collapse")
                setExpanded(false)
            }

            // Terminal: the server dropped this session (release command, another client took
            // over, service destroyed). Stop driving it; onResume creates a new one.
            override fun onSessionReleased() = cb {
                log("cb onSessionReleased")
                session = null
                sessionLive = false
                taskId = -1
                autoStarted = false
                lastRefill = 0L
            }
        }

    private val commandReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                intent.getStringExtra("cmd")?.let { command(it) }
            }
        }

    /**
     * Touchable region of this window. Without it the window covers the slot and the
     * embedded task never gets touches (the task layers sit below the window, inside the
     * SurfaceView). Collapsed + intercept: the whole window is ours (tap = expand).
     * Otherwise the slot is cut out, except the collapse button.
     */
    private val insetsListener =
        ViewTreeObserver.OnComputeInternalInsetsListener { info ->
            val window = Rect(0, 0, root.width, root.height)
            info.setTouchableInsets(ViewTreeObserver.InternalInsetsInfo.TOUCHABLE_INSETS_REGION)
            info.touchableRegion.set(window)
            if ((expanded || !intercept) && picker.visibility != View.VISIBLE) {
                val r = Rect()
                slot.getBoundsInWindow(r)
                info.touchableRegion.op(r, Region.Op.DIFFERENCE)
                if (collapseButton.visibility == View.VISIBLE) {
                    collapseButton.getBoundsInWindow(r)
                    info.touchableRegion.op(r, Region.Op.UNION)
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A task snapshot of the car screen shows the slot as it was when the screen left
        // (e.g. still expanded) and is cross-faded with the real window on return.
        setRecentsScreenshotEnabled(false)
        buildUi()
        command("trusted:on")
        command("nofocus:on")
        // Commands come from `adb shell am broadcast`. The shell holds DUMP, other apps
        // cannot: without it any app could drive this platform-signed client (start or
        // remove tasks, change window flags, release the SystemUI session).
        registerReceiver(
            commandReceiver,
            IntentFilter(ACTION_CMD),
            android.Manifest.permission.DUMP,
            null,
            Context.RECEIVER_EXPORTED,
        )
        val intent = Intent(ACTION_HOST).setPackage("com.android.systemui")
        bound = bindService(intent, connection, Context.BIND_AUTO_CREATE)
        if (!bound) {
            log("bindService failed: no TaskViewLabService in SystemUI")
        }
        log("onCreate")
    }

    override fun onStart() {
        super.onStart()
        log("onStart")
    }

    override fun onResume() {
        super.onResume()
        log("onResume activityType=${resources.configuration.windowConfiguration.activityType}" +
            " autoRaise=$autoRaise")
        resumed = true
        host?.let { if (!sessionLive) createSession(it) }
        if (autoRaise && taskId != -1) remote { it.reorderTask(true) }
        // The slot app's task can be gone while we were away (swiped away in recents,
        // killed): put the app back. If it runs outside, the server adopts its task.
        if (autoStarted) refillSlot("slot empty on resume")
    }

    override fun onPause() {
        super.onPause()
        resumed = false
        // Leaving the screen mid-transition: finish it now, without animation.
        if (animating) setExpandedNow(pendingExpanded ?: animTarget)
        log("onPause")
    }

    override fun onStop() {
        super.onStop()
        log("onStop")
    }

    override fun onDestroy() {
        log("onDestroy finishing=$isFinishing")
        unregisterReceiver(commandReceiver)
        root.viewTreeObserver.removeOnComputeInternalInsetsListener(insetsListener)
        if (isFinishing) remote { it.release() }
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.getBooleanExtra(EXTRA_EXPAND, false)) {
            // SystemUI brought us up because the embedded app was launched from outside.
            log("onNewIntent from SystemUI -> expanded")
            if (resumed) setExpanded(true) else setExpandedNow(true)
            return
        }
        // Home in car mode arrives here in the real design; here: launcher icon tap.
        log("onNewIntent $intent -> collapse")
        if (resumed) setExpanded(false) else setExpandedNow(false)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        log("onConfigurationChanged orient=${newConfig.orientation} " +
            "${newConfig.screenWidthDp}x${newConfig.screenHeightDp}dp")
        // The root is relaid out with the new window size later; see the listener in buildUi().
    }

    @Deprecated("Back on the host itself")
    override fun onBackPressed() {
        if (expanded) setExpanded(false) else super.onBackPressed()
    }

    // ---- UI ----

    private fun buildUi() {
        root = FrameLayout(this).apply { setBackgroundColor(BACKGROUND) }

        surfaceView = SurfaceView(this)
        surfaceView.holder.addCallback(
            object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    surfaceReady = true
                    lastBounds = slotBounds()
                    log("surfaceCreated $lastBounds")
                    remote { it.notifySurfaceCreated(surfaceView.surfaceControl, lastBounds) }
                }

                override fun surfaceChanged(holder: SurfaceHolder, f: Int, w: Int, h: Int) {
                    reportBounds("surfaceChanged ${w}x$h")
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    surfaceReady = false
                    log("surfaceDestroyed")
                    remote { it.notifySurfaceDestroyed() }
                }
            }
        )
        catcher = View(this).apply { setOnTouchListener(::onSlotTouch) }
        collapseButton =
            Button(this).apply {
                text = "Collapse"
                visibility = View.GONE
                setOnClickListener { setExpanded(false) }
            }
        slot =
            FrameLayout(this).apply {
                addView(surfaceView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(catcher, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(
                    collapseButton,
                    FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.END),
                )
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reportBounds("layout") }
            }

        interceptButton = button("Intercept: on") { command("intercept:" + if (intercept) "off" else "on") }
        val buttons =
            listOf(
                button("Apps…") { showPicker() },
                button("Expand") { command("expand") },
                interceptButton,
                button("Remove") { command("remove") },
                button("Rotate") {
                    command(if (resources.configuration.orientation ==
                            Configuration.ORIENTATION_LANDSCAPE) "orient:port" else "orient:land")
                },
                button("Dump") { command("dump") },
            )
        val grid =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                buttons.chunked(2).forEach { pair ->
                    addView(
                        LinearLayout(context).apply {
                            pair.forEach { addView(it, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f)) }
                        }
                    )
                }
            }
        logView =
            TextView(this).apply {
                textSize = 10f
                setTextColor(Color.rgb(220, 220, 220))
                typeface = android.graphics.Typeface.MONOSPACE
            }
        panel =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                // Opaque: it slides over the expanded slot during the animation.
                setBackgroundColor(Color.rgb(32, 33, 36))
                addView(grid)
                addView(ScrollView(context).apply { addView(logView) },
                    LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            }
        root.addView(slot)
        root.addView(panel)
        picker = buildPicker()
        root.addView(picker, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.viewTreeObserver.addOnComputeInternalInsetsListener(insetsListener)
        // Recompute the 2/3 split whenever the window size changes (rotation).
        root.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) root.post { applyLayout() }
        }
        setContentView(root)
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        root.post { applyLayout() }
    }

    private fun button(label: String, onClick: () -> Unit) =
        Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setOnClickListener { onClick() }
        }

    /**
     * 2/3 + 1/3 split along the long side; expanded = slot fills the content area. The
     * panel keeps its collapsed geometry and is only shown/hidden, so it can slide over the
     * expanded slot during the expand/collapse animation.
     */
    private fun applyLayout() {
        val land = isLandscape()
        val m = 8.dp
        val slotLp = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        val panelLp = FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT)
        val w = contentWidth()
        val h = contentHeight()
        if (land) {
            panelLp.width = (w - m) / 3
            panelLp.gravity = Gravity.END
        } else {
            panelLp.height = (h - m) / 3
            panelLp.gravity = Gravity.BOTTOM
        }
        if (!expanded) {
            if (land) {
                slotLp.width = (w - m) * 2 / 3
                slotLp.gravity = Gravity.START
            } else {
                slotLp.height = (h - m) * 2 / 3
                slotLp.gravity = Gravity.TOP
            }
        }
        panel.visibility = if (panelShown) View.VISIBLE else View.GONE
        collapseButton.visibility = if (expanded && !animating) View.VISIBLE else View.GONE
        catcher.visibility = if (!expanded && intercept && !animating) View.VISIBLE else View.GONE
        slot.layoutParams = slotLp
        panel.layoutParams = panelLp
        root.requestLayout()
    }

    private fun isLandscape() =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun contentWidth() = root.width - root.paddingLeft - root.paddingRight

    private fun contentHeight() = root.height - root.paddingTop - root.paddingBottom

    /** How far the panel travels to leave the screen (its size plus the gap). */
    private fun panelTravel(): Float {
        val m = 8.dp
        return if (isLandscape()) ((contentWidth() - m) / 3 + m).toFloat()
        else ((contentHeight() - m) / 3 + m).toFloat()
    }

    private fun setPanelOffset(v: Float) {
        if (isLandscape()) panel.translationX = v else panel.translationY = v
    }

    /**
     * Expand: the veil goes up first (SystemUI, synchronous), then the slot takes the whole
     * content area at once (one task resize) while the panel slides away over it, revealing
     * the veil. Collapse: the panel slides back in over the still expanded slot, and only
     * then the slot shrinks, so the task is resized under the panel.
     */
    private fun setExpanded(value: Boolean) {
        if (animating) {
            pendingExpanded = value
            return
        }
        if (expanded == value) return
        log(if (value) "EXPAND" else "COLLAPSE")
        animating = true
        animTarget = value
        val token = ++animToken
        if (animMode == "fade") {
            fadeThrough(value, token)
            return
        }
        val travel = panelTravel()
        panel.animate().cancel()
        panel.alpha = 1f
        val animator = panel.animate().setStartDelay(0).setDuration(PANEL_ANIM_MS)
        if (value) {
            if (veilEnabled && taskId != -1 && surfaceReady) {
                val loc = IntArray(2)
                root.getLocationOnScreen(loc)
                val target = Rect(
                    loc[0] + root.paddingLeft, loc[1] + root.paddingTop,
                    loc[0] + root.width - root.paddingRight,
                    loc[1] + root.height - root.paddingBottom,
                )
                val t0 = SystemClock.uptimeMillis()
                remote { it.prepareResize(target) }
                log("veil prepared in ${SystemClock.uptimeMillis() - t0}ms")
            }
            expanded = true
            panelShown = true
            applyLayout()
            animator.setInterpolator(DecelerateInterpolator(1.5f))
            if (isLandscape()) animator.translationX(travel) else animator.translationY(travel)
            animator.withEndAction {
                if (token != animToken) return@withEndAction
                panelShown = false
                setPanelOffset(0f)
                finishAnimation()
            }
        } else {
            panelShown = true
            setPanelOffset(travel)
            applyLayout()
            animator.setInterpolator(DecelerateInterpolator(1.5f))
            if (isLandscape()) animator.translationX(0f) else animator.translationY(0f)
            animator.withEndAction {
                if (token != animToken) return@withEndAction
                expanded = false
                finishAnimation()
            }
        }
    }

    /** Screen bounds of the slot in the given state (same geometry as applyLayout). */
    private fun slotBoundsFor(expandedState: Boolean): Rect {
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val l = loc[0] + root.paddingLeft
        val t = loc[1] + root.paddingTop
        val w = contentWidth()
        val h = contentHeight()
        val m = 8.dp
        return when {
            expandedState -> Rect(l, t, l + w, t + h)
            isLandscape() -> Rect(l, t, l + (w - m) * 2 / 3, t + h)
            else -> Rect(l, t, l + w, t + (h - m) * 2 / 3)
        }
    }

    /**
     * Fade-through (like the shade's expand): the map and the car screen's own elements fade
     * into the background color, the task is resized while nothing of it is visible, then
     * the map at its new size and the elements of the new state fade back in. Only real
     * frames are ever shown; the app's relaunch happens in the dark.
     */
    private fun fadeThrough(toExpanded: Boolean, token: Int) {
        if (taskId != -1 && surfaceReady) {
            runCatching {
                remote { it.fadeForResize(slotBoundsFor(toExpanded), BACKGROUND, FADE_IN_MS.toInt()) }
            }
        }
        val outgoing = if (toExpanded) panel else collapseButton
        val incoming = if (toExpanded) collapseButton else panel
        outgoing.animate().cancel()
        outgoing.animate()
            .alpha(0f)
            .setStartDelay(0)
            .setDuration(FADE_IN_MS)
            .setInterpolator(AccelerateInterpolator())
            .start()
        // The state machine runs on its own timer, not on view animator end actions: a later
        // animate() on the same view cancels the running animation and its end action.
        root.postDelayed({
            if (token != animToken) return@postDelayed
            expanded = toExpanded
            panelShown = !toExpanded
            outgoing.animate().cancel()
            outgoing.alpha = 1f
            // The incoming elements appear together with the map (SystemUI fades it in).
            incoming.animate().cancel()
            incoming.alpha = 0f
            incoming.animate()
                .alpha(1f)
                .setStartDelay(FADE_INCOMING_DELAY_MS)
                .setDuration(FADE_OUT_MS)
                .setInterpolator(DecelerateInterpolator())
                .start()
            // Last: this may start the next (pending) transition.
            finishAnimation()
        }, FADE_IN_MS)
    }

    /**
     * State change while the car screen is not on screen: no animation, the layout is final
     * before the first frame. SystemUI sees the slot come back with a new size and covers the
     * task until it is resized (TaskViewLabService.coverUntilResized).
     */
    private fun setExpandedNow(value: Boolean) {
        // Abandon any running transition: its delayed steps see a new token and do nothing.
        animToken++
        panel.animate().cancel()
        collapseButton.animate().cancel()
        panel.alpha = 1f
        collapseButton.alpha = 1f
        setPanelOffset(0f)
        animating = false
        pendingExpanded = null
        if (expanded != value) {
            log((if (value) "EXPAND" else "COLLAPSE") + " (no animation)")
        }
        // Settle everything, also when a slide had already set `expanded` but not the panel.
        expanded = value
        panelShown = !value
        applyLayout()
    }

    /**
     * Calls the server. SystemUI can die at any moment, and a call can reach the dead
     * binder before onServiceDisconnected arrives (DeadObjectException from a layout
     * change): log it instead of crashing; the reconnect restores the session.
     */
    private fun <T> remote(block: (ITaskViewLabSession) -> T): T? {
        val h = session ?: return null
        return try {
            block(h)
        } catch (e: android.os.RemoteException) {
            log("SystemUI call failed: $e")
            null
        }
    }

    private fun createSession(h: ITaskViewLabHost) {
        runCatching {
            val created =
                h.create(Callbacks(++clientGen), ComponentName(this, LabActivity::class.java))
            session = created
            sessionLive = created != null
            if (created == null) {
                // SystemUI's main thread was busy (create timed out and was cancelled):
                // try again shortly while still bound.
                log("create: no session, retrying")
                root.postDelayed({ host?.let { if (!sessionLive) createSession(it) } },
                    CREATE_RETRY_MS)
            }
            if (created != null && surfaceReady) {
                created.notifySurfaceCreated(surfaceView.surfaceControl, slotBounds())
            }
        }.onFailure { log("create failed: $it") }
    }

    private fun finishAnimation() {
        animating = false
        applyLayout()
        pendingExpanded?.let {
            pendingExpanded = null
            setExpanded(it)
        }
    }

    // Collapsed slot: tap = expand, drag along the sheet axis = "apps sheet" (logged only).
    private var downX = 0f
    private var downY = 0f
    private var dragging = false

    private fun onSlotTouch(v: View, e: MotionEvent): Boolean {
        val slop = ViewConfiguration.get(this).scaledTouchSlop
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX; downY = e.rawY; dragging = false
            }
            MotionEvent.ACTION_MOVE -> {
                val land = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                val along = if (land) downY - e.rawY else downX - e.rawX
                val across = if (land) e.rawX - downX else e.rawY - downY
                if (!dragging && along > slop && along > abs(across)) {
                    dragging = true
                    log("slot: sheet drag started")
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) log("slot: sheet drag ended") else {
                    log("slot: tap -> expand")
                    setExpanded(true)
                }
            }
        }
        return true
    }

    private fun slotBounds(): Rect {
        val loc = IntArray(2)
        surfaceView.getLocationOnScreen(loc)
        return Rect(loc[0], loc[1], loc[0] + surfaceView.width, loc[1] + surfaceView.height)
    }

    private fun reportBounds(reason: String) {
        if (!surfaceReady) return
        val b = slotBounds()
        if (b == lastBounds || b.isEmpty) return
        lastBounds = b
        log("bounds ($reason) $b")
        remote { it.setWindowBounds(b) }
    }

    // ---- commands ----

    private fun command(cmd: String) {
        log("cmd $cmd")
        val arg = cmd.substringAfter(':', "")
        when (cmd.substringBefore(':')) {
            "start" -> start(arg)
            "expand" -> setExpanded(true)
            "collapse" -> setExpanded(false)
            "toggle" -> setExpanded(!expanded)
            "intercept" -> {
                intercept = arg != "off"
                interceptButton.text = "Intercept: " + if (intercept) "on" else "off"
                applyLayout()
            }
            "visible" -> remote { it.setTaskVisibility(arg != "off") }
            "reorder" -> remote { it.reorderTask(arg != "off") }
            "autoraise" -> autoRaise = arg != "off"
            "veil" -> veilEnabled = arg != "off"
            "anim" -> animMode = if (arg == "slide") "slide" else "fade"
            // A non-focusable host window is not raised over the TaskView task on tap.
            "nofocus" ->
                if (arg != "off") {
                    window.addFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                } else {
                    window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
                }
            // Trusted overlay: the embedded task below this window gets touches (CarLauncher).
            "trusted" ->
                if (arg != "off") {
                    window.addPrivateFlags(
                        android.view.WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY)
                } else {
                    window.attributes = window.attributes.apply {
                        privateFlags = privateFlags and
                            android.view.WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY.inv()
                    }
                }
            "remove" -> remote { it.removeTask() }
            // Forget the session right away: the server's onSessionReleased comes later and
            // a resume in between must already create a new session.
            "release" -> {
                val s = session
                clientGen++
                session = null
                sessionLive = false
                taskId = -1
                autoStarted = false
                lastRefill = 0L
                if (s != null) {
                    try {
                        s.release()
                    } catch (e: android.os.RemoteException) {
                        log("release failed: $e")
                    }
                }
            }
            // Test: drop the binding without releasing the session, as when the activity is
            // destroyed while the process lives on (the service's onDestroy must release it).
            "refill" -> {
                refillEnabled = arg != "off"
                log("refill $refillEnabled")
            }
            "unbind" -> if (bound) {
                clientGen++
                unbindService(connection)
                bound = false
                host = null
                session = null
                sessionLive = false
                taskId = -1
                // The session's onSessionReleased is dropped (old generation): reset what
                // it would have, so the next session fills the slot again.
                autoStarted = false
                lastRefill = 0L
                log("unbound")
            }
            "bind" -> if (!bound) {
                bound = bindService(
                    Intent(ACTION_HOST).setPackage("com.android.systemui"),
                    connection,
                    Context.BIND_AUTO_CREATE,
                )
                log("bind: $bound")
            }
            "dump" -> log(remote { it.dump() } ?: "no session")
            "orient" -> requestedOrientation = when (arg) {
                "land" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                "rland" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                "port" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            "radius" -> surfaceView.setCornerRadius(arg.toFloatOrNull() ?: 0f)
            else -> log("unknown command")
        }
    }

    /** start:<pkg>[/<activity>][:multi] - multi adds FLAG_ACTIVITY_MULTIPLE_TASK. */
    private fun start(arg: String) {
        if (session == null) return log("no session")
        val multi = arg.endsWith(":multi")
        val target = arg.removeSuffix(":multi").ifEmpty { lastStart }
        lastStart = target
        val pkg = target.substringBefore('/')
        getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString(PREF_APP, pkg).apply()
        val intent =
            if ('/' in target) {
                Intent(Intent.ACTION_MAIN).setComponent(ComponentName.unflattenFromString(target))
            } else {
                packageManager.getLaunchIntentForPackage(target)
                    ?: return log("no launch intent for $target")
            }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (multi) intent.addFlags(Intent.FLAG_ACTIVITY_MULTIPLE_TASK)
        val pi =
            PendingIntent.getActivity(
                this, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
        remote { it.startActivity(pi, slotBounds(), intent.component?.packageName ?: target) }
    }

    // ---- app picker ----

    private var lastRefill = 0L

    // Test hook (`refill:off`): no automatic start into an empty slot.
    private var refillEnabled = true

    private fun refillSlot(why: String) {
        if (!refillEnabled) return
        val saved = savedApp() ?: return
        if (taskId != -1 || host == null || !sessionLive) return
        // onTaskCreated of the previous start may still be on its way.
        val now = SystemClock.uptimeMillis()
        if (now - lastRefill < REFILL_DEDUP_MS) return
        lastRefill = now
        log("$why: $saved")
        command("start:$saved")
    }

    private fun savedApp(): String? =
        getSharedPreferences(PREFS, MODE_PRIVATE).getString(PREF_APP, null)

    /**
     * List of launchable apps drawn inside this window, not a dialog: a dialog is its own
     * focusable window, and touching it would raise this task over the map (4.2).
     */
    private fun buildPicker(): View {
        val list = ListView(this)
        val box =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.rgb(24, 25, 28))
                visibility = View.GONE
                isClickable = true // swallow touches meant for the views below
                addView(
                    LinearLayout(context).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(16.dp, 8.dp, 8.dp, 8.dp)
                        addView(
                            TextView(context).apply {
                                text = "Run in the slot"
                                textSize = 18f
                                setTextColor(Color.WHITE)
                            },
                            LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                        )
                        addView(button("Cancel") { hidePicker() })
                    }
                )
                addView(list, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            }
        box.tag = list
        return box
    }

    private class AppEntry(val label: String, val pkg: String, val info: ResolveInfo)

    private fun showPicker() {
        val pm = packageManager
        val apps =
            pm.queryIntentActivities(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
                .filter { it.activityInfo.packageName != packageName }
                .map { AppEntry(it.loadLabel(pm).toString(), it.activityInfo.packageName, it) }
                .distinctBy { it.pkg }
                .sortedBy { it.label.lowercase() }
        val current = savedApp()
        val list = picker.tag as ListView
        list.adapter =
            object : BaseAdapter() {
                override fun getCount() = apps.size
                override fun getItem(position: Int) = apps[position]
                override fun getItemId(position: Int) = position.toLong()
                override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
                    val row = (convertView as? LinearLayout) ?: LinearLayout(this@LabActivity).apply {
                        gravity = Gravity.CENTER_VERTICAL
                        setPadding(16.dp, 10.dp, 16.dp, 10.dp)
                        addView(ImageView(context), LinearLayout.LayoutParams(40.dp, 40.dp))
                        addView(
                            TextView(context).apply {
                                textSize = 16f
                                setPadding(16.dp, 0, 0, 0)
                            }
                        )
                    }
                    val app = apps[position]
                    (row.getChildAt(0) as ImageView).setImageDrawable(app.info.loadIcon(pm))
                    (row.getChildAt(1) as TextView).apply {
                        text = if (app.pkg == current) "${app.label}  ✓" else app.label
                        setTextColor(Color.rgb(230, 230, 230))
                    }
                    return row
                }
            }
        list.setOnItemClickListener { _, _, position, _ ->
            hidePicker()
            command("start:${apps[position].pkg}")
        }
        picker.visibility = View.VISIBLE
        root.requestLayout()
    }

    private fun hidePicker() {
        picker.visibility = View.GONE
        root.requestLayout()
    }

    // ---- helpers ----

    private fun ui(block: () -> Unit) = runOnUiThread(block)

    private fun log(msg: String) {
        Log.i(TAG, "[${SystemClock.uptimeMillis()}] $msg")
        if (!::logView.isInitialized) return
        val lines = (msg + "\n" + logView.text).lineSequence().take(200).joinToString("\n")
        logView.text = lines
    }

    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()

    private fun View.getBoundsInWindow(out: Rect) {
        val loc = IntArray(2)
        getLocationInWindow(loc)
        out.set(loc[0], loc[1], loc[0] + width, loc[1] + height)
    }

    companion object {
        private const val TAG = "TaskViewLab"
        const val ACTION_CMD = "org.isoline.taskviewlab.CMD"
        const val PANEL_ANIM_MS = 250L
        const val EXTRA_EXPAND = "org.isoline.taskviewlab.EXPAND"
        const val PREFS = "lab"
        const val PREF_APP = "app"
        // A start is not repeated while its onTaskCreated may still be on its way.
        const val REFILL_DEDUP_MS = 5000L
        const val CREATE_RETRY_MS = 500L
        const val FADE_IN_MS = 150L
        const val FADE_OUT_MS = 250L
        // Roughly when SystemUI starts revealing the resized map.
        const val FADE_INCOMING_DELAY_MS = 120L
        val BACKGROUND = Color.rgb(32, 33, 36)
        const val ACTION_HOST = "org.isoline.taskviewlab.HOST"
    }
}
