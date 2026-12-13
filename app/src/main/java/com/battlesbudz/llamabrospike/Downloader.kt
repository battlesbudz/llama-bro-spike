package com.battlesbudz.llamabrospike

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

object Downloader {
    /**
     * Downloads to dest via .part file, RESUMING from the .part size with a
     * Range request when the server allows it. Fails loudly; never leaves a
     * partial file as installed. No accounts, no tokens.
     */
    suspend fun download(url: String, dest: File, token: String? = null, expectedBytes: Long? = null,
                         expectedSha256: String? = null,
                         onIntegrityProgress: (Long, Long) -> Unit = { _, _ -> },
                         onProgress: (Long, Long) -> Unit): ModelIntegrity.Result? =
        withContext(Dispatchers.IO) {
            val part = File(dest.parentFile, dest.name + ".part")
            if (expectedBytes != null && expectedSha256 != null && part.isFile && part.length() == expectedBytes) {
                val checked = ModelIntegrity.verify(part, expectedBytes, expectedSha256, onIntegrityProgress)
                if (checked.verified) {
                    if (dest.exists()) dest.delete()
                    check(part.renameTo(dest)) { "could not finalize verified ${dest.name}" }
                    return@withContext checked
                }
                part.delete()
            }
            val resumeFrom = if (part.exists()) part.length() else 0L
            var conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            if (resumeFrom > 0) conn.setRequestProperty("Range", "bytes=$resumeFrom-")
            if (!token.isNullOrBlank() && url.contains("huggingface.co"))
                conn.setRequestProperty("Authorization", "Bearer $token")
            conn.connectTimeout = 30_000; conn.readTimeout = 60_000
            var hops = 0
            while (conn.responseCode in 301..308 && hops < 6) {
                val loc = conn.getHeaderField("Location") ?: break
                conn.disconnect()
                conn = URL(loc).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                if (resumeFrom > 0) conn.setRequestProperty("Range", "bytes=$resumeFrom-")
                if (!token.isNullOrBlank() && loc.contains("huggingface.co"))
                    conn.setRequestProperty("Authorization", "Bearer $token")
                conn.connectTimeout = 30_000; conn.readTimeout = 60_000
                hops++
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("HTTP $code downloading ${dest.name}")
            }
            val rangeStart = conn.getHeaderField("Content-Range")?.substringAfter("bytes ")?.substringBefore('-')?.toLongOrNull()
            val appending = code == 206 && resumeFrom > 0 && rangeStart == resumeFrom
            if (code == 206 && !appending) {
                conn.disconnect()
                part.delete()
                throw IllegalStateException("Invalid resume range for ${dest.name}; partial file discarded, retry download")
            }
            val total = if (conn.contentLengthLong > 0)
                conn.contentLengthLong + if (appending) resumeFrom else 0 else -1L
            var done = if (appending) resumeFrom else 0L
            onProgress(done, total)
            conn.inputStream.use { input ->
                FileOutputStream(part, appending).use { out ->
                    val buf = ByteArray(256 * 1024); var last = done
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (done - last > 4_000_000) { last = done; onProgress(done, total) }
                    }
                    onProgress(done, total)
                }
            }
            conn.disconnect()
            if (expectedBytes != null && done != expectedBytes) {
                part.delete()
                throw IllegalStateException("Downloaded ${dest.name} has $done bytes; expected $expectedBytes. Partial file discarded")
            }
            val integrity = if (expectedBytes != null && expectedSha256 != null) {
                val checked = ModelIntegrity.verify(part, expectedBytes, expectedSha256, onIntegrityProgress)
                if (!checked.verified) {
                    part.delete()
                    throw IllegalStateException("Downloaded ${dest.name} integrity mismatch: expected $expectedBytes bytes / $expectedSha256; actual ${checked.bytes} bytes / ${checked.sha256}. Partial file discarded")
                }
                checked
            } else null
            if (dest.exists()) dest.delete()
            check(part.renameTo(dest)) { "could not finalize ${dest.name}" }
            integrity
        }
}
