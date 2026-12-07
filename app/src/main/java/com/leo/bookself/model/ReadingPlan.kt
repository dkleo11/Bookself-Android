package com.leo.bookself.model

import android.content.Context
import java.time.LocalDate

/**
 * Daily reading goal + per-day accumulated minutes. Same keys as iOS:
 * `bookself.readingPlan.dailyGoalMinutes` and `bookself.readingPlan.<yyyy-MM-dd>`.
 */
class ReadingPlan(context: Context) {
    private val prefs = context.getSharedPreferences("bookself", Context.MODE_PRIVATE)

    var dailyGoalMinutes: Int
        get() = prefs.getInt(KEY_GOAL, 30)
        set(value) {
            prefs.edit().putInt(KEY_GOAL, value.coerceIn(5, 240)).apply()
        }

    fun minutesFor(date: LocalDate = LocalDate.now()): Int =
        prefs.getInt("bookself.readingPlan.${date}", 0)

    fun addMinutes(minutes: Int, date: LocalDate = LocalDate.now()) {
        if (minutes <= 0) return
        val key = "bookself.readingPlan.$date"
        prefs.edit().putInt(key, prefs.getInt(key, 0) + minutes).apply()
    }

    fun goalProgress(): Float {
        val goal = dailyGoalMinutes.coerceAtLeast(1)
        return (minutesFor().toFloat() / goal).coerceIn(0f, 1f)
    }

    companion object {
        private const val KEY_GOAL = "bookself.readingPlan.dailyGoalMinutes"
    }
}
