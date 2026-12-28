package app.tellfit

import android.Manifest
import android.app.Activity
import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.ui.graphics.asImageBitmap
import org.json.JSONArray
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.coroutines.launch
import org.json.JSONObject
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

class MainActivity : ComponentActivity() {
    /** Texte von Android selbst, z. B. die Datumsauswahl, kommen in der Sprache des Handys. Hier bekommen sie die der App. */
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        Language.load(base)
        val locale = Language.current.locale
        // Passt die Sprache schon, bleibt auch das Land (Schweiz, USA). fontScale 0: nicht überschreiben
        if (base.resources.configuration.locales[0].language != locale.language) applyOverrideConfiguration(Configuration().apply { fontScale = 0f; setLocale(locale) })
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge() // auch: dunkle Statusleisten-Symbole im hellen Modus
        initApp(this)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        if (savedInstanceState == null) openChat(intent)
        setContent {
            MaterialTheme(colorScheme = if (isSystemInDarkTheme()) darkColorScheme() else lightColorScheme()) { App() }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        enableEdgeToEdge() // Hell/Dunkel wechselt ohne neue Activity: Die Symbole der Statusleiste behielten sonst ihre Farbe
    }

    override fun onStart() { super.onStart(); visible = true; Steps.sync(this) } // zeigt gesammelte Schritte sofort
    override fun onStop() { super.onStop(); visible = false }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        openChat(intent)
    }

    /** Von einer Benachrichtigung: der Chat, aus dem sie kommt, oder das Tracking. */
    private fun openChat(intent: Intent) {
        if (intent.getBooleanExtra(TrackService.OPEN, false)) { trackOpen = true; toTrack = true }
        val id = intent.getStringExtra(Notify.CHAT) ?: return
        Agent.chats.find { it.id == id }?.let { Agent.open(it); toChat = true }
    }

    companion object {
        /** Der Nutzer sieht die App gerade. */
        var visible = false
            private set
    }
}

/** Liest eine Liste und abonniert Änderungen (UI oder Agent). */
@Composable
internal fun watch(kind: String): List<JSONObject> {
    val v = Store.version.intValue
    return remember(kind, v) { Store.list(kind) }
}

/** Offener Dialog samt Eintrag; so überlebt er, dass Android die App im Hintergrund beendet. */
internal val ITEM = Saver<JSONObject?, String>({ it?.toString() }, { JSONObject(it) })

/** Eingabe-Dialog. Ein Tipp daneben darf getippten Text nicht verwerfen. */
@Composable
internal fun EditDialog(title: String, valid: Boolean, onDismiss: () -> Unit, onSave: () -> Unit, fields: @Composable ColumnScope.() -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp), content = fields) },
    confirmButton = { TextButton({ onSave(); onDismiss() }, enabled = valid) { Text(tr("Speichern", "Save")) } },
    dismissButton = { TextButton(onDismiss) { Text(tr("Abbrechen", "Cancel")) } },
    properties = DialogProperties(dismissOnClickOutside = false),
)

/** Eine von mehreren Möglichkeiten; ein Tipp wählt und schließt. */
@Composable
private fun <T> ChoiceDialog(title: String, text: String, options: List<T>, selected: T, name: (T) -> String, onDismiss: () -> Unit, note: ((T) -> String)? = null, onPick: (T) -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            if (text.isNotEmpty()) Text(text)
            options.forEach { o ->
                Row(Modifier.fillMaxWidth().selectable(o == selected, role = Role.RadioButton) { onPick(o); onDismiss() }.padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(o == selected, null)
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(name(o))
                        note?.invoke(o)?.takeIf(String::isNotEmpty)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    }
                }
            }
        }
    },
    confirmButton = { TextButton(onDismiss) { Text(tr("Abbrechen", "Cancel")) } },
)

/** Heute die Uhrzeit, sonst das Datum. */
private fun dayLabel(t: LocalDateTime): String {
    val today = LocalDate.now()
    val pattern = if (t.toLocalDate() == today) CLOCK else if (t.year == today.year) dateFormat("d. MMM", "d MMM") else dateFormat("d. MMM yyyy", "d MMM yyyy")
    return t.format(pattern)
}

internal fun textOrNull(s: String): (@Composable () -> Unit)? = if (s.isBlank()) null else { { Text(s) } }

/** Ein Tipp auf eine Benachrichtigung will zum Chat, auch wenn gerade der andere Tab offen ist. */
private var toChat by mutableStateOf(false)
private var toTrack by mutableStateOf(false)

@Composable
fun App() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val drafts = rememberSaveableStateHolder() // halb Getipptes überlebt den Tabwechsel
    val snackbar = remember { SnackbarHostState() }
    val ctx = LocalContext.current
    LaunchedEffect(toChat) { if (toChat) { tab = 0; toChat = false } }
    LaunchedEffect(toTrack) { if (toTrack) { tab = 1; toTrack = false } }
    LaunchedEffect(deleted) {
        val (text, changes) = deleted ?: return@LaunchedEffect
        val tapped = snackbar.showSnackbar(text, tr("Rückgängig", "Undo"), duration = SnackbarDuration.Long) == SnackbarResult.ActionPerformed
        deleted = null
        if (tapped) undone(ctx, Store.undo(changes))
    }
    // Im Chat über der Eingabezeile: „Rückgängig“ läge sonst genau auf „Senden“
    val snackbarSpace = if (tab == 0) 72.dp else 0.dp
    // displayCutout: Im Querformat verdeckte das Kameraloch sonst den Rand
    Scaffold(contentWindowInsets = WindowInsets.systemBars.union(WindowInsets.displayCutout), snackbarHost = { SnackbarHost(snackbar, Modifier.imePadding().padding(bottom = snackbarSpace)) }, bottomBar = {
        NavigationBar {
            listOf("Chat" to Icons.Default.Face, tr("Heute", "Today") to Icons.Default.Home, "Fitness" to Icons.Default.Favorite, tr("Punkte", "Points") to Icons.Default.Star).forEachIndexed { i, (label, icon) ->
                NavigationBarItem(i == tab, { tab = i }, { Icon(icon, null) }, label = { Text(label) })
            }
        }
    }) { p ->
        Box(Modifier.padding(p).consumeWindowInsets(p).imePadding()) {
            when (tab) {
                0 -> drafts.SaveableStateProvider(0) { ChatTab() }
                1 -> if (trackOpen) TrackPage { trackOpen = false } else TodayTab()
                2 -> FitnessTab()
                else -> PointsTab()
            }
        }
    }
}

@Composable
internal fun Header(title: String, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 16.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
        actions()
    }
}

/** ⚙ oben rechts auf jedem Tab: was für die ganze App gilt. */
@Composable
internal fun SettingsMenu(onProvidersClosed: () -> Unit = {}) {
    val ctx = LocalContext.current
    var open by remember { mutableStateOf(false) }
    var providers by remember { mutableStateOf(false) }
    var memory by remember { mutableStateOf(false) }
    var persona by remember { mutableStateOf(false) }
    var language by remember { mutableStateOf(false) }
    var backup by rememberSaveable { mutableStateOf(false) } // die Dateiauswahl ist eine andere App, Android kann diese hier währenddessen beenden
    Box {
        IconButton({ open = true }) { Icon(Icons.Default.Settings, tr("Einstellungen", "Settings")) }
        DropdownMenu(open, { open = false }) {
            DropdownMenuItem({ Text(tr("KI-Schnittstellen", "AI providers")) }, { open = false; providers = true })
            DropdownMenuItem({ Text(tr("Gedächtnis", "Memory")) }, { open = false; memory = true })
            DropdownMenuItem({ Text(tr("Persönlichkeit", "Personality")) }, { open = false; persona = true })
            DropdownMenuItem({ Text(if (Language.current == Language.EN) "Language" else "Sprache / Language") }, { open = false; language = true })
            DropdownMenuItem({ Text("Backup") }, { open = false; backup = true })
        }
    }
    if (providers) ProvidersDialog { providers = false; onProvidersClosed() }
    if (memory) MemoryDialog { memory = false }
    if (backup) BackupDialog { backup = false }
    if (language) ChoiceDialog(
        tr("Sprache", "Language"), tr("Gilt für die App und die Antworten der KI. Deine Einträge bleiben, wie sie sind.", "Applies to the app and the AI's answers. Your entries stay as they are."),
        Language.entries, Language.current, Language::title, { language = false },
    ) {
        Language.choose(ctx, it)
        (ctx as? Activity)?.recreate() // zeichnet alles neu, auch die Datumsauswahl
    }
    if (persona) ChoiceDialog(tr("Persönlichkeit", "Personality"), tr("So redet die KI in allen Chats und Anstupsern. Was sie tut und darf, bleibt gleich.", "This is how the AI talks in all chats and nudges. What it does and may do stays the same."), Persona.entries, Agent.persona, Persona::title, { persona = false }, Persona::note) { Agent.choosePersona(ctx, it) }
}

@Composable
internal fun DeleteButton(kind: String, id: Int) =
    IconButton({ delete(tr("Gelöscht", "Deleted")) { Store.remove(kind, id) } }) { Icon(Icons.Default.Delete, tr("Löschen", "Delete")) }

/** Zuletzt in der Oberfläche Gelöschtes oder Geändertes, das die Snackbar gerade zum Zurückholen anbietet. */
private var deleted by mutableStateOf<Pair<String, List<Change>>?>(null)

/** Löscht mit [block] und bietet danach „Rückgängig“ an. */
internal fun delete(message: String, block: () -> Unit) {
    val changes = mutableListOf<Change>()
    Store.record(changes, block)
    if (changes.isNotEmpty()) deleted = message to changes
}

private fun undone(ctx: Context, all: Boolean) {
    if (!all) Toast.makeText(ctx, tr("Inzwischen erneut Geändertes blieb, wie es ist", "Anything changed again since then was left as it is"), Toast.LENGTH_LONG).show()
}

@Composable
internal fun Confirm(title: String, text: String, onDismiss: () -> Unit, yes: String = tr("Löschen", "Delete"), onYes: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(title) },
    text = { Text(text) },
    confirmButton = { TextButton({ onDismiss(); onYes() }) { Text(yes) } },
    dismissButton = { TextButton(onDismiss) { Text(tr("Abbrechen", "Cancel")) } },
)

// ---------- Chat ----------

/** Der offene Chat, links zum Aufziehen die Liste aller Chats. */
@Composable
private fun ChatTab() {
    val chat = Agent.current ?: return
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val perChat = rememberSaveableStateHolder() // halb Getipptes und angehängtes Bild bleiben bei ihrem Chat
    BackHandler(drawer.isOpen) { scope.launch { drawer.close() } }
    ModalNavigationDrawer({
        ModalDrawerSheet {
            ChatList(chat) { it(); scope.launch { drawer.close() } }
        }
    }, drawerState = drawer) { perChat.SaveableStateProvider(chat.id) { ChatView(chat) { scope.launch { drawer.open() } } } }
}

/** [act] führt die Aktion aus und schließt die Liste. */
@Composable
private fun ChatList(current: Chat, act: (() -> Unit) -> Unit) {
    Text("Chats", Modifier.padding(start = 28.dp, top = 20.dp, bottom = 12.dp), style = MaterialTheme.typography.titleLarge)
    NavigationDrawerItem({ Text(tr("Neuer Chat", "New chat")) }, false, { act(Agent::newChat) }, Modifier.padding(horizontal = 12.dp), icon = { Icon(Icons.Default.Add, null) })
    HorizontalDivider(Modifier.padding(horizontal = 28.dp, vertical = 8.dp))
    LazyColumn(contentPadding = PaddingValues(horizontal = 12.dp)) {
        items(Agent.chats.sortedByDescending { it.updated }) { c ->
            NavigationDrawerItem(
                { Text(c.title.ifBlank { tr("Ohne Titel", "Untitled") }, maxLines = 1, overflow = TextOverflow.Ellipsis) }, c == current, { act { Agent.open(c) } },
                badge = { if (c.busy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp) else Text(dayLabel(LocalDateTime.ofInstant(Instant.ofEpochMilli(c.updated), ZoneId.systemDefault()))) },
            )
        }
    }
}

@Composable
private fun ChatView(chat: Chat, onList: () -> Unit) {
    val ctx = LocalContext.current
    var input by rememberSaveable { mutableStateOf("") }
    var image by rememberSaveable { mutableStateOf<Uri?>(null) }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { if (it != null) image = it }
    var settings by remember { mutableStateOf(Agent.providers.isEmpty()) }
    var picking by remember { mutableStateOf(false) }
    val provider = Agent.provider(chat.model)
    val pickModel = { if (Agent.providers.isEmpty()) settings = true else picking = true }
    var menu by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var sizing by remember { mutableStateOf(false) }
    var thinking by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf(false) }
    val list = remember(chat) { LazyListState(chat.history.lastIndex.coerceAtLeast(0)) }
    LaunchedEffect(chat, chat.history.size) { if (chat.history.isNotEmpty()) list.animateScrollToItem(chat.history.lastIndex) }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 4.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onList) { Icon(Icons.Default.Menu, tr("Alle Chats", "All chats")) }
            Text(chat.title.ifBlank { tr("Neuer Chat", "New chat") }, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton(Agent::newChat, enabled = chat.history.isNotEmpty()) { Icon(Icons.Default.Add, tr("Neuer Chat", "New chat")) }
            Box {
                IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, tr("Mehr", "More")) }
                DropdownMenu(menu, { menu = false }) {
                    // Nicht während der Agent arbeitet: Umbenennen würde einen halben Durchlauf speichern, nach dem Löschen legte er den Chat wieder an
                    val idle = chat in Agent.chats && !chat.busy
                    DropdownMenuItem({ Text(tr("Umbenennen", "Rename")) }, { menu = false; renaming = true }, enabled = idle)
                    DropdownMenuItem({ Text(tr("Chat löschen", "Delete chat")) }, { menu = false; deleting = true }, enabled = idle)
                    DropdownMenuItem({ Text(tr("Kontextfenster", "Context window")) }, { menu = false; sizing = true }, enabled = !chat.busy)
                    DropdownMenuItem({ Text(tr("Denkaufwand", "Reasoning effort")) }, { menu = false; thinking = true }, enabled = !chat.busy)
                }
            }
            // Nach dem Einrichten gleich das Modell wählen lassen
            SettingsMenu { if (provider == null && Agent.providers.isNotEmpty()) picking = true }
        }
        AssistChip(
            pickModel, enabled = !chat.busy, modifier = Modifier.padding(horizontal = 12.dp),
            label = { Text(if (provider == null) tr("Modell auswählen", "Choose a model") else "${chat.model?.id} · ${provider.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingIcon = { Icon(Icons.Default.ArrowDropDown, tr("Modell wechseln", "Change model")) },
        )
        LazyColumn(Modifier.weight(1f), state = list, contentPadding = PaddingValues(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            items(chat.history) { m ->
                Bubble(m)
            }
        }
        if (chat.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        chat.error?.let { Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 12.dp)) }
        if (!chat.busy) Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (chat.unanswered) AssistChip({ if (provider == null) pickModel() else chat.retry(ctx) }, { Text(tr("Nochmal versuchen", "Try again")) }, leadingIcon = { Icon(Icons.Default.Refresh, null) })
            val n = chat.changes.map { it.id }.distinct().size
            if (n > 0) AssistChip({ undone(ctx, chat.undoChanges()) }, { Text(if (n == 1) tr("Eine Änderung rückgängig machen", "Undo one change") else tr("$n Änderungen rückgängig machen", "Undo $n changes")) }, leadingIcon = { Icon(Icons.AutoMirrored.Filled.ArrowBack, null) })
        }
        image?.let {
            InputChip(true, { image = null }, { Text(tr("Bild angehängt", "Image attached")) }, Modifier.padding(start = 12.dp),
                trailingIcon = { Icon(Icons.Default.Close, tr("Bild entfernen", "Remove image")) })
        }
        Row(Modifier.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton({ pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                Icon(Icons.Default.AddCircle, tr("Bild anhängen", "Attach image"))
            }
            OutlinedTextField(input, { input = it }, Modifier.weight(1f), placeholder = { Text(tr("Nachricht…", "Message…")) }, maxLines = 5)
            if (chat.busy) IconButton(chat::stop) { Icon(Icons.Default.Close, tr("Stoppen", "Stop")) }
            else IconButton({ if (provider == null) pickModel() else { chat.send(ctx, input.trim(), image); input = ""; image = null } }, enabled = input.isNotBlank() || image != null) {
                Icon(Icons.AutoMirrored.Filled.Send, tr("Senden", "Send"))
            }
        }
    }
    // Nach dem Einrichten gleich das Modell wählen lassen
    if (settings) ProvidersDialog { settings = false; if (provider == null && Agent.providers.isNotEmpty()) picking = true }
    if (picking) ModelDialog(tr("Modell für diesen Chat", "Model for this chat"), chat.model, { picking = false }) { chat.choose(ctx, it) }
    if (sizing) {
        // Höchstens so viel, wie das Modell kann
        val max = chat.modelLimit
        val current = minOf(chat.context, max)
        val sizes = (listOf(8_000, 32_000, 128_000, 200_000, 500_000).filter { it < max } + max + current).distinct().sorted()
        ChoiceDialog(tr("Kontextfenster", "Context window"), tr("So viel Verlauf dieses Chats sieht die KI. Mehr Kontext kostet bei langen Chats mehr und dauert länger.", "This is how much of this chat's history the AI sees. In long chats, more context costs more and takes longer."), sizes, current, ::tokens, { sizing = false }) {
            chat.context = it
            chat.save(chat.updated)
        }
    }
    if (thinking) ChoiceDialog(
        tr("Denkaufwand", "Reasoning effort"), tr("Wie lange die KI in diesem Chat nachdenkt. Mehr dauert länger und kostet mehr. Nicht jedes Modell kann das: Meldet der Anbieter einen Fehler, wähle Standard oder Aus.", "How long the AI thinks in this chat. More takes longer and costs more. Not every model supports this: if the provider reports an error, choose Standard or Off."),
        Effort.entries, chat.effort, Effort::title, { thinking = false },
    ) { chat.chooseEffort(ctx, it) }
    if (renaming) NameDialog(tr("Chat umbenennen", "Rename chat"), chat.title, { renaming = false }) { chat.title = it; chat.save(chat.updated) }
    if (deleting) Confirm(tr("Chat löschen?", "Delete chat?"), tr("„${chat.title.ifBlank { "Ohne Titel" }}“ wird gelöscht. Deine Einträge bleiben erhalten.", "“${chat.title.ifBlank { "Untitled" }}” will be deleted. Your entries are kept."), { deleting = false }) {
        if (!chat.busy) Agent.delete(chat)
    }
}

@Composable
private fun Bubble(m: JSONObject) {
    val linkColor = MaterialTheme.colorScheme.primary
    val content = m.opt("content") as? String // org.json liefert bei null sonst "null"
    when (m.getString("role")) {
        "user" -> Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            // Inhalt ist Text oder (mit Bild) ein Array aus {type:text} und {type:image_url}
            val parts = (m.opt("content") as? JSONArray)?.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }.orEmpty()
            val text = content ?: parts.firstOrNull { it.optString("type") == "text" }?.optString("text")
            val img = parts.firstOrNull { it.optString("type") == "image_url" }?.getJSONObject("image_url")?.getString("url")
            Card(colors = CardDefaults.cardColors(MaterialTheme.colorScheme.primaryContainer)) {
                img?.let { url ->
                    val bmp = remember(url) {
                        runCatching { Base64.decode(url.substringAfter(','), Base64.DEFAULT).let { BitmapFactory.decodeByteArray(it, 0, it.size).asImageBitmap() } }.getOrNull()
                    }
                    bmp?.let { Image(it, tr("Gesendetes Bild", "Sent image"), Modifier.padding(6.dp).heightIn(max = 220.dp).clip(MaterialTheme.shapes.medium)) }
                }
                if (!text.isNullOrBlank()) Text(text, Modifier.padding(10.dp))
            }
        }
        "assistant" -> Column {
            m.optJSONArray("tool_calls")?.let { calls ->
                for (i in 0 until calls.length()) Text(
                    "⚙ " + calls.optJSONObject(i)?.optJSONObject("function")?.optString("name").orEmpty(),
                    style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.outline,
                )
            }
            if (!content.isNullOrBlank()) Card { SelectionContainer { Text(remember(content, linkColor) { markdown(content, linkColor = linkColor) }, Modifier.padding(10.dp)) } }
        }
        // Die Zeile darüber nennt nur das Werkzeug: Ohne diesen Hinweis sähe eine Absage aus wie erledigt
        "tool" -> if (content != null && failed(content)) Text(content, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

private fun tokens(n: Int) = tr("%,d Tokens", "%,d tokens").format(Language.current.locale, n)

/** Modelle aller Schnittstellen zur Auswahl. */
@Composable
private fun ModelDialog(title: String, current: Model?, onDismiss: () -> Unit, onPick: (Model) -> Unit) {
    val results = remember { mutableStateMapOf<String, Result<List<Model>>>() }
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val pick = { m: Model -> onPick(m); onDismiss() }
    Agent.providers.forEach { p ->
        LaunchedEffect(p) { results[p.id] = withContext(Dispatchers.IO) { runCatching { Agent.models(p) } } }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(query, { query = it }, label = { Text(tr("Suchen oder Name eingeben", "Search or enter a name")) }, singleLine = true)
                LazyColumn {
                    Agent.providers.forEach { p ->
                        val found = results[p.id]
                        val hits = found?.getOrNull().orEmpty().filter { it.id.contains(q, ignoreCase = true) }
                        item {
                            Text(p.name, Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
                            if (found == null) LinearProgressIndicator(Modifier.fillMaxWidth())
                            else if (found.isFailure) Text(tr("Liste nicht geladen: ${found.exceptionOrNull()?.message}. Du kannst den Modellnamen oben eingeben.", "List not loaded: ${found.exceptionOrNull()?.message}. You can type the model name above."), color = MaterialTheme.colorScheme.error)
                            else if (hits.isEmpty()) Text(tr("Kein Modell gefunden.", "No model found."))
                        }
                        items(hits) { ModelRow(it.id, if (it.context > 0) tokens(it.context) else "", it.provider == current?.provider && it.id == current?.id) { pick(it) } }
                        // Für Anbieter ohne (vollständige) Liste
                        if (q.isNotEmpty() && hits.none { it.id == q }) item { ModelRow(tr("„$q“ verwenden", "Use “$q”"), tr("Name von Hand", "Name entered by hand"), false) { pick(Model(p.id, q, 0)) } }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Abbrechen", "Cancel")) } },
    )
}

@Composable
private fun ModelRow(name: String, detail: String, selected: Boolean, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(name) },
    supportingContent = textOrNull(detail),
    trailingContent = if (selected) { { Icon(Icons.Default.Check, tr("Ausgewählt", "Selected")) } } else null,
    modifier = Modifier.clickable(onClick = onClick),
    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
)

@Composable
private fun MemoryDialog(onDismiss: () -> Unit) {
    val entries = watch("memory")
    var editing by remember { mutableStateOf<JSONObject?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("Gedächtnis", "Memory")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(tr("Das weiß die KI in jedem Chat über dich, z. B. „Mein Knie mag keine Treppen“. Es geht mit jeder Nachricht an den KI-Anbieter.", "This is what the AI knows about you in every chat, e.g. “My knee doesn't like stairs”. It is sent to the AI provider with every message."))
                entries.forEach { e ->
                    ListItem(
                        headlineContent = { Text(e.getString("text")) },
                        trailingContent = { IconButton({ delete(tr("Aus dem Gedächtnis gelöscht", "Deleted from memory")) { Store.remove("memory", e.getInt("id")) } }) { Icon(Icons.Default.Delete, tr("Vergessen", "Forget")) } },
                        modifier = Modifier.clickable(onClickLabel = tr("Bearbeiten", "Edit")) { editing = e },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
                TextButton({ editing = JSONObject() }) { Icon(Icons.Default.Add, null); Text(tr("Hinzufügen", "Add"), Modifier.padding(start = 8.dp)) }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Fertig", "Done")) } },
    )
    editing?.let { e ->
        NameDialog(tr("Das soll die KI wissen", "The AI should know this"), e.optString("text"), { editing = null }, "Text", MAX_MEMORY) { upsert("memory", e, JSONObject().put("text", it)) }
    }
}

/** Alles in eine Datei speichern und daraus zurückholen. */
@Composable
private fun BackupDialog(onDismiss: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    var working by remember { mutableStateOf(false) }
    var found by remember { mutableStateOf<Backup.Content?>(null) }
    var wiping by remember { mutableStateOf(false) }
    fun say(text: String) = Toast.makeText(ctx, text, Toast.LENGTH_LONG).show()
    // In Agent.scope: Speichern läuft auch zu Ende, wenn der Nutzer den Dialog schließt
    fun work(block: suspend () -> Unit) {
        working = true
        Agent.scope.launch {
            try { block() } catch (e: Exception) { say("Backup: ${e.message}") } finally { working = false }
        }
    }
    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        if (uri != null) work {
            withContext(Dispatchers.IO) { Backup.save(ctx, uri) }
            say(tr("Backup gespeichert", "Backup saved"))
            onDismiss()
        }
    }
    val load = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) work { found = withContext(Dispatchers.IO) { Backup.read(ctx, ctx.contentResolver.openInputStream(uri) ?: error(tr("Datei lässt sich nicht öffnen", "The file cannot be opened"))) } }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Backup") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(tr("Speichert alle Einträge, Chats und Einstellungen in einer Datei, z. B. für ein neues Handy. API-Keys sind nicht dabei.", "Saves all entries, chats and settings in one file, e.g. for a new phone. API keys are not included."))
                Text(tr("Die Datei ist nicht verschlüsselt: Wer sie hat, kann deine Einträge, Strecken und Chats lesen.", "The file is not encrypted: anyone who has it can read your entries, routes and chats."))
                // Dateitypen vergibt jede Cloud anders, deshalb alle erlauben
                Button({ save.launch("Tellfit-${LocalDate.now()}.zip") }, Modifier.fillMaxWidth(), enabled = !working) { Text(tr("Backup speichern", "Save backup")) }
                OutlinedButton({ load.launch(arrayOf("*/*")) }, Modifier.fillMaxWidth(), enabled = !working) { Text(tr("Backup einlesen", "Restore backup")) }
                TextButton({ wiping = true }, Modifier.fillMaxWidth(), enabled = !working) { Text(tr("Alle Einträge löschen", "Delete all entries"), color = MaterialTheme.colorScheme.error) }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Fertig", "Done")) } },
    )
    if (wiping) Confirm(tr("Alle Einträge löschen?", "Delete all entries?"), tr("Alle Bewegungen samt Punkten und Strecken, Schritte, Trainingspläne, Ernährung, Gewicht, Ziele, Anstupser und das Gedächtnis werden gelöscht. Chats und Einstellungen bleiben erhalten. Nur direkt danach lässt sich das rückgängig machen.", "All movements with their points and routes, steps, workout plans, food, weight, goals, nudges and the memory will be deleted. Chats and settings are kept. This can only be undone right afterwards."), { wiping = false }) {
        try {
            delete(tr("Alle Einträge gelöscht", "All entries deleted")) { Store.replaceAll(JSONArray()) }
            onDismiss()
        } catch (e: Exception) { say(tr("Löschen fehlgeschlagen: ${e.message}", "Deleting failed: ${e.message}")) }
    }
    found?.let { b ->
        val entries = b.items.length().let { if (it == 1) tr("einem Eintrag", "one entry") else tr("$it Einträgen", "$it entries") }
        val chats = b.chats.size.let { if (it == 1) tr("einem Chat", "one chat") else tr("$it Chats", "$it chats") }
        Confirm(tr("Backup einlesen?", "Restore backup?"), tr("Backup vom ${b.created.format(DAY)}, ${b.created.format(CLOCK)}, mit $entries und $chats. Es ersetzt alle Einträge und das Gedächtnis in der App. Chats kommen dazu.", "Backup from ${b.created.format(DAY)}, ${b.created.format(CLOCK)}, with $entries and $chats. It replaces all entries and the memory in the app. Chats are added."), { found = null }, tr("Ersetzen", "Replace")) {
            try {
                var skipped = 0
                delete(tr("Backup eingelesen", "Backup restored")) { skipped = Backup.restore(ctx, b) }
                if (skipped > 0) say(tr("$skipped Einträge waren unbrauchbar und fehlen", "$skipped entries were unusable and are missing"))
                onDismiss()
            } catch (e: Exception) { say("Backup: ${e.message}") }
        }
    }
}

/** Alle KI-Schnittstellen: anlegen, ändern, löschen. */
@Composable
private fun ProvidersDialog(onDismiss: () -> Unit) {
    val new = { Provider("${System.currentTimeMillis()}", "", DEFAULT_URL, "") }
    var editing by remember { mutableStateOf(if (Agent.providers.isEmpty()) new() else null) } // erster Start: gleich eintragen
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(tr("KI-Schnittstellen", "AI providers")) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (Agent.providers.isEmpty()) Text(tr("Noch keine Schnittstelle eingetragen.", "No provider added yet."))
                Agent.providers.forEach { p ->
                    ListItem(
                        headlineContent = { Text(p.name) },
                        supportingContent = { Text(p.url) },
                        modifier = Modifier.clickable(onClickLabel = tr("Bearbeiten", "Edit")) { editing = p },
                        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                    )
                }
                TextButton({ editing = new() }) { Icon(Icons.Default.Add, null); Text(tr("Schnittstelle hinzufügen", "Add provider"), Modifier.padding(start = 8.dp)) }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Fertig", "Done")) } },
    )
    editing?.let { ProviderDialog(it) { editing = null } }
}

@Composable
private fun ProviderDialog(p: Provider, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var name by remember { mutableStateOf(p.name) }
    var url by remember { mutableStateOf(p.url) }
    var key by remember { mutableStateOf(p.key) }
    var deleting by remember { mutableStateOf(false) }
    val known = Agent.providers.any { it.id == p.id }
    val urlOk = url.startsWith("http://") || url.startsWith("https://")
    EditDialog(if (known) tr("Schnittstelle bearbeiten", "Edit provider") else tr("Neue KI-Schnittstelle", "New AI provider"), urlOk, onDismiss, {
        val saved = Provider(p.id, name.trim().ifEmpty { Agent.hostName(url) }, url, key)
        Agent.saveProviders(ctx, if (known) Agent.providers.map { if (it.id == p.id) saved else it } else Agent.providers + saved)
    }) {
        if (!known) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PRESETS.forEach { (title, address) -> FilterChip(url == address, { name = title; url = address }, { Text(title) }) }
        }
        OutlinedTextField(name, { name = it }, label = { Text("Name (optional)") }, singleLine = true)
        OutlinedTextField(url, { url = it.trim() }, label = { Text(tr("Base-URL (OpenAI-kompatibel)", "Base URL (OpenAI-compatible)")) }, isError = !urlOk, singleLine = true)
        // Als Passwort: Die Tastatur soll den Key nicht lernen. Ein eingefügter Zeilenumbruch darin ließe jede Anfrage scheitern
        OutlinedTextField(
            key, { key = it.filterNot(Char::isWhitespace) }, label = { Text(tr("API-Key", "API key")) },
            visualTransformation = PasswordVisualTransformation(), keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password), singleLine = true,
        )
        if (known) TextButton({ deleting = true }) { Text(tr("Schnittstelle löschen", "Delete provider"), color = MaterialTheme.colorScheme.error) }
    }
    if (deleting) Confirm(tr("Schnittstelle löschen?", "Delete provider?"), tr("„${p.name}“ wird samt API-Key gelöscht. Chats bleiben erhalten, brauchen dann aber ein anderes Modell.", "“${p.name}” will be deleted together with its API key. Chats are kept but will need a different model."), { deleting = false }) {
        Agent.saveProviders(ctx, Agent.providers.filter { it.id != p.id })
        onDismiss()
    }
}

@Composable
internal fun NameDialog(title: String, initial: String, onDismiss: () -> Unit, label: String = "Name", max: Int = 200, onSave: (String) -> Unit) {
    var name by remember { mutableStateOf(initial) }
    EditDialog(title, name.isNotBlank(), onDismiss, { onSave(name.trim()) }) {
        OutlinedTextField(name, { name = it.take(max) }, label = { Text(label) }, singleLine = max <= 200)
    }
}

/** Strecke: 5 oder 5,2, auf Englisch 5.2. Ohne Tausenderpunkt, den das Eingabefeld nicht lesen könnte. */
internal fun decimalText(v: Double): String = NumberFormat.getInstance(Language.current.locale).apply { isGroupingUsed = false }.format(v)

/** 100.0 aus dem Dialog ist dasselbe wie 100 aus der Datenbank. */
private fun same(a: Any, b: Any) = if (a is Number && b is Number) a.toDouble() == b.toDouble() else a.toString() == b.toString()

/** Neues Element anlegen oder bestehendes (hat id) ändern; JSONObject.NULL entfernt ein Feld. */
internal fun upsert(kind: String, item: JSONObject, fields: JSONObject): JSONObject {
    val id = item.optInt("id")
    // Nur schreiben, was der Nutzer geändert hat: Der Agent kann den Eintrag bearbeitet haben, während der Dialog offen war
    val changed = JSONObject(fields.toString()).apply { fields.keys().forEach { if (same(fields.get(it), item.opt(it) ?: JSONObject.NULL)) remove(it) } }
    val updated = if (id == 0) null else try { Store.update(kind, id, changed) } catch (_: IllegalArgumentException) {
        Store.update(kind, id, fields) // passt nicht zu dem, was der Agent geändert hat: dann gilt der Dialog ganz
    }
    // Hat der Agent den Eintrag inzwischen gelöscht, neu anlegen statt die Eingabe zu verwerfen
    return updated ?: Store.add(kind, fields)
}

@Composable
internal fun Section(title: String) =
    Text(title, Modifier.padding(start = 16.dp, top = 16.dp, bottom = 2.dp), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.primary)

@Composable
internal fun Hint(text: String) = Text(text, Modifier.padding(horizontal = 16.dp, vertical = 4.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun MutedHint() {
    val ctx = LocalContext.current
    var muted by remember { mutableStateOf(false) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        // Auch einzeln abschaltbar: die Kategorie, über die alle Anstupser laufen
        muted = ctx.getSystemService(NotificationManager::class.java).run { !areNotificationsEnabled() || getNotificationChannel(Notify.CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE }
    }
    if (muted) TextButton({ ctx.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)) }) {
        Text(tr("Benachrichtigungen sind aus, Anstupser kommen nicht an. Hier erlauben.", "Notifications are off, nudges will not arrive. Allow them here."), color = MaterialTheme.colorScheme.error)
    }
}

private val CLOCK = DateTimeFormatter.ofPattern("HH:mm")
internal val DAY get() = dateFormat("EE, d. MMM yyyy", "EE, d MMM yyyy")

/** Feld, das beim Antippen eine Auswahl öffnet. [onClear] null: Wert ist Pflicht. */
@Composable
private fun PickField(label: String, value: String?, onClear: (() -> Unit)?, modifier: Modifier = Modifier, onClick: () -> Unit) = OutlinedCard(onClick, modifier) {
    Row(Modifier.heightIn(min = 56.dp).padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value ?: "–")
        }
        if (value != null && onClear != null) IconButton(onClear) { Icon(Icons.Default.Close, tr("$label entfernen", "Clear “$label”")) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DateField(label: String, date: LocalDate?, modifier: Modifier = Modifier, onClear: (() -> Unit)? = null, suggested: LocalDate? = null, onPick: (LocalDate) -> Unit) {
    var open by remember { mutableStateOf(false) }
    PickField(label, date?.format(DAY), onClear, modifier) { open = true }
    if (!open) return
    // Der Kalender rechnet in UTC und kann nur 1900 bis 2100
    val shown = (date ?: suggested ?: LocalDate.now()).coerceIn(LocalDate.of(1900, 1, 1), LocalDate.of(2100, 12, 31))
    val state = rememberDatePickerState(shown.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli())
    DatePickerDialog(
        onDismissRequest = { open = false },
        confirmButton = { TextButton({ open = false; state.selectedDateMillis?.let { onPick(Instant.ofEpochMilli(it).atZone(ZoneOffset.UTC).toLocalDate()) } }) { Text("OK") } },
        dismissButton = { TextButton({ open = false }) { Text(tr("Abbrechen", "Cancel")) } },
    ) { DatePicker(state, Modifier.verticalScroll(rememberScrollState())) }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TimeField(label: String, time: LocalTime, modifier: Modifier = Modifier, onPick: (LocalTime) -> Unit) {
    var open by remember { mutableStateOf(false) }
    PickField(label, time.format(CLOCK), null, modifier) { open = true }
    if (!open) return
    val state = rememberTimePickerState(time.hour, time.minute, is24Hour = true)
    AlertDialog(
        onDismissRequest = { open = false },
        text = { TimePicker(state, Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = { TextButton({ open = false; onPick(LocalTime.of(state.hour, state.minute)) }) { Text("OK") } },
        dismissButton = { TextButton({ open = false }) { Text(tr("Abbrechen", "Cancel")) } },
    )
}

// ---------- Heute ----------

/** Der heutige Tag, auch wenn die App über Mitternacht offen bleibt oder im Hintergrund war. */
@Composable
internal fun rememberToday(): LocalDate {
    var today by remember { mutableStateOf(LocalDate.now()) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { today = LocalDate.now() }
    LaunchedEffect(Unit) { while (true) { delay(60_000 - System.currentTimeMillis() % 60_000); today = LocalDate.now() } }
    return today
}

@Composable
private fun TodayTab() {
    val ctx = LocalContext.current
    val activity = watch("activity")
    val steps = watch("steps")
    watch("fitness"); watch("plans")
    val nudges = watch("nudges")
    watch("goals")
    val today = rememberToday()
    var editing by rememberSaveable(stateSaver = ITEM) { mutableStateOf(null) }
    var nudge by rememberSaveable(stateSaver = ITEM) { mutableStateOf(null) }
    var aiming by rememberSaveable { mutableStateOf(false) }
    var route by rememberSaveable { mutableStateOf<Int?>(null) } // Bewegung, deren Strecke zu sehen ist
    activity.find { it.getInt("id") == route }?.let { return RoutePage(it) { route = null } }
    val plan = workout(ctx, today)
    Column {
        Header(tr("Heute", "Today")) { SettingsMenu() }
        LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                val done = weekMinutes(activity, today)
                val goal = weekGoal()
                val scores = remember(activity, steps, today) { scores(activity, steps, today) }
                val days = streak(scores, today)
                Card({ aiming = true }, Modifier.fillMaxWidth().padding(16.dp)) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(tr("$done von $goal Minuten diese Woche", "$done of $goal minutes this week"), style = MaterialTheme.typography.titleLarge)
                        LinearProgressIndicator({ (done / goal.toFloat()).coerceAtMost(1f) }, Modifier.fillMaxWidth())
                        Text(
                            when {
                                days > 1 -> tr("$days Tage in Folge", "$days days in a row")
                                scores.lastOrNull()?.let { it.date == today && it.run > 0 } == true -> tr("Heute schon bewegt", "Already moved today")
                                else -> tr("Heute noch nichts, auch fünf Minuten zählen", "Nothing yet today, even five minutes count")
                            },
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Button({ editing = JSONObject() }, Modifier.fillMaxWidth().padding(horizontal = 16.dp)) { Text(tr("Bewegung eintragen", "Add movement")) }
                TrackEntry()
                StepRow(today)
            }
            if (plan.isNotEmpty()) item { Section(tr("Training", "Workout")) }
            items(plan, { "w${it.getInt("id")}" }) { e ->
                val done = ticked(activity, e, today)
                ListItem(
                    headlineContent = { Text(e.getString("exercise")) },
                    supportingContent = { Text(listOf(amounts(e), if (done == null) tr("etwa ${duration(e)} min", "about ${duration(e)} min") else tr("geschafft", "done")).filter(String::isNotEmpty).joinToString(" · ")) },
                    leadingContent = { Checkbox(done != null, null) },
                    modifier = Modifier.toggleable(done != null, role = Role.Checkbox) { tick(e, today) },
                )
            }
            item {
                Section(tr("Anstupser", "Nudges"))
                Hint(tr("Zu diesen Zeiten meldet sich die KI von selbst und motiviert dich.", "At these times the AI gets in touch and motivates you."))
                if (nudges.isNotEmpty()) {
                    MutedHint()
                    if (Agent.provider(Agent.lastModel) == null) Hint(tr("Noch kein KI-Modell gewählt: Bis dahin kommt immer derselbe Satz.", "No AI model selected yet: until then you always get the same sentence."))
                }
            }
            items(nudges.sortedBy { it.getString("time") }, { it.getInt("id") }) { n ->
                val days = nudgeDays(n)
                ListItem(
                    headlineContent = { Text(n.getString("time")) },
                    supportingContent = { Text(if (days.size == 7) tr("Täglich", "Every day") else days.joinToString { dayName(it) }) },
                    trailingContent = { DeleteButton("nudges", n.getInt("id")) },
                    modifier = Modifier.clickable(onClickLabel = tr("Bearbeiten", "Edit")) { nudge = n },
                )
            }
            item {
                TextButton({ nudge = JSONObject() }, Modifier.padding(horizontal = 8.dp)) { Icon(Icons.Default.Add, null); Text(tr("Anstupser hinzufügen", "Add nudge"), Modifier.padding(start = 8.dp)) }
                Section(tr("Geschafft", "Done"))
                if (activity.isEmpty()) Hint(tr("Trag deine erste Bewegung ein oder erzähl der KI im Chat davon.", "Add your first movement or tell the AI about it in the chat."))
            }
            items(activity.sortedWith(compareByDescending<JSONObject> { it.getString("date") }.thenByDescending { it.getInt("id") }), { it.getInt("id") }) { a ->
                ListItem(
                    headlineContent = { Text(a.getString("name")) },
                    supportingContent = { Text("${LocalDate.parse(a.getString("date")).format(DAY)} · ${details(a)}") },
                    trailingContent = {
                        Row {
                            if (a.optInt("route") > 0) IconButton({ route = a.getInt("id") }) { Icon(Icons.Default.LocationOn, tr("Strecke ansehen", "View route")) }
                            DeleteButton("activity", a.getInt("id"))
                        }
                    },
                    modifier = Modifier.clickable(onClickLabel = tr("Bearbeiten", "Edit")) { editing = a },
                )
            }
        }
    }
    editing?.let { ActivityDialog(it) { editing = null } }
    nudge?.let { NudgeDialog(it) { nudge = null } }
    if (aiming) GoalDialog { aiming = false }
}

@Composable
private fun ActivityDialog(item: JSONObject, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf(item.optString("name")) }
    var date by rememberSaveable { mutableStateOf(item.optString("date").ifEmpty { "${LocalDate.now()}" }) }
    var min by rememberSaveable { mutableStateOf(if (item.has("minutes")) "${item.getInt("minutes")}" else "") }
    var km by rememberSaveable { mutableStateOf(if (item.has("km")) decimalText(item.getDouble("km")) else "") }
    val burned = (item.opt("kcal") as? Number)?.toInt() // nur nach dem Live-Tracking: Wer die Dauer ändert, kann sie mit anpassen
    var kcal by rememberSaveable { mutableStateOf(burned?.toString().orEmpty()) }
    val energy = number(kcal)
    val minutes = number(min, 1_440.0, 1.0)
    val distance = number(km, 1_000.0)
    val future = LocalDate.parse(date) > LocalDate.now()
    EditDialog(if (item.has("id")) tr("Bewegung bearbeiten", "Edit movement") else tr("Was hast du gemacht?", "What did you do?"), name.isNotBlank() && minutes != null && (km.isBlank() || distance != null) && (kcal.isBlank() || energy != null) && !future, onDismiss, {
        upsert("activity", item, JSONObject().put("name", name.trim()).put("date", date).put("minutes", minutes!!.toInt()).put("km", distance ?: JSONObject.NULL).apply { if (burned != null) put("kcal", energy ?: JSONObject.NULL) })
    }) {
        OutlinedTextField(name, { name = it.take(200) }, label = { Text(tr("Bewegung, z. B. Spaziergang", "Movement, e.g. walk")) }, singleLine = true)
        NumberField(min, tr("Minuten", "Minutes"), ok = min.isBlank() || minutes != null) { min = it }
        NumberField(km, "km (optional)", ok = km.isBlank() || distance != null) { km = it }
        if (burned != null) NumberField(kcal, "kcal (optional)") { kcal = it }
        DateField(tr("Tag", "Day"), LocalDate.parse(date)) { date = "$it" }
        if (future) Text(tr("Dieser Tag kommt erst noch.", "This day is still to come."), color = MaterialTheme.colorScheme.error)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun NudgeDialog(item: JSONObject, onDismiss: () -> Unit) {
    var time by rememberSaveable { mutableStateOf(item.optString("time").ifEmpty { "17:00" }) }
    var days by rememberSaveable { mutableStateOf(nudgeDays(item)) }
    EditDialog(if (item.has("id")) tr("Anstupser bearbeiten", "Edit nudge") else tr("Neuer Anstupser", "New nudge"), days.isNotEmpty(), onDismiss, {
        upsert("nudges", item, JSONObject().put("time", time).put("days", if (days.size == 7) JSONObject.NULL else JSONArray(days)))
    }) {
        TimeField(tr("Uhrzeit", "Time"), LocalTime.parse(time)) { time = it.format(CLOCK) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Store.DAYS.forEach { d -> FilterChip(d in days, { days = Store.DAYS.filter { (it in days) != (it == d) } }, { Text(dayName(d)) }) }
        }
    }
}

@Composable
private fun GoalDialog(onDismiss: () -> Unit) {
    var text by rememberSaveable { mutableStateOf("${weekGoal()}") }
    val goal = number(text, 10_080.0, 1.0)
    EditDialog(tr("Wochenziel", "Weekly goal"), goal != null, onDismiss, { Store.add("goals", JSONObject().put("minutes", goal!!.toInt())) }) {
        Text(tr("Die WHO empfiehlt Erwachsenen mindestens $DEFAULT_GOAL Minuten Bewegung pro Woche.", "The WHO recommends at least $DEFAULT_GOAL minutes of movement per week for adults."))
        NumberField(text, tr("Minuten pro Woche", "Minutes per week"), ok = goal != null) { text = it }
    }
}
