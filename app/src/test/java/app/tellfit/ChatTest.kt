package app.tellfit

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34]) // ohne Angabe nimmt Robolectric hier ein Alt-SDK ohne setExactAndAllowWhileIdle
class ChatTest : LlmTest() {
    @Test
    fun chosenPersonaShapesThePromptAndIsRemembered() {
        start()
        fun prompt() = Agent.system().getString("content")
        Agent.choosePersona(app, Persona.COACHIN)
        assertTrue(prompt().contains(Persona.COACHIN.style))
        assertEquals("COACHIN", Agent.prefs(app).getString("persona", null))
        Agent.prefs(app).edit().putString("persona", "KUMPEL").commit()
        Agent.loadProviders(app) // wie beim nächsten Start
        assertEquals(Persona.KUMPEL, Agent.persona)
        Agent.choosePersona(app, Persona.STANDARD)
        assertFalse(prompt().contains("Tonfall"))
    }

    @Test
    fun reasoningEffortIsSentOnlyWhenChosenAndKeptPerChat() {
        start()
        val bodies = CopyOnWriteArrayList<String>()
        val p = Provider("1", "lokal", llm(bodies, say("ok"), say("ok"), say("ok")), "")
        for (e in listOf(Effort.STANDARD, Effort.OFF, Effort.HIGH)) Agent.request(p, "m", JSONArray(), e)
        assertEquals(listOf("", "none", "high"), bodies.map { JSONObject(it).optString("reasoning_effort") })

        Agent.newChat()
        val chat = Agent.current!!
        chat.history.add(JSONObject().put("role", "user").put("content", "Hallo"))
        chat.chooseEffort(app, Effort.LOW)
        assertEquals(Effort.LOW, Chat(File(app.noBackupFilesDir, "chats/${chat.id}")).apply { readHead() }.effort)
        Agent.newChat()
        assertEquals(Effort.LOW, Agent.current!!.effort) // neue Chats starten mit der letzten Wahl
        chat.delete()
        Agent.chats.remove(chat)
        Agent.rememberEffort(app, Effort.STANDARD)
    }

    @Test
    fun aBackupBringsEverythingButTheKeysToANewPhone() {
        start()
        val home = Provider("77", "Daheim", "http://10.0.0.1/v1", "geheim-123")
        Agent.saveProviders(app, listOf(home))
        Agent.rememberModel(app, Model("77", "m", 0))
        Agent.choosePersona(app, Persona.COACH)
        Store.add("memory", JSONObject().put("text", "Notiz"))
        fun chat(id: Long, text: String) = Chat(File(app.noBackupFilesDir, "chats/$id.json")).apply { history.add(message(text)); save(id) }
        chat(1000, "alt")
        val grown = chat(2000, "kurz")
        val file = java.io.ByteArrayOutputStream().also { Backup.write(app, it) }.toByteArray()
        val content = java.util.zip.ZipInputStream(file.inputStream()).use { z -> generateSequence { z.nextEntry }.joinToString { it.name + String(z.readBytes()) } }
        assertTrue(content.contains("Daheim"))
        assertFalse(content.contains("geheim-123"))

        // Neues Handy: eigene Notiz, eigener Chat, und einer der Chats ging hier schon weiter
        Agent.chats.toList().filter { it != grown }.forEach(Agent::delete)
        grown.history.add(message("länger"))
        grown.save(3000)
        chat(4000, "nur hier")
        Agent.saveProviders(app, emptyList())
        Agent.choosePersona(app, Persona.STANDARD)
        Store.replaceAll(JSONArray())
        Store.add("memory", JSONObject().put("text", "wird ersetzt"))

        // Kaputte Dateien ändern nichts
        val headOnly = java.io.ByteArrayOutputStream().also { out ->
            java.util.zip.ZipInputStream(file.inputStream()).use { z -> java.util.zip.ZipOutputStream(out).use { o -> o.putNextEntry(java.util.zip.ZipEntry(z.nextEntry!!.name)); z.copyTo(o) } }
        }.toByteArray()
        for (bad in listOf(ByteArray(0), "Hallo".toByteArray(), file.copyOf(file.size / 2), headOnly)) assertThrows(Exception::class.java) { Backup.read(app, bad.inputStream()) }
        val b = Backup.read(app, file.inputStream())
        assertEquals("wird ersetzt", Store.list("memory").single().getString("text"))

        assertEquals(0, Backup.restore(app, b))
        assertEquals("Notiz", Store.list("memory").single().getString("text"))
        assertEquals(home.copy(key = ""), Agent.providers.single())
        assertEquals("m", Agent.lastModel!!.id)
        assertEquals(Persona.COACH, Agent.persona)
        fun saved(id: Long) = Agent.chats.single { it.id == "$id.json" }.apply { open() }.history.map { it.getString("content") }
        assertEquals(listOf("alt"), saved(1000))
        assertEquals(listOf("kurz", "länger"), saved(2000))
        assertEquals(listOf("nur hier"), saved(4000))
        assertEquals(3, Agent.chats.size)

        // Noch einmal, mit eingetragenem Key: Er bleibt, und nichts verdoppelt sich
        Agent.saveProviders(app, listOf(home))
        Backup.restore(app, Backup.read(app, file.inputStream()))
        assertEquals(listOf(home), Agent.providers)
        assertEquals(3, Agent.chats.size)

        Agent.chats.toList().forEach(Agent::delete)
        Agent.saveProviders(app, emptyList())
        Agent.choosePersona(app, Persona.STANDARD)
    }

    @Test
    fun workServiceRunsExactlyAsLongAsThereIsWork() {
        fun start() = Robolectric.buildService(WorkService::class.java).create().startCommand(0, 1).get()
        assertTrue(shadowOf(start()).isStoppedBySelf) // Arbeit war schon vorbei, bevor der Dienst lief
        WorkService.begin(app)
        assertEquals(WorkService::class.java.name, shadowOf(app).nextStartedService.component!!.className)
        val service = start()
        val awake = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock()
        assertTrue(awake.isHeld) // sonst schläft der Prozessor bei ausgeschaltetem Bildschirm ein
        WorkService.begin(app) // zweiter Chat
        assertNull(shadowOf(app).nextStartedService)
        WorkService.end()
        assertFalse(shadowOf(service).isStoppedBySelf)
        WorkService.end()
        assertTrue(shadowOf(service).isStoppedBySelf)
        assertFalse(awake.isHeld)
    }

    @Test
    fun chatsAreKeptApartAndSurviveARestart() {
        val files = File.createTempFile("files", "").apply { delete(); mkdirs() }
        val other = File.createTempFile("files", "").apply { delete(); mkdirs() }
        File(files, "chats").mkdirs()
        Chat(File(files, "chats/1000000.json")).apply { history.add(message("Alter Chat\nmit zweiter Zeile")); save(1_000_000L) }
        Agent.load(files)
        assertEquals("Alter Chat", Agent.current!!.title)

        Agent.newChat()
        assertEquals(1, Agent.chats.size) // leerer Chat zählt noch nicht
        Agent.current!!.run { history.add(message("Neu")); context = 32_000; save() }

        // Android 10: nach einem Abbruch beim Schreiben liegt nur noch die Sicherung .bak da
        File(files, "chats").listFiles()!!.forEach { it.renameTo(File("$it.bak")) }
        Agent.load(other) // "Neustart"
        assertEquals(0, Agent.chats.size)
        Agent.load(files)
        assertEquals(listOf("Neu", "Alter Chat"), Agent.chats.sortedByDescending { it.updated }.map { it.title })
        assertEquals(listOf(32_000, MAX_CONTEXT), Agent.chats.sortedByDescending { it.updated }.map { it.context })
        assertEquals("Neu", Agent.current!!.history.single().getString("content")) // der letzte ist offen

        Agent.delete(Agent.current!!)
        assertEquals("Alter Chat\nmit zweiter Zeile", Agent.current!!.history.single().getString("content"))
        Agent.load(other)
        Agent.load(files)
        assertEquals("Alter Chat", Agent.chats.single().title)
    }

    @Test
    fun unreadableChatIsNeverOverwritten() {
        val f = File.createTempFile("chat", ".json").apply { writeText("{\"title\":\"x\",\"updated\":1}\nkaputt") }
        val chat = Chat(f)
        assertTrue(chat.readHead())
        chat.open()
        chat.history.add(message("neu"))
        chat.save()
        assertTrue(f.readText().endsWith("kaputt"))
        assertTrue(chat.error!!.startsWith("Chat nicht gespeichert")) // unter Windows ersetzt AtomicFile im Test nie eine Datei, der Inhalt allein beweist nichts
    }

    @Test
    fun questionAndAnswerAreSavedOnTheirOwn() {
        newChat()
        Store.add("memory", JSONObject().put("text", "Kniebeuge"))
        val f = File.createTempFile("chat", ".json").apply { delete() }
        val chat = Chat(f)
        val saved = CopyOnWriteArrayList<String>()
        // Bei jeder Anfrage: Stand merken und Datei löschen, denn unter Windows ersetzt AtomicFile im Test keine vorhandene
        val requests = object : ArrayList<String>() { override fun add(element: String) = f.run { saved += if (exists()) readText() else ""; delete() } }
        use(chat, llm(requests, calls("list_items" to """{"kind":"memory"}"""), say("Antwort")))
        await(chat.send(app, "Frage"))
        assertTrue(saved[0].contains("Frage")) // schon vor der ersten Anfrage
        assertTrue(saved[1].contains("Kniebeuge")) // jeder fertige Durchlauf
        assertEquals("Antwort", Chat(f).apply { readHead(); open() }.history.last().getString("content"))
    }

    @Test
    fun theDraftOfANewChatStaysReachable() {
        start()
        Agent.newChat()
        val new = Agent.current!!
        Agent.rememberModel(app, Model("p", "gerade gewählt", 0))
        Agent.newChat()
        assertSame(new, Agent.current) // der Entwurf hängt an diesem Chat
        assertEquals("gerade gewählt", new.model!!.id)
        new.save()
        assertFalse(new in Agent.chats) // ohne Nachricht kein leerer Eintrag „Ohne Titel“
        new.history.add(message("Hallo"))
        Agent.newChat()
        assertNotSame(new, Agent.current)
    }

    @Test
    fun aDamagedModelSettingDoesNotStopTheStart() {
        // So kann es aus einem von Hand geänderten Backup kommen
        Agent.prefs(app).edit().putString("last_model", "kaputt").commit()
        Agent.loadProviders(app)
        assertNull(Agent.lastModel)
    }
}
