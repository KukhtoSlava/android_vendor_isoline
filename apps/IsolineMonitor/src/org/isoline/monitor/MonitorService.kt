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

package org.isoline.monitor

import android.app.Service
import android.content.Intent
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.RemoteCallbackList
import android.os.SystemClock
import android.util.Log

class MonitorService : Service() {
    private lateinit var samplerThread: HandlerThread
    private lateinit var samplerHandler: Handler

    @Volatile private var latestLiveSample: MonitorSample? = null
    @Volatile private var sampling = false

    private val listeners =
        object : RemoteCallbackList<IIsolineMonitorListener>() {
            override fun onCallbackDied(callback: IIsolineMonitorListener) {
                samplerHandler.post { updateSampling("death") }
            }
        }

    private val sampleRunnable =
        object : Runnable {
            override fun run() {
                if (!sampling || listeners.registeredCallbackCount == 0) return
                val sample = collectSample().also { latestLiveSample = it }
                val count = listeners.beginBroadcast()
                try {
                    for (index in 0 until count) {
                        try {
                            listeners.getBroadcastItem(index).onSample(sample)
                        } catch (exception: Exception) {
                            Log.w(MonitorLog.TAG, "Unable to deliver live sample", exception)
                        }
                    }
                } finally {
                    listeners.finishBroadcast()
                }
                if (sampling && listeners.registeredCallbackCount > 0) {
                    samplerHandler.postDelayed(this, LIVE_INTERVAL_MS)
                }
            }
        }

    private val binder =
        object : IIsolineMonitor.Stub() {
            override fun getLatest(): MonitorSample {
                val cached = latestLiveSample
                return if (
                    cached != null && SystemClock.elapsedRealtime() - cached.uptimeMs < FRESH_MS
                ) {
                    cached
                } else {
                    collectSample()
                }
            }

            override fun registerListener(listener: IIsolineMonitorListener) {
                listeners.register(listener)
                samplerHandler.post {
                    // A new listener gets the last live sample right away instead of waiting
                    // for the next tick (the first tick of a new session runs immediately).
                    latestLiveSample?.let { sample ->
                        try {
                            listener.onSample(sample)
                        } catch (exception: Exception) {
                            Log.w(MonitorLog.TAG, "Unable to deliver last sample", exception)
                        }
                    }
                    updateSampling("register")
                }
            }

            override fun unregisterListener(listener: IIsolineMonitorListener) {
                listeners.unregister(listener)
                samplerHandler.post { updateSampling("unregister") }
            }
        }

    override fun onCreate() {
        super.onCreate()
        samplerThread = HandlerThread("IsolineMonitorLive")
        samplerThread.start()
        samplerHandler = Handler(samplerThread.looper)
    }

    override fun onBind(intent: Intent): IBinder? =
        if (intent.action == ACTION_BIND_MONITOR) binder else null

    override fun onDestroy() {
        sampling = false
        samplerHandler.removeCallbacksAndMessages(null)
        listeners.kill()
        samplerThread.quitSafely()
        super.onDestroy()
    }

    private fun updateSampling(reason: String) {
        val count = listeners.registeredCallbackCount
        Log.i(MonitorLog.TAG, "live listeners=$count ($reason)")
        if (count > 0 && !sampling) {
            sampling = true
            samplerHandler.post(sampleRunnable)
        } else if (count == 0 && sampling) {
            sampling = false
            samplerHandler.removeCallbacks(sampleRunnable)
        }
    }

    private fun collectSample(): MonitorSample {
        val sample = SampleCollector.collect(applicationContext, persistCpuSnapshot = false)
        OverheatNotifier.onSample(applicationContext, sample.cpuTemperatureC)
        return sample.toMonitorSample()
    }

    private fun DeviceSample.toMonitorSample(): MonitorSample =
        MonitorSample().also { result ->
            val prime = clusters.firstOrNull { it.name == ClusterName.PRIME }
            val big = clusters.firstOrNull { it.name == ClusterName.BIG }
            val little = clusters.firstOrNull { it.name == ClusterName.LITTLE }
            result.timeMs = timeMs
            result.uptimeMs = elapsedMs
            result.cpuTemperatureC = cpuTemperatureC.toFloat()
            result.cpuLoadPercent = cpuLoadPercent.toFloat()
            result.batteryTemperatureC = batteryTemperatureC.toFloat()
            result.batteryLevelPercent = batteryLevelPercent
            result.batteryCurrentA = batteryCurrentA.toFloat()
            result.memoryUsedGb = memoryUsedGb.toFloat()
            result.memoryTotalGb = memoryTotalGb.toFloat()
            result.swapUsedGb = swapUsedGb.toFloat()
            result.primeKhz = prime?.currentKhz ?: -1L
            result.primeMaxKhz = prime?.maximumKhz ?: -1L
            result.bigKhz = big?.currentKhz ?: -1L
            result.bigMaxKhz = big?.maximumKhz ?: -1L
            result.littleKhz = little?.currentKhz ?: -1L
            result.littleMaxKhz = little?.maximumKhz ?: -1L
        }

    private companion object {
        const val ACTION_BIND_MONITOR = "org.isoline.monitor.action.BIND_MONITOR"
        const val LIVE_INTERVAL_MS = 1_000L
        const val FRESH_MS = 2_000L
    }
}
