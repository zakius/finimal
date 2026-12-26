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
                save(context, time, "finimal ${BuildConfig.VERSION_NAME} on ${thread.name}\n${error.stackTraceToString()}")
            } catch (_: Throwable) {
                // Even a failure while formatting an OutOfMemoryError must reach Android's handler.
            } finally {
                previous?.uncaughtException(thread, error)
            }
        }
    }

    private fun file(context: Context) = File(context.noBackupFilesDir, "last-crash")

    @Synchronized
    private fun save(context: Context, time: Long, details: String) {
        val file = file(context)
        // A new Java crash can arrive while the previous process's ANR trace is being read.
        if (file.exists() && file.bufferedReader().use { it.readLine()?.toLongOrNull() ?: 0 } >= time) return
        // Stream URLs carry ApiKey, SDK headers carry Token. Never write the original text to disk.
        val credentials = Regex("""(?i)(?:api[_-]?key|token|authorization)["'\s]*(?:[=:]|%3[ad]).*|[0-9a-f]{32,}""")
        val report = credentials.replace(details, "[redacted]").take(32 * 1024)
        val temp = File(file.parentFile, "last-crash.tmp")
        temp.writeText("$time\n${Date(time)}\n$report")
        temp.renameTo(file)
    }

    fun load(context: Context): String? {
        val saved = catching { file(context).readText() }.getOrNull()
        val time = saved?.substringBefore('\n')?.toLongOrNull() ?: 0
        if (Build.VERSION.SDK_INT >= 30) {
            catching {
                val manager = context.getSystemService(ActivityManager::class.java)
                val exit = manager.getHistoricalProcessExitReasons(context.packageName, 0, 0).firstOrNull {
                    it.timestamp > time && (it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE ||
                        it.reason == ApplicationExitInfo.REASON_ANR)
                }
                if (exit != null) {
                    val details = if (exit.reason == ApplicationExitInfo.REASON_ANR) {
                        val trace = catching {
                            exit.traceInputStream?.bufferedReader()?.useLines { it.take(300).joinToString("\n") }
                        }.getOrNull()
                        "App not responding (ANR)\n${exit.description.orEmpty()}\n${trace.orEmpty()}"
                    } else {
                        // Native traces are binary tombstones, not stack trace text.
                        "Native crash (signal ${exit.status})\n${exit.description.orEmpty()}"
                    }
                    save(context, exit.timestamp, details)
                    return file(context).readText().substringAfter('\n')
                }
            }
        }
        return saved?.substringAfter('\n')
    }
}
