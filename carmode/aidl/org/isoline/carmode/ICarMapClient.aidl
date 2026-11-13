package org.isoline.carmode;

import android.content.ComponentName;
import android.graphics.Rect;

/** Callbacks from SystemUI to the car screen (TaskView.Listener + task info). */
oneway interface ICarMapClient {
    void onInitialized();
    void onTaskCreated(int taskId, in ComponentName name);
    void onTaskVisibilityChanged(int taskId, boolean visible);
    /** Task bounds as seen by WM, windowing mode and a short description. */
    void onTaskInfoChanged(int taskId, in Rect bounds, int windowingMode, String summary);
    void onTaskRemovalStarted(int taskId);
    void onBackPressedOnTaskRoot(int taskId);
    // The session is over for good (released by the client, replaced by another client,
    // service destroyed). Routine TaskView replacements inside a session are not reported.
    void onSessionReleased();
    /**
     * The embedded app was launched from outside (its task was brought to front by a
     * start request, or the slot app was opened again): the car screen should show the
     * map expanded.
     */
    void onExternalLaunch(int taskId);
}
