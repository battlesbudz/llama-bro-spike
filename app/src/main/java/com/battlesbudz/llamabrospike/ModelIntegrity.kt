package com.battlesbudz.llamabrospike

import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest

/** JVM-only integrity decisions and streaming hashing shared by download/install diagnostics. */
object ModelIntegrity {
    data class Result(val bytes: Long, val sha256: String, val sizeMatches: Boolean, val hashMatches: Boolean) {
        val verified get() = sizeMatches && hashMatches
    }

    fun cacheMatches(expectedBytes: Long, expectedHash: String, size: Long, mtime: Long,
                     cachedSize: Long, cachedMtime: Long, cachedHash: String?): Boolean =
        size == expectedBytes && cachedSize == size && cachedMtime == mtime && cachedHash == expectedHash

    fun shouldRedownload(result: Result): Boolean = !result.verified

    fun sha256(file: File, onProgress: (Long, Long) -> Unit = { _, _ -> }): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var total = 0L
        val expected = file.length()
        FileInputStream(file).use { input ->
            val buffer = ByteArray(1024 * 1024)
            var last = 0L
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n)
                total += n
                if (total - last >= 16L * 1024 * 1024 || total == expected) {
                    last = total
                    onProgress(total, expected)
                }
            }
        }
        return total to digest.digest().joinToString("") { "%02x".format(it) }
    }

    fun verify(file: File, expectedBytes: Long, expectedHash: String,
               onProgress: (Long, Long) -> Unit = { _, _ -> }): Result {
        val (bytes, hash) = sha256(file, onProgress)
        return Result(bytes, hash, bytes == expectedBytes, hash.equals(expectedHash, ignoreCase = true))
    }
}
