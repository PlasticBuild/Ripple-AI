package com.plasticbuild.ripple

/** One admitted response spends a finite budget only while its last active app host is paused/stopped.
 * Expiry is irreversible even if a main-thread timer is delayed past foreground return.
 */
internal class BackgroundResponseLease(private val limitMillis: Long) {
    private var remainingMillis = limitMillis
    private var backgroundAt: Long? = null
    private var revoked = false

    init { require(limitMillis > 0) }

    @Synchronized fun active(now: Long): Boolean {
        require(now >= 0)
        if (revoked) return false
        if (backgroundAt?.let { (now - it).coerceAtLeast(0) >= remainingMillis } == true) revoked = true
        return !revoked
    }

    @Synchronized fun background(now: Long): Long? {
        if (!active(now)) return null
        if (backgroundAt == null) backgroundAt = now
        return remainingMillis - (now - requireNotNull(backgroundAt)).coerceAtLeast(0)
    }

    @Synchronized fun foreground(now: Long): Boolean {
        if (!active(now)) return false
        backgroundAt?.let { remainingMillis -= (now - it).coerceAtLeast(0) }
        backgroundAt = null
        return true
    }

    @Synchronized fun revoke() { revoked = true }
}
