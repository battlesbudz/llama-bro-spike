package com.battlesbudz.llamabrospike

import android.content.Context
import com.suhel.llamabro.LogLevel
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

object NativeLog {
    private const val MAX_BYTES = 2L * 1024 * 1024
    private const val KEEP_BYTES = 1024L * 1024
    private val lock = Any()
    private val time = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    fun append(ctx: Context, level: LogLevel, message: String) = synchronized(lock) {
        runCatching {
            val file = File(ctx.filesDir, "llamabro-native.log")
            if (file.length() > MAX_BYTES) {
                val old = file.readBytes().takeLast(KEEP_BYTES.toInt()).toByteArray()
                file.writeBytes(old)
            }
            FileOutputStream(file, true).use { out ->
                out.write("${time.format(Date())} $level $message\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }
    }

    fun tail(ctx: Context, count: Int = 120): List<String> = synchronized(lock) {
        runCatching { File(ctx.filesDir, "llamabro-native.log").takeIf { it.exists() }?.readLines()?.takeLast(count) ?: emptyList() }
            .getOrDefault(emptyList())
    }
}
