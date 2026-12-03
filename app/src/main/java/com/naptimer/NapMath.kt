package com.naptimer

object NapMath {
    const val MIN_MINUTES = 1
    const val MAX_MINUTES = 45
    const val DEFAULT_MINUTES = 20
    const val SPAN_MINUTES = MAX_MINUTES - MIN_MINUTES

    fun clampMinutes(minutes: Int): Int = minutes.coerceIn(MIN_MINUTES, MAX_MINUTES)

    fun remainingMillis(endMillis: Long, nowMillis: Long): Long =
        (endMillis - nowMillis).coerceAtLeast(0L)
}
