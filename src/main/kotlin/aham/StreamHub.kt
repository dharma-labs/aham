package aham

import java.io.File
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Instant-start playback.
 *
 * YouTube only serves adaptive video-only + audio, and the in-app player needs one continuous
 * MP4. Rather than remuxing the whole clip before showing a frame, ffmpeg writes a fragmented
 * MP4 that this server streams from disk as it grows. Playback begins within about a second;
 * a seek restarts ffmpeg at the new offset instead of trusting the player's own seek.
 */
class StreamHub {

    private val server = ServerSocket(0)
    val port: Int = server.localPort

    private val dir = File(System.getenv("APPDATA") ?: System.getProperty("user.home"), "AHAM\\live")
    private val sessions = ConcurrentHashMap<Int, Session>()
    private var nextId = 0

    @Volatile
    private var stopped = false

    @Volatile
    var lastError: String? = null
        private set

    class Session(val id: Int, val file: File) {
        @Volatile var process: Process? = null
        @Volatile var finished = false
        @Volatile var failed = false

        /** Set when the app replaced this stream on purpose, so killing it is not an error. */
        @Volatile var dropped = false

        /**
         * JavaFX's media engine refuses a response with no length: it waits forever for a duration.
         * The byte count is predicted from bitrate x remaining seconds so the header can promise it.
         */
        @Volatile var declaredBytes = 0L
    }

    init {
        dir.mkdirs()
        // A crash or a killed app leaves the growing fragment files behind, and nothing else reads
        // this directory, so hour-old leftovers are simply scratch.
        runCatching {
            val cutoff = System.currentTimeMillis() - 3_600_000L
            dir.listFiles()?.filter { it.isFile && it.lastModified() < cutoff }?.forEach { it.delete() }
        }
        Thread {
            while (!stopped) {
                val socket = runCatching { server.accept() }.getOrElse { break }
                Thread { serve(socket) }.apply { isDaemon = true }.start()
            }
        }.apply { isDaemon = true; name = "aham-stream-accept" }.start()
    }

    /** Bytes promised in the HTTP header for the most recent session, for the harness logs. */
    @Volatile
    var lastDeclaredBytes = 0L
        private set

    /** Starts producing a stream and returns the URL the player should load. */
    fun open(
        videoUrl: String,
        audioUrl: String?,
        atSeconds: Double,
        totalSeconds: Double,
        bitsPerSecond: Long,
    ): String {
        val id: Int = synchronized(this) { ++nextId }
        val session = Session(id, File(dir, "s$id.mp4"))
        val remaining = (totalSeconds - atSeconds).coerceAtLeast(5.0)
        if (bitsPerSecond > 0 && totalSeconds > 0) {
            session.declaredBytes = (bitsPerSecond * remaining / 8.0 * 1.06).toLong()
        }
        lastDeclaredBytes = session.declaredBytes
        session.file.delete()
        // Only one stream can be live: a seek, a quality change or a failover that leaves the old
        // encoder running makes two downloads fight over the same pipe, which is what stalls playback.
        active?.let { previous -> drop(previous.id) }
        sessions[id] = session
        active = session
        spawn(session, videoUrl, audioUrl, atSeconds)
        return "http://127.0.0.1:$port/s$id.mp4"
    }

    /** The session the player is meant to be reading, if any. */
    @Volatile
    private var active: Session? = null

    /** Serves an existing file untouched — lets the harness separate transport from container. */
    fun serveFile(path: String): String {
        val id: Int = synchronized(this) { ++nextId }
        sessions[id] = Session(id, File(path)).apply { finished = true }
        return "http://127.0.0.1:$port/s$id.mp4"
    }

    fun bufferedSeconds(id: Int, bitsPerSecond: Long): Double {
        val session = sessions[id] ?: return 0.0
        if (!session.file.isFile) return 0.0
        return if (bitsPerSecond > 0) session.file.length() * 8.0 / bitsPerSecond else 0.0
    }

    /** Seconds of the stream the player is currently meant to be reading. */
    fun buffered(bitsPerSecond: Long): Double {
        val session = active ?: return 0.0
        return bufferedSeconds(session.id, bitsPerSecond)
    }

    fun drop(id: Int) {
        val session = sessions.remove(id) ?: return
        session.dropped = true
        runCatching { session.process?.destroy() }
        runCatching { session.file.delete() }
    }

    fun shutdown() {
        stopped = true
        runCatching { server.close() }
        sessions.keys.toList().forEach(::drop)
    }

    /** Surfaced in the logs and the player overlay, because a silent black box is not an error. */
    private fun fail(message: String) {
        lastError = message
        println("STREAM_ERROR $message")
    }

    private fun spawn(session: Session, videoUrl: String, audioUrl: String?, at: Double) {
        val exe = Muxer.ffmpeg() ?: run {
            fail("ffmpeg is not installed. Install it (winget install Gyan.FFmpeg) or set AHAM_FFMPEG.")
            session.failed = true
            session.finished = true
            return
        }
        val seek = if (at > 1.0) listOf("-ss", "%.3f".format(at)) else emptyList()
        // YouTube's CDN sometimes just stops answering an established connection. Without a read
        // timeout ffmpeg waits forever on those silent sockets, which is the stall the viewer sees
        // as a frozen picture; the timeout turns it into an error the reconnect can resume from.
        val recover = listOf(
            "-reconnect", "1",
            "-reconnect_streamed", "1",
            "-reconnect_delay_max", "4",
            "-rw_timeout", "15000000",
        )
        val command = buildList {
            add(exe)
            add("-hide_banner"); add("-loglevel"); add("error"); add("-nostdin")
            // Probing is deliberately left at ffmpeg's default. Cutting it to 1 MB started the first
            // frame marginally sooner but produced fragments the media engine rejected outright.
            addAll(seek)
            add("-user_agent"); add(Muxer.USER_AGENT)
            addAll(recover)
            add("-i"); add(videoUrl)
            if (audioUrl != null) {
                addAll(seek)
                add("-user_agent"); add(Muxer.USER_AGENT)
                addAll(recover)
                add("-i"); add(audioUrl)
            }
            add("-map"); add("0:v:0")
            if (audioUrl != null) add("-map"); if (audioUrl != null) add("1:a:0?")
            // JavaFX's gstreamer-lite decodes video-only H.264 fine but refuses Opus, which is what
            // YouTube usually serves as the separate audio track, so only audio gets transcoded.
            add("-c"); add("copy"); add("-c:a"); add("aac"); add("-b:a"); add("160k"); add("-ac"); add("2")
            add("-max_muxing_queue_size"); add("4096")
            add("-f"); add("mp4")
            add("-movflags"); add("+frag_keyframe+empty_moov+default_base_moof+separate_moof")
            add("-y"); add(session.file.absolutePath)
        }

        Thread {
            try {
                val builder = ProcessBuilder(command).redirectErrorStream(true)
                val process = builder.start()
                session.process = process
                val tail = StringBuilder()
                process.inputStream.bufferedReader().forEachLine { line ->
                    if (line.isNotBlank()) tail.append(line).append(' ')
                    if (tail.length > 800) tail.delete(0, tail.length - 800)
                }
                val code = process.waitFor(60, TimeUnit.MINUTES)
                if (!code || process.exitValue() != 0) {
                    // Replacing a stream destroys its encoder, which exits non-zero by design.
                    if (!session.dropped) {
                        fail(tail.toString().trim().take(240).ifEmpty { "Stream failed to start." })
                        session.failed = true
                    }
                }
            } catch (e: Exception) {
                if (!session.dropped) {
                    fail(e.message ?: "Stream failed to start.")
                    session.failed = true
                }
            } finally {
                session.finished = true
                println(
                    "ENCODER id=${session.id} bytes=${session.file.length()} " +
                        "declared=${session.declaredBytes} failed=${session.failed} dropped=${session.dropped}"
                )
            }
        }.apply { isDaemon = true; name = "aham-ffmpeg-${session.id}" }.start()
    }

    private fun serve(socket: Socket) {
        runCatching {
            socket.tcpNoDelay = true
            val reader = socket.getInputStream().bufferedReader()
            val requestLine = reader.readLine() ?: return
            var path = ""
            while (true) {
                val header = reader.readLine() ?: break
                if (header.isBlank()) break
                if (path.isEmpty() && requestLine.isNotBlank()) path = requestLine.split(' ').getOrNull(1).orEmpty()
            }
            if (requestLine.isNotBlank()) path = path.ifEmpty { requestLine.split(' ').getOrNull(1).orEmpty() }

            val id = Regex("/s(\\d+)").find(path)?.groupValues?.get(1)?.toIntOrNull()
            val session = id?.let { sessions[it] }
            val out = socket.getOutputStream()
            if (session == null) {
                out.write("HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".toByteArray())
                out.flush(); socket.close(); return
            }

            if (session.declaredBytes > 0) serveDeclared(out, session) else serveChunked(out, session)
            runCatching { out.flush() }
        }.onFailure {
            // The player hanging up mid-stream is normal; nothing to report.
        }
        runCatching { socket.close() }
    }

    /** JavaFX only starts a stream when it can see a length up front. */
    private fun serveDeclared(out: OutputStream, session: Session) {
        val declared = session.declaredBytes
        out.write(
            (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: video/mp4\r\n" +
                    "Content-Length: $declared\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray()
        )
        out.flush()

        val buffer = ByteArray(256 * 1024)
        val reader = Reader(session.file)
        var sent = 0L
        try {
            while (!stopped && sent < declared) {
                val available = reader.length().coerceAtMost(declared)
                if (available > sent) {
                    val take = reader.read(sent, buffer, minOf(buffer.size.toLong(), available - sent).toInt())
                    if (take <= 0) {
                        if (session.finished) break
                        Thread.sleep(10)
                        continue
                    }
                    out.write(buffer, 0, take)
                    out.flush()
                    sent += take
                } else {
                    if (session.finished) break
                    Thread.sleep(25)
                }
            }
        } finally {
            reader.close()
        }
        // The estimate outran the encoder: keep the promised byte count true so the response ends clean.
        // But never pad over a dead encoder - silence and black frames played for minutes look exactly
        // like a freeze, whereas a closed response is an error the player can report and retry.
        val zeros = ByteArray(64 * 1024)
        val real = sent
        while (!stopped && !session.failed && sent < declared) {
            val take = minOf(zeros.size.toLong(), declared - sent).toInt()
            out.write(zeros, 0, take)
            out.flush()
            sent += take
        }
        println("SERVE id=${session.id} real=$real padded=${sent - real} declared=$declared")
    }

    private fun serveChunked(out: OutputStream, session: Session) {
        out.write(
            (
                "HTTP/1.1 200 OK\r\n" +
                    "Content-Type: video/mp4\r\n" +
                    "Accept-Ranges: bytes\r\n" +
                    "Transfer-Encoding: chunked\r\n" +
                    "Connection: close\r\n\r\n"
                ).toByteArray()
        )
        out.flush()

        var position = 0L
        val buffer = ByteArray(256 * 1024)
        val reader = Reader(session.file)
        try {
            while (!stopped) {
                val length = reader.length()
                if (length > position) {
                    val take = reader.read(position, buffer, minOf(buffer.size.toLong(), length - position).toInt())
                    if (take <= 0) {
                        if (session.finished) break
                        Thread.sleep(10)
                        continue
                    }
                    out.write("%x".format(take).toByteArray() + "\r\n".toByteArray())
                    out.write(buffer, 0, take)
                    out.write("\r\n".toByteArray())
                    out.flush()
                    position += take
                } else {
                    if (session.finished) break
                    Thread.sleep(25)
                }
            }
        } finally {
            reader.close()
        }
        out.write("0\r\n\r\n".toByteArray())
    }

    /**
     * One open handle per response. Re-opening the file for every chunk both cost a syscall per
     * 256 KB and raced the encoder: a readFully that crossed the shrinking end-of-file threw and
     * killed a stream that was playing perfectly a moment earlier.
     */
    private class Reader(private val file: File) {
        private var raf: java.io.RandomAccessFile? = null

        fun length(): Long = if (file.isFile) file.length() else 0L

        fun read(from: Long, buffer: ByteArray, size: Int): Int {
            var handle = raf
            if (handle == null) {
                if (!file.isFile) return 0
                handle = java.io.RandomAccessFile(file, "r")
                raf = handle
            }
            return runCatching {
                handle.seek(from)
                var got = 0
                while (got < size) {
                    val n = handle.read(buffer, got, size - got)
                    if (n < 0) break
                    got += n
                }
                got
            }.getOrDefault(0)
        }

        fun close() = runCatching { raf?.close() }
    }
}
