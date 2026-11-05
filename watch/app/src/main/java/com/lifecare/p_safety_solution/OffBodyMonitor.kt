package com.lifecare.p_safety_solution

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Handler
import android.os.Looper
import android.util.Log

/**
 * Whether the watch is on the wrist, from Android's standard low-latency off-body sensor
 * ([Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT]). The Samsung Health Sensor SDK has no wear signal at
 * all (no tracker type or field for it -- its HR status -3 "detached" only appears while Auto HR
 * happens to be measuring), and Samsung's own low-power variant needs the signature|privileged
 * `com.samsung.permission.SSENSOR`, which a third-party app can't be granted. This standard sensor
 * needs no permission (confirmed on SM-L325N: "Samsung Offbody Detector", perm n/a), so it also
 * works in a Play Store release.
 *
 * Raw events flap: a loosely worn or handled watch was seen flipping 0/1 every few seconds to
 * tens of seconds. So a change only counts once it has held for [ON_CONFIRM_MS] (back on the
 * wrist) or [OFF_CONFIRM_MS] (taken off) -- off is held longer on purpose, since a false "미착용"
 * on a worker who IS wearing the watch is the costlier mistake. The very first event is applied at
 * once so the phone learns the starting state without a delay.
 *
 * All callbacks arrive on the main thread.
 */
class OffBodyMonitor(context: Context, private val onChange: (worn: Boolean) -> Unit) : SensorEventListener {

    private val sensorManager = context.applicationContext.getSystemService(SensorManager::class.java)
    private val handler = Handler(Looper.getMainLooper())

    /** Debounced state; null until the first sensor event. */
    @Volatile
    var worn: Boolean? = null
        private set

    private var pending: Boolean? = null
    private var started = false

    private val confirmRunnable = Runnable {
        val next = pending ?: return@Runnable
        pending = null
        apply(next)
    }

    /** Returns false if this watch has no off-body sensor (then [worn] just stays null). */
    fun start(): Boolean {
        if (started) return true
        val sensor = sensorManager?.getDefaultSensor(Sensor.TYPE_LOW_LATENCY_OFFBODY_DETECT)
        if (sensor == null) {
            Log.w(TAG, "no off-body sensor on this watch")
            return false
        }
        started = sensorManager.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)
        return started
    }

    fun stop() {
        handler.removeCallbacks(confirmRunnable)
        pending = null
        if (started) sensorManager?.unregisterListener(this)
        started = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        // 1.0 = on body, 0.0 = off body.
        val raw = event.values.firstOrNull()?.let { it != 0f } ?: return
        val current = worn
        when {
            current == null -> apply(raw)
            raw == current -> {
                // Flickered back to the confirmed state before the change could confirm.
                handler.removeCallbacks(confirmRunnable)
                pending = null
            }
            raw == pending -> Unit // already waiting on this change
            else -> {
                pending = raw
                handler.removeCallbacks(confirmRunnable)
                handler.postDelayed(confirmRunnable, if (raw) ON_CONFIRM_MS else OFF_CONFIRM_MS)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    private fun apply(value: Boolean) {
        if (worn == value) return
        worn = value
        try {
            onChange(value)
        } catch (e: Exception) {
            Log.w(TAG, "onChange failed", e)
        }
    }

    private companion object {
        const val TAG = "OffBodyMonitor"
        const val ON_CONFIRM_MS = 5_000L
        const val OFF_CONFIRM_MS = 15_000L
    }
}
