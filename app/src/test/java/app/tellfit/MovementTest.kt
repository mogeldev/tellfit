package app.tellfit

import android.app.AlarmManager
import android.app.Notification
import android.content.Intent
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class MovementTest : LlmTest() {
    @After fun german() = Language.choose(app, Language.DE)

    private fun empty() { Store.onChange = {}; Store.load(File.createTempFile("leer", ".db").apply { delete() }) }
    private fun moved(date: Any, minutes: Int, name: String = "Gehen") = Store.add("activity", JSONObject().put("name", name).put("date", "$date").put("minutes", minutes))
    private fun nudge(time: String, vararg days: String) = JSONObject().put("time", time).apply { if (days.isNotEmpty()) put("days", JSONArray(days)) }
    private fun shown() = nm.getNotification(Notify.NUDGE_ID)?.extras?.getString(Notification.EXTRA_TEXT)
    private fun alarm() = shadowOf(app.getSystemService(AlarmManager::class.java)).scheduledAlarms.singleOrNull()?.triggerAtMs
    private fun synced(t: LocalDateTime) = Agent.prefs(app).edit().putLong("nudged_until", millis(t)).commit()

    @Test
    fun weekAndStreakCountTheRightDays() {
        empty()
        val wednesday = LocalDate.of(2026, 1, 7)
        fun all() = Store.list("activity")
        fun days(today: LocalDate) = streak(scores(all(), emptyList(), today), today)
        assertEquals(0, days(wednesday))
        moved("2026-01-04", 60) // Sonntag, noch letzte Woche
        moved("2026-01-05", 20); moved("2026-01-05", 10)
        moved("2026-01-06", 15)
        assertEquals(45, weekMinutes(all(), wednesday))
        assertEquals(3, days(wednesday)) // heute fehlt noch, der Tag ist nicht vorbei
        assertEquals(0, days(wednesday.plusDays(1)))
        moved(wednesday, 5)
        assertEquals(4, days(wednesday))
        val status = status(app, wednesday)
        assertTrue(status, status.startsWith("Bewegung heute: 5 min, diese Woche: 50 von 150 min, Tage in Folge: 4. Zuletzt: 2026-01-07 Gehen 5 min; 2026-01-06 Gehen 15 min; "))
    }

    @Test
    fun invalidEntriesAreRejectedAndTheGoalExistsOnce() {
        empty()
        fun bad(kind: String, json: String) = assertThrows(json, IllegalArgumentException::class.java) { Store.add(kind, JSONObject(json)) }
        bad("activity", """{"name":"x","date":"heute","minutes":5}""")
        bad("activity", """{"name":"x","date":"2026-01-01","minutes":0}""")
        bad("activity", """{"name":"x","date":"2026-01-01","minutes":"30"}""")
        bad("activity", """{"name":"x","date":"2026-01-01","minutes":5,"km":-1}""")
        bad("nudges", """{"time":"8 Uhr"}"""); bad("nudges", """{"time":"08:00","days":[]}"""); bad("nudges", """{"time":"08:00","days":["Montag"]}""")
        bad("goals", """{"minutes":0}"""); bad("memory", """{"text":"${"x".repeat(501)}"}"""); bad("bogus", "{}")
        val first = Store.add("goals", JSONObject().put("minutes", 90)).getInt("id")
        assertEquals(first, Store.add("goals", JSONObject().put("minutes", 200)).getInt("id"))
        assertEquals(200, weekGoal())
        // Gelöscht und inzwischen neu gewählt: Rückgängig darf kein zweites Ziel anlegen
        val undo = mutableListOf<Change>()
        Store.record(undo) { Store.remove("goals", first) }
        Store.add("goals", JSONObject().put("minutes", 60))
        assertFalse(Store.undo(undo))
        assertEquals(60, Store.list("goals").single().getInt("minutes"))
        // Aus einem Backup von Hand kommt nur, was gültig ist
        assertEquals(2, Store.replaceAll(JSONArray("""[{"id":1,"kind":"goals","data":{"minutes":10}},{"id":2,"kind":"goals","data":{"minutes":20}},{"id":3,"kind":"nudges","data":{"time":"x"}}]""")))
        assertEquals(10, weekGoal())
    }

    @Test
    fun pointsRewardMovementAndKeepingItUp() {
        empty()
        val monday = LocalDate.of(2026, 1, 5)
        for (i in 0L..7L) moved(monday.plusDays(i), 20) // acht Tage in Folge, der letzte in der neuen Woche
        moved(monday, 5); moved(monday.plusDays(9), 90); moved(monday.plusDays(30), 500)
        val today = monday.plusDays(9)
        val s = scores(Store.list("activity"), emptyList(), today)
        assertEquals(listOf(35, 32, 34, 36, 38, 40, 40, 40, 100), s.map { it.points }) // höchstens 10 extra, nach der Lücke wieder von vorn, Zukünftiges zählt nicht
        assertEquals(listOf(monday to 255, monday.plusDays(7) to 140), ranking(s))
        val stages = standings(s, today)
        fun stage(title: String) = stages.single { it.stage.title == title }
        assertEquals(monday.plusDays(2), stage("Warmgelaufen").reached)
        assertEquals(395.0, stage("In Schwung").value, 0.0)
        assertEquals(monday.plusDays(6), stage("Ganze Woche").reached) // bleibt geschafft, auch wenn die Serie gerissen ist
        assertEquals(1.0, stage("Zwei Wochen am Stück").value, 0.0)
        assertEquals(listOf("In Schwung", "Zwei Wochen am Stück", "Fünf Stunden"), nextStages(stages).map { it.stage.title }) // ohne Strecke keine Kilometer
        assertTrue(pointsStatus(s, today), pointsStatus(s, today).startsWith("Punkte heute: 100, insgesamt: 395, diese Woche: 140 (Platz 2 von 2 eigenen Wochen). Nächste Etappen: „In Schwung“ 395 von 500 Punkte"))
        assertEquals(listOf(0, 0, 0, 0), dayBars(s, today).take(4).map { it.value })
        assertEquals(listOf(100, 0, 40), dayBars(s, today).reversed().take(3).map { it.value })
        assertEquals(listOf(0, 255, 140), weekBars(s, today).takeLast(3).map { it.value })
        // Noch gar nichts gemacht
        assertEquals(0.0, standings(emptyList(), today).sumOf { it.value }, 0.0)
        assertEquals("Punkte heute: 0, insgesamt: 0. Nächste Etappen: „Warmgelaufen“ 0 von 100 Punkte; „Dreierpack“ 0 von 3 Tage in Folge; „Fünf Stunden“ 0 von 300 Minuten", pointsStatus(emptyList(), today))
        // Zehntel addieren sich nicht ganz genau: Zehn Kilometer sind trotzdem zehn
        assertNotNull(standings(listOf(Score(today, 1, (1..100).sumOf { 0.1 }, 1)), today).single { it.stage.title == "Die ersten zehn" }.reached)
    }

    @Test
    fun stepsEarnPointsButNeverTwice() {
        empty()
        val monday = LocalDate.of(2026, 1, 5)
        fun steps(day: LocalDate, n: Int) = Store.add("steps", JSONObject().put("date", "$day").put("steps", n))
        fun tracked(day: LocalDate, minutes: Int, n: Int) = Store.add("activity", JSONObject().put("name", "Laufen").put("date", "$day").put("minutes", minutes).put("steps", n))
        fun all(today: LocalDate) = scores(Store.list("activity"), Store.list("steps"), today)
        steps(monday, 5_000)                                              // 50 + 10
        steps(monday.plusDays(1), 4_999)                                  // 49, zu wenig für einen Tag mit Bewegung
        steps(monday.plusDays(2), 9_050); tracked(monday.plusDays(2), 30, 5_000) // 30 + 40 übrige + 10
        steps(monday.plusDays(3), 4_000); moved(monday.plusDays(3), 30, "Abendspaziergang") // 30 + 10 übrige + 12
        steps(monday.plusDays(4), 2_000); moved(monday.plusDays(4), 60, "Radfahren") // 60 + 20 + 14
        tracked(monday.plusDays(5), 20, 3_000)                            // Schrittzähler aus: 20 + 16
        steps(monday.plusDays(6), 50)
        val today = monday.plusDays(6)
        val s = all(today)
        assertEquals(listOf(60, 49, 80, 52, 94, 36, 0), s.map { it.points })
        assertEquals(listOf(5_000, 4_999, 9_050, 4_000, 2_000, 3_000, 50), s.map { it.steps })
        assertEquals(listOf(1, 0, 1, 2, 3, 4, 0), s.map { it.run })
        assertEquals(4, streak(s, today)) // ein paar Schritte am Morgen beenden die Serie nicht
        assertEquals(0, streak(all(today.plusDays(1)), today.plusDays(1)))
        assertEquals(listOf(monday to 371), ranking(s))
        assertEquals(28_099, weekBars(s, today, Score::steps).last().value)
        assertEquals(listOf(3_000, 50), dayBars(s, today, Score::steps).takeLast(2).map { it.value })
        val stage = standings(s, today).single { it.stage.title == "Gut zu Fuß" }
        assertEquals(monday.plusDays(2), stage.reached)
        assertTrue(pointsStatus(s, today), "„Sechsstellig“ 28.099 von 100.000 Schritte" in pointsStatus(s, today))
        assertTrue(status(app, today), status(app, today).startsWith("Bewegung heute: 0 min, diese Woche: 140 von 150 min, Tage in Folge: 4, Schritte heute: 50. "))
        // Eine Woche nur mit ein paar Schritten steht nicht mit 0 Punkten in der Bestenliste
        steps(monday.minusDays(7), 80)
        assertEquals(1, ranking(all(today)).size)
    }

    @Test
    fun aPlannedExerciseIsTickedOffOnce() {
        empty()
        val monday = LocalDate.of(2026, 1, 5)
        fun plan(json: String) = Store.add("fitness", JSONObject(json))
        val squats = plan("""{"exercise":"Kniebeuge","day":"Mo","sets":4,"reps":8,"weight":60}""")
        val run = plan("""{"exercise":"Laufen","day":"Mo","minutes":30,"km":5}""")
        plan("""{"exercise":"Plank","day":"Di","sets":3,"seconds":30}""")
        assertEquals(listOf(8, 30, 5), Store.list("fitness").map(::duration))
        assertEquals(listOf("Kniebeuge", "Laufen"), workout(app, monday).map { it.getString("exercise") })
        tick(run, monday)
        assertEquals("30 min, 5 km", amounts(Store.list("activity").single()))
        // Die KI trägt dasselbe noch einmal ein: Es zählt einmal, mit ihren Werten
        val chat = Chat(File.createTempFile("chat", ".json").apply { delete() })
        Agent.runTool("add_item", """{"kind":"activity","item":{"name":"Laufen","date":"$monday","minutes":35,"workout":${run.getInt("id")}}}""", chat)
        assertEquals(35, Store.list("activity").single().getInt("minutes"))
        tick(squats, monday)
        assertTrue(status(app, monday), "Training heute laut Plan: Kniebeuge 4 × 8 @ 60 kg (id ${squats.getInt("id")}, erledigt); Laufen 30 min, 5 km (id ${run.getInt("id")}, erledigt). " in status(app, monday))
        tick(squats, monday) // Haken wieder weg
        assertNull(ticked(Store.list("activity"), squats, monday))
        assertNull(ticked(Store.list("activity"), run, monday.plusDays(7))) // nächste Woche wieder offen
        Store.remove("plans", run.getInt("plan"))
        assertEquals(1, Store.list("activity").size) // Geschafftes bleibt, auch ohne den Plan
    }

    @Test
    fun aMadeUpExerciseIdDoesNotSwallowAMovement() {
        val chat = newChat()
        fun activity(fields: String) = Agent.runTool("add_item", """{"kind":"activity","item":{"date":"${LocalDate.now()}",$fields}}""", chat)
        activity(""""name":"Laufen","minutes":30,"km":0,"workout":0"""); activity(""""name":"Yoga","minutes":20,"workout":0"""); activity(""""name":"Rad","minutes":10,"workout":9999""")
        assertEquals(listOf("Laufen", "Yoga", "Rad"), Store.list("activity").map { it.getString("name") })
        assertTrue(Store.list("activity").none { it.has("workout") })
        // Auch beim Ändern: Eine 0 als Füllwert nimmt einem Haken nichts weg
        val today = LocalDate.now()
        val plank = Store.add("fitness", JSONObject().put("exercise", "Plank").put("day", Store.DAYS[today.dayOfWeek.value - 1]))
        tick(plank, today)
        val id = ticked(Store.list("activity"), plank, today)!!.getInt("id")
        Agent.runTool("update_item", """{"kind":"activity","id":$id,"fields":{"minutes":7,"workout":0}}""", chat)
        assertEquals(7, ticked(Store.list("activity"), plank, today)!!.getInt("minutes"))
    }

    @Test
    fun onlyDoneMovementCounts() {
        empty()
        val today = LocalDate.now()
        assertThrows(IllegalArgumentException::class.java) { moved(today.plusDays(1), 60) }
        val id = moved(today, 60).getInt("id")
        assertThrows(IllegalArgumentException::class.java) { Store.update("activity", id, JSONObject().put("date", "${today.plusDays(1)}")) }
        // Aus einem Backup bleibt es erlaubt, z. B. nach einer Reise über die Datumsgrenze
        assertEquals(0, Store.replaceAll(JSONArray("""[{"id":1,"kind":"activity","data":{"name":"x","date":"${today.plusDays(1)}","minutes":5}}]""")))
    }

    @Test
    fun aNewExerciseInThePlanIsNotDoneYet() {
        empty()
        val today = LocalDate.now()
        val e = Store.add("fitness", JSONObject().put("exercise", "Kniebeuge").put("day", Store.DAYS[today.dayOfWeek.value - 1]).put("sets", 3))
        tick(e, today)
        Store.update("fitness", e.getInt("id"), JSONObject().put("sets", 4))
        assertNotNull(ticked(Store.list("activity"), e, today)) // dieselbe Übung bleibt abgehakt
        val changes = mutableListOf<Change>()
        Store.record(changes) { Store.update("fitness", e.getInt("id"), JSONObject().put("exercise", "Laufen").put("minutes", 30)) }
        assertNull(ticked(Store.list("activity"), e, today))
        assertEquals("Kniebeuge", Store.list("activity").single().getString("name")) // geschafft bleibt geschafft
        assertTrue(Store.undo(changes))
        assertNotNull(ticked(Store.list("activity"), e, today))
    }

    @Test
    fun aNudgeCanReadButNotChangeAnything() {
        start()
        val chatChanges = mutableListOf<Change>()
        val id = Store.record(chatChanges) { Store.add("memory", JSONObject().put("text", "Knie")) }.getInt("id")
        val requests = CopyOnWriteArrayList<String>()
        Agent.saveProviders(app, listOf(Provider("p", "Test", llm(requests, calls("delete_item" to """{"kind":"memory","id":$id}""", "list_items" to """{"kind":"memory"}"""), say("Los!")), "")))
        Agent.rememberModel(app, Model("p", "m", 0))
        Agent.nudgeChat(app).apply { changes.addAll(chatChanges); history.add(message("Merk dir mein Knie")); history.add(JSONObject().put("role", "assistant").put("content", "Gemerkt")); save() }
        await(Notify.nudge(app))
        assertEquals("Los!", shown())
        assertEquals(1, Store.list("memory").size)
        val chat = Agent.chats.single()
        val results = chat.history.filter { it.getString("role") == "tool" }.map { it.getString("content") }
        assertTrue("$results", failed(results[0]) && "Knie" in results[1])
        assertEquals(1, chat.changes.size) // „Rückgängig“ für das, was der Nutzer vorher wollte, bleibt
        Agent.chats.toList().forEach(Agent::delete)
        Agent.saveProviders(app, emptyList())
    }

    @Test
    fun aNudgeFromAnotherThreadCountsOnTheMainThread() {
        start()
        Agent.saveProviders(app, emptyList())
        synced(LocalDateTime.now().minusMinutes(1))
        val worker = kotlin.concurrent.thread { Store.add("nudges", nudge("${LocalDateTime.now().withSecond(0).withNano(0).toLocalTime()}")) } // so legt ihn die KI an
        worker.join()
        assertNull(shadowOf(app).nextStartedService) // noch nichts vom fremden Thread aus
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertNotNull(shadowOf(app).nextStartedService)
        assertNotNull(shown())
        Store.remove("nudges", Store.list("nudges").single().getInt("id"))
    }

    @Test
    fun nudgesComeOnTheChosenDays() {
        val monday = LocalDateTime.of(2026, 1, 5, 17, 0)
        assertEquals(monday, nextNudge(nudge("17:00"), monday.minusSeconds(1)))
        assertEquals(monday.plusDays(1), nextNudge(nudge("17:00"), monday)) // genau jetzt zählt als schon gewesen
        assertEquals(monday.plusDays(7), nextNudge(nudge("17:00", "Mo"), monday))
        assertEquals(LocalDateTime.of(2026, 1, 9, 8, 30), nextNudge(nudge("08:30", "Fr", "So"), monday))
    }

    @Test
    fun theAiNudgesInItsOwnChatAndKnowsTheProgress() {
        start()
        moved(LocalDate.now(), 12, "Treppen")
        val requests = CopyOnWriteArrayList<String>()
        Agent.saveProviders(app, listOf(Provider("p", "Test", llm(requests, say("Raus mit dir!"), say("Nochmal!")), "")))
        Agent.rememberModel(app, Model("p", "m", 0))
        await(Notify.nudge(app))
        assertEquals("Raus mit dir!", shown())
        val sent = JSONObject(requests[0]).getJSONArray("messages").run { getJSONObject(length() - 1) }.getString("content")
        assertTrue(sent, sent.startsWith(NUDGE) && "Bewegung heute: 12 min" in sent && "Treppen" in sent)
        val chat = Agent.chats.single { it.title == "Anstupser" }
        assertEquals(chat.id, shadowOf(nm.getNotification(Notify.NUDGE_ID).contentIntent).savedIntent.getStringExtra(Notify.CHAT)) // Antippen führt dorthin

        await(Notify.nudge(app))
        assertEquals("Nochmal!", shown())
        assertEquals(4, chat.history.size) // derselbe Chat: Die KI sieht, was sie schon gesagt hat

        // KI nicht erreichbar: ein fester Satz statt einer Fehlermeldung
        Agent.saveProviders(app, listOf(Provider("p", "Test", llm(requests, 503 to "überlastet"), "")))
        await(Notify.nudge(app))
        assertTrue(shown()!!.startsWith("Zeit für etwas Bewegung"))
        assertEquals(1, nm.size())
        Agent.chats.toList().forEach(Agent::delete)
        Agent.saveProviders(app, emptyList())
    }

    @Test
    fun aDueNudgeComesOnceAndTheAlarmWaitsForTheNext() {
        start()
        Agent.saveProviders(app, emptyList())
        fun fire(intent: Intent = Intent()) { AlarmReceiver().onReceive(app, intent); shadowOf(android.os.Looper.getMainLooper()).idle() }
        fun seen() = (shown() != null).also { app.getSystemService(android.app.NotificationManager::class.java).cancelAll() }
        val due = LocalDateTime.now().minusMinutes(5).withSecond(0).withNano(0)
        val id = Store.add("nudges", nudge("${due.toLocalTime()}")).getInt("id")
        assertFalse(seen()) // eben erst für eine vergangene Uhrzeit angelegt
        assertEquals(millis(due.plusDays(1)), alarm())
        synced(due.minusHours(1)); fire()
        assertTrue(seen())
        fire()
        assertFalse(seen())
        synced(due.minusHours(1)); fire(Intent(Intent.ACTION_BOOT_COMPLETED))
        assertFalse(seen()) // direkt nach dem Einschalten darf der Dienst nicht laufen
        synced(LocalDateTime.now().plusYears(4)); fire(Intent(Intent.ACTION_TIME_CHANGED)) // Uhr stand falsch und wurde korrigiert
        assertFalse(seen())
        assertEquals(millis(due.plusDays(1)), alarm())
        Store.remove("nudges", id)
        assertNull(alarm())
    }

    @Test
    fun inEnglishTheAiHearsNoGerman() {
        empty()
        Language.choose(app, Language.EN)
        moved("2026-01-05", 20, "Walk")
        val german = Regex("""[äöüÄÖÜß„]|\b(der|das|und|oder|nicht|kein|ist|ein|eine|mit|für|auf|von|du|Fehler|Bewegung|heute)\b""")
        val texts = Persona.entries.flatMap { p -> Agent.choosePersona(app, p); listOf(Agent.system().getString("content"), p.title, p.note) } + TOOLS.toString() + status(app, LocalDate.of(2026, 1, 5)) + Store.exercises().joinToString { it.name } + STAGES.map { it.title } + Track.entries.map { it.title + it.unit } + NUDGE
        for (t in texts) assertNull("Deutsch in „${t.take(200)}“", german.find(t)?.value)
        Agent.choosePersona(app, Persona.STANDARD)
    }
}
