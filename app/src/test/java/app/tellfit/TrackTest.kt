package app.tellfit

import android.Manifest
import android.app.Notification
import android.content.Intent
import android.graphics.Bitmap
import android.hardware.Sensor
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.os.Looper
import android.os.SystemClock
import androidx.compose.ui.unit.IntSize
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.SensorEventBuilder
import org.robolectric.shadows.ShadowSensor
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.time.Duration
import java.time.LocalDate
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class TrackTest : LlmTest() {
    private val today = LocalDate.now()
    private val sensors = app.getSystemService(SensorManager::class.java)
    private val sensor = ShadowSensor.newInstance(Sensor.TYPE_STEP_COUNTER)

    @After fun clean() { Tracker.discard(app); Tiles.host = "" }

    private fun empty() { Store.onChange = {}; Store.load(File.createTempFile("leer", ".db").apply { delete() }) }
    private fun idle(s: Long = 0) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(s))
    private fun counter(steps: Int, ago: Long = 0) {
        shadowOf(sensors).sendSensorEventToListeners(SensorEventBuilder.newBuilder().setSensor(sensor).setTimestamp(SystemClock.elapsedRealtimeNanos() - ago * 1_000_000_000).setValues(floatArrayOf(steps.toFloat())).build())
    }
    /** [north] Meter nördlich vom Startpunkt. */
    private fun lat(north: Double) = 47.0 + north / 111_195

    @Test
    fun routesSurviveTheShortForm() {
        val example = listOf(Fix(38.5, -120.2, true), Fix(40.7, -120.95), Fix(43.252, -126.453))
        assertEquals("_p~iF~ps|U_ulLnnqC_mqNvxq`@", encode(example)) // Beispiel aus Googles Beschreibung
        val paused = example + Fix(-33.85, 151.2, true) + Fix(-33.86, 151.21)
        assertEquals(paused, decode(encode(paused)))
        assertEquals(emptyList<Fix>(), decode(encode(emptyList())))
        for (bad in listOf("_p~iF", "\u0001", "~~~~~~~~~~~~", "ü")) assertThrows(bad, Exception::class.java) { decode(bad) }
    }

    @Test
    fun caloriesFollowSpeedTimeAndWeight() {
        fun met(sport: Sport, kmh: Double) = kcal(sport, kmh * 1000, 60.0, 70.0) / 70 / 1.05
        assertEquals(3.4, met(Sport.WALK, 5.0), 0.1)
        assertEquals(10.5, met(Sport.RUN, 10.0), 0.1)
        assertEquals(6.8, met(Sport.BIKE, 17.6), 0.01)
        assertEquals(3.5, met(Sport.BIKE, 1.0), 0.01); assertEquals(15.8, met(Sport.BIKE, 60.0), 0.01)
        assertEquals(6.0, met(Sport.HIKE, 3.0), 0.01)
        assertEquals(2.0, kcal(Sport.RUN, 5_000.0, 30.0, 100.0) / kcal(Sport.RUN, 5_000.0, 30.0, 50.0), 1e-9)
        assertEquals(0.0, kcal(Sport.RUN, 100.0, 0.0, 70.0), 0.0)
        assertEquals(350.0, stepKcal(10_000, 70.0), 10.0) // die übliche Faustregel
        assertEquals("5:30" to "min/km", pace(false, 2_000.0, 660_000)); assertEquals("20" to "km/h", pace(true, 10_000.0, 1_800_000)); assertEquals("–", pace(false, 10.0, 60_000).first)
        assertEquals("59:03 1:02:03", clock(3_543_000) + " " + clock(3_723_000))
    }

    @Test
    fun onlyRealMovementAddsDistance() {
        empty()
        idle(100)
        val t = Recording(Sport.WALK)
        fun at() = SystemClock.elapsedRealtime()
        assertFalse(t.move(lat(0.0), 8.0, 5f, at())) // noch nicht gestartet
        t.resume()
        assertFalse(t.move(lat(0.0), 8.0, 25f, at())) // am Anfang noch zu ungenau
        assertFalse(t.move(lat(0.0), 8.0, 5f, at() - 60_000)) // von vor dem Start
        assertTrue(t.move(lat(0.0), 8.0, 5f, at()))
        repeat(50) { idle(2); assertFalse(t.move(lat(if (it % 2 == 0) 3.0 else -3.0), 8.0, 5f, at())) } // steht herum
        assertTrue(t.move(lat(20.0), 8.0, 5f, at()))
        idle(2); assertFalse(t.move(lat(900.0), 8.0, 5f, at())) // Sprung
        assertFalse(t.move(lat(40.0), 8.0, 80f, at()))
        idle(10); assertTrue(t.move(lat(40.0), 8.0, 10f, at()))
        assertEquals(40.0, t.meters, 0.5)
        // In der Pause mit dem Bus gefahren: zählt weder als Zeit noch als Strecke
        t.pause()
        val before = t.millis()
        idle(600); assertFalse(t.move(lat(5_000.0), 8.0, 5f, at()))
        t.resume()
        assertTrue(t.move(lat(5_000.0), 8.0, 5f, at())); idle(10); assertTrue(t.move(lat(5_010.0), 8.0, 5f, at()))
        assertEquals(50.0, t.meters, 0.5)
        assertEquals(before + 10_000, t.millis())
        assertEquals(listOf(true, false, false, true, false), t.route.map { it.start })
        // Nach einem Abbruch geht es pausiert weiter
        val again = Recording.of(JSONObject(t.toJson().toString()))
        assertFalse(again.running)
        assertEquals("${t.millis()} ${t.meters} ${t.started}", "${again.millis()} ${again.meters} ${again.started}")
        assertEquals(t.route.map { it.start }, again.route.map { it.start })
        assertNull(again.steps)
    }

    @Test
    fun aRecordingRunsInItsServiceAndBecomesAnEntry() {
        empty()
        Tracker.load(File.createTempFile("track", "").apply { delete(); mkdirs() })
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACTIVITY_RECOGNITION)
        shadowOf(sensors).addSensor(sensor)
        val lm = app.getSystemService(LocationManager::class.java)
        shadowOf(lm).setProviderEnabled(LocationManager.GPS_PROVIDER, true)
        fun gps(north: Double) = shadowOf(lm).simulateLocation(Location(LocationManager.GPS_PROVIDER).apply { latitude = lat(north); longitude = 8.0; accuracy = 5f; time = System.currentTimeMillis(); elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos() })
        fun note() = nm.getNotification(-3)?.extras
        Store.add("weight", JSONObject().put("date", "$today").put("weight", 80))

        Tracker.start(app, Sport.RUN)
        assertEquals(TrackService::class.java.name, shadowOf(app).nextStartedService.component!!.className)
        val service = Robolectric.buildService(TrackService::class.java, Intent()).create().startCommand(0, 1)
        counter(1_000)
        for (i in 0..60) { gps(i * 25.0); idle(10); counter(1_000 + i * 25) } // 1,5 km in zehn Minuten
        val t = Tracker.track!!
        assertEquals(1_500.0, t.meters, 3.0)
        assertEquals(1_500, t.steps)
        assertEquals("Laufen", note()!!.getString(Notification.EXTRA_TITLE))
        assertTrue(note()!!.getString(Notification.EXTRA_TEXT)!!, note()!!.getString(Notification.EXTRA_TEXT)!!.startsWith("1,50 km"))

        // Pause über die Benachrichtigung: GPS und Sensor sind aus
        service.get().onStartCommand(Intent().setAction("toggle"), 0, 2)
        assertFalse(t.running)
        assertEquals("Laufen: Pause", note()!!.getString(Notification.EXTRA_TITLE))
        idle(300); gps(9_000.0); counter(5_000)
        assertEquals(1_500, t.steps)
        assertTrue(shadowOf(lm).getRequestLocationUpdateListeners().isEmpty())
        service.get().onStartCommand(Intent().setAction("toggle"), 0, 3)
        assertTrue(t.running)
        counter(5_000); counter(5_010)
        assertEquals(1_510, t.steps)

        val saved = Tracker.save(app)!!
        assertNull(Tracker.track)
        service.destroy()
        val a = Store.list("activity").single()
        assertEquals("Laufen $today 10 1510", "${a.getString("name")} ${a.getString("date")} ${a.getInt("minutes")} ${a.getInt("steps")}")
        assertEquals(1.5, a.getDouble("km"), 0.01)
        assertEquals(kcal(Sport.RUN, 1_500.0, 10.1, 80.0), a.getDouble("kcal"), 3.0)
        assertEquals("10 min, 1,5 km · 1.510 Schritte · ${a.getInt("kcal")} kcal", details(a))
        assertEquals(20, scores(listOf(a), emptyList(), today).single().points) // zählt wie jede andere Bewegung

        // Strecke: geht mit der Bewegung, kommt mit ihr zurück und nie an die KI
        val route = Store.get("routes", a.getInt("route"))!!
        assertEquals(61, decode(route.getString("points")).size)
        val undo = mutableListOf<Change>()
        Store.record(undo) { Store.remove("activity", saved.getInt("id")) }
        assertTrue(Store.list("routes").isEmpty())
        assertTrue(Store.undo(undo))
        assertEquals(route.toString(), Store.get("routes", a.getInt("route")).toString())
        val chat = Chat(File.createTempFile("chat", ".json").apply { delete() })
        for (tool in listOf("list_items", "add_item", "update_item", "delete_item")) assertTrue(failed(Agent.runTool(tool, """{"kind":"routes","id":${a.getInt("route")},"item":{"points":""}}""", chat)))
        assertFalse(route.getString("points") in Agent.runTool("list_items", """{"kind":"activity"}""", chat))
        assertFalse("\"routes\"" in TOOLS.toString())
        Agent.runTool("add_item", """{"kind":"activity","item":{"name":"Yoga","date":"$today","minutes":5,"route":${a.getInt("route")}}}""", chat)
        assertFalse(Store.list("activity").last().has("route"))
        // Ein Backup nimmt beides mit
        assertEquals(0, Store.replaceAll(JSONArray(Store.export().toString())))
        assertNotNull(Store.get("routes", a.getInt("route")))
    }

    @Test
    fun anInterruptedRecordingComesBack() {
        empty()
        val dir = File.createTempFile("track", "").apply { delete(); mkdirs() }
        Tracker.load(dir)
        Tracker.start(app, Sport.BIKE)
        idle(90)
        Tracker.keep()
        Tracker.load(File(dir, "anderswo").apply { mkdirs() })
        assertNull(Tracker.track)
        Tracker.load(dir) // wie nach einem neuen Start der App
        assertEquals(Sport.BIKE, Tracker.track!!.sport)
        assertFalse(Tracker.track!!.running)
        assertEquals(90_000L, Tracker.track!!.millis())
        Tracker.discard(app)
        assertFalse(File(dir, "track.json").exists())
        // Ohne Strecke gibt es eine Bewegung ohne Karte
        Tracker.start(app, Sport.WALK); Tracker.save(app)
        assertEquals("1 min", details(Store.list("activity").single()))
        assertTrue(Store.list("routes").isEmpty())
    }

    @Test
    fun stepsAreCountedFromReadingToReading() {
        val noon = millis(today.atTime(12, 0)); val h = 3_600_000L
        fun r(counter: Long, at: Long = noon, boot: Int = 1) = Reading(counter, boot, at)
        val long = noon - 100 * h // vor Tagen eingeschaltet
        assertEquals(0, newSteps(null, r(5_000), long, false))
        assertEquals(20, newSteps(r(5_000, noon - 11 * h), r(5_020), long, false)) // die App war aus, am selben Tag
        assertEquals(1_500, newSteps(r(5_000, noon - 13 * h), r(6_500, noon - 4 * h), long, false)) // über Nacht beendet
        assertEquals(20, newSteps(r(5_000, noon - 30 * h), r(5_020), long, true)) // nur keine Schritte gemacht
        assertEquals(0, newSteps(r(5_000, noon - 30 * h), r(9_000), long, false)) // tagelang aus: niemand weiß, von wann sie sind
        assertEquals(300, newSteps(r(5_000, noon - 30 * h), r(300, boot = 2), noon - 2 * h, false)) // Neustart
        assertEquals(0, newSteps(r(5_000, noon - 90 * h), r(300, boot = 2), noon - 50 * h, false))
        assertEquals(10, newSteps(r(5_000, noon - h), r(10), long, true)) // der Sensor fing von vorn an
        assertEquals(0, newSteps(r(5_000, noon - h), r(4_995), long, false)) // veralteter Stand
    }

    @Test
    fun theStepCounterRunsOnlyWhenSwitchedOn() {
        start()
        shadowOf(sensors).addSensor(sensor)
        fun started() = generateSequence { shadowOf(app).nextStartedService }.any { it.component!!.className == StepService::class.java.name }
        assertFalse(started()) // aus, bis der Nutzer ihn einschaltet
        Steps.switch(app, true)
        assertFalse(started()) // ohne Erlaubnis stürzte der Dienst ab
        shadowOf(app).grantPermissions(Manifest.permission.ACTIVITY_RECOGNITION)
        initApp(app) // z. B. nach einem Neustart des Handys
        assertTrue(started())

        idle(3 * 60) // Laufzeit des Handys, sonst lägen die Zeitstempel vor dem Einschalten
        val service = Robolectric.buildService(StepService::class.java, Intent()).create().startCommand(0, 1)
        counter(1_000, ago = 100)
        for (i in 1..100) counter(1_000 + i, ago = 100L - i) // gesammelt, kommt in einem Schwung
        assertEquals(null, stepsOn(Store.list("steps"), today))
        idle(2)
        assertEquals(100, Store.list("steps").sumOf { it.getInt("steps") }) // um Mitternacht auf zwei Tage verteilt
        // Der direkte Zuhörer war schneller, dann kommt das Gesammelte nach: nicht doppelt zählen
        counter(1_100); counter(1_040, ago = 50); counter(1_100); idle(2)
        assertEquals(100, Store.list("steps").sumOf { it.getInt("steps") })
        assertTrue(nm.getNotification(-2).extras.getString(Notification.EXTRA_TITLE)!!.endsWith("Schritte heute"))
        service.destroy()

        // Neu gestartet: Die Schritte dazwischen kommen dazu
        val again = Robolectric.buildService(StepService::class.java, Intent()).create().startCommand(0, 1)
        counter(1_150); idle(2)
        assertEquals(150, Store.list("steps").sumOf { it.getInt("steps") })
        assertTrue("Schritte heute: " in status(app, today))

        // Aus: Was dann gelaufen wird, zählt auch später nicht
        counter(1_160)
        Steps.switch(app, false)
        again.destroy()
        assertNull(Steps.last(app))
        Steps.switch(app, true)
        val third = Robolectric.buildService(StepService::class.java, Intent()).create().startCommand(0, 1)
        counter(3_000); counter(3_005); idle(2)
        assertEquals(155, Store.list("steps").sumOf { it.getInt("steps") })
        Steps.switch(app, false)
        third.destroy()
    }

    @Test
    fun stepsExistOncePerDayAndTheAiOnlyReadsThem() {
        empty()
        fun steps(day: Any, n: Any) = Store.add("steps", JSONObject().put("date", "$day").put("steps", n))
        steps(today, 100); steps(today, 250); steps(today.minusDays(1), 40)
        assertEquals(listOf(250, 40), Store.list("steps").map { it.getInt("steps") })
        for (bad in listOf(-1, 300_000, "viele")) assertThrows(IllegalArgumentException::class.java) { steps(today, bad) }
        val chat = Chat(File.createTempFile("chat", ".json").apply { delete() })
        assertTrue("250" in Agent.runTool("list_items", """{"kind":"steps","from":"$today"}""", chat))
        assertTrue(failed(Agent.runTool("add_item", """{"kind":"steps","item":{"date":"$today","steps":99999}}""", chat)))
        // Alles gelöscht, dann weitergelaufen: Rückgängig holt die anderen Tage und legt heute nicht doppelt an
        val undo = mutableListOf<Change>()
        Store.record(undo) { Store.replaceAll(JSONArray()) }
        steps(today, 5)
        assertFalse(Store.undo(undo))
        assertEquals(listOf(40, 5), Store.list("steps").sortedBy { it.getString("date") }.map { it.getInt("steps") })
    }

    @Test
    fun theMapCoversTheScreenAndStaysUnderTheFingers() {
        assertEquals(0.5, mapX(0.0), 1e-12); assertEquals(0.5, mapY(0.0), 1e-12)
        // Zürich auf Stufe 10, nachgerechnet mit der Formel aus dem OSM-Wiki
        assertEquals("536 358", "${(mapX(8.5417) * 1024).toInt()} ${(mapY(47.3769) * 1024).toInt()}")
        val view = Viewport(mapX(8.5417), mapY(47.3769), 10.0)
        val tiles = tilesFor(view, IntSize(512, 512), 1f)
        assertEquals(tiles.size, tiles.distinct().size)
        assertTrue(tiles.size in 9..25 && tiles.first().x == (view.x * (1 shl tiles.first().z)).toInt())
        assertEquals(listOf(Tile(0, 0, 0)), tilesFor(Viewport(0.5, 0.5, 0.0), IntSize(512, 512), 1f)) // nichts außerhalb der Welt
        // Der Punkt 100 Pixel rechts der Mitte liegt nach dem Zoomen und Schieben um 30 bei 130
        val moved = view.moved(100f, 0f, 30f, 0f, 2f, 1f)
        assertEquals(11.0, moved.zoom, 1e-6)
        assertEquals(view.x + 100 / view.world(1f), moved.x + 130 / moved.world(1f), 1e-12)
        val route = listOf(Fix(47.0, 8.0, true), Fix(47.1, 8.2))
        val whole = Viewport.around(route, IntSize(400, 300), 2f)
        for (f in route) assertTrue(Math.abs(mapX(f.lon) - whole.x) * whole.world(2f) <= 200 && Math.abs(mapY(f.lat) - whole.y) * whole.world(2f) <= 150)
        assertEquals(17.0, Viewport.around(listOf(Fix(47.0, 8.0, true)), IntSize(400, 300), 2f).zoom, 0.0)
    }

    @Test
    fun tilesAreKeptForAWeek() {
        val png = ByteArrayOutputStream().also { Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        val requests = mutableListOf<String>()
        val server = ServerSocket(0)
        thread(isDaemon = true) { repeat(2) { server.accept().use { s ->
            val head = StringBuilder(); val input = s.getInputStream()
            while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
            requests += "$head"
            s.getOutputStream().write("HTTP/1.1 200 X\r\nContent-Length: ${png.size}\r\nConnection: close\r\n\r\n".toByteArray() + png)
        } }; server.close() }
        Tiles.host = "http://127.0.0.1:${server.localPort}"
        val dir = File.createTempFile("tiles", "").apply { delete() }
        val t = Tile(3, 4, 2)
        Tiles.fetch(dir, t); Tiles.fetch(dir, t)
        assertEquals(1, requests.size)
        assertTrue(requests[0], requests[0].startsWith("GET /3/4/2.png") && "User-Agent: Tellfit/" in requests[0])
        val file = dir.listFiles()!!.single()
        file.setLastModified(System.currentTimeMillis() - 8 * 86_400_000L)
        Tiles.fetch(dir, t)
        assertEquals(2, requests.size)
        // Ohne Netz ist eine alte Karte besser als keine
        file.setLastModified(System.currentTimeMillis() - 8 * 86_400_000L)
        Tiles.fetch(dir, t)
        assertThrows(IOException::class.java) { Tiles.fetch(dir, Tile(3, 4, 3)) }
    }
}
