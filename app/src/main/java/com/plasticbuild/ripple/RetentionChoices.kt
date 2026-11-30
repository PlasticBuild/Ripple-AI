package com.plasticbuild.ripple

/** Storage keeps 0 = forever for compatibility. Off is a separate saving policy. */
internal object RetentionChoices {
    const val OFF = -1
    const val FOREVER = 0
    val days = (1..15).toList() + listOf(20, 30, 45, 60, 90)
    val stops = listOf(OFF) + days + FOREVER
    fun validDays(value: Int) = value == FOREVER || value in days
    fun normalize(value: Int) = when {
        value == FOREVER -> FOREVER
        value < 0 -> 30
        else -> days.firstOrNull { it >= value } ?: 90
    }
    fun label(value: Int) = when (value) {
        OFF -> "Saving off"
        FOREVER -> "Keeps for ∞"
        1 -> "Keeps for 1 day"
        else -> "Keeps for $value days"
    }
    fun shorter(previous: Int, next: Int) = next > 0 && (previous == FOREVER || next < previous)
}
