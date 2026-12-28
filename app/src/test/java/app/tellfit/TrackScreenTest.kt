package app.tellfit

import android.Manifest
import android.hardware.Sensor
import android.hardware.SensorManager
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowChoreographer
import org.robolectric.shadows.ShadowSensor
import java.time.Duration
import java.time.LocalDate

/** Live-Tracking und Schrittzähler von der Oberfläche aus, auf Englisch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h2500dp")
class TrackScreenTest {
    private fun nodes(v: View): List<SemanticsNode> = (v as? RootForTest)?.semanticsOwner?.getAllSemanticsNodes(true).orEmpty() +
        (v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { nodes(g.getChildAt(it)) } }.orEmpty()

    /** Alle Fenster, auch Dialoge. */
    private fun all(): List<SemanticsNode> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        @Suppress("UNCHECKED_CAST")
        return (global.getDeclaredField("mViews").apply { isAccessible = true }.get(global.getMethod("getInstance").invoke(null)) as List<View>).toList().flatMap(::nodes)
    }

    @Test // nur EIN Testfall: Compose behält Zustand je JVM
    fun trackPauseSaveAndLookAtTheRoute() {
        val app = RuntimeEnvironment.getApplication()
        Language.choose(app, Language.EN)
        Store.load(app.getDatabasePath("tellfit.db"))
        Agent.saveProviders(app, listOf(Provider("p", "Mine", "http://127.0.0.1:1", "")))
        Tiles.host = "http://127.0.0.1:1"
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACTIVITY_RECOGNITION)
        shadowOf(app.getSystemService(SensorManager::class.java)).addSensor(ShadowSensor.newInstance(Sensor.TYPE_STEP_COUNTER))
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(50))
        Robolectric.buildActivity(MainActivity::class.java).setup()

        fun idle() = repeat(4) { Snapshot.sendApplyNotifications(); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200)) }
        fun labels(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
        fun shows(text: String) = assertTrue("„$text“ fehlt in ${all().flatMap(::labels)}", all().any { n -> labels(n).any { text in it } })
        fun tap(label: String) { (all().lastOrNull { label in labels(it) && it.config.getOrNull(SemanticsActions.OnClick) != null } ?: error("„$label“ fehlt in ${all().flatMap(::labels)}")).config[SemanticsActions.OnClick].action!!(); idle() }
        idle()

        // Schalter
        tap("Today"); shows("Counts in the background with little battery use")
        tap("Step counter"); assertTrue(Steps.on); shows("Counting too few?")
        Store.add("steps", JSONObject().put("date", "${LocalDate.now()}").put("steps", 10_000)); idle()
        shows("10,000 steps"); shows("about 7 km")
        tap("10,000 steps"); shows("Today: 10,000 steps"); tap("Done")
        tap("Step counter"); assertFalse(Steps.on)

        // Aufzeichnen
        tap("Track live"); shows("Calories are calculated for 75 kg"); shows("The map appears here")
        tap("Cycling"); tap("Start")
        val t = Tracker.track!!
        assertTrue(t.running && t.sport == Sport.BIKE)
        fun now() = android.os.SystemClock.elapsedRealtime()
        for (i in 0..20) { t.move(47.0 + i * 0.001, 8.0 + i * 0.0005, 5f, now()); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofSeconds(20)) }
        idle()
        shows("2.35"); shows("km/h"); shows("Map with your route"); shows("© OpenStreetMap contributors"); tap("Zoom in")
        tap("Back"); shows("Cycling in progress") // läuft weiter
        tap("Cycling in progress"); tap("Pause"); shows("Cycling: paused"); assertFalse(t.running)
        tap("Resume"); assertTrue(t.running)
        tap("Finish"); assertFalse(t.running); tap("Discard"); shows("Discard recording?"); tap("Cancel"); assertNotNull(Tracker.track)
        tap("Finish"); tap("Save"); assertNull(Tracker.track)

        // Strecke ansehen
        shows("7 min, 2.35 km"); tap("View route"); shows("Map with your route"); shows("Duration"); tap("Back")
        tap("Cycling"); shows("kcal (optional)"); tap("Cancel")
        shows("7 of 150 minutes this week")

        // Schritte in Punkten, Bestenliste und Zeitverlauf: 7 Minuten, 100 für die Schritte, 10 für den Tag
        tap("Points"); shows("117 points"); shows("10,000 steps"); shows("Good on your feet")
        tap("Steps"); shows("Today: 10,000 steps"); tap("Weeks"); shows("This week: 10,000 steps")
    }
}
