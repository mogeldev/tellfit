package app.tellfit

import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.LruCache
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import kotlin.math.PI
import kotlin.math.asinh
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.tan

/*
 * Eine kleine Karte aus den Bildkacheln von OpenStreetMap: ohne Google-Dienste, API-Key und Bibliothek.
 * Orte rechnet sie in Web-Mercator um: x und y von 0 (Nordwesten) bis 1 (Südosten).
 */

private const val MAX_ZOOM = 19.0
private const val MIN_ZOOM = 2.0

internal fun mapX(lon: Double) = (lon + 180) / 360
internal fun mapY(lat: Double) = (1 - asinh(tan(lat.coerceIn(-85.0, 85.0) * PI / 180)) / PI) / 2

/** Kartenausschnitt: Mitte und Zoomstufe. Bei Stufe 0 ist die Welt 256 dp breit, jede Stufe verdoppelt sie. */
internal data class Viewport(val x: Double, val y: Double, val zoom: Double) {
    /** Breite der Welt in Pixeln. */
    fun world(density: Float) = 256.0 * density * 2.0.pow(zoom)

    /** Der Punkt unter den Fingern bleibt unter ihnen. Alles in Pixeln, [cx] und [cy] ab der Mitte der Karte. */
    fun moved(cx: Float, cy: Float, dx: Float, dy: Float, scale: Float, density: Float): Viewport {
        val z = (zoom + log2(scale)).coerceIn(MIN_ZOOM, MAX_ZOOM)
        val new = copy(zoom = z).world(density)
        return Viewport((x + cx / world(density) - (cx + dx) / new).coerceIn(0.0, 1.0), (y + cy / world(density) - (cy + dy) / new).coerceIn(0.0, 1.0), z)
    }

    companion object {
        /** Zeigt die ganze [route] mit etwas Rand. */
        fun around(route: List<Fix>, size: IntSize, density: Float): Viewport {
            val xs = route.map { mapX(it.lon) }; val ys = route.map { mapY(it.lat) }
            val w = (xs.max() - xs.min()).coerceAtLeast(1e-9); val h = (ys.max() - ys.min()).coerceAtLeast(1e-9)
            val zoom = minOf(log2(size.width * 0.8 / (w * 256 * density)), log2(size.height * 0.8 / (h * 256 * density)))
            return Viewport((xs.max() + xs.min()) / 2, (ys.max() + ys.min()) / 2, zoom.coerceIn(MIN_ZOOM, 17.0))
        }
    }
}

internal data class Tile(val z: Int, val x: Int, val y: Int)

/** Kacheln, die [view] auf [size] Pixeln abdecken, die mittleren zuerst. */
internal fun tilesFor(view: Viewport, size: IntSize, density: Float): List<Tile> {
    if (size.width == 0 || size.height == 0) return emptyList()
    // Kacheln haben 256 Pixel: Auf scharfen Bildschirmen eine Stufe feiner nehmen, sonst wären sie unscharf. Zwei wären zu klein beschriftet
    val z = (view.zoom + log2(density) - 0.5).roundToInt().coerceIn(0, MAX_ZOOM.toInt())
    val n = 1 shl z
    val px = view.world(density) / n
    fun range(center: Double, length: Int): IntRange {
        val mid = center * n
        return floor(mid - length / 2 / px).toInt().coerceAtLeast(0)..floor(mid + length / 2 / px).toInt().coerceAtMost(n - 1)
    }
    return range(view.y, size.height).flatMap { y -> range(view.x, size.width).map { x -> Tile(z, x, y) } }
        .sortedBy { (it.x + 0.5 - view.x * n).pow(2) + (it.y + 0.5 - view.y * n).pow(2) }
}

/**
 * Holt Kacheln und hebt sie auf. OpenStreetMap verlangt eine Kennung der App, die Nennung auf der Karte und einen Zwischenspeicher für mindestens sieben Tage;
 * Gebiete auf Vorrat zu laden ist verboten. An den Dienst gehen nur die Nummern der gezeigten Kacheln.
 */
internal object Tiles {
    /** Nur für Tests: anderer Server. */
    var host = ""
    private const val DAY_MS = 86_400_000L
    private val memory = LruCache<Tile, ImageBitmap>(96) // je 256 KB
    private val gate = Semaphore(2)
    private var tidied = false
    /** Compose beobachtet diesen Zähler: Jede neue Kachel zeichnet die Karte neu. */
    val loaded = mutableIntStateOf(0)

    fun ready(t: Tile): ImageBitmap? = memory.get(t)

    /** Lädt [t] in den Speicher. Ohne Netz versucht sie es weiter, bis der Aufrufer abbricht. */
    suspend fun want(ctx: Context, t: Tile) {
        while (ready(t) == null) {
            val image = try { gate.withPermit { withContext(Dispatchers.IO) { fetch(File(ctx.cacheDir, "tiles"), t) } } } catch (_: IOException) { null }
            if (image == null) { delay(20_000); continue }
            memory.put(t, image)
            loaded.intValue++
        }
    }

    /** Blockiert. Älter als sieben Tage: neu holen, ohne Netz trotzdem nehmen. */
    fun fetch(dir: File, t: Tile): ImageBitmap {
        tidy(dir)
        val f = File(dir, "${t.z}-${t.x}-${t.y}.png")
        fun stored() = if (f.exists()) decoded(f.readBytes()) else null
        if (System.currentTimeMillis() - f.lastModified() < 7 * DAY_MS) stored()?.let { return it }
        return try {
            val bytes = download("${host.ifEmpty { "https://tile.openstreetmap.org" }}/${t.z}/${t.x}/${t.y}.png")
            val image = decoded(bytes) ?: throw IOException("Keine Kachel") // z. B. die Anmeldeseite eines WLANs
            // Erst daneben schreiben: Ein Abbruch hinterließe sonst ein halbes Bild
            runCatching { val part = File(dir, "${f.name}.${Thread.currentThread().id}"); part.writeBytes(bytes); part.renameTo(f) }
            image
        } catch (e: IOException) { stored() ?: throw e }
    }

    private fun decoded(bytes: ByteArray) = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()

    @Synchronized
    private fun tidy(dir: File) {
        if (tidied) return
        tidied = true
        dir.mkdirs()
        dir.listFiles().orEmpty().filter { System.currentTimeMillis() - it.lastModified() > 60 * DAY_MS }.forEach { it.delete() }
    }

    private fun download(url: String): ByteArray {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000
        c.readTimeout = 15_000
        c.setRequestProperty("User-Agent", "$APP (https://github.com/mogeldev/tellfit)")
        if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
        return c.inputStream.use { it.readBytes() }
    }
}

private val ROUTE = Color(0xFF1565C0) // fest: Die Karte ist auch im Dunkelmodus hell

/** Karte mit [route]. Mit [here] folgt sie diesem Ort, bis der Nutzer sie verschiebt, sonst zeigt sie die ganze Strecke. */
@Composable
internal fun RouteMap(route: List<Fix>, here: Fix?, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val density = LocalDensity.current.density
    var size by remember { mutableStateOf(IntSize.Zero) }
    var chosen by remember { mutableStateOf<Viewport?>(null) } // vom Nutzer verschoben
    var zoom by remember { mutableDoubleStateOf(16.0) }
    if (route.isEmpty() && here == null) return
    val whole = remember(route.size, size) { if (here != null || route.isEmpty() || size == IntSize.Zero) null else Viewport.around(route, size, density) }
    val view = chosen ?: here?.let { Viewport(mapX(it.lon), mapY(it.lat), zoom) } ?: whole ?: Viewport(mapX(route.last().lon), mapY(route.last().lat), zoom)
    val now by rememberUpdatedState(view)
    val tiles = remember(view, size, density) { tilesFor(view, size, density) }
    LaunchedEffect(tiles.toSet()) { tiles.forEach { launch { Tiles.want(ctx, it) } } }
    fun zoomBy(steps: Double) {
        if (chosen == null && here != null) zoom = (zoom + steps).coerceIn(MIN_ZOOM, MAX_ZOOM) // folgt weiter
        else chosen = view.copy(zoom = (view.zoom + steps).coerceIn(MIN_ZOOM, MAX_ZOOM))
    }

    Box(modifier.clipToBounds().background(Color(0xFFE4E4E0)).onSizeChanged { size = it }) {
        val label = tr("Karte mit deiner Strecke", "Map with your route")
        Canvas(Modifier.matchParentSize().semantics { contentDescription = label }.pointerInput(density) {
            detectTransformGestures { at, pan, scale, _ -> chosen = now.moved(at.x - this.size.width / 2f, at.y - this.size.height / 2f, pan.x, pan.y, scale, density) }
        }) {
            Tiles.loaded.intValue // neu zeichnen, wenn eine Kachel dazukommt
            val world = view.world(density)
            val left = view.x * world - this.size.width / 2
            val top = view.y * world - this.size.height / 2
            for (t in tiles) {
                val px = world / (1 shl t.z)
                // Auf ganze Pixel, damit zwischen den Kacheln keine Linien bleiben
                val from = IntOffset((t.x * px - left).roundToInt(), (t.y * px - top).roundToInt())
                val to = IntSize(((t.x + 1) * px - left).roundToInt() - from.x, ((t.y + 1) * px - top).roundToInt() - from.y)
                // Fehlt sie noch, so lange der passende Teil einer gröberen
                for (up in 0..minOf(4, t.z)) {
                    val image = Tiles.ready(Tile(t.z - up, t.x shr up, t.y shr up)) ?: continue
                    val part = image.width shr up
                    drawImage(image, IntOffset((t.x and (1 shl up) - 1) * part, (t.y and (1 shl up) - 1) * part), IntSize(part, part), from, to)
                    break
                }
            }
            fun place(f: Fix) = Offset((mapX(f.lon) * world - left).toFloat(), (mapY(f.lat) * world - top).toFloat())
            val line = Path()
            for (f in route) place(f).let { if (f.start) line.moveTo(it.x, it.y) else line.lineTo(it.x, it.y) }
            for ((color, width) in listOf(Color.White to 8.dp, ROUTE to 5.dp)) drawPath(line, color, style = Stroke(width.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
            fun dot(f: Fix, color: Color) { drawCircle(Color.White, 9.dp.toPx(), place(f)); drawCircle(color, 6.dp.toPx(), place(f)) }
            route.firstOrNull()?.let { dot(it, Color(0xFF2E7D32)) }
            (here ?: route.lastOrNull())?.let { dot(it, ROUTE) }
        }
        Column(Modifier.align(Alignment.TopEnd).padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val closer = tr("Vergrößern", "Zoom in"); val wider = tr("Verkleinern", "Zoom out")
            FilledTonalIconButton({ zoomBy(1.0) }) { Text("+", Modifier.semantics { contentDescription = closer }, style = MaterialTheme.typography.titleLarge) }
            FilledTonalIconButton({ zoomBy(-1.0) }) { Text("−", Modifier.semantics { contentDescription = wider }, style = MaterialTheme.typography.titleLarge) }
            if (chosen != null) FilledTonalIconButton({ chosen = null }) { Icon(Icons.Default.LocationOn, if (here != null) tr("Zu mir", "Go to my position") else tr("Ganze Strecke", "Whole route")) }
        }
        Text(
            tr("© OpenStreetMap-Mitwirkende", "© OpenStreetMap contributors"),
            Modifier.align(Alignment.BottomEnd).background(Color.White.copy(alpha = 0.8f)).clickable { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.openstreetmap.org/copyright"))) } }.padding(horizontal = 6.dp, vertical = 2.dp),
            color = Color.Black, style = MaterialTheme.typography.labelSmall,
        )
    }
}
