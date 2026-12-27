package app.tellfit

import org.json.JSONObject
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.TemporalAdjusters

/*
 * Punkte stehen nirgends gespeichert, die App rechnet sie aus der Bewegung: Wer einen Eintrag ändert oder löscht, sieht sofort die richtigen.
 * Essen und Gewicht geben absichtlich keine.
 */

/** Ein Tag mit Bewegung. [run]: der wievielte in Folge. */
class Score(val date: LocalDate, val minutes: Int, val km: Double, val run: Int) {
    /** 1 je Minute, 10 für den Tag, 2 mehr für jeden weiteren Tag in Folge, höchstens 10 mehr. */
    val points get() = minutes + 10 + minOf(2 * (run - 1), 10)
}

/** Alle Tage mit Bewegung bis [today], der älteste zuerst. */
fun scores(activity: List<JSONObject>, today: LocalDate): List<Score> {
    val all = mutableListOf<Score>()
    for ((date, entries) in activity.groupBy { LocalDate.parse(it.getString("date")) }.toSortedMap()) {
        if (date > today) break
        val run = all.lastOrNull()?.takeIf { it.date == date.minusDays(1) }?.run ?: 0
        all += Score(date, entries.sumOf { it.getInt("minutes") }, entries.sumOf { it.optDouble("km", 0.0) }, run + 1)
    }
    return all
}

/** Tage in Folge mit Bewegung. Fehlt nur [today] noch, zählt die Serie bis gestern: Der Tag ist ja nicht vorbei. */
fun streak(scores: List<Score>, today: LocalDate): Int = scores.lastOrNull()?.takeIf { it.date >= today.minusDays(1) }?.run ?: 0

fun monday(day: LocalDate): LocalDate = day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))

/** Bestenliste: Montag und Punkte jeder Woche mit Bewegung, die beste zuerst. Bei Gleichstand führt die frühere. */
fun ranking(scores: List<Score>): List<Pair<LocalDate, Int>> =
    scores.groupBy { monday(it.date) }.map { (week, days) -> week to days.sumOf { it.points } }.sortedWith(compareByDescending<Pair<LocalDate, Int>> { it.second }.thenBy { it.first })

/** Woran eine Etappe gemessen wird. */
enum class Track(private val de: String, private val en: String, private val unitDe: String, private val unitEn: String) {
    POINTS("Punkte", "Points", "Punkte", "points"), STREAK("Dranbleiben", "Keeping it up", "Tage in Folge", "days in a row"),
    MINUTES("Zeit", "Time", "Minuten", "minutes"), KM("Strecke", "Distance", "km", "km");

    val title get() = tr(de, en)
    val unit get() = tr(unitDe, unitEn)
}

class Stage(val track: Track, val target: Double, private val de: String, private val en: String) {
    val title get() = tr(de, en)
}

val STAGES = listOf(
    Stage(Track.POINTS, 100.0, "Warmgelaufen", "Warmed up"),
    Stage(Track.POINTS, 500.0, "In Schwung", "Gaining momentum"),
    Stage(Track.POINTS, 1_500.0, "Auf Kurs", "On course"),
    Stage(Track.POINTS, 3_000.0, "Ausdauernd", "Persistent"),
    Stage(Track.POINTS, 6_000.0, "Nicht zu bremsen", "Unstoppable"),
    Stage(Track.POINTS, 10_000.0, "Legendär", "Legendary"),
    Stage(Track.STREAK, 3.0, "Dreierpack", "Three-pack"),
    Stage(Track.STREAK, 7.0, "Ganze Woche", "Full week"),
    Stage(Track.STREAK, 14.0, "Zwei Wochen am Stück", "Two weeks straight"),
    Stage(Track.STREAK, 30.0, "Ganzer Monat", "Full month"),
    Stage(Track.MINUTES, 300.0, "Fünf Stunden", "Five hours"),
    Stage(Track.MINUTES, 1_440.0, "Ein ganzer Tag", "A whole day"),
    Stage(Track.MINUTES, 6_000.0, "Hundert Stunden", "A hundred hours"),
    Stage(Track.KM, 10.0, "Die ersten zehn", "The first ten"),
    Stage(Track.KM, 42.195, "Marathon", "Marathon"),
    Stage(Track.KM, 100.0, "Dreistellig", "Three digits"),
    Stage(Track.KM, 500.0, "Quer durchs Land", "Across the country"),
)

/** Stand einer Etappe: [value] von [Stage.target]; [reached]: der Tag, an dem sie geschafft war. */
class Standing(val stage: Stage, val value: Double, val reached: LocalDate?)

fun standings(scores: List<Score>, today: LocalDate): List<Standing> {
    fun sums(value: (Score) -> Double) = scores.runningFold(0.0) { sum, s -> sum + value(s) }.drop(1)
    val values = mapOf(Track.POINTS to sums { it.points.toDouble() }, Track.STREAK to scores.map { it.run.toDouble() }, Track.MINUTES to sums { it.minutes.toDouble() }, Track.KM to sums { it.km })
    return STAGES.map { stage ->
        val track = values.getValue(stage.track)
        val at = track.indexOfFirst { it >= stage.target - 1e-6 } // Kilometer addieren sich nicht ganz genau
        // Eine gerissene Serie fängt wieder bei 0 an; geschaffte Etappen bleiben geschafft
        Standing(stage, if (stage.track == Track.STREAK) streak(scores, today).toDouble() else track.lastOrNull() ?: 0.0, scores.getOrNull(at)?.date)
    }
}

/** Die nächste offene Etappe je Messgröße. Strecke nur, wenn der Nutzer welche einträgt. */
fun nextStages(standings: List<Standing>): List<Standing> =
    standings.filter { it.reached == null && (it.stage.track != Track.KM || it.value > 0) }.distinctBy { it.stage.track }

/** „320 von 500 Punkte“ */
fun progress(s: Standing): String = tr("${num(s.value, 1)} von ${num(s.stage.target, 1)} ${s.stage.track.unit}", "${num(s.value, 1)} of ${num(s.stage.target, 1)} ${s.stage.track.unit}")

/** Punkte, Rang und Etappen für die KI. */
fun pointsStatus(activity: List<JSONObject>, today: LocalDate): String {
    val scores = scores(activity, today)
    val ranks = ranking(scores)
    val rank = ranks.indexOfFirst { it.first == monday(today) }
    val all = standings(scores, today)
    val reached = all.filter { it.reached == today }.joinToString { tr("„${it.stage.title}“", "“${it.stage.title}”") }
    val next = nextStages(all).joinToString("; ") { tr("„${it.stage.title}“", "“${it.stage.title}”") + " " + progress(it) }
    val now = scores.lastOrNull()?.takeIf { it.date == today }?.points ?: 0
    val total = scores.sumOf { it.points }
    return tr("Punkte heute: $now, insgesamt: $total", "Points today: $now, in total: $total") +
        (if (rank < 0) "" else tr(", diese Woche: ${ranks[rank].second} (Platz ${rank + 1} von ${ranks.size} eigenen Wochen)", ", this week: ${ranks[rank].second} (rank ${rank + 1} of ${ranks.size} own weeks)")) +
        (if (reached.isEmpty()) "" else tr(". Heute erreichte Etappen: ", ". Milestones reached today: ") + reached) + tr(". Nächste Etappen: ", ". Next milestones: ") + next
}
