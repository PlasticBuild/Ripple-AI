package com.plasticbuild.ripple

import java.util.UUID

/** References existing user messages; the plan never duplicates their text or attachments. */
internal data class LocalTaskSpan(val messageId: String, val start: Int, val end: Int,
                                 val sentAtEpochMillis: Long, val zoneId: String) {
    fun text(messages: (String) -> String?): String? = messages(messageId)?.let {
        if (start >= 0 && end > start && end <= it.length) it.substring(start, end) else null
    }
}

internal enum class LocalTaskKind { EXISTING_CHAT, CLOCK_ALARM, CLOCK_TIMER, CLOCK_LIST }
internal enum class LocalTaskStatus {
    PENDING, RUNNING, DISPATCHING, NEEDS_ANSWER, SENT_TO_CLOCK, ANSWERED, DONE, FAILED, PAUSED, REVIEW_REQUIRED, CANCELLED
}
internal data class LocalTask(
    val id: String = UUID.randomUUID().toString(),
    val original: LocalTaskSpan,
    val kind: LocalTaskKind,
    val status: LocalTaskStatus = LocalTaskStatus.PENDING,
    val clarification: LocalTaskSpan? = null,
    val token: String? = null,
    val detail: String? = null,
    val retryable: Boolean = false,
    /** Canonical bounded AssistantPhoneActions.encodeClockBinding payload; never model-produced. */
    val clockBinding: String? = null,
)

internal data class LocalTaskPlan(
    val id: String = UUID.randomUUID().toString(),
    val workspaceId: String,
    val chatId: String,
    val requestMessageId: String,
    val tasks: List<LocalTask>,
    val revision: Long = 0,
    val paused: Boolean = false,
    val awaitingForegroundAfter: Long? = null,
) {
    fun valid(): Boolean = canonicalUuid(id) && workspaceId.isNotBlank() && workspaceId.length <= 80 &&
        canonicalUuid(chatId) && canonicalUuid(requestMessageId) && revision >= 0 &&
        (awaitingForegroundAfter == null || awaitingForegroundAfter >= 0) &&
        tasks.size in 2..LocalTaskSplitter.MAX_TASKS && tasks.map { it.id }.distinct().size == tasks.size &&
        tasks.zipWithNext().all { (first, second) -> first.original.end <= second.original.start } &&
        tasks.all { canonicalUuid(it.id) && it.original.messageId == requestMessageId && validAnchor(it.original) &&
            it.original.start >= 0 && it.original.end > it.original.start &&
            it.original.end <= LocalTaskSplitter.MAX_INPUT &&
            (it.clarification == null || canonicalUuid(it.clarification.messageId) && validAnchor(it.clarification) &&
                it.clarification.start >= 0 && it.clarification.end > it.clarification.start &&
                it.clarification.end <= LocalTaskSplitter.MAX_INPUT) &&
            (it.token == null || canonicalUuid(it.token)) && (it.detail?.length ?: 0) <= 600 &&
            ((it.status in setOf(LocalTaskStatus.RUNNING, LocalTaskStatus.DISPATCHING)) == (it.token != null)) &&
            (it.status != LocalTaskStatus.RUNNING || it.kind == LocalTaskKind.EXISTING_CHAT) &&
            (it.status != LocalTaskStatus.DISPATCHING || it.kind != LocalTaskKind.EXISTING_CHAT) &&
            (if (it.kind == LocalTaskKind.EXISTING_CHAT) it.clockBinding == null
                else !it.clockBinding.isNullOrBlank() && it.clockBinding.length <= 4096) &&
            (!it.retryable || it.kind == LocalTaskKind.EXISTING_CHAT &&
                it.status in setOf(LocalTaskStatus.FAILED, LocalTaskStatus.PAUSED)) } &&
        tasks.count { it.status in activeStatuses } <= 1

    companion object {
        private fun canonicalUuid(value: String) = runCatching { UUID.fromString(value).toString() == value }.getOrDefault(false)
        private fun validAnchor(span: LocalTaskSpan) = span.sentAtEpochMillis > 0 &&
            runCatching { java.time.ZoneId.of(span.zoneId) }.isSuccess
        private val activeStatuses = setOf(LocalTaskStatus.RUNNING, LocalTaskStatus.DISPATCHING, LocalTaskStatus.NEEDS_ANSWER)
    }
}

/** Opaque IDs only. Implement atomically in the bound workspace; reserve must survive process death. */
internal data class LocalTaskDispatchKey(val workspaceId: String, val chatId: String, val planId: String, val taskId: String)
internal fun interface LocalTaskDispatchLedger {
    /** false means already claimed or not durably writable; no external action may follow. */
    fun reserve(key: LocalTaskDispatchKey): Boolean
}

internal data class LocalTaskPrepared(val kind: LocalTaskKind, val question: String? = null,
                                     val clockBinding: String? = null)
internal data class LocalTaskDispatch(
    val planId: String,
    val taskId: String,
    val token: String,
    val kind: LocalTaskKind,
    val originalText: String,
    val clarificationText: String?,
    val originalAnchor: LocalTaskSpan,
    val clarificationAnchor: LocalTaskSpan?,
    val clockBinding: String?,
)
internal sealed class LocalTaskOutcome {
    data class Answered(val detail: String? = null) : LocalTaskOutcome()
    data class Completed(val detail: String? = null) : LocalTaskOutcome()
    data class SentToClock(val receipt: String) : LocalTaskOutcome()
    data class NeedsAnswer(val question: String) : LocalTaskOutcome()
    data class Failed(val message: String, val safeToRetryExistingTask: Boolean = false) : LocalTaskOutcome()
}

/**
 * Pure sequential controller. No Activity, Context, inference, launch, coroutine, or timer is retained.
 * The adapter executes a returned dispatch once, through the existing app route, then reports its token.
 * writeMetadata updates the existing message/history metadata; history OFF stays in memory.
 */
internal class LocalTaskPlanController(
    initial: LocalTaskPlan,
    private val messages: (String) -> String?,
    private val ledger: LocalTaskDispatchLedger,
    private val clockMetadataDurable: (LocalTaskPlan) -> Boolean,
    private val writeMetadata: (LocalTaskPlan) -> Boolean,
) {
    var state: LocalTaskPlan = initial.also { require(it.valid()) }
        private set
    private var storageBlocked = false
    private var retired = false
    private var pendingClock: LocalTaskDispatch? = null

    /** Caller supplies a fresh foreground epoch, never an old Activity reference. */
    @Synchronized fun advance(enabled: Boolean, foreground: Boolean, foregroundEpoch: Long,
                              explicitContinue: Boolean = false,
                              prepare: (LocalTask, String, String?) -> LocalTaskPrepared): LocalTaskDispatch? {
        if (!enabled || !foreground || foregroundEpoch < 0 || retired || storageBlocked || state.paused) return null
        pendingClock?.let { pending ->
            val index = state.tasks.indexOfFirst { it.id == pending.taskId }
            val task = state.tasks.getOrNull(index) ?: return null
            if (task.token != pending.token || task.status != LocalTaskStatus.DISPATCHING) {
                pendingClock = null; return null
            }
            if (!runCatching { clockMetadataDurable(state) }.getOrDefault(false)) return null
            val fresh = runCatching { prepare(task, pending.originalText, pending.clarificationText) }.getOrNull()
            if (fresh == null || fresh.kind != task.kind || fresh.clockBinding != task.clockBinding || fresh.question != null) {
                pendingClock = null
                finish(pending, LocalTaskOutcome.NeedsAnswer(fresh?.question ?: "This Clock request changed. Check it before sending a new request."), foregroundEpoch)
                return null
            }
            pendingClock = null
            return claim(pending, index)
        }
        if (state.tasks.any { it.status in setOf(LocalTaskStatus.RUNNING, LocalTaskStatus.DISPATCHING, LocalTaskStatus.NEEDS_ANSWER) }) return null
        val after = state.awaitingForegroundAfter
        if (after != null && !explicitContinue && foregroundEpoch <= after) return null
        val index = state.tasks.indexOfFirst { it.status !in terminalStatuses }
        if (index < 0) return null
        val task = state.tasks[index]
        if (task.status != LocalTaskStatus.PENDING) return null
        val original = task.original.text(messages) ?: return block(index, "The original request is unavailable. No task was run.")
        val answer = task.clarification?.text(messages)
        if (task.clarification != null && answer == null) return block(index, "The clarification is unavailable. No task was run.")
        val prepared = runCatching { prepare(task, original, answer) }.getOrElse {
            return block(index, "This task couldn't be prepared. No task was run.")
        }
        if (prepared.kind != task.kind) return block(index, "This task changed type. Send it as a new request.")
        if (task.kind != LocalTaskKind.EXISTING_CHAT && prepared.clockBinding != task.clockBinding)
            return block(index, "This Clock request changed. Reply to the task before running it.")
        if (prepared.question != null) {
            commit(replace(index, task.copy(status = LocalTaskStatus.NEEDS_ANSWER,
                detail = bounded(prepared.question), token = null)).copy(awaitingForegroundAfter = null))
            return null
        }
        val token = UUID.randomUUID().toString()
        val clock = task.kind != LocalTaskKind.EXISTING_CHAT
        val next = replace(index, task.copy(status = if (clock) LocalTaskStatus.DISPATCHING else LocalTaskStatus.RUNNING,
            token = token, detail = null, retryable = false)).copy(awaitingForegroundAfter = null)
        if (!commit(next)) return null
        val dispatch = LocalTaskDispatch(state.id, task.id, token, task.kind, original, answer,
            task.original, task.clarification, task.clockBinding)
        if (!clock) return dispatch
        pendingClock = dispatch
        if (!runCatching { clockMetadataDurable(state) }.getOrDefault(false)) return null
        pendingClock = null
        return claim(dispatch, index)
    }

    private fun claim(dispatch: LocalTaskDispatch, index: Int): LocalTaskDispatch? {
        val key = LocalTaskDispatchKey(state.workspaceId, state.chatId, state.id, dispatch.taskId)
        if (!runCatching { ledger.reserve(key) }.getOrDefault(false)) {
            commit(replace(index, state.tasks[index].copy(status = LocalTaskStatus.REVIEW_REQUIRED,
                detail = "Check Clock before making a new request. This task was not replayed.", token = null)).copy(paused = true))
            return null
        }
        return dispatch
    }

    /** A failed asynchronous exact-revision save never admits an external handoff. */
    @Synchronized fun clockSaveFailed(planId: String, revision: Long) {
        if (retired || state.id != planId || state.revision != revision) return
        val pending = pendingClock ?: return
        pendingClock = null
        finish(pending, LocalTaskOutcome.NeedsAnswer("The task list couldn't be saved. No Clock request was sent. Free storage, then send a new request."), 0)
    }

    /** Late callbacks, other workspaces and repeated callbacks cannot advance a task. */
    @Synchronized fun finish(dispatch: LocalTaskDispatch, outcome: LocalTaskOutcome, foregroundEpoch: Long): Boolean {
        if (retired || storageBlocked || dispatch.planId != state.id) return false
        val index = state.tasks.indexOfFirst { it.id == dispatch.taskId }
        val task = state.tasks.getOrNull(index) ?: return false
        if (task.token != dispatch.token || task.kind != dispatch.kind ||
            task.status !in setOf(LocalTaskStatus.RUNNING, LocalTaskStatus.DISPATCHING)) return false
        val clock = task.kind != LocalTaskKind.EXISTING_CHAT
        val changed = when (outcome) {
            is LocalTaskOutcome.Answered -> if (clock) return false else task.copy(status = LocalTaskStatus.ANSWERED,
                token = null, detail = bounded(outcome.detail))
            is LocalTaskOutcome.Completed -> if (clock) return false else task.copy(status = LocalTaskStatus.DONE,
                token = null, detail = bounded(outcome.detail))
            is LocalTaskOutcome.SentToClock -> if (!clock) return false else task.copy(status = LocalTaskStatus.SENT_TO_CLOCK,
                token = null, detail = bounded(outcome.receipt))
            is LocalTaskOutcome.NeedsAnswer -> task.copy(
                status = if (clock) LocalTaskStatus.REVIEW_REQUIRED else LocalTaskStatus.NEEDS_ANSWER,
                token = null, detail = bounded(outcome.question))
            is LocalTaskOutcome.Failed -> task.copy(status = LocalTaskStatus.FAILED, token = null,
                detail = bounded(outcome.message), retryable = !clock && outcome.safeToRetryExistingTask)
        }
        return commit(replace(index, changed).copy(
            paused = outcome is LocalTaskOutcome.Failed || clock && outcome is LocalTaskOutcome.NeedsAnswer,
            awaitingForegroundAfter = if (clock) foregroundEpoch.coerceAtLeast(0) else null))
    }

    /** Task Reply, or a uniquely matched visible scalar answer, supplies this explicit binding. */
    @Synchronized fun reply(planId: String, taskId: String, explicitReply: LocalTaskSpan,
                            prepare: (LocalTask, String, String) -> LocalTaskPrepared): Boolean {
        if (retired || storageBlocked || planId != state.id) return false
        val index = state.tasks.indexOfFirst { it.id == taskId }
        val task = state.tasks.getOrNull(index) ?: return false
        if (task.status != LocalTaskStatus.NEEDS_ANSWER || task.token != null) return false
        val original = task.original.text(messages) ?: return false
        val answer = explicitReply.text(messages)?.takeIf { it.isNotBlank() } ?: return false
        val resolved = runCatching { prepare(task, original, answer) }.getOrNull() ?: return false
        if (resolved.kind != task.kind) return false
        if (task.kind != LocalTaskKind.EXISTING_CHAT && resolved.clockBinding.isNullOrBlank()) return false
        return commit(replace(index, task.copy(clarification = explicitReply,
            status = if (resolved.question == null) LocalTaskStatus.PENDING else LocalTaskStatus.NEEDS_ANSWER,
            detail = bounded(resolved.question), retryable = false,
            clockBinding = resolved.clockBinding)).copy(paused = false))
    }

    @Synchronized fun retryExisting(planId: String, taskId: String): Boolean {
        if (retired || storageBlocked || planId != state.id) return false
        val index = state.tasks.indexOfFirst { it.id == taskId }
        val task = state.tasks.getOrNull(index) ?: return false
        if (task.kind != LocalTaskKind.EXISTING_CHAT || !task.retryable ||
            task.status !in setOf(LocalTaskStatus.FAILED, LocalTaskStatus.PAUSED)) return false
        return commit(replace(index, task.copy(status = LocalTaskStatus.PENDING, token = null,
            retryable = false, detail = null)).copy(paused = false))
    }

    /** Explicit Continue can release only untouched pending work, never a failed or sent action. */
    @Synchronized fun continuePending(planId: String): Boolean {
        if (retired || storageBlocked || planId != state.id || !state.paused) return false
        if (state.tasks.any { it.status in setOf(LocalTaskStatus.RUNNING, LocalTaskStatus.DISPATCHING, LocalTaskStatus.NEEDS_ANSWER) }) return false
        if (state.tasks.firstOrNull { it.status !in terminalStatuses }?.status != LocalTaskStatus.PENDING) return false
        return commit(state.copy(paused = false))
    }

    /** Stop pauses current inference via its existing owner; no queued task starts afterwards. */
    @Synchronized fun pause(safeToRetryExistingTask: Boolean = false) {
        if (retired) return
        pendingClock = null
        val tasks = state.tasks.map { task -> when (task.status) {
            LocalTaskStatus.DISPATCHING -> task.copy(status = LocalTaskStatus.REVIEW_REQUIRED, token = null,
                detail = "Check Clock before making a new request. Delivery may have started.")
            LocalTaskStatus.RUNNING -> task.copy(status = LocalTaskStatus.PAUSED, token = null,
                retryable = safeToRetryExistingTask, detail = "Task paused. Review its result before retrying.")
            else -> task
        } }
        commit(state.copy(tasks = tasks, paused = true))
    }

    /** Toggle OFF, close/logout and workspace retirement invalidate every outstanding callback. */
    @Synchronized fun retire() {
        if (retired) return
        pause()
        commit(state.copy(tasks = state.tasks.map { if (it.status in terminalStatuses ||
            it.status == LocalTaskStatus.REVIEW_REQUIRED) it else it.copy(status = LocalTaskStatus.CANCELLED,
            token = null, retryable = false) }, paused = true))
        retired = true
    }

    /** Restoration is deliberately non-executing, including previously queued Clock tasks. */
    @Synchronized fun restored() {
        if (retired || storageBlocked) return
        pendingClock = null
        val tasks = state.tasks.map { task ->
            if (task.status in terminalStatuses) task
            else if (task.kind != LocalTaskKind.EXISTING_CHAT) task.copy(status = LocalTaskStatus.REVIEW_REQUIRED,
                token = null, retryable = false, detail = "Check Clock. Restored actions are never replayed.")
            else task.copy(status = LocalTaskStatus.PAUSED, token = null, retryable = false,
                detail = "Restored task paused. Send a new request to continue.")
        }
        commit(state.copy(tasks = tasks, paused = true, awaitingForegroundAfter = null))
    }

    /** Explicit Skip never executes an action; it can release tasks blocked by a failed or uncertain task. */
    @Synchronized fun skip(planId: String, taskId: String): Boolean {
        if (retired || storageBlocked || planId != state.id) return false
        val index = state.tasks.indexOfFirst { it.id == taskId }
        val task = state.tasks.getOrNull(index) ?: return false
        if (task.status in terminalStatuses || task.status in setOf(LocalTaskStatus.RUNNING, LocalTaskStatus.DISPATCHING)) return false
        return commit(replace(index, task.copy(status = LocalTaskStatus.CANCELLED, token = null,
            retryable = false, detail = "Skipped by you.")).copy(paused = false))
    }

    private fun replace(index: Int, task: LocalTask) = state.copy(tasks = state.tasks.toMutableList().also { it[index] = task })
    private fun bounded(value: String?) = value?.take(600)
    private fun block(index: Int, message: String): LocalTaskDispatch? {
        commit(replace(index, state.tasks[index].copy(status = LocalTaskStatus.FAILED,
            detail = message, token = null)).copy(paused = true)); return null
    }
    private fun commit(value: LocalTaskPlan): Boolean {
        val next = value.copy(revision = state.revision + 1)
        require(next.valid())
        val saved = runCatching { writeMetadata(next) }.getOrDefault(false)
        state = if (saved) next else next.copy(paused = true, tasks = next.tasks.map { task ->
            if (task.status in setOf(LocalTaskStatus.RUNNING, LocalTaskStatus.DISPATCHING)) task.copy(
                status = LocalTaskStatus.FAILED, token = null, retryable = false,
                detail = "The task list couldn't be saved. No next task will run. Check any earlier Clock request.")
            else task
        })
        if (!saved) storageBlocked = true
        return saved
    }
    companion object {
        private val terminalStatuses = setOf(LocalTaskStatus.ANSWERED, LocalTaskStatus.DONE, LocalTaskStatus.SENT_TO_CLOCK, LocalTaskStatus.CANCELLED)
    }
}

internal sealed class LocalTaskSplit {
    object NotMultiple : LocalTaskSplit()
    data class AskForList(val question: String) : LocalTaskSplit()
    data class Tasks(val spans: List<IntRange>) : LocalTaskSplit()
}

/** Conservative original-span splitter; never calls a model or manufactures an action. */
internal object LocalTaskSplitter {
    const val MAX_TASKS = 8
    const val MAX_INPUT = 4000
    private val nextRequest = Regex("(?i)^(?:(?:please|can you|could you|would you)\\s+)*(?:set|start|wake|show|open|tell|explain|summarize|compare|translate|find|search|create|turn|enable|disable|edit|rotate|merge|split|extract|compress|what|why|how|when|where)\\b")
    private val conditional = Regex("(?i)^(?:if|unless|when|once|after|before|provided that)\\b")
    private val dependent = Regex("(?i)^(?:use (?:it|that|the result|the answer)|do (?:it|that)|with (?:it|that)|based on (?:it|that|the result))\\b")
    private val searchRequest = Regex("(?i)^(?:(?:please|can you|could you|would you)\\s+)*(?:search|find)\\b")
    private val dependentSearchSummary = Regex("(?i)^(?:(?:please|can you|could you|would you)\\s+)*(?:briefly\\s+)?summari[sz]e\\s+(?:what\\s+(?:it|that)\\s+says|it|that|the\\s+(?:page|article|results?))[.!?\\s]*$")
    private val listPrefix = Regex("^\\s*(?:(?:[1-8][.)]|[-*•])\\s+)")
    private val conjunction = Regex("(?i)\\s+(?:and then|then|and)\\s+")
    private val action = Regex("(?i)^(?:(?:please|can you|could you|would you)\\s+)*(?:set|start|wake|open|create|turn|enable|disable|edit|rotate|merge|split|extract|compress)\\b")

    fun split(text: String, explicitUserSend: Boolean, localHome: Boolean,
              selectedReference: Boolean = false): LocalTaskSplit {
        if (!explicitUserSend || !localHome || selectedReference) return LocalTaskSplit.NotMultiple
        val boundaries = mutableListOf<Pair<Int, Int>>()
        var quote: Char? = null
        var index = 0
        while (index < text.length) {
            val c = text[index]
            val apostrophe = (c == '\'' || c == '’') && index > 0 && index + 1 < text.length &&
                text[index - 1].isLetterOrDigit() && text[index + 1].isLetterOrDigit()
            var slashes = 0
            var previous = index - 1
            while (previous >= 0 && text[previous--] == '\\') slashes++
            val escaped = slashes % 2 == 1
            if (!escaped && !apostrophe && c in setOf('"', '\'', '`', '“', '”', '‘', '’', '«', '»')) {
                val normalized = when (c) { '“', '”', '«', '»' -> '"'; '‘', '’' -> '\''; else -> c }
                if (quote == null) quote = normalized else if (quote == normalized) quote = null
                index++; continue
            }
            if (quote == null) {
                if (c == ';' || c == '\n') boundaries += index to index + 1
                else if (c.isWhitespace()) {
                    val match = conjunction.find(text, index)
                    if (match != null && match.range.first == index && nextRequest.containsMatchIn(text.substring(match.range.last + 1))) {
                        boundaries += index to match.range.last + 1
                        index = match.range.last + 1; continue
                    }
                }
            }
            index++
        }
        if (boundaries.isEmpty()) return LocalTaskSplit.NotMultiple
        if (quote != null) return LocalTaskSplit.AskForList("Please close the quotation or send the tasks as a numbered list.")
        val raw = mutableListOf<IntRange>()
        val explicitlyListed = mutableListOf<Boolean>()
        var start = 0
        (boundaries + (text.length to text.length)).forEach { (end, next) ->
            var a = start
            var b = end
            while (a < b && text[a].isWhitespace()) a++
            while (b > a && text[b - 1].isWhitespace()) b--
            val prefix = listPrefix.find(text.substring(a, b))
            if (prefix != null) a += prefix.value.length
            if (a < b) { raw += a until b; explicitlyListed += prefix != null }
            start = next
        }
        if (raw.size < 2) return LocalTaskSplit.NotMultiple
        if (text.length > MAX_INPUT) return LocalTaskSplit.AskForList("Please send up to eight shorter, numbered tasks.")
        if (raw.size > MAX_TASKS) return LocalTaskSplit.AskForList("Please send up to eight tasks at a time.")
        // A summary of the just-requested search is one request. Splitting would
        // strip the subject before the latest-text-only online helper can see it.
        if (raw.size == 2 && searchRequest.containsMatchIn(text.substring(raw[0])) &&
            dependentSearchSummary.matches(text.substring(raw[1]))) return LocalTaskSplit.NotMultiple
        if (raw.any { conditional.containsMatchIn(text.substring(it)) || dependent.containsMatchIn(text.substring(it)) })
            return LocalTaskSplit.AskForList("Please list the tasks and explain the condition or dependency before I run them.")
        if (raw.indices.any { !explicitlyListed[it] && !nextRequest.containsMatchIn(text.substring(raw[it])) })
            return if (explicitlyListed.any { it } || raw.any { action.containsMatchIn(text.substring(it)) })
                LocalTaskSplit.AskForList("Please put each request in a numbered list so I don't guess its meaning.")
            else LocalTaskSplit.NotMultiple
        return LocalTaskSplit.Tasks(raw)
    }
}
