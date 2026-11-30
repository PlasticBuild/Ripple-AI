package com.plasticbuild.ripple.ui

/**
 * A drag may make a pager page inactive while it is still visible. Keep its last
 * complete status read in that case, but never reuse it after an unobserved period
 * or a model/storage change. Tickets prevent a canceled old read marking a new
 * invalidation as complete. Used only on the UI thread; the reader itself is locked.
 */
internal class GalleryCacheInvalidation {
    private var initialized = false
    private var previousVisible = false
    private var previousResumed = false
    private var previousActive = false
    private var previousAnalysis: Any? = null
    private var previousSnapshotId: String? = null
    private var previousDependencies: Any? = null
    private var generation = 0L
    private var checkedGeneration = -1L

    fun observe(active: Boolean, visible: Boolean, resumed: Boolean, analysis: Any?,
        snapshotId: String?, dependencies: Any?): Long {
        if (initialized && (
            previousVisible && !visible || previousResumed && !resumed ||
            previousDependencies != dependencies ||
            previousAnalysis != analysis && (!active || !previousActive) ||
            previousSnapshotId != null && previousSnapshotId != snapshotId
        )) generation++
        initialized = true
        previousVisible = visible
        previousResumed = resumed
        previousActive = active
        previousAnalysis = analysis
        previousSnapshotId = snapshotId
        previousDependencies = dependencies
        return generation
    }

    fun needsFullRead(ticket: Long): Boolean = checkedGeneration != ticket
    fun complete(ticket: Long) {
        if (ticket == generation) checkedGeneration = ticket
    }
}
