package com.hippo.ehviewer.client

import com.hippo.ehviewer.client.exception.EhException
import com.hippo.ehviewer.util.ensureSuccess
import io.ktor.client.HttpClient
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.request
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.takeFrom
import io.ktor.utils.io.readAvailable
import io.ktor.utils.io.readBuffer
import java.net.URI
import java.nio.ByteBuffer
import kotlinx.coroutines.CancellationException
import kotlinx.io.readByteArray

internal data class ResolvedArchiveDownload(
    val url: String,
    val referer: String,
    val proxied: Boolean,
)

internal suspend fun HttpClient.resolveArchiveDownload(
    initialUrl: String,
    initialReferer: String,
    parseDownloadLink: (ByteBuffer) -> String?,
    redown: (suspend (String) -> String)? = null,
): ResolvedArchiveDownload {
    var url = initialUrl
    var referer = initialReferer
    var usedRedown = false
    val visited = hashSetOf<String>()
    var steps = 0
    while (steps < 5) {
        check(visited.add(url)) { "Archive download page redirects to itself" }
        val (next, isArchive) = try {
            prepareGet(url) {
                header(HttpHeaders.Referrer, referer)
                header(HttpHeaders.AcceptEncoding, "identity")
            }.executeSafely { response ->
                response.status.ensureSuccess()
                val body = response.bodyAsChannel()
                val prefix = body.readBuffer(4L).readByteArray()
                if (prefix.contentEquals(byteArrayOf(0x50, 0x4b, 0x03, 0x04)) || prefix.contentEquals(byteArrayOf(0x50, 0x4b, 0x05, 0x06))) {
                    return@executeSafely response.request.url.toString() to true
                }
                val buffer = ByteBuffer.allocateDirect(512 * 1024).put(prefix)
                while (buffer.hasRemaining() && !body.isClosedForRead) {
                    if (body.readAvailable(buffer) == -1) break
                }
                check(body.readBuffer(1L).readByteArray().isEmpty()) { "Archive download page is too large" }
                buffer.flip()
                val link = parseDownloadLink(buffer) ?: throw EhException("Archive download page does not contain a download link")
                referer = response.request.url.toString()
                val nextUrl = URLBuilder(response.request.url).takeFrom(link).build().also {
                    check(it.protocol == URLProtocol.HTTP || it.protocol == URLProtocol.HTTPS) { "Invalid archive download URL" }
                    check(it.user.isNullOrEmpty() && it.password.isNullOrEmpty()) { "Invalid archive download URL" }
                }
                URI(nextUrl.toString()).normalize().toString() to false
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            if (usedRedown || redown == null) throw e
            val fallback = try {
                redown(url)
            } catch (re: CancellationException) {
                throw re
            } catch (_: Throwable) {
                throw e
            }
            val parsed = Url(fallback)
            check(parsed.protocol == URLProtocol.HTTP || parsed.protocol == URLProtocol.HTTPS) { "Invalid redown archive URL" }
            check(parsed.host.isNotBlank() && parsed.user.isNullOrEmpty() && parsed.password.isNullOrEmpty()) { "Invalid redown archive URL" }
            usedRedown = true
            url = fallback
            continue
        }
        if (isArchive) return ResolvedArchiveDownload(next, referer, usedRedown)
        url = next
        steps++
    }
    throw EhException("Too many archive download pages")
}
