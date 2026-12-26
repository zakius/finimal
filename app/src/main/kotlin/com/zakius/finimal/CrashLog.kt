package com.zakius.finimal

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import finimal.core.catching
import java.io.File
import java.util.Date

internal object CrashLog {
    fun install(context: Context) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                val time = System.currentTimeMillis()
                val details = "finimal ${BuildConfig.VERSION_NAME} on ${thread.name}\n${error.stackTraceToString()}"
                save(context, time, details, live = true)
            } catch (_: Throwable) {
                // Even a failure while formatting an OutOfMemoryError must reach Android's handler.
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
    }

    private fun file(context: Context) = File(context.noBackupFilesDir, "last-crash")

    private var crashed = false

    @Synchronized
    private fun save(context: Context, time: Long, details: String, live: Boolean): String? {
        // The first live exception always wins, even if the clock went back, another thread crashes or we're importing an ANR.
        if (crashed) return null
        if (live) crashed = true
        // Stream URLs carry ApiKey, SDK headers carry Token. Never write the original text to disk.
        // Keep r8-map-id-<hash> so release stack traces identify their mapping file.
        val credentials = Regex(
            """(?i)(?:api[_-]?key|token|authorization|password|passwd|cookie|\bpw\b)["'\s]*(?:[=:]|%3[ad]).*""" +
                """|(?<=://)[^\s/]+@|(?<!r8-map-id-)(?<![0-9a-f])[0-9a-f]{32,}"""
        )
        val report = "${Date(time)}\n" + credentials.replace(details, "[redacted]").take(32 * 1024)
        catching {
            val file = file(context)
            val temp = File(file.parentFile, "last-crash.tmp")
            try {
                temp.writeText("$time\n$report")
                temp.renameTo(file)
            } finally {
                temp.delete()
            }
        }
        return report
    }

    fun load(context: Context): String? {
        val saved = catching { file(context).takeIf { it.exists() }?.readText() }.getOrNull()
        val previous = saved?.substringAfter('\n', "")?.ifBlank { null }
        val time = saved?.substringBefore('\n', "")?.toLongOrNull() ?: 0L
        return catching { importExit(context, time) }.getOrNull() ?: previous
    }

    private fun importExit(context: Context, since: Long): String? {
        if (Build.VERSION.SDK_INT < 30) return null
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        // Tag this process with its version so a later launch (possibly after an update) knows which version exited.
        catching { manager.setProcessStateSummary(BuildConfig.VERSION_NAME.encodeToByteArray()) }
        val exit = manager.getHistoricalProcessExitReasons(context.packageName, 0, 0).firstOrNull {
            it.timestamp > since && (it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                it.reason == ApplicationExitInfo.REASON_ANR)
        } ?: return null
        val version = exit.processStateSummary?.decodeToString()?.ifBlank { null }
            ?.let { "finimal $it" } ?: "finimal (version unknown)"
        val details = if (exit.reason == ApplicationExitInfo.REASON_ANR) {
            val trace = catching {
                exit.traceInputStream?.bufferedReader()?.useLines { lines ->
                    // Start at the main thread so ART and CriticalEventLog headers cannot push it past the cap.
                    val head = ArrayList<String>()
                    val main = ArrayList<String>()
                    for (line in lines) {
                        if (main.isEmpty() && head.size < 300) head.add(line)
                        if (main.isNotEmpty() || line.startsWith("\"main\" ")) {
                            main.add(line)
                            if (main.size == 300) break
                        }
                    }
                    (main.ifEmpty { head }).joinToString("\n")
                }
            }.getOrNull()
            "$version\nApp not responding (ANR)\n${exit.description.orEmpty()}\n${trace.orEmpty()}"
        } else {
            // Native traces are binary tombstones, not stack trace text.
            "$version\nNative crash (signal ${exit.status})\n${exit.description.orEmpty()}"
        }
        return save(context, exit.timestamp, details, live = false)
    }
}
