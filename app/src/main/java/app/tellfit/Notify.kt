package app.tellfit

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.PowerManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/** Einmal pro Prozess: Daten laden, Wecker bei jeder Änderung neu stellen. */
fun initApp(ctx: Context) {
    val app = ctx.applicationContext
    Language.load(app) // zuerst: der Rest zeigt Texte
    Store.load(app.getDatabasePath("tellfit.db"))
    Agent.loadProviders(app) // vor den Chats: ältere Chats übernehmen das zuletzt gewählte Modell
    Agent.load(app.noBackupFilesDir)
    Tracker.load(app.noBackupFilesDir)
    Store.onChange = { if (it == "nudges") Notify.sync(app, edited = true) }
    Steps.sync(app)
    Notify.sync(app) // "Beenden erzwingen" löscht alle Alarme; beim nächsten Start neu planen
}

/** So lange nach seiner Uhrzeit kommt ein verpasster Anstupser noch. */
private const val LATE = 30 * 60_000L

fun millis(t: LocalDateTime): Long = t.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

object Notify {
    const val CHANNEL = "tellfit"
    const val NUDGE_ID = 1
    /** Diesen Chat öffnet ein Tipp auf die Benachrichtigung. */
    const val CHAT = "chat"

    fun show(ctx: Context, title: String, text: String, chat: Chat? = null, id: Int = System.currentTimeMillis().toInt()) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Tellfit", NotificationManager.IMPORTANCE_DEFAULT))
        val pi = PendingIntent.getActivity(ctx, id, Intent(ctx, MainActivity::class.java).putExtra(CHAT, chat?.id), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(
            id,
            Notification.Builder(ctx, CHANNEL)
                .setSmallIcon(android.R.drawable.ic_popup_reminder)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text))
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build(),
        )
    }

    /**
     * Stupst an, wenn seit dem letzten Aufruf ein Anstupser fällig wurde, und stellt einen Wecker für den nächsten. Der ruft wieder hierher.
     * Mehrere zugleich fällige ergeben einen. [edited]: nach einer Änderung; ein Anstupser für eine Uhrzeit, die schon vorbei war, kommt nicht sofort.
     */
    fun sync(ctx: Context, edited: Boolean = false) = synchronized(Store) {
        val now = System.currentTimeMillis()
        val prefs = Agent.prefs(ctx)
        val since = maxOf(prefs.getLong("nudged_until", now), now - if (edited) 60_000 else LATE)
        prefs.edit().putLong("nudged_until", now).apply()
        fun next(after: Long) = Store.list("nudges").minOfOrNull { millis(nextNudge(it, LocalDateTime.ofInstant(Instant.ofEpochMilli(after), ZoneId.systemDefault()))) }
        next(since)?.let { if (it <= now) nudge(ctx) }

        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(ctx, 0, Intent(ctx, AlarmReceiver::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val at = next(now) ?: return@synchronized am.cancel(pi)
        try {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } catch (_: SecurityException) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }

    /** Die KI schreibt etwas Motivierendes in ihren Anstupser-Chat, ihre Worte kommen als Benachrichtigung. Antwortet sie nicht, springt ein fester Satz ein. */
    fun nudge(ctx: Context): Job {
        val app = ctx.applicationContext
        // immediate: Vom Wecker aus startet der Dienst sofort, solange Android das erlaubt. Die KI legt Anstupser auf einem anderen Thread an
        return Agent.scope.launch(Dispatchers.Main.immediate) {
            WorkService.begin(app) // bis die Benachrichtigung steht
            try {
                val chat = if (Agent.provider(Agent.lastModel) == null) null else Agent.nudgeChat(app)
                if (chat?.busy == true) return@launch // der Nutzer unterhält sich dort gerade
                chat?.send(app, NUDGE, quiet = true)?.join()
                val words = chat?.takeUnless { it.unanswered }?.history?.lastOrNull()?.optString("content")
                show(app, "Tellfit", words ?: tr("Zeit für etwas Bewegung! Schon zehn Minuten Spazieren zählen.", "Time to move a little! Even a ten-minute walk counts."), chat, NUDGE_ID)
            } finally { WorkService.end() }
        }
    }
}

/**
 * Läuft, solange die KI arbeitet. Ohne Vordergrunddienst friert Android die App kurz nach dem Verlassen ein und trennt ihre Verbindungen.
 * [begin] und [end] nur auf dem Main-Thread.
 */
class WorkService : Service() {
    // Bei ausgeschaltetem Bildschirm schliefe der Prozessor sonst mitten in der Arbeit ein. Höchstens so lange wie onTimeout
    private val awake by lazy { getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "tellfit:arbeit").apply { setReferenceCounted(false) } }

    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel("arbeit", tr("Arbeitet im Hintergrund", "Working in the background"), NotificationManager.IMPORTANCE_LOW))
        val note = Notification.Builder(this, "arbeit").setSmallIcon(android.R.drawable.stat_notify_sync).setContentTitle(tr("Tellfit arbeitet …", "Tellfit is working …"))
            .setContentIntent(PendingIntent.getActivity(this, -1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE))
        startForeground(-1, note.build(), ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        instance = this
        awake.acquire(6 * 3_600_000L)
        if (running == 0) finish() // war schon fertig, bevor der Dienst lief
        return START_NOT_STICKY
    }

    /** Android 15 erlaubt höchstens 6 Stunden am Tag im Hintergrund und beendet sonst die App. */
    override fun onTimeout(startId: Int, fgsType: Int) = finish()

    private fun finish() {
        instance = null
        awake.release()
        stopSelf()
    }

    companion object {
        private var running = 0
        private var instance: WorkService? = null // erst nach startForeground: vorher stoppen ließe die App abstürzen

        fun begin(ctx: Context) {
            // Aus dem Hintergrund verbietet Android den Start: dann wie ohne Dienst weiterarbeiten
            if (running++ == 0) runCatching { ctx.startForegroundService(Intent(ctx, WorkService::class.java)) }
        }

        fun end() {
            if (--running == 0) instance?.finish()
        }
    }
}

/** Wecker, Neustart, Update der App, neue Uhrzeit oder Zeitzone: [initApp] stupst bei Bedarf an, plant neu und startet den Schrittzähler. */
class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // Direkt nach dem Einschalten verbietet Android 15 den Vordergrunddienst und beendet die App: Verpasstes fällt dann aus
        if (intent.action == Intent.ACTION_BOOT_COMPLETED) Agent.prefs(ctx).edit().putLong("nudged_until", System.currentTimeMillis()).apply()
        initApp(ctx)
    }
}
