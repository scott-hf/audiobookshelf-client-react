package com.hellofriend.shelfdroid.managers

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.core.content.ContextCompat

/**
 * Android-facing shell for the sleep timer's "the listener is still awake" signals: an
 * accelerometer shake and screen-on / user-present broadcasts both call [onActivity]. Listeners are
 * registered only between [start] and [stop] (i.e. while a timer runs), per option.
 */
class SleepTimerResetWatcher(private val context: Context, private val onActivity: () -> Unit) {
    private var sensorManager: SensorManager? = null
    private var shakeListener: SensorEventListener? = null
    private var screenReceiver: BroadcastReceiver? = null

    fun start(options: SleepTimerOptions) {
        stop()
        if (options.shakeReset) registerShake()
        if (options.activityReset) registerScreen()
    }

    fun stop() {
        shakeListener?.let { sensorManager?.unregisterListener(it) }
        shakeListener = null
        sensorManager = null
        screenReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        screenReceiver = null
    }

    private fun registerShake() {
        val manager = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        val accelerometer = manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        val detector = ShakeDetector()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (detector.onSample(event.values[0], event.values[1], event.values[2])) onActivity()
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        manager.registerListener(listener, accelerometer, SensorManager.SENSOR_DELAY_UI)
        sensorManager = manager
        shakeListener = listener
    }

    private fun registerScreen() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) = onActivity()
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        screenReceiver = receiver
    }
}
