package com.plasticbuild.ripple

import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.Collections
import java.util.Locale
import java.util.WeakHashMap

/** App action admission with a production process-shared pacing budget and server backoff.
 * Opaque owner-bound events coalesce background operations; callers retain all intents.
 * This makes no claim about Google's thresholds and never starts/replays an action itself. */
internal class GoogleRequestPolicy(
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000L },
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val baseBackoffMillis: Long = 1_000L,
    private val maximumBackoffMillis: Long = 60_000L,
    private val minimumRequestIntervalMillis: Long = 0L,
) {
    init { require(baseBackoffMillis > 0 && maximumBackoffMillis >= baseBackoffMillis && minimumRequestIntervalMillis >= 0) }
    private val failures = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val preparations = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private var consecutiveFailures = 0
    private var notBefore: Long? = null
    private var nextRequest: Long? = null

    private fun until(deadline: Long?): Long {
        deadline ?: return 0L
        val now = monotonicMillis()
        if (deadline <= now) return 0L
        return if (now < 0 && deadline > Long.MAX_VALUE + now) Long.MAX_VALUE else deadline - now
    }
    @Synchronized fun serverRemainingMillis(): Long = until(notBefore)
    @Synchronized fun normalRemainingMillis(): Long = until(nextRequest)
    @Synchronized fun remainingMillis(): Long = maxOf(until(notBefore), until(nextRequest))
    @Synchronized fun mayStart(): Boolean = remainingMillis() == 0L

    /** One app-originated action per interval; this is our resource budget, not a Google limit.
     * No timer, intent or action is retained here. A canceled owner cannot be resumed by expiry. */
    @Synchronized fun claimRequest(): Boolean {
        if (!mayStart()) return false
        val now = monotonicMillis()
        nextRequest = if (now > Long.MAX_VALUE - minimumRequestIntervalMillis) Long.MAX_VALUE else now + minimumRequestIntervalMillis
        return true
    }

    /** Event is an app-generated opaque nonce, never a query, URL, header map or response body. */
    @Synchronized fun observeHttpFailure(event: Any, status: Int, retryAfter: String?): Boolean {
        if (status !in setOf(429, 503) || !failures.add(event)) return false
        consecutiveFailures = (consecutiveFailures + 1).coerceAtMost(64)
        var fallback = baseBackoffMillis
        repeat(consecutiveFailures - 1) {
            fallback = if (fallback >= maximumBackoffMillis / 2) maximumBackoffMillis else fallback * 2
        }
        fallback = fallback.coerceAtMost(maximumBackoffMillis)
        // The local exponential cap must never cap a longer server Retry-After.
        val delay = maxOf(fallback, retryAfterMillis(retryAfter, wallMillis()) ?: 0L)
        val now = monotonicMillis()
        val deadline = if (now > Long.MAX_VALUE - delay) Long.MAX_VALUE else now + delay
        notBefore = maxOf(notBefore ?: deadline, deadline)
        return true
    }

    /** A refused cooldown admission does not consume the future operation. */
    @Synchronized fun claimBackground(operation: Any): Boolean {
        if (operation in preparations || !claimRequest()) return false
        preparations.add(operation)
        return true
    }

    /** Success does not shorten a server wait or make an old background operation repeatable. */
    @Synchronized fun recordSuccess() { consecutiveFailures = 0 }

    companion object {
        // Production website/capture owners share this single deterministic app budget.
        // Isolated policies remain injectable for state and virtual-clock tests.
        private val sharedPolicy by lazy { GoogleRequestPolicy(minimumRequestIntervalMillis = 1_000L) }
        fun shared(): GoogleRequestPolicy = sharedPolicy
        private val months = listOf("jan", "feb", "mar", "apr", "may", "jun", "jul", "aug", "sep", "oct", "nov", "dec")
        private val shortDays = listOf("mon", "tue", "wed", "thu", "fri", "sat", "sun")
        private val longDays = listOf("monday", "tuesday", "wednesday", "thursday", "friday", "saturday", "sunday")
        private val imf = Regex("^([A-Za-z]{3}), ([0-9]{2}) ([A-Za-z]{3}) ([0-9]{4}) ([0-9]{2}):([0-9]{2}):([0-9]{2}) GMT$", RegexOption.IGNORE_CASE)
        private val rfc850 = Regex("^([A-Za-z]+), ([0-9]{2})-([A-Za-z]{3})-([0-9]{2}) ([0-9]{2}):([0-9]{2}):([0-9]{2}) GMT$", RegexOption.IGNORE_CASE)
        private val asctime = Regex("^([A-Za-z]{3}) ([A-Za-z]{3}) ( [0-9]|[0-9]{2}) ([0-9]{2}):([0-9]{2}):([0-9]{2}) ([0-9]{4})$", RegexOption.IGNORE_CASE)

        /** RFC 9110 10.2.3 and 5.6.7: delay-seconds or any of the three HTTP-date forms. */
        internal fun retryAfterMillis(raw: String?, now: Long): Long? {
            if (raw == null || raw.any { it == '\r' || it == '\n' || it == '\u007f' || it < ' ' && it != '\t' }) return null
            val value = raw.trim(' ', '\t')
            if (value.isEmpty()) return null
            if (value.all { it in '0'..'9' }) {
                val seconds = value.toLongOrNull() ?: return Long.MAX_VALUE
                return if (seconds > Long.MAX_VALUE / 1_000L) Long.MAX_VALUE else seconds * 1_000L
            }
            if (value.length > 128 || value.any { it < ' ' || it > '~' }) return null
            val target = parseHttpDate(value, now) ?: return null
            if (target <= now) return 0L
            return if (now < 0 && target > Long.MAX_VALUE + now) Long.MAX_VALUE else target - now
        }

        private fun parseHttpDate(value: String, now: Long): Long? {
            return runCatching {
            val standard = imf.matchEntire(value)
            val obsolete = rfc850.matchEntire(value)
            val ansi = asctime.matchEntire(value)
            val fields = standard?.groupValues ?: obsolete?.groupValues ?: ansi?.groupValues ?: return null
            val dayName = fields[1].lowercase(Locale.ROOT)
            val monthName = if (ansi != null) fields[2] else fields[3]
            val month = months.indexOf(monthName.lowercase(Locale.ROOT)) + 1
            if (month == 0) return null
            val day = if (ansi != null) fields[3].trim().toInt() else fields[2].toInt()
            val hour = if (ansi != null) fields[4].toInt() else fields[5].toInt()
            val minute = if (ansi != null) fields[5].toInt() else fields[6].toInt()
            val second = if (ansi != null) fields[6].toInt() else fields[7].toInt()
            if (second !in 0..60) return null
            var year = if (ansi != null) fields[7].toInt() else fields[4].toInt()
            val nowDate = Instant.ofEpochMilli(now).atOffset(ZoneOffset.UTC).toLocalDateTime()
            if (obsolete != null) {
                year = nowDate.year + Math.floorMod(year - Math.floorMod(nowDate.year, 100), 100)
                if (year > nowDate.year + 50) year -= 100
            }
            var date = LocalDateTime.of(year, month, day, hour, minute, minOf(second, 59))
            // RFC850's relative-century rule uses the full timestamp, not just the year.
            if (obsolete != null && date.isAfter(nowDate.plusYears(50))) date = date.minusYears(100)
            val expectedDay = if (obsolete != null) longDays.indexOf(dayName) else shortDays.indexOf(dayName)
            if (expectedDay < 0 || date.dayOfWeek.value != expectedDay + 1) return null
            date.toInstant(ZoneOffset.UTC).plusSeconds(if (second == 60) 1 else 0).toEpochMilli()
            }.getOrNull()
        }
    }
}
