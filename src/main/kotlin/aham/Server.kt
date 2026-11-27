package aham

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.ListExtractor
import org.schabi.newpipe.extractor.Page
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths

/**
 * AHAM web: an on-demand catalogue browser. Nothing is downloaded or re-hosted;
 * listings are fetched per request and playback is delegated to the browser.
 */
fun main() {
    Repository.init()
    val webRoot: Path = Paths.get("web").toAbsolutePath()
    val port = System.getenv("AHAM_PORT")?.toIntOrNull() ?: 8765

    val server = HttpServer.create(InetSocketAddress("127.0.0.1", port), 0)

    server.createContext("/api/home") { ex ->
        val next = query(ex)["next"]
        val kiosk = NewPipe.getService(serviceId()).kioskList.defaultKioskExtractor
        val page: ListExtractor.InfoItemsPage<InfoItem> = if (next.isNullOrBlank()) {
            kiosk.fetchPage()
            kiosk.initialPage
        } else {
            kiosk.getPage(Page(next))
        }
        respond(ex, 200, "application/json", pageJson(page))
    }

    server.createContext("/api/search") { ex ->
        val params = query(ex)
        val q = params["q"] ?: ""
        val next = params["next"]
        if (q.isBlank() && next.isNullOrBlank()) {
            respond(ex, 200, "application/json", """{"items":[],"next":null}""")
            return@createContext
        }
        val search = NewPipe.getService(serviceId()).getSearchExtractor(q)
        val page: ListExtractor.InfoItemsPage<InfoItem> = if (next.isNullOrBlank()) {
            search.fetchPage()
            search.initialPage
        } else {
            search.getPage(Page(next))
        }
        respond(ex, 200, "application/json", pageJson(page))
    }

    server.createContext("/api/services") { ex ->
        val body = Repository.services().joinToString(",", "[", "]") { (name, id) ->
            """{"name":"${escape(name)}","id":$id}"""
        }
        respond(ex, 200, "application/json", body)
    }

    server.createContext("/") { ex ->
        val raw = ex.requestURI.path
        val rel = if (raw == "/" || raw.isBlank()) "index.html" else raw.trimStart('/')
        val file = webRoot.resolve(rel).normalize()
        if (!file.startsWith(webRoot) || !Files.exists(file) || Files.isDirectory(file)) {
            respond(ex, 404, "text/plain", "not found")
            return@createContext
        }
        val mime = when (file.fileName.toString().substringAfterLast('.', "")) {
            "css" -> "text/css"
            "js" -> "application/javascript"
            "svg" -> "image/svg+xml"
            else -> "text/html"
        }
        ex.responseHeaders.add("Content-Type", "$mime; charset=utf-8")
        val bytes = Files.readAllBytes(file)
        ex.sendResponseHeaders(200, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    server.start()
    println("AHAM web running on http://127.0.0.1:$port  (web root: $webRoot)")
}

private fun serviceId(): Int = Repository.services().first().second

private fun pageJson(page: ListExtractor.InfoItemsPage<InfoItem>): String {
    val items = page.items.filterIsInstance<InfoItem>()
        .filterIsInstance<StreamInfoItem>()
        .joinToString(",", "[", "]") { v ->
            """{"title":"${escape(v.name ?: "")}","channel":"${escape(v.uploaderName ?: "")}","thumbnail":"${escape(v.thumbnails.firstOrNull()?.url ?: "")}","url":"${escape(v.url ?: "")}","duration":"${duration(v.duration)}"}"""
        }
    val next = page.nextPage?.url?.let { """"${escape(it)}"""" } ?: "null"
    return """{"items":$items,"next":$next}"""
}

private fun duration(seconds: Long): String {
    if (seconds <= 0) return ""
    val h = seconds / 3600
    val m = (seconds % 3600) / 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
}

private fun query(ex: HttpExchange): Map<String, String> =
    (ex.requestURI.rawQuery ?: "").split("&")
        .filter { it.contains("=") }
        .associate {
            val key = it.substringBefore("=")
            val value = URLDecoder.decode(it.substringAfter("="), "UTF-8")
            key to value
        }

private fun escape(value: String): String = value
    .replace("\\", "\\\\")
    .replace("\"", "\\\"")
    .replace("\n", " ")
    .replace("\r", " ")

private fun respond(ex: HttpExchange, code: Int, mime: String, body: String) {
    val bytes = body.toByteArray(Charsets.UTF_8)
    ex.responseHeaders.add("Content-Type", "$mime; charset=utf-8")
    ex.responseHeaders.add("Cache-Control", "no-store")
    ex.sendResponseHeaders(code, bytes.size.toLong())
    ex.responseBody.use { it.write(bytes) }
}
