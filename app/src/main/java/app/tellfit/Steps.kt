package app.tellfit

import android.Manifest
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.TreeMap

/** So viele Schritte am Tag nimmt der Store höchstens an. */
const val MAX_STEPS_A_DAY = 200_000

/** Schrittlänge in Metern, ein Mittelwert für Erwachsene: Die Körpergröße kennt die App nicht. */
private const val STRIDE = 0.7

/** Ein Stand des Schrittsensors: [counter] Schritte seit dem Einschalten Nummer [boot], gemessen um [at] (Uhrzeit in Millisekunden). */
data class Reading(val counter: Long, val boot: Int, val at: Long)

private fun day(ms: Long): LocalDate = Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate()

/** So lange darf der Dienst ausgefallen sein, damit die Schritte dazwischen trotz Tageswechsel noch bei heute landen. */
private const val MAX_GAP = 12 * 3_600_000L

/**
 * Wie viele Schritte von [last] bis [now] dazukamen. [bootAt]: wann das Handy zuletzt eingeschaltet wurde.
 * [seamless]: Der Dienst lief dazwischen durch. Sonst zählt nur, was von heute oder aus der letzten Nacht ist: Nach Tagen ohne Dienst stünden alle Schritte bei heute.
 */
fun newSteps(last: Reading?, now: Reading, bootAt: Long, seamless: Boolean): Int {
    if (last == null) return 0 // gerade erst eingeschaltet
    val rebooted = last.boot != now.boot
    // Der Sensor fängt nach jedem Neustart bei 0 an, auf manchen Handys auch, wenn ihm eine Weile niemand zuhörte.
    // Nur wenig kleiner ist dagegen ein veralteter Stand: Den ganz zu zählen ergäbe Tausende Schritte zu viel
    val n = if (rebooted || now.counter < last.counter / 2) now.counter else now.counter - last.counter
    val since = if (rebooted) bootAt else last.at
    return if (seamless || day(since) == day(now.at) || now.at - since <= MAX_GAP) n.coerceIn(0L, MAX_STEPS_A_DAY.toLong()).toInt() else 0
}

/** Gezählte Schritte an [day]; null: keine. */
fun stepsOn(steps: List<JSONObject>, day: LocalDate): Int? = steps.find { it.optString("date") == "$day" }?.optInt("steps")

fun stepKm(steps: Int): Double = steps * STRIDE / 1000

/** Energie für [steps] Schritte in normalem Tempo (5 km/h). */
fun stepKcal(steps: Int, kg: Double): Double = kcal(Sport.WALK, stepKm(steps) * 1000, stepKm(steps) / 5 * 60, kg)

/** Der Schrittzähler für den ganzen Tag: an oder aus, und was er dafür braucht. */
object Steps {
    /** Der Nutzer will ihn. Ob er wirklich zählt, hängt auch an [allowed]. */
    var on by mutableStateOf(false)
        private set

    fun sensor(ctx: Context): Sensor? = ctx.getSystemService(SensorManager::class.java).getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.ACTIVITY_RECOGNITION) == PackageManager.PERMISSION_GRANTED

    /** Startet oder beendet den Dienst, wie es eingestellt ist. */
    fun sync(ctx: Context) {
        on = Agent.prefs(ctx).getBoolean("steps_on", false)
        val service = Intent(ctx, StepService::class.java)
        val alarms = ctx.getSystemService(AlarmManager::class.java)
        val check = PendingIntent.getBroadcast(ctx, 1, Intent(ctx, AlarmReceiver::class.java), PendingIntent.FLAG_IMMUTABLE)
        // Manche Hersteller beenden auch Vordergrunddienste. Alle halbe Stunde nachsehen, ohne das Handy dafür zu wecken
        if (on) alarms.setInexactRepeating(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + AlarmManager.INTERVAL_HALF_HOUR, AlarmManager.INTERVAL_HALF_HOUR, check)
        else alarms.cancel(check)
        if (!on) ctx.stopService(service)
        // Aus dem Hintergrund kann Android den Start verbieten: Dann zählt er ab dem nächsten Öffnen weiter
        else if (allowed(ctx) && sensor(ctx) != null) runCatching { ctx.startForegroundService(service) }
    }

    /** Android darf den Schrittzähler nicht zum Stromsparen beenden und lässt ihn auch aus dem Hintergrund wieder starten. */
    fun unrestricted(ctx: Context) = ctx.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(ctx.packageName)

    fun switch(ctx: Context, on: Boolean) {
        // Den letzten Stand vergessen: Was ohne den Schrittzähler gelaufen wurde, zählt später nicht mit
        Agent.prefs(ctx).edit().putBoolean("steps_on", on).remove("steps_counter").remove("steps_boot").remove("steps_at").apply()
        sync(ctx)
    }

    fun last(ctx: Context): Reading? = Agent.prefs(ctx).run {
        if (!contains("steps_at")) return null
        Reading(getLong("steps_counter", 0), getInt("steps_boot", 0), getLong("steps_at", 0))
    }

    fun remember(ctx: Context, r: Reading) =
        Agent.prefs(ctx).edit().putLong("steps_counter", r.counter).putInt("steps_boot", r.boot).putLong("steps_at", r.at).apply()
}

/**
 * Zählt Schritte im Hintergrund, ohne den Prozessor wach zu halten: Das Zählen übernimmt der Sensor-Chip, er sammelt und meldet sich nur alle paar Minuten.
 * Ohne Vordergrunddienst bekäme die App seit Android 9 im Hintergrund nichts vom Sensor.
 */
class StepService : Service(), SensorEventListener {
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val handler = Handler(Looper.getMainLooper())
    private var listening = false
    private var last: Reading? = null
    private var seamless = false
    private var stamp = 0L // Zeitstempel des letzten Stands
    /** Gezählt, aber noch nicht gespeichert. */
    private val pending = TreeMap<LocalDate, Int>()
    private var writing = false

    override fun onBind(intent: Intent?) = null
    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    /** Nach dem Beenden der App startet Android nur den Dienst neu: Er muss die Daten selbst laden. */
    override fun onCreate() {
        super.onCreate()
        initApp(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_HEALTH) else startForeground(NOTE, note())
        } catch (e: Exception) { // von Android selbst neu gestartet, aber gerade nicht erlaubt
            Log.w("Tellfit", "Schrittzähler", e)
            stopSelf()
            return START_NOT_STICKY
        }
        if (!listening) {
            last = Steps.last(this)
            listening = sensors.registerListener(this, Steps.sensor(this), SensorManager.SENSOR_DELAY_NORMAL, LATENCY)
        }
        sensors.flush(this)
        handler.removeCallbacks(live)
        handler.post(live)
        return START_STICKY
    }

    /** Zweiter Zuhörer ohne Sammeln: Nicht jeder Sensor gibt Gesammeltes auf Wunsch sofort her. */
    private val direct = object : SensorEventListener {
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        override fun onSensorChanged(e: SensorEvent) = this@StepService.onSensorChanged(e)
    }
    private var watched = false

    /** Solange der Nutzer zusieht, kommt jeder Schritt gleich an. */
    private val live = object : Runnable {
        override fun run() {
            if (watched != MainActivity.visible) {
                watched = MainActivity.visible
                if (watched) sensors.registerListener(direct, Steps.sensor(this@StepService), SensorManager.SENSOR_DELAY_NORMAL) else sensors.unregisterListener(direct)
            }
            if (!watched) return
            sensors.flush(this@StepService)
            handler.postDelayed(this, 2_000)
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        if (e.timestamp < stamp) return // gesammelt, [direct] war schneller: Der neuere Stand enthält diese Schritte schon
        stamp = e.timestamp
        // Gesammelte Schritte kommen verspätet an: Es zählt, wann sie gemacht wurden. Manche Sensoren stempeln mit einer anderen Uhr
        val age = (SystemClock.elapsedRealtimeNanos() - e.timestamp) / 1_000_000
        val at = System.currentTimeMillis() - if (age in 0..DAY_MS) age else 0
        count(e.values[0].toLong(), at)
    }

    private fun count(counter: Long, at: Long) {
        val now = Reading(counter, Settings.Global.getInt(contentResolver, Settings.Global.BOOT_COUNT, 0), at)
        val n = newSteps(last, now, System.currentTimeMillis() - SystemClock.elapsedRealtime(), seamless)
        if (n > 0) pending.merge(day(at), n, Int::plus)
        last = now
        seamless = true
        // Gesammeltes kommt in einem Schwung: zusammen speichern
        if (!writing) { writing = true; handler.postDelayed(::write, 1_000) }
    }

    private fun write() {
        writing = false
        if (!Steps.on) return // eben ausgeschaltet
        try {
            val news = pending.isNotEmpty()
            while (pending.isNotEmpty()) {
                val (day, n) = pending.firstEntry()!!
                Store.add("steps", JSONObject().put("date", "$day").put("steps", ((stepsOn(Store.list("steps"), day) ?: 0) + n).coerceAtMost(MAX_STEPS_A_DAY)))
                pending.remove(day)
            }
            if (news && listening) getSystemService(NotificationManager::class.java).notify(NOTE, note())
            last?.let { Steps.remember(this, it) }
        } catch (e: Exception) { Log.w("Tellfit", "Schritte nicht gespeichert", e) } // z. B. Speicher voll: beim nächsten Mal
    }

    private fun note(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("schritte", tr("Schrittzähler", "Step counter"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val n = stepsOn(Store.list("steps"), LocalDate.now()) ?: 0
        return Notification.Builder(this, "schritte").setSmallIcon(R.drawable.ic_steps).setContentTitle(tr("${num(n.toDouble())} Schritte heute", "${num(n.toDouble())} steps today")).setOnlyAlertOnce(true)
            .setContentIntent(PendingIntent.getActivity(this, NOTE, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)).build()
    }

    override fun onDestroy() {
        sensors.unregisterListener(this)
        sensors.unregisterListener(direct)
        listening = false // [write] darf die Benachrichtigung nicht wieder zeigen
        handler.removeCallbacksAndMessages(null)
        write()
    }

    private companion object {
        const val NOTE = -2
        const val DAY_MS = 86_400_000L
        /** So lange darf der Sensor sammeln, in Mikrosekunden: fünf Minuten. */
        const val LATENCY = 300_000_000
    }
}
