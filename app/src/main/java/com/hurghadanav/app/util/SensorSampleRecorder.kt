package com.hurghadanav.app.util

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

class SensorSampleRecorder(context: Context) : SensorEventListener {
    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    private val outFile = File(context.filesDir, "bump_samples.jsonl")

    private val maxSamples = 50
    private val ringBuffer = ArrayDeque<String>(maxSamples + 4)
    private var running = false

    fun start() {
        if (running) return
        val linAcc = sensorManager.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val gyro = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        linAcc?.let { sensorManager.registerListener(this, it, 50_000) }
        gyro?.let { sensorManager.registerListener(this, it, 50_000) }
        running = true
    }

    fun stop() {
        if (!running) return
        sensorManager.unregisterListener(this)
        ringBuffer.clear()
        running = false
    }

    fun saveSnapshotForBump(lat: Double, lon: Double, speedKmh: Float) {
        if (!running || ringBuffer.isEmpty()) return
        try {
            val copy = synchronized(ringBuffer) { ringBuffer.toList() }
            val obj = JSONObject().apply {
                put("ts", System.currentTimeMillis())
                put("lat", lat)
                put("lon", lon)
                put("speedKmh", speedKmh.toDouble())
                put("samples", JSONArray(copy))
            }
            outFile.appendText(obj.toString() + "\n")
        } catch (_: Exception) { }
    }

    override fun onSensorChanged(event: SensorEvent) {
        val tag = if (event.sensor.type == Sensor.TYPE_GYROSCOPE) "G" else "A"
        val entry = "$tag:${"%.2f".format(event.values[0])},${"%.2f".format(event.values[1])},${"%.2f".format(event.values[2])}"
        synchronized(ringBuffer) {
            if (ringBuffer.size >= maxSamples) ringBuffer.removeFirst()
            ringBuffer.addLast(entry)
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
