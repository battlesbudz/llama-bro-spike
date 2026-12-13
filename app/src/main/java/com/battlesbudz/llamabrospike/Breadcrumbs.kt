package com.battlesbudz.llamabrospike

import android.content.Context
import java.io.File
import java.io.FileOutputStream

object Breadcrumbs {
    private val lock = Any()

    fun mark(ctx: Context, stage: String) = synchronized(lock) {
        runCatching {
            FileOutputStream(File(ctx.filesDir, "breadcrumbs.log"), true).use { out ->
                out.write("${System.currentTimeMillis()} $stage\n".toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            val current = readState(ctx)
            writeState(ctx, current?.first ?: "running", stage)
        }
    }

    fun setState(ctx: Context, state: String, stage: String) = synchronized(lock) {
        runCatching {
            FileOutputStream(File(ctx.filesDir, "breadcrumbs.log"), true).use { out ->
                out.write("${System.currentTimeMillis()} $stage\n".toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            writeState(ctx, state, stage)
        }
    }

    private fun writeState(ctx: Context, state: String, stage: String) {
        val target = File(ctx.filesDir, "run-state.txt")
        val temp = File(ctx.filesDir, "run-state.tmp")
        FileOutputStream(temp).use { out ->
            out.write("$state|$stage|${System.currentTimeMillis()}".toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!temp.renameTo(target)) {
            target.delete()
            temp.renameTo(target)
        }
    }

    fun tail(ctx: Context, n: Int = 40): List<String> = runCatching {
        File(ctx.filesDir, "breadcrumbs.log").takeIf { it.exists() }?.readLines()?.takeLast(n) ?: emptyList()
    }.getOrDefault(emptyList())

    fun readState(ctx: Context): Triple<String, String, Long>? = runCatching {
        BreadcrumbLogic.parseState(File(ctx.filesDir, "run-state.txt").takeIf { it.exists() }?.readText())
    }.getOrNull()
}

object BreadcrumbLogic {
    fun previousRunDied(state: String?): Boolean = state == "running"
    fun crashSanityText(backend: String, stage: String): String =
        "FAIL: $backend backend crashed at stage $stage (native crash contained in probe process; app and test continued, no fallback used for $backend)"
    fun formatDiedMessage(stage: String): String = "Previous run died at stage $stage."
    fun parseState(text: String?): Triple<String, String, Long>? {
        val parts = text?.trim()?.split('|') ?: return null
        if (parts.size != 3 || parts[0] !in setOf("idle", "running", "done", "crashed-reported") || parts[1].isBlank()) return null
        val time = parts[2].toLongOrNull() ?: return null
        return Triple(parts[0], parts[1], time)
    }
}
