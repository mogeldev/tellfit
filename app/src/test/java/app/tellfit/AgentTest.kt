package app.tellfit

import android.app.Notification
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.net.ServerSocket
import java.time.LocalDate
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34]) // ohne Angabe nimmt Robolectric hier ein Alt-SDK ohne setExactAndAllowWhileIdle
class AgentTest : LlmTest() {
    @Test
    fun eachChatUsesItsOwnModelAndCanSwitchProvider() {
        val a = CopyOnWriteArrayList<String>()
        val b = CopyOnWriteArrayList<String>()
        // Anbieter A schickt Zusatzfelder mit, die B ablehnen würde
        val call = """{"choices":[{"message":{"role":"assistant","content":null,"refusal":null,"reasoning":"x","tool_calls":[{"index":0,"id":"call_abc_123","type":"function",
            "function":{"name":"list_items","arguments":"{\"kind\":\"memory\"}"}}]}}]}"""
        val ok = """{"choices":[{"message":{"role":"assistant","content":"ok","annotations":[]}}]}"""
        Agent.saveProviders(app, listOf(Provider("a", "A", llm(a, 200 to call, 200 to ok), ""), Provider("b", "B", llm(b, 200 to ok, 200 to ok), "")))
        val f = File.createTempFile("chat", ".json").apply { delete() }
        val one = Chat(f).apply { choose(app, Model("a", "modell-a", 0)) }
        val two = newChat().apply { choose(app, Model("b", "modell-b", 0)) }
        await(one.send(app, "eins"))
        await(two.send(app, "zwei"))
        assertEquals(listOf("modell-a", "modell-a"), a.map { JSONObject(it).getString("model") })
        assertEquals("modell-b", JSONObject(b.single()).getString("model"))
        assertEquals(Model("a", "modell-a", 0), Chat(f).apply { readHead() }.model) // steht in der Datei
        assertEquals("modell-b", newChat().model!!.id) // neue Chats nehmen das zuletzt gewählte

        one.choose(app, Model("b", "modell-b", 0))
        await(one.send(app, "weiter"))
        assertNull(one.error)
        val sent = JSONObject(b.last()).getJSONArray("messages")
        val assistant = sent.getJSONObject(2)
        assertEquals(setOf("role", "content", "tool_calls"), assistant.keys().asSequence().toSet())
        val c = assistant.getJSONArray("tool_calls").getJSONObject(0)
        assertEquals(setOf("id", "type", "function"), c.keys().asSequence().toSet())
        assertTrue(c.getString("id").matches(Regex("[a-zA-Z0-9]{9}")))
        assertEquals(c.getString("id"), sent.getJSONObject(3).getString("tool_call_id"))

        Agent.saveProviders(app, Agent.providers.filter { it.id != "b" })
        await(one.send(app, "ohne Schnittstelle"))
        assertTrue(one.error!!.contains("Kein Modell gewählt"))
        assertEquals("ohne Schnittstelle", one.history.last().getString("content"))
    }

    @Test
    fun stoppingWhileTheModelThinksIsImmediateAndCanBeResumed() {
        val chat = newChat()
        val requests = CopyOnWriteArrayList<String>()
        val silent = ServerSocket(0) // nimmt an, antwortet nie
        use(chat, "http://127.0.0.1:${silent.localPort}")
        val job = chat.send(app, "Hallo")
        while (!chat.busy || chat.history.isEmpty()) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
        assertNotNull(shadowOf(app).nextStartedService) // hält die App im Hintergrund am Leben
        Thread.sleep(300)
        val began = System.nanoTime()
        chat.stop()
        await(job)
        assertTrue(System.nanoTime() - began < 1_000_000_000)
        assertFalse(chat.busy)
        assertEquals("Gestoppt", chat.error)
        assertTrue(chat.unanswered)

        Agent.saveProviders(app, listOf(Provider("p", "Test", llm(requests, say("Da bin ich")), "")))
        await(chat.retry(app))
        assertNull(chat.error)
        assertFalse(chat.unanswered)
        assertEquals(listOf("user", "assistant"), chat.history.map { it.getString("role") }) // Frage nicht doppelt
    }

    @Test
    fun stoppingBetweenToolsKeepsWhatWasDone() {
        val chat = newChat()
        val requests = CopyOnWriteArrayList<String>()
        fun item(name: String) = "add_item" to """{"kind":"memory","item":{"text":"$name"}}"""
        use(chat, llm(requests, calls(item("Milch"), item("Brot"), item("Eier")), say("Weiter geht's")))
        Store.onChange = { if (it == "memory") chat.stop() } // der Nutzer stoppt, während der erste Artikel gespeichert wird
        await(chat.send(app, "Einkaufen"))
        Store.onChange = {}
        assertEquals(listOf("Milch"), Store.list("memory").map { it.getString("text") })
        assertEquals("Gestoppt", chat.error)
        assertComplete(chat)
        val results = chat.history.filter { it.getString("role") == "tool" }.map { it.getString("content") }
        assertTrue("$results", results[0].contains("Milch") && results.drop(1).all { it.startsWith("Nicht ausgeführt") })

        await(chat.retry(app))
        assertEquals("Weiter geht's", chat.history.last().getString("content"))
        assertEquals(1, chat.changes.size) // auch nach dem Fortsetzen
        assertTrue(chat.undoChanges())
        assertEquals(0, Store.list("memory").size)
        assertTrue(chat.history.last().getString("content").endsWith("Vom Nutzer rückgängig gemacht"))
        assertEquals(0, chat.changes.size)
    }

    @Test
    fun aModelThatNeverStopsIsCutOff() {
        val chat = newChat()
        val requests = CopyOnWriteArrayList<String>()
        use(chat, llm(requests, *Array(50) { calls("list_items" to """{"kind":"memory"}""") }, say("Ende")))
        await(chat.send(app, "Los"))
        assertEquals(50, requests.size)
        assertEquals("Abgebrochen nach 50 Schritten", chat.error)
        assertComplete(chat)
    }

    @Test
    fun aDoubleTapSendsOnlyOnce() {
        val chat = newChat()
        val requests = CopyOnWriteArrayList<String>()
        use(chat, llm(requests, calls("add_item" to """{"kind":"memory","item":{"text":"Milch"}}"""), say("Erledigt"), say("zu viel")))
        val first = chat.send(app, "Milch")
        assertSame(first, chat.send(app, ""))
        await(first)
        assertEquals(2, requests.size)
        assertEquals(listOf("user", "assistant", "tool", "assistant"), chat.history.map { it.getString("role") })
    }

    @Test
    fun textSurvivesAnUnreadableImage() {
        val chat = newChat()
        await(chat.send(app, "Was ist das?", android.net.Uri.parse("content://weg/1")))
        assertTrue(chat.error!!.startsWith("Fehler"))
        assertEquals("[Bild] Was ist das?", chat.history.single().getString("content"))
    }

    @Test
    fun aFailureInTheBackgroundIsReported() {
        val chat = newChat()
        val titles = { nm.allNotifications.map { it.extras.getString(Notification.EXTRA_TITLE) } }
        use(chat, llm(CopyOnWriteArrayList(), say("ok"), 503 to "überlastet"))
        await(chat.send(app, "Zahnarzt eintragen"))
        assertEquals(emptyList<String>(), titles())
        await(chat.send(app, "Und Friseur"))
        assertEquals(listOf("Zahnarzt eintragen"), titles())
    }

    @Test
    fun providerErrorsAreShownAndHalfAnswersMarked() {
        fun error(body: String): String {
            val chat = newChat()
            val requests = CopyOnWriteArrayList<String>()
            use(chat, llm(requests, 200 to body, say("zu viel")))
            await(chat.send(app, "Hallo"))
            assertEquals(1, requests.size)
            assertEquals("user", chat.history.last().getString("role"))
            return chat.error!!
        }
        assertTrue(error("""{"error":{"code":429,"message":"Rate limit exceeded"}}""").contains("Rate limit exceeded"))
        assertTrue(error("""{"choices":[{"error":{"message":"Provider weg"},"message":{"content":"halb"}}]}""").contains("Provider weg"))
        assertTrue(error("<!DOCTYPE html>").contains("Base-URL"))
        assertTrue(error("{}").contains("Base-URL"))
        // Halbes JSON nicht ausführen und nicht 50-mal versuchen
        assertTrue(error("""{"choices":[{"finish_reason":"length","message":{"tool_calls":[{"id":"c","function":{"name":"create_file","arguments":"{\"filen"}}]}}]}""").contains("abgeschnitten"))

        val url = llm(CopyOnWriteArrayList(), 200 to """{"choices":[{"finish_reason":"length","message":{"content":"Es war einmal"}}]}""", 200 to """{"error":"Unexpected endpoint"}""")
        val p = Provider("p", "", url, "")
        assertEquals("Es war einmal … (vom Anbieter abgeschnitten)", Agent.request(p, "m", JSONArray(), Effort.STANDARD).getString("content"))
        assertTrue(assertThrows(java.io.IOException::class.java) { Agent.models(p) }.message!!.contains("Unexpected endpoint"))
    }

    @Test
    fun oddRepliesNeitherCrashNorDisappear() {
        val chat = newChat()
        val requests = CopyOnWriteArrayList<String>()
        fun reply(message: String) = 200 to """{"choices":[{"message":$message}]}"""
        use(chat, llm(
            requests, reply("""{"content":"ohne Rolle"}"""),
            reply("""{"role":"assistant","content":[{"type":"thinking","thinking":[]},{"type":"text","text":"in "},{"type":"text","text":"Teilen"}]}"""),
            reply("""{"role":"assistant","content":null}"""), reply("""{"tool_calls":[{"id":"x"}]}"""),
        ))
        for (expected in listOf("ohne Rolle", "in Teilen")) {
            await(chat.send(app, "Hallo"))
            assertNull(chat.error)
            assertEquals("assistant", chat.history.last().getString("role")) // ohne Rolle stürzte die Anzeige ab
            assertEquals(expected, chat.history.last().getString("content"))
        }
        await(chat.send(app, "Hallo"))
        assertTrue(chat.error!!.contains("keinen Text"))
        assertEquals("user", chat.history.last().getString("role"))
        await(chat.retry(app)) // kaputter tool_call: Der halbe Durchlauf muss weg, sonst lehnt der Anbieter jede weitere Anfrage ab
        assertEquals("user", chat.history.last().getString("role"))
        val day = LocalDate.now().dayOfWeek.getDisplayName(java.time.format.TextStyle.FULL, java.util.Locale.GERMAN)
        // Die Uhrzeit steht hinten: Alles davor bleibt gleich und kommt beim Anbieter aus dem Cache
        val messages = JSONObject(requests[1]).getJSONArray("messages")
        assertTrue(messages.getJSONObject(messages.length() - 1).getString("content").contains("Jetzt ist $day, ${LocalDate.now()}T"))
        assertEquals("Hallo", messages.getJSONObject(1).getString("content"))
        assertFalse(chat.history.toString().contains("Jetzt ist"))
    }

    @Test
    fun modelsComeFromTheProviderWithTheirContext() {
        val requests = CopyOnWriteArrayList<String>()
        val url = llm(requests, 200 to """{"data":[{"id":"gross","context_length":2000000},{"id":"Alt"},{"id":"klein","max_model_len":8192},{"id":"mistral","max_context_length":131072}]}""", 200 to """[{"id":"x"}]""")
        assertEquals(listOf(Model("p", "Alt", 0), Model("p", "gross", 2_000_000), Model("p", "klein", 8192), Model("p", "mistral", 131_072)), Agent.models(Provider("p", "", "$url/", "test")))
        assertTrue(requests[0], requests[0].startsWith("GET /models ") && requests[0].contains("Authorization: Bearer test", ignoreCase = true))
        // OpenCode: nur Modelle, die Chat Completions können, Kontextgröße in "limit"
        val opencode = llm(requests, 200 to """{"data":[{"id":"gpt","api":{"responses":{}}},{"id":"kimi","api":{"chat-completions":{}},"limit":{"context":262144}}]}""")
        assertEquals(listOf(Model("p", "kimi", 262_144)), Agent.models(Provider("p", "", opencode, "")))
        assertEquals(listOf(Model("p", "x", 0)), Agent.models(Provider("p", "", url, ""))) // manche Anbieter liefern nur die Liste
        assertEquals(MAX_CONTEXT, newChat().apply { choose(app, Model("p", "gross", 2_000_000)) }.modelLimit)
    }

    @Test
    fun deepSeekGetsAThoughtWithEveryAnswer() {
        val requests = CopyOnWriteArrayList<String>()
        val chat = newChat()
        chat.history.addAll(listOf(message("Hallo"), JSONObject().put("role", "assistant").put("content", "von einem anderen Modell")))
        use(chat, llm(requests, 200 to """{"choices":[{"message":{"content":"ok","reasoning_content":"echt"}}]}""", say("ok"), say("ok")))
        chat.choose(app, Model("p", "deepseek-ai/DeepSeek-V4", 0))
        repeat(2) { await(chat.send(app, "weiter")) }
        fun thoughts(i: Int) = JSONObject(requests[i]).getJSONArray("messages").let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.filter { it.getString("role") == "assistant" }.map { it.optString("reasoning_content") }
        assertEquals(listOf("…", "echt"), thoughts(1))
        chat.choose(app, Model("p", "anderes", 0))
        await(chat.send(app, "weiter"))
        assertEquals(listOf("", "", ""), thoughts(2)) // andere Anbieter lehnen das Feld womöglich ab
    }

    @Test
    fun openCodeGetsASessionPerChat() {
        // Der Testserver spielt Proxy und antwortet so auch für opencode.ai; anderen Anbietern verrät die App nichts davon
        fun head(host: String): String {
            val heads = CopyOnWriteArrayList<String>()
            val server = ServerSocket(0)
            thread(isDaemon = true) {
                server.accept().use { s ->
                    val input = s.getInputStream()
                    val head = StringBuilder()
                    while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                    input.readNBytes(Regex("(?i)content-length: (\\d+)").find(head)!!.groupValues[1].toInt())
                    heads += head.toString().lowercase()
                    val body = say("ok").second
                    s.getOutputStream().write("HTTP/1.1 200 X\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body".toByteArray())
                }
            }
            System.setProperty("http.proxyHost", "127.0.0.1")
            System.setProperty("http.proxyPort", "${server.localPort}")
            try { Agent.request(Provider("p", "", "http://$host/v1", ""), "m", JSONArray(), Effort.STANDARD, "chat-7") }
            finally { System.clearProperty("http.proxyHost"); System.clearProperty("http.proxyPort") }
            return heads.single()
        }
        assertTrue(head("opencode.ai").let { "x-opencode-session: chat-7" in it && "user-agent: tellfit/" in it })
        assertFalse("opencode" in head("andere.invalid"))
    }

    @Test
    fun contextWindowDropsOnlyTheOldestRounds() {
        val chat = newChat()
        repeat(30) {
            chat.history.add(message("Frage$it. " + "x".repeat(1500)))
            chat.history.add(JSONObject().put("role", "assistant").put("content", "y")) // kurz: so fiele ein Schnitt mitten in der Runde auf
        }
        val requests = CopyOnWriteArrayList<String>()
        val ok = 200 to """{"choices":[{"message":{"role":"assistant","content":"ok"}}]}"""
        use(chat, llm(requests, ok, ok, ok, ok, ok))
        fun sent(text: String): List<JSONObject> {
            await(chat.send(app, text))
            assertNull(chat.error)
            val a = JSONObject(requests.last()).getJSONArray("messages")
            return (1 until a.length()).map { a.getJSONObject(it) }
        }
        assertEquals(61, sent("alles").size) // Vorgabe: keine 20-Runden-Grenze mehr

        chat.context = 8_000
        val few = sent("wenig")
        assertTrue("${few.size}", few.size in 3..25)
        assertEquals("user", few.first().getString("role")) // nur ganze Runden
        assertTrue(few.last().getString("content").startsWith("wenig\n"))
        // Ein Foto zählt pauschal, nicht nach seiner Dateigröße: sonst vergäße die KI mit jedem Bild den ganzen Chat
        chat.context = 32_000
        chat.history.add(JSONObject().put("role", "user").put("content", JSONArray().put(JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64," + "A".repeat(300_000))))))
        chat.history.add(JSONObject().put("role", "assistant").put("content", "Schön"))
        assertTrue(sent("mit Foto").size > 60)

        chat.context = MAX_CONTEXT // das Modell kann weniger als eingestellt
        chat.choose(app, Model("p", "klein", 8_000))
        assertTrue(sent("Modellgrenze").size in 3..25)
        assertTrue(sent("z".repeat(90_000)).single().getString("content").startsWith("z".repeat(90_000))) // die letzte Runde geht immer mit
    }

    @Test
    fun failedRoundKeepsFinishedToolCallsAndDropsOldImages() {
        val chat = newChat()
        repeat(3) {
            val image = JSONObject().put("type", "image_url").put("image_url", JSONObject().put("url", "data:image/jpeg;base64,AAAA"))
            chat.history.add(JSONObject().put("role", "user").put("content", JSONArray().put(JSONObject().put("type", "text").put("text", "Foto $it")).put(image)))
        }
        val requests = CopyOnWriteArrayList<String>()
        use(chat, llm(requests, calls("add_item" to """{"kind":"memory","item":{"text":"Milch"}}"""), 500 to "kaputt", say("Steht schon drauf.")))

        await(chat.send(app, "Milch auf die Liste"))
        assertTrue(chat.error!!.contains("500"))
        assertEquals(1, Store.list("memory").size)
        // Die letzte Frage blieb ohne Antwort: Eine Lücke dazwischen, weil manche Server abwechselnde Rollen verlangen, und ihr Bild ist weg
        assertEquals(listOf("user", "user", "user", "assistant", "user", "assistant", "tool"), chat.history.map { it.getString("role") })
        assertEquals("[Bild] Foto 2", chat.history[2].getString("content"))
        assertEquals("[Bild] Foto 0", chat.history[0].getString("content")) // nur die letzten 3 Nachrichten behalten Bilder
        assertTrue(chat.history[1].get("content") is JSONArray)

        // Die nächste Anfrage enthält den erledigten Schritt, das Modell legt also nichts doppelt an
        assertEquals(1, chat.changes.size)
        await(chat.send(app, "Nochmal"))
        assertEquals(0, chat.changes.size) // „Rückgängig“ gilt nur für die letzte Nachricht
        assertNull(chat.error)
        assertTrue(requests.last().contains("tool_call_id"))
        assertEquals("Steht schon drauf.", chat.history.last().getString("content"))
    }

    @Test
    fun entriesArriveInEveryShapeProvidersSendThem() {
        val chat = newChat()
        fun run(tool: String, args: String) = Agent.runTool(tool, args, chat)
        run("add_item", """{"kind":"activity","item":{"name":"Laufen","date":"2026-01-05","minutes":30,"km":5.2}}""")
        run("add_item", """{"kind":"activity","item":"{\"name\":\"Rad\",\"date\":\"2026-01-06\",\"minutes\":20}"}""") // als Text
        assertTrue(run("add_item", """{"kind":"activity","item":{}}""").contains("direkt neben kind"))
        run("add_item", """{"kind":"activity","item":{},"name":"Yoga","date":"2026-02-01","minutes":15}""") // was die KI darauf schickt
        assertEquals(listOf("Laufen", "Rad", "Yoga"), Store.list("activity").map { it.getString("name") })
        assertTrue(Store.list("activity").none { it.has("kind") || it.has("item") })

        val id = Store.list("activity")[0].getInt("id")
        run("update_item", """{"kind":"activity","id":$id,"fields":{"minutes":35},"remove":["km"]}""")
        assertEquals("35 min", amounts(Store.list("activity")[0]))
        run("update_item", """{"kind":"activity","id":$id,"name":"Joggen"}""")
        assertEquals("Joggen", Store.list("activity")[0].getString("name"))
        assertTrue(run("update_item", """{"kind":"activity","id":$id,"fields":{}}""").contains("kam leer an"))

        val january = JSONObject(run("list_items", """{"kind":"activity","from":"2026-01-01","to":"2026-01-31"}"""))
        assertEquals(55, january.getInt("total_minutes"))
        assertEquals(2, january.getJSONArray("entries").length())
        assertEquals(70, JSONObject(run("list_items", """{"kind":"activity","from":null}""")).getInt("total_minutes"))
        assertTrue(run("list_items", """{"kind":"activity","from":"morgen"}""").startsWith("Fehler"))
        // Nur Anfang oder nur Ende: Die andere Seite ist offen
        assertEquals(35, JSONObject(run("list_items", """{"kind":"activity","from":"2026-01-06"}""")).getInt("total_minutes"))
        assertEquals(35, JSONObject(run("list_items", """{"kind":"activity","to":"2026-01-05"}""")).getInt("total_minutes"))
        assertEquals("Gelöscht", run("delete_item", """{"kind":"activity","id":$id}"""))
        assertEquals("Nicht gefunden", run("delete_item", """{"kind":"activity","id":$id}"""))
    }

    @Test
    fun manyEntriesGoInAtOnceAndABadOneDoesNotStopTheRest() {
        val chat = newChat()
        val res = Agent.runTool("add_item", """{"kind":"memory","items":[{"text":"a"},{"name":"b"},{"text":"c"}]}""", chat)
        assertEquals(listOf("a", "c"), Store.list("memory").map { it.getString("text") })
        assertTrue(res, res.startsWith("Fehler: Eintrag 2 fehlt noch")) // vorn, damit der Chat es rot zeigt
        assertTrue(chat.undoChanges())
        assertEquals(0, Store.list("memory").size)
    }

    @Test
    fun everyFieldAnEntryCanHaveIsNamedInTheTools() {
        // Strenge Anbieter lassen nur durch, was hier steht
        val all = setOf("name", "date", "minutes", "km", "workout", "plan", "exercise", "day", "sets", "reps", "weight", "seconds", "needs", "meal", "amount", "unit", "kcal", "protein", "carbs", "fat", "time", "days", "text")
        for ((tool, key) in listOf("add_item" to "item", "update_item" to "fields")) {
            val f = (0 until TOOLS.length()).map { TOOLS.getJSONObject(it).getJSONObject("function") }.first { it.getString("name") == tool }
            val p = f.getJSONObject("parameters").getJSONObject("properties")
            for (o in listOfNotNull(p.getJSONObject(key), p.optJSONObject("items")?.getJSONObject("items"))) assertEquals(all, o.getJSONObject("properties").keys().asSequence().toSet())
        }
    }

    @Test
    fun toolErrorsGoBackToTheModelInsteadOfCrashing() {
        val chat = newChat()
        for ((tool, args) in listOf("add_item" to "{kaputt", "gibtsnicht" to "{}", "add_item" to """{"kind":"activity","item":{"name":"x","date":"2026-01-01","minutes":"eine Stunde"}}"""))
            assertTrue(tool, failed(Agent.runTool(tool, args, chat)))
        assertEquals(0, Store.list("activity").size)
    }
}
