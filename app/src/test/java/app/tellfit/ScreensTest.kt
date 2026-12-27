package app.tellfit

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
import androidx.compose.ui.text.AnnotatedString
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
import java.time.Duration
import java.time.LocalDate

/** Ein Rundgang durch alle Tabs und Dialoge, leer und mit Daten. Auf Englisch darf dabei nirgends Deutsch stehen. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "de-w411dp-h4000dp") // hoch, damit Listen alles zeigen
class ScreensTest {
    private val app = RuntimeEnvironment.getApplication()

    /** Umlaute, deutsche Anführungszeichen und häufige Wörter; „Mo“ bis „So“ nennt die Tool-Beschreibung absichtlich. */
    private val german = Regex(
        """[äöüÄÖÜß„]|\b(der|das|und|oder|nicht|kein|keine|ist|wird|ein|eine|einen|mit|für|auf|von|zum|zur|dem|den|dein|deine|du|ich|nur|noch|alle|schon|Uhr|Heute|Einkauf|Kalender|Notiz|Notizen|Aufgabe|Aufgaben|Termin|Termine|Liste|Fehler|""" +
            """Gestoppt|Fertig|Abbrechen|Speichern|Stimme|Mann|Frau|Datei|Bild|Sprache|Erledigt|Montag|Dienstag|Mittwoch|Donnerstag|Freitag|Samstag|Sonntag|Januar|Februar|Juni|Juli|Oktober|Dezember|Titel|Datum|Menge|Artikel|Aus|Hoch|Niedrig|Mittel|Stumm|geladen|offen)\b""",
    )
    private fun assertEnglish(text: String) = assertNull("Deutsch in „${text.take(300)}“", german.find(text)?.value)

    private fun nodes(v: View): List<SemanticsNode> = (v as? RootForTest)?.semanticsOwner?.getAllSemanticsNodes(true).orEmpty() +
        (v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { nodes(g.getChildAt(it)) } }.orEmpty()

    /** Alle Fenster, auch Dialoge. */
    private fun all(): List<SemanticsNode> {
        val global = Class.forName("android.view.WindowManagerGlobal")
        @Suppress("UNCHECKED_CAST")
        return (global.getDeclaredField("mViews").apply { isAccessible = true }.get(global.getMethod("getInstance").invoke(null)) as List<View>).toList().flatMap(::nodes)
    }

    @Test // nur EIN Testfall: Compose behält Zustand je JVM
    fun everyTabAndDialogOpensInEnglish() {
        Language.choose(app, Language.EN)
        Store.load(app.getDatabasePath("tellfit.db"))
        Agent.saveProviders(app, listOf(Provider("p", "Mine", "http://127.0.0.1:1", "")))
        ShadowChoreographer.setPaused(true)
        ShadowChoreographer.setFrameDelay(Duration.ofMillis(50))
        Robolectric.buildActivity(MainActivity::class.java).setup()

        val seen = sortedSetOf<String>()
        fun idle() = repeat(4) { Snapshot.sendApplyNotifications(); shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(200)) }
        fun labels(n: SemanticsNode) = n.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } + n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() +
            listOfNotNull(n.config.getOrNull(SemanticsProperties.StateDescription), n.config.getOrNull(SemanticsActions.OnClick)?.label)
        fun look() { idle(); all().flatMap(::labels).forEach { seen += it; assertEnglish(it) } }
        fun shows(text: String) = assertTrue("„$text“ fehlt in ${all().flatMap(::labels)}", all().any { text in labels(it) })
        fun tap(label: String) { (all().lastOrNull { label in labels(it) && it.config.getOrNull(SemanticsActions.OnClick) != null } ?: error("„$label“ fehlt in ${all().flatMap(::labels)}")).config[SemanticsActions.OnClick].action!!(); look() }
        fun type(label: String, text: String) { all().last { it.config.getOrNull(SemanticsActions.SetText) != null && label in labels(it) }.config[SemanticsActions.SetText].action!!(AnnotatedString(text)); look() }

        // Erster Start: noch gar nichts da
        look()
        tap("Today"); shows("0 of 150 minutes this week"); shows("Nothing yet today, even five minutes count")
        tap("Fitness"); shows("No workout plan yet."); tap("Nutrition"); tap("Weight"); shows("No weight added yet."); tap("Workout")
        tap("Points"); shows("0 points"); shows("100 to go to “Warmed up”"); tap("Weeks"); tap("Days")

        // Plan anlegen, Übung eintragen und abhaken
        val today = LocalDate.now()
        tap("Fitness"); tap("New workout plan"); type("Name", "Home"); tap("Save"); shows("Home")
        Store.add("fitness", JSONObject().put("exercise", "Running").put("day", Store.DAYS[today.dayOfWeek.value - 1]).put("minutes", 90).put("km", 12))
        tap("Edit plan"); tap("Rename"); tap("Cancel"); tap("Edit plan"); tap("Delete plan"); shows("“Home” will be deleted with one exercise."); tap("Cancel")
        tap("Today"); tap("Running"); shows("90 of 150 minutes this week"); shows("Already moved today")
        assertEquals(90, Store.list("activity").single().getInt("minutes"))

        // Von Hand, dazu Anstupser und Ziel
        tap("Add movement"); type("Movement, e.g. walk", "Yoga"); type("Minutes", "20"); tap("Save"); shows("110 of 150 minutes this week")
        tap("Yoga"); tap("Day"); tap("Cancel"); tap("Cancel")
        tap("Add nudge"); tap("Mon"); tap("Time"); tap("Cancel"); tap("Save"); shows("Tue, Wed, Thu, Fri, Sat, Sun")
        tap("110 of 150 minutes this week"); type("Minutes per week", "200"); tap("Save"); shows("110 of 200 minutes this week")

        // Punkte: 110 Minuten und 10 für den Tag
        tap("Points"); shows("120 points"); shows("This week"); shows("🥇"); shows("Marathon"); tap("Weeks")
        assertTrue("$seen", seen.any { it.startsWith("100 points, reached on") } && seen.any { it.startsWith("10 km, reached on") })

        for ((item, close) in listOf("AI providers" to "Done", "Memory" to "Done", "Personality" to "Cancel", "Language" to "Cancel", "Backup" to "Done")) { tap("Settings"); tap(item); tap(close) }
        tap("Settings"); tap("Backup"); tap("Delete all entries"); tap("Cancel"); tap("Done")
        tap("Chat"); tap("More"); tap("Context window"); tap("Cancel"); tap("More"); tap("Reasoning effort"); tap("Cancel"); tap("Choose a model"); tap("Cancel"); tap("All chats"); tap("New chat")
    }
}
