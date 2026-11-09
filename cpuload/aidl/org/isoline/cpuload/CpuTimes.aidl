package org.isoline.cpuload;

/**
 * Aggregate CPU time counters from the "cpu" line of /proc/stat, in clock ticks.
 * Load over an interval = 1 - (idle delta / total delta).
 */
parcelable CpuTimes {
    /** Sum of all counters (user, nice, system, idle, iowait, irq, softirq, steal). */
    long totalTicks;
    /** idle + iowait. */
    long idleTicks;
}
