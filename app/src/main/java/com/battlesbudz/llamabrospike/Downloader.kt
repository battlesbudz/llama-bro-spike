
package com.battlesbudz.llamabrospike

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object Downloader {
    /** Downloads to dest via .part file. Fails loudly; never leaves a partial as installed. */
    suspend fun download(url: String, dest: File, token: String? = null, onProgress: (Long, Long) -> Unit) =
        withContext(Dispatchers.IO) {
            val part = File(dest.parentFile, dest.name + ".part")
            var conn = URL(url).openConnection() as HttpURLConnection
            conn.instanceFollowRedirects = false
            if (!token.isNullOrBlank()) conn.setRequestProperty("Authorization", "Bearer $token")
            conn.connectTimeout = 30_000; conn.readTimeout = 60_000
            var hops = 0
            while (conn.responseCode in 301..308 && hops < 6) {
                val loc = conn.getHeaderField("Location") ?: break
                conn.disconnect()
                conn = URL(loc).openConnection() as HttpURLConnection
                conn.instanceFollowRedirects = false
                // token only to huggingface.co, never to redirect targets
                if (!token.isNullOrBlank() && loc.contains("huggingface.co"))
                    conn.setRequestProperty("Authorization", "Bearer $token")
                conn.connectTimeout = 30_000; conn.readTimeout = 60_000
                hops++
            }
            if (conn.responseCode !in 200..299) {
                val code = conn.responseCode; conn.disconnect()
                throw IllegalStateException("HTTP $code downloading ${dest.name}" +
                    if (code == 401 || code == 403) " (gated: accept the license on Hugging Face and paste a read token)" else "")
            }
            val total = conn.contentLengthLong
            conn.inputStream.use { input ->
                part.outputStream().use { out ->
                    val buf = ByteArray(256 * 1024); var done = 0L; var last = 0L
                    while (true) {
                        val n = input.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        if (done - last > 4_000_000) { last = done; onProgress(done, total) }
                    }
                    onProgress(done, total)
                }
            }
            if (dest.exists()) dest.delete()
            check(part.renameTo(dest)) { "could not finalize ${dest.name}" }
        }
}
