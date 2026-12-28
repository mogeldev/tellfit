package app.tellfit

import android.Manifest
import android.annotation.SuppressLint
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
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.AtomicFile
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt

/** Was sich live aufzeichnen lässt. [maxSpeed] in m/s: Schneller war es ein Sprung im GPS. Die Konstanten stehen in der Sicherung der Aufzeichnung: nicht umbenennen. */
enum class Sport(private val de: String, private val en: String, val maxSpeed: Double) {
    WALK("Gehen", "Walking", 12.0), RUN("Laufen", "Running", 12.0), HIKE("Wandern", "Hiking", 12.0), BIKE("Radfahren", "Cycling", 30.0);

    val title get() = tr(de, en)
}

// ---------- Kalorien ----------

/** Gewicht für die Kalorien, solange der Nutzer keines eingetragen hat. */
const val DEFAULT_WEIGHT = 75.0

/** Zuletzt eingetragenes Körpergewicht in kg. */
fun bodyWeight(): Double? = weights(Store.list("weight")).lastOrNull()?.second

/** Radfahren laut Compendium of Physical Activities: km/h und das Vielfache des Ruheumsatzes (MET). Dazwischen linear, sonst spränge die Anzeige. */
private val CYCLING = listOf(9.0 to 3.5, 15.0 to 5.8, 17.6 to 6.8, 20.9 to 8.0, 24.1 to 10.0, 28.2 to 12.0, 34.0 to 15.8)
private const val HIKING = 6.0

/** Sauerstoffverbrauch in ml je kg und Minute bei [kmh]. Gehen und Laufen nach den Formeln des ACSM für ebene Strecke. */
private fun oxygen(sport: Sport, kmh: Double): Double {
    val perMinute = kmh * 1000 / 60
    val rest = 3.5
    return when (sport) {
        Sport.WALK -> (if (kmh < 8) 0.1 else 0.2) * perMinute + rest // ab hier läuft man
        Sport.RUN -> 0.2 * perMinute + rest
        Sport.HIKE -> HIKING * rest
        Sport.BIKE -> rest * when {
            kmh <= CYCLING.first().first -> CYCLING.first().second
            kmh >= CYCLING.last().first -> CYCLING.last().second
            else -> CYCLING.zipWithNext().first { (_, b) -> kmh <= b.first }.let { (a, b) -> a.second + (b.second - a.second) * (kmh - a.first) / (b.first - a.first) }
        }
    }
}

/** Verbrauch samt Ruheumsatz, geschätzt aus Tempo, Dauer und Gewicht: Ein Liter Sauerstoff entspricht etwa 5 kcal. */
fun kcal(sport: Sport, meters: Double, minutes: Double, kg: Double): Double =
    if (minutes <= 0) 0.0 else oxygen(sport, meters / 1000 / (minutes / 60)) * kg * minutes * 5 / 1000

// ---------- Aufzeichnung ----------

/** Ein Punkt der Strecke. [start]: Hier beginnt sie oder geht nach einer Pause weiter, zum Punkt davor führt keine Linie. */
data class Fix(val lat: Double, val lon: Double, val start: Boolean = false)

/** Punkte als kurzer Text („Encoded Polyline“ von Google, fünf Nachkommastellen, also auf den Meter). Zwischen Abschnitten steht ein Leerzeichen. */
fun encode(route: List<Fix>): String = buildString {
    var lat = 0; var lon = 0
    fun put(d: Int) {
        var v = if (d < 0) (d shl 1).inv() else d shl 1
        while (v >= 0x20) { append(((v and 0x1f or 0x20) + 63).toChar()); v = v shr 5 }
        append((v + 63).toChar())
    }
    route.forEachIndexed { i, f ->
        if (f.start && i > 0) { append(' '); lat = 0; lon = 0 }
        val y = (f.lat * 1e5).roundToInt(); val x = (f.lon * 1e5).roundToInt()
        put(y - lat); put(x - lon)
        lat = y; lon = x
    }
}

/** Gegenstück zu [encode]. Wirft bei kaputtem Text. */
fun decode(points: String): List<Fix> = points.split(' ').filter { it.isNotEmpty() }.flatMap { part ->
    var i = 0; var lat = 0; var lon = 0
    fun next(): Int {
        var v = 0; var shift = 0
        while (true) {
            val b = part[i++].code - 63
            require(b in 0..63 && shift <= 30)
            v = v or ((b and 0x1f) shl shift)
            shift += 5
            if (b < 0x20) return if (v and 1 != 0) (v shr 1).inv() else v shr 1
        }
    }
    buildList {
        while (i < part.length) {
            lat += next(); lon += next()
            val f = Fix(lat / 1e5, lon / 1e5, isEmpty())
            require(f.lat in -90.0..90.0 && f.lon in -180.0..180.0)
            add(f)
        }
    }
}

/** Eine laufende oder pausierte Aufzeichnung. Zeiten in Millisekunden seit dem Einschalten, die springen nicht wie die Uhrzeit. Nur auf dem Main-Thread. */
class Recording(val sport: Sport, val started: Long = System.currentTimeMillis()) {
    val route = mutableStateListOf<Fix>()
    var meters by mutableDoubleStateOf(0.0)
        private set
    /** null: Das Handy zählt keine Schritte, oder der Nutzer erlaubt es nicht. */
    var steps by mutableStateOf<Int?>(null)
    private var before by mutableLongStateOf(0L)
    private var since by mutableLongStateOf(-1L)
    private val kg by lazy { bodyWeight() ?: DEFAULT_WEIGHT }
    private var last: Pair<Fix, Long>? = null // null: Der nächste Punkt beginnt einen Abschnitt

    val running get() = since >= 0
    val day: LocalDate get() = Instant.ofEpochMilli(started).atZone(ZoneId.systemDefault()).toLocalDate()

    /** Dauer ohne Pausen. */
    fun millis(now: Long = SystemClock.elapsedRealtime()): Long = before + if (running) (now - since).coerceAtLeast(0) else 0

    fun resume() { if (!running) { since = SystemClock.elapsedRealtime(); last = null } }
    fun pause() { before = millis(); since = -1 }

    fun kcal(now: Long = SystemClock.elapsedRealtime()): Double = kcal(sport, meters, millis(now) / 60_000.0, kg)

    /** Nimmt einen gemessenen Ort auf, wenn er zur Strecke beiträgt. [accuracy] in Metern, [at] der Zeitpunkt der Messung. */
    fun move(lat: Double, lon: Double, accuracy: Float, at: Long): Boolean {
        if (!running || at < since) return false
        val from = last
        if (accuracy > if (from == null) 20 else 30) return false // die ersten Messungen liegen oft weit daneben
        if (from != null) {
            val d = FloatArray(1).also { Location.distanceBetween(from.first.lat, from.first.lon, lat, lon, it) }[0].toDouble()
            // Im Stehen wandert das GPS um ein paar Meter: Das ergäbe sonst mit der Zeit Kilometer
            if (d < maxOf(5f, accuracy / 2)) return false
            if (d > sport.maxSpeed * (at - from.second) / 1000.0) return false
            meters += d
        }
        val f = Fix(lat, lon, from == null)
        route += f
        last = f to at
        return true
    }

    fun toJson(): JSONObject = JSONObject().put("sport", sport.name).put("started", started).put("millis", millis()).put("meters", meters).put("steps", steps).put("points", encode(route))

    companion object {
        /** Kommt pausiert zurück: Was seit dem Abbruch war, weiß niemand. */
        fun of(o: JSONObject) = Recording(Sport.valueOf(o.getString("sport")), o.getLong("started")).apply {
            before = o.getLong("millis")
            meters = o.getDouble("meters")
            steps = if (o.isNull("steps")) null else o.getInt("steps")
            route += decode(o.getString("points"))
        }
    }
}

/** Die eine Aufzeichnung, die gerade läuft oder pausiert ist. Beginnt und endet nur, wenn der Nutzer es antippt. */
object Tracker {
    var track by mutableStateOf<Recording?>(null)
        private set
    /** Wo das Handy gerade ist, auch wenn es sich nicht bewegt. */
    var here by mutableStateOf<Fix?>(null)
    private var file: AtomicFile? = null

    fun allowed(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    /** Hat Android die App mitten in einer Aufzeichnung beendet, geht sie hier weiter. */
    fun load(dir: File) {
        val f = File(dir, "track.json")
        if (file?.baseFile == f) return
        file = AtomicFile(f)
        track = runCatching { Recording.of(JSONObject(String(file!!.readFully()))) }.getOrNull()
    }

    /** Zwischenstand sichern. */
    fun keep() {
        val f = file ?: return
        val t = track ?: return f.delete()
        var out: FileOutputStream? = null
        try {
            out = f.startWrite()
            out.write(t.toJson().toString().toByteArray())
            f.finishWrite(out)
        } catch (e: IOException) { Log.w("Tellfit", "Aufzeichnung nicht gesichert", e); f.failWrite(out) } // sie läuft trotzdem weiter
    }

    fun start(ctx: Context, sport: Sport) {
        if (track != null) return
        track = Recording(sport)
        resume(ctx)
    }

    fun resume(ctx: Context) {
        track?.resume() ?: return
        keep()
        TrackService.instance?.refresh() ?: ctx.startForegroundService(Intent(ctx, TrackService::class.java))
    }

    fun pause() {
        track?.pause() ?: return
        keep()
        TrackService.instance?.refresh()
    }

    /** Beendet ohne zu speichern. */
    fun discard(ctx: Context) {
        track = null
        here = null
        keep()
        ctx.stopService(Intent(ctx, TrackService::class.java))
    }

    /** Beendet und trägt die Bewegung ein, samt Strecke. */
    fun save(ctx: Context): JSONObject? {
        val t = track ?: return null
        t.pause()
        var route = t.route.toList()
        while (encode(route).length > 500_000) route = route.filterIndexed { i, f -> f.start || i % 2 == 0 } // mehr passt nicht in einen Eintrag, das sind Hunderte Kilometer
        val id = if (route.size < 2) null else Store.add("routes", JSONObject().put("points", encode(route)).put("seconds", t.millis() / 1000)).getInt("id")
        val saved = Store.add(
            "activity",
            JSONObject().put("name", t.sport.title).put("date", "${minOf(t.day, LocalDate.now())}").put("minutes", (t.millis() / 60_000.0).roundToInt().coerceIn(1, 1_440))
                .put("km", round(t.meters / 1000).takeIf { it > 0 }?.coerceAtMost(1_000.0)).put("steps", t.steps?.takeIf { it > 0 }?.coerceAtMost(MAX_STEPS_A_DAY)).put("kcal", t.kcal().roundToInt()).put("route", id),
        )
        discard(ctx)
        return saved
    }
}

/** Hält GPS und Schrittsensor am Laufen, auch bei ausgeschaltetem Bildschirm. In der Pause sind beide aus. */
class TrackService : Service(), SensorEventListener {
    private val locations by lazy { getSystemService(LocationManager::class.java) }
    private val sensors by lazy { getSystemService(SensorManager::class.java) }
    private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tellfit:strecke").apply { setReferenceCounted(false) } }
    private var listening = false
    private var counted = -1L // letzter Stand des Schrittsensors
    private var noted = 0L
    private var kept = 0L

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        instance = this
        try {
            startForeground(NOTE, note(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        } catch (e: Exception) { // Erlaubnis inzwischen entzogen
            Log.w("Tellfit", "Aufzeichnung", e)
            Tracker.pause()
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == TOGGLE) { if (Tracker.track?.running == true) Tracker.pause() else Tracker.resume(this) }
        refresh()
        return START_NOT_STICKY // Android dürfte ihn ohne sichtbare App nicht neu starten. Tracker.load holt den Stand zurück
    }

    /** An den Stand der Aufzeichnung anpassen. */
    fun refresh() {
        val t = Tracker.track ?: return stopSelf()
        if (t.running && !listening) listen(t) else if (!t.running) silence()
        getSystemService(NotificationManager::class.java).notify(NOTE, note())
    }

    @SuppressLint("MissingPermission") // wird unten gefangen
    private fun listen(t: Recording) {
        listening = true
        awake.acquire(24 * 3_600_000L)
        try { locations.requestLocationUpdates(LocationManager.GPS_PROVIDER, 2_000, 0f, gps, Looper.getMainLooper()) }
        catch (e: Exception) { Log.w("Tellfit", "GPS", e) } // kein GPS im Gerät: Zeit und Schritte zählen trotzdem
        counted = -1
        val sensor = Steps.sensor(this)
        if (sensor != null && Steps.allowed(this) && sensors.registerListener(this, sensor, SensorManager.SENSOR_DELAY_NORMAL)) t.steps = t.steps ?: 0
    }

    private fun silence() {
        listening = false
        locations.removeUpdates(gps)
        sensors.unregisterListener(this)
        awake.release()
    }

    // Kein Lambda: Bis Android 10 ruft das System auch die anderen Methoden auf, und die App stürzte ab
    private val gps = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            val t = Tracker.track ?: return
            Tracker.here = Fix(l.latitude, l.longitude)
            t.move(l.latitude, l.longitude, if (l.hasAccuracy()) l.accuracy else 0f, l.elapsedRealtimeNanos / 1_000_000)
            val now = SystemClock.elapsedRealtime()
            if (now - noted >= 5_000) { noted = now; getSystemService(NotificationManager::class.java).notify(NOTE, note()) }
            if (now - kept >= 30_000) { kept = now; Tracker.keep() }
        }
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
        @Deprecated("Bis Android 10") override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    override fun onSensorChanged(e: SensorEvent) {
        val value = e.values[0].toLong()
        if (counted >= 0) Tracker.track?.let { it.steps = (it.steps ?: 0) + (value - counted).coerceAtLeast(0).toInt() }
        counted = value
    }

    private fun note(): Notification {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("strecke", tr("Live-Tracking", "Live tracking"), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) })
        val b = Notification.Builder(this, "strecke").setSmallIcon(R.drawable.ic_steps).setOnlyAlertOnce(true).setOngoing(true)
            .setContentIntent(PendingIntent.getActivity(this, NOTE, Intent(this, MainActivity::class.java).putExtra(OPEN, true), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT))
        val t = Tracker.track ?: return b.setContentTitle("Tellfit").build()
        val toggle = PendingIntent.getService(this, 0, Intent(this, TrackService::class.java).setAction(TOGGLE), PendingIntent.FLAG_IMMUTABLE)
        return b.setContentTitle(if (t.running) t.sport.title else tr("${t.sport.title}: Pause", "${t.sport.title}: paused")).setContentText("${kmText(t.meters)} km · ${num(t.kcal())} kcal")
            .setShowWhen(t.running).setUsesChronometer(t.running).setWhen(System.currentTimeMillis() - t.millis())
            .addAction(Notification.Action.Builder(null, if (t.running) tr("Pause", "Pause") else tr("Weiter", "Resume"), toggle).build()).build()
    }

    override fun onDestroy() {
        silence()
        instance = null
    }

    companion object {
        private const val NOTE = -3
        private const val TOGGLE = "toggle"
        /** Der Tipp auf die Benachrichtigung öffnet das Tracking. */
        const val OPEN = "track"
        var instance: TrackService? = null
            private set
    }
}
