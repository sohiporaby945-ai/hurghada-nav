package com.hurghadanav.app.util

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs

/**
 * Lightweight foreground-only compass for rotating the map arrow when stationary or slow (< 6 km/h).
 * - Uses SENSOR_DELAY_UI (~15Hz) + 3-degree deadband so the screen is NOT redrawn unnecessarily.
 * - Automatically stopped in onPause() and Power-Save mode -> 0% background battery drain.
 */
class CompassHelper(
    context: Context,
    private val onHeadingChanged: (Float) -> Unit
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val rotMatrix = FloatArray(9)
    private val remappedMatrix = FloatArray(9)
    private val orientation = FloatArray(3)

    private var lastGravity: FloatArray? = null
    private var lastGeomagnetic: FloatArray? = null

    private var smoothedHeading: Float = -1f
    private var lastEmittedHeading: Float = -1f
    private var running = false

    fun start() {
        if (running) return
        val rotVec = sensorManager.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
        if (rotVec != null) {
            sensorManager.registerListener(this, rotVec, SensorManager.SENSOR_DELAY_UI)
            running = true
            return
        }
        // Fallback for budget phones without hardware rotation vector
        val acc = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val mag = sensorManager.getDefaultSensor(Sensor.TYPE_MAGNETIC_FIELD)
        if (acc != null && mag != null) {
            sensorManager.registerListener(this, acc, SensorManager.SENSOR_DELAY_UI)
            sensorManager.registerListener(this, mag, SensorManager.SENSOR_DELAY_UI)
            running = true
        }
    }

    fun stop() {
        if (!running) return
        sensorManager.unregisterListener(this)
        running = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        val rawDeg: Float = when (event.sensor.type) {
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                computeAzimuthFromMatrix(rotMatrix)
            }
            Sensor.TYPE_ACCELEROMETER -> {
                lastGravity = event.values.clone()
                computeFallbackAzimuth() ?: return
            }
            Sensor.TYPE_MAGNETIC_FIELD -> {
                lastGeomagnetic = event.values.clone()
                computeFallbackAzimuth() ?: return
            }
            else -> return
        }

        // Smooth circular low-pass filter to prevent jittery needle
        if (smoothedHeading < 0f) {
            smoothedHeading = rawDeg
        } else {
            val delta = GeoMath.angleDelta(smoothedHeading, rawDeg)
            smoothedHeading = (smoothedHeading + delta * 0.22f + 360f) % 360f
        }

        // Only trigger UI redraw when heading actually changes by >= 3 degrees
        if (lastEmittedHeading < 0f || abs(GeoMath.angleDelta(lastEmittedHeading, smoothedHeading)) >= 3f) {
            lastEmittedHeading = smoothedHeading
            onHeadingChanged(smoothedHeading)
        }
    }

    private fun computeFallbackAzimuth(): Float? {
        val g = lastGravity ?: return null
        val m = lastGeomagnetic ?: return null
        if (!SensorManager.getRotationMatrix(rotMatrix, null, g, m)) return null
        return computeAzimuthFromMatrix(rotMatrix)
    }

    private fun computeAzimuthFromMatrix(matrix: FloatArray): Float {
        // Handle both flat-in-hand and upright-on-motorcycle-mount orientations cleanly
        val pitchZ = matrix[8] // cos(tilt): close to 0 when phone is upright on handlebar mount
        val targetMatrix = if (abs(pitchZ) < 0.55f) {
            SensorManager.remapCoordinateSystem(
                matrix,
                SensorManager.AXIS_X,
                SensorManager.AXIS_Z,
                remappedMatrix
            )
            remappedMatrix
        } else {
            matrix
        }
        SensorManager.getOrientation(targetMatrix, orientation)
        var deg = Math.toDegrees(orientation[0].toDouble()).toFloat()
        if (deg < 0f) deg += 360f
        return deg
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
