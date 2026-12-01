package com.plasticbuild.ripple.ui

/**
 * A restored collection filter only survives while its collection is still
 * present in the loaded library. SnapshotStore.entries publishes an empty
 * list until the first refresh lands, so an empty library means "not yet
 * loaded" rather than "the collection is gone"; a filter restored across
 * process death must survive that initial window. Once any entry is loaded,
 * a filter naming a collection that no longer exists (renamed away or its
 * final item removed) is cleared, so the gallery can never sit apparently
 * empty with no valid selected chip.
 */
internal fun reconcileGalleryCollection(active: String?, entriesLoaded: Boolean, names: List<String>): String? =
    if (active != null && entriesLoaded && active !in names) null else active
