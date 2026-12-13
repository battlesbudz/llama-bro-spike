package com.battlesbudz.llamabrospike

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/** Pure resume decisions, unit-tested on the JVM. */
object DownloadLogic {
    enum class PartAction { FRESH, RESUME, VERIFY_COMPLETE, DISCARD_OVERSIZE }

    fun partAction(partBytes: Long, expectedBytes: Long?): PartAction = when {
        partBytes <= 0 -> PartAction.FRESH
        expectedBytes != null && partBytes > expectedBytes -> PartAction.DISCARD_OVERSIZE
        expectedBytes != null && partBytes == expectedBytes -> PartAction.VERIFY_COMPLETE
        else -> PartAction.RESUME
    }

    /** Parse "bytes <start>-<end>/<total|*>" -> (start, total?) or null. */
    fun parseContentRange(header: String?): Pair<Long, Long?>? {
        if (header.isNullOrBlank()) return null
        val body = header.substringAfter("bytes ", "").trim()
        if (body.isEmpty()) return null
        val start = body.substringBefore('-').toLongOrNull() ?: return null
        val total = body.substringAfter('/', "").toLongOrNull()
        return start to total
    }
}

object Downloader {
    /**
     * Downloads to dest via .part file, RESUMING from the .part size with a
     * Range request when the server allows it. Fails loudly; never leaves a
     * partial file as installed. No accounts, no tokens.
     *
     * v10 hardening (downloads must survive leaving the app / process death):
     * - the .part file is fsynced as it grows, so its length on disk is a
     *   trustworthy resume point after the process is killed;
     * - a truncated stream / network failure KEEPS the .part file for resume
     *   (v9 deleted it, throwing away gigabytes);
     * - the .part file is deleted only when its bytes are proven wrong:
     *   oversize, invalid resume range, or SHA-256 mismatch;
     * - HTTP 416 with a complete-size .part verifies and finalizes it;
     * - cancellation (Stop test) aborts promptly and keeps the .part file.
     */
    suspend fun download(url: String, dest: File, token: String? = null, expectedBytes: Long? = null,
                         expectedSha256: String? = null,
                         onIntegrityProgress: (Long, Long) -> Unit = { _, _ -> },
                         onProgress: (Long, Long) -> Unit): ModelIntegrity.Result? =
        withContext(Dispatchers.IO) {
            val part = File(dest.parentFile, dest.name + ".part")
            when (DownloadLogic.partAction(if (part.isFile) part.length() else 0L, expectedBytes)) {
                DownloadLogic.PartAction.DISCARD_OVERSIZE -> part.delete()
                DownloadLogic.PartAction.VERIFY_COMPLETE -> {
                    if (expectedSha256 != null) {
                        val checked = ModelIntegrity.verify(part, expectedBytes!!, expectedSha256, onIntegrityProgress)
                        if (checked.verified) {
                            if (dest.exists()) dest.delete()
                            check(part.renameTo(dest)) { "could not finalize verified ${dest.name}" }
                            return@withContext checked
                        }
                        part.delete() // proven wrong bytes; start clean
                    }
                }
                else -> Unit
            }
            val resumeFrom = if (part.exists()) part.length() else 0L
            var conn = open(url, resumeFrom, token)
            var hops = 0
            while (conn.responseCode in 301..308 && hops < 6) {
                val loc = conn.getHeaderField("Location") ?: break
                val next = URL(conn.url, loc).toString() // resolve relative redirects too
                conn.disconnect()
                conn = open(next, resumeFrom, token)
                hops++
            }
            val code = conn.responseCode
            if (code == 416) {
                // Range not satisfiable: .part is already the whole file, or garbage.
                conn.disconnect()
                if (expectedBytes != null && expectedSha256 != null && part.isFile && part.length() == expectedBytes) {
                    val checked = ModelIntegrity.verify(part, expectedBytes, expectedSha256, onIntegrityProgress)
                    if (checked.verified) {
                        if (dest.exists()) dest.delete()
                        check(part.renameTo(dest)) { "could not finalize verified ${dest.name}" }
                        return@withContext checked
                    }
                }
                part.delete()
                throw IllegalStateException("HTTP 416 resuming ${dest.name}; partial file discarded, retry download")
            }
            if (code !in 200..299) {
                conn.disconnect()
                throw IllegalStateException("HTTP $code downloading ${dest.name}")
            }
            val range = DownloadLogic.parseContentRange(conn.getHeaderField("Content-Range"))
            if (range?.second != null && expectedBytes != null && range.second != expectedBytes) {
                conn.disconnect()
                part.delete()
                throw IllegalStateException("Server file for ${dest.name} is ${range.second} bytes; expected $expectedBytes. Partial file discarded")
            }
            val appending = code == 206 && resumeFrom > 0 && range?.first == resumeFrom
            if (code == 206 && !appending) {
                conn.disconnect()
                part.delete()
                throw IllegalStateException("Invalid resume range for ${dest.name}; partial file discarded, retry download")
            }
            val total = when {
                range?.second != null -> range.second!!
                conn.contentLengthLong > 0 -> conn.contentLengthLong + if (appending) resumeFrom else 0
                expectedBytes != null -> expectedBytes
                else -> -1L
            }
            var done = if (appending) resumeFrom else 0L
            onProgress(done, total)
            try {
                conn.inputStream.use { input ->
                    FileOutputStream(part, appending).use { out ->
                        val buf = ByteArray(256 * 1024); var last = done
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf); if (n < 0) break
                            out.write(buf, 0, n); done += n
                            if (done - last > 4_000_000) {
                                last = done
                                out.flush(); out.fd.sync() // resume point survives process death
                                onProgress(done, total)
                            }
                        }
                        out.flush(); out.fd.sync()
                        onProgress(done, total)
                    }
                }
            } finally {
                conn.disconnect()
            }
            if (expectedBytes != null && done > expectedBytes) {
                part.delete()
                throw IllegalStateException("Downloaded ${dest.name} has $done bytes; expected $expectedBytes. Partial file discarded")
            }
            if (expectedBytes != null && done != expectedBytes) {
                // Truncated stream: KEEP the .part file; the next attempt
                // (or the next Run test after process death) resumes it.
                throw IllegalStateException("Download of ${dest.name} stopped at $done of $expectedBytes bytes; partial file kept for resume")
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

    private fun open(url: String, resumeFrom: Long, token: String?): HttpURLConnection {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.instanceFollowRedirects = false
        if (resumeFrom > 0) conn.setRequestProperty("Range", "bytes=$resumeFrom-")
        if (!token.isNullOrBlank() && url.contains("huggingface.co"))
            conn.setRequestProperty("Authorization", "Bearer $token")
        conn.connectTimeout = 30_000; conn.readTimeout = 60_000
        return conn
    }
}
