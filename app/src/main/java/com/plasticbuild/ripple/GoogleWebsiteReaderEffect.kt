package com.plasticbuild.ripple

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import kotlinx.coroutines.delay

/** Same finite page-opening wait; cancellation or a newer view must make the old wait inert. */
internal suspend fun awaitGoogleWebsiteView(
    stillMissing: () -> Boolean,
    unavailable: () -> Unit,
    wait: suspend () -> Unit = { delay(45_000L) },
) {
    wait()
    if (stillMissing()) unavailable()
}

/**
 * The reader owns the view that supplied its effect key. AndroidView can publish a
 * new view while composition is being applied, before this coroutine starts. A
 * late read of that mutable holder would let the old null-key effect borrow the
 * new view and cancel its accepted message when the new key is recomposed.
 */
@Composable
internal fun <T : Any> GoogleWebsiteReaderEffect(
    view: T?,
    vararg ownerKeys: Any?,
    read: suspend (T?) -> Unit,
) {
    LaunchedEffect(view, *ownerKeys) { read(view) }
}
