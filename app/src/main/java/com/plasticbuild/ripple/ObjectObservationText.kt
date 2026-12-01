package com.plasticbuild.ripple

/** Small reference-only vocabulary. No scores, exact boxes, image bytes or arbitrary prose. */
internal object ObjectObservationText {
    // Corresponds to the bundled COCO label map; never read assets on the guard's hot path.
    val labels = ("person|bicycle|car|motorcycle|airplane|bus|train|truck|boat|traffic light|fire hydrant|" +
        "stop sign|parking meter|bench|bird|cat|dog|horse|sheep|cow|elephant|bear|zebra|giraffe|backpack|umbrella|" +
        "handbag|tie|suitcase|frisbee|skis|snowboard|sports ball|kite|baseball bat|baseball glove|skateboard|surfboard|" +
        "tennis racket|bottle|wine glass|cup|fork|knife|spoon|bowl|banana|apple|sandwich|orange|broccoli|carrot|hot dog|" +
        "pizza|donut|cake|chair|couch|potted plant|bed|dining table|toilet|tv|laptop|mouse|remote|keyboard|cell phone|" +
        "microwave|oven|toaster|sink|refrigerator|book|clock|vase|scissors|teddy bear|hair drier|toothbrush").split('|').toSet()
    private val positions = setOf("top-left", "top-center", "top-right", "center-left", "center",
        "center-right", "bottom-left", "bottom-center", "bottom-right")
    private val sentence = Regex("Possible (.+) near the (.+)\\.")
    private const val EMPTY = "No supported object suggestions are available."
    private const val MAX_RESULTS = 25
    private const val MAX_TEXT = 2_000

    /** A detector miss is absence of evidence, not extra instructions for ordinary vision chat. */
    fun hasUsableSuggestions(boxes: List<ObjectDetectionBox>): Boolean = summary(boxes) != EMPTY

    fun summary(boxes: List<ObjectDetectionBox>): String = boxes.take(MAX_RESULTS).mapNotNull { box ->
        if (box.label !in labels || !box.confidence.isFinite() || box.confidence !in .5f..1f ||
            listOf(box.left, box.top, box.right, box.bottom).any { !it.isFinite() || it !in 0f..1f } ||
            box.left >= box.right || box.top >= box.bottom) return@mapNotNull null
        val x = (box.left + box.right) / 2f
        val y = (box.top + box.bottom) / 2f
        val horizontal = if (x < 1f / 3f) "left" else if (x > 2f / 3f) "right" else "center"
        val vertical = if (y < 1f / 3f) "top" else if (y > 2f / 3f) "bottom" else "center"
        val position = if (vertical == "center" && horizontal == "center") "center" else "$vertical-$horizontal"
        "Possible ${box.label} near the $position."
    }.joinToString("\n").ifEmpty { EMPTY }

    /** The output guard exempts this exact bounded grammar, never general prose or guidance. */
    fun isReferenceData(value: String): Boolean {
        if (value == EMPTY) return true
        if (value.isEmpty() || value.length > MAX_TEXT) return false
        val lines = value.split('\n')
        return lines.size in 1..MAX_RESULTS && lines.all { line ->
            val match = sentence.matchEntire(line)
            match != null && match.groupValues[1] in labels && match.groupValues[2] in positions
        }
    }
}
