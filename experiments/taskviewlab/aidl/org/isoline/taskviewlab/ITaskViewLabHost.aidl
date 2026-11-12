package org.isoline.taskviewlab;

import android.content.ComponentName;
import org.isoline.taskviewlab.ITaskViewLabClient;
import org.isoline.taskviewlab.ITaskViewLabSession;

/**
 * Server side of the TaskView lab, implemented in SystemUI. The client owns a
 * SurfaceView and hands its SurfaceControl over; SystemUI owns the embedded
 * task (same split as RemoteCarTaskViewServerImpl in CarSystemUI).
 */
interface ITaskViewLabHost {
    /**
     * Creates a session with a fresh TaskView and returns it. Replaces the previous session.
     * hostActivity is started by SystemUI when the embedded app is launched from elsewhere
     * (launcher, notification) while the host is not on screen.
     *
     * Returns null when no session was created: the client's binder died meanwhile, the
     * SystemUI main thread did not get to the request in time (it was cancelled, not just
     * delayed), or the service is being destroyed. A client that is still bound should
     * retry after a short delay.
     */
    ITaskViewLabSession create(ITaskViewLabClient client, in ComponentName hostActivity);
}
