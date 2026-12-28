package app.tellfit

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.compose.runtime.mutableIntStateOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.TextStyle

/** Eine Änderung an einem Eintrag; [before] und [after] sind sein JSON in der Datenbank, null: gab es nicht. */
class Change(val kind: String, val id: Int, val before: String?, val after: String?)

/** Eine wählbare Übung. [needs]: was man bei ihr einträgt, aus [Store.AMOUNTS]. [id] ist 0 bei Übungen aus dem Katalog, die eigenen stehen in "exercises". */
class Exercise(val name: String, val needs: List<String>, val id: Int = 0)

/**
 * Alle Einträge in SQLite: Tabelle items(id, kind, data), data = Felder des Eintrags als JSON.
 * UI und KI-Agent arbeiten auf denselben Funktionen.
 */
object Store {
    val KINDS = listOf("activity", "plans", "exercises", "fitness", "food", "weight", "goals", "nudges", "memory", "steps", "routes")
    /** Davon gibt es je Tag höchstens einen Eintrag. */
    private val DAILY = listOf("weight", "steps")
    /** So stehen die Tage in der Datenbank, in jeder Sprache. Zum Anzeigen: [dayName]. */
    val DAYS = listOf("Mo", "Di", "Mi", "Do", "Fr", "Sa", "So")
    /** Was man bei einer Übung eintragen kann, in der Reihenfolge der Eingabefelder. */
    val AMOUNTS = listOf("sets", "reps", "weight", "seconds", "minutes", "km")

    private class Preset(val de: String, val en: String, vararg val needs: String)
    private val CATALOG = listOf(
        Preset("Kniebeuge", "Squats", "sets", "reps", "weight"),
        Preset("Kreuzheben", "Deadlift", "sets", "reps", "weight"),
        Preset("Bankdrücken", "Bench press", "sets", "reps", "weight"),
        Preset("Schulterdrücken", "Shoulder press", "sets", "reps", "weight"),
        Preset("Klimmzüge", "Pull-ups", "sets", "reps", "weight"), // Zusatzgewicht, negativ: Unterstützung
        Preset("Rudern (Langhantel)", "Barbell row", "sets", "reps", "weight"),
        Preset("Liegestütze", "Push-ups", "sets", "reps"),
        Preset("Dips", "Dips", "sets", "reps", "weight"),
        Preset("Ausfallschritte", "Lunges", "sets", "reps", "weight"),
        Preset("Beinpresse", "Leg press", "sets", "reps", "weight"),
        Preset("Bizepscurls", "Biceps curls", "sets", "reps", "weight"),
        Preset("Trizepsdrücken", "Triceps extensions", "sets", "reps", "weight"),
        Preset("Plank", "Plank", "sets", "seconds"),
        Preset("Crunches", "Crunches", "sets", "reps"),
        Preset("Burpees", "Burpees", "sets", "reps"),
        Preset("Seilspringen", "Skipping rope", "sets", "minutes"),
        Preset("Laufen", "Running", "minutes", "km"),
        Preset("Radfahren", "Cycling", "minutes", "km"),
        Preset("Rudergerät", "Rowing machine", "minutes", "km"),
        Preset("Dehnen", "Stretching", "minutes"),
    )

    private fun ownExercises() = list("exercises").map { e -> Exercise(e.getString("name"), e.getJSONArray("needs").let { a -> AMOUNTS.filter { n -> (0 until a.length()).any { a.opt(it) == n } } }, e.getInt("id")) }

    /** Alle wählbaren Übungen: zuerst die eigenen, dann der Katalog in der Sprache der App. */
    fun exercises(): List<Exercise> = ownExercises() + CATALOG.map { Exercise(tr(it.de, it.en), it.needs.toList()) }

    /** Die Übung zu einem Namen, groß/klein egal. Im Plan steht der Name selbst, nach einem Sprachwechsel auch der aus der anderen Sprache. */
    fun exercise(name: String): Exercise? {
        fun same(other: String) = other.trim().equals(name.trim(), ignoreCase = true)
        return ownExercises().find { same(it.name) } ?: CATALOG.firstNotNullOfOrNull { p -> listOf(p.de, p.en).find(::same)?.let { Exercise(it, p.needs.toList()) } }
    }

    private val REQUIRED = mapOf(
        "activity" to listOf("name", "date", "minutes"), // geschaffte Bewegung; "workout": die abgehakte Übung aus "fitness", "route": die aufgezeichnete Strecke aus "routes"
        "plans" to listOf("name"),
        "exercises" to listOf("name", "needs"), // eigene Übungen zusätzlich zum Katalog
        "fitness" to listOf("exercise", "day"),
        "food" to listOf("name", "date", "kcal"), // Ernährungstagebuch, Nährwerte für die gegessene Menge
        "weight" to listOf("date", "weight"), // Körpergewicht, eines je Tag
        "goals" to emptyList(), // Bewegung je Woche, Nährwerte je Tag und Zielgewicht, höchstens ein Eintrag
        "nudges" to listOf("time"), // wann die KI von sich aus anstupst; ohne "days" täglich
        "memory" to listOf("text"), // was die KI in jedem Chat wissen soll
        "steps" to listOf("date", "steps"), // vom Schrittzähler, einer je Tag
        "routes" to listOf("points"), // Strecken, siehe encode. Für sich, weil sie groß sind: Die Liste der Bewegungen soll sie nicht jedes Mal mitlesen
    )

    private var db: SQLiteDatabase? = null

    /** Compose beobachtet diesen Zähler: jede Änderung zeichnet die UI neu. */
    val version = mutableIntStateOf(0)

    /** Läuft nach jeder Änderung mit der betroffenen Liste (Wecker neu stellen). */
    var onChange: (String) -> Unit = {}

    /** Sammelt Änderungen, solange [record] läuft. */
    private var log: MutableList<Change>? = null

    @Synchronized
    fun load(f: File) {
        if (db?.path == f.path) return
        db?.close()
        f.parentFile?.mkdirs() // databases/ existiert beim ersten Start noch nicht
        // Android löscht eine beschädigte Datenbank sonst ohne Meldung: aufheben, vielleicht lässt sich noch etwas retten
        db = SQLiteDatabase.openOrCreateDatabase(f.path, null) { f.renameTo(File("${f.path}.kaputt")) }.apply {
            // AUTOINCREMENT: gelöschte IDs werden nie wiederverwendet (der Agent merkt sich IDs)
            execSQL("CREATE TABLE IF NOT EXISTS items (id INTEGER PRIMARY KEY AUTOINCREMENT, kind TEXT NOT NULL, data TEXT NOT NULL)")
        }
    }

    private fun db() = db ?: error(tr("Store nicht geladen", "Store not loaded"))

    @Synchronized
    fun list(kind: String): List<JSONObject> {
        checkKind(kind)
        return db().rawQuery("SELECT id, data FROM items WHERE kind = ? ORDER BY id", arrayOf(kind)).use { c ->
            generateSequence { if (c.moveToNext()) JSONObject(c.getString(1)).put("id", c.getInt(0)) else null }.toList()
        }
    }

    /** Manche Modelle füllen jedes Feld mit 0 oder raten eine id: Zwei Bewegungen am Tag gälten sonst als dieselbe Übung, und die zweite ersetzte die erste. */
    private fun dropUnknownWorkout(kind: String, fields: JSONObject) {
        if (kind == "activity" && !fields.isNull("workout") && list("fitness").none { it.getInt("id") == fields.optInt("workout") }) fields.remove("workout")
    }

    @Synchronized
    fun add(kind: String, item: JSONObject): JSONObject {
        checkKind(kind)
        item.keys().asSequence().filter { item.isNull(it) || it == "id" }.toList().forEach { item.remove(it) }
        dropUnknownWorkout(kind, item)
        // Davon gibt es nur eines (am Tag): Ein zweites ersetzt das erste
        twin(kind, item, 0)?.let { return update(kind, it.getInt("id"), item)!! }
        // Zweimal am Tag dieselbe Übung aus dem Plan abgehakt, z. B. vom Nutzer und von der KI: zählt einmal
        if (kind == "activity" && item.has("workout")) list(kind).find { it.opt("workout") == item.get("workout") && it.optString("date") == item.optString("date") }?.let { return update(kind, it.getInt("id"), item)!! }
        validate(kind, item)
        complete(kind, item)
        val id = insert(kind, item)
        changed(kind)
        return item.put("id", id)
    }

    @Synchronized
    fun update(kind: String, id: Int, fields: JSONObject): JSONObject? {
        checkKind(kind)
        val merged = get(kind, id) ?: return null
        dropUnknownWorkout(kind, fields)
        val name = merged.optString(if (kind == "exercises") "name" else "exercise")
        fields.keys().forEach { if (fields.isNull(it)) merged.remove(it) else merged.put(it, fields.get(it)) } // null entfernt das Feld; eine fremde id verwirft write
        // Aus Kniebeugen wird Laufen: Deren Gewicht gilt dann nicht mehr
        val other = kind == "fitness" && merged.optString("exercise") != name
        if (other) exercise(merged.optString("exercise"))?.let { e -> AMOUNTS.filter { it !in e.needs && fields.isNull(it) }.forEach(merged::remove) }
        validate(kind, merged, fields)
        require(kind != "weight" || !fields.has("date") || twin(kind, merged, id) == null) { tr("Für diesen Tag gibt es schon ein Gewicht", "There is already a weight for this day") }
        complete(kind, merged)
        val renamed = if (kind == "exercises" && merged.getString("name") != name) list("fitness").filter { it.optString("exercise").trim().equals(name.trim(), ignoreCase = true) } else emptyList()
        // Was mit der alten Übung abgehakt wurde, bleibt geschafft, gilt aber nicht für die neue
        val done = if (other) list("activity").filter { it.optInt("workout") == id } else emptyList()
        transaction {
            write(kind, id, merged)
            done.forEach { write("activity", it.getInt("id"), it.apply { remove("workout") }) }
            renamed.forEach { write("fitness", it.getInt("id"), it.put("exercise", merged.getString("name"))) } // die Pläne kennen nur den Namen
        }
        changed(kind)
        if (renamed.isNotEmpty()) changed("fitness")
        if (done.isNotEmpty()) changed("activity")
        return merged.put("id", id)
    }

    /** Der Eintrag [id] allein, ohne die ganze Liste zu lesen. */
    @Synchronized
    fun get(kind: String, id: Int): JSONObject? =
        db().rawQuery("SELECT data FROM items WHERE id = ? AND kind = ?", arrayOf("$id", kind)).use { if (it.moveToFirst()) JSONObject(it.getString(0)).put("id", id) else null }

    /** Ein Trainingsplan nimmt seine Übungen mit, eine Bewegung ihre Strecke. false: gibt es nicht. */
    @Synchronized
    fun remove(kind: String, id: Int): Boolean {
        checkKind(kind)
        if (list(kind).none { it.getInt("id") == id }) return false
        transaction {
            if (kind == "activity") get(kind, id)?.optInt("route")?.takeIf { get("routes", it) != null }?.let { delete("routes", it) }
            children(kind, id).forEach { delete("fitness", it) }
            delete(kind, id) // zuletzt: undo läuft rückwärts und braucht den Plan vor seinen Übungen
        }
        changed(kind)
        return true
    }

    /** Führt [block] aus und hängt alles, was er ändert, an [into] an. */
    @Synchronized
    fun <T> record(into: MutableList<Change>, block: () -> T): T {
        log = into
        try { return block() } finally { log = null }
    }

    /** Macht [changes] rückgängig. Was seither erneut geändert wurde, bleibt, wie es ist; dann false. */
    @Synchronized
    fun undo(changes: List<Change>): Boolean {
        var all = true
        // Welcher Tag schon ein Gewicht oder Schritte hat: einmal gelesen und mitgeführt. [twin] je Änderung dauerte bei Jahren voller Einträge zu lange
        val days = HashMap<Int, String>()
        for (kind in DAILY) if (changes.any { it.kind == kind }) list(kind).forEach { days[it.getInt("id")] = kind + it.optString("date") }
        val taken = HashSet(days.values)
        transaction {
            for (c in changes.asReversed()) {
                val before = c.before?.let(::JSONObject)
                val day = before?.takeIf { c.kind in DAILY }?.let { c.kind + it.optString("date") }
                val possible = raw(c.id) == c.after && when {
                    // der Nutzer hat inzwischen selbst etwas für den Tag eingetragen
                    day != null -> day !in taken || days[c.id] == day
                    before == null -> children(c.kind, c.id).isEmpty() // der Nutzer hat inzwischen etwas in den neuen Plan getan
                    twin(c.kind, before, c.id) != null -> false // ebenso bei den Zielen
                    c.kind == "fitness" -> raw(before.optInt("plan")) != null // der Plan dazu ist inzwischen gelöscht
                    else -> true
                }
                if (!possible) { all = false; continue }
                if (before == null) delete(c.kind, c.id)
                else db().insertWithOnConflict("items", null, ContentValues().apply { put("id", c.id); put("kind", c.kind); put("data", c.before) }, SQLiteDatabase.CONFLICT_REPLACE)
                days.remove(c.id)?.let(taken::remove)
                if (day != null) { days[c.id] = day; taken.add(day) }
            }
        }
        changes.map { it.kind }.distinct().forEach(::changed)
        return all
    }

    /** Alle Einträge als [{id, kind, data}] für ein Backup. */
    @Synchronized
    fun export(): JSONArray = db().rawQuery("SELECT id, kind, data FROM items ORDER BY id", null).use { c ->
        JSONArray(generateSequence { if (c.moveToNext()) JSONObject().put("id", c.getInt(0)).put("kind", c.getString(1)).put("data", JSONObject(c.getString(2))) else null }.toList())
    }

    /**
     * Ersetzt alle Einträge durch die aus [export], ganz oder gar nicht. Die IDs bleiben, Chats und Pläne verweisen darauf.
     * Liefert, wie viele fehlen, weil die Oberfläche mit ihnen abstürzte (Datei von Hand geändert).
     */
    @Synchronized
    fun replaceAll(items: JSONArray): Int {
        val rows = (0 until items.length()).map(items::getJSONObject)
        val single = HashSet<String>() // Tage mit Gewicht oder Schritten, dazu die Ziele: Eine Abfrage je Zeile dauerte bei Jahren voller Einträge zu lange
        var kept = 0
        transaction {
            // Übungen vor ihrem Plan löschen und nach ihm anlegen: [undo] läuft rückwärts
            for (kind in KINDS.reversed()) list(kind).forEach { delete(kind, it.getInt("id")) }
            for (kind in KINDS) for (row in rows.filter { it.optString("kind") == kind }) {
                val item = row.getJSONObject("data")
                try {
                    require(row.getInt("id") > 0)
                    if (kind == "fitness") require(item.has("plan"))
                    validate(kind, item, JSONObject()) // nichts Neues: Was ältere Versionen erlaubten, bleibt erlaubt
                    if (kind in DAILY || kind == "goals") require(single.add(kind + item.optString("date")))
                } catch (_: Exception) { continue }
                insert(kind, item, row.getInt("id"))
                kept++
            }
        }
        KINDS.forEach(::changed)
        return rows.size - kept
    }

    private fun transaction(block: () -> Unit) {
        val db = db()
        db.beginTransaction()
        try {
            block()
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
    }

    /** Was mit dem Eintrag [id] gelöscht wird: ids aus "fitness". */
    private fun children(kind: String, id: Int): List<Int> =
        if (kind == "plans") list("fitness").filter { it.optInt("plan") == id }.map { it.getInt("id") } else emptyList()

    /** Was es nur einmal gibt: Gewicht und Schritte eines Tages und die Ziele. Der andere Eintrag als [id], der denselben Platz belegt. */
    private fun twin(kind: String, item: JSONObject, id: Int): JSONObject? = when (kind) {
        in DAILY -> list(kind).find { it.getInt("id") != id && it.optString("date") == item.optString("date") }
        "goals" -> list(kind).find { it.getInt("id") != id }
        else -> null
    }

    private fun raw(id: Int): String? =
        db().rawQuery("SELECT data FROM items WHERE id = ?", arrayOf("$id")).use { if (it.moveToFirst()) it.getString(0) else null }

    private fun delete(kind: String, id: Int) {
        log?.add(Change(kind, id, raw(id), null))
        db().delete("items", "id = ?", arrayOf("$id"))
    }

    /** [id] null: die nächste freie. */
    private fun insert(kind: String, item: JSONObject, id: Int? = null): Int {
        item.remove("id")
        val data = json(item)
        val new = db().insertOrThrow("items", null, ContentValues().apply { put("id", id); put("kind", kind); put("data", data) }).toInt()
        log?.add(Change(kind, new, null, data))
        return new
    }

    private fun write(kind: String, id: Int, item: JSONObject) {
        item.remove("id")
        val data = json(item)
        log?.add(Change(kind, id, raw(id), data))
        db().update("items", ContentValues().apply { put("data", data) }, "id = ? AND kind = ?", arrayOf("$id", kind))
    }

    /**
     * Der Umweg über UTF-8 ersetzt halbe Emojis: SQLite verschluckt sonst das Zeichen danach, und die ganze Liste ist unlesbar.
     * Zeilen über 2 MB kann Android nicht mehr lesen (600.000 Zeichen sind höchstens 1,8 MB).
     */
    private fun json(item: JSONObject): String =
        String(item.toString().toByteArray()).also { require(it.length <= 600_000) { tr("Eintrag ist zu lang", "Entry is too long") } }

    /** Felder, die der Store selbst setzt: Mahlzeit und Plan, wenn eindeutig. */
    private fun complete(kind: String, item: JSONObject) {
        if (kind == "food" && !item.has("meal")) item.put("meal", Meal.SNACK.key)
        if (kind != "fitness" || item.has("plan")) return
        val all = list("plans")
        require(all.size <= 1) { tr("Feld 'plan' fehlt, vorhanden: $all", "Field 'plan' is missing, available: $all") }
        item.put("plan", (all.firstOrNull() ?: add("plans", JSONObject().put("name", tr("Mein Plan", "My plan")))).getInt("id"))
    }

    private fun checkKind(kind: String) = require(kind in KINDS) { tr("Unbekannte Liste '$kind', erlaubt: $KINDS", "Unknown list '$kind', allowed: $KINDS") }

    /** [sent]: was davon gerade neu ist. Ältere Versionen erlaubten mehr, solche Einträge müssen sich weiter ändern lassen. */
    private fun validate(kind: String, item: JSONObject, sent: JSONObject = item) {
        REQUIRED.getValue(kind).forEach { require(item.optString(it).isNotBlank()) { tr("Feld '$it' fehlt", "Field '$it' is missing") } }
        if (kind == "memory") require(item.getString("text").length <= MAX_MEMORY) { tr("text darf höchstens $MAX_MEMORY Zeichen haben", "text may have at most $MAX_MEMORY characters") } // geht mit jeder Anfrage an die KI
        if (kind == "nudges") {
            require(runCatching { LocalTime.parse(item.get("time") as String) }.isSuccess) { tr("time muss das Format HH:mm haben", "time must have the format HH:mm") }
            if (item.has("days")) require((item.get("days") as? JSONArray)?.let { a -> a.length() > 0 && (0 until a.length()).all { a.get(it) in DAYS } } == true) { tr("days muss eine Liste aus $DAYS sein", "days must be a list of $DAYS") }
        }
        if (kind == "routes" && sent.has("points")) require(runCatching { decode(item.get("points") as String) }.isSuccess) { tr("points ist keine Strecke", "points is not a route") }
        if (kind == "activity") require(item.opt("workout").let { it == null || it is Int }) { tr("workout muss die id einer Übung aus fitness sein", "workout must be the id of an exercise from fitness") }
        if ((kind == "food" || kind == "activity" || kind in DAILY) && (sent.has("date") || sent.length() == 0 || sent === item)) {
            require(isDate(item.get("date"))) { tr("date muss das Format yyyy-MM-dd haben", "date must have the format yyyy-MM-dd") }
        }
        if (kind == "activity" && sent.has("date")) require(LocalDate.parse(item.getString("date")) <= LocalDate.now()) { tr("date liegt in der Zukunft, activity ist nur für schon gemachte Bewegung", "date is in the future, activity is only for movement already done") }
        if (kind == "food") {
            if (item.has("meal")) requireNotNull(Meal.of(item)) { tr("meal muss einer von ${Meal.entries.map { it.key }} sein", "meal must be one of ${Meal.entries.map { it.key }}") }
            if (item.has("unit")) require(item.get("unit") in listOf("g", "ml")) { tr("unit muss g oder ml sein", "unit must be g or ml") }
        }
        if (kind == "goals") require(GOALS.any(item::has)) { tr("Mindestens eines der Felder $GOALS fehlt", "At least one of the fields $GOALS is missing") }
        // Text wie "8-12" zeigt die Oberfläche sonst als 0 an
        val numbers = when (kind) { "activity" -> listOf("minutes", "km", "steps", "kcal", "route"); "steps" -> listOf("steps"); "fitness" -> AMOUNTS; "food" -> NUTRIENTS + "amount"; "goals" -> GOALS; "weight" -> listOf("weight"); else -> emptyList() }
        numbers.forEach { if (sent.has(it) && item.has(it)) require(item.opt(it) is Number && item.getLong(it) in Int.MIN_VALUE..Int.MAX_VALUE) { tr("$it muss eine Zahl sein", "$it must be a number") } }
        // Auch aus einem Backup: Daraus rechnet die App Punkte und Verlauf
        if (kind == "activity" || kind == "goals") {
            if (item.has("minutes")) require(item.optDouble("minutes") in 1.0..if (kind == "goals") 10_080.0 else 1_440.0) { tr("minutes hat keinen möglichen Wert", "minutes does not have a possible value") }
            if (item.has("km")) require(item.optDouble("km") in 0.0..1_000.0) { tr("km hat keinen möglichen Wert", "km does not have a possible value") }
        }
        if (kind == "steps" || kind == "activity" && sent.has("steps")) if (item.has("steps")) require(item.optDouble("steps") in 0.0..MAX_STEPS_A_DAY.toDouble()) { tr("steps hat keinen möglichen Wert", "steps does not have a possible value") }
        if (kind == "activity" && sent.has("kcal") && item.has("kcal")) require(item.optDouble("kcal") in 0.0..100_000.0) { tr("kcal hat keinen möglichen Wert", "kcal does not have a possible value") }
        // Ebenso: Mit einem Gewicht von 0 oder einer Billion kcal ließe sich nichts mehr zeichnen
        if (kind in listOf("food", "weight", "goals")) (NUTRIENTS + "amount" + "weight").filter(item::has).forEach {
            val v = item.optDouble(it)
            require(if (it == "weight") v in 1.0..1_000.0 else v in 0.0..100_000.0) { tr("$it hat keinen möglichen Wert", "$it does not have a possible value") }
        }
        if (kind == "exercises") {
            require((item.get("needs") as? JSONArray)?.let { a -> (0 until a.length()).all { a.opt(it) in AMOUNTS } } == true) { tr("needs muss eine Liste aus $AMOUNTS sein", "needs must be a list of $AMOUNTS") }
            if (sent.has("name")) exercise(item.getString("name"))?.let { require(it.id != 0 && it.id == item.optInt("id")) { tr("Die Übung '${it.name}' gibt es schon", "The exercise '${it.name}' already exists") } }
        }
        // Gewicht darf negativ sein: Klimmzüge mit Unterstützung
        if (kind == "fitness") (AMOUNTS - "weight").forEach { if (sent.has(it) && item.has(it)) require(item.getDouble(it) >= 0) { tr("$it darf nicht negativ sein", "$it must not be negative") } }
        if (kind == "fitness") require(item.getString("day") in DAYS) { tr("day muss einer von $DAYS sein", "day must be one of $DAYS") }
        if (kind == "fitness" && item.has("plan")) require(list("plans").any { it.get("id") == item.get("plan") }) { tr("plan muss die id eines Eintrags aus 'plans' sein", "plan must be the id of an entry from 'plans'") }
    }

    private fun isDate(v: Any?) = runCatching { LocalDate.parse(v as String).year in 1..9999 }.getOrDefault(false)

    private fun changed(kind: String) {
        version.intValue++
        onChange(kind)
    }
}

/** Längste Notiz im KI-Gedächtnis, in Zeichen. */
const val MAX_MEMORY = 500
/** Felder in "goals": Bewegung je Woche, Nährwerte je Tag, Zielgewicht. */
private val GOALS = listOf("minutes") + NUTRIENTS + "weight"

/** Der gewählte Trainingsplan, sonst der erste; null: es gibt keinen. */
fun selectedPlan(ctx: Context): JSONObject? {
    val selected = Agent.prefs(ctx).getInt("plan", 0)
    return Store.list("plans").let { all -> all.find { it.getInt("id") == selected } ?: all.firstOrNull() }
}

/** Wochentag zu einem Eintrag aus [Store.DAYS], kurz (Mo) oder ausgeschrieben (Montag). */
fun dayName(day: String, full: Boolean = false): String {
    val d = DayOfWeek.of(Store.DAYS.indexOf(day) + 1)
    return if (full) d.getDisplayName(TextStyle.FULL, Language.current.locale) else tr(day, d.name.take(3).lowercase().replaceFirstChar(Char::uppercase))
}
