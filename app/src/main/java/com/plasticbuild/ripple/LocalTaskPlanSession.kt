package com.plasticbuild.ripple

import android.app.Activity
import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.*
import org.json.JSONArray
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.util.UUID

/** One conversation's Main-thread adapter. Hosts are arguments, never retained fields. */
internal class LocalTaskPlanSession(
    private val context: Context,
    private val workspace: WorkspaceId,
    private val chatId: String,
    private val provider: ChatProvider,
    private val messages: MutableList<LumoMessage>,
    private val scope: CoroutineScope,
    private val changed: () -> Unit,
    private val persistExact: suspend (LocalTaskPlan) -> Boolean,
    private val submitExisting: (LocalTaskDispatch) -> Boolean,
    private val clockHandoff: (LocalTaskDispatch, ClockRequestBinding, Activity?) -> AssistantPhoneLaunchResult,
    private val transient: Boolean = false,
) {
    private val transientClaims = mutableSetOf<String>()
    private val bound get() = WorkspaceStore.bound(context, workspace)
    private var controller: LocalTaskPlanController? = null
    private var foreground = false
    private var epoch = 0L
    private var acknowledgedRevision = -1L
    private var savingRevision = -1L
    private var selectedReply: Pair<String, String>? = null
    var activeDispatch: LocalTaskDispatch? = null; private set
    var revision by mutableStateOf(0L); private set
    val state get() = controller?.state

    private fun anchor(messageId: String, start: Int, end: Int, clock: Clock) =
        LocalTaskSpan(messageId, start, end, clock.millis(), clock.zone.id)
    private fun originalClock(span: LocalTaskSpan) = Clock.fixed(Instant.ofEpochMilli(span.sentAtEpochMillis), ZoneId.of(span.zoneId))
    private fun userText(id: String) = messages.firstOrNull { it.id == id && it.role == "user" && !it.selectedTextReference }?.text
    private fun notifyChanged() { revision++; changed() }

    fun trySend(text: String, enabled: Boolean, attachments: List<LumoAttachment>): Boolean? {
        if (!enabled) { pause(); return null }
        val previous = controller
        val waiting = previous?.state?.tasks?.singleOrNull { it.status == LocalTaskStatus.NEEDS_ANSWER }
        if (waiting != null && attachments.isEmpty()) {
            val original = waiting.original.text(::userText).orEmpty()
            val resolved = if (waiting.kind != LocalTaskKind.EXISTING_CHAT)
                AssistantPhoneActions.resolveClockClarification(original, originalClock(waiting.original), text, Clock.systemDefaultZone()) else null
            val explicit = selectedReply == (previous.state.id to waiting.id)
            if (resolved != null || explicit && waiting.kind == LocalTaskKind.EXISTING_CHAT) {
                if (text.length > LocalTaskSplitter.MAX_INPUT) return false
                if (messages.size + 3 > 80) return false
                val reply = LumoMessage("user", text)
                messages += reply
                val accepted = previous.reply(previous.state.id, waiting.id, anchor(reply.id, 0, text.length, Clock.systemDefaultZone())) { task, _, _ ->
                    if (task.kind == LocalTaskKind.EXISTING_CHAT) LocalTaskPrepared(task.kind)
                    else prepared(task.kind, requireNotNull(resolved))
                }
                selectedReply = null; notifyChanged()
                if (accepted) return true
                messages.remove(reply)
            }
        }
        val split = LocalTaskSplitter.split(text, true, true)
        if (split is LocalTaskSplit.NotMultiple) {
            if (previous != null) { previous.pause(); notifyChanged() }
            return null
        }
        if (split is LocalTaskSplit.AskForList) {
            if (messages.size + 2 > 80) return false
            previous?.pause()
            messages += LumoMessage("user", text)
            messages += LumoMessage("assistant", split.question)
            notifyChanged(); return true
        }
        split as LocalTaskSplit.Tasks
        if (messages.size + 1 + split.spans.size * 2 > 79) return false
        previous?.retire(); clearClaims(previous?.state?.id)
        val deviceClock = Clock.systemDefaultZone()
        val clock = Clock.fixed(deviceClock.instant(), deviceClock.zone)
        val input = LumoMessage("user", text, attachments,
            request = ChatRequestState(phase = RequestPhase.COMPLETED))
        val tasks = split.spans.map { span ->
            val raw = text.substring(span)
            val binding = AssistantPhoneActions.bindClockRequest(raw, clock)
            val kind = when (val result = binding?.result) {
                is AssistantPhoneActionResult.Ready -> when (result.action) {
                    is AssistantPhoneAction.Alarm -> LocalTaskKind.CLOCK_ALARM
                    is AssistantPhoneAction.Timer -> LocalTaskKind.CLOCK_TIMER
                    AssistantPhoneAction.Alarms -> LocalTaskKind.CLOCK_LIST
                    else -> LocalTaskKind.EXISTING_CHAT
                }
                is AssistantPhoneActionResult.Clarify -> if (Regex("(?i)\\b(?:timer|countdown)\\b").containsMatchIn(raw)) LocalTaskKind.CLOCK_TIMER else LocalTaskKind.CLOCK_ALARM
                else -> LocalTaskKind.EXISTING_CHAT
            }
            LocalTask(original = anchor(input.id, span.first, span.last + 1, clock), kind = kind,
                clockBinding = if (kind == LocalTaskKind.EXISTING_CHAT) null else AssistantPhoneActions.encodeClockBinding(requireNotNull(binding)))
        }
        val plan = LocalTaskPlan(workspaceId = workspace.value, chatId = chatId, requestMessageId = input.id, tasks = tasks)
        messages += input.copy(taskPlan = plan)
        acknowledgedRevision = -1; savingRevision = -1; selectedReply = null
        controller = createController(plan)
        notifyChanged(); return true
    }

    private fun createController(plan: LocalTaskPlan) = LocalTaskPlanController(plan, ::userText,
        LocalTaskDispatchLedger { key -> reserve(key) },
        clockMetadataDurable = { value -> transient || !ProviderPolicy.historyEnabled(bound, provider.key) || acknowledgedRevision == value.revision },
        writeMetadata = { value ->
            val index = messages.indexOfFirst { it.id == value.requestMessageId && it.role == "user" }
            if (index < 0 || value.workspaceId != workspace.value || value.chatId != chatId) false else {
                messages[index] = messages[index].copy(taskPlan = value)
                notifyChanged()
                if (!transient && value.tasks.any { it.status == LocalTaskStatus.DISPATCHING } && ProviderPolicy.historyEnabled(bound, provider.key) && savingRevision != value.revision) {
                    savingRevision = value.revision
                    scope.launch {
                        yield() // commit() must publish its revision before an immediate save can acknowledge it.
                        val saved = try { persistExact(value) } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { false }
                        if (controller?.state?.id == value.id && controller?.state?.revision == value.revision) {
                            if (saved) acknowledgedRevision = value.revision else controller?.clockSaveFailed(value.id, value.revision)
                            revision++
                        }
                    }
                }
                true
            }
        })

    private fun prepared(kind: LocalTaskKind, binding: ClockRequestBinding): LocalTaskPrepared {
        val checked = AssistantPhoneActions.validateClockBinding(binding, Clock.systemDefaultZone())
        return LocalTaskPrepared(kind, (checked as? AssistantPhoneActionResult.Clarify)?.message,
            AssistantPhoneActions.encodeClockBinding(binding))
    }
    private fun prepare(task: LocalTask, original: String, answer: String?): LocalTaskPrepared {
        if (task.kind != LocalTaskKind.EXISTING_CHAT) {
            val binding = AssistantPhoneActions.decodeClockBinding(task.clockBinding.orEmpty())
                ?: return LocalTaskPrepared(task.kind, "This Clock request can't be restored. Send it again.", task.clockBinding)
            return prepared(task.kind, binding)
        }
        if (AssistantCalendarRequest.parse(original, originalClock(task.original)) != null)
            return LocalTaskPrepared(task.kind, "Calendar drafts aren't supported inside a task list yet. Send the complete Calendar request separately, or Skip this task.")
        val phone = AssistantPhoneActions.parse(original, originalClock(task.original))
        if (phone != null && !(phone is AssistantPhoneActionResult.Ready && phone.action is AssistantPhoneAction.Pdf))
            return LocalTaskPrepared(task.kind, "This phone action isn't supported inside a task list yet. Send it separately in Assistant, or Skip this task.")
        return LocalTaskPrepared(task.kind)
    }

    fun foreground(host: Activity?, resumedEpoch: Long, enabled: Boolean, busy: Boolean, explicit: Boolean = false) {
        if (!resumedHost(host)) { foreground = false; return }
        foreground = true; epoch = resumedEpoch
        if (!enabled) { retire(); return }
        if (busy || activeDispatch != null || !WorkspaceStore.isSelected(bound)) return
        val owner = controller ?: return
        val dispatch = owner.advance(true, foreground, epoch, explicit, ::prepare) ?: return
        activeDispatch = dispatch
        if (dispatch.kind == LocalTaskKind.EXISTING_CHAT) {
            if (!runCatching { submitExisting(dispatch) }.getOrDefault(false)) finish(dispatch, LocalTaskOutcome.Failed("This task couldn't start. Send it separately."))
        } else {
            val binding = AssistantPhoneActions.decodeClockBinding(dispatch.clockBinding.orEmpty())
            var outcome: LocalTaskOutcome = LocalTaskOutcome.NeedsAnswer("The workspace or Clock request changed. Check it before sending again.")
            runCatching { WorkspaceStore.publishIfSelected(bound) {
                val fresh = binding?.let { AssistantPhoneActions.validateClockBinding(it, Clock.systemDefaultZone()) }
                outcome = if (fresh is AssistantPhoneActionResult.Clarify) LocalTaskOutcome.NeedsAnswer(fresh.message)
                else if (binding == null) LocalTaskOutcome.NeedsAnswer("This Clock request is unavailable.")
                else clockHandoff(dispatch, binding, host).let { result ->
                    if (result.opened) LocalTaskOutcome.SentToClock(result.message) else LocalTaskOutcome.Failed(result.message)
                }
            } }.onFailure { outcome = LocalTaskOutcome.NeedsAnswer("Check Clock before making another request. This task was not replayed.") }
            finish(dispatch, outcome)
        }
    }
    fun background() { foreground = false }
    fun finish(dispatch: LocalTaskDispatch, outcome: LocalTaskOutcome) {
        if (activeDispatch?.token != dispatch.token) return
        controller?.finish(dispatch, outcome, epoch); activeDispatch = null
        if (state?.tasks?.all { it.status in setOf(LocalTaskStatus.ANSWERED, LocalTaskStatus.DONE, LocalTaskStatus.SENT_TO_CLOCK, LocalTaskStatus.CANCELLED) } == true) clearClaims(state?.id)
        revision++
    }
    fun completeExisting(dispatch: LocalTaskDispatch, reply: LumoMessage?, request: ChatRequestState?, failure: String?) {
        val outcome = when {
            failure != null || reply == null || request?.phase != RequestPhase.COMPLETED -> LocalTaskOutcome.Failed(failure ?: "Task paused. Review its result before retrying.", safeModelRetry(dispatch, request))
            request?.events.orEmpty().any { it.phase == ToolPhase.FAILED } -> LocalTaskOutcome.Failed("This tool couldn't complete the task. Review its result before sending a new request.")
            missingDetails(reply.text) -> LocalTaskOutcome.NeedsAnswer(reply.text.take(600))
            reply.text.startsWith("I couldn't match that to a supported PDF edit.") || reply.text.startsWith("No settings changed.") -> LocalTaskOutcome.NeedsAnswer(reply.text.take(600))
            request?.events.orEmpty().any { it.phase == ToolPhase.SUCCEEDED } -> LocalTaskOutcome.Completed()
            else -> LocalTaskOutcome.Answered()
        }
        finish(dispatch, outcome)
    }
    fun selectReply(planId: String, taskId: String) { if (state?.id == planId && state?.tasks?.any { it.id == taskId && it.status == LocalTaskStatus.NEEDS_ANSWER } == true) selectedReply = planId to taskId }
    fun continuePlan(planId: String, host: Activity?, enabled: Boolean, busy: Boolean) {
        if (state?.id != planId || !foreground || !resumedHost(host)) return
        controller?.continuePending(planId); foreground(host, epoch, enabled, busy, explicit = true)
    }
    fun skip(planId: String, taskId: String) { controller?.skip(planId, taskId); selectedReply = null; revision++ }
    fun retry(planId: String, taskId: String) { controller?.retryExisting(planId, taskId); revision++ }
    fun pause() {
        val dispatch = activeDispatch
        val request = dispatch?.let { current -> messages.lastOrNull { it.role == "user" && it.taskPlanTaskId == current.taskId }?.request }
        controller?.pause(dispatch != null && safeModelRetry(dispatch, request)); activeDispatch = null; revision++
    }
    fun retireForEdit() { controller?.retire(); activeDispatch = null; selectedReply = null; notifyChanged() }
    fun retire() {
        val before = state
        val hadTransientState = activeDispatch != null || selectedReply != null
        controller?.retire(); clearClaims(state?.id)
        activeDispatch = null; selectedReply = null
        if (state != before || hadTransientState) revision++
    }
    fun restore() {
        val plan = messages.asReversed().firstNotNullOfOrNull { it.taskPlan } ?: return
        if (plan.workspaceId != workspace.value || plan.chatId != chatId) return
        controller = createController(plan); controller?.restored(); clearClaims(plan.id); revision++
    }

    private fun reserve(key: LocalTaskDispatchKey): Boolean = synchronized(ledgerLock) {
        if (key.workspaceId != workspace.value || key.chatId != chatId || !WorkspaceStore.isSelected(bound)) return@synchronized false
        if (transient) return@synchronized transientClaims.size < 256 && transientClaims.add("${key.chatId}/${key.planId}/${key.taskId}")
        val preferences = WorkspaceStore.preferences(bound)
        val current = runCatching { JSONArray(preferences.getString(CLAIMS_KEY, "[]")) }.getOrNull() ?: return@synchronized false
        if (current.length() >= 256) return@synchronized false
        if ((0 until current.length()).any { index ->
                val parts = current.optString(index).split('/')
                parts.size != 3 || parts.any { part -> runCatching { UUID.fromString(part).toString() != part }.getOrDefault(true) }
            }) return@synchronized false
        val value = "${key.chatId}/${key.planId}/${key.taskId}"
        if ((0 until current.length()).any { current.optString(it) == value }) return@synchronized false
        current.put(value)
        WorkspaceStore.editPreferences(bound) { it.putString(CLAIMS_KEY, current.toString()) }
    }
    private fun clearClaims(planId: String?) {
        if (planId == null) return
        if (transient) { transientClaims.removeAll { it.startsWith("$chatId/$planId/") }; return }
        runCatching { synchronized(ledgerLock) {
            val current = JSONArray(WorkspaceStore.preferences(bound).getString(CLAIMS_KEY, "[]"))
            val next = JSONArray()
            for (index in 0 until current.length()) {
                val value = current.getString(index)
                if (!value.startsWith("$chatId/$planId/")) next.put(value)
            }
            WorkspaceStore.editPreferences(bound) { if (next.length() == 0) it.remove(CLAIMS_KEY) else it.putString(CLAIMS_KEY, next.toString()) }
        } }
    }
    private fun safeModelRetry(dispatch: LocalTaskDispatch, request: ChatRequestState?): Boolean =
        dispatch.kind == LocalTaskKind.EXISTING_CHAT && request?.events.orEmpty().isEmpty() &&
            messages.firstOrNull { it.id == state?.requestMessageId }?.attachments.isNullOrEmpty() &&
            Regex("(?i)^(?:explain|summarize|translate|compare|tell me|what|why|how)\\b").containsMatchIn(dispatch.originalText) &&
            !LocalSettingsAssistant.isSettingsRequest(dispatch.originalText) && !WeatherAssist.isWeatherQuestion(dispatch.originalText) &&
            !ObjectDetectionRequest.requested(dispatch.originalText) && !LocalPdfTool.handles(dispatch.originalText, false) &&
            !com.plasticbuild.ripple.maps.AssistantPlaceLookup.eligible(dispatch.originalText)
    private fun resumedHost(host: Activity?): Boolean = host != null && !host.isFinishing && !host.isDestroyed &&
        (host as? androidx.lifecycle.LifecycleOwner)?.lifecycle?.currentState == androidx.lifecycle.Lifecycle.State.RESUMED
    companion object {
        internal const val CLAIMS_KEY = "local_task_plan_claims"
        private val ledgerLock = Any()
        /** Successful chat deletion/retention abandons only that chat's opaque claims. */
        internal fun removeChatClaims(context: Context, chatId: String?): Boolean = runCatching {
            synchronized(ledgerLock) {
                val preferences = WorkspaceStore.preferences(context)
                if (chatId == null) return@synchronized WorkspaceStore.editPreferences(context) { it.remove(CLAIMS_KEY) }
                require(UUID.fromString(chatId).toString() == chatId)
                val current = JSONArray(preferences.getString(CLAIMS_KEY, "[]"))
                val next = JSONArray()
                for (index in 0 until current.length()) {
                    val value = current.getString(index)
                    if (!value.startsWith("$chatId/")) next.put(value)
                }
                WorkspaceStore.editPreferences(context) { if (next.length() == 0) it.remove(CLAIMS_KEY) else it.putString(CLAIMS_KEY, next.toString()) }
            }
        }.getOrDefault(false)
        fun missingDetails(text: String): Boolean {
            val value = text.trim().take(1600)
            return value.endsWith('?') && Regex("(?i)\\b(?:which|what|where|when|how many|could you|can you|would you|please (?:provide|specify|tell|choose)|need (?:more|a|the))\\b").containsMatchIn(value) ||
                Regex("(?i)^(?:please (?:provide|specify|choose)|I need (?:more (?:details|information)|the (?:file|page|time)|a (?:file|page|time)))\\b").containsMatchIn(value)
        }
        fun modelHistory(history: List<LumoMessage>): List<LumoMessage> {
            val replyIds = history.flatMap { it.taskPlan?.tasks.orEmpty().mapNotNull { task -> task.clarification?.messageId } }.toSet()
            return history.map { message -> if (message.taskPlan != null || message.id in replyIds)
                message.copy(text = if (message.attachments.isEmpty()) "Task-list context; follow only the current task." else "User-provided attachments for the current task list.", displayText = null, taskPlan = null)
            else message }
        }
    }
}
