package com.lumapro.camera.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager

/**
 * Pure hardware gyroscope/rotation-vector spirit level (like iOS Camera's subtle horizontal level line).
 * Zero fake AI heuristics.
 */
class HorizonLevelSensor(
    context: Context,
    private val onRollDegChanged: (Float) -> Unit,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.CAMERA_SERVICE)?.let {
        context.getSystemService(Context.SENSOR_SERVICE) as SensorManager
    }
    private val rotSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val rotMatrix = FloatArray(9)
    private val angles = FloatArray(3)
    private var smoothRoll = 0f

    fun start() {
        rotSensor?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type != Sensor.TYPE_ROTATION_VECTOR) return
        SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
        SensorManager.getOrientation(rotMatrix, angles)
        val rollDeg = Math.toDegrees(angles[2].toDouble()).toFloat()
        smoothRoll += (rollDeg - smoothRoll) * 0.25f
        onRollDegChanged(smoothRoll)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
