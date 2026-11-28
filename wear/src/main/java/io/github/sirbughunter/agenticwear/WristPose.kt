package io.github.sirbughunter.agenticwear

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock

/**
 * Decides whether the wrist is raised to read the Watch, from the accelerometer's z axis (gravity along the screen
 * normal). Face up or tilted toward the eyes reads clearly positive; an arm hanging down or a face pointing away
 * reads near zero or negative. Hysteresis and short dwell times keep brief tilts from flipping the state.
 */
internal class WristPoseDetector(
    private val lowerBelow: Float = 2.0f,
    private val raiseAbove: Float = 3.5f,
    private val lowerAfterMillis: Long = 1_000L,
    private val raiseAfterMillis: Long = 250L,
    private val smoothing: Float = 0.6f,
) {
    var raised: Boolean = true
        private set
    private var filtered = Float.NaN
    private var pendingSince = -1L

    /** Feeds one z sample in m/s². Returns true when [raised] changed. */
    fun onSample(z: Float, nowMillis: Long): Boolean {
        filtered = if (filtered.isNaN()) z else smoothing * filtered + (1f - smoothing) * z
        val crossing = if (raised) filtered < lowerBelow else filtered > raiseAbove
        if (!crossing) {
            pendingSince = -1L
            return false
        }
        if (pendingSince < 0L) pendingSince = nowMillis
        if (nowMillis - pendingSince < (if (raised) lowerAfterMillis else raiseAfterMillis)) return false
        raised = !raised
        pendingSince = -1L
        return true
    }

    /** Starts from "raised" again, for example when the screen is touched or monitoring restarts. */
    fun reset() {
        raised = true
        filtered = Float.NaN
        pendingSince = -1L
    }
}

/** Runs the detector on the accelerometer only while a chat is open, and reports each change of pose. */
internal class WristPoseMonitor(context: Context, private val onChange: (raised: Boolean) -> Unit) : SensorEventListener {
    private val manager: SensorManager? = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = manager?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
    private val detector = WristPoseDetector()
    private var started = false

    fun start() {
        if (started || sensor == null) return
        detector.reset()
        started = manager?.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL) == true
    }

    fun stop() {
        if (!started) return
        manager?.unregisterListener(this)
        started = false
        detector.reset()
    }

    /** A touch proves the screen is being read, whatever the arm is doing. */
    fun markRaised() = detector.reset()

    override fun onSensorChanged(event: SensorEvent) {
        if (event.values.size > 2 && detector.onSample(event.values[2], SystemClock.elapsedRealtime())) onChange(detector.raised)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
}
