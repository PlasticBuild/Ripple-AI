package com.plasticbuild.ripple

/** Reversible build scope; stored feature preferences are left intact. */
internal object CoreTestFeatures {
    const val documents = !BuildConfig.CORE_TEST_BUILD
    const val conversions = !BuildConfig.CORE_TEST_BUILD
    const val funModes = !BuildConfig.CORE_TEST_BUILD
}
