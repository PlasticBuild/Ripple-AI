package com.plasticbuild.ripple

import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.util.Locale

/** Pure, current-Send-only parser. Text from models, references and old turns is never an action source. */
internal object AssistantCalendarRequest {
    data class Draft(val title: String, val date: String, val zoneId: String, val beginMillis: Long, val endMillis: Long)
    sealed interface Decision {
        data class Ready(val draft: Draft) : Decision
        data class Clarify(val message: String) : Decision
    }
    private val polite = Regex("^(?:please|can you|could you|would you|will you)\\s+", RegexOption.IGNORE_CASE)
    private val unsafe = Regex("\\b(?:don't|do not|never|pretend|example|if|unless|when)\\b|[\\r\\n`;]", RegexOption.IGNORE_CASE)
    private val multiple = Regex("\\bthen\\b|\\band\\s+(?:add|create|schedule|book|call|dial|open|send|delete|set|start)\\b", RegexOption.IGNORE_CASE)
    private val command = Regex("^(?:add|create|schedule|book) (?:me )?(?:an? )?(?:(.{1,80}?) )?(?:appointment|event|meeting)\\b(.*)$", RegexOption.IGNORE_CASE)
    private val days = mapOf("one" to 1, "two" to 2, "three" to 3, "four" to 4, "five" to 5,
        "six" to 6, "seven" to 7, "eight" to 8, "nine" to 9, "ten" to 10, "eleven" to 11,
        "twelve" to 12, "thirteen" to 13, "fourteen" to 14, "fifteen" to 15, "sixteen" to 16,
        "seventeen" to 17, "eighteen" to 18, "nineteen" to 19, "twenty" to 20, "thirty" to 30)
    private val dayPattern = "(?:[0-9]{1,3}|(?:${days.keys.joinToString("|")})(?:[- ](?:one|two|three|four|five|six|seven|eight|nine))?)"
    private val datePattern = "(?:today|tomorrow|in $dayPattern days?|[0-9]{4}-[0-9]{2}-[0-9]{2})"
    private val timePattern = "(?:[0-9]{1,2}(?::[0-9]{2})?(?: ?(?:am|pm))?|noon|midnight)"
    private val calendar = "(?:(?:to|in|on) (?:my |the )?calendar)"
    private val details = Regex("^(?:(?:called|named|titled) (.+?) )?(?:$calendar )?(?:(?:on|for) )?" +
        "($datePattern)(?: (?:at|from) ($timePattern))?(?: for ([0-9]{1,4}) (minutes?|mins?|hours?|hrs?))?(?: $calendar)?$", RegexOption.IGNORE_CASE)

    fun parse(text: String, clock: Clock = Clock.systemDefaultZone()): Decision? {
        if (text.length !in 1..500 || text.any(Char::isISOControl) || unsafe.containsMatchIn(text) || text.trimStart().startsWith('"')) return null
        var value = text.trim().trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")
        repeat(3) { value = polite.replaceFirst(value, "") }
        value = value.replace(Regex("^(?:i (?:need|want|would like)|i'd like) (?:you )?to ", RegexOption.IGNORE_CASE), "")
        val match = command.matchEntire(value) ?: return null
        if (multiple.containsMatchIn(value)) return clarification()
        val parsed = details.matchEntire(match.groupValues[2].trim()) ?: return clarification()
        val named = parsed.groupValues[1].trim().removeSurrounding("\"").trim()
        val front = match.groupValues[1].trim().removeSurrounding("\"").trim()
        if (named.isNotEmpty() && front.isNotEmpty()) return clarification()
        val title = named.ifEmpty { front }
        val sampled = Clock.fixed(clock.instant(), clock.zone)
        val date = date(parsed.groupValues[2], sampled) ?: return clarification()
        val time = time(parsed.groupValues[3])
        val duration = parsed.groupValues[4].toLongOrNull()?.let { amount ->
            amount * if (parsed.groupValues[5].lowercase(Locale.ROOT).startsWith("h")) 60L else 1L
        }?.takeIf { it in 1..1440 }
        if (title.isBlank() || title.length > 80 || title.any { it == '"' || it.isISOControl() } || time == null || duration == null)
            return clarification(date)
        // Never choose one occurrence of a repeated local hour or normalize a nonexistent local time.
        val local = date.atTime(time)
        val offset = sampled.zone.rules.getValidOffsets(local).singleOrNull()
            ?: return Decision.Clarify("That local time is skipped or repeated by daylight saving. Send a different explicit date and time for the calendar draft.")
        val begin = local.toInstant(offset)
        if (!begin.isAfter(sampled.instant())) return Decision.Clarify("The start time is in the past. Send a future date and time for the calendar draft.")
        val end = begin.plusSeconds(duration * 60)
        return Decision.Ready(Draft(title, date.toString(), sampled.zone.id, begin.toEpochMilli(), end.toEpochMilli()))
    }

    /** Revalidation never reinterprets relative date words or changes the original time zone. */
    fun valid(draft: Draft, clock: Clock = Clock.systemDefaultZone()): Boolean = runCatching {
        draft.title.isNotBlank() && draft.title.length <= 80 && draft.title.none(Char::isISOControl) &&
            draft.zoneId == clock.zone.id && LocalDate.parse(draft.date).toString() == draft.date &&
            Instant.ofEpochMilli(draft.beginMillis).atZone(clock.zone).toLocalDate().toString() == draft.date &&
            draft.beginMillis > clock.millis() && draft.endMillis > draft.beginMillis &&
            draft.endMillis - draft.beginMillis in 60_000L..86_400_000L
    }.getOrDefault(false)

    private fun clarification(date: LocalDate? = null) = Decision.Clarify(
        "What should the appointment be called, what time${date?.let { " on $it" }.orEmpty()}, and how long should it last? " +
            "Send the full request, for example: add an appointment called Dentist in 3 days at 2 pm for 30 minutes. I'll open a Calendar draft for you to review and save.")

    private fun date(value: String, clock: Clock): LocalDate? {
        val today = LocalDate.now(clock)
        return when (val normalized = value.lowercase(Locale.ROOT)) {
            "today" -> today
            "tomorrow" -> today.plusDays(1)
            else -> if (normalized.startsWith("in ")) {
                val raw = normalized.removePrefix("in ").replace(Regex(" days?$"), "")
                val parts = raw.replace('-', ' ').split(' ')
                val amount = raw.toIntOrNull() ?: if (parts.size == 1) days[raw] else if (parts.size == 2)
                    days[parts[0]]?.takeIf { it == 20 || it == 30 }?.let { ten -> days[parts[1]]?.takeIf { it in 1..9 }?.plus(ten) } else null
                amount?.takeIf { it in 1..366 }?.let { today.plusDays(it.toLong()) }
            } else runCatching { LocalDate.parse(normalized) }.getOrNull()
        }
    }

    private fun time(value: String): LocalTime? {
        val normalized = value.lowercase(Locale.ROOT)
        if (normalized == "noon") return LocalTime.NOON
        if (normalized == "midnight") return LocalTime.MIDNIGHT
        val match = Regex("^([0-9]{1,2})(?::([0-9]{2}))? ?(am|pm)?$").matchEntire(normalized) ?: return null
        val rawHour = match.groupValues[1]
        val hour = rawHour.toInt()
        val minute = match.groupValues[2].ifEmpty { "0" }.toInt()
        val meridiem = match.groupValues[3]
        if (minute !in 0..59) return null
        val exactHour = if (meridiem.isNotEmpty()) {
            if (hour !in 1..12) return null
            hour % 12 + if (meridiem == "pm") 12 else 0
        } else {
            if (match.groupValues[2].isEmpty() || rawHour.length != 2 || hour !in 0..23) return null
            hour
        }
        return LocalTime.of(exactHour, minute)
    }
}
