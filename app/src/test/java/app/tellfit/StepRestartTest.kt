package app.tellfit

import android.Manifest
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.os.SystemClock
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import java.time.Duration

/** Eigene Klasse, eigene JVM: Hier hat noch niemand den Store geladen, wie in einem Prozess, den Android nur für den Dienst startet. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class StepRestartTest {
    @Test
    fun theServiceCountsWhenAndroidRestartsItWithoutTheApp() {
        val app = RuntimeEnvironment.getApplication()
        val sensor = ShadowSensor.newInstance(Sensor.TYPE_STEP_COUNTER)
        val sensors = shadowOf(app.getSystemService(SensorManager::class.java)).apply { addSensor(sensor) }
        shadowOf(app).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        Agent.prefs(app).edit().putBoolean("steps_on", true).commit()
        fun counter(n: Int) = sensors.sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(sensor).setTimestamp(SystemClock.elapsedRealtimeNanos()).setValues(floatArrayOf(n.toFloat())).build())

        val service = Robolectric.buildService(StepService::class.java, null).create().startCommand(0, 1) // null: so ruft Android nach dem Beenden wieder auf
        assertFalse("Dienst gibt auf", shadowOf(service.get()).isStoppedBySelf)
        counter(1_000); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        counter(1_250); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(2))
        assertEquals(250, Store.list("steps").single().getInt("steps"))
    }
}
