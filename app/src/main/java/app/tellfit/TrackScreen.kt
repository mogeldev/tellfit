package app.tellfit

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.os.SystemClock
import android.provider.Settings
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.time.LocalDate
import kotlin.math.abs

/** Das Tracking ist auf dem Tab „Heute“ geöffnet. */
internal var trackOpen by mutableStateOf(false)

/** Strecke mit immer zwei Nachkommastellen: 0,00 oder 5,20. */
internal fun kmText(meters: Double) = "%.2f".format(Language.current.locale, meters / 1000)

/** 59:03 oder 1:02:03 */
internal fun clock(millis: Long): String {
    val s = millis / 1000
    return if (s < 3600) "%d:%02d".format(s / 60, s % 60) else "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60)
}

/** Durchschnittstempo: beim Radfahren in km/h, sonst Minuten je Kilometer. Unter 50 Metern noch keines. */
internal fun pace(ride: Boolean, meters: Double, millis: Long): Pair<String, String> {
    val unit = if (ride) "km/h" else "min/km"
    if (meters < 50 || millis <= 0) return "–" to unit
    return (if (ride) num(meters / millis * 3600, 1) else clock((millis / meters * 1000).toLong())) to unit
}

/** Was eine Bewegung ausmacht, in einer Zeile: „30 min, 5 km · 5.210 Schritte · 312 kcal“. */
internal fun details(a: JSONObject): String {
    fun value(key: String) = (a.opt(key) as? Number)?.toDouble()?.takeIf { it >= 1 }?.let(::num)
    return listOfNotNull(amounts(a), value("steps")?.let { tr("$it Schritte", "$it steps") }, value("kcal")?.let { "$it kcal" }).joinToString(" · ")
}

@Composable
private fun TitleRow(title: String, onClose: () -> Unit) = Row(Modifier.padding(top = 8.dp, end = 16.dp), verticalAlignment = Alignment.CenterVertically) {
    IconButton(onClose) { Icon(Icons.AutoMirrored.Filled.ArrowBack, tr("Zurück", "Back")) }
    Text(title, style = MaterialTheme.typography.titleLarge)
}

/** Kennzahlen nebeneinander: Wert, darunter die Einheit. */
@Composable
private fun Stats(vararg stats: Pair<String, String>, large: Boolean = false) = Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp)) {
    stats.forEach { (value, unit) ->
        Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
            Text(value, style = if (large) MaterialTheme.typography.headlineMedium else MaterialTheme.typography.titleLarge, maxLines = 1)
            Text(unit, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private fun openAppSettings(ctx: Context) = ctx.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", ctx.packageName, null)))

/** Live-Tracking: Sport wählen, starten, pausieren, beenden. Schließen lässt es weiterlaufen. */
@Composable
internal fun TrackPage(onClose: () -> Unit) {
    val ctx = LocalContext.current
    val t = Tracker.track
    var sport by rememberSaveable { mutableStateOf(Sport.WALK) }
    var refused by remember { mutableStateOf(false) }
    var finishing by rememberSaveable { mutableStateOf(false) }
    var discarding by remember { mutableStateOf(false) }
    var allowed by remember { mutableStateOf(Tracker.allowed(ctx)) }
    var gps by remember { mutableStateOf(true) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    BackHandler(onBack = onClose)
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        allowed = Tracker.allowed(ctx)
        if (allowed) refused = false
        gps = ctx.getSystemService(LocationManager::class.java).isProviderEnabled(LocationManager.GPS_PROVIDER)
        now = SystemClock.elapsedRealtime()
    }
    LaunchedEffect(allowed) { if (allowed && Tracker.here == null) Tracker.here = lastPlace(ctx) }
    LaunchedEffect(t, t?.running) { while (t?.running == true) { now = SystemClock.elapsedRealtime(); delay(1_000 - t.millis(now) % 1_000) } }
    fun go() { if (Tracker.track == null) Tracker.start(ctx, sport) else Tracker.resume(ctx) }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        allowed = Tracker.allowed(ctx)
        refused = !allowed
        if (allowed) go()
    }
    // Schritte sind freiwillig: Ohne die Erlaubnis dafür fehlen nur sie
    val begin = { if (allowed) go() else ask.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACTIVITY_RECOGNITION)) }

    Column(Modifier.fillMaxSize()) {
        TitleRow(if (t == null) tr("Live tracken", "Track live") else if (t.running) t.sport.title else tr("${t.sport.title}: Pause", "${t.sport.title}: paused"), onClose)
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            if (t?.route?.isNotEmpty() == true || Tracker.here != null) RouteMap(t?.route.orEmpty(), Tracker.here, Modifier.fillMaxSize())
            else Text(
                if (t?.running == true) tr("Warte auf GPS. Draußen geht es am schnellsten.", "Waiting for GPS. It is fastest outdoors.")
                else tr("Hier erscheint die Karte, sobald dein Standort bekannt ist.", "The map appears here as soon as your position is known."),
                Modifier.padding(32.dp), textAlign = TextAlign.Center, color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (refused) TextButton({ openAppSettings(ctx) }) { Text(tr("Ohne den genauen Standort gibt es keine Strecke. Hier erlauben.", "Without your precise location there is no route. Allow it here."), color = MaterialTheme.colorScheme.error) }
        else if (!gps) TextButton({ ctx.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS)) }) { Text(tr("Der Standort ist am Handy ausgeschaltet. Hier einschalten.", "Location is switched off on this phone. Turn it on here."), color = MaterialTheme.colorScheme.error) }
        if (t == null) {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Sport.entries.forEach { s -> FilterChip(s == sport, { sport = s }, { Text(s.title) }) }
            }
            Hint(bodyWeight().let { if (it == null) tr("Kalorien rechnet die App mit ${num(DEFAULT_WEIGHT)} kg, bis du unter Fitness dein Gewicht einträgst.", "Calories are calculated for ${num(DEFAULT_WEIGHT)} kg until you add your weight under Fitness.") else tr("Kalorien geschätzt für ${num(it, 1)} kg.", "Calories estimated for ${num(it, 1)} kg.") })
            Button(begin, Modifier.fillMaxWidth().padding(16.dp)) { Text(tr("Starten", "Start")) }
        } else {
            val millis = t.millis(now)
            Stats(clock(millis) to tr("Dauer", "Duration"), kmText(t.meters) to "km", large = true)
            Stats(pace(t.sport == Sport.BIKE, t.meters, millis), (t.steps?.let { num(it.toDouble()) } ?: "–") to tr("Schritte", "Steps"), num(t.kcal(now)) to "kcal")
            Row(Modifier.fillMaxWidth().padding(16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (t.running) Button({ Tracker.pause() }, Modifier.weight(1f)) { Text("Pause") } else Button(begin, Modifier.weight(1f)) { Text(tr("Weiter", "Resume")) }
                OutlinedButton({ Tracker.pause(); finishing = true }, Modifier.weight(1f)) { Text(tr("Beenden", "Finish")) }
            }
        }
    }
    if (finishing && t != null) AlertDialog(
        onDismissRequest = { finishing = false }, // bleibt pausiert
        title = { Text(tr("Bewegung speichern?", "Save movement?")) },
        text = { Text(listOfNotNull(t.sport.title, clock(t.millis()), "${kmText(t.meters)} km", t.steps?.let { tr("${num(it.toDouble())} Schritte", "${num(it.toDouble())} steps") }, "${num(t.kcal())} kcal").joinToString(" · ")) },
        confirmButton = { TextButton({ finishing = false; Tracker.save(ctx); onClose() }) { Text(tr("Speichern", "Save")) } },
        dismissButton = { TextButton({ finishing = false; discarding = true }) { Text(tr("Verwerfen", "Discard"), color = MaterialTheme.colorScheme.error) } },
    )
    if (discarding) Confirm(tr("Aufzeichnung verwerfen?", "Discard recording?"), tr("Sie wird nicht eingetragen und lässt sich nicht zurückholen.", "It will not be added and cannot be recovered."), { discarding = false }, tr("Verwerfen", "Discard")) { Tracker.discard(ctx); onClose() }
}

/** Zuletzt bekannter Ort, damit die Karte nicht leer beginnt. */
@SuppressLint("MissingPermission") // prüft der Aufrufer
private fun lastPlace(ctx: Context): Fix? = runCatching {
    val lm = ctx.getSystemService(LocationManager::class.java)
    lm.allProviders.mapNotNull(lm::getLastKnownLocation).maxByOrNull { it.time }?.let { Fix(it.latitude, it.longitude) }
}.getOrNull()

/** Auf „Heute“: Tracking beginnen oder zum laufenden zurück. */
@Composable
internal fun TrackEntry() {
    val t = Tracker.track
    if (t == null) return OutlinedButton({ trackOpen = true }, Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { Text(tr("Live tracken", "Track live")) }
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(t, t.running) { while (true) { now = SystemClock.elapsedRealtime(); if (!t.running) break; delay(1_000 - t.millis(now) % 1_000) } }
    Card({ trackOpen = true }, Modifier.fillMaxWidth().padding(16.dp)) {
        Column(Modifier.padding(16.dp)) {
            Text(if (t.running) tr("${t.sport.title} läuft", "${t.sport.title} in progress") else tr("${t.sport.title}: Pause", "${t.sport.title}: paused"), style = MaterialTheme.typography.titleMedium)
            Text("${clock(t.millis(now))} · ${kmText(t.meters)} km · ${num(t.kcal(now))} kcal", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

/** Die aufgezeichnete Strecke einer Bewegung. */
@Composable
internal fun RoutePage(a: JSONObject, onClose: () -> Unit) {
    BackHandler(onBack = onClose)
    val saved = remember(a.optInt("route")) { Store.get("routes", a.optInt("route")) }
    val route = remember(saved) { runCatching { decode(saved!!.getString("points")) }.getOrDefault(emptyList()) }
    Column(Modifier.fillMaxSize()) {
        TitleRow(a.getString("name"), onClose)
        Hint(LocalDate.parse(a.getString("date")).format(DAY))
        Box(Modifier.weight(1f).fillMaxWidth()) { RouteMap(route, null, Modifier.fillMaxSize()) }
        val meters = (a.optDouble("km").takeUnless(Double::isNaN) ?: 0.0) * 1000
        // Die Minuten der Bewegung sind gerundet, die Strecke kennt die Sekunden. Hat der Nutzer die Dauer geändert, gilt seine
        val exact = saved?.optLong("seconds") ?: 0
        val millis = (if (abs(exact - a.getInt("minutes") * 60L) <= 60) exact else a.getInt("minutes") * 60L) * 1000
        Stats(clock(millis) to tr("Dauer", "Duration"), kmText(meters) to "km", pace(a.getString("name") in listOf("Radfahren", "Cycling"), meters, millis))
        fun value(key: String) = (a.opt(key) as? Number)?.let { num(it.toDouble()) } ?: "–"
        Stats(value("steps") to tr("Schritte", "Steps"), value("kcal") to "kcal")
    }
}

// ---------- Schritte ----------

@SuppressLint("BatteryLife") // Google Play erlaubt das nur wenigen Apps. Für einen Schrittzähler ist es der Zweck, und Tellfit gibt es nicht dort
private fun unrestrict(ctx: Context) = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.fromParts("package", ctx.packageName, null))

/** Auf „Heute“: Schritte und der Schalter dafür. */
@Composable
internal fun StepRow(today: LocalDate) {
    val ctx = LocalContext.current
    val steps = watch("steps")
    var allowed by remember { mutableStateOf(Steps.allowed(ctx)) }
    var refused by remember { mutableStateOf(false) }
    var history by remember { mutableStateOf(false) }
    var free by remember { mutableStateOf(Steps.unrestricted(ctx)) }
    val exists = remember { Steps.sensor(ctx) != null }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        val before = allowed
        allowed = Steps.allowed(ctx)
        free = Steps.unrestricted(ctx)
        if (allowed) refused = false
        if (allowed && !before) Steps.sync(ctx) // gerade in den Einstellungen erlaubt
    }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        allowed = it
        refused = !it
        if (it) Steps.switch(ctx, true)
    }
    val on = Steps.on && allowed && exists
    val n = stepsOn(steps, today) ?: 0
    val kg = bodyWeight() ?: DEFAULT_WEIGHT
    val title = tr("Schrittzähler", "Step counter")
    Section(tr("Schritte", "Steps"))
    ListItem(
        headlineContent = { Text(if (on || n > 0) tr("${num(n.toDouble())} Schritte", "${num(n.toDouble())} steps") else title) },
        supportingContent = {
            Text(
                when {
                    !exists -> tr("Dein Handy hat keinen Schrittsensor.", "Your phone has no step sensor.")
                    on || n > 0 -> tr("etwa ${num(stepKm(n), 1)} km · ${num(stepKcal(n, kg))} kcal", "about ${num(stepKm(n), 1)} km · ${num(stepKcal(n, kg))} kcal")
                    else -> tr("Zählt stromsparend im Hintergrund, auch wenn die App zu ist.", "Counts in the background with little battery use, even when the app is closed.")
                },
            )
        },
        trailingContent = { Switch(on, { if (!it) Steps.switch(ctx, false) else if (allowed) Steps.switch(ctx, true) else ask.launch(Manifest.permission.ACTIVITY_RECOGNITION) }, Modifier.semantics { contentDescription = title }, enabled = exists) },
        modifier = if (steps.isEmpty()) Modifier else Modifier.clickable(onClickLabel = tr("Verlauf", "History")) { history = true },
    )
    if (refused) TextButton({ openAppSettings(ctx) }) { Text(tr("Zum Zählen braucht Tellfit die Erlaubnis für körperliche Aktivität. Hier erlauben.", "To count steps, Tellfit needs the physical activity permission. Allow it here."), color = MaterialTheme.colorScheme.error) }
    if (on && !free) TextButton({ runCatching { ctx.startActivity(unrestrict(ctx)) } }) { Text(tr("Zählt er zu wenig? Android beendet Apps, um Strom zu sparen. Hier Tellfit davon ausnehmen.", "Counting too few? Android stops apps to save power. Exempt Tellfit here.")) }
    if (history) AlertDialog(
        onDismissRequest = { history = false },
        title = { Text(tr("Deine Schritte", "Your steps")) },
        text = { PointsChart(remember(steps, today) { dayBars(scores(emptyList(), steps, today), today, Score::steps) }, Modifier, ::stepText) },
        confirmButton = { TextButton({ history = false }) { Text(tr("Fertig", "Done")) } },
    )
}
