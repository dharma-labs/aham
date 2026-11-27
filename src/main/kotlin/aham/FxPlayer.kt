package aham

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import javafx.animation.Animation
import javafx.animation.KeyFrame
import javafx.animation.PauseTransition
import javafx.animation.Timeline
import javafx.application.Platform
import javafx.event.ActionEvent
import javafx.event.EventHandler
import javafx.geometry.Insets
import javafx.geometry.Pos
import javafx.scene.Node
import javafx.scene.Scene
import javafx.scene.control.Button
import javafx.scene.control.CheckMenuItem
import javafx.scene.control.Label
import javafx.scene.control.Menu
import javafx.scene.control.MenuButton
import javafx.scene.control.MenuItem
import javafx.scene.control.SeparatorMenuItem
import javafx.scene.control.Slider
import javafx.scene.control.Tooltip
import javafx.scene.input.KeyCode
import javafx.scene.input.MouseButton
import javafx.scene.layout.HBox
import javafx.scene.layout.Pane
import javafx.scene.layout.Priority
import javafx.scene.layout.Region
import javafx.scene.layout.StackPane
import javafx.scene.layout.VBox
import javafx.scene.media.Media
import javafx.scene.media.MediaPlayer
import javafx.scene.media.MediaView
import javafx.scene.paint.Color
import javafx.scene.shape.Circle
import javafx.scene.shape.Rectangle
import javafx.scene.shape.SVGPath
import javafx.scene.text.Font
import javafx.scene.text.FontWeight
import javafx.scene.text.Text
import javafx.scene.text.TextAlignment
import javafx.util.Duration as FxDuration

/* ------------------------------------------------------------------ controller */

/** Owns playback decisions; the JavaFX surface only renders them. */
class PlayerController {
    var watch by mutableStateOf<Watch?>(null)
    var busy by mutableStateOf(true)
    var error by mutableStateOf<String?>(null)
    var quality by mutableStateOf<Quality?>(null)
    var subtitle by mutableStateOf<Subtitle?>(null)
    var theater by mutableStateOf(false)
    var fullscreen by mutableStateOf(false)

    var serviceId = 0
    var video: Video? = null
    var duration = 0.0
    @Volatile
    var position = 0.0
    @Volatile
    var buffering = false
    var rate = 1.0
    var volume = 1.0
    var muted = false
    var loop = false
    var autoplayNext = true
    var cues: List<Cue> = emptyList()

    var hub: StreamHub? = null
    var fx: FxPlayer? = null
    var onOpenVideo: ((Video) -> Unit)? = null

    /** The live remux only outruns playback while the download beats the rendition's bitrate. */
    @Volatile
    private var generation = 0

    /** Bumped by every stream restart so an adaptation check only ever watches the attempt it belongs to. */
    @Volatile
    private var streamToken = 0

    /** Bounds codec failovers so a stream that errors on every rendition cannot loop forever. */
    @Volatile
    private var failovers = 0

    /** Where the live remux began, so buffered bytes can be turned into a clip position. */
    @Volatile
    var streamStart = 0.0
        private set

    /** When the current video was opened, so the logs can state how long first frame took. */
    @Volatile
    private var openedAt = 0L

    fun open(video: Video) {
        this.video = video
        busy = true
        error = null
        position = 0.0
        failovers = 0
        openedAt = System.currentTimeMillis()
        watch = null
        generation++
        Thread {
            try {
                val info = Repository.watch(serviceId, video.url)
                watch = info
                duration = if (info.video.durationSeconds > 0) info.video.durationSeconds.toDouble() else 0.0
                quality = with(Repository) { info.defaultQuality() }
                busy = false
                fx?.ready()
                restart(0.0)
                prefetchNext(video.url)
            } catch (e: Exception) {
                error = e.message ?: e.javaClass.simpleName
                busy = false
            }
        }.start()
    }

    /** Drop a rendition whenever playback has been frozen for ten seconds, the way YouTube adapts down. */
    private fun armWatchdog(generation: Int, token: Int) {
        Thread {
            var seen = -1.0
            var frozen = 0
            var steps = 0
            // Opening a live remux legitimately takes seconds; only a stall after the first frame counts.
            var grace = 0
            while (alive(generation, token) && position <= 0.0 && grace < 120) {
                Thread.sleep(500)
                grace++
            }
            while (alive(generation, token) && steps < 3) {
                Thread.sleep(1000)
                if (position != seen) {
                    seen = position
                    frozen = 0
                    continue
                }
                if (++frozen < 10) continue
                if (!stepDown("stall")) break
                frozen = 0
                steps++
            }
        }.apply { isDaemon = true; name = "aham-adapt" }.start()
    }

    private fun alive(generation: Int, token: Int): Boolean =
        this.generation == generation && this.streamToken == token

    /**
     * Warms the watch data for the video autoplay is about to open. It waits for the current buffer
     * to settle first, because an extractor request during the first seconds steals bandwidth from
     * the stream the viewer is actually watching.
     */
    private fun prefetchNext(current: String) {
        val next = watch?.related?.firstOrNull { it.url.isNotEmpty() && it.url != current } ?: return
        val service = serviceId
        val generation = this.generation
        Thread {
            Thread.sleep(8000)
            if (this.generation == generation) Repository.prefetch(service, next.url)
        }.apply { isDaemon = true; name = "aham-prefetch" }.start()
    }

    private fun stepDown(why: String): Boolean {
        val current = quality ?: return false
        val lower = watch?.qualities.orEmpty().filter { it.playable && it.height < current.height }
            .maxByOrNull { it.height }
        if (lower == null) {
            println("STEPDOWN $why from=${current.label} to=none")
            return false
        }
        println("STEPDOWN $why from=${current.label} to=${lower.label}")
        quality = lower
        restart(position)
        return true
    }

    /**
     * A codec refusal is not a stall, so it must not wait for the watchdog: drop straight to the
     * next rendition the decoder can handle and only show an error once none are left. Errors from
     * a stream the controller already replaced are ignored, or a seek would look like a failure.
     */
    fun failover(reason: String, token: Int) {
        if (!isCurrent(token)) return
        println("FAILOVER $reason")
        if (failovers >= 3 || !stepDown("codec")) {
            error = reason
            return
        }
        failovers++
        error = null
    }

    /**
     * The stream is produced on demand, so a seek is a restart: ffmpeg is re-spawned at the new
     * offset instead of asking the player to seek a stream whose length it cannot know.
     */
    fun seekTo(seconds: Double) {
        val target = seconds.coerceIn(0.0, if (duration > 0) duration else seconds)
        // A nudged scrub handle must not respawn ffmpeg; only a real jump needs a new stream.
        if (kotlin.math.abs(target - position) < 1.5) {
            position = target
            return
        }
        position = target
        restart(position)
    }

    fun chooseQuality(next: Quality) {
        quality = next
        restart(position)
    }

    fun chooseSubtitle(next: Subtitle?) {
        subtitle = next
        cues = emptyList()
        if (next != null) {
            Thread {
                val parsed = Repository.cues(next)
                Platform.runLater {
                    cues = parsed
                    fx?.let { it.cueText.text = "" }
                }
            }.apply { isDaemon = true }.start()
        }
    }

    fun playNextVideo() {
        val current = video?.url
        val next = watch?.related?.firstOrNull { it.url.isNotEmpty() && it.url != current } ?: return
        onOpenVideo?.invoke(next)
    }

    fun dispose() {
        fx?.stop()
        hub?.shutdown()
        hub = null
    }

    private fun restart(atSeconds: Double) {
        val info = watch ?: return
        val chosen = quality ?: return
        val hub = this.hub ?: return
        val bits = chosen.bitsPerSecond + info.audioBits
        val url = hub.open(
            videoUrl = chosen.url,
            audioUrl = if (isProgressive(chosen)) null else info.audioUrl,
            atSeconds = atSeconds,
            totalSeconds = duration,
            bitsPerSecond = bits,
        )
        val token = synchronized(this) { ++streamToken }
        streamStart = atSeconds
        fx?.show(url, atSeconds, token)
        println(
            "PLAY ${chosen.label} at=${"%.1f".format(atSeconds)}s " +
                "t=${"%.1f".format((System.currentTimeMillis() - openedAt) / 1000.0)}s " +
                "bps=${bits / 1000}k"
        )
        armWatchdog(generation, token)
    }

    /** True while `token` still names the stream the player is meant to be watching. */
    fun isCurrent(token: Int): Boolean = alive(generation, token)

    /** How far the remux has been written, as a fraction of the clip, for the buffered track. */
    fun bufferedFraction(): Double {
        val hub = hub ?: return 0.0
        val chosen = quality ?: return 0.0
        if (duration <= 0.0) return 0.0
        val arrived = streamStart + hub.buffered(chosen.bitsPerSecond + (watch?.audioBits ?: 0L))
        return (arrived / duration).coerceIn(0.0, 1.0)
    }

    private fun isProgressive(chosen: Quality): Boolean = watch?.progressiveUrl == chosen.url
}

/* ------------------------------------------------------------------ surface */

/**
 * The player is built in JavaFX because a heavyweight media panel always paints above Compose
 * content, so YouTube-style overlay controls have to live on the video's own scene.
 */
class FxPlayer(private val controller: PlayerController) {

    private val mediaView = MediaView()
    val cueText = Text().apply {
        fill = Color.WHITE
        stroke = Color.BLACK
        strokeWidth = 0.8
        font = Font.font("Segoe UI", FontWeight.BOLD, 21.0)
        wrappingWidth = 720.0
        textAlignment = TextAlignment.CENTER
        isVisible = false
    }
    private val bottom = VBox(0.0)
    private val titleBar = HBox(10.0)
    private val scrub = Slider(0.0, 1.0, 0.0)
    private val timeLabel = Label("0:00 / 0:00")

    // The scrub bar is drawn here rather than left to the slider skin, because YouTube shows how far
    // the stream has actually arrived and the slider cannot paint a second, lighter track.
    private val bar = Pane()
    private val trackRect = Rectangle()
    private val bufferedRect = Rectangle()
    private val playedRect = Rectangle()
    private val thumb = Circle(6.5, Color.WHITE)
    private val playShape = SVGPath().apply {
        content = PATH_PLAY
        fill = Color.WHITE
    }
    private val centerBadge = StackPane(SVGPath().apply {
        content = PATH_PLAY
        fill = Color.WHITE
    })
    private val spacer = Region()
    private val notice = Label().apply {
        isWrapText = true
        maxWidth = 420.0
        isVisible = false
        style = "-fx-text-fill: rgba(255,255,255,0.92); -fx-font-size: 13px;"
        textAlignment = javafx.scene.text.TextAlignment.CENTER
    }
    private var cached: Scene? = null
    private var settings: MenuButton? = null
    private var volumeSlider: Slider? = null
    private var player: MediaPlayer? = null
    private var pulse: Timeline? = null
    private var hideTimer: PauseTransition? = null
    private var dragging = false

    private var lastClip = -1.0
    private var frozenTicks = 0
    private var shownError: String? = null

    fun scene(): Scene {
        // One scene for the life of the controller: a recomposed SwingPanel re-attaches it instead of
        // building a second one, which is what left the video area painting blank white.
        cached?.let { return it }
        mediaView.isPreserveRatio = true

        val topTitle = Label("").apply {
            text = controller.video?.title.orEmpty()
            style = "-fx-text-fill: white; -fx-font-size: 13px; -fx-font-weight: 600;"
        }
        titleBar.children.setAll(topTitle)
        titleBar.padding = Insets(10.0, 16.0, 18.0, 16.0)
        titleBar.style = GRADIENT_TOP
        titleBar.maxWidth = Region.USE_PREF_SIZE

        timeLabel.style = "-fx-text-fill: white; -fx-font-size: 11px;"
        scrub.style = SLIDER_STYLE
        scrub.opacity = 0.0
        buildScrubBar()
        val barStack = StackPane(bar, scrub)
        HBox.setHgrow(barStack, Priority.ALWAYS)
        val scrubRow = HBox(10.0, barStack, timeLabel).apply { alignment = Pos.CENTER_LEFT }

        val play = button(playShape, "Play/Pause (k)") { togglePlay() }
        val next = button(shape(PATH_NEXT), "Next video") { controller.playNextVideo() }
        val mute = button(shape(PATH_VOLUME), "Mute (m)") {
            controller.muted = !controller.muted
            applyVolume()
        }
        val volume = Slider(0.0, 1.0, controller.volume).apply {
            prefWidth = 76.0
            style = SLIDER_STYLE
            valueProperty().addListener { _, _, v ->
                controller.volume = v.toDouble()
                controller.muted = v.toDouble() <= 0.001
                applyVolume()
            }
        }
        volumeSlider = volume
        val cc = textButton("CC") { toggleCc() }
        settings = buildSettings()
        val theater = textButton("THEATER") { Platform.runLater { controller.theater = !controller.theater } }
        val expand = button(shape(PATH_FULLSCREEN), "Fullscreen (f)") { Platform.runLater { controller.fullscreen = !controller.fullscreen } }

        val left = HBox(4.0, play, next, mute, volume).apply { alignment = Pos.CENTER_LEFT }
        val right = HBox(4.0, cc, settings!!, theater, expand).apply { alignment = Pos.CENTER_RIGHT }
        HBox.setHgrow(spacer, Priority.ALWAYS)
        val buttonRow = HBox(4.0, left, spacer, right).apply { alignment = Pos.CENTER_LEFT }

        bottom.children.setAll(scrubRow, buttonRow)
        bottom.padding = Insets(30.0, 14.0, 8.0, 14.0)
        bottom.style = GRADIENT_BOTTOM
        // The scrim fills the video, so the controls themselves have to sit at its bottom edge.
        bottom.alignment = Pos.BOTTOM_CENTER

        centerBadge.apply {
            prefWidth = 66.0; prefHeight = 66.0
            style = "-fx-background-color: rgba(0,0,0,0.5); -fx-background-radius: 999;"
            isVisible = false
        }

        val layer = StackPane(mediaView, notice, centerBadge, cueText, titleBar, bottom)
        layer.style = "-fx-background-color: black;"
        StackPane.setAlignment(titleBar, Pos.TOP_CENTER)
        StackPane.setAlignment(bottom, Pos.BOTTOM_CENTER)
        StackPane.setAlignment(cueText, Pos.BOTTOM_CENTER)
        StackPane.setMargin(cueText, Insets(0.0, 0.0, 78.0, 0.0))

        val scene = Scene(layer, 960.0, 540.0, Color.BLACK)
        mediaView.fitWidthProperty().bind(layer.widthProperty())
        mediaView.fitHeightProperty().bind(layer.heightProperty())
        wire(layer, scene)
        refreshMenus()
        startPulse()
        return scene
    }

    /** Called once the watch data exists so menus and the title can be filled in. */
    fun ready() = Platform.runLater {
        (titleBar.children.firstOrNull() as? Label)?.text = controller.video?.title.orEmpty()
        refreshMenus()
    }

    fun show(url: String, atSeconds: Double, token: Int) = Platform.runLater {
        lastClip = -1.0
        frozenTicks = 0
        runCatching {
            player?.stop()
            player?.dispose()
            val media = Media(url)
            val next = MediaPlayer(media)
            player = next
            mediaView.mediaPlayer = next
            next.volume = if (controller.muted) 0.0 else controller.volume
            next.rate = controller.rate
            next.setOnError {
                val reason = media.error?.message ?: next.error?.message ?: "This rendition could not be decoded"
                Platform.runLater { controller.failover(reason, token) }
            }
            next.setOnEndOfMedia {
                // The remuxed file's timeline restarts at a seek, so its end is the remaining length.
                val real = controller.duration - controller.streamStart
                val reached = next.currentTime.toMillis() / 1000.0
                // A live stream reports "ended" whenever the encoder falls behind playback, so only
                // trust it close to the real length and resume otherwise.
                if (real <= 0 || reached >= real - 2.0) {
                    when {
                        controller.loop -> controller.seekTo(0.0)
                        controller.autoplayNext -> controller.playNextVideo()
                    }
                } else {
                    runCatching { next.play() }
                }
            }
            next.play()
            startPulse()
            showControls(3200.0)
        }.onFailure { controller.failover(it.message ?: "This rendition could not be decoded", token) }
    }

    fun stop() = Platform.runLater {
        pulse?.stop()
        runCatching { player?.stop(); player?.dispose() }
        player = null
        mediaView.mediaPlayer = null
    }

    fun refreshMenus() = Platform.runLater {
        val button = settings ?: return@runLater
        val info = controller.watch ?: return@runLater
        val qualityMenu = Menu("Quality")
        qualityMenu.items.setAll(
            info.qualities.filter { it.playable }.ifEmpty { info.qualities }.map { q ->
                MenuItem(q.label).apply { setOnAction { Platform.runLater { controller.chooseQuality(q) } } }
            }
        )
        val speedMenu = Menu("Playback speed")
        speedMenu.items.setAll(
            listOf(0.25, 0.5, 0.75, 1.0, 1.25, 1.5, 1.75, 2.0).map { rate ->
                MenuItem(if (rate == 1.0) "Normal" else "%g\u00d7".format(rate)).apply {
                    setOnAction {
                        Platform.runLater {
                            controller.rate = rate
                            player?.rate = rate
                        }
                    }
                }
            }
        )
        val ccMenu = Menu("Subtitles/CC")
        ccMenu.items.setAll(
            listOf(MenuItem("Off").apply { setOnAction { Platform.runLater { controller.chooseSubtitle(null) } } }) +
                info.subtitles.map { sub ->
                    MenuItem(sub.label + if (sub.autoGenerated) " (auto)" else "").apply {
                        setOnAction { Platform.runLater { controller.chooseSubtitle(sub) } }
                    }
                }
        )
        val loopItem = CheckMenuItem("Loop").apply {
            isSelected = controller.loop
            selectedProperty().addListener { _, _, on -> controller.loop = on }
        }
        val autoItem = CheckMenuItem("Autoplay next").apply {
            isSelected = controller.autoplayNext
            selectedProperty().addListener { _, _, on -> controller.autoplayNext = on }
        }
        val browser = MenuItem("Open in YouTube").apply {
            setOnAction { controller.video?.url?.let { Repository.openInBrowser(it) } }
        }
        button.items.setAll(qualityMenu, speedMenu, ccMenu, SeparatorMenuItem(), loopItem, autoItem, browser)
    }

    /* ---------------------------------------------------------------- internals */

    private fun startPulse() {
        pulse?.stop()
        val onTick = EventHandler<ActionEvent> {
            // Compose cannot paint over the heavyweight video, so status is reported here.
            val failure = controller.error
            val message = failure ?: when {
                controller.busy -> "Opening…"
                controller.buffering -> "Buffering…"
                else -> null
            }
            if (message != shownError) {
                shownError = message
                notice.text = if (failure != null) "$failure\n\nPress r to retry" else message
                notice.isVisible = message != null
            }
            val current = player ?: return@EventHandler
            val seconds = current.currentTime.toMillis() / 1000.0
            // A seeked remux starts its own timeline at zero, so the clip position is the stream's
            // start plus what the player has consumed. Without this the clock, the scrub handle and
            // the stall detector all read a position from the wrong half of the video.
            val clip = controller.streamStart + seconds
            controller.position = clip
            if (!dragging) {
                scrub.max = if (controller.duration > 0) controller.duration else maxOf(1.0, clip)
                scrub.value = clip.coerceIn(0.0, scrub.max)
            }
            timeLabel.text = "%s / %s".format(clock(clip), clock(controller.duration))
            paintBar()
            val active = controller.cues.firstOrNull { clip >= it.start && clip <= it.end }?.text.orEmpty()
            cueText.text = active
            cueText.isVisible = active.isNotEmpty()
            val playing = current.status == MediaPlayer.Status.PLAYING
            centerBadge.isVisible = !playing
            playShape.content = if (playing) PATH_PAUSE else PATH_PLAY
            // Two seconds without a moved frame is a stall the viewer can see, so say so instead of
            // leaving the picture frozen with no explanation.
            if (playing && clip == lastClip) frozenTicks++ else frozenTicks = 0
            lastClip = clip
            controller.buffering = playing && frozenTicks >= 8
        }
        pulse = Timeline(KeyFrame(FxDuration.millis(250.0), onTick)).apply {
            cycleCount = Animation.INDEFINITE
            play()
        }
    }

    /** Verification aid: reports where the settings control lands on screen and what it contains. */
    fun probe() = Platform.runLater {
        val button = settings ?: return@runLater
        val onScreen = button.localToScreen(button.boundsInLocal)
        val inScene = button.localToScene(button.boundsInLocal)
        val window = button.scene?.window
        val labels = button.items.joinToString(",") { it.text ?: it.javaClass.simpleName }
        val bar = bottom.localToScene(bottom.boundsInLocal)
        val surface = bottom.scene
        println(
            "GEO screen=%.0f,%.0f scene=%.0f,%.0f window=%s@%.0f,%.0f %.0fx%.0f menu=[$labels]".format(
                onScreen.minX + onScreen.width / 2, onScreen.minY + onScreen.height / 2,
                inScene.minX + inScene.width / 2, inScene.minY + inScene.height / 2,
                window?.javaClass?.simpleName, window?.x ?: 0.0, window?.y ?: 0.0,
                window?.width ?: 0.0, window?.height ?: 0.0,
            )
        )
        println(
            "GEO2 bar=%.0f,%.0f %.0fx%.0f scene=%.0fx%.0f".format(
                bar.minX, bar.minY, bar.width, bar.height,
                surface?.width ?: 0.0, surface?.height ?: 0.0,
            )
        )
    }

    /** Fires the same action a menu click would, so the wiring can be checked without pixels. */
    fun chooseFromMenu(label: String) = Platform.runLater {
        val menu = settings?.items?.filterIsInstance<Menu>()
            ?.firstOrNull { it.text.equals("Quality", ignoreCase = true) }
        val item = menu?.items?.firstOrNull { it.text == label }
        if (item == null) println("MENU $label absent from ${menu?.items?.joinToString(",") { it.text }}")
        else {
            item.fire()
            println("MENU fired $label")
        }
    }

    private fun togglePlay() {
        val current = player ?: return
        Platform.runLater {
            if (current.status == MediaPlayer.Status.PLAYING) current.pause() else current.play()
            showControls(2600.0)
        }
    }

    private fun toggleCc() {
        if (controller.subtitle != null) controller.chooseSubtitle(null)
        else controller.chooseSubtitle(controller.watch?.subtitles?.firstOrNull())
    }

    private fun applyVolume() {
        player?.volume = if (controller.muted) 0.0 else controller.volume
        volumeSlider?.value = if (controller.muted) 0.0 else controller.volume
    }

    private fun seekTo(seconds: Double) = controller.seekTo(seconds.coerceAtLeast(0.0))

    private fun wire(layer: StackPane, scene: Scene) {
        scrub.setOnMousePressed { dragging = true; showControls(60_000.0) }
        scrub.setOnMouseReleased {
            dragging = false
            seekTo(scrub.value)
            showControls(2600.0)
        }
        scrub.setOnMouseDragged { seekToPreview() }

        layer.setOnMouseMoved { showControls(2600.0) }
        layer.setOnMouseEntered { showControls(2600.0) }
        layer.setOnMouseExited { if (player?.status == MediaPlayer.Status.PLAYING) showControls(600.0) }
        layer.setOnMouseClicked { event ->
            if (event.button == MouseButton.PRIMARY) {
                if (event.clickCount == 2) Platform.runLater { controller.fullscreen = !controller.fullscreen }
                else togglePlay()
                showControls(2600.0)
            }
        }
        layer.setOnScroll { event ->
            val step = if (event.deltaY > 0) 0.05 else -0.05
            controller.volume = (controller.volume + step).coerceIn(0.0, 1.0)
            controller.muted = controller.volume <= 0.001
            applyVolume()
            showControls(2000.0)
        }

        scene.setOnKeyPressed { event ->
            when (event.code) {
                KeyCode.SPACE, KeyCode.K -> togglePlay()
                KeyCode.LEFT -> seekTo(controller.position - 5)
                KeyCode.RIGHT -> seekTo(controller.position + 5)
                KeyCode.J -> seekTo(controller.position - 10)
                KeyCode.L -> seekTo(controller.position + 10)
                KeyCode.UP -> { controller.volume = (controller.volume + 0.1).coerceIn(0.0, 1.0); applyVolume() }
                KeyCode.DOWN -> { controller.volume = (controller.volume - 0.1).coerceIn(0.0, 1.0); applyVolume() }
                KeyCode.M -> { controller.muted = !controller.muted; applyVolume() }
                KeyCode.F -> Platform.runLater { controller.fullscreen = !controller.fullscreen }
                KeyCode.T -> Platform.runLater { controller.theater = !controller.theater }
                KeyCode.C -> toggleCc()
                KeyCode.R -> controller.video?.let { controller.open(it) }
                KeyCode.N -> controller.playNextVideo()
                else -> {
                    val digit = event.character?.firstOrNull { it.isDigit() }
                    if (digit != null && controller.duration > 0) {
                        seekTo(controller.duration * (digit - '0') / 10.0)
                    }
                }
            }
            showControls(2600.0)
        }
    }

    private fun buildScrubBar() {
        listOf(trackRect, bufferedRect, playedRect).forEach {
            it.height = 4.0
            it.arcWidth = 5.0
            it.arcHeight = 5.0
            it.translateY = 5.0
        }
        trackRect.fill = Color.web("rgba(255,255,255,0.26)")
        bufferedRect.fill = Color.web("rgba(255,255,255,0.62)")
        playedRect.fill = Color.web("#A65F43")
        thumb.centerY = 7.0
        bar.children.setAll(trackRect, bufferedRect, playedRect, thumb)
        bar.prefHeight = 14.0
        bar.minHeight = Region.USE_PREF_SIZE
        bar.maxHeight = Region.USE_PREF_SIZE
        bar.widthProperty().addListener { _, _, _ -> paintBar() }
        paintBar()
    }

    private fun paintBar() {
        val width = bar.width
        if (width <= 0.0) return
        val span = if (scrub.max > 0.0) scrub.max else 1.0
        val played = (scrub.value / span).coerceIn(0.0, 1.0)
        val buffered = controller.bufferedFraction().coerceIn(played, 1.0)
        trackRect.width = width
        bufferedRect.width = width * buffered
        playedRect.width = width * played
        thumb.translateX = width * played - thumb.radius
    }

    private fun seekToPreview() {
        timeLabel.text = "%s / %s".format(clock(scrub.value), clock(controller.duration))
        paintBar()
    }

    private fun showControls(millis: Double) {
        bottom.opacity = 1.0
        titleBar.opacity = 1.0
        hideTimer?.stop()
        hideTimer = PauseTransition(FxDuration.millis(millis)).apply {
            setOnFinished {
                if (player?.status == MediaPlayer.Status.PLAYING && !dragging) {
                    bottom.opacity = 0.0
                    titleBar.opacity = 0.0
                }
            }
        }
        hideTimer?.play()
    }

    private fun clock(seconds: Double): String {
        val total = seconds.toLong().coerceAtLeast(0)
        val h = total / 3600
        val m = (total % 3600) / 60
        val s = total % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    private fun shape(path: String): SVGPath = SVGPath().apply {
        content = path
        fill = Color.WHITE
    }

    private fun button(graphic: Node, tip: String, action: () -> Unit): Button = Button("", graphic).apply {
        style = BUTTON_STYLE
        Tooltip.install(this, Tooltip(tip))
        setOnAction { action() }
    }

    private fun textButton(label: String, action: () -> Unit): Button = Button(label).apply {
        style = BUTTON_STYLE
        setOnAction { action() }
    }

    private fun buildSettings(): MenuButton = MenuButton("SETTINGS").apply {
        style = BUTTON_STYLE
        items.setAll(Menu("Quality"), Menu("Playback speed"), Menu("Subtitles/CC"))
    }

    companion object {
        const val PATH_PLAY = "M3 2.5 L14 8.5 L3 14.5 Z"
        const val PATH_PAUSE = "M4 2.5 H6.5 V14.5 H4 Z M9.5 2.5 H12 V14.5 H9.5 Z"
        const val PATH_NEXT = "M2 2.5 L9 8.5 L2 14.5 Z M10 2.5 H12 V14.5 H10 Z"
        const val PATH_VOLUME = "M2 6 H4.5 L8 2.5 V14.5 L4.5 11 H2 Z M10.5 5.5 Q13 8.5 10.5 11.5"
        const val PATH_FULLSCREEN = "M2 5.5 V2 H5.5 M10.5 2 H14 V5.5 M14 11.5 V14 H10.5 M5.5 14 H2 V11.5"
        const val GRADIENT_TOP =
            "-fx-background-color: linear-gradient(to bottom, rgba(0,0,0,0.72), rgba(0,0,0,0));"
        const val GRADIENT_BOTTOM =
            "-fx-background-color: linear-gradient(to top, rgba(0,0,0,0.85), rgba(0,0,0,0));"
        val SLIDER_STYLE = """
            -fx-pref-height: 14;
            -fx-accent: #A65F43;
            -fx-background-color: transparent;
        """.trimIndent()
        val BUTTON_STYLE = """
            -fx-background-color: transparent;
            -fx-text-fill: white;
            -fx-font-size: 11px;
            -fx-font-weight: 600;
            -fx-padding: 4 8 4 8;
            -fx-background-radius: 4;
            -fx-cursor: hand;
            -fx-alignment: center;
        """.trimIndent()
    }
}
