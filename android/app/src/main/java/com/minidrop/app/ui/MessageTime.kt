package com.minidrop.app.ui

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

private val messageTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

private val messageDateFormatter = DateTimeFormatter.ofPattern("MM/dd HH:mm", Locale.ROOT)
private val retryTimeFormatter = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)

internal fun retryHint(next: Long?, now: Long = System.currentTimeMillis(), zone: ZoneId = ZoneId.systemDefault()): String {
    if (next == null || next <= now) return "等待重试"
    val at = Instant.ofEpochMilli(next).atZone(zone)
    val sameDay = at.toLocalDate() == Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
    val time = at.format(if (sameDay) retryTimeFormatter else messageDateFormatter)
    return "预计 $time 自动重试"
}

/** Stored timestamps stay in UTC; message cards show the device's local time. */
internal fun formatMessageTime(
    createdAt: String,
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate? = null,
): String =
    try {
        val local = Instant.parse(createdAt).atZone(zone)
        when {
            today == null || local.toLocalDate() == today -> messageTimeFormatter.format(local)
            local.toLocalDate() == today.minusDays(1) -> "昨天 " + messageTimeFormatter.format(local)
            else -> messageDateFormatter.format(local)
        }
    } catch (_: DateTimeParseException) {
        "—"
    }
