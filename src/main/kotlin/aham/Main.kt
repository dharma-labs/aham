package aham

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.animation.Crossfade
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.awt.SwingPanel
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPlacement
import androidx.compose.ui.window.application
import androidx.compose.ui.window.rememberWindowState
import javafx.application.Platform
import javafx.embed.swing.JFXPanel
import javafx.scene.Scene
import javafx.scene.layout.StackPane
import javafx.stage.Stage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.net.URL
import javax.imageio.ImageIO

private val Ink = Color(0xFF0B0B0A)
private val Paper = Color(0xFFFFFFFF)
private val Stone = Color(0xFF9A948A)
private val StoneLight = Color(0xFF5F5A52)
private val SurfaceDark = Color(0xFF161614)
private val SurfaceLight = Color(0xFFEFEBE4)
private val Terracotta = Color(0xFFA65F43)

private val LocalMuted = staticCompositionLocalOf { Stone }
private val LocalSurfaceTone = staticCompositionLocalOf { SurfaceDark }
private val LocalCardBorder = staticCompositionLocalOf { Color(0xFF23231F) }

@Composable
private fun mutedText(): Color = LocalMuted.current

@Composable
private fun panelTone(): Color = LocalSurfaceTone.current

private val defaultService = Repository.services().firstOrNull()

private enum class Section(val label: String) {
    HOME("Home"), EXPLORE("Explore"), LIBRARY("Library"), SETTINGS("Settings")
}

private class AppState {
    var section by mutableStateOf(Section.HOME)
    var dark by mutableStateOf(true)
    var serviceId by mutableStateOf(defaultService?.second ?: 0)
    var serviceName by mutableStateOf(defaultService?.first ?: "YouTube")
    var query by mutableStateOf("")
    var videos by mutableStateOf<List<Video>>(emptyList())
    var loading by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
    var history by mutableStateOf(History.load())

    var watching by mutableStateOf<Video?>(null)
    var watchTab by mutableStateOf(0)
    var comments by mutableStateOf<List<Comment>>(emptyList())
    var commentsBusy by mutableStateOf(false)

    val controller = PlayerController()
    private var autoPlayed = false

    fun loadHome() = load { Repository.home(serviceId) }
    fun loadSearch() = load { Repository.search(serviceId, query) }

    /** Nothing ships without suggestions; fall back to the feed the viewer came from. */
    fun upNext(video: Video): List<Video> =
        controller.watch?.related.orEmpty().ifEmpty { videos.filter { it.url != video.url } }

    fun open(video: Video) {
        watching = video
        watchTab = 0
        comments = emptyList()
        controller.serviceId = serviceId
        if (controller.hub == null) controller.hub = StreamHub()
        if (history.none { it.url == video.url }) {
            history = listOf(video) + history.take(99)
            History.save(history)
        }
        controller.open(video)
    }

    fun closeWatch() {
        controller.fx?.stop()
        controller.hub?.shutdown()
        controller.hub = null
        controller.watch = null
        watching = null
    }

    fun loadComments() {
        val video = watching ?: return
        if (comments.isNotEmpty() || commentsBusy) return
        commentsBusy = true
        Thread {
            val result = runCatching { Repository.comments(serviceId, video.url) }.getOrDefault(emptyList())
            comments = result
            commentsBusy = false
        }.apply { isDaemon = true }.start()
    }

    private fun load(block: () -> List<Video>) {
        loading = true
        error = null
        Thread {
            try {
                videos = block()
                maybeAutoplay()
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
            } finally {
                loading = false
            }
        }.start()
    }

    /** AHAM_AUTOPLAY=<query> opens the shortest result straight into the player (verification runs). */
    private fun maybeAutoplay() {
        if (System.getenv("AHAM_AUTOPLAY") == null || autoPlayed || watching != null) return
        val candidate = videos.shortestKnown() ?: return
        autoPlayed = true
        open(candidate)
        armUiProbe()
    }

    /** AHAM_GEO prints the settings control's screen position once video is moving, then switches rendition. */
    private fun armUiProbe() {
        if (System.getenv("AHAM_GEO") == null) return
        Thread {
            val player = controller
            var waited = 0
            while (waited < 120 && player.fx == null) { Thread.sleep(250); waited++ }
            waited = 0
            while (waited < 120 && player.position <= 0.0) { Thread.sleep(250); waited++ }
            player.fx?.probe()
            Thread.sleep(1200)
            player.fx?.chooseFromMenu(System.getenv("AHAM_GEO"))
        }.apply { isDaemon = true; name = "aham-probe" }.start()
    }
}

private fun List<Video>.shortestKnown(): Video? =
    filter { it.durationSeconds > 0 }.minByOrNull { it.durationSeconds } ?: firstOrNull()

private fun clock(seconds: Double): String {
    val total = seconds.toLong().coerceAtLeast(0)
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

private fun count(value: Long): String = when {
    value >= 1_000_000_000 -> "%.1fB".format(value / 1e9)
    value >= 1_000_000 -> "%.1fM".format(value / 1e6)
    value >= 1_000 -> "%.1fk".format(value / 1e3)
    else -> value.toString()
}

fun main() {
    System.getenv("AHAM_VERIFY")?.let { kotlin.system.exitProcess(verifyPlayback(it)) }
    System.getenv("AHAM_HLS")?.let { kotlin.system.exitProcess(probeHls(it)) }
    System.getenv("AHAM_SERVE")?.let { path ->
        val hub = StreamHub()
        val url = hub.serveFile(path)
        println("SERVE $url")
        kotlin.system.exitProcess(verifyPlayback(url))
    }
    if (System.getenv("AHAM_E2E") != null) kotlin.system.exitProcess(endToEnd())
    runApp()
}

/** Does JavaFX play YouTube's adaptive manifest without a remux step? */
private fun probeHls(videoUrl: String): Int {
    Repository.init()
    val hls = Repository.hlsUrl(Repository.services().first().second, videoUrl)
    println("HLS url=${hls?.take(120)}")
    if (hls == null) return 3
    return verifyPlayback(hls)
}

/* ------------------------------------------------------------------ harnesses */

/** Headless proof that a source really decodes: the JavaFX clock only advances on live frames. */
private fun verifyPlayback(source: String): Int {
    val started = java.util.concurrent.CountDownLatch(1)
    javax.swing.SwingUtilities.invokeLater { JFXPanel(); started.countDown() }
    if (!started.await(15, java.util.concurrent.TimeUnit.SECONDS)) {
        println("VERIFY javafx panel failed to start")
        return 2
    }

    val failure = java.util.concurrent.atomic.AtomicReference<String?>(null)
    val playerRef = java.util.concurrent.atomic.AtomicReference<MediaPlayerHolder?>()
    Platform.runLater {
        runCatching { playerRef.set(MediaPlayerHolder(source)) }.onFailure { failure.set(it.message) }
    }

    var maxTime = 0.0
    var firstFrameAt = -1.0
    val began = System.currentTimeMillis()
    repeat(20) { tick ->
        Thread.sleep(1000)
        val holder = playerRef.get()
        if (holder != null) {
            val seconds = holder.seconds()
            if (seconds > 0 && firstFrameAt < 0) firstFrameAt = (System.currentTimeMillis() - began) / 1000.0
            maxTime = kotlin.math.max(maxTime, seconds)
        }
        println(
            "VERIFY t=${tick + 1}s played=${maxTime}s error=${failure.get()} state=${holder?.describe() ?: "no-player"}"
        )
    }
    val ok = maxTime > 2.0 && failure.get() == null
    println("VERIFY result=${if (ok) "PLAYING" else "FAILED"} decodedSeconds=$maxTime startedAfter=${firstFrameAt}s")
    return if (ok) 0 else 1
}

private class MediaPlayerHolder(url: String) {
    private val media = javafx.scene.media.Media(url)
    private val view = javafx.scene.media.MediaView(javafx.scene.media.MediaPlayer(media))
    private val player = view.mediaPlayer
    private val stage = Stage().apply {
        scene = Scene(StackPane(view), 640.0, 360.0)
        x = -4000.0
        y = -4000.0
        show()
    }

    init {
        player.play()
    }

    fun seconds(): Double = player.currentTime.toMillis() / 1000.0
    fun describe(): String = runCatching {
        "mediaErr=${media.error} mediaDur=${"%.1f".format(media.duration.toMillis() / 1000.0)}s" +
            " size=${media.width}x${media.height} player=${player.status} shown=${stage.isShowing}"
    }.getOrElse { "probe=${it.message}" }
}

/** Console walk of the whole chain: feed -> watch metadata -> instant stream -> decode. */
private fun endToEnd(): Int {
    Repository.init()
    val serviceId = Repository.services().first().second
    println("E2E ffmpeg=${Muxer.ffmpeg()}")
    val query = System.getenv("AHAM_E2E").orEmpty().takeIf { it.isNotBlank() && it != "1" }
    val videos = if (query != null) Repository.search(serviceId, query) else Repository.home(serviceId)
    println("E2E source=${query ?: "home"} count=${videos.size}")
    val video = videos.shortestKnown() ?: run { println("E2E empty feed"); return 3 }
    println("E2E picked=${video.title} secs=${video.durationSeconds}")

    val began = System.currentTimeMillis()
    val watch = Repository.watch(serviceId, video.url)
    println(
        "E2E qualities=${watch.qualities.map { "${it.label}:${it.codec.take(4)}:${if (it.playable) "ok" else "x"}" }} " +
            "audio=${watch.audioUrl != null} subs=${watch.subtitles.size} related=${watch.related.size} desc=${watch.description.length}"
    )

    val hub = StreamHub()
    val quality = with(Repository) { watch.defaultQuality() }
        ?: run { println("E2E no quality"); hub.shutdown(); return 4 }
    val url = hub.open(
        videoUrl = quality.url,
        audioUrl = if (watch.progressiveUrl == quality.url) null else watch.audioUrl,
        atSeconds = 0.0,
        totalSeconds = watch.video.durationSeconds.toDouble(),
        bitsPerSecond = quality.bitsPerSecond + watch.audioBits,
    )
    println("E2E stream=$url declaredBytes=${hub.lastDeclaredBytes} at=${quality.label} codec=${quality.codec}")
    val live = java.io.File(
        System.getenv("APPDATA") ?: System.getProperty("user.home"),
        "AHAM\\live\\s1.mp4",
    )
    val sampler = Thread {
        repeat(10) {
            Thread.sleep(2000)
            println("E2E t=${(it + 1) * 2}s file=${live.length() / 1024}KB err=${hub.lastError}")
        }
    }.apply { isDaemon = true; start() }
    val code = verifyPlayback(url)
    sampler.join(1000)
    println("E2E totalSeconds=${(System.currentTimeMillis() - began) / 1000.0}")
    hub.shutdown()
    return code
}

/* ------------------------------------------------------------------ app */

private fun runApp() = application {
    val state = remember { AppState() }
    var booted by remember { mutableStateOf(false) }
    val controller = state.controller
    val windowState = rememberWindowState(size = DpSize(1320.dp, 880.dp))

    LaunchedEffect(controller.fullscreen) {
        windowState.placement = if (controller.fullscreen) WindowPlacement.Fullscreen else WindowPlacement.Floating
    }

    Window(onCloseRequest = {
        controller.dispose()
        exitApplication()
    }, title = "AHAM", state = windowState) {
        LaunchedEffect(Unit) {
            kotlinx.coroutines.delay(2200)
            booted = true
            val query = System.getenv("AHAM_AUTOPLAY").orEmpty().takeIf { it.isNotBlank() && it != "1" }
            if (query != null) {
                state.query = query
                state.loadSearch()
            } else {
                state.loadHome()
            }
        }

        val background = if (state.dark) Ink else Paper
        val foreground = if (state.dark) Paper else Ink

        CompositionLocalProvider(
            LocalMuted provides if (state.dark) Stone else StoneLight,
            LocalSurfaceTone provides if (state.dark) SurfaceDark else SurfaceLight,
            LocalCardBorder provides if (state.dark) Color(0xFF23231F) else Color(0xFFE2DED6),
            androidx.compose.material3.LocalContentColor provides foreground,
        ) {
            MaterialTheme(
                colorScheme = if (state.dark) {
                    darkColorScheme(background = Ink, surface = Ink, onBackground = Paper,
                        onSurface = Paper, primary = Terracotta)
                } else {
                    lightColorScheme(background = Paper, surface = Paper, onBackground = Ink,
                        onSurface = Ink, primary = Terracotta)
                }
            ) {
                Box(Modifier.fillMaxSize().background(background)) {
                    Column(Modifier.fillMaxSize()) {
                        if (!controller.fullscreen) TopBar(state, foreground)
                        Box(
                            Modifier.weight(1f).fillMaxWidth()
                                .padding(horizontal = if (controller.fullscreen) 0.dp else 26.dp)
                                .padding(top = if (controller.fullscreen) 0.dp else 18.dp)
                        ) {
                            val current = state.watching
                            when {
                                current != null -> WatchView(state, current)
                                else -> Centered {
                                    when (state.section) {
                                        Section.HOME -> HomeView(state)
                                        Section.EXPLORE -> ExploreView(state)
                                        Section.LIBRARY -> LibraryView(state)
                                        Section.SETTINGS -> SettingsView(state)
                                    }
                                }
                            }
                        }
                        if (!controller.fullscreen) FooterBar(state)
                    }
                }

                if (!booted) OpeningOverlay()
            }
        }
    }
}

@Composable
private fun Centered(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Box(Modifier.widthIn(max = 1180.dp).fillMaxSize()) { content() }
    }
}

@Composable
private fun Card(
    modifier: Modifier = Modifier,
    pad: Boolean = true,
    content: @Composable () -> Unit,
) {
    Box(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(panelTone())
            .border(1.dp, LocalCardBorder.current, RoundedCornerShape(16.dp))
            .then(if (pad) Modifier.padding(18.dp) else Modifier)
    ) { content() }
}

/* ------------------------------------------------------------------ chrome */

@Composable
private fun TopBar(state: AppState, foreground: Color) {
    Row(
        Modifier.fillMaxWidth().height(72.dp).padding(horizontal = 26.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Butterfly(Modifier.size(26.dp), foreground)
        Spacer(Modifier.width(11.dp))
        Column {
            Text("अहम्", color = foreground, fontSize = 19.sp, fontWeight = FontWeight.Medium)
            Text("by Dharmendra", color = mutedText(), fontSize = 10.sp, letterSpacing = 0.6.sp)
        }

        Spacer(Modifier.weight(1f))

        Row(
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            modifier = Modifier.clip(RoundedCornerShape(999.dp))
                .background(panelTone())
                .padding(4.dp)
        ) {
            Section.values().forEach { section ->
                val selected = state.section == section && state.watching == null
                Text(
                    section.label,
                    color = if (selected) foreground else mutedText(),
                    fontSize = 12.5.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .then(if (selected) Modifier.background(if (state.dark) Ink else Paper) else Modifier)
                        .clickable {
                            if (state.watching != null) state.closeWatch()
                            state.section = section
                            if (section == Section.HOME) state.loadHome()
                        }
                        .padding(horizontal = 16.dp, vertical = 7.dp),
                )
            }
        }

        Spacer(Modifier.weight(1f))

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val ffmpegReady = remember { Muxer.ffmpeg() != null }
            Text(
                if (ffmpegReady) "STREAMING READY" else "FFMPEG MISSING",
                color = if (ffmpegReady) Terracotta else Color(0xFFC0392B),
                fontSize = 10.sp,
                letterSpacing = 1.2.sp,
                modifier = Modifier.clip(RoundedCornerShape(999.dp))
                    .background(panelTone())
                    .padding(horizontal = 12.dp, vertical = 7.dp),
            )
            Text(
                if (state.dark) "LIGHT" else "DARK",
                color = mutedText(),
                fontSize = 11.sp,
                letterSpacing = 1.4.sp,
                modifier = Modifier.clip(CircleShape)
                    .background(panelTone())
                    .clickable { state.dark = !state.dark }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
            )
        }
    }
    Box(Modifier.fillMaxWidth().height(1.dp).background(LocalCardBorder.current))
}

@Composable
private fun FooterBar(state: AppState) {
    Box(Modifier.fillMaxWidth().padding(horizontal = 26.dp, vertical = 14.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Butterfly(Modifier.size(14.dp), mutedText())
            Spacer(Modifier.width(8.dp))
            Text("अहम् · a quieter way to watch", color = mutedText(), fontSize = 11.5.sp)
            Spacer(Modifier.weight(1f))
            Text("${state.serviceName} · NewPipe extractor · GPL-3.0", color = mutedText(), fontSize = 11.5.sp)
        }
    }
}

@Composable
private fun Butterfly(modifier: Modifier = Modifier, tint: Color) {
    androidx.compose.foundation.Canvas(modifier) {
        val w = size.width
        val h = size.height
        val path = Path().apply {
            moveTo(w * 0.48f, h * 0.28f)
            cubicTo(w * 0.40f, h * 0.10f, w * 0.18f, h * 0.08f, w * 0.14f, h * 0.26f)
            cubicTo(w * 0.10f, h * 0.44f, w * 0.30f, h * 0.54f, w * 0.48f, h * 0.50f)
            close()
            moveTo(w * 0.52f, h * 0.28f)
            cubicTo(w * 0.60f, h * 0.10f, w * 0.82f, h * 0.08f, w * 0.86f, h * 0.26f)
            cubicTo(w * 0.90f, h * 0.44f, w * 0.70f, h * 0.54f, w * 0.52f, h * 0.50f)
            close()
            moveTo(w * 0.48f, h * 0.56f)
            cubicTo(w * 0.36f, h * 0.60f, w * 0.30f, h * 0.78f, w * 0.38f, h * 0.86f)
            cubicTo(w * 0.45f, h * 0.92f, w * 0.48f, h * 0.74f, w * 0.48f, h * 0.64f)
            close()
            moveTo(w * 0.52f, h * 0.56f)
            cubicTo(w * 0.64f, h * 0.60f, w * 0.70f, h * 0.78f, w * 0.62f, h * 0.86f)
            cubicTo(w * 0.55f, h * 0.92f, w * 0.52f, h * 0.74f, w * 0.52f, h * 0.64f)
            close()
            addRect(androidx.compose.ui.geometry.Rect(w * 0.485f, h * 0.26f, w * 0.515f, h * 0.78f))
        }
        drawPath(path, tint)
    }
}

@Composable
private fun OpeningOverlay() {
    Box(Modifier.fillMaxSize().background(Ink), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Butterfly(Modifier.size(62.dp), Paper)
            Spacer(Modifier.height(16.dp))
            Text("अहम्", color = Paper, fontSize = 42.sp)
            Spacer(Modifier.height(8.dp))
            Text("by Dharmendra", color = Stone, fontSize = 12.sp, letterSpacing = 1.sp)
        }
    }
}

/* ------------------------------------------------------------------ feeds */

@Composable
private fun HomeView(state: AppState) {
    FeedBody(state, emptyLabel = "Loading…", grid = true)
}

@Composable
private fun ExploreView(state: AppState) {
    Column(Modifier.fillMaxSize()) {
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = state.query,
            onValueChange = { state.query = it },
            singleLine = true,
            placeholder = { Text("Search", color = mutedText()) },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { state.loadSearch() }),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(16.dp))
        FeedBody(state, emptyLabel = "Search for something to begin.", grid = true)
    }
}

@Composable
private fun FeedBody(state: AppState, emptyLabel: String, grid: Boolean) {
    when {
        state.loading -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Terracotta, strokeWidth = 2.dp)
        }
        state.error != null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Could not load: ${state.error}", color = mutedText(), fontSize = 13.sp)
        }
        else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(bottom = 24.dp)) {
            if (state.videos.isEmpty()) item {
                Text(emptyLabel, color = mutedText(), fontSize = 13.sp, modifier = Modifier.padding(vertical = 18.dp))
            }
            state.videos.chunked(if (grid) 3 else 1).forEach { rowVideos ->
                item {
                    Row(Modifier.fillMaxWidth().padding(bottom = 18.dp), horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                        rowVideos.forEach { video ->
                            Box(Modifier.weight(1f)) { VideoCard(video) { state.open(video) } }
                        }
                        repeat((if (grid) 3 else 1) - rowVideos.size) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoCard(video: Video, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clickable(onClick = onClick)) {
        Thumbnail(video.thumbnail, video.duration, 8.dp)
        Spacer(Modifier.height(9.dp))
        Text(video.title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2,
            overflow = TextOverflow.Ellipsis)
        Spacer(Modifier.height(3.dp))
        Text(video.channel, color = mutedText(), fontSize = 12.sp, maxLines = 1,
            overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun VideoRow(video: Video, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 9.dp)) {
        Box(Modifier.width(168.dp)) { Thumbnail(video.thumbnail, video.duration, 6.dp) }
        Column(Modifier.padding(start = 13.dp)) {
            Text(video.title, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 2,
                overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            Text(video.channel, color = mutedText(), fontSize = 12.sp, maxLines = 1)
        }
    }
}

@Composable
private fun Thumbnail(url: String?, duration: String, radius: androidx.compose.ui.unit.Dp) {
    // Starting from the cache means a scroll-back shows the picture immediately instead of a grey
    // box that then pops in.
    var bitmap by remember(url) { mutableStateOf(url?.let(::cachedThumb)) }
    LaunchedEffect(url) {
        if (url != null && bitmap == null) {
            bitmap = withContext(Dispatchers.IO) { decodeThumb(url) }
        }
    }
    Box(
        Modifier.fillMaxWidth().aspectRatio(16f / 9f)
            .clip(RoundedCornerShape(radius))
            .background(panelTone()),
        contentAlignment = Alignment.BottomEnd,
    ) {
        Crossfade(targetState = bitmap, label = "thumb", modifier = Modifier.fillMaxSize()) { image ->
            if (image != null) {
                Image(image, contentDescription = null, modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop)
            }
        }
        if (duration.isNotEmpty()) {
            Text(duration, color = Paper, fontSize = 10.5.sp,
                modifier = Modifier.padding(7.dp)
                    .background(Color(0xCC0B0B0A), RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp))
        }
    }
}

/** Decoded pictures stay in memory: YouTube reuses the same handful of thumbnails across pages. */
private val thumbCache = object : LinkedHashMap<String, ImageBitmap>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, ImageBitmap>?): Boolean = size > 240
}

private fun cachedThumb(url: String): ImageBitmap? = synchronized(thumbCache) { thumbCache[url] }

private fun decodeThumb(url: String): ImageBitmap? = runCatching {
    val source = ImageIO.read(URL(url)) ?: return@runCatching null
    val picture = if (source.width > 336) shrink(source, 336) else source
    picture.toComposeImageBitmap().also { synchronized(thumbCache) { thumbCache[url] = it } }
}.getOrNull()

private fun shrink(source: java.awt.image.BufferedImage, width: Int): java.awt.image.BufferedImage {
    val height = (source.height.toLong() * width / source.width).toInt().coerceAtLeast(1)
    val out = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_ARGB)
    val g = out.createGraphics()
    g.setRenderingHint(
        java.awt.RenderingHints.KEY_INTERPOLATION,
        java.awt.RenderingHints.VALUE_INTERPOLATION_BILINEAR,
    )
    g.drawImage(source, 0, 0, width, height, null)
    g.dispose()
    return out
}

/* ------------------------------------------------------------------ library & settings */

@Composable
private fun LibraryView(state: AppState) {
    Column(Modifier.fillMaxSize()) {
        Spacer(Modifier.height(20.dp))
        Text("COLLECTION", color = mutedText(), fontSize = 10.5.sp, letterSpacing = 2.sp)
        Text("Library", fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(16.dp))
        Card {
            if (state.history.isEmpty()) {
                Text("Nothing watched yet.", color = mutedText(), fontSize = 13.sp)
            } else {
                Column {
                    state.history.take(40).forEach { video ->
                        VideoRow(video) { state.open(video) }
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        Text(
            "Clear history",
            color = mutedText(),
            fontSize = 12.sp,
            modifier = Modifier.clickable {
                state.history = emptyList()
                History.save(emptyList())
            }.padding(vertical = 6.dp),
        )
    }
}

@Composable
private fun SettingsView(state: AppState) {
    Column(Modifier.fillMaxSize()) {
        Spacer(Modifier.height(20.dp))
        Text("Settings", fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(16.dp))

        Text("SERVICE", color = mutedText(), fontSize = 10.5.sp, letterSpacing = 2.sp)
        Spacer(Modifier.height(8.dp))
        Card {
            Column {
                Repository.services().forEach { (name, id) ->
                    val selected = state.serviceId == id
                    Row(Modifier.fillMaxWidth().clickable {
                        state.serviceId = id
                        state.serviceName = name
                        state.section = Section.HOME
                        state.loadHome()
                    }.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(name, fontSize = 14.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
                        if (selected) {
                            Spacer(Modifier.width(10.dp))
                            Text("CURRENT", color = Terracotta, fontSize = 10.sp, letterSpacing = 1.4.sp)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(20.dp))
        Text("APPEARANCE", color = mutedText(), fontSize = 10.5.sp, letterSpacing = 2.sp)
        Spacer(Modifier.height(8.dp))
        Card {
            Text(
                if (state.dark) "Black background, white text" else "White background, black text",
                fontSize = 14.sp,
                modifier = Modifier.clickable { state.dark = !state.dark }.padding(vertical = 6.dp),
            )
        }

        Spacer(Modifier.height(20.dp))
        Text("PLAYBACK", color = mutedText(), fontSize = 10.5.sp, letterSpacing = 2.sp)
        Spacer(Modifier.height(8.dp))
        Card {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "Engine  ·  ${if (Muxer.ffmpeg() != null) "ffmpeg + local stream" else "ffmpeg not found"}",
                    fontSize = 13.sp,
                )
                Text(
                    "Cache  ·  %s".format(readCacheSize()),
                    color = mutedText(),
                    fontSize = 12.5.sp,
                )
                Text(
                    "Shortcuts  ·  k play · j/l ±10s · ←/→ ±5s · m mute · f fullscreen · t theater · c subtitles · 0-9 jump",
                    color = mutedText(),
                    fontSize = 12.sp,
                )
            }
        }

        Spacer(Modifier.height(22.dp))
        Text("Built by Dharmendra · GPL-3.0", color = mutedText(), fontSize = 12.sp)
    }
}

private fun readCacheSize(): String = runCatching {
    val dir = Muxer.cacheDir()
    val bytes = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    "%.1f MB".format(bytes / 1e6)
}.getOrDefault("0 MB")

/* ------------------------------------------------------------------ watch page */

private val watchTabs = listOf("Related", "Description", "Comments")

@Composable
private fun WatchView(state: AppState, video: Video) {
    val controller = state.controller
    val fullscreen = controller.fullscreen
    Row(Modifier.fillMaxSize()) {
        Column(Modifier.weight(if (fullscreen) 1f else 1.62f)) {
            // A player that fills a tall window buries the tabs, so the video box is capped: the
            // description, comments and related rows always stay on screen.
            if (fullscreen) {
                Box(Modifier.fillMaxSize().background(Color.Black)) { PlayerSurface(state) }
            } else {
                Box(
                    Modifier.align(Alignment.CenterHorizontally).widthIn(max = 900.dp)
                        .aspectRatio(16f / 9f).background(Color.Black)
                ) { PlayerSurface(state) }
            }

            if (!fullscreen) {
                Spacer(Modifier.height(14.dp))
                Text(video.title, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 2,
                    overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(12.dp))
                MetaRow(state, video)
                Spacer(Modifier.height(14.dp))
                TabBar(state)
                Spacer(Modifier.height(12.dp))
                TabContent(state, video)
                Spacer(Modifier.height(20.dp))
            }
        }
        if (!fullscreen) {
            Spacer(Modifier.width(22.dp))
            Column(Modifier.width(360.dp).fillMaxHeight()) {
                Text("UP NEXT", color = mutedText(), fontSize = 10.5.sp, letterSpacing = 2.sp)
                Spacer(Modifier.height(10.dp))
                val related = state.upNext(video)
                if (related.isEmpty()) {
                    Text("No suggestions available.", color = mutedText(), fontSize = 12.5.sp)
                } else {
                    LazyColumn(Modifier.fillMaxSize()) {
                        items(related.take(20)) { item ->
                            Row(Modifier.fillMaxWidth().clickable { state.open(item) }.padding(bottom = 12.dp)) {
                                Box(Modifier.width(140.dp)) { Thumbnail(item.thumbnail, item.duration, 6.dp) }
                                Column(Modifier.padding(start = 10.dp)) {
                                    Text(item.title, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold,
                                        maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(item.channel, color = mutedText(), fontSize = 11.sp, maxLines = 1)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerSurface(state: AppState) {
    val controller = state.controller
    SwingPanel(
        factory = {
            JFXPanel().also { panel ->
                val fx = controller.fx ?: FxPlayer(controller).also { controller.fx = it }
                Platform.runLater {
                    panel.scene = fx.scene()
                    fx.ready()
                }
            }
        },
        modifier = Modifier.fillMaxSize(),
    )
    val error = controller.error
    if (error != null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text(error, color = mutedText(), fontSize = 13.sp)
                Spacer(Modifier.height(12.dp))
                Button(
                    onClick = { state.controller.video?.let { Repository.openInBrowser(it.url) } },
                    colors = ButtonDefaults.buttonColors(containerColor = Terracotta, contentColor = Paper),
                    shape = RoundedCornerShape(999.dp),
                ) { Text("Open in browser", fontSize = 12.5.sp) }
            }
        }
    } else if (controller.busy) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator(color = Terracotta, strokeWidth = 2.dp)
        }
    }
}

@Composable
private fun MetaRow(state: AppState, video: Video) {
    val watch = state.controller.watch
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column {
            Text(watch?.channel ?: video.channel, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
            Text(
                listOfNotNull(
                    watch?.views?.let { "${count(it)} views" }?.takeIf { watch != null && it != "0 views" },
                    watch?.uploadDate?.takeIf { it.isNotEmpty() },
                ).joinToString("  ·  "),
                color = mutedText(), fontSize = 12.sp,
            )
        }
        Spacer(Modifier.weight(1f))
        Chip("Like") {}
        Chip("Share") { Repository.openInBrowser(video.url) }
        Chip(if (state.controller.theater) "THEATER ON" else "THEATER") {
            state.controller.theater = !state.controller.theater
        }
        Chip("BACK") { state.closeWatch() }
    }
}

@Composable
private fun Chip(label: String, onClick: () -> Unit) {
    Text(
        label,
        color = mutedText(),
        fontSize = 11.5.sp,
        letterSpacing = 1.sp,
        modifier = Modifier.padding(start = 8.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(panelTone())
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
    )
}

@Composable
private fun TabBar(state: AppState) {
    Row(horizontalArrangement = Arrangement.spacedBy(18.dp)) {
        watchTabs.forEachIndexed { index, label ->
            val selected = state.watchTab == index
            // A fillMaxWidth indicator makes the first tab swallow the whole row and pushes the
            // other two tabs off-screen, so the bar is a fixed-width mark under the label.
            Column(
                Modifier.clickable {
                    state.watchTab = index
                    if (index == 2) state.loadComments()
                },
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text(label, fontSize = 13.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (selected) androidx.compose.material3.LocalContentColor.current else mutedText())
                Spacer(Modifier.height(6.dp))
                Box(Modifier.height(2.dp).width(if (selected) 26.dp else 0.dp)
                    .background(Terracotta))
            }
        }
    }
}

@Composable
private fun TabContent(state: AppState, video: Video) {
    Crossfade(targetState = state.watchTab, label = "tab") { index ->
    when (index) {
        1 -> Card {
            Text(
                state.controller.watch?.description?.ifEmpty { "No description." } ?: "Loading description…",
                fontSize = 13.sp,
                color = mutedText(),
            )
        }
        2 -> Card {
            when {
                state.commentsBusy -> CircularProgressIndicator(color = Terracotta, strokeWidth = 2.dp)
                state.comments.isEmpty() -> Text("No comments loaded.", color = mutedText(), fontSize = 13.sp)
                else -> Column {
                    Text("${state.comments.size} comments", fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    state.comments.take(30).forEach { comment ->
                        Row(Modifier.fillMaxWidth().padding(vertical = 9.dp)) {
                            Box(
                                Modifier.size(30.dp).clip(CircleShape).background(panelTone()),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(comment.author.take(1), fontSize = 12.sp)
                            }
                            Column(Modifier.padding(start = 11.dp)) {
                                Text(
                                    "${comment.author}  ${comment.time}",
                                    color = mutedText(), fontSize = 11.5.sp, maxLines = 1,
                                )
                                Text(comment.text, fontSize = 13.sp, maxLines = 6, overflow = TextOverflow.Ellipsis)
                                if (comment.likes > 0 || comment.replies > 0) {
                                    Text(
                                        "${comment.likes} likes" + if (comment.replies > 0) "  ·  ${comment.replies} replies" else "",
                                        color = mutedText(), fontSize = 11.sp,
                                    )
                                }
                            }
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(LocalCardBorder.current))
                    }
                }
            }
        }
        else -> Card {
            val related = state.upNext(video)
            if (related.isEmpty()) {
                Text("No suggestions available.", color = mutedText(), fontSize = 13.sp)
            } else {
                Column { related.forEach { item -> VideoRow(item) { state.open(item) } } }
            }
        }
    }
    }
}
