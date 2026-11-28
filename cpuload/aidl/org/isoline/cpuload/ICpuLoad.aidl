package org.isoline.cpuload;

import org.isoline.cpuload.CpuTimes;

/**
 * Isoline CPU load service.
 *
 * Reads /proc/stat on behalf of the monitor app, which may not read it itself.
 * Stateless: the caller keeps the previous reading and computes the delta, so the
 * lazy service can exit between calls.
 */
interface ICpuLoad {
    /** Current counters. */
    CpuTimes getCpuTimes();
}
