package com.plasticbuild.ripple

import java.nio.ByteBuffer

/** Loaded only by LocusWorkerService in :locus. UI availability never loads native code. */
@androidx.annotation.Keep
internal object LocusNative {
    fun available(): Boolean = BuildConfig.LOCUS_NATIVE_ENABLED
    fun loadLibrary() { check(available()) { "LOCUS is not included in this device build." }; System.loadLibrary("ripple_locus_android") }
    @JvmStatic external fun nativeCreate(): Long
    @JvmStatic external fun nativeLoad(handle: Long, requestId: Long, directory: String,
        manifestSha256: String, dtype: String, maxCheckpointBytes: Long)
    @JvmStatic external fun nativeGround(handle: Long, requestId: Long, captureGeneration: Long,
        width: Int, height: Int, rgb: ByteBuffer, expression: String): String
    @JvmStatic external fun nativeCancel(handle: Long, requestId: Long)
    @JvmStatic external fun nativeClose(handle: Long)
    /** Request control is registered before original/compiled verification and preprocessing open. */
    @JvmStatic external fun nativeCreateNpu(requestId:Long,generation:Long,remainingMillis:Long):Long
    @JvmStatic external fun nativeLoadNpu(handle:Long,requestId:Long,preparationDirectory:String,
        bundleManifestSha256:String,learnedFileSha256:String,maxPreparationBytes:Long,catalogId:String,compiledDirectory:String,
        evidenceDirectory:String,leaseOwner:LocusNpuCatalog.LeaseOwner)
    @JvmStatic external fun nativeGroundNpu(handle:Long,requestId:Long,generation:Long,width:Int,height:Int,
        rgb:ByteBuffer,expectedRgbSha256:String,expression:String):String
    @JvmStatic external fun nativeCancelNpu(handle:Long,requestId:Long,generation:Long)
    @JvmStatic external fun nativeCloseNpu(handle:Long)
}
