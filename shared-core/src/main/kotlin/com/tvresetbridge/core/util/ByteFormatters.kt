package com.tvresetbridge.core.util

import java.util.Locale

object ByteFormatters {
    fun formatBytes(bytes: Long): String {
        if (bytes < 0L) return "N/A"
        if (bytes < 1024L) return "$bytes B"
        val kb = bytes / 1024.0
        if (kb < 1024.0) return String.format(Locale.US, "%.1f KB", kb)
        val mb = kb / 1024.0
        if (mb < 1024.0) return String.format(Locale.US, "%.1f MB", mb)
        val gb = mb / 1024.0
        return String.format(Locale.US, "%.2f GB", gb)
    }

    fun formatPairingCodeDisplay(code: String): String {
        val digits = code.filter { it.isDigit() }
        if (digits.length != 6) return code
        return "${digits.substring(0, 3)} ${digits.substring(3, 6)}"
    }

    fun formatDurationMillis(ms: Long): String {
        val totalSec = (ms.coerceAtLeast(0L)) / 1000L
        val days = totalSec / 86_400L
        val hours = (totalSec % 86_400L) / 3_600L
        val minutes = (totalSec % 3_600L) / 60L
        val seconds = totalSec % 60L
        return when {
            days > 0L -> "${days}d ${hours}h ${minutes}m"
            hours > 0L -> "${hours}h ${minutes}m ${seconds}s"
            minutes > 0L -> "${minutes}m ${seconds}s"
            else -> "${seconds}s"
        }
    }

    fun formatCountdownSeconds(remainingMs: Long): String {
        val totalSec = (remainingMs.coerceAtLeast(0L) + 999L) / 1000L
        val min = totalSec / 60L
        val sec = totalSec % 60L
        return String.format(Locale.US, "%02d:%02d", min, sec)
    }
}
