package io.factocity.sim

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.File

// ---------------------------------------------------------------------------
// 配置模型：只做「读 JSON → 纯数据」，不含任何仿真逻辑
// ---------------------------------------------------------------------------

data class Rect(val x: Int, val y: Int, val w: Int, val h: Int) {
    fun contains(cx: Int, cy: Int) = cx in x until (x + w) && cy in y until (y + h)
    fun cx() = x + w / 2
    fun cy() = y + h / 2
    fun cells(): List<Pair<Int, Int>> =
        (y until y + h).flatMap { cy -> (x until x + w).map { cx -> cx to cy } }
    override fun toString() = "[$x,$y,$w,$h]"
}

data class StationCfg(
    val id: String,
    val name: String,
    val kind: String,
    val rect: Rect,
    val workPos: Pair<Int, Int>,
    val auto: Boolean,
    val cycleTicks: Int,
    val inCap: Int,
    val outCap: Int,
    val requires: List<String>,
    val produces: List<String>,
    // WP-0 新增（契约 §15.1）；旧 config 缺字段时按契约默认值兜底
    val deactivateOnIn: Boolean = true,
    val lostTimeoutSec: Int = 300,
    val batchScanMin: Int = 2,
    val batchScanMax: Int = 5,
)

data class ObstacleCfg(val id: String, val rect: Rect, val blocksSight: Boolean)

/** 自定义纪年只做展示：sim_unix=0 ⇔ epochLabel 1年1月1日 00:00:00 */
data class CalendarCfg(val epochLabel: String = "幻想乡")

/** 厂区灭火器点位（pos 必须是可走格，放在对应工站附近的过道） */
data class ExtinguisherCfg(
    val id: String,
    val name: String,
    val pos: Pair<Int, Int>,
    val ownerId: String,
)

data class ZoneCfg(val id: String, val name: String, val rect: Rect, val outside: Boolean)

data class PersonCfg(
    val id: String,
    val name: String,
    val role: String,
    val job: String,
    val avatar: String,
    val traits: List<String>,
    val smoker: Boolean,
    val mentor: String?,
    val apprentice: String?,
    // WP-0 新增（契约 §15.2）；旧 config 缺字段时按契约默认值兜底
    val certifiedStations: List<String> = emptyList(),
    val batchHabit: Double = 0.3,
    val skipScanProb: Double = 0.0,
    val phantomProb: Double = 0.0,
    val defectProb: Double = 0.01,
    /** 社恐标签（cast.json）：报修不广播、不围观，自己小声去找 W05 */
    val shy: Boolean = false,
)

data class ShiftCfg(
    val start: Int,
    val morningEnd: Int,
    val afternoonStart: Int,
    val end: Int,
    val cleanupMinutes: Int,
    val smokeStart: Int,
    val smokeEnd: Int,
    val smokeDriftMinutes: Int,
    val meetingMinutes: Int,
)

data class SightCfg(val coneDeg: Int, val leadRange: Int, val safetyRange: Int, val detectProbPerSec: Double = 0.35)

class Config(
    val name: String,
    val gridW: Int,
    val gridH: Int,
    val cellM: Double,
    val shift: ShiftCfg,
    val zones: List<ZoneCfg>,
    val stations: List<StationCfg>,
    val obstacles: List<ObstacleCfg>,
    val leadRoute: List<Pair<Int, Int>>,
    val safetyRoute: List<Pair<Int, Int>>,
    val sight: SightCfg,
    val hotStartWip: Map<String, Int>,
    val people: List<PersonCfg>,
    val calendar: CalendarCfg = CalendarCfg(),
    val extinguishers: List<ExtinguisherCfg> = emptyList(),
    /** 物理扫码半径（格，Chebyshev）：操作人必须走到目标工站 work_pos 这么近才能扫码 */
    val scanReachCell: Double = 1.0,
) {
    fun zone(id: String): ZoneCfg? = zones.firstOrNull { it.id == id }
}

fun parseClock(s: String): Int {
    val p = s.trim().split(':')
    val h = p.getOrNull(0)?.toIntOrNull() ?: 0
    val m = p.getOrNull(1)?.toIntOrNull() ?: 0
    val sec = p.getOrNull(2)?.toIntOrNull() ?: 0
    return h * 3600 + m * 60 + sec
}

fun clockStr(secOfDay: Int): String {
    val s = ((secOfDay % 86400) + 86400) % 86400
    return String.format(java.util.Locale.ROOT, "%02d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
}

private val mapper = jacksonObjectMapper()

private fun JsonNode.rect(): Rect {
    val a = this
    return Rect(a[0].asInt(), a[1].asInt(), a[2].asInt(), a[3].asInt())
}

private fun JsonNode.strList(): List<String> = this.map { it.asText() }

private fun JsonNode.cell(): Pair<Int, Int> = this[0].asInt() to this[1].asInt()

fun loadConfig(configDir: File): Config {
    val fac = mapper.readTree(File(configDir, "factory.json"))
    val cast = mapper.readTree(File(configDir, "cast.json"))

    val grid = fac["meta"]["grid"]
    val sh = fac["shift"]
    val shift = ShiftCfg(
        start = parseClock(sh["start"].asText()),
        morningEnd = parseClock(sh["morning_end"].asText()),
        afternoonStart = parseClock(sh["afternoon_start"].asText()),
        end = parseClock(sh["end"].asText()),
        cleanupMinutes = sh["cleanup_minutes"].asInt(),
        smokeStart = parseClock(sh["smoking_window"]["start"].asText()),
        smokeEnd = parseClock(sh["smoking_window"]["end"].asText()),
        smokeDriftMinutes = sh["smoking_window"]["drift_minutes"].asInt(),
        meetingMinutes = sh["meeting_minutes"].asInt(),
    )

    val zones = fac["zones"].map { z ->
        ZoneCfg(
            id = z["id"].asText(),
            name = z["name"].asText(),
            rect = z["rect"].rect(),
            outside = z["outside"]?.asBoolean() ?: false,
        )
    }

    val stations = fac["stations"].map { s ->
        StationCfg(
            id = s["id"].asText(),
            name = s["name"].asText(),
            kind = s["kind"].asText(),
            rect = s["rect"].rect(),
            workPos = s["work_pos"].cell(),
            auto = s["auto"].asBoolean(),
            cycleTicks = s["cycle_ticks"].asInt(),
            inCap = s["in_cap"].asInt(),
            outCap = s["out_cap"].asInt(),
            requires = s["requires"].strList(),
            produces = s["produces"].strList(),
            deactivateOnIn = s["deactivate_on_in"]?.asBoolean() ?: true,
            lostTimeoutSec = s["lost_timeout_sec"]?.asInt() ?: 300,
            batchScanMin = s["batch_scan_min"]?.asInt() ?: 2,
            batchScanMax = s["batch_scan_max"]?.asInt() ?: 5,
        )
    }

    val obstacles = fac["obstacles"].map { o ->
        ObstacleCfg(o["id"].asText(), o["rect"].rect(), o["blocks_sight"].asBoolean())
    }

    val patrol = fac["patrol"]
    val leadRoute = patrol["lead_route"].map { it.cell() }
    val safetyRoute = patrol["safety_route"].map { it.cell() }
    val sight = fac["sight"]
    val sightCfg = SightCfg(
        coneDeg = sight["cone_deg"].asInt(),
        leadRange = sight["lead_range_cells"].asInt(),
        safetyRange = sight["safety_range_cells"].asInt(),
        detectProbPerSec = sight["detect_prob_per_sec"]?.asDouble() ?: 0.35,
    )

    val wip = fac["hot_start"]["wip"].fields().asSequence().associate { it.key to it.value.asInt() }

    val calendar = fac.get("calendar")?.let {
        CalendarCfg(epochLabel = it["epoch_label"]?.asText()?.takeIf { t -> t.isNotBlank() } ?: "幻想乡")
    } ?: CalendarCfg()
    val extinguishers = fac.get("extinguishers")?.takeIf { it.isArray }?.map { e ->
        ExtinguisherCfg(
            id = e["id"].asText(),
            name = e["name"].asText(),
            pos = e["pos"].cell(),
            ownerId = e["owner_id"]?.asText() ?: "W02",
        )
    } ?: emptyList()

    val people = cast["people"].map { p ->
        PersonCfg(
            id = p["id"].asText(),
            name = p["name"].asText(),
            role = p["role"].asText(),
            job = p["job"].asText(),
            avatar = p["avatar"]?.asText() ?: "",
            traits = p["traits"]?.strList() ?: emptyList(),
            smoker = p["smoker"]?.asBoolean() ?: false,
            mentor = p["mentor"]?.asText(),
            apprentice = p["apprentice"]?.asText(),
            certifiedStations = p["certified_stations"]?.strList() ?: emptyList(),
            batchHabit = p["batch_habit"]?.asDouble() ?: 0.3,
            skipScanProb = p["skip_scan_prob"]?.asDouble() ?: 0.0,
            phantomProb = p["phantom_prob"]?.asDouble() ?: 0.0,
            defectProb = p["defect_prob"]?.asDouble() ?: 0.01,
            shy = p["shy"]?.asBoolean() ?: false,
        )
    }

    return Config(
        name = fac["meta"]["name"].asText(),
        gridW = grid["w"].asInt(),
        gridH = grid["h"].asInt(),
        cellM = grid["cell_m"].asDouble(),
        shift = shift,
        zones = zones,
        stations = stations,
        obstacles = obstacles,
        leadRoute = leadRoute,
        safetyRoute = safetyRoute,
        sight = sightCfg,
        hotStartWip = wip,
        people = people,
        calendar = calendar,
        extinguishers = extinguishers,
        scanReachCell = fac["scan_reach_cell"]?.asDouble() ?: 1.0,
    )
}

/** 在若干候选位置里找 config 目录（允许从 simulator/ 或仓库根启动） */
fun findConfigDir(explicit: String?): File {
    val cands = buildList {
        explicit?.let { add(File(it)) }
        System.getenv("FACTOCITY_CONFIG")?.let { add(File(it)) }
        add(File("../config"))
        add(File("../../config"))
        add(File("config"))
        add(File("/home/xmb505/coding/factocity/config"))
    }
    for (c in cands) {
        if (File(c, "factory.json").isFile && File(c, "cast.json").isFile) return c
    }
    throw IllegalStateException("找不到 factory.json / cast.json，试过：" + cands.joinToString())
}
