package app.tellfit

import android.app.NotificationManager
import android.os.Looper
import kotlinx.coroutines.Job
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import java.io.File
import java.net.ServerSocket
import kotlin.concurrent.thread

/** Was Tests mit einer KI brauchen: ein kleiner LLM-Server und leere Chats. */
abstract class LlmTest {
    protected val app = RuntimeEnvironment.getApplication()
    protected val nm get() = shadowOf(app.getSystemService(NotificationManager::class.java))

    /** Wie nach einem Prozessstart, mit leerer Datenbank. */
    protected fun start() {
        Store.load(app.getDatabasePath("tellfit.db")) // dieselbe Datei öffnet initApp
        initApp(app)
    }

    /** Mini-LLM-Server: beantwortet Anfragen der Reihe nach mit (Status, Body) und merkt sich die Anfragen. */
    protected fun llm(requests: MutableList<String>, vararg replies: Pair<Int, String>, header: String = ""): String {
        val server = ServerSocket(0)
        thread(isDaemon = true) {
            for ((status, body) in replies) server.accept().use { s ->
                val input = s.getInputStream()
                val head = StringBuilder()
                while (!head.endsWith("\r\n\r\n")) head.append(input.read().toChar())
                val length = Regex("(?i)content-length: (\\d+)").find(head)?.groupValues?.get(1)?.toInt()
                requests += if (length == null) head.toString() else String(input.readNBytes(length)) // GET: der Kopf
                val bytes = body.toByteArray()
                s.getOutputStream().write("HTTP/1.1 $status X\r\n${header}Content-Length: ${bytes.size}\r\nConnection: close\r\n\r\n".toByteArray() + bytes)
            }
        }
        return "http://127.0.0.1:${server.localPort}"
    }

    protected fun newChat(): Chat {
        Store.onChange = {}
        Store.load(File.createTempFile("leer", ".db").apply { delete() }) // der System-Prompt liest das Gedächtnis
        return Chat(File.createTempFile("chat", ".json").apply { delete() })
    }

    protected fun use(chat: Chat, url: String) {
        Agent.saveProviders(app, listOf(Provider("p", "Test", url, "")))
        chat.choose(app, Model("p", "m", 0))
    }

    protected fun message(text: String) = JSONObject().put("role", "user").put("content", text)

    protected fun await(job: Job) {
        while (!job.isCompleted) { shadowOf(Looper.getMainLooper()).idle(); Thread.sleep(5) }
    }

    protected fun calls(vararg calls: Pair<String, String>) = 200 to JSONObject().put("choices", JSONArray().put(JSONObject().put("message", JSONObject().put("role", "assistant").put("content", JSONObject.NULL)
        .put("tool_calls", JSONArray(calls.mapIndexed { i, (name, args) -> JSONObject().put("id", "c$i").put("type", "function").put("function", JSONObject().put("name", name).put("arguments", args)) }))))).toString()

    protected fun say(text: String) = 200 to """{"choices":[{"message":{"role":"assistant","content":"$text"}}]}"""

    /** Jeder tool_call hat genau eine Antwort, sonst lehnen Anbieter die nächste Anfrage ab. */
    protected fun assertComplete(chat: Chat) {
        val asked = chat.history.flatMap { m -> m.optJSONArray("tool_calls")?.let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("id") } }.orEmpty() }
        assertEquals(asked, chat.history.filter { it.getString("role") == "tool" }.map { it.getString("tool_call_id") })
    }
}
