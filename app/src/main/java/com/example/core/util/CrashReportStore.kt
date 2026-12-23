package com.example.core.util

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lightweight local crash and error recorder that captures uncaught exceptions and non-fatal
 * failures (such as export errors) into app-private storage so users can inspect and copy logs.
 */
object CrashReportStore {

    private const val TAG = "RayCrash"
    private const val CRASH_FILE_NAME = "last_crash_report.txt"
    private const val ERROR_LOG_FILE_NAME = "last_error_log.txt"
    private const val MAX_REPORT_CHARS = 16_000

    @Volatile
    private var installed = false

    fun install(context: Context) {
        if (installed) return
        installed = true
        val appContext = context.applicationContext
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val report = buildReport(
                    source = "Uncaught Crash",
                    threadName = thread.name,
                    throwable = throwable,
                    detailMessage = null
                )
                Log.e(TAG, report)
                writeFile(crashReportFile(appContext), report)
                writeFile(errorLogFile(appContext), report)
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun recordNonFatal(
        context: Context,
        source: String,
        throwable: Throwable? = null,
        detailMessage: String? = null
    ) {
        runCatching {
            val report = buildReport(
                source = source,
                threadName = Thread.currentThread().name,
                throwable = throwable,
                detailMessage = detailMessage
            )
            Log.e(TAG, report)
            writeFile(errorLogFile(context.applicationContext), report)
        }
    }

    fun readLastReport(context: Context): String? = readFile(crashReportFile(context))

    fun readErrorLog(context: Context): String? =
        readFile(errorLogFile(context)) ?: readFile(crashReportFile(context))

    fun clear(context: Context) {
        runCatching {
            val file = crashReportFile(context)
            if (file.exists()) file.delete()
        }
    }

    fun clearErrorLog(context: Context) {
        runCatching {
            val logFile = errorLogFile(context)
            if (logFile.exists()) logFile.delete()
            val crashFile = crashReportFile(context)
            if (crashFile.exists()) crashFile.delete()
        }
    }

    /**
     * Walks the throwable cause chain to find the deepest meaningful message,
     * ignoring blank strings and Media3's bare "@UNSET" placeholder.
     */
    fun formatErrorSummary(throwable: Throwable, fallback: String): String {
        val visited = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())
        var current: Throwable? = throwable
        var deepestThrowable: Throwable = throwable
        var deepestMeaningfulMessage: String? = null

        while (current != null && visited.add(current)) {
            deepestThrowable = current
            val msg = current.message?.trim().orEmpty()
            if (msg.isNotEmpty() && !isPlaceholderMessage(msg)) {
                deepestMeaningfulMessage = msg
            }
            current = current.cause
        }

        val summary = deepestMeaningfulMessage
        if (!summary.isNullOrBlank()) {
            return if (deepestThrowable === throwable || deepestThrowable::class.java.simpleName.isBlank()) {
                summary
            } else {
                "$summary (${deepestThrowable::class.java.simpleName})"
            }
        }
        return if (fallback.isNotBlank()) {
            fallback
        } else {
            deepestThrowable::class.java.simpleName.ifBlank { "Unexpected error" }
        }
    }

    fun formatExportError(errorCodeName: String?, throwable: Throwable): String {
        val cleanCode = errorCodeName?.trim()?.takeIf {
            it.isNotEmpty() && !it.equals("ERROR_CODE_UNSPECIFIED", ignoreCase = true)
        }
        val summary = formatErrorSummary(throwable = throwable, fallback = "")
        return when {
            summary.isNotBlank() && cleanCode != null -> "$summary ($cleanCode)"
            summary.isNotBlank() -> summary
            cleanCode != null -> "Export failed ($cleanCode)"
            else -> "Export failed during rendering."
        }
    }

    private fun isPlaceholderMessage(message: String): Boolean {
        return message.equals("@UNSET", ignoreCase = true) ||
            message.equals("null", ignoreCase = true)
    }

    internal fun buildReport(
        threadName: String,
        throwable: Throwable,
        timestampMs: Long = System.currentTimeMillis()
    ): String = buildReport(
        source = "Uncaught Crash",
        threadName = threadName,
        throwable = throwable,
        detailMessage = null,
        timestampMs = timestampMs
    )

    internal fun buildReport(
        source: String,
        threadName: String,
        throwable: Throwable?,
        detailMessage: String?,
        timestampMs: Long = System.currentTimeMillis()
    ): String {
        val stack = if (throwable != null) {
            StringWriter().use { sw ->
                PrintWriter(sw).use { pw ->
                    throwable.printStackTrace(pw)
                }
                sw.toString()
            }
        } else ""
        val dateText = runCatching {
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss Z", Locale.US).format(Date(timestampMs))
        }.getOrDefault(timestampMs.toString())

        val raw = buildString {
            appendLine("Time: $dateText")
            appendLine("Source: $source")
            appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE}, SDK ${Build.VERSION.SDK_INT})")
            appendLine("Thread: $threadName")
            if (!detailMessage.isNullOrBlank()) {
                appendLine("Detail: $detailMessage")
            }
            if (throwable != null) {
                appendLine("Error: ${throwable::class.java.name}: ${throwable.message.orEmpty()}")
                appendLine()
                append(stack)
            }
        }
        return if (raw.length > MAX_REPORT_CHARS) raw.take(MAX_REPORT_CHARS) + "\n... [truncated]" else raw
    }

    private fun readFile(file: File): String? = runCatching {
        if (!file.exists() || file.length() <= 0L) return@runCatching null
        file.readText(Charsets.UTF_8).takeIf { it.isNotBlank() }
    }.getOrNull()

    private fun writeFile(file: File, content: String) {
        file.parentFile?.mkdirs()
        file.writeText(content, Charsets.UTF_8)
    }

    private fun crashReportFile(context: Context): File = File(context.filesDir, CRASH_FILE_NAME)

    private fun errorLogFile(context: Context): File = File(context.filesDir, ERROR_LOG_FILE_NAME)
}
