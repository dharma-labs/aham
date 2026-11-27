package aham

import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Locates the ffmpeg binary that the streaming engine shells out to. It is deliberately not
 * bundled: the full build is 222 MB, and this app only ever runs on machines that have it.
 */
object Muxer {

    const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0 Safari/537.36"

    private var cachedPath: String? = null
    private var probed = false

    @Synchronized
    fun ffmpeg(): String? {
        if (probed) return cachedPath
        probed = true
        val candidates = buildList {
            System.getenv("AHAM_FFMPEG")?.let { add(it) }
            addAll(whereOnPath("ffmpeg.exe"))
            addAll(wingetCandidates())
        }
        cachedPath = candidates.firstOrNull { File(it).canExecute() }
        return cachedPath
    }

    fun cacheDir(): File {
        val base = File(System.getenv("APPDATA") ?: System.getProperty("user.home"), "AHAM")
        return File(base, "cache").apply { mkdirs() }
    }

    private fun whereOnPath(name: String): List<String> = runCatching {
        val p = ProcessBuilder("where", name).redirectErrorStream(true).start()
        val text = p.inputStream.bufferedReader().readText()
        p.waitFor(5, TimeUnit.SECONDS)
        text.lines().map(String::trim).filter { it.isNotEmpty() }
    }.getOrDefault(emptyList())

    private fun wingetCandidates(): List<String> {
        val root = File(System.getenv("LOCALAPPDATA") ?: return emptyList(), "Microsoft\\WinGet\\Packages")
        return runCatching {
            root.listFiles()?.flatMap { pkg ->
                pkg.walkTopDown().filter { it.name == "ffmpeg.exe" && it.isFile }.toList()
            }?.map { it.absolutePath } ?: emptyList()
        }.getOrDefault(emptyList())
    }
}
