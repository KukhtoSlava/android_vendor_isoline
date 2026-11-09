# Isoline Device Monitor

`IsolineMonitor` is the platform-signed, system-ext Compose UI for Isoline ROM device health. The
activity has no launcher entry; Settings and SystemUI open the exported
`org.isoline.monitor.action.MONITOR` action with the `DEFAULT` category, restricted to this package
(`setPackage`), so no other app can claim the action.

The whole subsystem (UI, sampling, storage, live mode, CPU load service, SELinux) is described in
`docs/monitor.md`; the step-by-step history is in `docs/steps/08` to `11`.

## Collection

While the device is awake, an inexact non-wakeup elapsed-realtime alarm collects one sample about
every five minutes. The receiver re-arms the one-shot alarm after each sample. Doze may defer an
alarm, and suspend produces deliberate gaps: the monitor never wakes the device to collect data.
Collection is scheduled after credential unlock by `BOOT_COMPLETED`, after app replacement, and
whenever the process starts.

Each sample contains CPU and battery temperatures, CPU load, memory/swap use, and current CPU
cluster frequencies. Live samples additionally contain uptime, battery level/current, and cluster
maximum frequencies. CPU thermal data comes from `IThermalService`, memory
from `/proc/meminfo`, and frequencies from the dynamically discovered cpufreq policy directories.
Failures are represented by SQL `NULL` values and logged once instead of crashing collection.

CPU load needs `/proc/stat`, which app domains (`platform_app` included) may not read. The lazy
native service `isoline.cpuload` (`vendor/isoline/cpuload`) returns the raw counters; the app keeps
the previous reading and computes the load. Background samples compare with the previous background
sample (kept with the boot count, so a reading from another boot is ignored); live samples compare
with the previous live sample if it is at most 5 seconds old. The service is obtained with
`ServiceManager.waitForService()` (Java `getService()` never starts a lazy service), one lookup at a
time with a 2-second timeout.

Samples are written immediately to the WAL-enabled credential-encrypted `monitor.db`; rows older
than seven days are deleted on each insert. The UI charts stored CPU temperatures. Its current
temperature and frequencies use the same live service as SystemUI and Settings without storing
those fast samples.

## Live mode

The exported `MonitorService` handles the explicit
`org.isoline.monitor.action.BIND_MONITOR` action. Access requires the signature permission
`org.isoline.monitor.permission.ACCESS_MONITOR`; the platform-signed SystemUI and Settings clients
request it. The Binder types live in the shared `isoline-monitor-aidl` library under
`vendor/isoline/monitor/aidl`.

The first registered listener starts a background one-second sampler. A `RemoteCallbackList`
removes dead clients, and sampling stops after the last unregister or callback death. Fast live
samples are never written to SQLite. `getLatest()` returns a live sample younger than two seconds,
or collects a new non-persisted sample. Registration, unregistration, and callback death log the
current listener count with the `IsolineMonitor` tag.

SystemUI collects only while the corresponding QQS/QS content is listening. The Settings homepage
card binds only while its lifecycle is resumed, and the monitor activity binds between
`onResume()` and `onPause()`. The activity reloads persisted chart history every 30 seconds.

## Userdebug testing

The receiver is not exported. Only root (`adb root` on a userdebug build) can explicitly target it
to store a sample; on a user build this is not possible by design:

```sh
adb root
adb shell am broadcast -a org.isoline.monitor.action.SAMPLE_NOW \
  -n org.isoline.monitor/.MonitorReceiver
adb shell logcat -d -s IsolineMonitor:I
```

Inspect the database and SELinux domain:

```sh
adb shell sqlite3 /data/user/0/org.isoline.monitor/databases/monitor.db \
  'SELECT * FROM samples ORDER BY time_ms DESC LIMIT 5;'
adb shell ps -AZ | grep org.isoline.monitor
```

The app runs in the standard `platform_app` domain. Review `avc: denied` logs on the
target device because vendor kernels may give cpufreq nodes more specific labels than the platform
`sysfs_devices_system_cpu` label.
