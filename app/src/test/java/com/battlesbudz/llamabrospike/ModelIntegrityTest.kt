package com.battlesbudz.llamabrospike

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class ModelIntegrityTest {
    private fun digest(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it) }

    @Test fun exactSizeAndHashPassAndMismatchRequiresRedownload() {
        val bytes = "verified model bytes".toByteArray()
        val correct = ModelIntegrity.Result(bytes.size.toLong(), digest(bytes), true, true)
        val wrongSize = ModelIntegrity.Result(bytes.size.toLong() - 1, digest(bytes), false, true)
        val wrongHash = ModelIntegrity.Result(bytes.size.toLong(), "bad", true, false)
        assertTrue(correct.verified)
        assertFalse(ModelIntegrity.shouldRedownload(correct))
        assertTrue(ModelIntegrity.shouldRedownload(wrongSize))
        assertTrue(ModelIntegrity.shouldRedownload(wrongHash))
    }

    @Test fun streamingHashReportsActualBytesAndHash() {
        val f = File.createTempFile("model-integrity", ".bin")
        try {
            val bytes = ByteArray(100_000) { (it % 251).toByte() }
            f.writeBytes(bytes)
            val result = ModelIntegrity.verify(f, bytes.size.toLong(), digest(bytes))
            assertEquals(bytes.size.toLong(), result.bytes)
            assertEquals(digest(bytes), result.sha256)
            assertTrue(result.verified)
        } finally { f.delete() }
    }

    @Test fun verifiedCacheMustMatchSizeMtimeAndHash() {
        assertTrue(ModelIntegrity.cacheMatches(100, "abc", 100, 55, 100, 55, "abc"))
        assertFalse(ModelIntegrity.cacheMatches(100, "abc", 99, 55, 99, 55, "abc"))
        assertFalse(ModelIntegrity.cacheMatches(100, "abc", 100, 56, 100, 55, "abc"))
        assertFalse(ModelIntegrity.cacheMatches(100, "abc", 100, 55, 100, 55, "wrong"))
    }
}
