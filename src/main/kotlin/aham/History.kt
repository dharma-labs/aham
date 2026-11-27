package aham

import java.io.File

/** Watch history persisted as JSON in %APPDATA%\AHAM. */
object History {

    private val dir = File(System.getenv("APPDATA") ?: System.getProperty("user.home"), "AHAM")
    private val file = File(dir, "library.json")

    fun load(): List<Video> = runCatching {
        if (!file.isFile) return emptyList()
        file.readLines().mapNotNull { raw ->
            val record = raw.trim().removeSuffix(",").takeIf { it.startsWith("{") && it.endsWith("}") } ?: return@mapNotNull null
            fun field(name: String): String =
                Regex("\"$name\"\\s*:\\s*\"((?:\\\\.|[^\"\\\\])*)\"").find(record)?.groupValues?.get(1)
                    ?.let(::unescape) ?: ""
            val url = field("url")
            if (url.isEmpty()) return@mapNotNull null
            Video(
                title = field("title").ifEmpty { "Untitled" },
                channel = field("channel"),
                thumbnail = field("thumbnail").takeIf { it.isNotEmpty() },
                url = url,
                duration = field("duration"),
                durationSeconds = field("seconds").toLongOrNull() ?: 0L,
            )
        }
    }.getOrDefault(emptyList())

    fun save(videos: List<Video>) = runCatching {
        dir.mkdirs()
        val body = buildString {
            appendLine("[")
            videos.forEach { video ->
                append("""  {"url": "${escape(video.url)}", "title": "${escape(video.title)}",""")
                append(""" "channel": "${escape(video.channel)}", "thumbnail": "${escape(video.thumbnail ?: "")}",""")
                append(""" "duration": "${escape(video.duration)}", "seconds": ${video.durationSeconds} }""")
                appendLine(",")
            }
            appendLine("]")
        }
        file.writeText(body)
    }

    // Braces are escaped so each record stays on exactly one parseable line.
    private fun escape(value: String): String = buildString {
        value.forEach { c ->
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                '{' -> append("\\u007B")
                '}' -> append("\\u007D")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }

    private fun unescape(value: String): String {
        if (!value.contains('\\')) return value
        val out = StringBuilder()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            if (c != '\\' || i + 1 >= value.length) {
                out.append(c); i++; continue
            }
            when (val n = value[i + 1]) {
                'n' -> out.append('\n')
                'r' -> out.append('\r')
                't' -> out.append('\t')
                '"' -> out.append('"')
                '\\' -> out.append('\\')
                'u' -> {
                    val code = value.substring(i + 2, minOf(i + 6, value.length))
                    out.append(code.toIntOrNull(16)?.toChar() ?: '?')
                    i += 4
                }
                else -> out.append(n)
            }
            i++
        }
        return out.toString()
    }
}
