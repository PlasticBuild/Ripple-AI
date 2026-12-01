package com.plasticbuild.ripple

/** Build/device capability and qualified release are separate from one image-budget trial. */
internal object DirectHexagonAvailability {
    fun available(enabled: Boolean = BuildConfig.DIRECT_HEXAGON_ENABLED,
        supportedDevice: Boolean = DirectHexagonRuntimePack.supportedDevice()): Boolean = enabled && supportedDevice
    fun operatingPointAllowed(debug: Boolean = BuildConfig.DEBUG,
        enabled: Boolean = BuildConfig.DIRECT_HEXAGON_ENABLED,
        qualified: Boolean = BuildConfig.DIRECT_HEXAGON_RELEASE_QUALIFIED): Boolean = enabled && (debug || qualified)
    fun visible(selected: Boolean, enabled: Boolean = BuildConfig.DIRECT_HEXAGON_ENABLED,
        supportedDevice: Boolean = DirectHexagonRuntimePack.supportedDevice()): Boolean = enabled && (supportedDevice || selected)
}
