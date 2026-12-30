package com.plasticbuild.ripple

import android.app.Activity
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Intent
import android.net.Uri
import android.provider.AlarmClock
import android.provider.Settings
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import java.util.Locale
import java.time.Clock
import java.time.LocalDate
import java.time.LocalTime
import java.time.Instant
import java.time.ZoneId
import org.json.JSONObject
import org.json.JSONTokener
import java.text.Normalizer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Closed set of explicit phone handoffs. There is no model/tool-output execution path. */
internal sealed interface AssistantPhoneAction {
    val summary: String
    data class Alarm(val hour: Int, val minute: Int, val label: String = "") : AssistantPhoneAction {
        init { require(hour in 0..23 && minute in 0..59 && label.length <= 80 && label.none(Char::isISOControl)) }
        override val summary get() = "Alarm at ${String.format(Locale.ROOT, "%02d:%02d", hour, minute)}" + label.takeIf(String::isNotBlank)?.let { " — $it" }.orEmpty()
    }
    data class Timer(val seconds: Int, val label: String = "") : AssistantPhoneAction {
        init { require(seconds in 1..86_400 && label.length <= 80 && label.none(Char::isISOControl)) }
        override val summary get() = "Timer for $seconds seconds" + label.takeIf(String::isNotBlank)?.let { " — $it" }.orEmpty()
    }
    data object Alarms : AssistantPhoneAction { override val summary = "Show alarms" }
    data class Map(val query: String, val navigate: Boolean = false) : AssistantPhoneAction {
        init { require(query.isNotBlank() && query.length <= 240 && query.none(Char::isISOControl)) }
        override val summary get() = "Map: $query"
    }
    data class OpenApp(val name: String) : AssistantPhoneAction {
        init { require(name.isNotBlank() && name.length <= 80 && name.none(Char::isISOControl)) }
        override val summary get() = "Open $name"
    }
    data class SettingsPage(val page: AssistantSettingsPage) : AssistantPhoneAction {
        override val summary get() = "${page.title} settings"
    }
    data class Dial(val number: String) : AssistantPhoneAction {
        init { require(Regex("\\+?[0-9]{3,15}").matches(number)) }
        override val summary get() = "Dial $number"
    }
    data class Pdf(val workspace: PdfWorkspace) : AssistantPhoneAction {
        override val summary get() = "Document tools: ${workspace.title}"
    }
}

internal enum class AssistantSettingsPage(val title: String, val action: String) {
    GENERAL("Device", Settings.ACTION_SETTINGS), WIFI("Wi-Fi", Settings.ACTION_WIFI_SETTINGS),
    BLUETOOTH("Bluetooth", Settings.ACTION_BLUETOOTH_SETTINGS), SOUND("Sound", Settings.ACTION_SOUND_SETTINGS),
    DISPLAY("Display", Settings.ACTION_DISPLAY_SETTINGS), BATTERY("Battery", Intent.ACTION_POWER_USAGE_SUMMARY)
}
internal data class AssistantInstalledApp(val label: String, val component: ComponentName)

internal sealed interface AssistantPhoneActionResult {
    data class Ready(val action: AssistantPhoneAction) : AssistantPhoneActionResult
    data class Clarify(val message: String) : AssistantPhoneActionResult
}
internal data class AssistantPhoneLaunchResult(val opened: Boolean, val message: String)

internal enum class ClockClarificationSlot { TIME, DURATION }

/** Trusted original-Send binding. Only alarm actions carry a fixed intended date and zone. */
internal data class ClockRequestBinding(
    val result: AssistantPhoneActionResult,
    val alarmDate: String? = null,
    val alarmZone: String? = null
)

/**
 * Call parse only for the latest user-initiated Send or final dictation transcript.
 * Never feed this parser OCR, attachments, model replies, helper output, or prior turns.
 * Parsing is pure. Launch follows an unambiguous explicit request and keeps the target app's UI.
 */
internal object AssistantPhoneActions {
    private val polite = Regex("^(?:please|can you|could you|would you mind|would you|will you)\\s+", RegexOption.IGNORE_CASE)
    private val unsafeContext = Regex("\\b(?:don't|do not|never|pretend|example|if|unless|when)\\b|[\\r\\n`;]", RegexOption.IGNORE_CASE)
    private val alarm = Regex("^(?:(?:set|create|add|schedule|give) (?:me )?(?:an? )?alarm(?: (?:for|at))?|wake me(?: up)?(?: (?:for|at))?) (.+)$", RegexOption.IGNORE_CASE)
    private val timeFirstAlarm = Regex("^(?:set|create|add|schedule|give) (?:me )?(?:an? )?(.+?) alarm( (?:called|named|labelled|labeled) .+)?$", RegexOption.IGNORE_CASE)
    private val missingAlarmTime = Regex("^(?:(?:set|create|add|schedule|give) (?:me )?(?:an? )?alarm(?: (?:for|at))?|wake me(?: up)?)$", RegexOption.IGNORE_CASE)
    private val timer = Regex("^(?:set|start|create|begin|give) (?:me )?(?:an? )?timer (?:for )?(.+)$", RegexOption.IGNORE_CASE)
    private val durationFirstTimer = Regex("^(?:set|start|create|begin|give) (?:me )?(?:an? )?(.+?) timer( (?:called|named|labelled|labeled) .+)?$", RegexOption.IGNORE_CASE)
    private val missingTimerDuration = Regex("^(?:set|start|create|begin|give) (?:me )?(?:an? )?timer(?: for)?$", RegexOption.IGNORE_CASE)
    private val clockMultipleCommands = Regex("\\bthen\\b|\\band\\s+(?:call|dial|open|launch|set|start|create|show|wake|schedule|add|give|begin)\\b", RegexOption.IGNORE_CASE)
    private val map = Regex("^(?:(?:open|search|show) (?:the )?map(?:s)? (?:for|of)|(?:navigate|take me|give me directions|show directions) to|directions to) (.+)$", RegexOption.IGNORE_CASE)
    private val onMap = Regex("^(?:show|find) (.+) on (?:a |the )?map(?:s)?$", RegexOption.IGNORE_CASE)
    private val small = listOf("zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve", "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen")
    private val tens = listOf("twenty", "thirty", "forty", "fifty", "sixty", "seventy", "eighty", "ninety")
    private val numberPattern = "(?:[0-9]{1,6}|(?:${(small + tens).joinToString("|")})(?:[- ](?:${small.subList(1, 10).joinToString("|")}))?)"
    private val duration = Regex("($numberPattern)\\s*(hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\b", RegexOption.IGNORE_CASE)

    fun parse(text: String, clock: Clock = Clock.systemDefaultZone()): AssistantPhoneActionResult? {
        val command = normalizedCommand(text) ?: return null
        // PDF commands belong to the in-app document tool, never an external phone action.
        if (LocalPdfTool.handles(text,false)) return null
        parseClockCommand(command, clock)?.let { return it }
        val place = map.matchEntire(command)?.groupValues?.get(1) ?: onMap.matchEntire(command)?.groupValues?.get(1)
        if (place != null) {
            if (place.length > 240 || place.isBlank() || Regex("\\bthen\\b|\\band\\s+(?:set|start|create|open|show|navigate|take me)\\b", RegexOption.IGNORE_CASE).containsMatchIn(place))
                return AssistantPhoneActionResult.Clarify("Which single place should I open in Maps?")
            return AssistantPhoneActionResult.Ready(AssistantPhoneAction.Map(place, Regex("^(?:navigate|take me|give me directions|show directions|directions) to\\b", RegexOption.IGNORE_CASE).containsMatchIn(command)))
        }
        Regex("^(?:open|show|go to) (?:the )?(wi[ -]?fi|bluetooth|sound|volume|display|screen|battery)(?: settings)?$", RegexOption.IGNORE_CASE)
            .matchEntire(command)?.let { match ->
                val page = when (match.groupValues[1].lowercase(Locale.ROOT).replace("-", "").replace(" ", "")) {
                    "wifi" -> AssistantSettingsPage.WIFI
                    "bluetooth" -> AssistantSettingsPage.BLUETOOTH
                    "sound", "volume" -> AssistantSettingsPage.SOUND
                    "display", "screen" -> AssistantSettingsPage.DISPLAY
                    else -> AssistantSettingsPage.BATTERY
                }
                return AssistantPhoneActionResult.Ready(AssistantPhoneAction.SettingsPage(page))
            }
        if (Regex("^(?:open|show|go to) (?:the )?(?:phone |device |system )?settings$", RegexOption.IGNORE_CASE).matches(command))
            return AssistantPhoneActionResult.Ready(AssistantPhoneAction.SettingsPage(AssistantSettingsPage.GENERAL))
        Regex("^(?:call|dial)(?: (.+))?$", RegexOption.IGNORE_CASE).matchEntire(command)?.let { match ->
            val raw = match.groupValues[1]
            val number = raw.replace(Regex("[ ()-]"), "")
            return if (Regex("\\+?[0-9 ()-]+").matches(raw) && Regex("\\+?[0-9]{3,15}").matches(number))
                AssistantPhoneActionResult.Ready(AssistantPhoneAction.Dial(number))
            else AssistantPhoneActionResult.Clarify("Which phone number? Use digits, with an optional country code. I can open the dialer; you place the call there.")
        }
        Regex("^(?:open|launch) (?:the )?(?:app )?(.+?)(?: app)?$", RegexOption.IGNORE_CASE).matchEntire(command)?.let { match ->
            val name = match.groupValues[1].trim()
            if (Regex("\\bthen\\b|\\band\\s+(?:call|dial|open|launch|set|start|show)\\b", RegexOption.IGNORE_CASE).containsMatchIn(name))
                return AssistantPhoneActionResult.Clarify("Which single app should I open? Use its exact name on your home screen.")
            if (Regex("[\\p{L}\\p{N}][\\p{L}\\p{N} &+._()'’!-]{0,79}").matches(name))
                return AssistantPhoneActionResult.Ready(AssistantPhoneAction.OpenApp(name))
        }
        if (Regex("^(?:(?:set|create) (?:an? )?alarm|(?:set|start|create|begin|give) (?:me )?(?:an? )?timer|(?:open|show|search) maps?|navigate|take me)\\b", RegexOption.IGNORE_CASE).containsMatchIn(command))
            return AssistantPhoneActionResult.Clarify("Include the alarm time, timer duration, or map location. For example: set an alarm for 7 am; start a timer for 5 minutes; open Maps for Istanbul.")
        return null
    }

    /** Pure parsing of the original user span. No model output, saved turn or attachment may invoke an action. */
    internal fun parseClockRequest(text: String, clock: Clock = Clock.systemDefaultZone()): AssistantPhoneActionResult? =
        normalizedCommand(text)?.let { parseClockCommand(it, clock) }

    private fun naturalClockCommand(command: String): String {
        val request = Regex("^(?:i (?:would like|need|want)|i'd like|(?:can|may) i (?:have|get))\\s+", RegexOption.IGNORE_CASE)
        var result = command
        request.find(command)?.let {
            result = command.substring(it.range.last + 1).replace(Regex("^(?:(?:you )?to )", RegexOption.IGNORE_CASE), "")
            if (!Regex("^(?:set|start|create|begin|give|add|schedule|wake)\\b", RegexOption.IGNORE_CASE).containsMatchIn(result)) result = "set $result"
        }
        return result.replace(Regex("^setting\\b", RegexOption.IGNORE_CASE), "set")
            .replace(Regex("^starting\\b", RegexOption.IGNORE_CASE), "start")
            .replace(Regex("^creating\\b", RegexOption.IGNORE_CASE), "create")
    }

    private fun parseClockCommand(command: String, clock: Clock): AssistantPhoneActionResult? {
        val natural = naturalClockCommand(command)
        if (Regex("^(?:open|show|list) (?:me )?(?:my |the )?alarms$", RegexOption.IGNORE_CASE).matches(natural))
            return AssistantPhoneActionResult.Ready(AssistantPhoneAction.Alarms)
        parseAlarmCommand(natural, clock)?.let { return it }
        return parseTimerCommand(natural)
    }

    private fun parseAlarmCommand(command: String, clock: Clock): AssistantPhoneActionResult? {
        val input = alarm.matchEntire(command)?.groupValues?.get(1)
            ?: timeFirstAlarm.matchEntire(command)?.let { it.groupValues[1] + it.groupValues[2] }
            ?: if (missingAlarmTime.matches(command)) "" else return null
        val (time, label) = splitLabel(input)
        if (label.length > 80 || clockMultipleCommands.containsMatchIn(input)) return alarmClarification()
        var localTime = time.lowercase(Locale.ROOT).trim()
        // Tonight is explicitly today, not an unconstrained pm alarm which may roll to tomorrow.
        val days = Regex("\\b(today|tomorrow|tonight)\\b").findAll(localTime).toList()
        if (days.size > 1) return alarmClarification()
        val dayWord = days.singleOrNull()?.value
        val relativeDay = if (dayWord == "tonight") "today" else dayWord
        if (dayWord != null && dayWord != "tonight") localTime = localTime.replaceRange(days.single().range, "").trim()
        localTime = localTime.replace(Regex("\\s+"), " ").replace(Regex("^at\\s+"), "")
        val leading = Regex("^(?:in the )?(morning|afternoon|evening|tonight)\\s+(?:at\\s+)?(.+)$").matchEntire(localTime)
        val trailing = Regex("^(.+?)\\s+(?:in the )?(morning|afternoon|evening|tonight)$").matchEntire(localTime)
        if (leading != null && trailing != null) return alarmClarification()
        val qualifier = leading?.groupValues?.get(1) ?: trailing?.groupValues?.get(2)
        val meridiem = qualifier?.let { if (it == "morning") "am" else "pm" }
        localTime = leading?.groupValues?.get(2) ?: trailing?.groupValues?.get(1) ?: localTime
        val parsed = parseTime(localTime, meridiem) ?: return alarmClarification()
        val sampled = Clock.fixed(clock.instant(), clock.zone)
        if (nextAlarmOccurrence(sampled, parsed.first, parsed.second) == null) return datedAlarmClarification()
        if (relativeDay != null && !isRepresentableNextOccurrence(sampled, parsed.first, parsed.second, relativeDay))
            return datedAlarmClarification()
        return AssistantPhoneActionResult.Ready(AssistantPhoneAction.Alarm(parsed.first, parsed.second, label))
    }

    private fun alarmClarification() = AssistantPhoneActionResult.Clarify(
        "What exact alarm time? For example, ‘set an alarm for 7:30 am’ or ‘wake me at seven thirty in the morning’. Say am or pm for an ambiguous time. Dated or repeating alarms may need Clock.")

    private fun datedAlarmClarification() = AssistantPhoneActionResult.Clarify(
        "Clock can only receive the next occurrence of a time of day from Ripple. I can't safely request that date or daylight-saving occurrence. Set the dated alarm in Clock, or ask for the next unambiguous time.")

    private fun nextAlarmOccurrence(clock: Clock, hour: Int, minute: Int): Pair<LocalDate, Instant>? {
        val instant = clock.instant()
        val zone = clock.zone
        val today = instant.atZone(zone).toLocalDate()
        val time = LocalTime.of(hour, minute)
        fun unambiguous(date: LocalDate): Instant? {
            val local = date.atTime(time)
            return zone.rules.getValidOffsets(local).singleOrNull()?.let(local::toInstant)
        }
        // Never guess a gap or which repeated local hour Clock would choose.
        val first = unambiguous(today) ?: return null
        val nextDate = if (first.isAfter(instant)) today else today.plusDays(1)
        val nextInstant = unambiguous(nextDate) ?: return null
        return (nextDate to nextInstant).takeIf { nextInstant.isAfter(instant) }
    }

    private fun isRepresentableNextOccurrence(clock: Clock, hour: Int, minute: Int, day: String): Boolean {
        val sampled = Clock.fixed(clock.instant(), clock.zone)
        val today = sampled.instant().atZone(sampled.zone).toLocalDate()
        val desired = if (day == "tomorrow") today.plusDays(1) else today
        return nextAlarmOccurrence(sampled, hour, minute)?.first == desired
    }

    /** Capture once at explicit Send. A paused plan must not move an alarm to a later day. */
    internal fun bindClockRequest(text: String, clock: Clock = Clock.systemDefaultZone()): ClockRequestBinding? {
        val sampled = Clock.fixed(clock.instant(), clock.zone)
        val result = parseClockRequest(text, sampled) ?: return null
        val action = (result as? AssistantPhoneActionResult.Ready)?.action
        if (action !is AssistantPhoneAction.Alarm) return ClockRequestBinding(result)
        val occurrence = nextAlarmOccurrence(sampled, action.hour, action.minute)
            ?: return ClockRequestBinding(datedAlarmClarification())
        return ClockRequestBinding(result, occurrence.first.toString(), sampled.zone.id)
    }

    /** Revalidate opaque saved binding against live time; never reinterpret relative user words. */
    internal fun validateClockBinding(binding: ClockRequestBinding, clock: Clock = Clock.systemDefaultZone()): AssistantPhoneActionResult {
        val action = (binding.result as? AssistantPhoneActionResult.Ready)?.action
        if (action !is AssistantPhoneAction.Alarm) return if (binding.alarmDate == null && binding.alarmZone == null &&
            (binding.result is AssistantPhoneActionResult.Clarify || action is AssistantPhoneAction.Timer || action == AssistantPhoneAction.Alarms))
            binding.result else datedAlarmClarification()
        val date = runCatching { LocalDate.parse(binding.alarmDate) }.getOrNull() ?: return datedAlarmClarification()
        val zone = runCatching { ZoneId.of(binding.alarmZone) }.getOrNull() ?: return datedAlarmClarification()
        if (date.toString() != binding.alarmDate || zone.id != binding.alarmZone || clock.zone.id != zone.id) return datedAlarmClarification()
        val sampled = Clock.fixed(clock.instant(), clock.zone)
        return if (nextAlarmOccurrence(sampled, action.hour, action.minute)?.first == date) binding.result else datedAlarmClarification()
    }

    /** Bounded private-plan metadata only; original task spans live in the plan, not a second text ledger. */
    internal fun encodeClockBinding(binding: ClockRequestBinding): String {
        val json = JSONObject().put("schema", 1)
        when (val result = binding.result) {
            is AssistantPhoneActionResult.Clarify -> {
                require(binding.alarmDate == null && binding.alarmZone == null && result.message.length in 1..500)
                json.put("kind", "clarify").put("message", result.message)
            }
            is AssistantPhoneActionResult.Ready -> when (val action = result.action) {
                is AssistantPhoneAction.Alarm -> {
                    require(LocalDate.parse(binding.alarmDate).toString() == binding.alarmDate)
                    require(binding.alarmZone != null && binding.alarmZone.length <= 100 && ZoneId.of(binding.alarmZone).id == binding.alarmZone)
                    json.put("kind", "alarm").put("hour", action.hour).put("minute", action.minute).put("label", action.label)
                        .put("date", binding.alarmDate).put("zone", binding.alarmZone)
                }
                is AssistantPhoneAction.Timer -> {
                    require(binding.alarmDate == null && binding.alarmZone == null)
                    json.put("kind", "timer").put("seconds", action.seconds).put("label", action.label)
                }
                AssistantPhoneAction.Alarms -> {
                    require(binding.alarmDate == null && binding.alarmZone == null)
                    json.put("kind", "alarms")
                }
                else -> error("Not a Clock binding")
            }
        }
        return json.toString().also { require(it.length <= 2048) }
    }

    internal fun decodeClockBinding(encoded: String): ClockRequestBinding? = runCatching {
        require(encoded.length in 1..2048)
        val tokens = JSONTokener(encoded)
        val json = tokens.nextValue() as? JSONObject ?: error("Invalid Clock metadata")
        require(tokens.nextClean() == 0.toChar() && json.get("schema") == 1)
        fun keys(vararg expected: String) { require(json.keys().asSequence().toSet() == expected.toSet() + "schema" + "kind") }
        fun integer(key: String): Int = (json.get(key) as? Int) ?: error("Invalid integer")
        fun text(key: String): String = (json.get(key) as? String) ?: error("Invalid text")
        val result = when (text("kind")) {
            "alarm" -> {
                keys("hour", "minute", "label", "date", "zone")
                val date = text("date"); val zone = text("zone")
                require(date.length == 10 && LocalDate.parse(date).toString() == date && zone.length in 1..100 && ZoneId.of(zone).id == zone)
                ClockRequestBinding(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Alarm(integer("hour"), integer("minute"), text("label"))), date, zone)
            }
            "timer" -> { keys("seconds", "label"); ClockRequestBinding(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Timer(integer("seconds"), text("label")))) }
            "alarms" -> { keys(); ClockRequestBinding(AssistantPhoneActionResult.Ready(AssistantPhoneAction.Alarms)) }
            "clarify" -> {
                keys("message"); val message = text("message")
                require(message.length in 1..500 && message.none(Char::isISOControl))
                ClockRequestBinding(AssistantPhoneActionResult.Clarify(message))
            }
            else -> error("Unknown Clock metadata")
        }
        // Validate codec invariants without applying the live-time admission check yet.
        encodeClockBinding(result)
        result
    }.getOrNull()


    /** Only a pending Clock scalar slot may consume a later ordinary Send as clarification. */
    internal fun clockClarificationSlot(originalText: String, originalClock: Clock): ClockClarificationSlot? {
        if (parseClockRequest(originalText, originalClock) !is AssistantPhoneActionResult.Clarify) return null
        val command = normalizedCommand(originalText)?.let(::naturalClockCommand) ?: return null
        val alarmInput = alarm.matchEntire(command)?.groupValues?.get(1)
            ?: timeFirstAlarm.matchEntire(command)?.let { it.groupValues[1] + it.groupValues[2] }
            ?: if (missingAlarmTime.matches(command)) "" else null
        if (alarmInput != null) {
            val (time, label) = splitLabel(alarmInput)
            if (label.length > 80 || clockMultipleCommands.containsMatchIn(alarmInput)) return null
            if (alarmScalarContext(time) == null) return null
            return ClockClarificationSlot.TIME
        }
        val timerInput = timer.matchEntire(command)?.groupValues?.get(1)
            ?: durationFirstTimer.matchEntire(command)?.let { it.groupValues[1] + it.groupValues[2] }
            ?: if (missingTimerDuration.matches(command)) "" else return null
        val (length, label) = splitLabel(timerInput)
        if (label.length > 80 || clockMultipleCommands.containsMatchIn(timerInput) || !isDurationScalar(length)) return null
        return ClockClarificationSlot.DURATION
    }

    private data class AlarmScalarContext(val day: String?, val qualifier: String?)
    private fun alarmScalarContext(value: String): AlarmScalarContext? {
        var time = value.lowercase(Locale.ROOT).trim()
        val days = Regex("\\b(today|tomorrow|tonight)\\b").findAll(time).toList()
        if (days.size > 1) return null
        val day = days.singleOrNull()?.value
        if (day != null) time = time.replaceRange(days.single().range, "").trim()
        val qualifiers = Regex("\\b(morning|afternoon|evening)\\b").findAll(time).toList()
        if (qualifiers.size > 1 || day == "tonight" && qualifiers.isNotEmpty()) return null
        val qualifier = if (day == "tonight") "tonight" else qualifiers.singleOrNull()?.value
        if (qualifiers.isNotEmpty()) time = time.replaceRange(qualifiers.single().range, "").trim()
        time = time.replace(Regex("\\b(?:at|in the)\\b"), " ").replace(Regex("\\s+"), " ").trim()
        if (!isTimeScalar(time, allowEmpty = true)) return null
        return AlarmScalarContext(day, qualifier)
    }

    private fun isTimeScalar(value: String, allowEmpty: Boolean = false): Boolean {
        if (value.isEmpty()) return allowEmpty
        val cleaned = value.lowercase(Locale.ROOT).replace(Regex("\\s+o(?:['’]| )?clock(?=\\s*(?:a\\.?m\\.?|p\\.?m\\.?)?$)"), "")
        if (cleaned == "noon" || cleaned == "midnight") return true
        if (Regex("^[0-9]{1,2}(?::[0-9]{2})?\\s*(?:a\\.?m\\.?|p\\.?m\\.?)?$").matches(cleaned)) return true
        return Regex("^$numberPattern(?:\\s+(?:oh\\s+)?$numberPattern)?\\s*(?:a\\.?m\\.?|p\\.?m\\.?)?$").matches(cleaned)
    }

    private fun isDurationScalar(value: String): Boolean {
        if (value.isBlank()) return true
        val cleaned = value.lowercase(Locale.ROOT).replace(Regex("\\s+and\\s+"), " ")
            .replace(Regex("-(?=(?:hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\b)"), " ")
        var end = 0
        for (match in duration.findAll(cleaned)) {
            if (cleaned.substring(end, match.range.first).isNotBlank()) return false
            end = match.range.last + 1
        }
        return end > 0 && cleaned.substring(end).isBlank()
    }

    /** Exact original span + original clock anchor come from the pending task, never a model reply. */
    internal fun resolveClockClarification(originalText: String, originalClock: Clock, replyText: String,
                                           liveClock: Clock = Clock.systemDefaultZone()): ClockRequestBinding? {
        val slot = clockClarificationSlot(originalText, originalClock) ?: return null
        if (replyText.length !in 1..100) return null
        val scalar = normalizedCommand(replyText)?.replace(Regex("^(?:make it|at|for)\\s+", RegexOption.IGNORE_CASE), "") ?: return null
        val original = normalizedCommand(originalText)?.let(::naturalClockCommand) ?: return null
        val input: String
        val rebuilt: String
        when (slot) {
            ClockClarificationSlot.TIME -> {
                if (!isTimeScalar(scalar)) return null
                input = alarm.matchEntire(original)?.groupValues?.get(1)
                    ?: timeFirstAlarm.matchEntire(original)?.let { it.groupValues[1] + it.groupValues[2] }
                    ?: ""
                val (time, label) = splitLabel(input)
                val context = alarmScalarContext(time) ?: return null
                val day = context.day?.takeIf { it != "tonight" }?.let { " $it" }.orEmpty()
                val qualifier = context.qualifier?.let { " $it" }.orEmpty()
                rebuilt = "set an alarm for $scalar$day$qualifier" + label.takeIf(String::isNotBlank)?.let { " named $it" }.orEmpty()
            }
            ClockClarificationSlot.DURATION -> {
                if (!isDurationScalar(scalar) || scalar.isBlank()) return null
                input = timer.matchEntire(original)?.groupValues?.get(1)
                    ?: durationFirstTimer.matchEntire(original)?.let { it.groupValues[1] + it.groupValues[2] }
                    ?: ""
                val label = splitLabel(input).second
                rebuilt = "set a timer for $scalar" + label.takeIf(String::isNotBlank)?.let { " named $it" }.orEmpty()
            }
        }
        val binding = bindClockRequest(rebuilt, originalClock) ?: return null
        val validated = validateClockBinding(binding, liveClock)
        return if (validated == binding.result) binding else ClockRequestBinding(validated)
    }

    /** Timer-only compatibility helper for the narrow timer regression suite. */
    internal fun parseTimerRequest(text: String): AssistantPhoneActionResult? =
        normalizedCommand(text)?.let { parseTimerCommand(naturalClockCommand(it)) }

    private fun normalizedCommand(text: String): String? {
        if (text.length !in 1..500 || text.any(Char::isISOControl) || unsafeContext.containsMatchIn(text) || text.trimStart().startsWith('"')) return null
        var command = text.trim().trimEnd('.', '!', '?').replace(Regex("\\s+"), " ")
        // Bounded chaining handles ‘can you please …’ without treating arbitrary prose as a command.
        repeat(3) { command = polite.replaceFirst(command, "") }
        return command
    }

    private fun parseTimerCommand(command: String): AssistantPhoneActionResult? {
        val input = timer.matchEntire(command)?.groupValues?.get(1)
            ?: durationFirstTimer.matchEntire(command)?.let { it.groupValues[1] + it.groupValues[2] }
            ?: if (missingTimerDuration.matches(command)) "" else return null
        val (length, label) = splitLabel(input)
        // A number/unit hyphen is conventional (‘ten-minute’); retain twenty-one and negative-number rejection.
        val durationText = length.replace(Regex("-(?=(?:hours?|hrs?|h|minutes?|mins?|m|seconds?|secs?|s)\\b)", RegexOption.IGNORE_CASE), " ")
        val seconds = parseDuration(durationText)
        return if (seconds == null || label.length > 80 || clockMultipleCommands.containsMatchIn(input)) AssistantPhoneActionResult.Clarify(
            "How long should the timer run? Say, for example, ‘set a 10 minute timer’. Choose one timer from 1 second to 24 hours.")
        else AssistantPhoneActionResult.Ready(AssistantPhoneAction.Timer(seconds, label))
    }

    private fun splitLabel(value: String): Pair<String, String> {
        val divider = Regex("(?:^|\\s+)(?:called|named|labelled|labeled)\\s+", RegexOption.IGNORE_CASE).find(value)
        return if (divider == null) value.trim() to "" else value.substring(0, divider.range.first).trim() to value.substring(divider.range.last + 1).trim()
    }
    private fun number(value: String): Int? {
        value.toIntOrNull()?.let { return it }
        val words = value.lowercase(Locale.ROOT).replace('-', ' ').split(' ').filter(String::isNotBlank)
        if (words.size == 1) return small.indexOf(words[0]).takeIf { it >= 0 } ?: tens.indexOf(words[0]).takeIf { it >= 0 }?.let { (it + 2) * 10 }
        if (words.size == 2) {
            val ten = tens.indexOf(words[0]); val unit = small.indexOf(words[1])
            if (ten >= 0 && unit in 1..9) return (ten + 2) * 10 + unit
        }
        return null
    }
    private fun parseTime(value: String, hint: String? = null): Pair<Int, Int>? {
        val simple = value.trim().lowercase(Locale.ROOT)
            .replace(Regex("\\s+o(?:['’]| )?clock(?=\\s*(?:a\\.?m\\.?|p\\.?m\\.?)?$)"), "")
        if (simple == "noon") return if (hint == null || hint == "pm") 12 to 0 else null
        if (simple == "midnight") return if (hint == null || hint == "am") 0 to 0 else null
        val numeric = Regex("^([0-9]{1,2})(?::([0-9]{2}))?\\s*(a\\.?m\\.?|p\\.?m\\.?)?$", RegexOption.IGNORE_CASE).matchEntire(simple)
        if (numeric != null) {
            val rawHour = numeric.groupValues[1]
            val hour = rawHour.toInt(); val minute = numeric.groupValues[2].ifEmpty { "0" }.toInt()
            val explicit = numeric.groupValues[3].replace(".", "")
            if (minute !in 0..59 || hint != null && explicit.isNotEmpty() && explicit != hint) return null
            val meridiem = explicit.ifEmpty { hint.orEmpty() }
            if (meridiem.isNotEmpty()) return if (hour in 1..12) (hour % 12 + if (meridiem == "pm") 12 else 0) to minute else null
            return if (numeric.groupValues[2].isNotEmpty() && (rawHour.length == 2 || hour == 0) && hour in 0..23) hour to minute else null
        }
        val spoken = Regex("^($numberPattern)(?:\\s+(?:oh\\s+)?($numberPattern))?\\s*(a\\.?m\\.?|p\\.?m\\.?)?$", RegexOption.IGNORE_CASE).matchEntire(simple) ?: return null
        val hour = number(spoken.groupValues[1]) ?: return null
        val minute = spoken.groupValues[2].takeIf { it.isNotEmpty() }?.let(::number) ?: if (spoken.groupValues[2].isEmpty()) 0 else return null
        val explicit = spoken.groupValues[3].replace(".", "")
        if (minute !in 0..59 || hint != null && explicit.isNotEmpty() && explicit != hint) return null
        val meridiem = explicit.ifEmpty { hint.orEmpty() }
        if (meridiem.isNotEmpty()) return if (hour in 1..12) (hour % 12 + if (meridiem == "pm") 12 else 0) to minute else null
        return if (hour == 0 || hour in 13..23) hour to minute else null
    }
    private fun parseDuration(value: String): Int? {
        val input = value.lowercase(Locale.ROOT).replace(Regex("\\s+and\\s+"), " ")
        var end = 0; var total = 0L
        val units = mutableSetOf<Int>()
        for (match in duration.findAll(input)) {
            if (input.substring(end, match.range.first).isNotBlank()) return null
            val quantity = number(match.groupValues[1]) ?: return null
            val unit = when (match.groupValues[2][0]) { 'h' -> 3600; 'm' -> 60; else -> 1 }
            if (!units.add(unit)) return null
            total += quantity.toLong() * unit
            end = match.range.last + 1
        }
        return total.takeIf { it in 1..86_400 && end > 0 && input.substring(end).isBlank() }?.toInt()
    }

    internal fun intent(action: AssistantPhoneAction, appComponent: ComponentName? = null): Intent = when (action) {
        is AssistantPhoneAction.Alarm -> Intent(AlarmClock.ACTION_SET_ALARM)
            .putExtra(AlarmClock.EXTRA_HOUR, action.hour).putExtra(AlarmClock.EXTRA_MINUTES, action.minute)
            .putExtra(AlarmClock.EXTRA_SKIP_UI, false).also { if (action.label.isNotEmpty()) it.putExtra(AlarmClock.EXTRA_MESSAGE, action.label) }
        is AssistantPhoneAction.Timer -> Intent(AlarmClock.ACTION_SET_TIMER)
            .putExtra(AlarmClock.EXTRA_LENGTH, action.seconds).putExtra(AlarmClock.EXTRA_SKIP_UI, false)
            .also { if (action.label.isNotEmpty()) it.putExtra(AlarmClock.EXTRA_MESSAGE, action.label) }
        AssistantPhoneAction.Alarms -> Intent(AlarmClock.ACTION_SHOW_ALARMS)
        is AssistantPhoneAction.Map -> Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0?q=${Uri.encode(action.query)}"))
        is AssistantPhoneAction.SettingsPage -> Intent(action.page.action)
        is AssistantPhoneAction.Dial -> Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", action.number, null))
        is AssistantPhoneAction.Pdf -> PdfWorkspaceTool.intent(action.workspace)
        is AssistantPhoneAction.OpenApp -> Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            .setComponent(requireNotNull(appComponent)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    /** Immediate Assistant and planned Home alarms share the same bound-date dispatch admission. */
    internal fun launchClockBinding(activity: Activity, binding: ClockRequestBinding,
                                    clock: Clock = Clock.systemDefaultZone()): AssistantPhoneLaunchResult {
        val keyguard = activity.getSystemService(KeyguardManager::class.java)
        if (keyguard == null || keyguard.isDeviceLocked || keyguard.isKeyguardLocked)
            return AssistantPhoneLaunchResult(false, "Unlock your phone, then send this Clock request again.")
        return handoffClockBinding(activity, binding, AssistantPreferences.phoneActionsEnabled(activity),
            enter = { ExternalActivityGuard.begin(activity) }, leave = { ExternalActivityGuard.finish(activity, it) },
            start = activity::startActivity, clock = clock)
    }

    internal fun handoffClockBinding(activity: Activity, binding: ClockRequestBinding, enabled: Boolean,
                                    enter: () -> String, leave: (String) -> Unit, start: (Intent) -> Unit,
                                    clock: Clock = Clock.systemDefaultZone()): AssistantPhoneLaunchResult {
        if (!enabled) return AssistantPhoneLaunchResult(false, "Phone actions are off in Assistant settings.")
        val validated = validateClockBinding(binding, clock)
        if (validated is AssistantPhoneActionResult.Clarify) return AssistantPhoneLaunchResult(false, validated.message)
        val action = (validated as? AssistantPhoneActionResult.Ready)?.action ?: return AssistantPhoneLaunchResult(false, "No Clock request was sent.")
        return handoff(activity, action, enabled, enter, leave, start)
    }

    /** Enumeration is only for an explicit open-app request, off the UI thread. */
    suspend fun launchInstalledApp(activity: Activity, action: AssistantPhoneAction.OpenApp): AssistantPhoneLaunchResult {
        val apps = withContext(Dispatchers.IO) {
            val manager = activity.packageManager
            @Suppress("DEPRECATION")
            val entries = manager.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
            entries.mapNotNull { entry ->
                ensureActive()
                val info = entry.activityInfo ?: return@mapNotNull null
                if (!info.enabled || !info.exported || info.applicationInfo?.enabled != true) return@mapNotNull null
                val label = entry.loadLabel(manager)?.toString()?.take(160).orEmpty()
                label.takeIf(String::isNotBlank)?.let { AssistantInstalledApp(it, ComponentName(info.packageName, info.name)) }
            }
        }
        return withContext(Dispatchers.Main.immediate) {
            ensureActive()
            handoff(activity, action, AssistantPreferences.phoneActionsEnabled(activity),
                enter = { ExternalActivityGuard.begin(activity) }, leave = { ExternalActivityGuard.finish(activity, it) },
                start = activity::startActivity, installedApps = apps)
        }
    }

    internal fun matchingApps(name: String, installed: List<AssistantInstalledApp>): List<AssistantInstalledApp> {
        fun normalized(value: String) = Normalizer.normalize(value, Normalizer.Form.NFKC).trim()
            .replace(Regex("\\s+"), " ").lowercase(Locale.ROOT)
        val target = normalized(name)
        return installed.filter { normalized(it.label) == target }.distinctBy { it.component }
    }

    fun launch(activity: Activity, action: AssistantPhoneAction, chosenMapPackage: String? = null): AssistantPhoneLaunchResult {
        if (action is AssistantPhoneAction.Pdf) {
            val result = PdfWorkspaceTool.launch(activity, action.workspace, explicitOnline = true, phoneActionsRequired = true)
            return AssistantPhoneLaunchResult(result.opened, PdfWorkspaceTool.receipt(action.workspace, result.status))
        }
        var mapDestination: com.plasticbuild.ripple.maps.MapsBridge.Destination? = null
        return handoff(activity, action, AssistantPreferences.phoneActionsEnabled(activity),
            enter = {
                // handoff has already checked the preference and foreground lifecycle.
                if (action is AssistantPhoneAction.Map) mapDestination = com.plasticbuild.ripple.maps.MapsBridge.resolve(
                    activity, com.plasticbuild.ripple.maps.MapPlace(query = action.query), action.navigate, chosenMapPackage)
                ExternalActivityGuard.begin(activity, mapDestination?.targetPackage)
            },
            leave = { ExternalActivityGuard.finish(activity, it) },
            start = { intent ->
                if (action is AssistantPhoneAction.Map) com.plasticbuild.ripple.maps.MapsBridge.openOrThrow(activity, requireNotNull(mapDestination))
                else activity.startActivity(intent)
            })
    }

    /** Injection is for unit tests: they inspect intents and never create real alarms. */
    internal fun handoff(activity: Activity, action: AssistantPhoneAction, enabled: Boolean,
                         enter: () -> String, leave: (String) -> Unit, start: (Intent) -> Unit,
                         installedApps: List<AssistantInstalledApp> = emptyList()): AssistantPhoneLaunchResult {
        if (!enabled) return AssistantPhoneLaunchResult(false, "Phone actions are off in Assistant settings.")
        if (activity.isFinishing || activity.isDestroyed || (activity is LifecycleOwner && !activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)))
            return AssistantPhoneLaunchResult(false, "Return to the assistant before opening another app.")
        var token: String? = null
        return try {
            val component = if (action is AssistantPhoneAction.OpenApp) {
                val matches = matchingApps(action.name, installedApps)
                if (matches.size != 1) return AssistantPhoneLaunchResult(false, if (matches.isEmpty())
                    "No available app has the exact name ‘${action.name}’. Use its name on your home screen."
                else "More than one app is named ‘${action.name}’. Open the one you want from your home screen.")
                matches.single().component
            } else null
            token = enter()
            start(intent(action, component))
            // The lease clears on actual host resume. No result callback can prove an alarm was saved.
            AssistantPhoneLaunchResult(true, when (action) {
                is AssistantPhoneAction.Map -> activity.getString(if (action.navigate) com.plasticbuild.ripple.R.string.ripple_maps_opening_directions else com.plasticbuild.ripple.R.string.ripple_maps_opening_maps, action.query)
                is AssistantPhoneAction.Timer -> "Opening Clock to start a timer for ${action.seconds} seconds${if (action.label.isEmpty()) "" else " — ${action.label}"}. Check Clock to confirm."
                AssistantPhoneAction.Alarms -> "Opening Clock to show alarms."
                is AssistantPhoneAction.OpenApp -> "Opening ${action.name}."
                is AssistantPhoneAction.SettingsPage -> "Opening ${action.page.title} settings. Make changes there."
                is AssistantPhoneAction.Dial -> "Opening the dialer for ${action.number}. You place the call there."
                is AssistantPhoneAction.Pdf -> PdfWorkspaceTool.receipt(action.workspace, PdfWorkspaceStatus.OPENING)
                else -> "Opening Clock: ${action.summary}. Check the details there."
            })
        } catch (_: ActivityNotFoundException) {
            token?.let(leave)
            AssistantPhoneLaunchResult(false, when (action) {
                is AssistantPhoneAction.Map -> "No map app can open this request."
                is AssistantPhoneAction.OpenApp -> "That app is no longer available."
                is AssistantPhoneAction.SettingsPage -> "This device does not provide that settings screen."
                is AssistantPhoneAction.Dial -> "No dialer app can open this request. No call was placed."
                is AssistantPhoneAction.Pdf -> PdfWorkspaceTool.receipt(action.workspace, PdfWorkspaceStatus.FAILED)
                else -> "No clock app can open this request."
            })
        } catch (_: Exception) {
            token?.let(leave)
            AssistantPhoneLaunchResult(false, "The requested app could not open. No completion was confirmed.")
        }
    }
}
