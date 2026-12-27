package app.tellfit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONArray
import org.json.JSONObject

/** Offene Seite im Fitness-Tab: Training, Ernährung oder Gewicht. */
private var fitnessPage by mutableIntStateOf(0)

@Composable
internal fun FitnessTab() = Column {
    TabRow(fitnessPage, containerColor = Color.Transparent) {
        listOf(tr("Training", "Workout"), tr("Ernährung", "Nutrition"), tr("Gewicht", "Weight")).forEachIndexed { i, title -> Tab(i == fitnessPage, { fitnessPage = i }, text = { Text(title, maxLines = 1) }) }
    }
    when (fitnessPage) { 0 -> WorkoutPage(); 1 -> NutritionPage(); else -> WeightPage() }
}

/** Mehrere Trainingspläne, jeder mit Montag bis Sonntag. Die Auswahl bleibt über Neustarts gemerkt. */
@Composable
private fun WorkoutPage() {
    var editing by remember { mutableStateOf<JSONObject?>(null) }
    val prefs = Agent.prefs(LocalContext.current)
    var selected by remember { mutableIntStateOf(prefs.getInt("plan", 0)) }
    var naming by remember { mutableStateOf<JSONObject?>(null) } // ohne id: neu
    var deleting by remember { mutableStateOf<Int?>(null) } // id: Löscht die KI den Plan inzwischen selbst, darf die Rückfrage nicht den nächsten meinen
    var menu by remember { mutableStateOf(false) }
    val plans = watch("plans")
    val planItem = plans.find { it.getInt("id") == selected } ?: plans.firstOrNull()
    val plan = planItem?.getInt("id")
    val exercises = watch("fitness").filter { it.optInt("plan") == plan }
    val newTitle = tr("Neuer Trainingsplan", "New workout plan")
    fun select(id: Int) { selected = id; prefs.edit().putInt("plan", id).apply() }

    Column {
        Header(tr("Trainingspläne", "Workout plans")) {
            IconButton({ naming = JSONObject() }) { Icon(Icons.Default.Add, newTitle) }
            if (planItem != null) Box {
                IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, tr("Plan bearbeiten", "Edit plan")) }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text(tr("Umbenennen", "Rename")) }, { menu = false; naming = planItem })
                    DropdownMenuItem({ Text(tr("Plan löschen", "Delete plan")) }, { menu = false; deleting = plan })
                }
            }
            SettingsMenu()
        }
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            plans.forEach { g -> FilterChip(g == planItem, { select(g.getInt("id")) }, { Text(g.getString("name")) }) }
        }
        if (plan == null) {
            Text(tr("Noch kein Trainingsplan.", "No workout plan yet."), Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button({ naming = JSONObject() }, Modifier.padding(horizontal = 16.dp)) { Text(newTitle) }
        } else LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            items(Store.DAYS, key = { it }) { day ->
                DaySection(day, exercises.filter { it.getString("day") == day }, { editing = JSONObject().put("plan", plan).put("day", day) }) { editing = it }
            }
        }
    }
    naming?.let { item ->
        NameDialog(if (item.has("id")) tr("Plan umbenennen", "Rename plan") else newTitle, item.optString("name"), { naming = null }) {
            select(upsert("plans", item, JSONObject().put("name", it)).getInt("id"))
        }
    }
    if (planItem != null && deleting == plan) {
        val count = if (exercises.size == 1) tr("einer Übung", "one exercise") else tr("${exercises.size} Übungen", "${exercises.size} exercises")
        Confirm(tr("Plan löschen?", "Delete plan?"), tr("„${planItem.getString("name")}“ wird mit $count gelöscht.", "“${planItem.getString("name")}” will be deleted with $count."), { deleting = null }) {
            delete(tr("Plan gelöscht", "The plan was deleted")) { Store.remove("plans", planItem.getInt("id")) }
        }
    }
    // Löscht der Agent den Plan währenddessen, gehört die Übung nirgends mehr hin: Dialog schließen
    editing?.takeIf { it.optInt("plan") == plan }?.let { FitnessDialog(it) { editing = null } }
}

@Composable
private fun DaySection(day: String, exercises: List<JSONObject>, onAdd: () -> Unit, onEdit: (JSONObject) -> Unit) {
    val name = dayName(day, full = true)
    Column {
        Row(Modifier.padding(start = 16.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)
            if (exercises.isEmpty()) Text(tr("Ruhetag", "Rest day"), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            IconButton(onAdd) { Icon(Icons.Default.Add, tr("Übung am $name hinzufügen", "Add exercise on $name")) }
        }
        exercises.forEach { e ->
            ListItem(
                headlineContent = { Text(e.getString("exercise")) },
                supportingContent = textOrNull(amounts(e)),
                trailingContent = { DeleteButton("fitness", e.getInt("id")) },
                modifier = Modifier.clickable(onClickLabel = tr("Bearbeiten", "Edit")) { onEdit(e) },
            )
        }
    }
}

/** Ganzzahl-Feld als Text, leer wenn nicht gesetzt. */
private fun intText(e: JSONObject, key: String) = (e.opt(key) as? Number)?.toInt()?.toString() ?: e.optString(key)

/** Werte einer Übung in einer Zeile: „3 × 10 @ 60 kg“, „3 × 60 s“ oder „30 min, 5 km“. */
internal fun amounts(e: JSONObject): String {
    fun text(key: String) = intText(e, key).ifEmpty { null }
    fun decimal(key: String) = e.optDouble(key).takeIf { !it.isNaN() }?.let(::decimalText)
    val sets = text("sets")
    val each = listOfNotNull(text("reps")?.let { if (sets == null) tr("$it Wdh.", "$it reps") else it }, text("seconds")?.let { "$it s" }, text("minutes")?.let { "$it min" }, decimal("km")?.let { "$it km" }).joinToString()
    val amount = if (sets == null) each else if (each.isEmpty()) tr("$sets Sätze", "$sets sets") else "$sets × $each"
    return (amount + (decimal("weight")?.let { " @ $it kg" } ?: "")).trim()
}

/** Gewicht oder Strecke: 60, 62,5, auf Englisch 62.5. Ohne Tausenderpunkt, den das Eingabefeld nicht lesen könnte. */
private fun amountLabel(key: String) = when (key) {
    "sets" -> tr("Sätze", "Sets")
    "reps" -> tr("Wdh.", "Reps")
    "weight" -> "kg"
    "seconds" -> tr("Sekunden", "Seconds")
    "minutes" -> tr("Minuten", "Minutes")
    else -> key
}

@Composable
private fun FitnessDialog(item: JSONObject, onDismiss: () -> Unit) {
    watch("exercises") // eigene Übungen kann auch der Agent ändern
    val before = item.optString("exercise")
    var exercise by remember { mutableStateOf(before.ifBlank { Store.exercises().first { it.id == 0 }.name }) }
    var menu by remember { mutableStateOf(false) }
    var defining by remember { mutableStateOf<Exercise?>(null) }
    var day by remember { mutableStateOf(item.optString("day").ifBlank { Store.DAYS[0] }) }
    val values = remember {
        mutableStateMapOf<String, String>().apply {
            for (k in Store.AMOUNTS) put(k, if (k == "weight" || k == "km") item.optDouble(k).takeIf { !it.isNaN() }?.let(::decimalText).orEmpty() else intText(item, k))
            if (!item.has("id")) { put("sets", "3"); put("reps", "10") }
        }
    }
    val known = Store.exercise(exercise)
    val needs = known?.needs ?: FREE
    // Was schon eingetragen ist, bleibt sichtbar, auch wenn die Übung es nicht (mehr) braucht
    val shown = Store.AMOUNTS.filter { it in needs || exercise == before && item.has(it) }
    fun value(key: String): Number? = values.getValue(key).let { t ->
        when (key) {
            "weight" -> number(t, min = -100_000.0) // negativ: Übungen mit Unterstützung
            "km" -> number(t)
            else -> t.trim().toIntOrNull()?.takeIf { it >= 0 }
        }
    }
    fun ok(key: String) = values.getValue(key).isBlank() || value(key) != null
    EditDialog(if (item.has("id")) tr("Übung bearbeiten", "Edit exercise") else tr("Übung hinzufügen", "Add exercise"), shown.all(::ok), onDismiss, {
        val fields = JSONObject().put("plan", item.getInt("plan")).put("exercise", exercise).put("day", day)
        for (k in Store.AMOUNTS) fields.put(k, value(k).takeIf { _ -> k in shown } ?: JSONObject.NULL)
        upsert("fitness", item, fields)
    }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f, fill = false)) {
                OutlinedButton({ menu = true }) { Text(exercise, Modifier.weight(1f, fill = false)); Icon(Icons.Default.ArrowDropDown, tr("Übung wählen", "Choose exercise")) }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem({ Text(tr("Neue Übung", "New exercise")) }, { menu = false; defining = Exercise("", FREE) }, leadingIcon = { Icon(Icons.Default.Add, null) })
                    HorizontalDivider()
                    Store.exercises().forEach { DropdownMenuItem({ Text(it.name) }, { exercise = it.name; menu = false }) }
                }
            }
            // Auch für freie Namen aus älteren Versionen: So wird eine eigene Übung daraus
            if (known?.id != 0) IconButton({ defining = known ?: Exercise(exercise, FREE) }) { Icon(Icons.Default.Edit, tr("Übung anpassen", "Customise exercise")) }
        }
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Store.DAYS.forEach { FilterChip(day == it, { day = it }, { Text(dayName(it)) }) }
        }
        shown.chunked(3).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                row.forEach { k ->
                    OutlinedTextField(values.getValue(k), { values[k] = it }, Modifier.weight(1f), label = { Text(amountLabel(k), maxLines = 1) }, isError = !ok(k), singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = if (k == "weight" || k == "km") KeyboardType.Decimal else KeyboardType.Number))
                }
            }
        }
    }
    defining?.let { e -> ExerciseDialog(e, { defining = null }) { exercise = it } }
}

/** Was eine Übung braucht, solange niemand etwas anderes festgelegt hat. */
private val FREE = listOf("sets", "reps", "weight")

/** Eigene Übung anlegen oder ändern: Name und welche Felder sie im Plan hat. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ExerciseDialog(e: Exercise, onDismiss: () -> Unit, onSaved: (String) -> Unit) {
    var name by remember { mutableStateOf(e.name) }
    var needs by remember { mutableStateOf(e.needs) }
    val taken = Store.exercise(name).let { it != null && (it.id == 0 || it.id != e.id) }
    EditDialog(if (e.id == 0) tr("Neue Übung", "New exercise") else tr("Übung anpassen", "Customise exercise"), name.isNotBlank() && !taken, onDismiss, {
        val before = if (e.id == 0) JSONObject() else JSONObject().put("id", e.id).put("name", e.name).put("needs", JSONArray(e.needs))
        upsert("exercises", before, JSONObject().put("name", name.trim()).put("needs", JSONArray(Store.AMOUNTS.filter { it in needs })))
        onSaved(name.trim())
    }) {
        OutlinedTextField(name, { name = it.take(200) }, label = { Text("Name") }, singleLine = true, isError = taken, supportingText = if (taken) ({ Text(tr("Diese Übung gibt es schon", "This exercise already exists")) }) else null)
        Text(tr("Das trägst du bei ihr ein:", "What you enter for it:"))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Store.AMOUNTS.forEach { k -> FilterChip(k in needs, { needs = if (k in needs) needs - k else needs + k }, { Text(amountLabel(k)) }) }
        }
        if (e.id != 0) TextButton({ onDismiss(); delete(tr("Übung gelöscht", "Exercise deleted")) { Store.remove("exercises", e.id) } }) { Text(tr("Übung löschen", "Delete exercise")) }
    }
}
