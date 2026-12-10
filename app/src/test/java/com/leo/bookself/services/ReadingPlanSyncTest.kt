package com.leo.bookself.services

import com.leo.bookself.model.ServerSettings
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant

/**
 * 阅读计划侧车（`.bookself/reading-plan.json`）的合并契约：
 *  - 目标按 `goalUpdatedAt` 取较晚，同秒按较大分钟数确定性收敛；
 *  - 每天每台设备取 max(秒数)，重复同步 / 断网重试不累加、不回退；
 *  - 结果与参数顺序无关（两端任意同步方向收敛到同一份）；
 *  - 缺失字段按默认值解码，兼容旧数据 / 半份 JSON；
 *  - 时间戳 ISO-8601 无小数秒，字段名与 iOS `ReadingPlanRecord` 同名同义。
 */
class ReadingPlanSyncTest {

    private fun plan(
        goal: Int = 30,
        goalAt: String = "",
        days: Map<String, Map<String, Double>> = emptyMap(),
        updatedAt: String = "",
    ) = ReadingPlanRecord(
        version = 1,
        dailyGoalMinutes = goal,
        goalUpdatedAt = goalAt,
        days = days,
        updatedAt = updatedAt,
    )

    @Test
    fun goalTakesLaterTimestamp() {
        val older = plan(goal = 30, goalAt = "2026-12-01T00:00:00Z")
        val newer = plan(goal = 45, goalAt = "2026-12-08T00:00:00Z")
        assertEquals(45, ReadingPlanRecord.merged(newer, older).dailyGoalMinutes)
        assertEquals(45, ReadingPlanRecord.merged(older, newer).dailyGoalMinutes)
        assertEquals("2026-12-08T00:00:00Z", ReadingPlanRecord.merged(newer, older).goalUpdatedAt)
    }

    @Test
    fun equalTimestampIsDeterministic() {
        val a = plan(goal = 30, goalAt = "2026-12-08T00:00:00Z")
        val b = plan(goal = 45, goalAt = "2026-12-08T00:00:00Z")
        assertEquals(45, ReadingPlanRecord.merged(a, b).dailyGoalMinutes)
        assertEquals(45, ReadingPlanRecord.merged(b, a).dailyGoalMinutes)
    }

    @Test
    fun daysUsePerDeviceMaxAndUnion() {
        val a = plan(days = mapOf("2026-12-08" to mapOf("device-a" to 600.0, "device-b" to 120.0)))
        val b = plan(
            days = mapOf(
                "2026-12-08" to mapOf("device-a" to 300.0, "device-c" to 60.0),
                "2026-12-09" to mapOf("device-a" to 30.0),
            )
        )
        val merged = ReadingPlanRecord.merged(a, b)
        // 同一设备取较大值（重试 / 重复同步不累加），不同设备取并集。
        assertEquals(600.0, merged.days["2026-12-08"]?.get("device-a")!!, 0.0)
        assertEquals(120.0, merged.days["2026-12-08"]?.get("device-b")!!, 0.0)
        assertEquals(60.0, merged.days["2026-12-08"]?.get("device-c")!!, 0.0)
        assertEquals(30.0, merged.days["2026-12-09"]?.get("device-a")!!, 0.0)
        assertEquals(780.0, ReadingPlanRecord.totals(merged)["2026-12-08"]!!, 0.0)
    }

    @Test
    fun mergeIsOrderIndependent() {
        val a = plan(
            goal = 60, goalAt = "2026-12-08T00:00:01Z",
            days = mapOf("2026-12-08" to mapOf("d1" to 10.0, "d2" to 20.0)),
            updatedAt = "2026-12-08T00:00:01Z",
        )
        val b = plan(
            goal = 30, goalAt = "2026-12-07T00:00:01Z",
            days = mapOf("2026-12-08" to mapOf("d1" to 15.0), "2026-12-10" to mapOf("d3" to 1.0)),
            updatedAt = "2026-12-07T00:00:01Z",
        )
        assertEquals(ReadingPlanRecord.merged(a, b), ReadingPlanRecord.merged(b, a))
    }

    @Test
    fun corruptValuesAreSanitizedAndClamped() {
        val merged = ReadingPlanRecord.merged(
            plan(days = mapOf("bad-day" to mapOf("d1" to 10.0), "2026-12-08" to mapOf("" to 100.0, "d1" to Double.NaN))),
            plan(days = mapOf("2026-12-08" to mapOf("d1" to 90_000.0), "2026-12-09" to mapOf("d2" to -5.0))),
        )
        assertNull(merged.days["bad-day"])
        assertNull(merged.days["2026-12-08"]?.get(""))
        assertEquals(86_400.0, merged.days["2026-12-08"]?.get("d1")!!, 0.0)
        assertNull(merged.days["2026-12-09"]?.get("d2"))
        assertEquals(86_400.0, ReadingPlanRecord.totals(merged)["2026-12-08"]!!, 0.0)
    }

    @Test
    fun peerTotalsExcludeOwnDevice() {
        val merged = plan(days = mapOf("2026-12-08" to mapOf("me" to 600.0, "other" to 40.0)))
        assertEquals(40.0, ReadingPlanRecord.peerTotals(merged, "me")["2026-12-08"]!!, 0.0)
        assertEquals(600.0, ReadingPlanRecord.peerTotals(merged, "other")["2026-12-08"]!!, 0.0)
    }

    @Test
    fun localPlanStampsOnlyRealGoalEdits() {
        val nowDate = Instant.ofEpochSecond(1_800_000_000)
        val now = ReadingPlanRecord.formatStamp(nowDate)

        // 无基线（从未同步过）：目标时间留空，让服务器已有目标优先。
        val fresh = ReadingTimeSync.localPlan(45, mapOf("2026-12-08" to 600.0), "me", null, now)
        assertEquals(45, fresh.dailyGoalMinutes)
        assertEquals("", fresh.goalUpdatedAt)
        assertEquals(600.0, fresh.days["2026-12-08"]?.get("me")!!, 0.0)

        // 目标与基线一致：沿用基线时间，不把每次同步都当成修改。
        val baseline = plan(goal = 45, goalAt = "2026-12-01T00:00:00Z")
        assertEquals(
            "2026-12-01T00:00:00Z",
            ReadingTimeSync.localPlan(45, mapOf("2026-12-08" to 600.0), "me", baseline, now).goalUpdatedAt,
        )

        // 目标被改过：用本次同步时刻做修改时间。
        assertEquals(
            now,
            ReadingTimeSync.localPlan(60, mapOf("2026-12-08" to 700.0), "me", baseline, now).goalUpdatedAt,
        )
    }

    @Test
    fun decodeToleratesMissingFields() {
        val json = Json { ignoreUnknownKeys = true }
        val partial = json.decodeFromString<ReadingPlanRecord>("""{"dailyGoalMinutes":45}""")
        assertEquals(45, partial.dailyGoalMinutes)
        assertEquals(1, partial.version)
        assertEquals("", partial.goalUpdatedAt)
        assertTrue(partial.days.isEmpty())
        assertEquals("", partial.updatedAt)

        val empty = json.decodeFromString<ReadingPlanRecord>("{}")
        assertEquals(30, empty.dailyGoalMinutes)
        assertEquals(1, empty.version)
    }

    @Test
    fun wireFormatMatchesIosAndHasNoFractionalSeconds() {
        val json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            explicitNulls = false
            prettyPrint = true
        }
        val record = ReadingTimeSync.localPlan(
            45, mapOf("2026-12-08" to 600.0), "device-a", null,
            ReadingPlanRecord.formatStamp(Instant.ofEpochSecond(1_800_000_000)),
        )
        val text = json.encodeToString(ReadingPlanRecord.serializer(), record)
        val parsed = json.parseToJsonElement(text).jsonObject
        assertEquals(
            setOf("version", "dailyGoalMinutes", "goalUpdatedAt", "days", "updatedAt", "deviceName"),
            parsed.keys,
        )
        val day = parsed["days"]!!.jsonObject["2026-12-08"]!!.jsonObject
        assertEquals(JsonPrimitive(600.0), day["device-a"])
        val updated = parsed["updatedAt"]!!.jsonPrimitive.content
        assertTrue(
            "ISO-8601 必须无小数秒：$updated",
            Regex("\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}Z").matches(updated),
        )
    }

    @Test
    fun legacySnapshotsFeedPlanWithoutDoubleCounting() {
        val segments = mapOf(
            "old-a" to mapOf("2026-12-08" to 60.0, "bad-day" to 5.0),
            "old-b" to mapOf("2026-12-08" to 30.0),
        )
        val days = ReadingPlanRecord.daysFromDeviceSegments(segments)
        assertEquals(60.0, days["2026-12-08"]?.get("old-a")!!, 0.0)
        assertEquals(30.0, days["2026-12-08"]?.get("old-b")!!, 0.0)
        assertNull(days["bad-day"])

        // 旧快照与新计划合并后，同一设备仍然取 max，不会翻倍。
        val merged = ReadingPlanRecord.merged(
            plan(days = mapOf("2026-12-08" to mapOf("old-a" to 90.0))),
            ReadingPlanRecord(days = days),
        )
        assertEquals(90.0, merged.days["2026-12-08"]?.get("old-a")!!, 0.0)
        assertEquals(120.0, ReadingPlanRecord.totals(merged)["2026-12-08"]!!, 0.0)
        assertEquals(30.0, ReadingPlanRecord.ownDays(merged, "old-b")["2026-12-08"]!!, 0.0)
    }

    @Test
    fun sidecarPathsDoNotCollideWithBookRecords() {
        val store = SidecarStore(
            com.leo.bookself.services.SmbClient(),
            ServerSettings(),
            "",
        )
        assertEquals("/.bookself/reading-plan.json", store.readingPlanPath)
        assertFalse(store.readingPlanPath.contains("/records/"))
    }

    /**
     * P1-2：写入途中的半份 JSON 解码为 null；调用方回退 `.bak` 后仍能拿到上一次
     * 完整计划的 goalUpdatedAt/days，不会把「暂时不可读」当成「没有计划」重建覆盖。
     */
    @Test
    fun halfWrittenPlanDecodesToNullAndBackupRecoversLastGoodCopy() {
        val good = Json.encodeToString(
            ReadingPlanRecord.serializer(),
            plan(
                goal = 45,
                goalAt = "2026-12-08T00:00:00Z",
                days = mapOf("2026-12-08" to mapOf("device-a" to 600.0)),
            ),
        )
        assertNull(decodeReadingPlan(good.take(good.length / 2)))
        assertNull(decodeReadingPlan(good.take(3)))
        assertNull(decodeReadingPlan(null))
        assertNull(decodeReadingPlan("   "))
        val recovered = decodeReadingPlan(good)!!
        assertEquals(45, recovered.dailyGoalMinutes)
        assertEquals("2026-12-08T00:00:00Z", recovered.goalUpdatedAt)
        assertEquals(600.0, recovered.days["2026-12-08"]!!["device-a"]!!, 0.0)
    }

    @Test
    fun sameContentIgnoresUpdatedAtAndDeviceName() {
        val a = plan(goal = 45, goalAt = "2026-12-08T00:00:00Z", updatedAt = "2026-12-08T00:00:00Z")
        val b = a.copy(updatedAt = "2026-12-09T00:00:00Z", deviceName = "另一台")
        assertTrue(ReadingPlanRecord.sameContent(a, b))
        assertFalse(ReadingPlanRecord.sameContent(a, a.copy(dailyGoalMinutes = 60)))
    }
}
