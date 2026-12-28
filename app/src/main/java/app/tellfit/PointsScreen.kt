package app.tellfit

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import java.time.LocalDate

/** Punkte, Zeitverlauf, Bestenliste der eigenen Wochen und Etappenziele. */
@Composable
internal fun PointsTab() {
    val activity = watch("activity")
    val today = rememberToday()
    var weekly by rememberSaveable { mutableStateOf(false) }
    val scores = remember(activity, today) { scores(activity, today) }
    val ranks = remember(scores) { ranking(scores) }
    val stages = remember(scores) { standings(scores, today) }
    val quiet = MaterialTheme.colorScheme.onSurfaceVariant
    Column {
        Header(tr("Punkte", "Points")) { SettingsMenu() }
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Card(Modifier.fillMaxWidth().padding(16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(points(scores.sumOf { it.points }), style = MaterialTheme.typography.headlineLarge)
                        stages.firstOrNull { it.stage.track == Track.POINTS && it.reached == null }?.let { next ->
                            LinearProgressIndicator({ (next.value / next.stage.target).toFloat() }, Modifier.fillMaxWidth())
                            Text(tr("Noch ${num(next.stage.target - next.value)} bis „${next.stage.title}“", "${num(next.stage.target - next.value)} to go to “${next.stage.title}”"), color = quiet)
                        }
                        Text(tr("1 Punkt je Minute, 10 für jeden Tag mit Bewegung und bis zu 10 extra, wenn du dranbleibst.", "1 point per minute, 10 for each day with movement and up to 10 extra for keeping it up."), style = MaterialTheme.typography.bodySmall, color = quiet)
                    }
                }
                Section(tr("Zeitverlauf", "Over time"))
                Row(Modifier.padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!weekly, { weekly = false }, { Text(tr("Tage", "Days")) })
                    FilterChip(weekly, { weekly = true }, { Text(tr("Wochen", "Weeks")) })
                }
                PointsChart(remember(scores, weekly) { if (weekly) weekBars(scores, today) else dayBars(scores, today) }, Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                Section(tr("Bestenliste", "Leaderboard"))
                Hint(if (ranks.isEmpty()) tr("Hier stehen deine stärksten Wochen, sobald du dich bewegst.", "Your strongest weeks appear here as soon as you move.") else tr("Deine stärksten Wochen: Du trittst gegen dich selbst an.", "Your strongest weeks: you compete against yourself."))
            }
            val current = ranks.indexOfFirst { it.first == monday(today) }
            items(ranks.indices.filter { it < 5 || it == current }) { i ->
                val (week, sum) = ranks[i]
                val now = i == current
                val style = if (now) FontWeight.Bold else null
                ListItem(
                    leadingContent = { Text(listOf("🥇", "🥈", "🥉").getOrNull(i) ?: "${i + 1}.", Modifier.widthIn(min = 32.dp), textAlign = TextAlign.Center, style = MaterialTheme.typography.titleMedium) },
                    headlineContent = { Text(if (now) tr("Diese Woche", "This week") else weekName(week), fontWeight = style) },
                    supportingContent = if (now && i > 0) ({ Text(tr("Noch ${num(ranks[i - 1].second - sum + 1.0)} bis Platz $i", "${num(ranks[i - 1].second - sum + 1.0)} to go to rank $i")) }) else null,
                    trailingContent = { Text(points(sum), fontWeight = style, style = MaterialTheme.typography.bodyLarge) },
                )
            }
            item { Section(tr("Etappenziele", "Milestones")) }
            Track.entries.forEach { track ->
                item { Text(track.title, Modifier.padding(start = 16.dp, top = 12.dp), style = MaterialTheme.typography.labelLarge, color = quiet) }
                items(stages.filter { it.stage.track == track }) { s ->
                    val done = s.reached
                    ListItem(
                        headlineContent = { Text(s.stage.title) },
                        supportingContent = {
                            if (done != null) Text(tr("${num(s.stage.target, 1)} ${track.unit}, geschafft am ${done.format(DAY)}", "${num(s.stage.target, 1)} ${track.unit}, reached on ${done.format(DAY)}"))
                            else Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(progress(s))
                                LinearProgressIndicator({ (s.value / s.stage.target).toFloat() }, Modifier.fillMaxWidth())
                            }
                        },
                        trailingContent = if (done != null) ({ Icon(Icons.Default.CheckCircle, tr("Geschafft", "Reached"), tint = MaterialTheme.colorScheme.primary) }) else null,
                    )
                }
            }
        }
    }
}

private fun points(n: Int) = if (n == 1) tr("1 Punkt", "1 point") else tr("${num(n.toDouble())} Punkte", "${num(n.toDouble())} points")

private fun weekName(monday: LocalDate) = monday.format(dateFormat("d. MMM", "d MMM")) + " – " + monday.plusDays(6).format(dateFormat("d. MMM yyyy", "d MMM yyyy"))

/** Ein Balken: [label] steht darunter (leer: keiner), [title] beim Antippen. */
internal class PointsBar(val label: String, val title: String, val points: Int)

internal fun dayBars(scores: List<Score>, today: LocalDate): List<PointsBar> {
    val byDay = scores.associateBy { it.date }
    return (13L downTo 0L).map { today.minusDays(it) }.map { PointsBar("${it.dayOfMonth}", if (it == today) tr("Heute", "Today") else it.format(DAY), byDay[it]?.points ?: 0) }
}

internal fun weekBars(scores: List<Score>, today: LocalDate): List<PointsBar> {
    val byWeek = ranking(scores).toMap()
    val weeks = (11L downTo 0L).map { monday(today).minusWeeks(it) }
    // Der Monat nur, wo er beginnt: Zwölf Datumsangaben passen nicht nebeneinander
    return weeks.mapIndexed { i, w -> PointsBar(if (i == 0 || weeks[i - 1].month != w.month) w.format(dateFormat("MMM")) else "", if (w == monday(today)) tr("Diese Woche", "This week") else weekName(w), byWeek[w] ?: 0) }
}

/** Balken über die Zeit, der letzte ist jetzt. Antippen zeigt den Wert darüber, [text] macht ihn lesbar. */
@Composable
internal fun PointsChart(bars: List<PointsBar>, modifier: Modifier, text: (Int) -> String = ::points) {
    var chosen by remember(bars) { mutableIntStateOf(bars.lastIndex) }
    val max = bars.maxOf { it.points }.coerceAtLeast(1)
    val colors = MaterialTheme.colorScheme
    Column(modifier) {
        Text("${bars[chosen].title}: ${text(bars[chosen].points)}", Modifier.padding(vertical = 4.dp), style = MaterialTheme.typography.labelLarge)
        Row(Modifier.fillMaxWidth().height(140.dp).selectableGroup()) {
            bars.forEachIndexed { i, b ->
                Box(Modifier.weight(1f).fillMaxHeight().selectable(i == chosen) { chosen = i }.semantics { contentDescription = "${b.title}: ${text(b.points)}" }, contentAlignment = Alignment.BottomCenter) {
                    if (b.points > 0) Box(Modifier.fillMaxWidth(0.65f).fillMaxHeight(b.points / max.toFloat()).background(if (i == chosen) colors.primary else colors.primary.copy(alpha = 0.65f), RoundedCornerShape(topStart = 4.dp, topEnd = 4.dp)))
                }
            }
        }
        HorizontalDivider()
        Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
            bars.forEach { Text(it.label, Modifier.weight(1f).wrapContentWidth(unbounded = true), style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant, maxLines = 1, softWrap = false) }
        }
    }
}
