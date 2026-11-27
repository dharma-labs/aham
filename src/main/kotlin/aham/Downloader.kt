package aham

import okhttp3.OkHttpClient
import okhttp3.Request as OkRequest
import okhttp3.RequestBody.Companion.toRequestBody
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import java.util.concurrent.TimeUnit

/**
 * NewPipeExtractor 0.27 hands over its own [Request] and expects a [Response].
 */
class AhamDownloader : Downloader() {

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .build()

    override fun execute(request: Request): Response {
        val builder = OkRequest.Builder().url(request.url())
        request.headers()?.forEach { (name, values) ->
            values.forEach { builder.addHeader(name, it) }
        }
        request.localization()?.let {
            builder.addHeader("Accept-Language", it.languageCode)
        }

        val method = request.httpMethod()?.uppercase() ?: "GET"
        val okRequest = if (method == "POST") {
            builder.post((request.dataToSend() ?: ByteArray(0)).toRequestBody()).build()
        } else {
            builder.get().build()
        }

        client.newCall(okRequest).execute().use { response ->
            return Response(
                response.code,
                response.message,
                response.headers.toMultimap(),
                response.body?.string() ?: "",
                response.request.url.toString()
            )
        }
    }
}
