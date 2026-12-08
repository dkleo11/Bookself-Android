package com.leo.bookself.services

import com.leo.bookself.model.ServerSettings
import com.hierynomus.mssmb2.SMBApiException
import com.hierynomus.mserref.NtStatus
import kotlinx.serialization.json.Json

internal object ReadingTimeSync {
    val dayPattern = Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}")

    fun sanitized(value: Double): Double = if (value.isFinite()) value.coerceIn(0.0, 86400.0) else 0.0

    fun totals(snapshots: Iterable<Map<String, Double>>): Map<String, Double> = buildMap {
        for (snapshot in snapshots) for ((day, seconds) in snapshot) {
            if (dayPattern.matches(day)) put(day, sanitized((get(day) ?: 0.0) + sanitized(seconds)))
        }
    }

    fun mergeDevice(previous: Map<String, Double>, current: Map<String, Double>): Map<String, Double> =
        (previous.keys + current.keys).filter(dayPattern::matches).associateWith { day ->
            maxOf(sanitized(previous[day] ?: 0.0), sanitized(current[day] ?: 0.0))
        }

    suspend fun run(smb: SmbClient, settings: ServerSettings, password: String, id: String, days: Map<String, Double>): Map<String, Double> {
        val directory = SmbClient.normalizePath(settings.folderPath + "/.bookself/reading-time-v1")
        smb.mkdirs(settings, password, directory)
        val name = "$id.json"
        val ownPath = "$directory/$name"
        val previous = try {
            Json.decodeFromString<Map<String, Double>>(smb.readFile(settings, password, ownPath).decodeToString())
        } catch (error: Exception) {
            val missing = generateSequence<Throwable>(error) { it.cause }.filterIsInstance<SMBApiException>().any {
                it.status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || it.status == NtStatus.STATUS_NO_SUCH_FILE
            }
            if (!missing) throw error
            emptyMap()
        }
        val snapshot = mergeDevice(previous, days)
        smb.writeFile(settings, password, ownPath, Json.encodeToString(snapshot).encodeToByteArray())
        return totals(smb.list(settings, password, directory).filter {
            !it.isDirectory && it.name != name && it.name.endsWith(".json")
        }.map { Json.decodeFromString<Map<String, Double>>(smb.readFile(settings, password, it.path).decodeToString()) })
    }
}
