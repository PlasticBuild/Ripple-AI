package com.plasticbuild.ripple

import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/** Supplied only by the companion mounted-UI overlay's permanently revocable accepted-turn child. */
internal class AutomaticVulkanVisibleOwner(val turnId: Long, val conversation: LocalInferenceConversationOwner,
    val visibility: AutomaticVulkanUiLease) : AbstractCoroutineContextElement(Key) {
    val epoch: Long get() = visibility.epoch
    fun current(turn: Long, owner: LocalInferenceConversationOwner): Boolean =
        epoch > 0 && turnId == turn && conversation === owner && visibility.current()
    fun onRevoked(cancel: () -> Unit): AutoCloseable = visibility.onRevoked(cancel)
    companion object Key : CoroutineContext.Key<AutomaticVulkanVisibleOwner>
}

/** Execution admission only. A Vulkan availability response is not memory or speed qualification. */
internal object AutomaticVulkanQualification {
    data class Binding(val requestKey: String, val packagedJniSha256: String, val qualifiedJniSha256: String,
        val physicalProofSha256: String, val measuredAdditionalBytes: Long) {
        fun matches(key: String): Boolean = requestKey == key &&
            listOf(requestKey, packagedJniSha256, qualifiedJniSha256, physicalProofSha256)
                .all { it.matches(Regex("[a-f0-9]{64}")) } &&
            packagedJniSha256 == qualifiedJniSha256 && measuredAdditionalBytes > 0
    }

    /** No matching packaged-JNI/device/managed-request memory proof has been accepted.
     * Root must supply that actual binding after physical qualification. No user setting,
     * imported timing, native availability status, or synthetic test can enable this seam. */
    @Suppress("UNUSED_PARAMETER")
    fun current(requestKey: String): Binding? = null
}
