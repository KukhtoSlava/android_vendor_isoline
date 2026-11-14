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
import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.AnimatorSet
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Rect
import android.graphics.Region
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.view.animation.PathInterpolator
import android.widget.FrameLayout
import androidx.compose.runtime.mutableFloatStateOf
import org.isoline.carmode.apps.AppCatalog
import org.isoline.carmode.apps.AppEntry
import org.isoline.carmode.apps.AppsSheet
import org.isoline.carmode.apps.SheetBackCatcher
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.ComposeView
import org.isoline.carmode.media.ComposeHost
import org.isoline.carmode.media.MediaCard
import org.isoline.carmode.media.MediaRepository
import kotlin.math.abs
import kotlin.math.hypot

/**
 * The car screen: a map slot (2/3 of the screen, all of it when expanded) and a side panel
 * with the media card (step 18).
 *
 * The slot is a SurfaceView; SystemUI's CarMapService embeds the navigator's task under
 * it. Everything here follows the TaskView lab results, vendor/isoline/docs/
 * car-mode-taskview.md: window flags (4.2, 4.3), raising the map on resume (4.8), the
 * fade-through resize (4.23), no snapshot or preview (4.25), refilling an empty slot
 * (4.26), and the client-side items of section 5.7 (session generations, transition
 * tokens, calls that survive SystemUI's death).
 *
 * userdebug/eng builds accept adb commands (used by test/suite.sh); the sender needs DUMP:
 *   am broadcast -a org.isoline.carmode.CMD -p org.isoline.carmode --es cmd <cmd>
 *   start:<package>[:multi]  expand  collapse  toggle  remove  release
 *   dump[:<nonce>]  orient:land|rland|port|free  refill:on|off  unbind  bind
 *   apps[:close]
 */
class CarHomeActivity : Activity() {

    private lateinit var root: FrameLayout
    private lateinit var slot: FrameLayout
    private lateinit var surfaceView: SurfaceView
    private lateinit var catcher: View
    private lateinit var panel: FrameLayout
    // Entering the car screen (step 20): a dark curtain over everything that lifts like the
    // shade, so the screen comes out of the dark instead of popping in.
    private lateinit var curtain: View
    // Media card (step 18): the session it shows, and the card's lifecycle.
    private val media by lazy { MediaRepository(this) }
    private val composeHost = ComposeHost()
    // All-apps screen (step 19, full screen since step 20): 0 closed .. 1 open, opened by
    // the recents carousel's tile; the catalog behind it.
    private val catalog by lazy { AppCatalog(this) }
    private val sheetProgress = mutableFloatStateOf(0f)
    private var sheetAnimator: ValueAnimator? = null
    private val sheetOpen: Boolean
        get() = sheetProgress.floatValue > 0f
    // Back while the sheet is up (see SheetBackCatcher).
    private val sheetBack by lazy {
        SheetBackCatcher(this, onBack = { closeSheet() }, onDismiss = { closeSheetNow() })
    }
    // Locale and density the catalog was loaded for (labels, order, icon size).
    private var catalogConfig: Pair<android.os.LocaleList, Int>? = null

    private var host: ICarMapService? = null
    // The current session's binder (from ICarMapService.create); all calls go through it.
    private var session: ICarMapSession? = null
    // A session exists on the server for this client (created, not released).
    private var sessionLive = false
    private var bound = false
    private var surfaceReady = false
    private var resumed = false
    // The map slot's task, this instance's own; published in CarSlot for the recents
    // carousel.
    private var slotTaskId = -1
        set(value) {
            field = value
            if (value == -1) slotTaskPackage = null
            CarSlot.update(this, value)
        }
    // Package of the slot's task (from onTaskCreated).
    private var slotTaskPackage: String? = null
    private var lastBounds = Rect()

    private var expanded = false
    private var panelShown = true
    private var animating = false
    private var pendingExpanded: Boolean? = null
    // Transition token: every delayed step of a state animation checks it, so a step of an
    // abandoned transition (setExpandedNow, onPause) cannot overwrite the newer state.
    private var animToken = 0
    private var animTarget = false

    // The navigator goes into the slot by itself once per activity, then again whenever the
    // slot is found empty on resume.
    private var autoStarted = false
    private var lastRefill = 0L
    // Test hook (`refill:off`): no automatic start into an empty slot.
    private var refillEnabled = true
    // Last target of a start (`start` without an argument repeats it).
    private var lastStart: String? = null
    // Test hook (`orient:<o>`): an orientation set by a command wins over the settings until
    // `orient:free`.
    private var orientOverride = false

    private val connection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                log("connected to $name")
                val h = ICarMapService.Stub.asInterface(binder)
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
                // onInitialized starts the navigator again.
                slotTaskId = -1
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
    private inner class Callbacks(private val gen: Int) : ICarMapClient.Stub() {
        private fun cb(block: () -> Unit) = runOnUiThread { if (gen == clientGen) block() }

        override fun onInitialized() = cb {
            log("cb onInitialized")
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
            slotTaskId = id
            slotTaskPackage = name.packageName
            slotRetries = 0
            // Another navigator chosen while this one was still launching (its package was
            // not known yet, so the change could not be acted on): replace it now.
            if (resumed) switchNavigator()
            log("cb onTaskCreated $id ${name.flattenToShortString()}")
        }

        override fun onTaskVisibilityChanged(id: Int, visible: Boolean) = cb {
            log("cb onTaskVisibilityChanged $id $visible")
        }

        override fun onTaskInfoChanged(id: Int, bounds: Rect, mode: Int, summary: String) = cb {
            val match = if (bounds == lastBounds) "==slot" else "!=slot $lastBounds"
            log("cb onTaskInfoChanged $summary [$match]")
        }

        override fun onTaskRemovalStarted(id: Int) = cb {
            log("cb onTaskRemovalStarted $id")
            if (id == slotTaskId) slotTaskId = -1
        }

        // Back goes to the navigator (the car screen's window is not focusable, 4.2); on its
        // root it comes here: it closes the sheet if one is up (the collapsed map cannot be
        // used, so the navigator is at its root then), else collapses the map (plan, S3).
        override fun onBackPressedOnTaskRoot(id: Int) = cb {
            if (sheetOpen) {
                log("cb onBackPressedOnTaskRoot $id -> close the sheet")
                closeSheet()
            } else {
                log("cb onBackPressedOnTaskRoot $id -> collapse")
                setExpanded(false)
            }
        }

        // Terminal: the server dropped this session (release, another client took over,
        // service destroyed). Stop driving it; onResume creates a new one.
        override fun onSessionReleased() = cb {
            log("cb onSessionReleased")
            session = null
            sessionLive = false
            slotTaskId = -1
            autoStarted = false
            lastRefill = 0L
        }
    }

    // userdebug and eng builds (ro.debuggable can be 0 on this userdebug build, so the build
    // type decides, not Build.IS_DEBUGGABLE).
    private val debugCommands = Build.TYPE != "user"

    private val commandReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                intent.getStringExtra("cmd")?.let { command(it) }
            }
        }

    /**
     * Touchable region of this window. The SurfaceView's area of the window would take every
     * touch, and the embedded task (its layers sit inside the SurfaceView, below this
     * window) would get none. Collapsed: the whole window is ours (the map only shows; tap =
     * expand). Expanded: the slot is cut out (Back on the navigator's root and Home
     * collapse it).
     */
    private val insetsListener =
        ViewTreeObserver.OnComputeInternalInsetsListener { info ->
            info.setTouchableInsets(ViewTreeObserver.InternalInsetsInfo.TOUCHABLE_INSETS_REGION)
            info.touchableRegion.set(Rect(0, 0, root.width, root.height))
            // While the curtain covers the screen it takes every touch, the slot's too: the
            // map under it must not get taps the user cannot see where they land.
            if (expanded && curtain.visibility != View.VISIBLE) {
                val r = Rect()
                slot.getBoundsInWindow(r)
                info.touchableRegion.op(r, Region.Op.DIFFERENCE)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // This instance owns the slot record from now on (see CarSlot).
        CarSlot.claim(this)
        // A task snapshot of the car screen shows the slot as it was when the screen left
        // (e.g. still expanded) and is cross-faded with the real window on return (4.25).
        setRecentsScreenshotEnabled(false)
        // Not focusable: a tap on this window would otherwise raise its task over the
        // embedded one (4.2). Trusted overlay: without it InputDispatcher drops touches to
        // the embedded task as occluded by an untrusted window (4.3).
        window.addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE)
        window.addPrivateFlags(WindowManager.LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY)
        // No status bar on the car screen (the user's choice, 2026-11-13): the map and the
        // panel take its strip, the camera cutout included; it comes back with a swipe from
        // the top and hides again by itself.
        window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }
        buildUi()
        // Compose looks the owners up from the window's root (the decor view).
        composeHost.attach(window.decorView)
        media.start()
        catalog.start()
        catalogConfig = resources.configuration.let { it.locales to it.densityDpi }
        // After setContentView: the insets controller needs the decor view.
        hideStatusBar()
        if (debugCommands) {
            // Commands come from `adb shell am broadcast`; the shell holds DUMP, other apps
            // cannot, so they cannot drive this platform-signed app.
            registerReceiver(
                commandReceiver,
                IntentFilter(ACTION_CMD),
                android.Manifest.permission.DUMP,
                null,
                Context.RECEIVER_EXPORTED,
            )
        }
        bindHost()
        // A navigator chosen in the settings while the car screen is on screen (from its
        // apps list, a split, a dialog) goes into the slot right away; otherwise on resume.
        // A start of ours chooses its navigator too (lastStart): not a change to act on.
        navigatorListener = NavAppResolver.listen(this) {
            if (resumed && NavAppResolver.current(this) != lastStart) switchNavigator()
        }
        // The carousel's "all apps" tile, if this instance was created for it (otherwise
        // it arrives in onNewIntent): open once on screen.
        if (intent?.getBooleanExtra(EXTRA_OPEN_APPS, false) == true) openSheetOnResume = true
        log("onCreate")
    }

    override fun onStart() {
        super.onStart()
        // Coming on screen (car mode entered, Home from another app): the curtain covers it
        // from the first frame and lifts once it is resumed. Not after a translucent screen
        // on top (the recents carousel): the car screen stayed visible, onStart not called.
        curtainAnimator?.cancel()
        curtain.translationY = 0f
        curtain.alpha = 1f
        showCurtain(true)
        curtainPending = true
    }

    override fun onResume() {
        super.onResume()
        log("onResume")
        if (curtainPending) {
            curtainPending = false
            liftCurtain()
        }
        resumed = true
        composeHost.resume()
        // Shown again by the system meanwhile (shade, another app on top): hide it.
        hideStatusBar()
        if (openSheetOnResume) {
            openSheetOnResume = false
            openSheet()
        }
        // The user in front may have changed, or car mode been entered by someone else
        // (a car dock): buttons in the navigation bar while car mode is on.
        CarModeController.reconcile(this)
        // The setting may have changed while the car screen was away.
        if (!orientOverride) requestedOrientation = CarModeController.screenOrientation(this)
        host?.let { if (!sessionLive) createSession(it) }
        // The car screen's task comes back above the map's task: raise the map (4.8).
        if (slotTaskId != -1) remote { it.reorderTask(true) }
        // The navigator's task can be gone while we were away (swiped away in recents,
        // killed): put it back. If it runs outside, the server adopts its task.
        if (autoStarted) refillSlot("slot empty on resume")
        // Another navigator was chosen in the settings meanwhile: the car screen is not
        // recreated on entering car mode any more (step 21), so the slot would keep the old
        // one. Replace it (SystemUI removes the old task and starts the new one).
        if (autoStarted) switchNavigator()
    }

    override fun onPause() {
        super.onPause()
        composeHost.pause()
        // The sheet is transient: another app on top ends it, and with it its key-focus
        // window (SheetBackCatcher), which would otherwise take Back from that app. Not
        // resumed first: nothing (a late drag event) can open it again (see setSheet).
        resumed = false
        closeSheetNow()
        // Leaving the screen mid-transition: finish it now, without animation.
        if (animating) setExpandedNow(pendingExpanded ?: animTarget)
        log("onPause")
    }

    override fun onStop() {
        super.onStop()
        curtainPending = false
        curtainAnimator?.cancel()
        showCurtain(false)
    }

    override fun onDestroy() {
        log("onDestroy finishing=$isFinishing")
        media.stop()
        catalog.destroy()
        sheetAnimator?.cancel()
        curtainAnimator?.cancel()
        sheetBack.hide()
        composeHost.destroy()
        // Callbacks still on their way belong to a dead instance: dropped (see Callbacks).
        clientGen++
        CarSlot.clear(this)
        navigatorListener?.let { NavAppResolver.unlisten(this, it) }
        if (debugCommands) unregisterReceiver(commandReceiver)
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
            // SystemUI brought us up because the navigator was launched from outside.
            log("onNewIntent from SystemUI -> expanded")
            if (resumed) setExpanded(true) else setExpandedNow(true)
            return
        }
        if (intent.getBooleanExtra(EXTRA_OPEN_APPS, false)) {
            // The carousel's "all apps" tile.
            log("onNewIntent -> apps sheet")
            setExpandedNow(false)
            openSheet()
            return
        }
        // Home in car mode (CAR_DOCK) and the car screen's own start: collapse, no sheet.
        log("onNewIntent -> collapse")
        closeSheetNow()
        if (resumed) setExpanded(false) else setExpandedNow(false)
    }

    // The activity handles its configuration changes itself (manifest): the catalog's
    // labels, order and icon size follow a new locale or density.
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        val now = newConfig.locales to newConfig.densityDpi
        if (catalogConfig != null && now != catalogConfig) {
            catalogConfig = now
            catalog.refresh()
        }
    }

    @Deprecated("Back on the car screen itself")
    override fun onBackPressed() {
        if (sheetOpen) {
            closeSheet()
            return
        }
        if (expanded) setExpanded(false)
        // Collapsed: Back on the car screen does nothing; car mode is left from its tile.
    }

    private fun bindHost() {
        val intent = Intent(ACTION_CAR_MAP).setPackage(SYSTEMUI_PACKAGE)
        bound = bindService(intent, connection, Context.BIND_AUTO_CREATE)
        if (!bound) log("bindService failed: no CarMapService in SystemUI")
    }

    // ---- UI ----

    private fun buildUi() {
        // While the curtain is up (entering, collapsing) the whole screen takes no touches:
        // intercepted here, not by the curtain view, which moves away while it lifts and
        // would let the revealed band through (step 21).
        root = object : FrameLayout(this) {
            private fun curtainUp() = ::curtain.isInitialized && curtain.visibility == View.VISIBLE

            override fun onInterceptTouchEvent(ev: MotionEvent) =
                curtainUp() || super.onInterceptTouchEvent(ev)

            @android.annotation.SuppressLint("ClickableViewAccessibility")
            override fun onTouchEvent(event: MotionEvent) =
                curtainUp() || super.onTouchEvent(event)

            // Mouse or stylus hover and scrolling do not reach what the curtain hides either.
            override fun onInterceptHoverEvent(event: MotionEvent) =
                curtainUp() || super.onInterceptHoverEvent(event)

            override fun dispatchGenericMotionEvent(event: MotionEvent) =
                curtainUp() || super.dispatchGenericMotionEvent(event)
        }.apply { setBackgroundColor(getColor(R.color.car_background)) }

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
        slot =
            FrameLayout(this).apply {
                addView(surfaceView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addView(catcher, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
                addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> reportBounds("layout") }
            }
        // The media card (step 18), Compose in a plain FrameLayout.
        val card = ComposeView(this).apply {
            setContent {
                val state by media.state.collectAsState()
                MediaCard(
                    state = state,
                    onPlayPause = media::playPause,
                    onPrevious = { media.skipPrevious() },
                    onNext = { media.skipNext() },
                    onOpen = media::openPlayer,
                    onContinue = media::continueLast,
                )
            }
        }
        panel =
            FrameLayout(this).apply {
                addView(card, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
            }
        root.addView(slot)
        root.addView(panel)
        // The all-apps screen over the map and the media card (step 19).
        root.addView(
            ComposeView(this).apply {
                setContent {
                    val apps by catalog.apps.collectAsState()
                    AppsSheet(
                        progress = sheetProgress.floatValue,
                        apps = apps,
                        onLaunch = ::launchFromSheet,
                    )
                }
            },
            FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT),
        )
        // Last: over everything. While visible the root swallows touches (nothing under it
        // can be seen), and the window keeps the slot's area while it is up (insetsListener).
        curtain = View(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        root.addView(curtain, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.viewTreeObserver.addOnComputeInternalInsetsListener(insetsListener)
        // Recompute the split whenever the content area changes: rotation, and system bar
        // insets alone (car mode switches the navigation bar to buttons: same window, other
        // padding — the split must not keep the old width and run under the panel).
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val size = contentWidth() to contentHeight()
            if (size != laidOutFor) {
                laidOutFor = size
                root.post { applyLayout() }
            }
        }
        setContentView(root)
        // Only the navigation bar is kept clear: the status bar is hidden (a transient one,
        // pulled down with a swipe, may cover the top for a moment).
        root.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(WindowInsets.Type.navigationBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        root.post { applyLayout() }
    }

    /** 2/3 + 1/3 split along the long side; expanded = the slot fills the content area. */
    // Content size the split was last computed for.
    private var laidOutFor: Pair<Int, Int>? = null

    private fun hideStatusBar() {
        window.insetsController?.let {
            it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            it.hide(WindowInsets.Type.statusBars())
        }
    }

    private fun applyLayout() {
        val land = isLandscape()
        val m = GAP_DP.dp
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
        catcher.visibility = if (!expanded && !animating) View.VISIBLE else View.GONE
        // The map expanded or on its way: no sheet over it.
        if (expanded || animating) closeSheetNow()
        slot.layoutParams = slotLp
        panel.layoutParams = panelLp
        root.requestLayout()
    }

    private fun isLandscape() =
        resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun contentWidth() = root.width - root.paddingLeft - root.paddingRight

    private fun contentHeight() = root.height - root.paddingTop - root.paddingBottom

    /** Screen bounds of the slot in the given state (same geometry as applyLayout). */
    private fun slotBoundsFor(expandedState: Boolean): Rect {
        val loc = IntArray(2)
        root.getLocationOnScreen(loc)
        val l = loc[0] + root.paddingLeft
        val t = loc[1] + root.paddingTop
        val w = contentWidth()
        val h = contentHeight()
        val m = GAP_DP.dp
        return when {
            expandedState -> Rect(l, t, l + w, t + h)
            isLandscape() -> Rect(l, t, l + (w - m) * 2 / 3, t + h)
            else -> Rect(l, t, l + w, t + (h - m) * 2 / 3)
        }
    }

    private fun setExpanded(value: Boolean) {
        if (animating) {
            pendingExpanded = value
            return
        }
        if (expanded == value) return
        log(if (value) "EXPAND" else "COLLAPSE")
        animating = true
        animTarget = value
        fadeThrough(value, ++animToken)
    }

    /**
     * Fade-through (like the shade's expand, 4.23): the map and the car screen's own
     * elements fade into the background color, the task is resized while nothing of it is
     * visible, then the map at its new size and the elements of the new state fade back in.
     * Only real frames are ever shown; the navigator's relaunch happens in the dark.
     */
    private fun fadeThrough(toExpanded: Boolean, token: Int) {
        if (slotTaskId != -1 && surfaceReady) {
            remote {
                it.fadeForResize(
                    slotBoundsFor(toExpanded),
                    // Collapsing goes through the dark (the curtain below): the map too.
                    if (toExpanded) getColor(R.color.car_background) else Color.BLACK,
                    FADE_IN_MS.toInt(),
                )
            }
        }
        if (toExpanded && !curtainPending) {
            // A collapse's curtain still lifting: the expand is not run under it.
            curtainAnimator?.cancel()
            showCurtain(false)
        }
        if (!toExpanded) {
            // Collapsing (step 21, the user's choice): the whole screen goes dark, the map
            // is resized and the panel laid out unseen, then the curtain lifts as on
            // entering the car screen — no white flash, no blank screen.
            curtainAnimator?.cancel()
            curtain.translationY = 0f
            curtain.alpha = 0f
            showCurtain(true)
            curtainAnimator = ObjectAnimator.ofFloat(curtain, View.ALPHA, 0f, 1f).apply {
                duration = FADE_IN_MS
                interpolator = AccelerateInterpolator()
                start()
            }
        }
        // The panel goes out with the map when expanding and comes back with it when
        // collapsing; the expanded map has no elements of its own.
        if (toExpanded) {
            panel.animate().cancel()
            panel.animate()
                .alpha(0f)
                .setStartDelay(0)
                .setDuration(FADE_IN_MS)
                .setInterpolator(AccelerateInterpolator())
                .start()
        }
        // The state machine runs on its own timer, not on view animator end actions: a later
        // animate() on the same view cancels the running animation and its end action.
        root.postDelayed({
            if (token != animToken) return@postDelayed
            expanded = toExpanded
            panelShown = !toExpanded
            panel.animate().cancel()
            if (toExpanded) {
                panel.alpha = 1f
            } else {
                // Under the curtain: the panel is there when it lifts, with the map resized.
                panel.alpha = 1f
                liftCurtain(COLLAPSE_HOLD_MS)
            }
            // Last: this may start the next (pending) transition.
            finishAnimation()
        }, FADE_IN_MS)
    }

    /**
     * State change while the car screen is not on screen: no animation, the layout is final
     * before the first frame. SystemUI sees the slot come back with a new size and covers the
     * task until it is resized (CarMapService.coverUntilResized).
     */
    private fun setExpandedNow(value: Boolean) {
        // Abandon any running transition: its delayed steps see a new token and do nothing.
        animToken++
        panel.animate().cancel()
        panel.alpha = 1f
        // A collapse's curtain does not stay over the screen (the entering curtain, set in
        // onStart, lifts on resume).
        if (!curtainPending) {
            curtainAnimator?.cancel()
            showCurtain(false)
        }
        animating = false
        pendingExpanded = null
        if (expanded != value) log((if (value) "EXPAND" else "COLLAPSE") + " (no animation)")
        expanded = value
        panelShown = !value
        applyLayout()
    }

    private fun finishAnimation() {
        animating = false
        applyLayout()
        pendingExpanded?.let {
            pendingExpanded = null
            setExpanded(it)
        }
    }

    private var downX = 0f
    private var downY = 0f

    /**
     * The collapsed map only shows (plan, S2/S11): a tap expands it. A drag does nothing
     * (the swipe to the apps sheet is gone since step 20: the carousel's tile opens it).
     */
    private fun onSlotTouch(v: View, e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.rawX
                downY = e.rawY
            }
            MotionEvent.ACTION_UP -> {
                val slop = ViewConfiguration.get(this).scaledTouchSlop
                if (hypot(e.rawX - downX, e.rawY - downY) <= slop) setExpanded(true)
            }
        }
        return true
    }

    // ---- all-apps screen (step 19) ----

    // Every way the sheet moves comes here: off screen it stays closed, so its key-focus
    // window never appears over another app.
    private fun setSheet(value: Float) {
        val wasOpen = sheetOpen
        sheetProgress.floatValue = if (resumed) value.coerceIn(0f, 1f) else 0f
        if (sheetOpen != wasOpen) {
            if (sheetOpen) sheetBack.show() else sheetBack.hide()
        }
    }

    private fun openSheet() {
        if (expanded || animating) return
        if (!resumed) {
            // Only on screen: the sheet's key-focus window must not sit over another app.
            // The carousel's tile arrives (onNewIntent) before onResume: open there.
            openSheetOnResume = true
            return
        }
        log("apps sheet: open")
        animateSheet(1f)
    }

    // An open request that came while the car screen was not on screen (see openSheet).
    private var openSheetOnResume = false

    private fun closeSheet() {
        if (sheetOpen) log("apps sheet: close")
        animateSheet(0f)
    }

    private fun closeSheetNow() {
        openSheetOnResume = false
        sheetAnimator?.cancel()
        setSheet(0f)
    }

    private fun animateSheet(target: Float) {
        sheetAnimator?.cancel()
        // Off screen nothing animates (a late settle after onPause would otherwise reopen
        // the sheet on a quick resume): it is just closed.
        if (!resumed) {
            setSheet(0f)
            return
        }
        val from = sheetProgress.floatValue
        if (from == target) return
        sheetAnimator = ValueAnimator.ofFloat(from, target).apply {
            duration = (SHEET_ANIM_MS * abs(target - from)).toLong().coerceAtLeast(1L)
            interpolator = DecelerateInterpolator()
            addUpdateListener { setSheet(it.animatedValue as Float) }
            start()
        }
    }

    /**
     * A tap in the sheet: the app opens full screen over the car screen and the sheet
     * closes; the navigator in the map slot is not started again — the sheet closes and
     * the map expands (plan, S5).
     */
    private fun launchFromSheet(app: AppEntry) {
        // The navigator in the slot is this user's; the same app in a work profile is
        // another app (badged in the sheet) and starts like any other.
        if (app.component.packageName == NavAppResolver.current(this) &&
            app.user == android.os.Process.myUserHandle()) {
            log("apps sheet: the navigator -> expand")
            closeSheetNow()
            setExpanded(true)
            return
        }
        log("apps sheet: launch ${app.component.flattenToShortString()}")
        closeSheetNow()
        catalog.launch(app)
    }

    // ---- entering (step 20) ----

    private var curtainAnimator: Animator? = null
    // Set in onStart: lift the curtain on the next resume.
    private var curtainPending = false

    /** The curtain slides up off the screen and fades, like the shade being pushed away. */
    /**
     * The curtain up or gone. While it is up, everything under it is hidden from
     * accessibility services too (TalkBack cannot reach or click what cannot be seen);
     * touches, hover and scrolling are taken by the root (buildUi). A gesture the embedded
     * navigator already has (a finger down on the expanded map before a collapse) stays
     * the navigator's: its touch stream cannot be taken over by an app.
     */
    private fun showCurtain(up: Boolean) {
        curtain.visibility = if (up) View.VISIBLE else View.GONE
        val access = if (up) View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            else View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        for (i in 0 until root.childCount) {
            val child = root.getChildAt(i)
            if (child !== curtain) child.importantForAccessibility = access
        }
    }

    private fun liftCurtain(delay: Long = CURTAIN_DELAY_MS) {
        curtainAnimator?.cancel()
        val height = root.height.takeIf { it > 0 } ?: resources.displayMetrics.heightPixels
        curtainAnimator = AnimatorSet().apply {
            playTogether(
                ObjectAnimator.ofFloat(
                    curtain, View.TRANSLATION_Y, 0f, -height.toFloat()),
                ObjectAnimator.ofFloat(curtain, View.ALPHA, 1f, 0.4f),
            )
            startDelay = delay
            duration = CURTAIN_MS
            interpolator = PathInterpolator(0.3f, 0f, 0.1f, 1f)
            addListener(object : AnimatorListenerAdapter() {
                private var cancelled = false

                override fun onAnimationCancel(animation: Animator) {
                    cancelled = true
                }

                override fun onAnimationEnd(animation: Animator) {
                    if (!cancelled) showCurtain(false)
                }
            })
            start()
        }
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

    // ---- session ----

    /**
     * Calls the server. SystemUI can die at any moment, and a call can reach the dead
     * binder before onServiceDisconnected arrives (DeadObjectException from a layout
     * change): log it instead of crashing; the reconnect restores the session.
     */
    private fun <T> remote(block: (ICarMapSession) -> T): T? {
        val s = session ?: return null
        return try {
            block(s)
        } catch (e: RemoteException) {
            log("SystemUI call failed: $e")
            null
        }
    }

    private fun createSession(h: ICarMapService) {
        try {
            val created =
                h.create(Callbacks(++clientGen), ComponentName(this, CarHomeActivity::class.java))
            session = created
            sessionLive = created != null
            if (created == null) {
                // SystemUI's main thread was busy (create timed out and was cancelled):
                // try again shortly while still bound.
                log("create: no session, retrying")
                root.postDelayed({ host?.let { if (!sessionLive) createSession(it) } },
                    CREATE_RETRY_MS)
                return
            }
            if (surfaceReady) created.notifySurfaceCreated(surfaceView.surfaceControl, slotBounds())
        } catch (e: RemoteException) {
            log("create failed: $e")
        }
    }

    // See onCreate; kept here: SharedPreferences holds its listeners weakly.
    private var navigatorListener: android.content.SharedPreferences.OnSharedPreferenceChangeListener? = null

    private fun switchNavigator() {
        val chosen = NavAppResolver.current(this) ?: return
        val inSlot = slotTaskPackage ?: return
        if (!refillEnabled || inSlot == chosen || host == null || !sessionLive) return
        log("navigator changed: $inSlot -> $chosen")
        start(chosen)
    }

    private fun refillSlot(why: String) {
        if (!refillEnabled || slotTaskId != -1 || host == null || !sessionLive) return
        val nav = NavAppResolver.current(this) ?: return log("$why: no navigator")
        // onTaskCreated of the previous start may still be on its way.
        val now = SystemClock.uptimeMillis()
        if (now - lastRefill < REFILL_DEDUP_MS) return
        lastRefill = now
        log("$why: $nav")
        start(nav)
        checkSlotFilled()
    }

    // A start can get lost: when the car screen is recreated while the navigator is still
    // launching (entering car mode: uiMode and orientation change), the retired session
    // in SystemUI removes the task that appears, and a single-task navigator (Magic Earth)
    // puts the new session's launch into that same task. SystemUI starts afresh on the
    // next start, so the slot is checked once the start should have landed and filled
    // again, at most twice in a row (a navigator that keeps failing is left alone). SystemUI
    // retries a lost launch itself (CarMapService.watchLaunch); this is the fallback.
    private var slotCheckToken = 0
    private var slotRetries = 0

    private fun checkSlotFilled() {
        val token = ++slotCheckToken
        root.postDelayed({
            if (token != slotCheckToken || !resumed || slotTaskId != -1) return@postDelayed
            if (slotRetries >= SLOT_RETRIES) return@postDelayed log("slot still empty, giving up")
            slotRetries++
            refillSlot("slot still empty after start")
        }, SLOT_CHECK_MS)
    }

    /**
     * <pkg>[:multi] - multi adds FLAG_ACTIVITY_MULTIPLE_TASK (tests). SystemUI accepts only
     * navigators and builds the launch intent itself.
     */
    private fun start(arg: String) {
        if (session == null) return log("no session")
        val multi = arg.endsWith(":multi")
        val pkg = arg.removeSuffix(":multi").ifEmpty { lastStart ?: return }
        lastStart = pkg
        if (!NavAppResolver.isNavigator(this, pkg)) return log("$pkg is not a navigator")
        NavAppResolver.choose(this, pkg)
        remote { it.startActivity(pkg, slotBounds(), multi) }
    }

    // ---- debug commands (test/suite.sh) ----

    private fun command(cmd: String) {
        log("cmd $cmd")
        val arg = cmd.substringAfter(':', "")
        // A command that starts, removes or drops the slot's task decides about the slot
        // itself: no automatic re-fill check from an earlier start may follow it.
        if (cmd.substringBefore(':') in setOf("start", "remove", "release", "unbind")) {
            slotCheckToken++
        }
        when (cmd.substringBefore(':')) {
            "start" -> start(arg)
            "expand" -> setExpanded(true)
            "collapse" -> setExpanded(false)
            "toggle" -> setExpanded(!expanded)
            "remove" -> remote { it.removeTask() }
            // Forget the session right away: the server's onSessionReleased comes later and
            // a resume in between must already create a new session.
            "release" -> {
                val s = session
                clientGen++
                session = null
                sessionLive = false
                slotTaskId = -1
                autoStarted = false
                lastRefill = 0L
                try {
                    s?.release()
                } catch (e: RemoteException) {
                    log("release failed: $e")
                }
            }
            "apps" -> if (arg == "close") closeSheet() else openSheet()
            "refill" -> {
                refillEnabled = arg != "off"
                log("refill $refillEnabled")
            }
            // Drop the binding without releasing the session, as when the activity is
            // destroyed while the process lives on (the service's onDestroy releases it).
            "unbind" -> if (bound) {
                clientGen++
                unbindService(connection)
                bound = false
                host = null
                session = null
                sessionLive = false
                slotTaskId = -1
                // The session's onSessionReleased is dropped (old generation): reset what
                // it would have, so the next session fills the slot again.
                autoStarted = false
                lastRefill = 0L
                log("unbound")
            }
            "bind" -> if (!bound) {
                bindHost()
                log("bind: $bound")
            }
            "dump" -> log(remote { it.dump() } ?: "no session")
            "orient" -> {
                orientOverride = arg != "free"
                requestedOrientation = when (arg) {
                    "land" -> ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
                    "rland" -> ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
                    "port" -> ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
                    else -> CarModeController.screenOrientation(this)
                }
            }
            else -> log("unknown command")
        }
    }

    // ---- helpers ----

    private fun log(msg: String) {
        Log.i(TAG, "[${SystemClock.uptimeMillis()}] $msg")
    }

    private val Int.dp: Int get() = (this * resources.displayMetrics.density).toInt()

    private fun View.getBoundsInWindow(out: Rect) {
        val loc = IntArray(2)
        getLocationInWindow(loc)
        out.set(loc[0], loc[1], loc[0] + width, loc[1] + height)
    }

    companion object {
        private const val TAG = "CarMode"
        const val ACTION_CMD = "org.isoline.carmode.CMD"
        const val ACTION_CAR_MAP = "org.isoline.carmode.CAR_MAP"
        const val EXTRA_EXPAND = "org.isoline.carmode.EXPAND"
        // Opens the all-apps sheet (the recents carousel's tile).
        const val EXTRA_OPEN_APPS = "org.isoline.carmode.OPEN_APPS"
        // The all-apps screen opens and closes in this long.
        const val SHEET_ANIM_MS = 280L
        // The entering curtain: held while the system's opening animation brings the window
        // in, then lifted.
        const val CURTAIN_DELAY_MS = 80L
        const val CURTAIN_MS = 450L
        // Collapse: the curtain stays dark this long after the layout changed, while the
        // navigator is resized (SystemUI reveals the map about 160 ms after the resize).
        const val COLLAPSE_HOLD_MS = 120L
        const val SYSTEMUI_PACKAGE = "com.android.systemui"
        const val GAP_DP = 8
        // A start is not repeated while its onTaskCreated may still be on its way.
        const val REFILL_DEDUP_MS = 5000L
        // After an automatic start: checked for a task this long after (longer than the
        // dedup above, so the retry is not swallowed by it, and than SystemUI's own retry of
        // a lost launch after its 5 s adoption window), retried at most this often.
        const val SLOT_CHECK_MS = 10000L
        const val SLOT_RETRIES = 2
        const val CREATE_RETRY_MS = 500L
        const val FADE_IN_MS = 150L
    }
}
