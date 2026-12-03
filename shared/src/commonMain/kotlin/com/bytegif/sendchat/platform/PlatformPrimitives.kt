package com.bytegif.sendchat.platform

import kotlinx.datetime.Instant
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

expect fun currentTimeMillis(): Long

expect fun randomUuid(): String

expect fun secureRandomInt(bound: Int): Int

expect class ThreadSafeMap<K, V>() {
    operator fun get(key: K): V?
    operator fun set(key: K, value: V)
    fun remove(key: K): V?
    fun values(): List<V>
    fun clear()
}

fun formatFileSize(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    val digitGroups = (log10(bytes.toDouble()) / log10(1024.0)).toInt().coerceIn(0, units.size - 1)
    val value = bytes / 1024.0.pow(digitGroups.toDouble())
    val rounded = (value * 10.0).roundToInt() / 10.0
    return "$rounded ${units[digitGroups]}"
}

fun formatTimestampHm(timestampMillis: Long): String {
    val ldt = Instant.fromEpochMilliseconds(timestampMillis)
        .toLocalDateTime(TimeZone.currentSystemDefault())
    val hour24 = ldt.hour
    val amPm = if (hour24 < 12) "AM" else "PM"
    val hour12 = when {
        hour24 == 0 -> 12
        hour24 > 12 -> hour24 - 12
        else -> hour24
    }
    val minStr = ldt.minute.toString().padStart(2, '0')
    return "$hour12:$minStr $amPm"
}

fun urlEncodeUtf8(value: String): String {
    val bytes = value.encodeToByteArray()
    val sb = StringBuilder(bytes.size)
    for (b in bytes) {
        val c = b.toInt() and 0xFF
        val isUnreserved = (c in 'a'.code..'z'.code) ||
            (c in 'A'.code..'Z'.code) ||
            (c in '0'.code..'9'.code) ||
            c == '-'.code || c == '_'.code || c == '.'.code || c == '~'.code
        if (isUnreserved) {
            sb.append(c.toChar())
        } else if (c == ' '.code) {
            sb.append('+')
        } else {
            sb.append('%')
            sb.append("0123456789ABCDEF"[c ushr 4])
            sb.append("0123456789ABCDEF"[c and 0x0F])
        }
    }
    return sb.toString()
}

fun urlDecodeUtf8(value: String): String {
    val out = ByteArray(value.length)
    var outIdx = 0
    var i = 0
    while (i < value.length) {
        val ch = value[i]
        when {
            ch == '+' -> {
                out[outIdx++] = ' '.code.toByte()
                i++
            }
            ch == '%' && i + 2 < value.length -> {
                val hi = value[i + 1].digitToIntOrNull(16)
                val lo = value[i + 2].digitToIntOrNull(16)
                if (hi != null && lo != null) {
                    out[outIdx++] = ((hi shl 4) or lo).toByte()
                    i += 3
                } else {
                    out[outIdx++] = ch.code.toByte()
                    i++
                }
            }
            else -> {
                val utf8 = ch.toString().encodeToByteArray()
                if (outIdx + utf8.size <= out.size) {
                    utf8.copyInto(out, outIdx)
                    outIdx += utf8.size
                }
                i++
            }
        }
    }
    return out.decodeToString(0, outIdx)
}
