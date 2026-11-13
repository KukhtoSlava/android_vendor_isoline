package org.isoline.carmode;

import android.graphics.Rect;
import android.view.SurfaceControl;

/**
 * One client session, returned by ICarMapService.create. Calls on a session that has
 * been released (or replaced by a newer create) are ignored, so a stale client cannot
 * drive somebody else's session.
 */
interface ICarMapSession {
    /** The client's SurfaceView surface; the task leash is reparented under it. */
    void notifySurfaceCreated(in SurfaceControl surface, in Rect boundsOnScreen);
    /** New bounds of the SurfaceView on screen: resizes the task through a WCT. */
    void setWindowBounds(in Rect boundsOnScreen);
    void notifySurfaceDestroyed();
    /**
     * Fade-through resize: a solid layer of the given color over the task fades in for
     * fadeInMs, stays while the task is resized to newBounds and redraws, then fades out.
     * The client changes its layout once the fade-in is done (after fadeInMs).
     */
    oneway void fadeForResize(in Rect newBounds, int color, int fadeInMs);
    /**
     * Starts the navigator packageName in the TaskView (its launch activity). Only
     * navigators are accepted: apps with an Android Auto navigation service
     * (androidx.car.app.CarAppService, category androidx.car.app.category.NAVIGATION);
     * others are ignored. SystemUI builds the launch intent itself, so the client cannot
     * put anything else into the slot. multipleTask adds FLAG_ACTIVITY_MULTIPLE_TASK
     * (tests). If a task is embedded, it is removed first and the start runs in a fresh
     * TaskView (a TaskView holds one task). A start while another one is pending replaces
     * it (the latest wins).
     */
    void startActivity(String packageName, in Rect launchBounds, boolean multipleTask);
    /** Reorders the embedded task to the top (true) or bottom (false). */
    void reorderTask(boolean onTop);
    void setTaskVisibility(boolean visible);
    /** Removes the embedded task; cancels a launch in flight; no-op when empty. */
    void removeTask();
    void release();
    /** Human readable state for logs. */
    String dump();
}
