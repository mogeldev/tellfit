package app.tellfit

import android.content.Context
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import kotlin.math.ceil

/** Wochenziel in Minuten, solange der Nutzer keines gewählt hat: die Empfehlung der WHO für Erwachsene. */
const val DEFAULT_GOAL = 150

fun weekGoal(): Int = Store.list("goals").firstOrNull()?.optInt("minutes")?.takeIf { it > 0 } ?: DEFAULT_GOAL

private fun day(e: JSONObject) = LocalDate.parse(e.getString("date"))

/** Minuten in [activity] von [from] bis [to], je einschließlich. */
fun minutes(activity: List<JSONObject>, from: LocalDate, to: LocalDate): Int = activity.filter { day(it) in from..to }.sumOf { it.getInt("minutes") }

/** Minuten der Woche ab Montag bis [today]. */
fun weekMinutes(activity: List<JSONObject>, today: LocalDate): Int = minutes(activity, monday(today), today)

/** Übungen, die der gewählte Plan für [today] vorsieht. */
fun workout(ctx: Context, today: LocalDate): List<JSONObject> {
    val plan = selectedPlan(ctx)?.getInt("id") ?: return emptyList()
    return Store.list("fitness").filter { it.optInt("plan") == plan && it.getString("day") == Store.DAYS[today.dayOfWeek.value - 1] }
}

/** Die Bewegung, mit der [exercise] am Tag [today] abgehakt ist. */
fun ticked(activity: List<JSONObject>, exercise: JSONObject, today: LocalDate): JSONObject? =
    activity.find { it.optInt("workout") == exercise.getInt("id") && day(it) == today }

/** Dauer einer Übung aus dem Plan. Steht dort keine, geschätzt: je Satz zwei Minuten samt Pause, je Kilometer sechs. */
fun duration(exercise: JSONObject): Int {
    fun value(key: String) = (exercise.opt(key) as? Number)?.toDouble()?.takeIf { it > 0 }
    val sets = value("sets") ?: 1.0
    val minutes = value("minutes")?.let { it * sets } ?: value("seconds")?.let { sets * (it + 60) / 60 } ?: value("km")?.let { it * 6 } ?: (sets * 2)
    return ceil(minutes).toInt().coerceIn(1, 1_440)
}

/** Hakt [exercise] für [today] ab: Sie zählt dann als Bewegung. Noch einmal nimmt es zurück. */
fun tick(exercise: JSONObject, today: LocalDate) {
    val done = ticked(Store.list("activity"), exercise, today)
    if (done != null) Store.remove("activity", done.getInt("id"))
    else Store.add("activity", JSONObject().put("name", exercise.getString("exercise")).put("date", "$today").put("minutes", duration(exercise)).put("km", exercise.opt("km") as? Number).put("workout", exercise.getInt("id")))
}

/** Stand des Nutzers für die KI. Die App rechnet: Sprachmodelle verrechnen sich leicht. */
fun status(ctx: Context, today: LocalDate): String {
    val activity = Store.list("activity")
    val latest = activity.sortedByDescending { it.getString("date") }.take(5).joinToString("; ") { "${it.getString("date")} ${it.getString("name")} ${amounts(it)}" }
    val plan = workout(ctx, today).joinToString("; ") { e -> "${e.getString("exercise")} ${amounts(e)}".trim() + " (id ${e.getInt("id")}" + (if (ticked(activity, e, today) == null) "" else tr(", erledigt", ", done")) + ")" }
    val week = weekMinutes(activity, today)
    val now = minutes(activity, today, today)
    val scores = scores(activity, Store.list("steps"), today)
    val run = streak(scores, today)
    val steps = scores.lastOrNull()?.takeIf { it.date == today }?.steps ?: 0
    return tr("Bewegung heute: $now min, diese Woche: $week von ${weekGoal()} min, Tage in Folge: $run", "Movement today: $now min, this week: $week of ${weekGoal()} min, days in a row: $run") +
        (if (steps == 0) "" else tr(", Schritte heute: $steps", ", steps today: $steps")) +
        (if (plan.isEmpty()) "" else tr(". Training heute laut Plan: ", ". Workout planned for today: ") + plan) +
        (if (latest.isEmpty()) "" else tr(". Zuletzt: ", ". Latest: ") + latest) + ". " + pointsStatus(scores, today)
}

/** An diesen Tagen kommt der Anstupser, ohne "days" an allen. */
fun nudgeDays(n: JSONObject): List<String> = n.optJSONArray("days")?.let { a -> Store.DAYS.filter { d -> (0 until a.length()).any { a.get(it) == d } } } ?: Store.DAYS

/** Wann der Anstupser [n] nach [after] das nächste Mal kommt. */
fun nextNudge(n: JSONObject, after: LocalDateTime): LocalDateTime {
    val time = LocalTime.parse(n.getString("time"))
    val days = nudgeDays(n).map { DayOfWeek.of(Store.DAYS.indexOf(it) + 1) }
    // bis zum selben Wochentag der nächsten Woche: Heute kann die Uhrzeit schon vorbei sein
    return (0L..7L).map { after.toLocalDate().plusDays(it).atTime(time) }.first { it > after && it.dayOfWeek in days }
}
