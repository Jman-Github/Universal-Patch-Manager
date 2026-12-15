package app.universal.patch.manager.ui.viewmodel

import androidx.compose.runtime.saveable.Saver
import app.universal.patch.manager.patcher.logger.LogLevel

// Keep whole recent entries, including a maximally long live message (~12k UTF-16 units).
// The string array avoids per-Pair Java serialization in the activity's shared state Bundle.
private const val MAX_SAVED_ENTRIES = 128
private const val MAX_SAVED_MESSAGE_CHARS = 16 * 1024
private const val RESTORE_NOTICE = "Earlier log lines were omitted from saved state; only the recent log was restored."

internal val patcherLogSaver = Saver<MutableList<Pair<LogLevel, String>>, Any>(
    save = { logs ->
        var first = logs.size
        var remaining = MAX_SAVED_MESSAGE_CHARS
        while (first > 0 && logs.size - first < MAX_SAVED_ENTRIES) {
            val length = logs[first - 1].second.length
            if (length > remaining) break
            remaining -= length
            first--
        }
        // Copy only the bounded suffix. Do not trim or mark the live log seen by report/export.
        val saved = ArrayList<String>(2 * (logs.size - first + 1))
        if (first > 0) {
            saved.add(LogLevel.INFO.name)
            saved.add(RESTORE_NOTICE)
        }
        for (i in first until logs.size) {
            val (level, message) = logs[i]
            saved.add(level.name)
            saved.add(message)
        }
        saved.toTypedArray()
    },
    restore = { saved ->
        when (saved) {
            is Array<*> -> (0 until saved.lastIndex step 2).mapNotNullTo(mutableListOf()) { i ->
                val level = LogLevel.entries.find { it.name == saved[i] } ?: return@mapNotNullTo null
                val message = saved[i + 1] as? String ?: return@mapNotNullTo null
                level to message
            }
            // The previous autoSaver stored the live ArrayList of (LogLevel, String) pairs.
            is List<*> -> saved.mapNotNullTo(mutableListOf()) { row ->
                if (row !is Pair<*, *>) return@mapNotNullTo null
                val level = row.first as? LogLevel ?: return@mapNotNullTo null
                val message = row.second as? String ?: return@mapNotNullTo null
                level to message
            }
            else -> null
        }
    }
)
