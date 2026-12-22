package io.arhome.app

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2

/**
 * Where the back camera points according to gyroscope and accelerometer. It works in the dark and in front of a
 * plain wall, but it only knows about turning: position cannot be obtained from these sensors for long.
 */
class Motion(context: Context) : SensorEventListener {
    /** [yaw] radians, growing to the right from an arbitrary start; [pitch] degrees, up positive. */
    class View(val timestampNs: Long, val yaw: Double, val pitch: Double)

    private val manager = context.getSystemService(SensorManager::class.java)
    private val sensor: Sensor? = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
    private val recent = ArrayDeque<View>()
    val available get() = sensor != null

    fun start() { sensor?.let { manager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) } }
    fun stop() { manager.unregisterListener(this); synchronized(recent) { recent.clear() } }

    /** View at the time of a camera image, or the latest one when both clocks have nothing in common. */
    fun at(timestampNs: Long): View? = synchronized(recent) {
        val near = recent.minByOrNull { abs(it.timestampNs - timestampNs) } ?: return null
        if (abs(near.timestampNs - timestampNs) < 100_000_000L) near else recent.last
    }

    override fun onSensorChanged(event: SensorEvent) {
        val r = FloatArray(9); SensorManager.getRotationMatrixFromVector(r, event.values)
        val view = of(event.timestamp, r)
        synchronized(recent) { recent.addLast(view); while (recent.size > 60) recent.removeFirst() }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        /** The camera looks along -Z of the phone. Sensor axes: Z up, Y the arbitrary start, X to its right. */
        fun of(timestampNs: Long, worldFromDevice: FloatArray) = View(timestampNs, atan2(-worldFromDevice[2].toDouble(), -worldFromDevice[5].toDouble()),
            Math.toDegrees(asin((-worldFromDevice[8]).toDouble().coerceIn(-1.0, 1.0))))
    }
}
