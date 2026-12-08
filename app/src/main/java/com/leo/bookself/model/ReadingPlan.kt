package com.leo.bookself.model

import android.content.Context
import java.time.LocalDate
import java.util.UUID
import com.leo.bookself.services.SmbClient
import com.leo.bookself.services.ReadingTimeSync

/**
 * Daily reading goal + per-day accumulated minutes. Same keys as iOS:
 * `bookself.readingPlan.dailyGoalMinutes` and `bookself.readingPlan.<yyyy-MM-dd>`.
 */
class ReadingPlan(context: Context, private val currentSettings: () -> ServerSettings = { ServerSettings() }) {
    private val prefs = context.getSharedPreferences("bookself", Context.MODE_PRIVATE)

    var dailyGoalMinutes: Int
        get() = prefs.getInt(KEY_GOAL, 30)
        set(value) {
            prefs.edit().putInt(KEY_GOAL, value.coerceIn(5, 180)).apply()
        }

    fun secondsFor(date: LocalDate = LocalDate.now()): Long =
        (prefs.getLong("bookself.readingPlan.seconds.$date", 0).coerceIn(0, 86400) +
            peersFor(date, currentSettings())).coerceAtMost(86400)

    private fun peerPrefix(settings: ServerSettings): String =
        "bookself.readingTime.peerSeconds.${settings.serverURLText}|${SmbClient.normalizePath(settings.folderPath)}|"

    private fun peersFor(date: LocalDate, settings: ServerSettings): Long =
        if (settings.isConfigured) prefs.getLong(peerPrefix(settings) + date, 0).coerceIn(0, 86400) else 0

    suspend fun syncReadingTime(smb: SmbClient, settings: ServerSettings, password: String, isCurrent: () -> Boolean) {
        val id = prefs.getString("bookself.readingTime.deviceID", null) ?: UUID.randomUUID().toString().also {
            check(prefs.edit().putString("bookself.readingTime.deviceID", it).commit()) { "无法保存设备标识" }
        }
        val prefix = "bookself.readingPlan.seconds."
        val days = prefs.all.mapNotNull { (key, value) ->
            val day = key.removePrefix(prefix)
            if (!key.startsWith(prefix) || !ReadingTimeSync.dayPattern.matches(day) || value !is Number) null
            else day to ReadingTimeSync.sanitized(value.toDouble())
        }.toMap()
        val peers = ReadingTimeSync.run(smb, settings, password, id, days)
        if (!isCurrent()) return
        val peerPrefix = peerPrefix(settings)
        val edit = prefs.edit()
        prefs.all.keys.filter { it.startsWith(peerPrefix) }.forEach { edit.remove(it) }
        peers.forEach { (day, seconds) -> edit.putLong(peerPrefix + day, seconds.toLong()) }
        edit.apply()
    }

    fun minutesFor(date: LocalDate = LocalDate.now()): Int =
        (secondsFor(date) / 60).toInt()

    @Synchronized
    fun addSeconds(seconds: Long, date: LocalDate = LocalDate.now()) {
        if (seconds <= 0) return
        val key = "bookself.readingPlan.seconds.$date"
        prefs.edit().putLong(key, (prefs.getLong(key, 0).coerceIn(0, 86400) + seconds.coerceAtMost(86400)).coerceAtMost(86400)).apply()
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
