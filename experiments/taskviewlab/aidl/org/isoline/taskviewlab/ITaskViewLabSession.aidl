package org.isoline.taskviewlab;

import android.app.PendingIntent;
import android.graphics.Rect;
import android.view.SurfaceControl;

/**
 * One client session, returned by ITaskViewLabHost.create. Calls on a session that has
 * been released (or replaced by a newer create) are ignored, so a stale client cannot
 * drive somebody else's session.
 */
interface ITaskViewLabSession {
    /** The client's SurfaceView surface; the task leash is reparented under it. */
    void notifySurfaceCreated(in SurfaceControl surface, in Rect boundsOnScreen);
    /** New bounds of the SurfaceView on screen: resizes the task through a WCT. */
    void setWindowBounds(in Rect boundsOnScreen);
    void notifySurfaceDestroyed();
    /**
     * Called (synchronously) right before the client grows the SurfaceView to newBounds:
     * covers the task with a stretched snapshot of itself, which fades out once the task
     * has been resized. Avoids black areas while the app redraws at the new size.
     */
    void prepareResize(in Rect newBounds);
    /**
     * Fade-through resize: a solid layer of the given color over the task fades in for
     * fadeInMs, stays while the task is resized to newBounds and redraws, then fades out.
     * The client changes its layout once the fade-in is done (after fadeInMs).
     */
    oneway void fadeForResize(in Rect newBounds, int color, int fadeInMs);
    /**
     * Starts an activity in the TaskView. If a task is embedded, it is removed first and
     * the activity starts in a fresh TaskView (a TaskView holds one task). A start while
     * another one is pending replaces it (the latest wins).
     */
    void startActivity(in PendingIntent intent, in Rect launchBounds, String packageName);
    /** Reorders the embedded task to the top (true) or bottom (false). */
    void reorderTask(boolean onTop);
    void setTaskVisibility(boolean visible);
    /** Removes the embedded task; cancels a launch in flight; no-op when empty. */
    void removeTask();
    void release();
    /** Human readable state for logs. */
    String dump();
}
