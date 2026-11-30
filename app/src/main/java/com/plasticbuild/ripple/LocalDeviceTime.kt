package com.plasticbuild.ripple

import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale

/** Fresh device facts only. No network, location lookup, stored clock or model inference. */
internal object LocalDeviceTime {
    const val TOOL = "Device clock"
    private val timeFormat = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    private val dayFormat = DateTimeFormatter.ofPattern("EEEE, uuuu-MM-dd", Locale.ENGLISH)
    private enum class Kind { TIME, DATE, ZONE, DATE_TIME, TOMORROW, YESTERDAY }

    internal data class Snapshot(val instant: Instant, val zone: ZoneId) {
        val local: ZonedDateTime get() = instant.atZone(zone)
        val utcOffset: String get() = "UTC" + local.offset.id.let { if (it == "Z") "+00:00" else it }
    }

    // Construct the default Clock at the call site on each dispatch: do not cache
    // a zone or instant across messages or Android clock/timezone changes.
    fun snapshot(clock: Clock = Clock.systemDefaultZone()) = Snapshot(clock.instant(), clock.zone)

    /** Native input only; the original saved/displayed question is never changed.
     * Facts live beside the newest native user turn, not in saved system instructions.
     * This also lets output guards permit a legitimate answer quoting clock facts.
     */
    fun context(clock: Clock = Clock.systemDefaultZone()): String {
        val now = snapshot(clock)
        return "Device clock reference: local=${now.local.truncatedTo(ChronoUnit.SECONDS)}; " +
            "zone=${now.zone.id}; offset=${now.utcOffset}; utc=${now.instant.truncatedTo(ChronoUnit.SECONDS)}. " +
            "Use for relevant date/time reasoning; it does not supply live news, weather or events."
    }

    fun isClockQuestion(question: String): Boolean = kind(question) != null

    /** Clock facts can distract small models. Supply them only for temporal reasoning. */
    fun relevantContext(question: String, clock: Clock = Clock.systemDefaultZone()): String =
        if (canReasonFromClock(question) || TEMPORAL_CONTEXT.containsMatchIn(question)) context(clock) else ""

    private val TEMPORAL_CONTEXT = Regex(
        "\\b(?:today|tomorrow|yesterday|tonight|midnight|noon|date|calendar|timezone|time zone|" +
            "this (?:morning|afternoon|evening|week|month|year)|next (?:week|month|year)|" +
            "last (?:week|month|year)|in [0-9]+ (?:minutes?|hours?|days?|weeks?)|" +
            "[0-9]+ (?:minutes?|hours?|days?|weeks?) (?:ago|from now))\\b",
        RegexOption.IGNORE_CASE)

    private const val QUANTITY = "(?:[0-9]{1,4}|one|two|three|four|five|six|seven|eight|nine|ten|eleven|twelve|twenty|thirty|sixty)"
    private const val UNITS = "(?:seconds?|minutes?|hours?|days?|weeks?)"
    private const val DEVICE_SUFFIX = "(?: here| on my phone| on this device)?"
    private val clockArithmetic = listOf(
        Regex("^(?:how many (?:hours|minutes|seconds|days)(?: are there| are left)?|how much time|how long) (?:until|till) (?:tomorrow|midnight)$DEVICE_SUFFIX$"),
        Regex("^(?:what|which) (?:time|date|day(?: of the week)?) (?:will it be|is it) (?:in $QUANTITY $UNITS(?: from now)?|$QUANTITY $UNITS from now)$DEVICE_SUFFIX$"),
        Regex("^what (?:will|would) (?:the )?(?:time|date|day(?: of the week)?) be in $QUANTITY $UNITS(?: from now)?$DEVICE_SUFFIX$"),
        Regex("^(?:what|which) (?:time|date|day(?: of the week)?) (?:was|is) it $QUANTITY $UNITS ago$DEVICE_SUFFIX$"),
        Regex("^how many days (?:are left|remain|are there) (?:in|until the end of) this (?:month|year)$DEVICE_SUFFIX$"),
        Regex("^how many (?:hours|minutes|seconds) (?:are left|remain) today$DEVICE_SUFFIX$")
    )

    /** Only full pure clock/calendar questions bypass the external-freshness guard.
     * These still use ordinary local reasoning; no math answer is fabricated here.
     * Extra weather/news/events, quoted tasks, places and arbitrary clauses fail closed.
     */
    fun canReasonFromClock(question: String): Boolean = isClockQuestion(question) ||
        normalized(question)?.let { value -> clockArithmetic.any { it.matches(value) } } == true

    /** Only explicit primary questions qualify, never quoted/selected/attached text. */
    fun primaryReply(record: ProviderRecord, history: List<LumoMessage>, visualSearch: Boolean,
        clock: Clock = Clock.systemDefaultZone()): String? {
        if (!record.enabled || record.kind != ProviderKind.LOCAL || visualSearch) return null
        return primaryQuestion(history, visualSearch)?.let { answer(it, clock) }
    }

    fun primaryQuestion(history: List<LumoMessage>, visualSearch: Boolean): String? {
        if (visualSearch) return null
        val latest = history.lastOrNull()?.takeIf { it.role == "user" && it.attachments.isEmpty() && !it.selectedTextReference }
            ?: return null
        return latest.displayText?.takeIf { it == latest.text && isClockQuestion(it) }
    }

    internal fun answer(question: String, clock: Clock = Clock.systemDefaultZone()): String? {
        val kind = kind(question) ?: return null
        val now = snapshot(clock)
        val zone = "${now.zone.id}, ${now.utcOffset}"
        return when (kind) {
            Kind.TIME, Kind.DATE_TIME -> "It is ${now.local.format(timeFormat)} on ${now.local.format(dayFormat)} ($zone), according to this device's clock."
            Kind.DATE -> "Today is ${now.local.format(dayFormat)} ($zone), according to this device's clock."
            Kind.ZONE -> "This device is using $zone, according to its current clock settings."
            Kind.TOMORROW -> "Tomorrow is ${now.local.toLocalDate().plusDays(1).format(dayFormat)} (${now.zone.id}), according to this device's clock."
            Kind.YESTERDAY -> "Yesterday was ${now.local.toLocalDate().minusDays(1).format(dayFormat)} (${now.zone.id}), according to this device's clock."
        }
    }

    // Deliberately bounded grammar. No catchall city/timezone inference, quoted
    // transformations, external current facts, or extra commands are intercepted.
    private fun kind(question: String): Kind? {
        var value = normalized(question) ?: return null
        val suffixes = listOf(" right now", " now", " currently", " on my phone", " on this phone",
            " on my device", " on this device", " here")
        repeat(3) {
            suffixes.firstOrNull { value.endsWith(it) }?.let { value = value.removeSuffix(it) }
        }
        return when (value) {
            "what time is it", "what is the time", "what's the time", "what is the current time",
            "what's the current time", "what is my local time", "what's my local time",
            "tell me the time", "tell me the current time", "current time", "local time", "device time", "phone time", "time",
            "saat kaç", "şu an saat kaç" -> Kind.TIME
            "what is the date", "what's the date", "what date is it", "what is the current date", "what's the current date",
            "what is today's date", "what's today's date", "what is the date today", "what's the date today",
            "what date is it today", "what day is it", "what day is it today", "what day of the week is it",
            "tell me today's date", "today's date", "current date", "bugünün tarihi ne" -> Kind.DATE
            "what is the current date and time", "what's the current date and time", "what are the date and time",
            "what is the date and time", "what's the date and time", "tell me the date and time",
            "tell me the current date and time", "current date and time", "date and time" -> Kind.DATE_TIME
            "what timezone am i in", "what time zone am i in", "what is my timezone", "what is my time zone",
            "what's my timezone", "what's my time zone", "what timezone is my phone using", "what time zone is my phone using",
            "what is the device timezone", "what is the device time zone", "what is my phone's time zone",
            "what is the current timezone", "what is the current time zone", "device timezone", "device time zone" -> Kind.ZONE
            "what is tomorrow's date", "what's tomorrow's date", "what date is tomorrow", "what day is tomorrow",
            "what day will it be tomorrow", "tomorrow's date" -> Kind.TOMORROW
            "what was yesterday's date", "what date was yesterday", "what day was yesterday", "yesterday's date" -> Kind.YESTERDAY
            else -> null
        }
    }

    private fun normalized(question: String): String? {
        if (question.length !in 1..250 || question.any(Char::isISOControl)) return null
        return question.trim().lowercase(Locale.ROOT).replace('’', '\'')
            .replace(Regex(" +"), " ").trimEnd('?', '!', '.').trim()
            .removePrefix("please ").removeSuffix(" please")
    }
}
