package org.isoline.carmode;

import android.content.ComponentName;
import org.isoline.carmode.ICarMapClient;
import org.isoline.carmode.ICarMapSession;

/**
 * Car map service, implemented in SystemUI (CarMapService). The car screen owns a
 * SurfaceView and hands its SurfaceControl over; SystemUI owns the navigator's task
 * (same split as RemoteCarTaskViewServerImpl in CarSystemUI). Bound with
 * org.isoline.permission.CAR_MAP (signature).
 */
interface ICarMapService {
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
    ICarMapSession create(ICarMapClient client, in ComponentName hostActivity);
}
