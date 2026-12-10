package eu.kanade.tachiyomi.animeextension.all.rouvideo

import okhttp3.OkHttpClient
import okhttp3.Request
import org.nanohttpd.protocols.http.IHTTPSession
import org.nanohttpd.protocols.http.NanoHTTPD
import org.nanohttpd.protocols.http.response.Response
import org.nanohttpd.protocols.http.response.Status
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.URLEncoder
import java.util.zip.Inflater

/**
 * Local HTTP server that turns rou.video's PNG-wrapped HLS into a playlist a player understands.
 *
 * `/playlist?id=<id>` fetches `https://rou.video/api/hls/<id>` (that URL redirects to the CDN),
 * unwraps the PNG payload into the m3u8 text, and points every segment line at `/segment?u=<url>`.
 * `/segment?u=<url>` fetches a segment, unwraps its PNG payload into MPEG-TS, and returns it.
 */
internal object RouVideoProxy {

    @Volatile
    private var server: RouVideoServer? = null

    fun playlistUrl(client: OkHttpClient, siteUrl: String, videoId: String): String {
        val running = synchronized(this) {
            server ?: RouVideoServer(client, siteUrl).also {
                it.start()
                server = it
            }
        }
        return "http://127.0.0.1:${running.port}/playlist?id=$videoId"
    }
}

private class RouVideoServer(
    private val client: OkHttpClient,
    private val siteUrl: String,
) : NanoHTTPD(0) {

    val port: Int get() = super.getListeningPort()

    override fun handle(session: IHTTPSession): Response = when (session.uri) {
        "/playlist" -> handlePlaylist(session)
        "/segment" -> handleSegment(session)
        else -> text(Status.NOT_FOUND, "Not found")
    }

    private fun handlePlaylist(session: IHTTPSession): Response {
        val id = session.parameters["id"]?.firstOrNull()
            ?: return text(Status.BAD_REQUEST, "Missing id")

        val playlistUrl = "$siteUrl/api/hls/$id"
        val body = fetch(playlistUrl) ?: return text(Status.SERVICE_UNAVAILABLE, "Playlist request failed")
        val playlist = String(unwrapPng(body) ?: body, Charsets.UTF_8)

        if (!playlist.contains("#EXTM3U")) return text(Status.SERVICE_UNAVAILABLE, "Response is not a playlist")

        val rewritten = playlist.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trim()
            when {
                trimmed.isEmpty() -> ""
                trimmed.startsWith("#") -> trimmed
                else -> {
                    val absolute = if (trimmed.startsWith("http")) trimmed else playlistUrl + "/" + trimmed
                    "http://127.0.0.1:$port/segment?u=" + URLEncoder.encode(absolute, Charsets.UTF_8.name())
                }
            }
        }

        return Response.newFixedLengthResponse(Status.OK, "application/vnd.apple.mpegurl", rewritten)
    }

    private fun handleSegment(session: IHTTPSession): Response {
        val url = session.parameters["u"]?.firstOrNull()
            ?: return text(Status.BAD_REQUEST, "Missing u")

        val raw = fetch(url) ?: return text(Status.SERVICE_UNAVAILABLE, "Segment request failed")
        val data = unwrapPng(raw) ?: raw

        return Response.newFixedLengthResponse(Status.OK, "video/mp2t", ByteArrayInputStream(data), data.size.toLong())
    }

    private fun fetch(url: String): ByteArray? {
        val request = Request.Builder()
            .url(url)
            .header("Referer", "$siteUrl/")
            .header("Accept", "*/*")
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) return null
                response.body.bytes()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun text(status: Status, message: String): Response = Response.newFixedLengthResponse(status, "text/plain", message)

    /** Returns the payload of the PNG's `roUd` chunk, inflating it when the chunk's flag says so. */
    private fun unwrapPng(data: ByteArray): ByteArray? {
        if (data.size < PNG_MAGIC.size + 8) return null
        for (i in PNG_MAGIC.indices) {
            if (data[i] != PNG_MAGIC[i]) return null
        }

        var offset = PNG_MAGIC.size
        while (offset + 8 <= data.size) {
            val length = readInt(data, offset)
            val type = String(data, offset + 4, 4, Charsets.US_ASCII)
            val start = offset + 8

            if (length < 0 || start + length > data.size) return null
            if (type == WRAPPED_CHUNK && length > 1) {
                val flag = data[start].toInt()
                val payload = data.copyOfRange(start + 1, start + length)
                return if (flag and DEFLATE_FLAG == DEFLATE_FLAG) inflate(payload) else payload
            }

            offset = start + length + 4
        }

        return null
    }

    private fun readInt(data: ByteArray, offset: Int): Int = ((data[offset].toInt() and 0xFF) shl 24) or
        ((data[offset + 1].toInt() and 0xFF) shl 16) or
        ((data[offset + 2].toInt() and 0xFF) shl 8) or
        (data[offset + 3].toInt() and 0xFF)

    /** The site mixes zlib-wrapped and raw deflate payloads, so both are tried. */
    private fun inflate(data: ByteArray): ByteArray? = inflate(data, nowrap = false)?.takeIf(::looksLikePayload)
        ?: inflate(data, nowrap = true)?.takeIf(::looksLikePayload)

    private fun looksLikePayload(data: ByteArray): Boolean {
        if (data.isEmpty()) return false
        if (data[0] == TS_SYNC_BYTE) return true
        val head = String(data, 0, minOf(data.size, 16), Charsets.US_ASCII)
        return head.contains("#EXT") || head.contains("ftyp")
    }

    private fun inflate(data: ByteArray, nowrap: Boolean): ByteArray? = try {
        val inflater = Inflater(nowrap)
        inflater.setInput(data)

        val output = ByteArrayOutputStream(data.size * 2)
        val buffer = ByteArray(16 * 1024)

        while (!inflater.finished()) {
            val read = inflater.inflate(buffer)
            if (read > 0) {
                output.write(buffer, 0, read)
            } else if (inflater.needsInput() || inflater.needsDictionary()) {
                break
            }
        }

        inflater.end()
        output.toByteArray().takeIf { it.isNotEmpty() }
    } catch (_: Exception) {
        null
    }

    private companion object {
        private val PNG_MAGIC = byteArrayOf(
            0x89.toByte(),
            0x50,
            0x4E,
            0x47,
            0x0D,
            0x0A,
            0x1A,
            0x0A,
        )
        private const val WRAPPED_CHUNK = "roUd"
        private const val DEFLATE_FLAG = 1
        private const val TS_SYNC_BYTE = 0x47.toByte()
    }
}
