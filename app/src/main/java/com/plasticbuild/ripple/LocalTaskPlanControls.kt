package com.plasticbuild.ripple

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** UI callbacks select only the current plan/task; they never launch an intent themselves. */
@Composable internal fun LocalTaskPlanControls(
    plan: LocalTaskPlan,
    messages: (String) -> String?,
    onContinue: (String) -> Unit,
    onSelectReply: (String, String) -> Unit,
    onRetry: (String, String) -> Unit,
    onSkip: (String, String) -> Unit,
    onCancelRemaining: (String) -> Unit,
) {
    Card(Modifier.fillMaxWidth().testTag("multi-task-plan")) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Task list", style = MaterialTheme.typography.titleSmall)
            plan.tasks.forEachIndexed { index, task ->
                Column(Modifier.fillMaxWidth().testTag("multi-task-plan-task-$index")) {
                    Text("${index + 1}. ${task.original.text(messages) ?: "Request unavailable"}")
                    Text(status(task.status), style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier.testTag("multi-task-plan-status-$index"))
                    task.detail?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                    Column {
                        if (task.status == LocalTaskStatus.NEEDS_ANSWER) TextButton(
                            onClick = { onSelectReply(plan.id, task.id) },
                            modifier = Modifier.testTag("multi-task-plan-reply-$index")) { Text("Reply to this task") }
                        if (task.retryable) TextButton(onClick = { onRetry(plan.id, task.id) },
                            modifier = Modifier.testTag("multi-task-plan-retry-$index")) { Text("Retry this task") }
                        if (task.status in setOf(LocalTaskStatus.NEEDS_ANSWER, LocalTaskStatus.FAILED,
                                LocalTaskStatus.REVIEW_REQUIRED, LocalTaskStatus.PAUSED)) TextButton(
                            onClick = { onSkip(plan.id, task.id) },
                            modifier = Modifier.testTag("multi-task-plan-skip-$index")) { Text("Skip this task") }
                    }
                }
            }
            val next = plan.tasks.firstOrNull { it.status !in setOf(LocalTaskStatus.ANSWERED, LocalTaskStatus.DONE,
                LocalTaskStatus.SENT_TO_CLOCK, LocalTaskStatus.CANCELLED) }
            if ((plan.awaitingForegroundAfter != null || plan.paused) && next?.status == LocalTaskStatus.PENDING)
                TextButton(onClick = { onContinue(plan.id) }, modifier = Modifier.testTag("multi-task-plan-continue")) {
                    Text("Continue remaining tasks")
                }
            if (plan.tasks.any { it.status !in setOf(LocalTaskStatus.ANSWERED, LocalTaskStatus.DONE,
                    LocalTaskStatus.SENT_TO_CLOCK, LocalTaskStatus.CANCELLED) }) {
                TextButton(onClick = { onCancelRemaining(plan.id) }, modifier = Modifier.testTag("multi-task-plan-cancel")) {
                    Text("Cancel remaining tasks")
                }
                Text("Canceling the list does not remove alarms or timers already sent to Clock.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
}

private fun status(value: LocalTaskStatus): String = when (value) {
    LocalTaskStatus.PENDING -> "Pending"
    LocalTaskStatus.RUNNING -> "Working"
    LocalTaskStatus.DISPATCHING -> "Sending to Clock"
    LocalTaskStatus.NEEDS_ANSWER -> "Needs an answer"
    LocalTaskStatus.SENT_TO_CLOCK -> "Sent to Clock — check there"
    LocalTaskStatus.ANSWERED -> "Answered"
    LocalTaskStatus.DONE -> "Done"
    LocalTaskStatus.FAILED -> "Failed"
    LocalTaskStatus.PAUSED -> "Paused"
    LocalTaskStatus.REVIEW_REQUIRED -> "Check Clock — not replayed"
    LocalTaskStatus.CANCELLED -> "Skipped or canceled"
}

internal object MultiRequestPlanPreferences {
    const val KEY = "local_multi_request_plans"
    fun enabled(context: android.content.Context): Boolean = WorkspaceStore.base(context)
        .getSharedPreferences("circle_custom", android.content.Context.MODE_PRIVATE).getBoolean(KEY, true)
}

/** Settings placement is supplied by HomeApp; this explicitly requested feature defaults ON. */
@Composable internal fun MultiRequestPlansSettingsControls(onEnabledChanged: (Boolean) -> Unit) {
    val context = LocalContext.current
    val preferences = remember(context) { WorkspaceStore.base(context)
        .getSharedPreferences("circle_custom", android.content.Context.MODE_PRIVATE) }
    var enabled by remember(preferences) { mutableStateOf(preferences.getBoolean(MultiRequestPlanPreferences.KEY, true)) }
    var failure by remember { mutableStateOf(false) }
    Column {
        Row(Modifier.fillMaxWidth()) {
            Checkbox(checked = enabled, onCheckedChange = { next ->
                val saved = preferences.edit().putBoolean(MultiRequestPlanPreferences.KEY, next).commit()
                failure = !saved
                if (saved) { enabled = next; onEnabledChanged(next) }
            }, modifier = Modifier.testTag("multi-request-plans-enabled"))
            Column {
                Text("Multi-request plans")
                Text("Follow a clear list of Local AI requests in order and ask for missing details.",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
        if (failure) Text("This setting couldn't be saved. Try again.")
    }
}
