package com.plasticbuild.ripple

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Local routing only. Enabling this never creates work or downloads a model. */
object LocalFusion {
    private const val KEY = "local_ai_fusion"
    private const val PREFERRED = "local_ai_fusion_preferred_profile"
    private const val BONSAI_COORDINATOR = "local_ai_fusion_bonsai_coordinator"
    private val changes = MutableStateFlow(0L)
    val revision = changes.asStateFlow()
    fun enabled(context: Context) = context.getSharedPreferences("circle_custom", 0).getBoolean(KEY, false)
    /** Primary-with-fallback routing; no model, tool or online access is granted by this flag. */
    fun bonsaiCoordinatorEnabled(context: Context): Boolean = try {
        context.getSharedPreferences("circle_custom", 0).getBoolean(BONSAI_COORDINATOR, true)
    } catch (_: ClassCastException) { true }
    fun setBonsaiCoordinatorEnabled(context: Context, enabled: Boolean) {
        if (bonsaiCoordinatorEnabled(context) == enabled) return
        LocalVisionRuntime.stop(context)
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(BONSAI_COORDINATOR, enabled).apply()
        changes.value++
    }
    /** Null keeps automatic routing; preference never downloads or enables Fusion. */
    fun preferredProfileId(context: Context): String? {
        val saved = context.getSharedPreferences("circle_custom", 0).getString(PREFERRED, null)
        return LocalModelCatalog.migratedSelection(saved)?.takeIf { id -> LocalModelCatalog.profiles.any { it.id == id && it.automaticEligible } }
    }
    fun setPreferredProfile(context: Context, profileId: String?) {
        profileId?.let { require(LocalModelCatalog.requireProfile(it).automaticEligible) { "This model is manual-only." } }
        if (preferredProfileId(context) == profileId) return
        LocalVisionRuntime.stop(context)
        context.getSharedPreferences("circle_custom", 0).edit().apply {
            if (profileId == null) remove(PREFERRED) else putString(PREFERRED, profileId)
        }.apply()
        changes.value++
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        if (this.enabled(context) == enabled) return
        LocalVisionRuntime.stop(context)
        context.getSharedPreferences("circle_custom", 0).edit().putBoolean(KEY, enabled).apply()
        changes.value++
    }
}

enum class LocalModelTask(val label: String) {
    CHAT("chat"), VISION("photo chat"), COPY("text assistance"), TRANSLATE("translation assistance"),
    ANALYSIS("snapshot analysis"), MAINTENANCE("history maintenance")
}

internal data class LocalDeviceResources(
    val availableBytes: Long?, val lowMemory: Boolean, val charging: Boolean,
    val batteryPercent: Int?, val powerSave: Boolean, val thermalStatus: Int, val interactive: Boolean,
) {
    companion object {
        fun read(context: Context): LocalDeviceResources {
            val memory = runCatching { ActivityManager.MemoryInfo().also {
                requireNotNull(context.getSystemService(ActivityManager::class.java)).getMemoryInfo(it)
            } }.getOrNull()
            val power = context.getSystemService(PowerManager::class.java)
            val battery = runCatching { context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
            val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
            val status = battery?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            return LocalDeviceResources(
                memory?.availMem?.takeIf { it > 0 }, memory?.lowMemory ?: true,
                status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL,
                if (level >= 0 && scale > 0) (100L * level / scale).toInt().coerceIn(0, 100) else null,
                power?.isPowerSaveMode ?: false,
                if (Build.VERSION.SDK_INT >= 29) runCatching { power?.currentThermalStatus ?: 0 }.getOrDefault(0) else 0,
                power?.isInteractive ?: true,
            )
        }
    }
}

internal data class LocalFusionChoice(val profileId: String, val reason: String)
enum class LocalTextRequestNeed { TRIVIAL, EVERYDAY, KNOWLEDGE, COMPLEX }

/** Conservative admission estimates, not measured device-wide performance claims. */
internal object LocalFusionPolicy {
    private const val MIB = 1024L * 1024L
    // Includes headroom above the complete chat/vision file sizes for context,
    // recurrent state, vision activations and the app. Larger estimates await
    // actual device measurements; a fitting estimate is not an OOM guarantee.
    private val footprints = mapOf("quality" to 1600L * MIB, "bonsai2_4b_q2" to 3000L * MIB,
        "lfm3_vl_2b_q4" to 3400L * MIB, "qwen35_2b_q4" to 4000L * MIB, "lfm3_vl_2b_q8" to 4300L * MIB,
        "max_quality" to 5600L * MIB, "ultra_quality" to 6016L * MIB)
    /** Conservative same-worker text reserve: vision/projector bytes receive no credit. */
    fun requiredBytes(profileId: String, task: LocalModelTask, verifiedResidentProfileId: String? = null): Long? {
        // Ultra Efficient uses the exact smaller UD-IQ2_XXS text/F16 projector files,
        // plus 2.5 GiB for context, encoder activations and app headroom. This is a
        // separate package budget, not the old Q4_K_M photo operating point.
        val cold = when {
            profileId == "ultra_quality" && task == LocalModelTask.VISION -> 6784L * MIB
            // The 4B photo checks reached roughly9 GB resident memory on SM8750.
            // Reserve10 GiB before a photo load; preserve its separate text budget.
            profileId == "max_quality" && task == LocalModelTask.VISION -> 10240L * MIB
            else -> footprints[profileId] ?: return null
        }
        if (task != LocalModelTask.CHAT || profileId != verifiedResidentProfileId) return cold
        val profile = LocalModelCatalog.fusionCandidates.singleOrNull { it.id == profileId } ?: return cold
        val chatWeights = profile.files.first().size.coerceIn(0L, cold)
        return (cold - chatWeights).coerceIn(minOf(cold, 1024L * MIB), cold)
    }

    /** Only called after choose rejected this same snapshot; never records chat content. */
    fun rejection(installed: Set<String>, resources: LocalDeviceResources,
        task: LocalModelTask = LocalModelTask.CHAT, verifiedResidentProfileId: String? = null): LocalModelAdmissionRejection {
        val minimum = installed.mapNotNull { id -> requiredBytes(id, task, verifiedResidentProfileId)?.let { id to it } }
            .minByOrNull { it.second }
        val required = minimum?.second
        val reason = when {
            required == null -> LocalModelAdmissionRejection.Reason.NO_ELIGIBLE_PACKS
            resources.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE -> LocalModelAdmissionRejection.Reason.SEVERE_HEAT
            resources.availableBytes == null -> LocalModelAdmissionRejection.Reason.UNKNOWN_MEMORY
            resources.availableBytes < required -> LocalModelAdmissionRejection.Reason.INSUFFICIENT_MEMORY
            else -> LocalModelAdmissionRejection.Reason.UNAVAILABLE
        }
        return LocalModelAdmissionRejection(reason, installed.count(footprints::containsKey), resources.availableBytes,
            required, resources.thermalStatus, sameModelWarm = minimum?.let { (id, need) -> need < requireNotNull(footprints[id]) } == true)
    }

    private val smallestFirst = listOf("quality", "bonsai2_4b_q2", "lfm3_vl_2b_q4", "qwen35_2b_q4",
        "lfm3_vl_2b_q8", "max_quality", "ultra_quality")
    private val qualityFirst = smallestFirst.reversed()
    fun prefersSmallText(replyPolicy: LocalReplyPolicy?, primary: ChatProvider, destination: ChatProvider,
        phase: AssistantHelpPhase): Boolean = replyPolicy?.thinking == false &&
        primary == ChatProvider.LOCAL && destination == ChatProvider.LOCAL &&
        phase in setOf(AssistantHelpPhase.ANSWER, AssistantHelpPhase.FINAL)

    // This observes only the latest visible request, never assistant/history instructions.
    // It changes installed-model ordering, not prompts, tool authority or factual validity.
    fun isTrivialFirstTurn(history: List<LumoMessage>): Boolean {
        val turn = history.singleOrNull() ?: return false
        if (turn.role != "user" || turn.attachments.isNotEmpty() || SelectedTextSearch.isReference(turn)) return false
        val text = turn.displayText ?: return false
        return LocalTaskRouter.deterministic(text) != null
    }

    fun textRequestNeed(history: List<LumoMessage>, decision: AutomaticTaskDecision?): LocalTextRequestNeed {
        if (decision?.tier == AutomaticTaskTier.COMPLEX) return LocalTextRequestNeed.COMPLEX
        if (decision?.context?.let { it != AutomaticAppContext.NONE } == true ||
            history.any { it.attachments.isNotEmpty() || SelectedTextSearch.isReference(it) })
            return LocalTextRequestNeed.EVERYDAY
        val question = history.lastOrNull { it.role == "user" }?.displayText ?: return LocalTextRequestNeed.EVERYDAY
        var fenced = false
        val request = question.lineSequence().filter { line ->
            val start = line.trimStart()
            if (start.startsWith("```") || start.startsWith("~~~")) {
                fenced = !fenced
                false
            } else !fenced && !start.startsWith(">")
        }.joinToString(" ").trim()
        return if (knowledgeRequest.containsMatchIn(request)) LocalTextRequestNeed.KNOWLEDGE
            else LocalTextRequestNeed.EVERYDAY
    }

    private val knowledgeRequest = Regex(
        """^(?:(?:please|can you|could you|would you)\s+)?(?:explain\b|describe\b|compare\b|summarize\b|tell me (?:about|why|how)\b|give me (?:a |an )?(?:quick |brief )?(?:overview|summary)\b|(?:who|when|where|why)\b|what (?:is|are|was|were|causes?|caused|happens?|happened)\b|how (?:does|did|is|are|was|were)\b)""",
        RegexOption.IGNORE_CASE)

    /** A SIMPLE tasker hint must not bypass the visible request's model ordering. */
    fun taskerAnswerRoute(route: ResolvedLocalModel?, preferSmallForText: Boolean,
        need: LocalTextRequestNeed): ResolvedLocalModel? =
        route?.takeIf { !preferSmallForText || need == LocalTextRequestNeed.EVERYDAY }

    fun choose(installed: Set<String>, task: LocalModelTask, resources: LocalDeviceResources, preferredProfileId: String? = null,
        preferSmallForText: Boolean = false, textNeed: LocalTextRequestNeed = LocalTextRequestNeed.EVERYDAY,
        verifiedResidentProfileId: String? = null, preferResponsiveVision: Boolean = false,
        bonsaiPrimary: Boolean = false, performanceOrder: Lazy<List<String>> = lazyOf(emptyList()),
        excludedProfileIds: Set<String> = emptySet(), bonsaiNpuAvailable: Boolean = false): LocalFusionChoice? {
        // A very hot or critically low-memory device should retain existing local
        // OCR/results instead of attempting even its smallest optional AI model.
        if (resources.thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ||
            resources.availableBytes?.let { it < 512L * MIB } == true) return null
        val fits = installed.filter { id -> id !in excludedProfileIds }.filter { id ->
            val need = requiredBytes(id, task, verifiedResidentProfileId) ?: return@filter false
            resources.availableBytes?.let { it >= need } ?: (id == LocalModelCatalog.smallestProfile.id)
        }.toSet()
        if (fits.isEmpty()) return null
        val pressure = resources.lowMemory || resources.thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE
        if (pressure) return smallestFirst.firstOrNull(fits::contains)?.let {
            LocalFusionChoice(it, "Smaller installed model to reduce battery, heat or memory pressure")
        }
        val lowBattery = !resources.charging && resources.batteryPercent?.let { it <= 20 } == true
        val conservePower = resources.powerSave || lowBattery
        if (conservePower && bonsaiPrimary && bonsaiNpuAvailable &&
            task in setOf(LocalModelTask.CHAT, LocalModelTask.VISION) && "bonsai2_4b_q2" in fits)
            return LocalFusionChoice("bonsai2_4b_q2",
                "Bonsai 2 on its qualified NPU path instead of a smaller CPU-only pack at low battery")
        if (conservePower) return smallestFirst.firstOrNull(fits::contains)?.let {
            LocalFusionChoice(it, "Smaller installed model to reduce battery, heat or memory pressure")
        }
        if (preferredProfileId != null && preferredProfileId in fits) return LocalFusionChoice(preferredProfileId,
            "Preferred ${LocalModelCatalog.requireProfile(preferredProfileId).title} is installed and fits the available memory budget")
        val fallback = if (preferredProfileId != null) "Preferred pack unavailable or outside the memory budget. " else ""
        if (bonsaiPrimary && task in setOf(LocalModelTask.CHAT, LocalModelTask.VISION)) {
            val bonsai = "bonsai2_4b_q2"
            val alternatives = fits - bonsai
            val balanced = LocalModelCatalog.quality.id
            if (!bonsaiNpuAvailable && task == LocalModelTask.CHAT && preferSmallForText &&
                textNeed == LocalTextRequestNeed.TRIVIAL && balanced in alternatives) {
                return LocalFusionChoice(balanced, fallback + "Balanced for a simple first turn without Bonsai NPU access")
            }
            if (textNeed != LocalTextRequestNeed.COMPLEX && bonsai in fits)
                return LocalFusionChoice(bonsai, fallback + "Bonsai 2 primary for eligible Fusion requests")
            val measured = if (alternatives.isEmpty()) null else performanceOrder.value.firstOrNull { it in alternatives }
            val selected = measured ?: qualityFirst.firstOrNull { it in alternatives }
            if (selected != null) return LocalFusionChoice(selected, fallback +
                (if (measured != null) "Measured same-device fallback for complex Fusion chat"
                else "Resource-aware fallback for complex Fusion chat"))
            // With no alternative, Bonsai may still try rather than failing the request outright.
            if (bonsai in fits) return LocalFusionChoice(bonsai,
                fallback + "Bonsai 2 is the only installed fitting pack for this Fusion request")
        }
        if (preferSmallForText && task == LocalModelTask.TRANSLATE) {
            // This caller sends one strict all-ID screen-text batch. A matched
            // phone check accepted the retired standard 3B result while the two smaller
            // packs failed the batch output contract; its 2B successor now holds that slot.
            // This is task-specific evidence, not a general model ranking. Preserve preferences/pressure above.
            val order = listOf(LocalModelCatalog.qwen352b.id, LocalModelCatalog.quality.id,
                LocalModelCatalog.lfm3Vl2b.id) + smallestFirst
            val selected = order.firstOrNull(fits::contains)
            return selected?.let {
                LocalFusionChoice(it, fallback + "${LocalModelCatalog.requireProfile(it).title} for screen text translation")
            }
        }
        if (preferResponsiveVision && task == LocalModelTask.VISION && resources.interactive) {
            // Interactive captures should not select the largest fitting weights merely because RAM is free.
            // In one SM8750 check, 4B produced no answer in 95 seconds on CPU and hit its Vulkan deadline.
            // The 0.8B answer retained useful image detail; the retired 450M answer was only one word.
            // This is a conservative response/detail policy, not a universal model performance ranking.
            val order = listOf("quality", "lfm3_vl_2b_q4", "qwen35_2b_q4", "max_quality", "ultra_quality")
            return order.firstOrNull(fits::contains)?.let {
                LocalFusionChoice(it, fallback + "${LocalModelCatalog.requireProfile(it).title} for an interactive photo reply; larger packs remain selectable")
            }
        }
        if (preferSmallForText && task == LocalModelTask.CHAT && textNeed != LocalTextRequestNeed.COMPLEX) {
            // Balanced (quality, Qwen 0.8B) is the first factual/explanatory floor.
            // Missing/unsafe packs never cause downloads or defeat admission.
            val order = if (textNeed == LocalTextRequestNeed.KNOWLEDGE)
                smallestFirst.dropWhile { it != LocalModelCatalog.quality.id } else smallestFirst
            val selected = order.firstOrNull(fits::contains) ?: smallestFirst.firstOrNull(fits::contains)
            return selected?.let {
                val purpose = if (textNeed == LocalTextRequestNeed.KNOWLEDGE) "a factual or explanatory text request"
                    else "a concise text reply"
                LocalFusionChoice(it, fallback + "${LocalModelCatalog.requireProfile(it).title} for $purpose; Thinking mode is off")
            }
        }
        // Other work retains the existing capacity ordering.
        return qualityFirst.firstOrNull(fits::contains)?.let {
            val reason = if (resources.charging && !resources.interactive) "Charging and idle, with room for this model"
                else "${LocalModelCatalog.requireProfile(it).title} selected for ${task.label} within the available memory budget"
            LocalFusionChoice(it, fallback + reason)
        }
    }
}

data class ResolvedLocalModel(
    val profile: LocalModelProfile, val files: LocalModelFiles, val revision: String,
    val reason: String, val fusion: Boolean, val task: LocalModelTask,
)
