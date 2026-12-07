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
            prefs.edit().putInt(KEY_GOAL, value.coerceIn(5, 180)).apply()
        }

    fun secondsFor(date: LocalDate = LocalDate.now()): Long =
        prefs.getLong("bookself.readingPlan.seconds.$date", 0)

    fun minutesFor(date: LocalDate = LocalDate.now()): Int =
        (secondsFor(date) / 60).toInt()

    fun addSeconds(seconds: Long, date: LocalDate = LocalDate.now()) {
        if (seconds <= 0) return
        val key = "bookself.readingPlan.seconds.$date"
        prefs.edit().putLong(key, prefs.getLong(key, 0) + seconds).apply()
    }

    fun addMinutes(minutes: Int, date: LocalDate = LocalDate.now()) {
        addSeconds(minutes * 60L, date)
    }

    fun goalProgress(): Float {
        val goal = dailyGoalMinutes.coerceAtLeast(1)
        return (minutesFor().toFloat() / goal).coerceIn(0f, 1f)
    }

    companion object {
        private const val KEY_GOAL = "bookself.readingPlan.dailyGoalMinutes"
    }
}
