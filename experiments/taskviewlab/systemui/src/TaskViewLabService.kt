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

package com.android.systemui.isoline.taskviewlab

import android.app.ActivityManager.RunningTaskInfo
import android.app.ActivityOptions
import android.app.PendingIntent
import android.app.Service
import android.app.WindowConfiguration
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.UserHandle
import android.util.Log
import android.view.Display
import android.view.SurfaceControl
import android.view.WindowManager
import android.window.ScreenCaptureInternal
import android.window.WindowContainerTransaction
import com.android.systemui.dagger.qualifiers.Main
import com.android.systemui.shared.system.TaskStackChangeListener
import com.android.systemui.shared.system.TaskStackChangeListeners
import com.android.wm.shell.common.ScreenshotUtils
import com.android.wm.shell.common.ShellExecutor
import com.android.wm.shell.taskview.TaskView
import com.android.wm.shell.taskview.TaskViewBase
import com.android.wm.shell.taskview.TaskViewFactory
import com.android.wm.shell.taskview.TaskViewTransitions
import java.util.Optional
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import org.isoline.taskviewlab.ITaskViewLabClient
import org.isoline.taskviewlab.ITaskViewLabHost
import org.isoline.taskviewlab.ITaskViewLabSession

/**
 * Experiment: a remote TaskView for a separate app (Isoline car mode plan, section 13).
 *
 * The client app owns a SurfaceView and sends its SurfaceControl and bounds; SystemUI
 * owns the embedded task through the shell's TaskView stack (ShellTaskOrganizer +
 * TaskViewTransitions). The TaskView from [TaskViewFactory] is never attached to a
 * window here: only its [com.android.wm.shell.taskview.TaskViewTaskController] is used,
 * with this class as its [TaskViewBase], like RemoteCarTaskViewServerImpl in CarSystemUI.
 *
 * Not for production: one session at a time, guarded only by MANAGE_ACTIVITY_TASKS.
 */
class TaskViewLabService
@Inject
constructor(
    private val taskViewFactory: Optional<TaskViewFactory>,
    @Main private val mainExecutor: Executor,
) : Service() {

    private var session: Session? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val host =
        object : ITaskViewLabHost.Stub() {
            override fun create(
                client: ITaskViewLabClient,
                hostActivity: ComponentName,
            ): ITaskViewLabSession? =
                onMainSync(CREATE_TIMEOUT_MS) {
                    // A create() queued while the service was being destroyed would make a
                    // session that nothing releases any more.
                    if (destroyed) return@onMainSync null
                    // The same client re-creating its session must not get a late
                    // onSessionReleased for the old one after the new one exists.
                    session?.release(
                        "replaced by a new client",
                        notifyClient = session?.isClient(client) != true,
                    )
                    val s = Session(client, hostActivity)
                    session = s.takeIf { it.create() }
                    session?.binder
                }
        }

    /**
     * Runs block on the main thread and waits for its result. If the main thread has not
     * started it within timeoutMs, it is cancelled (never runs) and null is returned; once
     * started, it is waited for, so a caller never gets "timeout" while its side effects
     * (a session, a veil) still happen later.
     */
    private fun <T> onMainSync(timeoutMs: Long, block: () -> T?): T? {
        val out = java.util.concurrent.atomic.AtomicReference<T?>(null)
        val done = CountDownLatch(1)
        // 0 queued, 1 running, 2 cancelled.
        val state = java.util.concurrent.atomic.AtomicInteger(0)
        onMain {
            if (!state.compareAndSet(0, 1)) return@onMain
            try {
                out.set(block())
            } finally {
                done.countDown()
            }
        }
        if (!done.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            if (state.compareAndSet(0, 2)) return null
            done.await()
        }
        return out.get()
    }

    override fun onBind(intent: Intent): IBinder = host

    // The last client unbound without releasing (its activity was destroyed while the
    // process lives on, so no binder death either): nothing else would ever release
    // the session, its TaskView and its task stack listener.
    // Main thread only.
    private var destroyed = false

    override fun onDestroy() {
        destroyed = true
        session?.release("service destroyed")
        session = null
        super.onDestroy()
    }

    private fun onMain(block: () -> Unit) = mainExecutor.execute(block)

    /**
     * One client's session. Threading: all session state is confined to the SystemUI main
     * thread. TaskViewBase callbacks arrive on the shell thread on a [Gen] and are posted to
     * main before they touch the session; the few fields read on both threads are @Volatile
     * and say so. The controller's own task state (TaskView.taskInfo) is only read on the
     * shell thread; main keeps its own copy ([task]).
     */
    private inner class Session(
        private val client: ITaskViewLabClient,
        private val hostActivity: ComponentName,
    ) : IBinder.DeathRecipient {

        // Current TaskView generation; null while a new one is being created.
        private var gen: Gen? = null
        val taskView: TaskView? get() = gen?.tv
        private var genSeq = 0
        // Main thread copy of the embedded task, from the current generation's callbacks.
        private var task: RunningTaskInfo? = null
        // Slot bounds on screen. Read on the shell thread (getCurrentBoundsOnScreen,
        // bounds reconciliation).
        @Volatile private var bounds = Rect()
        // Client surface; null while the car screen is not on screen. Read on the shell
        // thread by bounds reconciliation.
        @Volatile private var surface: SurfaceControl? = null
        private val pending = ArrayList<(TaskView) -> Unit>()
        // Read by Gen callbacks on the shell thread.
        @Volatile private var released = false
        // Veil or fade layer over the task while it is being resized. Read and replaced on
        // both threads (the fade loops run on the shell thread).
        @Volatile private var veil: Veil? = null
        // Task bounds from the last onTaskInfoChanged (written on the shell thread).
        // TaskViewTaskController.getTaskInfo() is not refreshed by onTaskInfoChanged, so it
        // can be stale after a resize.
        @Volatile private var taskBounds = Rect()
        // Car screen background, used to cover the task (the client sends it with each fade).
        private var coverColor = DEFAULT_COVER_COLOR
        // Launch waiting for the previous task to vanish and the TaskView to be replaced.
        private var startAfterRemoval: (() -> Unit)? = null
        // Sequence of startActivity requests: an asynchronous step of an older request
        // (the loose-task lookup) is dropped when a newer one came in.
        private var startSeq = 0

        /**
         * The binder the client drives this session with. Every call is checked against
         * the current session on the main thread: a stale client (its session released or
         * replaced) cannot touch the session of another one.
         */
        val binder: ITaskViewLabSession.Stub =
            object : ITaskViewLabSession.Stub() {
                private fun live(block: Session.() -> Unit) = onMain {
                    val s = this@Session
                    if (session === s && !s.released) s.block()
                }

                // The handle is released when the call is rejected (stale session).
                override fun notifySurfaceCreated(surface: SurfaceControl, bounds: Rect) =
                    onMain {
                        val s = this@Session
                        if (session === s && !s.released) {
                            s.surfaceCreated(surface, bounds)
                        } else {
                            surface.release()
                        }
                    }

                override fun setWindowBounds(bounds: Rect) = live { setBounds(bounds) }

                override fun notifySurfaceDestroyed() = live { surfaceDestroyed() }

                override fun fadeForResize(newBounds: Rect, color: Int, fadeInMs: Int) =
                    live { fadeForResize(newBounds, color, fadeInMs) }

                // Blocking on purpose: the veil must be on screen before the client resizes.
                override fun prepareResize(newBounds: Rect) {
                    onMainSync(VEIL_PREPARE_TIMEOUT_MS) {
                        val s = this@Session
                        if (session === s && !s.released) s.showVeil(newBounds)
                    }
                }

                override fun startActivity(
                    intent: PendingIntent,
                    launchBounds: Rect?,
                    packageName: String?,
                ) = live { startActivity(intent, launchBounds, packageName) }

                override fun reorderTask(onTop: Boolean) = live { reorder(onTop) }

                override fun setTaskVisibility(visible: Boolean) = live { setVisible(visible) }

                override fun removeTask() = live { removeTask() }

                override fun release() = live {
                    release("client request")
                    if (session === this) session = null
                }

                // Session state is main-thread confined: read it there.
                override fun dump(): String =
                    onMainSync(DUMP_TIMEOUT_MS) { this@Session.toString() } ?: "timeout"
            }

        // False when the client died before the session was set up.
        fun create(): Boolean {
            try {
                client.asBinder().linkToDeath(this, 0)
            } catch (e: android.os.RemoteException) {
                Log.w(TAG, "client died before the session was created")
                released = true
                return false
            }
            TaskStackChangeListeners.getInstance().registerTaskStackListener(taskStackListener)
            newTaskView()
            return true
        }

        /**
         * External launches of the embedded app (plan v1.3, section 7, step 2). A launcher icon,
         * notification or deep link that targets the existing task brings it to front, but
         * the task is drawn inside the host's SurfaceView: with the host stopped it stays
         * invisible ("nothing happened"). Bring the host up instead (it raises the task in
         * onResume) and ask it to expand the map. Called on the main thread.
         */
        private val taskStackListener =
            object : TaskStackChangeListener {
                override fun onActivityRestartAttempt(
                    task: RunningTaskInfo,
                    homeTaskVisible: Boolean,
                    clearedTask: Boolean,
                    wasVisible: Boolean,
                ) {
                    onExternalLaunch(task.taskId, "restart attempt, wasVisible=$wasVisible")
                }

                override fun onTaskMovedToFront(taskInfo: RunningTaskInfo) {
                    if (released) return
                    // Our own moves (reorder in the host's onResume, a start, an adoption)
                    // are expected and consumed here, not taken for external launches.
                    val own = consumeExpectedMove(taskInfo)
                    maybeAdoptEscapedTask(taskInfo)
                    maybeAdoptSlotAppTask(taskInfo)
                    maybeLowerSupersededEscape(taskInfo)
                    // A launcher icon that is a trampoline (Settings' .Settings alias starts the
                    // homepage) is a regular start in the existing task, not a restart attempt:
                    // only "moved to front" reports it.
                    if (!own) onExternalLaunch(taskInfo.taskId, "moved to front")
                }
            }

        /**
         * Moved-to-front events we cause ourselves, keyed by task id; [LAUNCH_TASK] stands for
         * the task of a launch that has not appeared yet (matched by package). Each one is
         * consumed by the matching onTaskMovedToFront. The expiry is only a fallback for a
         * move that never reports: raising a task that already is on top (a `reorder:on`
         * command while the map is above the car screen) produces no event, and without an
         * expiry that expectation would swallow a later genuine launch.
         */
        private val expectedMoves = HashMap<Int, Long>()
        private var expectedLaunchPackage: String? = null

        private fun expectMove(taskId: Int) {
            expectedMoves[taskId] = SystemClock.uptimeMillis() + SELF_MOVE_EXPIRY_MS
        }

        private fun consumeExpectedMove(info: RunningTaskInfo): Boolean {
            val now = SystemClock.uptimeMillis()
            expectedMoves.entries.removeIf { it.value < now }
            if (expectedMoves.remove(info.taskId) != null) return true
            if (expectedMoves.containsKey(LAUNCH_TASK) && packageOf(info) == expectedLaunchPackage) {
                expectedMoves.remove(LAUNCH_TASK)
                return true
            }
            return false
        }

        private var lastExternalLaunch = 0L

        private fun onExternalLaunch(taskId: Int, why: String) {
            val embedded = task?.taskId ?: return
            if (released || taskId != embedded) return
            val now = SystemClock.uptimeMillis()
            // Both callbacks can report the same launch.
            if (now - lastExternalLaunch < EXTERNAL_DEDUP_MS) return
            lastExternalLaunch = now
            val hostVisible = surface != null
            Log.i(TAG, "external launch of task $taskId ($why, hostVisible=$hostVisible)")
            if (!hostVisible) startHost()
            call { onExternalLaunch(taskId) }
        }

        // True while the current TaskView has not been used for a launch yet. A TaskView whose
        // launch "was not found" (trampoline finished inside the launch transition) is left
        // with mTaskNotFound set and would remove an adopted task right away (4.12), so
        // adoption only goes into a fresh one.
        private var taskViewFresh = false

        // Package just started in the TaskView and until when a new task of it is adopted.
        private var adoptPackage: String? = null
        private var adoptUntil = 0L

        // App the client put into the slot (last start). Its task belongs in the TaskView
        // even after the embedded task is gone (swiped away in recents, killed).
        private var slotPackage: String? = null
        // Task being moved into the TaskView; a start meanwhile would launch a second copy.
        // Cleared when the task appears in the TaskView or the adoption fails.
        private var adoptingTask = -1
        // Package of adoptingTask.
        private var adoptingPackage: String? = null

        // Trampoline escapes of a launch that a newer launch superseded: nobody adopts them
        // (the adoption window moved on to the newer launch). Read on the shell thread too.
        @Volatile private var supersededPackage: String? = null
        @Volatile private var supersededUntil = 0L

        /**
         * A superseded trampoline's escaped task would sit fullscreen over the car screen.
         * It is sent behind the car screen, not removed: WM gives no link from an escaped
         * task to the launch that caused it, so "package + time window" may also match a
         * task the user opened on purpose — moving that one back loses nothing (it stays
         * in recents), deleting it would. Only when the car screen is on screen at the
         * moment the task comes to front, and checked again on the shell thread right
         * before the move.
         */
        private fun maybeLowerSupersededEscape(info: RunningTaskInfo) {
            val pkg = supersededPackage ?: return
            if (released || SystemClock.uptimeMillis() > supersededUntil) return
            if (surface == null) return
            if (!isLooseTaskOf(info, pkg, task?.taskId) || adoptingTask == info.taskId) return
            val g = gen ?: return
            val tv = g.tv
            onShell(tv) {
                // Not the surface again: the escape covering the car screen destroys it.
                if (released || g.retired) return@onShell
                if (supersededPackage != pkg || SystemClock.uptimeMillis() > supersededUntil) {
                    return@onShell
                }
                val organizer = tv.controller.taskOrganizer
                val now = organizer.getRunningTaskInfo(info.taskId) ?: return@onShell
                if (!isLooseTaskOf(now, pkg, tv.taskInfo?.taskId)) return@onShell
                Log.i(TAG, "escaped task ${now.taskId} of superseded launch ($pkg), " +
                    "moving it behind the car screen")
                val wct = WindowContainerTransaction()
                wct.reorder(now.token, false)
                organizer.applyTransaction(wct)
            }
        }

        /**
         * Trampolines (plan v1.3, section 7, "a new task"): many launcher activities (Files'
         * LauncherActivity, splash screens) start the real activity in a NEW task and finish.
         * The TaskView task vanishes and the app runs fullscreen outside the slot. If, shortly
         * after a start, a task of the same package comes to front outside the TaskView, move
         * it into the TaskView: multi-window, slot bounds, leash under the client surface,
         * TaskView listener — the same steps bubbles use to convert a running task.
         */
        private fun maybeAdoptEscapedTask(info: RunningTaskInfo) {
            val pkg = adoptPackage ?: return
            if (released || SystemClock.uptimeMillis() > adoptUntil) return
            if (packageOf(info) != pkg) return
            if (info.windowingMode == WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW) return
            if (task?.taskId == info.taskId) return
            Log.i(TAG, "escaped task ${info.taskId} of $pkg (mode=${info.windowingMode}), adopting")
            adoptPackage = null
            beginAdoption(info.taskId, pkg, raiseHost = false)
        }

        /**
         * The slot app's task is gone (swiped away in recents while the car screen was in
         * the background) and the user opens the app again from the launcher: it gets a new
         * fullscreen task. With the slot empty, that task is the slot app — move it into the
         * TaskView and bring the car screen up expanded, as for an external launch.
         */
        private fun maybeAdoptSlotAppTask(info: RunningTaskInfo) {
            val pkg = slotPackage ?: return
            if (released || task != null || adoptingTask != -1) return
            // A start of ours is in flight: maybeAdoptEscapedTask handles its tasks.
            if (startAfterRemoval != null || SystemClock.uptimeMillis() < adoptUntil) return
            if (!isLooseTaskOf(info, pkg, embeddedId = null)) return
            val now = SystemClock.uptimeMillis()
            if (now - lastExternalLaunch < EXTERNAL_DEDUP_MS) return
            lastExternalLaunch = now
            Log.i(TAG, "slot app $pkg opened outside in task ${info.taskId}, adopting")
            // The car screen comes up once the task is in the TaskView (onGenTaskAppeared),
            // not now: WM reports a task to the shell organizer only after it has been
            // visible, and a car screen raised over a cold-starting app keeps it from ever
            // becoming visible — the task could then never be adopted (tested). If the
            // adoption fails, the app simply stays on screen fullscreen.
            beginAdoption(info.taskId, pkg, raiseHost = true)
        }

        // Task whose adoption should bring the car screen up, expanded (slot app reopened).
        private var raiseHostFor = -1

        /**
         * Moves a running task into the TaskView. Main thread. Waits until the TaskView is
         * fresh and empty (a trampoline's task has vanished and the TaskView was replaced),
         * looks the task up on the shell thread, then hands it over there.
         */
        // Adoption epoch: every step of an adoption (retries, the main-thread decision, the
        // appear timeout) checks it, so a newer adoption or a removeTask() cancels it.
        private var adoptEpoch = 0

        private fun beginAdoption(taskId: Int, pkg: String, raiseHost: Boolean) {
            val epoch = ++adoptEpoch
            adoptingTask = taskId
            adoptingPackage = pkg
            raiseHostFor = if (raiseHost) taskId else -1
            adopt(taskId, attempt = 0, epoch)
        }

        private fun cancelAdoption() {
            adoptEpoch++
            adoptingTask = -1
            adoptingPackage = null
            raiseHostFor = -1
        }

        private fun adopt(taskId: Int, attempt: Int, epoch: Int) {
            if (released || epoch != adoptEpoch) return
            val testDelay = android.os.SystemProperties.getLong(PROP_ADOPT_DELAY, 0L)
            if (attempt == 0 && testDelay > 0) {
                // Test hook: widen the window before the handover (cancellation tests).
                mainHandler.postDelayed({ adopt(taskId, attempt + 1, epoch) }, testDelay)
                return
            }
            if (attempt > ADOPT_ATTEMPTS) {
                Log.w(TAG, "adopt: gave up on task $taskId")
                cancelAdoption()
                runDeferredStart()
                return
            }
            val g = gen
            if (g != null && task == null && !taskViewFresh) {
                // Used but empty (the launch was "not found"): replace it, then adopt.
                Log.i(TAG, "adopt: replacing the used, empty TaskView first")
                gen = null
                retire(g, "used and empty")
                newTaskView()
            }
            val ready = gen
            if (ready == null || task != null || !taskViewFresh) {
                if (attempt % 20 == 0) {
                    Log.i(TAG, "adopt: task $taskId waits for a free TaskView (gen=${ready?.id} " +
                        "task=${task?.taskId} fresh=$taskViewFresh, attempt $attempt)")
                }
                mainHandler.postDelayed({ adopt(taskId, attempt + 1, epoch) }, ADOPT_RETRY_MS)
                return
            }
            onShell(ready.tv) {
                val found = ready.tv.controller.taskOrganizer.initialTasks
                    .firstOrNull { it.first.taskId == taskId }
                mainHandler.post { adoptFound(ready, taskId, attempt, epoch, found) }
            }
        }

        private fun adoptFound(
            g: Gen,
            taskId: Int,
            attempt: Int,
            epoch: Int,
            found: android.util.Pair<RunningTaskInfo, SurfaceControl>?,
        ) {
            if (released || epoch != adoptEpoch) return
            if (found == null || gen !== g || task != null || !taskViewFresh) {
                if (attempt % 20 == 0) {
                    Log.i(TAG, "adopt: task $taskId not ready (found=${found != null} " +
                        "sameGen=${gen === g} task=${task?.taskId} fresh=$taskViewFresh, " +
                        "attempt $attempt)")
                }
                // Moved to front before the shell got its transition, or the TaskView
                // changed meanwhile: try again shortly.
                mainHandler.postDelayed({ adopt(taskId, attempt + 1, epoch) }, ADOPT_RETRY_MS)
                return
            }
            taskViewFresh = false
            g.launchPending = true
            expectMove(taskId)
            val taskInfo = found.first
            val leash = found.second
            onShell(g.tv) {
                if (g.retired) return@onShell
                val wct = WindowContainerTransaction()
                wct.setWindowingMode(taskInfo.token, WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW)
                // Above the car screen's task: an adopted task can be behind it (the host came
                // up for an external launch and its onResume had nothing to raise yet), and a
                // task under the fullscreen host is not drawn (black slot).
                wct.reorder(taskInfo.token, true)
                // Bounds, leash reparenting, back interception and listener notifications are
                // done by prepareOpenAnimation inside startRootTask.
                transitions(g.tv).startRootTask(g.tv.controller, taskInfo, leash, wct)
                g.tv.controller.taskOrganizer.addListenerForTaskId(g.tv.controller, taskId)
                Log.i(TAG, "adopt: task $taskId handed to the TaskView")
            }
            // Normally cleared when the task appears (onGenTaskAppeared).
            mainHandler.postDelayed({
                if (epoch == adoptEpoch && adoptingTask == taskId) {
                    Log.w(TAG, "adopt: task $taskId did not appear in the TaskView")
                    cancelAdoption()
                    runDeferredStart()
                }
            }, ADOPT_APPEAR_TIMEOUT_MS)
        }

        // A start deferred behind an adoption that failed: nothing will land to be replaced,
        // so run it now (in this TaskView if it is free, else when the next one exists).
        private fun runDeferredStart() {
            val start = startAfterRemoval ?: return
            if (gen == null) return // newTaskView runs it
            startAfterRemoval = null
            start()
        }

        private fun startHost() {
            val intent =
                Intent(Intent.ACTION_MAIN)
                    .setComponent(hostActivity)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    .putExtra(EXTRA_EXPAND, true)
            runCatching { startActivityAsUser(intent, UserHandle.CURRENT) }
                .onFailure { Log.w(TAG, "cannot start host $hostActivity", it) }
        }

        /**
         * A TaskViewTaskController is not reusable after its task vanished: it can be left
         * with mTaskNotFound set and then removes the next task right after it appears. So
         * every launch after a removal gets a fresh TaskView, re-attached to the same surface.
         */
        private fun newTaskView() {
            val factory = taskViewFactory.orElse(null)
            if (factory == null) {
                Log.e(TAG, "No TaskViewFactory in this SystemUI")
                return
            }
            val g = Gen(++genSeq)
            factory.create(windowContext(), mainExecutor) { tv ->
                // Released meanwhile, or a concurrent request already made the current one.
                if (released || gen != null) {
                    tv.release()
                    return@create
                }
                g.tv = tv
                gen = g
                task = null
                taskViewFresh = true
                // Take over the base from the (unattached) TaskView: bounds come from the
                // client's SurfaceView, not from this process.
                tv.controller.setTaskViewBase(g)
                tv.setListener(mainExecutor, g)
                Log.i(TAG, "TaskView ${g.id} created, ${pending.size} pending calls")
                surface?.let { sc ->
                    g.attachSurface(sc)
                    tv.onLocationChanged(Rect(bounds))
                }
                pending.forEach { it(tv) }
                pending.clear()
                startAfterRemoval?.let {
                    startAfterRemoval = null
                    it()
                }
            }
        }

        private fun withTaskView(block: (TaskView) -> Unit) {
            taskView?.let(block) ?: pending.add(block)
        }

        /**
         * Surface and bounds are session state, taken over right away (not queued until a
         * TaskView exists): the received handle is owned from the start and released on
         * every path; newTaskView attaches whatever surface and bounds are current.
         */
        fun surfaceCreated(surface: SurfaceControl, newBounds: Rect) {
            Log.i(TAG, "surfaceCreated bounds=$newBounds")
            bounds = Rect(newBounds)
            // The handle received from the client is ours (parcelled reference): release
            // the previous one; controllers hold their own copies.
            val old = this.surface
            this.surface = surface
            if (old != null && old !== surface) old.release()
            val g = gen ?: return
            val tv = g.tv
            // The host comes back with a different slot size than the task has (it changed
            // its state while hidden: expanded for an external launch, collapsed on Home).
            // Cover the task right away and reveal it once it is resized, instead of showing
            // the old-size frames being reflowed.
            val have = taskBounds
            if (task != null && !have.isEmpty &&
                (have.width() != newBounds.width() || have.height() != newBounds.height())) {
                coverUntilResized(tv, surface, Rect(newBounds))
            }
            g.attachSurface(surface)
            tv.onLocationChanged(Rect(newBounds))
        }

        fun setBounds(newBounds: Rect) {
            Log.i(TAG, "setWindowBounds $newBounds")
            bounds = Rect(newBounds)
            val g = gen ?: return
            g.tv.onLocationChanged(Rect(newBounds))
            // TaskViewTransitions can drop this change if another one is in flight (4.21);
            // check once things settle even if no onTaskInfoChanged follows.
            if (surface != null) onShell(g.tv) { reconcileOnShell(g, attempt = 0) }
        }

        fun surfaceDestroyed() {
            Log.i(TAG, "surfaceDestroyed")
            // The veil's layers are children of the client's surface, which is going away.
            veil?.let { removeVeil(it) }
            gen?.detachSurface()
            surface?.release()
            surface = null
        }

        fun startActivity(intent: PendingIntent, launchBounds: Rect?, pkg: String?) {
            // Numbered before it is queued (TaskView still being created, shell lookup): a
            // newer start or a removeTask() in between makes it stale, and it does nothing.
            val seq = ++startSeq
            withTaskView { tv -> startNow(tv, seq, intent, launchBounds, pkg) }
        }

        private fun startNow(
            tv: TaskView,
            seq: Int,
            intent: PendingIntent,
            launchBounds: Rect?,
            pkg: String?,
        ) {
            val g = gen ?: return
            if (seq != startSeq) {
                Log.i(TAG, "start of $pkg superseded before it ran")
                return
            }
            val current = task
            if (startAfterRemoval != null) {
                // The current task is already being removed for an earlier start: the
                // latest request wins, the removal is not queued again.
                Log.i(TAG, "start: removal in progress, $pkg starts after it")
                startAfterRemoval = { startActivity(intent, launchBounds, pkg) }
                return
            }
            if (current != null) {
                // One TaskView, one task: a start into an occupied TaskView (another app, or
                // the same app with FLAG_ACTIVITY_MULTIPLE_TASK) would make the controller
                // switch to the new task and leave the old one unmanaged. Remove the current
                // task first; the start runs in the fresh TaskView that replaces it.
                Log.i(TAG, "replacing task ${current.taskId} with $pkg")
                startAfterRemoval = { startActivity(intent, launchBounds, pkg) }
                onShell(tv) { if (!g.retired) g.requestRemove() }
                return
            }
            // Before the launch-in-flight check: an adoption handed to Shell also counts as
            // a launch in flight, but a start of the same app must be ignored, not queued.
            if (current == null && adoptingTask != -1) {
                if (pkg == null || pkg == adoptingPackage) {
                    // The app being adopted is the one asked for (a refill racing an
                    // external launch): starting it would make a second copy.
                    Log.i(TAG, "start: task $adoptingTask is being adopted, ignoring the start")
                } else {
                    // Another app: let the adoption land, then replace it.
                    Log.i(TAG, "start: task $adoptingTask is being adopted, $pkg starts after it")
                    startAfterRemoval = { startActivity(intent, launchBounds, pkg) }
                }
                return
            }
            if (current == null && g.launchPending) {
                // A launch is still in flight here. Retiring this TaskView now would lose
                // that launch's task if it is a trampoline (its real task escapes and nobody
                // adopts it). Let it land, then replace it: the latest request starts once
                // the landed task is removed (onGenTaskAppeared), or in a fresh TaskView if
                // Shell gives up on the launch (awaitLaunch).
                Log.i(TAG, "start: launch in flight, $pkg starts after it")
                startAfterRemoval = { startActivity(intent, launchBounds, pkg) }
                onShell(tv) { awaitLaunch(g) }
                return
            }
            if (current == null && !taskViewFresh) {
                // Used but empty TaskView (its launch was "not found"): start in a fresh one.
                Log.i(TAG, "start: replacing the used, empty TaskView first")
                startAfterRemoval = { startActivity(intent, launchBounds, pkg) }
                gen = null
                retire(g, "used and empty")
                newTaskView()
                return
            }
            if (pkg != null && current == null) {
                // The app may already run outside the slot (opened from the launcher while
                // the slot was empty). Starting it would bring that task to front fullscreen
                // first; move it into the TaskView directly instead.
                onShell(tv) {
                    val loose = tv.controller.taskOrganizer.initialTasks
                        .map { it.first }
                        .firstOrNull { isLooseTaskOf(it, pkg, embeddedId = null) }
                    mainHandler.post {
                        if (released || gen !== g || seq != startSeq) return@post
                        if (task != null || !taskViewFresh || adoptingTask != -1) return@post
                        slotPackage = pkg
                        if (loose != null) {
                            Log.i(TAG, "start: $pkg already runs in task ${loose.taskId}, adopting")
                            beginAdoption(loose.taskId, pkg, raiseHost = false)
                        } else {
                            launch(g, intent, launchBounds, pkg)
                        }
                    }
                }
                return
            }
            launch(g, intent, launchBounds, pkg)
        }

        private fun launch(g: Gen, intent: PendingIntent, launchBounds: Rect?, pkg: String?) {
            Log.i(TAG, "startActivity $intent bounds=$launchBounds")
            if (pkg != null) slotPackage = pkg
            expectMove(LAUNCH_TASK)
            expectedLaunchPackage = pkg
            val now = SystemClock.uptimeMillis()
            if (adoptPackage != null && now < adoptUntil) {
                supersededPackage = adoptPackage
                supersededUntil = adoptUntil
            }
            adoptPackage = pkg
            adoptUntil = SystemClock.uptimeMillis() + ADOPT_WINDOW_MS
            taskViewFresh = false
            // Before the launch is handed to Shell, so that a retirement deciding on the shell
            // thread sees it.
            g.launchPending = true
            val options = ActivityOptions.makeBasic()
            // The pending intent is sent by the shell, not by the client in the foreground.
            options.setPendingIntentBackgroundActivityStartMode(
                ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOW_ALWAYS
            )
            g.tv.startActivity(intent, null, options, launchBounds ?: Rect(bounds))
        }

        // TaskViewTransitions.removeTaskView updates its repository and visibility state on
        // the calling thread before it posts the transition: call it on the shell thread.
        /**
         * Removes the embedded task. A launch still in flight is cancelled by retiring the
         * TaskView (its task is removed when it appears); an empty TaskView is left alone.
         * A start waiting for a removal is dropped.
         */
        fun removeTask() {
            // Cancels starts that have not reached Shell yet (queued for the TaskView, shell
            // lookup on its way) and a start waiting for a removal.
            startSeq++
            startAfterRemoval = null
            // And an adoption not handed to Shell yet (one handed over is a launch in
            // flight, cancelled below).
            cancelAdoption()
            val g = gen ?: return
            Log.i(TAG, "removeTask")
            onShell(g.tv) {
                if (g.retired) return@onShell
                when {
                    g.tv.taskInfo != null -> g.requestRemove()
                    g.launchPending -> mainHandler.post {
                        if (!isCurrent(g) || task != null) return@post
                        Log.i(TAG, "removeTask: cancelling the launch in flight")
                        gen = null
                        retire(g, "launch cancelled")
                        newTaskView()
                    }
                    else -> Log.i(TAG, "removeTask: nothing to remove")
                }
            }
        }

        fun setVisible(visible: Boolean) = withTaskView { tv ->
            Log.i(TAG, "setTaskViewVisible $visible")
            onShell(tv) { transitions(tv).setTaskViewVisible(tv.controller, visible) }
        }

        /** Like CarTaskViewHost.reorderTask / showEmbeddedTask: raise the task over the host. */
        fun reorder(onTop: Boolean) = withTaskView { tv ->
            Log.i(TAG, "reorderTaskViewTask onTop=$onTop")
            if (onTop) task?.let { expectMove(it.taskId) }
            onShell(tv) { transitions(tv).reorderTaskViewTask(tv.controller, onTop) }
        }

        /**
         * Resize veil (plan v1.3, section 6). Snapshot of the task leash, shown inside the
         * client's SurfaceView above the task while the app redraws at the new size, so the
         * area the SurfaceView exposes is never empty (black). Layers, in a container cropped
         * to the new size:
         *  - the snapshot stretched to the new size (fills everything),
         *  - a background-blur effect layer over it (hides the stretch distortion),
         *  - the snapshot at its original scale on top (what the user saw stays pixel-exact).
         * While the client slides its panel away, the revealed area shows the blurred
         * extension. The veil fades out once the task has the new bounds.
         */
        fun showVeil(newBounds: Rect) {
            val tv = taskView ?: return
            val leash = tv.controller.taskLeash ?: return
            val parent = surface ?: return
            val old = Rect(bounds)
            if (old.isEmpty || newBounds.isEmpty) return
            veil?.let { removeVeil(it) }
            var shot: ScreenCaptureInternal.ScreenshotHardwareBuffer? = null
            ScreenshotUtils.captureLayer(leash, Rect(0, 0, old.width(), old.height())) {
                shot = it
            }
            val capture = shot
            val buffer = capture?.hardwareBuffer
            if (capture == null || buffer == null) {
                Log.w(TAG, "veil: snapshot failed")
                return
            }
            val t = SurfaceControl.Transaction()
            val root =
                SurfaceControl.Builder()
                    .setName("TaskViewLab veil")
                    .setContainerLayer()
                    .setParent(parent)
                    .setCallsite("TaskViewLabService.showVeil")
                    .build()
            t.setLayer(root, Int.MAX_VALUE)
                .setPosition(root, 0f, 0f)
                .setCrop(root, Rect(0, 0, newBounds.width(), newBounds.height()))
                .show(root)
            fun snapshotLayer(name: String, layer: Int): SurfaceControl {
                val sc =
                    SurfaceControl.Builder()
                        .setName(name)
                        .setFormat(PixelFormat.TRANSLUCENT)
                        .setSecure(capture.containsSecureLayers())
                        .setBLASTLayer()
                        .setParent(root)
                        .setCallsite("TaskViewLabService.showVeil")
                        .build()
                t.setBuffer(sc, buffer)
                    .setColorSpace(sc, capture.colorSpace)
                    .setLayer(sc, layer)
                    .show(sc)
                return sc
            }
            val stretched = snapshotLayer("TaskViewLab veil stretched", 0)
            t.setScale(
                stretched,
                newBounds.width() / old.width().toFloat(),
                newBounds.height() / old.height().toFloat(),
            )
            val blur =
                SurfaceControl.Builder()
                    .setName("TaskViewLab veil blur")
                    .setEffectLayer()
                    .setParent(root)
                    .setCallsite("TaskViewLabService.showVeil")
                    .build()
            t.setLayer(blur, 1)
                .setColor(blur, floatArrayOf(0f, 0f, 0f))
                .setAlpha(blur, VEIL_DIM)
                .setBackgroundBlurRadius(blur, VEIL_BLUR_RADIUS)
                .setCrop(blur, Rect(0, 0, newBounds.width(), newBounds.height()))
                .show(blur)
            val sharp = snapshotLayer("TaskViewLab veil sharp", 2)
            t.apply()
            // The transaction holds its own reference to the buffer now.
            buffer.close()
            val v = Veil(root, blur, listOf(stretched, blur, sharp))
            veil = v
            Log.i(TAG, "veil: shown ${old.width()}x${old.height()} -> " +
                "${newBounds.width()}x${newBounds.height()}")
            val shown = SystemClock.uptimeMillis()
            onShell(tv) { checkVeil(tv, v, shown, Rect(newBounds)) }
        }

        /**
         * Fade-through resize (like the shade's fade instead of a morph). A solid effect layer
         * above the task, inside the client's SurfaceView (it follows the SurfaceView size):
         * fades in, hides the resize and the app's relaunch/redraw, fades out once the task
         * has the new bounds and no TaskView transition is pending.
         */
        private fun coverUntilResized(tv: TaskView, parent: SurfaceControl, want: Rect) {
            veil?.let { removeVeil(it) }
            val v = Veil(newFadeLayer(parent, coverColor, alpha = 1f), null).startFrom(1f)
            veil = v
            Log.i(TAG, "cover: task ${taskBounds.width()}x${taskBounds.height()} -> " +
                "${want.width()}x${want.height()}")
            val shown = SystemClock.uptimeMillis()
            onShell(tv) { checkVeil(tv, v, shown, want, minMs = FADE_HOLD_MIN_MS) }
        }

        private fun newFadeLayer(parent: SurfaceControl, color: Int, alpha: Float): SurfaceControl {
            val layer =
                SurfaceControl.Builder()
                    .setName("TaskViewLab fade")
                    .setEffectLayer()
                    .setParent(parent)
                    .setCallsite("TaskViewLabService.newFadeLayer")
                    .build()
            SurfaceControl.Transaction()
                .setLayer(layer, Int.MAX_VALUE)
                .setColor(
                    layer,
                    floatArrayOf(
                        android.graphics.Color.red(color) / 255f,
                        android.graphics.Color.green(color) / 255f,
                        android.graphics.Color.blue(color) / 255f,
                    ),
                )
                .setAlpha(layer, alpha)
                .show(layer)
                .apply()
            return layer
        }

        fun fadeForResize(newBounds: Rect, color: Int, fadeInMs: Int) {
            coverColor = color
            val tv = taskView ?: return
            val parent = surface ?: return
            if (newBounds.isEmpty) return
            // A fade still on screen (quick expand/collapse) is continued from its current
            // alpha instead of being replaced, so the map does not flash in between.
            val current = veil
            if (current != null && current.blur == null && current.takeOver()) {
                val v = Veil(current.root, null).startFrom(current.alpha)
                veil = v
                val start = SystemClock.uptimeMillis()
                Log.i(TAG, "fade: continue from alpha ${v.alpha}, target " +
                    "${newBounds.width()}x${newBounds.height()}")
                onShell(tv) { fadeIn(tv, v, start, fadeInMs.toLong(), Rect(newBounds)) }
                return
            }
            current?.let { removeVeil(it) }
            val v = Veil(newFadeLayer(parent, color, alpha = 0f), null).startFrom(0f)
            veil = v
            val start = SystemClock.uptimeMillis()
            Log.i(TAG, "fade: in ${fadeInMs}ms, target ${newBounds.width()}x${newBounds.height()}")
            onShell(tv) { fadeIn(tv, v, start, fadeInMs.toLong(), Rect(newBounds)) }
        }

        private fun fadeIn(tv: TaskView, v: Veil, start: Long, duration: Long, want: Rect) {
            if (veil !== v || !v.isLive) return
            val f = ((SystemClock.uptimeMillis() - start).toFloat() / duration).coerceIn(0f, 1f)
            // Accelerate: the map goes dark softly at first, then quickly.
            v.alpha = v.startAlpha + (1f - v.startAlpha) * f * f
            SurfaceControl.Transaction().setAlpha(v.root, v.alpha).apply()
            if (f < 1f) {
                shellExecutor(tv).executeDelayed({ fadeIn(tv, v, start, duration, want) }, 16)
            } else {
                checkVeil(tv, v, SystemClock.uptimeMillis(), want, minMs = FADE_HOLD_MIN_MS)
            }
        }

        // Shell thread: wait for the resize transition to finish, then fade the veil out.
        private fun checkVeil(
            tv: TaskView,
            sc: Veil,
            shown: Long,
            want: Rect,
            minMs: Long = VEIL_MIN_MS,
        ) {
            if (veil !== sc || !sc.isLive) return
            val have = taskBounds
            val elapsed = SystemClock.uptimeMillis() - shown
            val resized = have.width() == want.width() &&
                have.height() == want.height() && !transitions(tv).hasPending()
            if ((resized && elapsed >= minMs) || elapsed >= VEIL_MAX_MS) {
                Log.i(TAG, "veil: fading after ${elapsed}ms (resized=$resized)")
                fadeOut(tv, sc, SystemClock.uptimeMillis())
            } else {
                shellExecutor(tv).executeDelayed({ checkVeil(tv, sc, shown, want, minMs) }, 16)
            }
        }

        // Shell thread, ~60 Hz: decelerated alpha (and blur radius, if any) down to zero.
        private fun fadeOut(tv: TaskView, sc: Veil, start: Long) {
            if (veil !== sc || !sc.isLive) return
            val f = ((SystemClock.uptimeMillis() - start).toFloat() / VEIL_FADE_OUT_MS)
                .coerceIn(0f, 1f)
            if (f >= 1f) {
                removeVeil(sc)
                return
            }
            val alpha = (1f - f) * (1f - f)
            sc.alpha = alpha
            val t = SurfaceControl.Transaction().setAlpha(sc.root, alpha)
            sc.blur?.let { t.setBackgroundBlurRadius(it, (VEIL_BLUR_RADIUS * alpha).toInt()) }
            t.apply()
            shellExecutor(tv).executeDelayed({ fadeOut(tv, sc, start) }, 16)
        }

        // Any thread. Removes the layers and releases the handles, once.
        private fun removeVeil(sc: Veil) {
            if (veil === sc) veil = null
            sc.remove()
        }

        private fun shellExecutor(tv: TaskView) =
            tv.controller.taskOrganizer.executor as ShellExecutor

        // TaskViewTransitions must be driven on the shell main thread, which is not the
        // SystemUI main thread (Transitions.startTransition asserts it).
        private fun onShell(tv: TaskView, block: () -> Unit) =
            tv.controller.taskOrganizer.executor.execute(block)

        // TaskView has no public accessor for its TaskViewController (TaskViewTransitions).
        private fun transitions(tv: TaskView): TaskViewTransitions {
            val field = TaskView::class.java.getDeclaredField("mTaskViewController")
            field.isAccessible = true
            return field.get(tv) as TaskViewTransitions
        }

        /**
         * Takes a TaskView generation out of service (session release, a used and empty
         * TaskView being replaced). Main thread. The controller is not released while it can
         * still get a task: releasing unregisters it, and a launch that is still in flight
         * would then appear as an ordinary task outside any TaskView, without any callback
         * to clean it up (tested: 5.7). So, deciding on the shell thread where the
         * controller's state lives:
         *  - it has a task: remove it; the controller is released when the task vanished;
         *  - a launch is in flight and Shell has not marked it "not found": check again
         *    later — the task is removed when it appears (Gen.onTaskAppeared);
         *  - otherwise nothing can come any more: release the controller.
         */
        private fun retire(g: Gen, why: String) {
            if (g.retired) return
            g.retired = true
            Log.i(TAG, "TaskView ${g.id} retired: $why")
            onShell(g.tv) { decideRelease(g) }
        }

        // Shell thread.
        private fun decideRelease(g: Gen) {
            val tv = g.tv
            when {
                tv.taskInfo != null -> {
                    // onTaskVanished releases the controller.
                    g.requestRemove()
                    return
                }
                g.launchPending && !taskNotFound(tv) -> {
                    if (!g.waitLogged) {
                        g.waitLogged = true
                        Log.i(TAG, "TaskView ${g.id}: launch in flight, removing its task " +
                            "when it appears")
                    }
                    shellExecutor(tv).executeDelayed({ decideRelease(g) }, releasePollMs())
                }
                else -> mainHandler.post { g.releaseController() }
            }
        }

        // Shell thread. TaskViewTransitions marks a launch whose task never showed up (a
        // trampoline that finished inside the launch transition) with setTaskNotFound.
        private fun taskNotFound(tv: TaskView): Boolean =
            runCatching {
                val f = tv.controller.javaClass.getDeclaredField("mTaskNotFound")
                f.isAccessible = true
                f.getBoolean(tv.controller)
            }.getOrDefault(false)

        /** Ends the session; its TaskView is retired (see [retire]). Main thread. */
        fun isClient(other: ITaskViewLabClient) = client.asBinder() == other.asBinder()

        fun release(reason: String, notifyClient: Boolean = true) {
            if (released) return
            Log.i(TAG, "release: $reason")
            // Terminal, unlike a routine TaskView replacement: tell the client before the
            // session stops talking to it.
            if (notifyClient) runCatching { client.onSessionReleased() }
            released = true
            TaskStackChangeListeners.getInstance().unregisterTaskStackListener(taskStackListener)
            runCatching { client.asBinder().unlinkToDeath(this, 0) }
            pending.clear()
            startAfterRemoval = null
            veil?.let { removeVeil(it) }
            val g = gen
            gen = null
            task = null
            if (g != null) retire(g, "session released")
            surface?.release()
            surface = null
        }

        override fun binderDied() = onMain {
            release("client died")
            if (session === this) session = null
        }

        private fun call(block: ITaskViewLabClient.() -> Unit) {
            // A released session is gone for the client.
            if (released) return
            runCatching { client.block() }.onFailure { Log.w(TAG, "client call failed", it) }
        }

        // ---- Callbacks of a generation, on the main thread. Stale ones are dropped. ----

        private fun isCurrent(g: Gen) = !released && gen === g

        private fun onGenTaskAppeared(g: Gen, info: RunningTaskInfo) {
            if (!isCurrent(g)) return
            task = info
            if (adoptingTask == info.taskId) adoptingTask = -1
            report(info)
            if (raiseHostFor == info.taskId) {
                raiseHostFor = -1
                if (surface == null) startHost()
                call { onExternalLaunch(info.taskId) }
            }
            if (startAfterRemoval != null) {
                // A newer start came in while this task was on its way: it replaces it.
                Log.i(TAG, "task ${info.taskId} superseded by a newer start, removing it")
                onShell(g.tv) { if (!g.retired) g.requestRemove() }
            }
        }

        // Shell thread. A start is waiting for the launch in flight in g; if Shell gives
        // up on that launch (not found), nothing will land: replace the TaskView so the
        // waiting start runs in a fresh one.
        private fun awaitLaunch(g: Gen) {
            if (g.retired) return
            if (g.tv.taskInfo != null || !g.launchPending) return
            if (!taskNotFound(g.tv)) {
                shellExecutor(g.tv).executeDelayed({ awaitLaunch(g) }, releasePollMs())
                return
            }
            mainHandler.post {
                if (!isCurrent(g) || task != null || startAfterRemoval == null) return@post
                Log.i(TAG, "TaskView ${g.id}: launch not found, starting in a fresh TaskView")
                gen = null
                retire(g, "launch not found")
                newTaskView()
            }
        }

        private fun onGenTaskInfoChanged(g: Gen, info: RunningTaskInfo) {
            if (!isCurrent(g)) return
            task = info
            report(info)
            reconcileBounds(g, info)
        }

        private fun onGenTaskVanished(g: Gen) {
            if (g.retired) {
                g.releaseController()
                return
            }
            if (!isCurrent(g)) return
            // Routine: the embedded task is gone (removed, finished, killed). The controller
            // cannot be reused (see newTaskView): replace it.
            Log.i(TAG, "TaskView ${g.id}: task vanished, replacing the TaskView")
            gen = null
            task = null
            g.retired = true
            g.releaseController()
            newTaskView()
        }

        /**
         * TaskViewTransitions.setTaskBounds only records new bounds while another TaskView
         * transition is in flight and never applies them afterwards; a later call with the
         * same bounds is skipped as "same bounds". Two quick changes (rotation relayout,
         * fast expand/collapse) leave the task with the first bounds. Re-apply the bounds
         * the client asked for once nothing is pending.
         */
        private fun reconcileBounds(g: Gen, info: RunningTaskInfo) {
            if (surface == null || bounds.isEmpty) return
            if (bounds == info.configuration.windowConfiguration.bounds) return
            onShell(g.tv) { reconcileOnShell(g, attempt = 0) }
        }

        // Shell thread. Waits (polls) until no TaskView transition is pending, because the
        // drift is noticed while the transition that caused it is still running.
        private fun reconcileOnShell(g: Gen, attempt: Int) {
            val tv = g.tv
            if (g.retired || tv.taskInfo == null || surface == null) return
            val want = Rect(bounds)
            val have = taskBounds
            if (want.isEmpty || want == have) return
            val t = transitions(tv)
            if (t.hasPending()) {
                // A rotation keeps a transition pending for seconds: wait up to 10 s.
                if (attempt < RECONCILE_ATTEMPTS) {
                    shellExecutor(tv).executeDelayed({ reconcileOnShell(g, attempt + 1) }, 50)
                } else {
                    Log.w(TAG, "bounds drifted: task=$have want=$want, gave up (transition " +
                        "still pending)")
                }
                return
            }
            Log.i(TAG, "bounds drifted: task=$have want=$want, re-applying")
            t.updateBoundsState(tv.controller, Rect())
            t.setTaskBounds(tv.controller, want)
        }

        private fun report(info: RunningTaskInfo) = call {
            onTaskInfoChanged(
                info.taskId,
                Rect(info.configuration.windowConfiguration.bounds),
                info.windowingMode,
                describe(info),
            )
        }

        override fun toString(): String {
            return "TaskViewLab session gen=${gen?.id} bounds=$bounds task=" +
                (task?.let { describe(it) } ?: "none") +
                " slot=$slotPackage adopting=$adoptingTask pending=${pending.size} " +
                "released=$released"
        }

        /**
         * One TaskView and its controller. It is the controller's TaskViewBase and the
         * TaskView's listener, so every callback carries the generation it belongs to; the
         * session drops those of a generation that is no longer current.
         */
        inner class Gen(val id: Int) : TaskViewBase, TaskView.Listener {
            lateinit var tv: TaskView
            // Taken out of service (see retire); any task that appears afterwards is removed.
            @Volatile var retired = false
            // A launch or adoption was handed to Shell and its task has not appeared yet.
            @Volatile var launchPending = false
            // Main thread: the controller was released.
            private var controllerReleased = false
            // Read on the shell thread: after the release, a late task is removed directly.
            @Volatile private var controllerGone = false
            // Shell thread only: the task removal was requested (it must not be queued twice).
            private var removeRequested = false
            // Shell thread only.
            var waitLogged = false
            // This controller's own reference to the client's surface (see attachSurface).
            private var surfaceCopy: SurfaceControl? = null

            /**
             * Main thread. The controller keeps the SurfaceControl it is given. Each
             * generation gets its own reference, so the session can release the one it
             * received from the client without pulling it from under a controller that is
             * still being retired, and each reference is released exactly once.
             */
            fun attachSurface(sc: SurfaceControl) {
                val copy = SurfaceControl(sc, "TaskViewLab gen $id")
                tv.controller.surfaceCreated(copy)
                surfaceCopy?.release()
                surfaceCopy = copy
            }

            // Main thread. The controller drops its reference synchronously.
            fun detachSurface() {
                tv.controller.surfaceDestroyed()
                surfaceCopy?.release()
                surfaceCopy = null
            }

            /**
             * Shell thread. The only way this TaskView's task is removed. Once per task, and
             * only when the controller has one: TaskViewTransitions.removeTaskView with no
             * task token unregisters the TaskView instead, after which its next launch
             * would be rejected and end up outside any TaskView.
             */
            fun requestRemove(): Boolean {
                if (removeRequested || tv.taskInfo == null) return false
                removeRequested = true
                Log.i(TAG, "TaskView $id: removing its task")
                tv.removeTask()
                return true
            }

            // Main thread.
            fun releaseController() {
                if (controllerReleased) return
                controllerReleased = true
                controllerGone = true
                Log.i(TAG, "TaskView $id: controller released")
                tv.release()
                // After the controller's own shell-side cleanup (queued by release()).
                val copy = surfaceCopy
                surfaceCopy = null
                if (copy != null) onShell(tv) { copy.release() }
            }

            // TaskViewBase: shell thread.

            override fun getCurrentBoundsOnScreen(): Rect = Rect(bounds)

            override fun setResizeBgColor(t: SurfaceControl.Transaction, color: Int) {
                // The client's SurfaceView could take it (CarTaskViewClient does); not needed.
            }

            override fun onTaskAppeared(taskInfo: RunningTaskInfo, leash: SurfaceControl) {
                launchPending = false
                if (retired) {
                    // Launched before this TaskView was retired: the task must not outlive it.
                    // While the controller is held, remove through it (its vanish then
                    // releases it); once it is released, remove the task directly.
                    Log.i(TAG, "TaskView $id: task ${taskInfo.taskId} appeared after " +
                        "retirement, removing it")
                    if (!controllerGone) {
                        requestRemove()
                    } else {
                        val wct = WindowContainerTransaction()
                        wct.removeTask(taskInfo.token)
                        tv.controller.taskOrganizer.applyTransaction(wct)
                    }
                    return
                }
                Log.i(TAG, "onTaskAppeared ${describe(taskInfo)}")
                taskBounds = Rect(taskInfo.configuration.windowConfiguration.bounds)
                mainHandler.post { onGenTaskAppeared(this, taskInfo) }
            }

            override fun onTaskInfoChanged(taskInfo: RunningTaskInfo) {
                if (retired) return
                Log.i(TAG, "onTaskInfoChanged ${describe(taskInfo)}")
                taskBounds = Rect(taskInfo.configuration.windowConfiguration.bounds)
                mainHandler.post { onGenTaskInfoChanged(this, taskInfo) }
            }

            override fun onTaskVanished(taskInfo: RunningTaskInfo) {
                Log.i(TAG, "TaskView $id: onTaskVanished ${taskInfo.taskId}")
                mainHandler.post { onGenTaskVanished(this) }
            }

            // TaskView.Listener: main thread.

            override fun onInitialized() {
                if (isCurrent(this)) call { onInitialized() }
            }

            // A routine controller release is not the client's business; the terminal
            // session release is reported by Session.release (onSessionReleased).
            override fun onReleased() {}

            override fun onTaskCreated(taskId: Int, name: ComponentName) {
                Log.i(TAG, "TaskView $id: onTaskCreated $taskId $name")
                if (isCurrent(this)) call { onTaskCreated(taskId, name) }
            }

            override fun onTaskVisibilityChanged(taskId: Int, visible: Boolean) {
                Log.i(TAG, "TaskView $id: onTaskVisibilityChanged $taskId $visible")
                if (isCurrent(this)) call { onTaskVisibilityChanged(taskId, visible) }
            }

            override fun onTaskRemovalStarted(taskId: Int) {
                Log.i(TAG, "TaskView $id: onTaskRemovalStarted $taskId")
                if (isCurrent(this)) call { onTaskRemovalStarted(taskId) }
            }

            override fun onBackPressedOnTaskRoot(taskId: Int) {
                Log.i(TAG, "TaskView $id: onBackPressedOnTaskRoot $taskId")
                if (isCurrent(this)) call { onBackPressedOnTaskRoot(taskId) }
            }
        }
    }

    /**
     * Layers of a veil or fade. Used from the main and the shell thread; [remove] removes
     * the layers and releases the handles exactly once.
     */
    private class Veil(
        val root: SurfaceControl,
        val blur: SurfaceControl?,
        private val children: List<SurfaceControl> = emptyList(),
    ) {
        // Current alpha of root; a continued fade starts from it.
        @Volatile var alpha = 1f
        val startAlpha: Float get() = startAlphaValue
        @Volatile private var startAlphaValue = 0f
        // 0 live, 1 handed over to a continuing Veil (owns no layers any more), 2 removed.
        private val state = java.util.concurrent.atomic.AtomicInteger(0)

        val isLive: Boolean get() = state.get() == 0 && root.isValid

        fun startFrom(a: Float) = apply {
            alpha = a
            startAlphaValue = a
        }

        // A fade continued by a new Veil on the same layer: this one stops owning it.
        fun takeOver(): Boolean = root.isValid && state.compareAndSet(0, 1)

        fun remove() {
            if (!state.compareAndSet(0, 2)) return
            if (root.isValid) SurfaceControl.Transaction().remove(root).apply()
            children.forEach { it.release() }
            root.release()
        }
    }

    private fun windowContext(): Context {
        val display =
            getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
        return createDisplayContext(display)
            .createWindowContext(WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    }

    private companion object {
        const val TAG = "TaskViewLab"
        const val EXTRA_EXPAND = "org.isoline.taskviewlab.EXPAND"
        const val DEFAULT_COVER_COLOR = 0xFF202124.toInt()
        // A trampoline's real task normally appears well within this after the start.
        const val ADOPT_WINDOW_MS = 5000L
        // Fallback expiry of an expected own move that never reports (see expectedMoves).
        const val SELF_MOVE_EXPIRY_MS = 3000L
        // expectedMoves key for the task of a launch that has not appeared yet.
        const val LAUNCH_TASK = -1
        const val DUMP_TIMEOUT_MS = 500L
        // Bounds reconciliation polls every 50 ms while a transition is pending: 10 s.
        const val RECONCILE_ATTEMPTS = 200
        const val CREATE_TIMEOUT_MS = 2000L
        const val EXTERNAL_DEDUP_MS = 1000L
        const val ADOPT_RETRY_MS = 50L
        // 10 s: the task of a cold start (a killed app opened again) can take seconds to
        // reach the shell organizer.
        const val ADOPT_ATTEMPTS = 200
        const val VEIL_PREPARE_TIMEOUT_MS = 100L
        // Adoption: how long the handed-over task may take to appear in the TaskView.
        const val ADOPT_APPEAR_TIMEOUT_MS = 5000L
        // How often a retired TaskView with a launch in flight is checked again.
        const val RELEASE_POLL_MS = 250L
        // Test hook for that interval (debug builds; 0 = as often as allowed).
        const val PROP_RELEASE_POLL = "debug.isoline.tvlab.release_poll_ms"
        // Test hook: delay before an adoption starts looking for its task.
        const val PROP_ADOPT_DELAY = "debug.isoline.tvlab.adopt_delay_ms"

        fun releasePollMs(): Long =
            android.os.SystemProperties.getLong(PROP_RELEASE_POLL, RELEASE_POLL_MS)
                .coerceAtLeast(50L)
        // Keep the veil at least this long: the resize transition can finish before the
        // app has drawn its relaunched activity at the new size,
        // and the client's panel slide (250 ms) has revealed the new area.
        const val VEIL_MIN_MS = 250L
        const val VEIL_BLUR_RADIUS = 80
        const val VEIL_DIM = 0.06f
        const val VEIL_MAX_MS = 1500L
        const val VEIL_FADE_OUT_MS = 250L
        // Fade-through: stay dark at least this long after the fade-in, so a relaunching
        // app has drawn its first frame at the new size before the map shows again.
        const val FADE_HOLD_MIN_MS = 80L

        fun packageOf(info: RunningTaskInfo): String? =
            info.baseActivity?.packageName ?: info.topActivity?.packageName

        // A standard task of pkg that is not in a TaskView (fullscreen or freeform).
        // Pure function of its arguments: safe on any thread.
        fun isLooseTaskOf(info: RunningTaskInfo, pkg: String, embeddedId: Int?): Boolean =
            packageOf(info) == pkg &&
                info.activityType == WindowConfiguration.ACTIVITY_TYPE_STANDARD &&
                info.windowingMode != WindowConfiguration.WINDOWING_MODE_MULTI_WINDOW &&
                info.taskId != embeddedId

        fun describe(info: RunningTaskInfo): String =
            "id=${info.taskId} top=${info.topActivity?.flattenToShortString()} " +
                "mode=${info.windowingMode} visible=${info.isVisible} " +
                "bounds=${info.configuration.windowConfiguration.bounds} " +
                "app=${info.configuration.windowConfiguration.appBounds} " +
                "dp=${info.configuration.screenWidthDp}x${info.configuration.screenHeightDp} " +
                "orient=${info.configuration.orientation}"
    }
}
