package eu.kanade.tachiyomi.animeextension.en.pornhub

import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.response.Response
import org.nanohttpd.protocols.http.response.Status
import java.net.URLEncoder

/**
 * Local server that gives the MP4 files to the player.
 *
 * Pornhub's CDN answers 474 to a request without the site `Referer` and the app
 * `User-Agent`, and some players (mpv) do not receive the headers a source sets
 * on its [eu.kanade.tachiyomi.animesource.model.Video]. So the player opens
 * `http://127.0.0.1:<port>/stream?u=<mp4 url>` and this server requests the real
 * file with the headers, the cookies and the `Range` the player asks for.
 */
internal object PornhubProxy {

    @Volatile
    private var server: PornhubServer? = null

    fun streamUrl(
        client: OkHttpClient,
        siteUrl: String,
        headers: Headers,
        videoUrl: String,
    ): String {
        val running = synchronized(this) {
            server ?: runCatching {
                PornhubServer(client, siteUrl, headers).also {
                    it.start()
                    server = it
                }
            }.getOrNull()
        } ?: return videoUrl

        return "http://127.0.0.1:${running.port}/stream?u=" +
            URLEncoder.encode(videoUrl, Charsets.UTF_8.name())
    }
}

private class PornhubServer(
    private val client: OkHttpClient,
    private val siteUrl: String,
    private val headers: Headers,
) : NanoHTTPD(0) {

    val port: Int get() = super.getListeningPort()

    override fun handle(session: IHTTPSession): Response {
        if (session.uri != "/stream") return text(Status.NOT_FOUND, "Not found")

        val videoUrl = session.parameters["u"]?.firstOrNull()
            ?: return text(Status.BAD_REQUEST, "Missing u")
        val parsed = videoUrl.toHttpUrlOrNull()
        if (parsed == null ||
            !parsed.host.endsWith(".phncdn.com") ||
            !parsed.encodedPath.endsWith(".mp4", ignoreCase = true)
        ) {
            return text(Status.FORBIDDEN, "Not a Pornhub video")
        }

        val builder = Request.Builder()
            .url(parsed)
            .header("Referer", "$siteUrl/")
            .header("Accept", "*/*")
        headers["User-Agent"]?.let { builder.header("User-Agent", it) }
        rangeHeader(session)?.let { builder.header("Range", it) }

        val upstream = try {
            client.newCall(builder.build()).execute()
        } catch (e: Exception) {
            return text(Status.SERVICE_UNAVAILABLE, "Request failed: ${e.message}")
        }

        if (!upstream.isSuccessful) {
            val code = upstream.code
            upstream.close()
            return text(Status.BAD_REQUEST, "Pornhub CDN: HTTP $code")
        }

        val body = upstream.body
        val length = body.contentLength()
        val mime = upstream.header("Content-Type") ?: "video/mp4"
        val status = if (upstream.code == 206) Status.PARTIAL_CONTENT else Status.OK

        val response = if (length >= 0) {
            Response.newFixedLengthResponse(status, mime, body.byteStream(), length)
        } else {
            Response.newChunkedResponse(status, mime, body.byteStream())
        }
        upstream.header("Content-Range")?.let { response.addHeader("Content-Range", it) }
        response.addHeader("Accept-Ranges", "bytes")

        return response
    }

    private fun rangeHeader(session: IHTTPSession): String? = session.headers
        .entries
        .firstOrNull { it.key.equals("range", ignoreCase = true) }
        ?.value

    private fun text(status: Status, message: String): Response = Response.newFixedLengthResponse(status, "text/plain", message)
}
