package com.plasticbuild.ripple

/** Request outcome, not an accuracy score. An unavailable refinement stays visible. */
internal data class LocusRefinement(val completedPasses: Int, val status: String) {
    init {
        require(when (status) {
            "full_frame" -> completedPasses == 1
            "refocused", "original_boundary" -> completedPasses == 2
            "expanded" -> completedPasses == 3
            "unsupported_refinement" -> completedPasses in 1..2
            else -> false
        })
    }
    val previewMessage: String get() = when (status) {
        "full_frame" -> "The original capture already supplied the full search context."
        "refocused" -> "Reviewed the draft area with surrounding context. Check the selection."
        "original_boundary" -> "The selection reaches an original image edge. Check for clipped content."
        "expanded" -> "Expanded the search context once. Check the selection before using it."
        else -> "Further refinement was unavailable. Showing the last completed selection; check it carefully."
    }
}
