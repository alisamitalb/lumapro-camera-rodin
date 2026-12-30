package com.lumapro.camera.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Dual-axis hardware gyroscope/rotation-vector spirit level + tripod stability detector.
 *
 * - Emits smoothed roll & pitch (degrees) for the flagship dual-axis electronic horizon leveler.
 * - Tracks angular-velocity RMS from TYPE_GYROSCOPE to distinguish handheld vs mounted/tripod.
 */
class HorizonLevelSensor(
    context: Context,
    private val onAttitudeChanged: (rollDeg: Float, pitchDeg: Float, isTripodStable: Boolean) -> Unit,
) : SensorEventListener {

    private val sensorManager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
    private val rotSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)
    private val gyroSensor = sensorManager?.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val rotMatrix = FloatArray(9)
    private val angles = FloatArray(3)

    private var smoothRoll = 0f
    private var smoothPitch = 0f
    private var smoothGyroMag = 1f
    private var stableSinceMs = 0L
    private var tripodStable = false
    private var lastEmitMs = 0L

    fun start() {
        rotSensor?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        gyroSensor?.let { sensorManager?.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
    }

    fun stop() {
        sensorManager?.unregisterListener(this)
        stableSinceMs = 0L
        tripodStable = false
    }

    override fun onSensorChanged(event: SensorEvent) {
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val gx = event.values[0]
                val gy = event.values[1]
                val gz = event.values[2]
                val mag = sqrt(gx * gx + gy * gy + gz * gz)
                smoothGyroMag += (mag - smoothGyroMag) * 0.20f
                val now = System.currentTimeMillis()
                if (smoothGyroMag < 0.020f) {
                    if (stableSinceMs == 0L) stableSinceMs = now
                    tripodStable = (now - stableSinceMs) >= 1400L
                } else {
                    stableSinceMs = 0L
                    tripodStable = false
                }
            }
            Sensor.TYPE_ROTATION_VECTOR -> {
                SensorManager.getRotationMatrixFromVector(rotMatrix, event.values)
                SensorManager.getOrientation(rotMatrix, angles)
                // Pitch around X (tilt forward/back from vertical ~ -90 deg when held upright)
                val pitchFromVertical = Math.toDegrees(angles[1].toDouble()).toFloat() + 90f
                val rollDeg = Math.toDegrees(angles[2].toDouble()).toFloat()
                smoothRoll += (rollDeg - smoothRoll) * 0.24f
                smoothPitch += (pitchFromVertical - smoothPitch) * 0.24f
                val now = System.currentTimeMillis()
                if (now - lastEmitMs >= 33L || abs(rollDeg) < 1.5f) {
                    lastEmitMs = now
                    onAttitudeChanged(smoothRoll, smoothPitch, tripodStable)
                }
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
}
