package io.factocity.sim

import java.util.Locale
import java.util.PriorityQueue
import java.util.Random

// ---------------------------------------------------------------------------
// JSON 小工具（手写序列化：字段名完全按契约，不引反射/注解）
// ---------------------------------------------------------------------------

object J {
    fun esc(s: String): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) when (c) {
            '"' -> sb.append("\\\"")
            '\\' -> sb.append("\\\\")
            '\n' -> sb.append("\\n")
            '\r' -> sb.append("\\r")
            '\t' -> sb.append("\\t")
            else -> if (c < ' ') sb.append(String.format(Locale.ROOT, "\\u%04x", c.code)) else sb.append(c)
        }
        return sb.toString()
    }

    fun num(d: Double): String = String.format(Locale.ROOT, "%.3f", d)

    fun n2(d: Double): String = String.format(Locale.ROOT, "%.2f", d)
}

// ---------------------------------------------------------------------------
// 网格：可走性只看障碍物占格；blocks_sight 只影响视野
// ---------------------------------------------------------------------------

class Grid(val w: Int, val h: Int, private val walk: BooleanArray, private val sightBlocked: BooleanArray) {
    fun inBounds(x: Int, y: Int) = x in 0 until w && y in 0 until h
    fun walkable(x: Int, y: Int) = inBounds(x, y) && walk[y * w + x]
    fun sightOk(x: Int, y: Int) = !inBounds(x, y) || !sightBlocked[y * w + x]

    fun walkableCells(): List<Pair<Int, Int>> =
        (0 until h).flatMap { y -> (0 until w).map { x -> x to y } }.filter { walkable(it.first, it.second) }

    companion object {
        fun from(cfg: Config): Grid {
            val n = cfg.gridW * cfg.gridH
            val walk = BooleanArray(n) { true }
            val sight = BooleanArray(n) { false }
            for (o in cfg.obstacles) {
                for (cy in o.rect.y until o.rect.y + o.rect.h) {
                    for (cx in o.rect.x until o.rect.x + o.rect.w) {
                        if (cx in 0 until cfg.gridW && cy in 0 until cfg.gridH) {
                            walk[cy * cfg.gridW + cx] = false
                            if (o.blocksSight) sight[cy * cfg.gridW + cx] = true
                        }
                    }
                }
            }
            return Grid(cfg.gridW, cfg.gridH, walk, sight)
        }
    }
}

// ---------------------------------------------------------------------------
// A*：8 邻接，斜走不许穿墙角；其他人不当障碍（允许擦肩）
// ---------------------------------------------------------------------------

object AStar {
    private val DX = intArrayOf(1, -1, 0, 0, 1, 1, -1, -1)
    private val DY = intArrayOf(0, 0, 1, -1, 1, -1, 1, -1)
    private const val SQ2 = 1.41421356f

    fun find(g: Grid, sx: Int, sy: Int, gx: Int, gy: Int): List<Pair<Int, Int>>? {
        if (!g.walkable(sx, sy) || !g.walkable(gx, gy)) return null
        if (sx == gx && sy == gy) return emptyList()
        val n = g.w * g.h
        val gScore = FloatArray(n) { Float.MAX_VALUE }
        val came = IntArray(n) { -1 }
        val closed = BooleanArray(n)
        val start = sy * g.w + sx
        val goal = gy * g.w + gx
        gScore[start] = 0f
        fun h(x: Int, y: Int): Float {
            val dx = kotlin.math.abs(x - gx).toFloat()
            val dy = kotlin.math.abs(y - gy).toFloat()
            return (dx + dy) + (SQ2 - 2f) * kotlin.math.min(dx, dy)
        }
        class Item(val idx: Int, val f: Float)
        val open = PriorityQueue<Item>(compareBy { it.f })
        open.add(Item(start, h(sx, sy)))
        while (open.isNotEmpty()) {
            val cur = open.poll()
            if (cur.idx == goal) break
            if (closed[cur.idx]) continue
            closed[cur.idx] = true
            val cx = cur.idx % g.w
            val cy = cur.idx / g.w
            for (k in 0 until 8) {
                val nx = cx + DX[k]
                val ny = cy + DY[k]
                if (!g.walkable(nx, ny)) continue
                val diag = k >= 4
                if (diag && (!g.walkable(cx + DX[k], cy) || !g.walkable(cx, cy + DY[k]))) continue
                val ni = ny * g.w + nx
                if (closed[ni]) continue
                val step = if (diag) SQ2 else 1f
                val ng = gScore[cur.idx] + step
                if (ng < gScore[ni]) {
                    gScore[ni] = ng
                    came[ni] = cur.idx
                    open.add(Item(ni, ng + h(nx, ny)))
                }
            }
        }
        if (came[goal] == -1 && start != goal) return null
        val out = ArrayList<Pair<Int, Int>>()
        var p = goal
        while (p != start && p != -1) {
            out.add((p % g.w) to (p / g.w))
            p = came[p]
        }
        out.reverse()
        return out
    }
}

// ---------------------------------------------------------------------------
// 工站运行时
// ---------------------------------------------------------------------------

class StationSim(val cfg: StationCfg) {
    val id get() = cfg.id
    val inBuf = LinkedHashMap<String, Int>()
    val outBuf = LinkedHashMap<String, Int>()
    var state = "IDLE"
    var progress = 0.0
    var cycling = false
    var holdOutput = false
    var operator: String? = null
    var lastBlockedReason = ""
    var producedBy = 0L

    val reservedOut = HashMap<String, Int>()
    fun countReserved(t: String) = reservedOut[t] ?: 0
    val outBlockingTotal get() = outTotal + reservedOut.values.sum()

    val inTotal get() = inBuf.values.sum()
    val outTotal get() = outBuf.values.sum()

    fun countIn(t: String) = inBuf[t] ?: 0
    fun countOut(t: String) = outBuf[t] ?: 0

    fun addIn(t: String, n: Int = 1) {
        inBuf[t] = countIn(t) + n
    }

    fun addOut(t: String, n: Int = 1) {
        outBuf[t] = countOut(t) + n
    }
}

/**
 * 转料任务：零件从上游出料口搬到下游入料口。
 * 必须由搬运工实际走过去取、再走过去送，前端按 x/y 画小方块（跟随搬运工）。
 */
private const val MAX_CARRY = 4

class TransferJob(
    val sn: Long,
    val type: String,
    val from: String,
    val to: String,
    var phase: String,           // waiting=等搬运工 / toSrc=去取 / toDst=送过去
    var x: Double,
    var y: Double,
    var carrier: WorkerAgent? = null,
    var age: Double = 0.0,
    var dwellUntil: Double = 0.0,
)

// ---------------------------------------------------------------------------
// 小人
// ---------------------------------------------------------------------------

class WorkerAgent(val cfg: PersonCfg, val index: Int) {
    var x = 0.0
    var y = 0.0
    var facing = 90.0
    var intent = "work"
    var exec = "waiting"
    var bubble: String? = null
    var stationId: String? = null
    var absent = false
    var gateLogged = false
    var noSlackUntil = -1e9
    var toiletGenuine = false
    var huntTarget: WorkerAgent? = null
    var mood: String? = null
    var moodUntil = -1e9
    var lastToiletAt = -1e9
    val carryJobs: MutableList<TransferJob> = mutableListOf()
    var speed = 1.15
    var patrolRoute: List<Pair<Int, Int>> = emptyList()
    var patrolIdx = 0

    val path = ArrayDeque<Pair<Int, Int>>()
    var goalCell: Pair<Int, Int>? = null

    // 临时意图（摸鱼/厕所/抽烟）
    var overrideIntent: String? = null
    var overrideUntil = 0
    var overrideTarget: Pair<Int, Int>? = null

    // 吸烟漂移：计划时刻（当天秒），实际触发后置 done
    var smokePlanned = 0
    var smokeDone = false

    val tags = ArrayList<String>()

    fun at(cell: Pair<Int, Int>): Boolean =
        kotlin.math.abs(x - (cell.first + 0.5)) < 0.6 && kotlin.math.abs(y - (cell.second + 0.5)) < 0.6
}

private data class Desired(
    val intent: String,
    val target: Pair<Int, Int>?,
    val stationId: String?,
    val bubble: String?,
)

// ---------------------------------------------------------------------------
// 世界：一个 tick = 1 模拟秒（speed N ⇒ 每 tick 推进 N 秒）
// ---------------------------------------------------------------------------

class World(val cfg: Config, seed: Long = 20261127L) {
    val grid: Grid = Grid.from(cfg)
    val rnd = Random(seed)
    val stations: List<StationSim> = cfg.stations.map { StationSim(it) }
    val workers: MutableList<WorkerAgent> = ArrayList()

    var tick = 0L
    var simSec = 0.0        // 当天秒（0..86399），Double 以支持 20Hz 的 0.5s 步长
    var speed = 1
    var paused = false
    var produced = 0L
    var scrapped = 0L
    var caught = 0
    var pretendCount = 0
    var conflicts = 0

    val feed = ArrayDeque<MutableMap<String, String>>()

    /** JSONL 落盘回调（每行一个 JSON 对象） */
    var onLine: ((String) -> Unit)? = null

    /** latest 全量快照（SSE 用 StateFlow 天然「只留最新帧」） */
    private var lastFrame: String? = null

    private var lastKeyframeSec = -1.0
    private var didShiftStart = false
    private var didMeeting = false
    private var didCleanup = false
    private var didShiftEnd = false

    /** 每个工站的状态转移（边沿触发事件用） */
    private val prevStationState = HashMap<String, String>()
    private val stateStreak = HashMap<String, Int>()
    private val stateLastSeen = HashMap<String, String>()
    private val slackSpots: List<Pair<Int, Int>>
    private val gate: Pair<Int, Int>
    private var pendingBootWip: List<Pair<String, Int>> = emptyList()
    private val jobs = ArrayList<TransferJob>()
    private var partSeq = 0L
    private var carriers: List<WorkerAgent> = emptyList()
    private val posts = HashMap<String, Pair<Int, Int>>()

    init {
        // 工位排班（Phase A 硬编码：10 个工站 ← 16 人；auto 站不需要人）
        val staffing = mapOf(
            "ST01" to listOf("W11", "W18"),          // 博丽灵梦(门卫兼仓管)、娜兹玲(盘点)
            "ST03" to listOf("W05"),                 // 河城荷取
            "ST04" to listOf("W14", "W13", "W15", "W12"),   // 铃仙、天子、露米娅、芙兰朵露
            "ST06" to listOf("W09"),                 // 魂魄妖梦
            "ST07" to listOf("W19", "W17"),          // 因幡帝、橙
            "ST08" to listOf("W10", "W27", "W26", "W25"), // 幽幽子、慧音+两实习生
            "ST09" to listOf("W23", "W07"),          // 古明地觉、咲夜
            "ST10" to listOf("W22"),                 // 藤原妹红
        )
        val byId = staffing.entries.flatMap { e -> e.value.map { it to e.key } }.toMap()

        for ((i, p) in cfg.people.withIndex()) {
            val w = WorkerAgent(p, i)
            val role = p.role
            // 班前在厂门（南门禁）外排队，8:00 才进厂
            w.x = 18.5 + (i % 4) * 1.0
            w.y = 22.5 + ((i / 4) % 2) * 1.0
            w.speed = 1.05 + rnd.nextDouble() * 0.35
            when {
                role == "lead" -> w.patrolRoute = cfg.leadRoute.map { snapWalkable(it) }
                role == "safety" -> w.patrolRoute = cfg.safetyRoute.map { snapWalkable(it) }
                role == "boss" -> w.patrolRoute = cfg.leadRoute.map { snapWalkable(it) }   // 厂长也巡线
                
                else -> w.stationId = byId[p.id]
            }
            if (p.smoker) {
                w.tags.add("smoker")
                // 计划抽烟时刻 = 窗口起点 + 0..drift 分钟
                w.smokePlanned = cfg.shift.smokeStart + rnd.nextInt(kotlin.math.min(cfg.shift.smokeDriftMinutes, 5) * 60 + 1)
            }
            if (p.role == "intern") w.tags.add("intern")
            if (p.mentor != null) w.tags.add("mentee")
            workers.add(w)
        }
        // 没排工位的人（厂长/所长/自动化/记者/门卫/闲人）各有责任区，在自己那片晃，
        // 不再统一站到早会区当路障
        val helperPosts = mapOf(
            "W03" to (24 to 8),    // 八意永琳·工艺院所长：车间北通道
            "W04" to (16 to 16),   // 蕾米莉亚·厂长：车间中通道
            "W06" to (28 to 6),    // 魔理沙·自动化：ST05 一带
            "W08" to (33 to 8),    // 帕秋莉·配方：ST05 边上
            "W11" to (19 to 20),   // 博丽灵梦：门禁内侧
            "W16" to (19 to 22),   // 红美铃·门卫：门禁外
            "W20" to (20 to 12),   // 射命丸文·厂报：到处跑（取随机点）
            "W24" to (14 to 12),   // 古明地恋：无意识乱走
        )
        for ((id, cell) in helperPosts) posts[id] = cell

        // 内部物流：有「搬运/跑腿/找料」职责的人负责转料
        carriers = workers.filter { w ->
            !w.absent && (w.cfg.job.contains("搬运") || w.cfg.job.contains("跑腿") ||
                w.cfg.job.contains("找料") || w.cfg.job.contains("后勤"))
        }

        // 今日缺勤：W21 蓬莱山辉夜（NEET）——给 /state 一个真实 absent
        // 缺勤的人不进厂：挪到厂区外（x<0），前端不画，避免像路障杵在中间
        workers.firstOrNull { it.cfg.id == "W21" }?.let {
            it.absent = true
            val dorm = cfg.zone("Z_DORM")?.rect
            if (dorm != null) {
                it.x = dorm.x + dorm.w / 2.0
                it.y = dorm.y + dorm.h / 2.0
            } else {
                it.x = -3.0
                it.y = 16.5
            }
        }

        // 厂门：南侧围栏开口（x18..21, y21）
        val gz = cfg.zone("Z_GATE")?.rect
        gate = if (gz != null) (gz.cx()) to (gz.cy()) else (19 to 21)
        val walkables = grid.walkableCells()
        val water = cfg.zone("Z_WATER")!!.rect
        val hide = listOf(9 to 9, 14 to 9, 25 to 9, 30 to 9, 5 to 20, 20 to 20)
        // 休息室=吸烟室：不抽烟的也去那儿蹭，但只有吸烟时段放行（见 maybeRandomOverride）
        // 所以厂内的「休息区」不再作为聚集摸鱼点，只剩厕所/饮水机/车间死角这种零散躲点
        slackSpots = (water.cells().toList() + hide)
            .filter { grid.walkable(it.first, it.second) }
            .ifEmpty { walkables.take(8) }

        // 热启动 WIP：按 requires 把在制品塞到下游工站
        val wipEvents = ArrayList<Pair<String, Int>>()
        for ((part, n) in cfg.hotStartWip) {
            val target = stations.firstOrNull { s -> s.cfg.requires.contains(part) }
                ?: stations.firstOrNull { s -> s.cfg.produces.contains(part) }
            if (target != null) {
                val room = (target.cfg.inCap - target.inTotal).coerceAtLeast(0)
                val put = n.coerceAtMost(room)
                if (put > 0) target.addIn(part, put)
                wipEvents.add(part to put)
            }
        }
        simSec = (cfg.shift.start - 300).toDouble() // 07:55 开机，留出进厂时间
        if (simSec < 0) simSec += 86400

        pendingBootWip = wipEvents
        pushFeed("SYS", "开班热启动 WIP ${wipEvents.sumOf { it.second }} 件")
    }

    /** 必须在 onLine 挂上之后调用，否则首条 wip_partial 会丢 */
    fun emitBootEvents() {
        emitEvent("wip_partial", "stage" to "hot_start", "buffered" to pendingBootWip.sumOf { it.second },
            "detail" to pendingBootWip.joinToString(",") { "${it.first}=${it.second}" })
    }

    fun tod(): Int = (((simSec % 86400) + 86400) % 86400).toInt()

    // ---------------------------------------------------------------- 事件

    fun emitEvent(type: String, vararg kv: Pair<String, Any?>) {
        val sb = StringBuilder(160)
        sb.append("{\"t\":\"").append(clockStr(tod()))
        sb.append("\",\"tick\":").append(tick)
        sb.append(",\"kind\":\"event\",\"type\":\"").append(J.esc(type)).append('"')
        for ((k, v) in kv) {
            if (v == null) continue
            sb.append(",\"").append(k).append("\":")
            when (v) {
                is Number, is Boolean -> sb.append(v.toString())
                else -> sb.append('"').append(J.esc(v.toString())).append('"')
            }
        }
        sb.append('}')
        onLine?.invoke(sb.toString())
    }

    fun pushFeed(who: String, text: String) {
        // 播报里不显示工号：换成 [职位]名字，SYS 保持原样
        val display = if (who == "SYS") who else workers.firstOrNull { it.cfg.id == who }
            ?.let { "[${it.cfg.job}]${it.cfg.name}" } ?: who
        feed.addLast(mutableMapOf("t" to clockStr(tod()), "who" to display, "text" to text))
        while (feed.size > 60) feed.removeFirst()
    }

    // ---------------------------------------------------------------- 主循环

    fun step(dtSec: Double) {
        if (dtSec <= 0) return
        simSec += dtSec
        tick += 1

        handleSchedule()
        for (w in workers) updateWorker(w, dtSec)
        for (s in stations) stepStation(s, dtSec)
        tryCatchSlackers(dtSec)
        // 记录每站「无人值守」开始时刻（查岗要等空岗满 90 秒）
        for (st in stations) {
            if (st.state == "UNATTENDED") unattendedSince.getOrPut(st.id) { simSec }
            else unattendedSince.remove(st.id)
        }
        tryScoldCongested(dtSec)
        tryQuestionUpstream(dtSec)
        updateHunts(dtSec)
        updateTransfers(dtSec)
        emitStationEvents()
        writeFrame()
    }

    private fun handleSchedule() {
        val t = tod()
        val sh = cfg.shift
        if (!didShiftStart && t >= sh.start) {
            didShiftStart = true
            emitEvent("shift_start", "shift" to "day", "people" to workers.count { !it.absent })
            pushFeed("SYS", "08:00 打卡上工，${workers.count { !it.absent }} 人到岗（W21 缺勤）")
        }
        if (!didMeeting && t >= sh.start + sh.meetingMinutes * 60) {
            didMeeting = true
            emitEvent("meeting", "minutes" to sh.meetingMinutes, "where" to "Z_MEET")
            pushFeed("W01", "早会散了，各回工位")
        }
        if (!didCleanup && t >= sh.end - sh.cleanupMinutes * 60) {
            didCleanup = true
            emitEvent("cleanup", "minutes" to sh.cleanupMinutes, "eff" to 0.5)
            pushFeed("W01", "${clockStr(sh.end - sh.cleanupMinutes * 60).take(5)} 开始打扫，效率降一半")
        }
        if (!didShiftEnd && t >= sh.end) {
            didShiftEnd = true
            emitEvent("shift_end", "produced" to produced, "wip" to wipTotal())
            pushFeed("SYS", "17:30 下班，今日产出 $produced 台")
        }
    }

    // ---------------------------------------------------------------- 小人

    private fun inWindow(now: Int, from: Int, to: Int): Boolean {
        // 处理跨零点（本项目不跨，但保持安全）
        return if (from <= to) now >= from && now < to else now >= from || now < to
    }

    private fun updateWorker(w: WorkerAgent, dt: Double) {
        val t = tod()
        val sh = cfg.shift
        val d = decide(w, t, dt)

        if (w.mood != null && simSec >= w.moodUntil) w.mood = null
        w.intent = d.intent
        // stationId 是工位归属（排班），不随临时意图清空；d.stationId 只用于渲染
        if (d.intent == "work" && d.stationId != null) w.stationId = d.stationId
        w.bubble = d.bubble

        if (w.absent) {
            w.exec = "waiting"
            return
        }
        if (d.target != null) moveTo(w, d.target, dt)

        val atTarget = d.target != null && w.at(d.target)
        w.exec = when {
            d.target == null -> "waiting"
            !atTarget -> "walking"
            d.intent == "work" && d.stationId == null -> "busy" // 巡逻/待命
            d.intent == "absent" -> "waiting"
            else -> "busy"
        }
        if (w.intent == "off_shift" && atTarget) {
            w.exec = "waiting"
            if (!w.gateLogged) {
                w.gateLogged = true
                emitEvent("gate_pass", "worker" to w.cfg.id, "gate" to "south", "action" to "out")
                pushFeed(w.cfg.id, "刷卡出厂")
            }
        }
    }

    private fun decide(w: WorkerAgent, t: Int, dt: Double): Desired {
        val sh = cfg.shift
        if (w.absent) return Desired("absent", null, null, null)

        // 0. 手里有料 → 先去取/送，别的一律靠后（一趟可带多件）
        val cj = w.carryJobs.firstOrNull()
        if (cj != null) {
            val cell = if (cj.phase == "toSrc") dockCell(cj.from) else dockCell(cj.to)
            val n = w.carryJobs.size
            val label = if (cj.phase == "toDst") "送料到 ${cj.to}${if (n > 1) " ×$n" else ""}"
            else "去 ${cj.from} 取料"
            return Desired("carry", cell, null, label)
        }

        // 0.5 有目标就去揪人（领导发现岗位没人 → 直奔厕所/吸烟室/早会区）
        val hunt = w.huntTarget
        if (hunt != null) {
            return Desired("work", ((hunt.x.toInt()).coerceAtLeast(0)) to ((hunt.y.toInt()).coerceAtLeast(0)), null, "去揪人")
        }

        // 1. 午休：先食堂吃饭（40 分钟），再回宿舍睡午觉
        if (inWindow(t, sh.morningEnd, sh.afternoonStart)) {
            val napStart = sh.morningEnd + 40 * 60
            return if (t < napStart)
                Desired("lunch", spread(cfg.zone("Z_CANTEEN")?.rect ?: cfg.zone("Z_MEET")!!.rect, w.index), null, "吃饭")
            else
                Desired("lunch", spread(cfg.zone("Z_DORM")?.rect ?: cfg.zone("Z_MEET")!!.rect, w.index), null, "午睡")
        }
        // 2. 早会（8:00–8:10）
        if (inWindow(t, sh.start, sh.start + sh.meetingMinutes * 60))
            return Desired("meeting", spread(cfg.zone("Z_MEET")!!.rect, w.index), null, null)
        // 3. 夜间（下班后到次日进厂前）：刷卡 → 吃晚饭 → 回宿舍 → 睡觉
        val preShiftStart = sh.start - 30 * 60      // 提前 30 分钟到门禁排队
        if (t >= sh.end || t < preShiftStart) {
            if (!w.gateLogged) {
                val g = cfg.zone("Z_GATE")?.rect
                val slot = if (g != null) spread(g, w.index) else gate
                w.gateLogged = true
                return Desired("off_shift", slot, null, "下班")
            }
            val nightMin = ((t - sh.end + 86400) % 86400) / 60   // 下班后过了多少分钟
            return when {
                nightMin < 60 -> Desired("off_shift", randomInZone("Z_CANTEEN", w.index), null, "食堂吃饭")
                nightMin < 120 -> if (w.index % 10 < 3)
                    Desired("off_shift", randomRoam(w.index), null, "厂区遛弯")
                else Desired("off_shift", randomInZone("Z_DORM", w.index), null, "宿舍闲聊")
                nightMin < 240 -> Desired("off_shift", randomInZone("Z_DORM", w.index), null, "宿舍闲聊")
                else -> {
                    // 22:00 以后熄灯睡觉：各自床位，不再乱走
                    val dorm = cfg.zone("Z_DORM")?.rect
                    if (dorm != null) Desired("off_shift", spread(dorm, w.index), null, "睡觉")
                    else Desired("off_shift", gate, null, "睡觉")
                }
            }
        }

        // 4. 吸烟：到点触发（带漂移），持续 3 分钟
        if (w.cfg.smoker && !w.smokeDone && t >= w.smokePlanned && t < sh.smokeStart + 3600) {
            w.smokeDone = true
            w.overrideIntent = "smoke"
            w.overrideUntil = t + 180
            w.overrideTarget = spread(cfg.zone("Z_SMOKE")!!.rect, w.index)
            emitEvent(
                "smoke_drift", "worker" to w.cfg.id,
                "planned" to clockStr(w.smokePlanned).take(5), "actual" to clockStr(t).take(5),
                "drift_min" to (t - w.smokePlanned) / 60,
            )
            pushFeed(w.cfg.id, "溜去抽烟（计划 ${clockStr(w.smokePlanned).take(5)}，实际 ${clockStr(t).take(5)}）")
        }
        // 5. 临时意图（摸鱼/厕所）
        maybeRandomOverride(w, t, sh, dt)
        val ov = w.overrideIntent
        if (ov != null && t < w.overrideUntil) {
            return Desired(ov, w.overrideTarget, if (ov == "work") w.stationId else null, when (ov) {
                "toilet" -> "去厕所"
                "slack" -> "摸鱼中"
                "smoke" -> "抽烟"
                else -> null
            })
        }
        if (ov != null) {
            w.overrideIntent = null
            w.overrideTarget = null
        }
        // 6. 上工
        if (t >= sh.start) {
            if (w.patrolRoute.isNotEmpty() && onDutyNow() && !w.absent) {
                val cur = w.patrolRoute[w.patrolIdx % w.patrolRoute.size]
                val near = kotlin.math.hypot(w.x - (cur.first + 0.5), w.y - (cur.second + 0.5)) < 1.2
                if (near) w.patrolIdx = (w.patrolIdx + 1) % w.patrolRoute.size
                return Desired("work", w.patrolRoute[w.patrolIdx % w.patrolRoute.size], null, "巡视")
            }
            val sid = w.stationId
            if (sid != null) {
                val st = stations.firstOrNull { it.id == sid }
                if (st != null) {
                    val base = offsetCell(st.cfg.workPos, w.index)
                    val bubble = if (t >= sh.end - sh.cleanupMinutes * 60) "打扫" else null
                    return Desired("work", base, sid, bubble)
                }
            }
            // 没排岗的人：在自己责任区附近晃（不再集中站成一排「待命」）
            val post = posts[w.cfg.id] ?: (16 to 16)
            return Desired("work", wanderNear(post, w.index), null, null)
        }
        // 7. 开班前 30 分钟：到门禁排队进厂（更早的时间已经在夜里睡觉了）
        if (w.patrolRoute.isNotEmpty()) return Desired("work", w.patrolRoute[0], null, "进厂")
        val sid = w.stationId
        val st = sid?.let { id -> stations.firstOrNull { it.id == id } }
        return Desired("work", st?.cfg?.workPos ?: gate, sid, "进厂")
    }

    // ---------------------------------------------------------------- 班长/安全员/厂长抓摸鱼

    /** 车间监督者：班组长、安全员、厂长 */
    private fun isSupervisor(w: WorkerAgent) =
        w.cfg.role == "lead" || w.cfg.role == "safety" || w.cfg.role == "boss"

    private fun sightRange(w: WorkerAgent): Double = when (w.cfg.role) {
        "safety" -> cfg.sight.safetyRange.toDouble()
        else -> cfg.sight.leadRange.toDouble()
    }

    /** 扇形视野 + 遮挡：目标在朝向 ±cone/2 内、距离够近、中间没有挡视线的机器/墙 */
    private fun canSee(sup: WorkerAgent, w: WorkerAgent): Boolean {
        val dx = w.x - sup.x
        val dy = w.y - sup.y
        val dist = kotlin.math.sqrt(dx * dx + dy * dy)
        if (dist > sightRange(sup) || dist < 0.05) return false
        val ang = Math.toDegrees(kotlin.math.atan2(dy, dx))
        val diff = ((ang - sup.facing) % 360.0 + 540.0) % 360.0 - 180.0
        if (kotlin.math.abs(diff) > cfg.sight.coneDeg / 2.0) return false
        return lineOfSight(sup.x, sup.y, w.x, w.y)
    }

    private fun lineOfSight(x0: Double, y0: Double, x1: Double, y1: Double): Boolean {
        val dx = x1 - x0
        val dy = y1 - y0
        val steps = (kotlin.math.max(kotlin.math.abs(dx), kotlin.math.abs(dy)) * 4).toInt().coerceIn(1, 400)
        for (i in 1 until steps) {
            val t = i.toDouble() / steps
            if (!grid.sightOk((x0 + dx * t).toInt(), (y0 + dy * t).toInt())) return false
        }
        return true
    }

    private fun tryCatchSlackers(dt: Double) {
        if (dt <= 0.0 || !onDutyNow()) return
        val sups = workers.filter { isSupervisor(it) }
        if (sups.isEmpty()) return
        for (sup in sups) {
            for (w in workers) {
                if (w === sup || w.intent != "slack") continue
                if (!canSee(sup, w)) continue
                // 摸鱼的人瞄到巡查会立刻装忙（比被抓更容易先反应过来）
                val pReact = (2.4 * dt).coerceIn(0.0, 1.0)
                val pCatch = (cfg.sight.detectProbPerSec * dt).coerceIn(0.0, 1.0)
                val roll = rnd.nextDouble()
                if (roll < pReact) {
                    pretendWork(sup, w)
                    continue
                }
                if (roll >= pReact + pCatch) continue
                catchSlacker(sup, w)
            }
        }
    }

    private val scoldCooldown = HashMap<String, Double>()

    /** 巡查看到工站堵料/堆成山，会当场吼这个站的负责人 */
    /** 上班时段才有监督（下班后视野关闭，不抓人也不吼） */
    private fun onDutyNow(): Boolean {
        val t = tod()
        val sh = cfg.shift
        if (t < sh.start || t >= sh.end) return false
        if (inWindow(t, sh.morningEnd, sh.afternoonStart)) return false
        return true
    }

    /** 领导查岗：岗位没人/人在厕所或吸烟室 → 亲自跑过去揪人 */
    private fun updateHunts(dt: Double) {
        if (!onDutyNow()) {
            for (w in workers) w.huntTarget = null
            return
        }
        // ① 发起追捕
        for (sup in workers) {
            if (!isSupervisor(sup) || sup.huntTarget != null) continue
            val lastHunt = lastHuntAt[sup.cfg.id] ?: -1e9
            if (simSec - lastHunt < 900) continue                // 单个领导 15 分钟最多查一次
            if (simSec - lastGlobalHunt < 360) continue          // 全厂至少隔 6 分钟
            if (rnd.nextDouble() >= (0.005 * dt).coerceIn(0.0, 1.0)) continue
            val missing = stations.firstOrNull { st ->
                st.state == "UNATTENDED" && st.cfg.requires.isNotEmpty() &&
                    simSec - (unattendedSince[st.id] ?: simSec) > 90   // 空岗超 90 秒才算
            } ?: continue
            val op = workers.firstOrNull { it.stationId == missing.id && !it.absent } ?: continue
            if (op.intent != "slack" && op.intent != "toilet") continue
            sup.huntTarget = op
            sup.mood = "🔍"
            sup.moodUntil = simSec + 120
            lastHuntAt[sup.cfg.id] = simSec
            lastGlobalHunt = simSec
            emitEvent("hunt_start", "by" to sup.cfg.id, "worker" to op.cfg.id, "station" to missing.id, "where" to op.intent)
            pushFeed(sup.cfg.id, "${missing.cfg.name} 没人了，去找 ${op.cfg.name}（${if (op.intent == "toilet") "厕所" else "摸鱼"}）")
        }
        // ② 到达现场处理
        for (sup in workers) {
            val t = sup.huntTarget ?: continue
            val near = kotlin.math.hypot(sup.x - t.x, sup.y - t.y) < 1.5
            if (!near) continue
            if (t.intent == "toilet" && t.toiletGenuine) {
                emitEvent("toilet_real", "by" to sup.cfg.id, "worker" to t.cfg.id)
                pushFeed(sup.cfg.id, "在厕所碰到 ${t.cfg.name}，真在上，只能算了")
            } else {
                t.overrideIntent = null
                t.overrideUntil = 0
                t.overrideTarget = null
                t.goalCell = null
                t.bubble = "被揪回产线"
                t.noSlackUntil = simSec + 3600
                emitEvent("dragged_back", "by" to sup.cfg.id, "worker" to t.cfg.id, "from" to (if (t.intent == "toilet") "toilet" else "slack"))
                pushFeed(sup.cfg.id, "把 ${t.cfg.name} ${if (t.intent == "toilet") "从厕所" else "从角落"}揪回产线")
            }
            sup.huntTarget = null
            sup.bubble = null
        }
    }

    private val questionedCooldown = HashMap<String, Double>()
    private val lastHuntAt = HashMap<String, Double>()
    private val unattendedSince = HashMap<String, Double>()
    private var lastGlobalHunt = -1e9

    /** 高层（厂长/工艺院所长）看到工站断料，会去问上游工站「在搞鸡毛」 */
    /** 缺料时先判责任：物流没拉 / 在途 / 源头没货 / 上游人在摸鱼 / 上游正常被硬催 */
    private fun tryQuestionUpstream(dt: Double) {
        if (dt <= 0.0 || !onDutyNow()) return
        val execs = workers.filter { it.cfg.role == "boss" || it.cfg.job.contains("所长") }
        if (execs.isEmpty()) return
        for (ex in execs) {
            for (st in stations) {
                if (st.state != "STARVED") continue
                val lacking = st.cfg.requires.filter { st.countIn(it) <= 0 }
                if (lacking.isEmpty()) continue
                val donor = stations.firstOrNull { d ->
                    d !== st && lacking.any { d.cfg.produces.contains(it) }
                } ?: continue
                val last = questionedCooldown[st.id] ?: -1e9
                if (simSec - last < 300) continue
                val c = dockCell(st.id)
                if (!canSeePoint(ex, c.first + 0.5, c.second + 0.5)) continue
                if (rnd.nextDouble() >= (0.5 * dt).coerceIn(0.0, 1.0)) continue
                questionedCooldown[st.id] = simSec
                ex.mood = "🤬"
                ex.moodUntil = simSec + 25

                val type = lacking.first()
                val hasStock = donor.countOut(type) > 0
                val inFlight = inFlightTo(st.id, type)
                val donorOp = donor.operator?.let { id -> workers.firstOrNull { it.cfg.id == id } }
                val opLazy = donorOp != null && (donorOp.intent == "slack" || donorOp.intent == "toilet")
                val blame = when {
                    hasStock && inFlight == 0 -> "物流"
                    hasStock -> "在途"
                    donor.state == "STARVED" -> "源头"
                    opLazy -> "上游人"
                    else -> "硬催"
                }
                if (blame != "在途") emitEvent(
                    "blame", "by" to ex.cfg.id, "station" to st.id, "donor" to donor.id,
                    "lacking" to type, "blame" to blame,
                )
                when (blame) {
                    "物流" -> {
                        val carrier = carriers.firstOrNull { it.carryJobs.isEmpty() && !it.absent }
                        if (carrier != null) {
                            carrier.noSlackUntil = simSec + 3600
                            pushFeed(ex.cfg.id, "${donor.cfg.name} 堆着货没人拉，冲 ${carrier.cfg.name} 吼：怎么还不送？下游都饿死了")
                        }
                    }
                    "在途" -> { /* 货已经在路上，不播报，避免刷屏 */ }
                    "源头" -> pushFeed(ex.cfg.id, "${st.cfg.name} 断料，一路追到源头也没货，回头催来料")
                    "上游人" -> {
                        val op = donorOp!!
                        op.bubble = "被问话了"
                        op.noSlackUntil = simSec + 3600
                        pushFeed(ex.cfg.id, "冲 ${donor.cfg.name} 问：${op.cfg.name} 你死哪去了？下游都断料了")
                    }
                    else -> if (rnd.nextDouble() < 0.2) {
                        pushFeed(ex.cfg.id, "${st.cfg.name} 断料，硬催一句 ${donor.cfg.name}：快点，后面都等着呢")
                    }
                }
            }
        }
    }

    private fun tryScoldCongested(dt: Double) {
        if (dt <= 0.0 || !onDutyNow()) return
        val t = tod()
        val sups = workers.filter { isSupervisor(it) }
        if (sups.isEmpty()) return
        for (sup in sups) {
            for (st in stations) {
                val congested = st.state == "BLOCKED" ||
                    st.outTotal >= st.cfg.outCap ||
                    st.inTotal >= st.cfg.inCap * 2
                if (!congested) continue
                val last = scoldCooldown[st.id] ?: -1e9
                if (simSec - last < 180) continue
                val c = dockCell(st.id)
                if (!canSeePoint(sup, c.first + 0.5, c.second + 0.5)) continue
                if (rnd.nextDouble() >= (0.5 * dt).coerceIn(0.0, 1.0)) continue
                scoldCooldown[st.id] = simSec
                sup.mood = if (sup.cfg.role == "boss") "🤬" else "😤"
                sup.moodUntil = simSec + 25
                val op = st.operator?.let { id -> workers.firstOrNull { it.cfg.id == id } }
                val who = op?.cfg?.name ?: "人"
                emitEvent(
                    "station_scolded", "by" to sup.cfg.id, "station" to st.id,
                    "operator" to st.operator, "out" to st.outTotal, "state" to st.state,
                )
                if (op != null) {
                    pushFeed(sup.cfg.id, "冲 ${st.cfg.name} 吼：$who 你死哪去了？堆成山了！")
                    op.bubble = "被骂了"
                    op.noSlackUntil = simSec + 3600
                    op.overrideIntent = null
                    op.overrideUntil = 0
                    // 手里的料不能凭空消失：让它先送完/送回，下一趟再去干活
                } else {
                    pushFeed(sup.cfg.id, "冲 ${st.cfg.name} 吼：人呢？这站没人管？")
                }
            }
        }
    }

    /** 点是否在监督者视野里（扇形 + 遮挡） */
    private fun canSeePoint(sup: WorkerAgent, x: Double, y: Double): Boolean {
        val dx = x - sup.x
        val dy = y - sup.y
        val dist = kotlin.math.sqrt(dx * dx + dy * dy)
        if (dist > sightRange(sup) * 1.5) return false   // 货堆得高，老远就看见
        val ang = Math.toDegrees(kotlin.math.atan2(dy, dx))
        val diff = ((ang - sup.facing) % 360.0 + 540.0) % 360.0 - 180.0
        if (kotlin.math.abs(diff) > cfg.sight.coneDeg * 0.65) return false
        return lineOfSight(sup.x, sup.y, x, y)
    }

    /** 看到巡查过来，立刻装作在干活：清掉摸鱼意图回自己工位，气泡「假装干活」 */
    private fun pretendWork(sup: WorkerAgent, w: WorkerAgent) {
        emitEvent("pretend_work", "by" to sup.cfg.id, "worker" to w.cfg.id, "role" to sup.cfg.role)
        pushFeed(w.cfg.id, "瞥见 ${sup.cfg.name}，立马低头装忙")
        w.overrideIntent = null
        w.overrideUntil = 0
        w.overrideTarget = null
        w.goalCell = null
        w.bubble = "假装干活"
        w.noSlackUntil = simSec + 3600
        pretendCount += 1
    }

    private fun catchSlacker(sup: WorkerAgent, w: WorkerAgent) {
        caught += 1
        emitEvent(
            "slack_spotted", "by" to sup.cfg.id, "worker" to w.cfg.id,
            "role" to sup.cfg.role, "x" to J.n2(w.x), "y" to J.n2(w.y),
        )
        val oldStation = w.stationId
        val st = stations.firstOrNull { it.id == oldStation }
        if (st != null && st.cfg.auto) {
            // 自动化岗抓到摸鱼 → 调去无人值守的非自动化岗干杂活；班长一走就没人盯
            val target = stations.firstOrNull {
                it.id != oldStation && !it.cfg.auto && it.operator == null &&
                    it.cfg.requires.isNotEmpty()
            }
            if (target != null) {
                w.stationId = target.id
                emitEvent("reassign", "worker" to w.cfg.id, "from" to oldStation, "to" to target.id)
                pushFeed(sup.cfg.id, "把 ${w.cfg.name} 从 ${st.cfg.name} 调去 ${target.cfg.name} 干杂活")
            } else {
                pushFeed(sup.cfg.id, "训了 ${w.cfg.name} 一顿：回 ${st.cfg.name} 好好干")
            }
        } else {
            emitEvent("scold", "by" to sup.cfg.id, "worker" to w.cfg.id)
            pushFeed(sup.cfg.id, "在 ${st?.cfg?.name ?: "车间"} 逮到 ${w.cfg.name} 摸鱼，当场呵斥")
        }
        // 立刻停止摸鱼，清掉临时意图，让 decide() 重新把人带回自己工位
        // （之前写成 overrideIntent="work" + target=null，人会原地杵在休息区还显示「在岗作业」）
        w.overrideIntent = null
        w.overrideUntil = 0
        w.overrideTarget = null
        w.goalCell = null
        w.bubble = "被抓了"
        w.noSlackUntil = simSec + 3600    // 被逮一次，1 小时内老实点
    }

    private fun maybeRandomOverride(w: WorkerAgent, t: Int, sh: ShiftCfg, dt: Double) {
        if (w.overrideIntent != null && t < w.overrideUntil) return
        if (t < sh.start || t >= sh.end) return
        if (inWindow(t, sh.morningEnd, sh.afternoonStart)) return
        if (inWindow(t, sh.start, sh.start + sh.meetingMinutes * 60)) return
        if (!w.patrolRoute.isEmpty()) return // 班组长/安全员不摸鱼（Phase A）
        // 吸烟时段（16:00 起 10 分钟 + 每人 0..20 分钟漂移）
        val smokeOpen = w.cfg.smoker && !w.smokeDone && t >= w.smokePlanned ||
            (t >= sh.smokeStart - 60 && t < sh.smokeStart + 3600)

        val r = rnd.nextDouble()
        // 注意：这里的概率都是「每秒」的，必须乘 dt，20Hz 下不乘会被放大 20 倍
        // 真实量级：每人一个班（8.5h）摸鱼 2~3 次、上厕所 3~4 次
        val pSlackSec = when (w.cfg.id) {
            "W19" -> 0.00045        // 因幡帝：摸鱼头子，约 1 次/37 分钟
            "W15", "W24", "W16" -> 0.00022
            else -> 0.00009
        }
        val pToiletSec = 0.00012
        val pCrowdSec = 0.00004   // 不抽烟蹭烟：约 20% 的人一个班去一次

        // 不抽烟的人也爱往吸烟室钻：只有吸烟时段才放行，其余时间不去
        if (smokeOpen && !w.cfg.smoker && !w.smokeDone && rnd.nextDouble() < pCrowdSec * dt) {
            w.smokeDone = true
            w.overrideIntent = "slack"
            w.overrideUntil = t + 180 + rnd.nextInt(300)
            w.overrideTarget = spread(cfg.zone("Z_SMOKE")!!.rect, w.index)
            emitEvent("smoke_crowd", "worker" to w.cfg.id, "why" to "non_smoker")
            pushFeed(w.cfg.id, "不抽烟也跟着溜去吸烟室")
            w.bubble = "蹭烟摸鱼"
            return
        }

        // 摸鱼点：吸烟时段钻厂外吸烟室；其余时间不许离开工位——就在自己工位附近晃
        val smokeSpots = if (smokeOpen) (cfg.zone("Z_SMOKE")!!.rect.cells().toList())
            .filter { grid.walkable(it.first, it.second) } else emptyList()
        val nearStation = w.stationId?.let { sid ->
            stations.firstOrNull { it.id == sid }?.let { st ->
                val bx = st.cfg.workPos.first
                val by = st.cfg.workPos.second
                (1..3).flatMap { r ->
                    listOf(-r to 0, r to 0, 0 to r, 0 to -r, r to r, -r to -r, r to -r, -r to r)
                        .map { (dx, dy) -> (bx + dx) to (by + dy) }
                }.filter { grid.walkable(it.first, it.second) }
            }
        } ?: emptyList()
        val spotPool = when {
            smokeSpots.isNotEmpty() && rnd.nextDouble() < 0.7 -> smokeSpots
            nearStation.isNotEmpty() -> nearStation
            else -> slackSpots
        }

        when {
            simSec >= w.noSlackUntil && r < pSlackSec * dt -> {
                w.overrideIntent = "slack"
                w.overrideUntil = t + 60 + rnd.nextInt(180)
                w.overrideTarget = spotPool[rnd.nextInt(spotPool.size)]
            }
            simSec - w.lastToiletAt > 5400 && r < pSlackSec * dt + pToiletSec * dt -> {
                w.toiletGenuine = rnd.nextDouble() < 0.6
                w.lastToiletAt = simSec            // 一人 90 分钟内最多去一次
                w.overrideIntent = "toilet"
                w.overrideUntil = t + 45 + rnd.nextInt(90)
                w.overrideTarget = spread(cfg.zone("Z_TOILET")!!.rect, rnd.nextInt(8))
            }
        }
    }

    private fun nearestWalkable(cell: Pair<Int, Int>): Pair<Int, Int> {
        if (grid.walkable(cell.first, cell.second)) return cell
        val seen = HashSet<Pair<Int, Int>>()
        val q = ArrayDeque<Pair<Int, Int>>()
        q.add(cell); seen.add(cell)
        while (q.isNotEmpty()) {
            val c = q.removeFirst()
            if (grid.walkable(c.first, c.second)) return c
            for (d in listOf(1 to 0, -1 to 0, 0 to 1, 0 to -1)) {
                val n = (c.first + d.first) to (c.second + d.second)
                if (n.first in 0 until grid.w && n.second in 0 until grid.h && seen.add(n)) q.add(n)
            }
        }
        return cell
    }

    /** 目标格按人散开，避免 16 个人叠成一坨 */
    private fun spread(r: Rect, i: Int): Pair<Int, Int> {
        val dx = i % r.w
        val dy = (i / r.w) % r.h
        val c = (r.x + dx) to (r.y + dy)
        return if (grid.walkable(c.first, c.second)) c else (r.cx() to r.cy())
    }

    /** 区域内按时间片随机取一个可走格：人会在区域里晃，不会站成一排 */
    private fun randomInZone(zoneId: String, idx: Int): Pair<Int, Int> {
        val z = cfg.zone(zoneId)?.rect ?: return gate
        val cells = z.cells().filter { grid.walkable(it.first, it.second) }
        if (cells.isEmpty()) return z.cx() to z.cy()
        val slot = (simSec / 7.0).toInt()
        return cells[Math.floorMod(slot * 7 + idx * 13, cells.size)]
    }

    /** 厂区里随便一个可走格（瞎逛用） */
    private fun randomRoam(idx: Int): Pair<Int, Int> {
        val all = grid.walkableCells()
        if (all.isEmpty()) return gate
        val slot = (simSec / 9.0).toInt()
        return all[Math.floorMod(slot * 11 + idx * 17, all.size)]
    }

    /** 在责任区周围 2 格内按时间片换位置，看起来像在片区里转而不是杵着 */
    /** 把落在障碍里的格子吸附到最近的可走格（巡逻航点/工位点都可能踩到机器） */
    private fun snapWalkable(c: Pair<Int, Int>): Pair<Int, Int> {
        if (grid.walkable(c.first, c.second)) return c
        for (rad in 1..8) {
            for (dy in -rad..rad) for (dx in -rad..rad) {
                val x = c.first + dx
                val y = c.second + dy
                if (grid.walkable(x, y)) return x to y
            }
        }
        return gate
    }

    private fun wanderNear(base: Pair<Int, Int>, idx: Int): Pair<Int, Int> {
        val cands = ArrayList<Pair<Int, Int>>()
        for (dy in -2..2) for (dx in -2..2) {
            val c = (base.first + dx) to (base.second + dy)
            if (grid.walkable(c.first, c.second)) cands.add(c)
        }
        if (cands.isEmpty()) return base
        val slot = (simSec / 25.0).toInt()
        return cands[Math.floorMod(slot + idx, cands.size)]
    }

    private fun offsetCell(base: Pair<Int, Int>, i: Int): Pair<Int, Int> {
        val offs = listOf(0 to 0, 0 to 1, 1 to 0, 0 to -1, -1 to 0, 1 to 1, -1 to 1, 1 to -1)
        val o = offs[i % offs.size]
        val c = (base.first + o.first) to (base.second + o.second)
        return if (grid.walkable(c.first, c.second)) c else base
    }

    private fun moveTo(w: WorkerAgent, cell: Pair<Int, Int>, dt: Double) {
        val goal = if (grid.walkable(cell.first, cell.second)) cell else nearestWalkable(cell)
        if (w.goalCell != goal) {
            w.goalCell = goal
            w.path.clear()
            val sx = w.x.toInt().coerceIn(0, grid.w - 1)
            val sy = w.y.toInt().coerceIn(0, grid.h - 1)
            val start = if (grid.walkable(sx, sy)) sx to sy else nearestWalkable(sx to sy)
            val p = AStar.find(grid, start.first, start.second, goal.first, goal.second)
            if (p != null) w.path.addAll(p)
        }
        var remain = (if (w.carryJobs.isNotEmpty()) w.speed * 0.95 else w.speed) * dt
        while (remain > 0 && w.path.isNotEmpty()) {
            val n = w.path.first()
            val tx = n.first + 0.5
            val ty = n.second + 0.5
            val dx = tx - w.x
            val dy = ty - w.y
            val dist = kotlin.math.sqrt(dx * dx + dy * dy)
            if (dist <= remain) {
                w.x = tx
                w.y = ty
                w.path.removeFirst()
                remain -= dist
            } else {
                w.x += dx / dist * remain
                w.y += dy / dist * remain
                remain = 0.0
            }
            if (dist > 1e-6) w.facing = Math.toDegrees(kotlin.math.atan2(dy, dx))
        }
    }

    // ---------------------------------------------------------------- 工站

    private fun stepStation(s: StationSim, dt: Double) {
        val c = s.cfg
        val present = workers.filter {
            it.stationId == s.id && it.intent == "work" && !it.absent &&
                kotlin.math.abs(it.x - (c.workPos.first + 0.5)) < 2.4 &&
                kotlin.math.abs(it.y - (c.workPos.second + 0.5)) < 2.4
        }
        s.operator = present.firstOrNull()?.cfg?.id
        val attended = c.auto || present.isNotEmpty()
        val cleanup = tod() >= cfg.shift.end - cfg.shift.cleanupMinutes * 60 && tod() < cfg.shift.end
        val eff = if (cleanup) 0.5 else 1.0

        // 仓库：自动补货（无限库存，只受 out_cap 限制）
        if (c.kind == "warehouse") {
            refillWarehouse(s, dt)
            s.state = "RUNNING"
            return
        }
        // 返修/报废：Phase A 不建模（无 requires/produces）
        if (c.requires.isEmpty() && c.produces.isEmpty()) {
            s.state = "IDLE"
            return
        }

        pullInputs(s)

        if (!attended) {
            s.state = "UNATTENDED"
            s.lastBlockedReason = "no_operator"
            return
        }
        if (s.holdOutput) {
            if (s.outTotal < c.outCap) {
                s.holdOutput = false
            } else {
                s.state = "BLOCKED"
                return
            }
        }
        if (s.cycling) {
            s.progress += dt * eff / c.cycleTicks
            if (s.progress >= 1.0) {
                s.progress = 0.0
                s.cycling = false
                completeCycle(s)
            }
            s.state = if (s.holdOutput) "BLOCKED" else "RUNNING"
            return
        }
        val lacking = c.requires.filter { s.countIn(it) <= 0 }
        if (lacking.isNotEmpty()) {
            s.state = "STARVED"
            s.lastBlockedReason = "missing:" + lacking.joinToString("+")
            return
        }
        for (r in c.requires) s.inBuf[r] = s.countIn(r) - 1
        s.cycling = true
        s.progress = 0.0
        s.state = "RUNNING"
        s.lastBlockedReason = ""
    }

    private fun refillWarehouse(s: StationSim, dt: Double) {
        val c = s.cfg
        if (c.produces.isEmpty()) return
        // 每 cycle_ticks 补 produces.size 件（均摊到各料号）
        s.progress += dt.toDouble() / c.cycleTicks * c.produces.size
        while (s.progress >= 1.0) {
            s.progress -= 1.0
            val target = c.produces.minByOrNull { s.countOut(it) } ?: break
            if (s.outTotal >= c.outCap) break
            s.addOut(target)
        }
    }

    private fun pullInputs(s: StationSim) {
        val c = s.cfg
        if (c.requires.isEmpty()) return
        for (p in c.requires) {
            // 每种入料单独计数上限：若按「总容量」限流，一种料能把仓位占满，
            // 另一种永远进不来 → 永久 STARVED 死锁（实测踩过）。
            // 在途也要计入，否则会在传送途中超收。
            if (s.countIn(p) + inFlightTo(s.id, p) >= c.inCap) continue
            val donor = stations.firstOrNull {
                it !== s && it.cfg.produces.contains(p) && it.countOut(p) - it.countReserved(p) > 0
            } ?: continue
            donor.reservedOut[p] = donor.countReserved(p) + 1   // 只预留，不真扣，上游才看得到堵
            val a = dockOf(donor.id)
            if (jobs.size < 400) jobs.add(TransferJob(++partSeq, p, donor.id, s.id, "waiting", a.first, a.second))
        }
    }

    private val dockCache = HashMap<String, Pair<Int, Int>>()

    /** 工站的收发货点：矩形中心附近最近的「可站人」格（自动站整块是机器，中心站不上去） */
    private fun dockCell(stationId: String): Pair<Int, Int> = dockCache.getOrPut(stationId) {
        val st = stations.firstOrNull { it.id == stationId } ?: return@getOrPut gate
        val r = st.cfg.rect
        val cx = r.x + r.w / 2
        val cy = r.y + r.h / 2
        var found: Pair<Int, Int>? = null
        for (rad in 0..8) {
            for (dy in -rad..rad) for (dx in -rad..rad) {
                if (found != null) break
                val x = cx + dx
                val y = cy + dy
                if (grid.walkable(x, y)) found = x to y
            }
            if (found != null) break
        }
        found ?: gate
    }

    private fun dockOf(stationId: String): Pair<Double, Double> {
        val c = dockCell(stationId)
        return (c.first + 0.5) to (c.second + 0.5)
    }

    private fun inFlightTo(stationId: String, type: String) =
        jobs.count { it.to == stationId && it.type == type }

    /** 派活 + 推进：零件由搬运工成批走到上游取、再走到下游放（一趟最多 MAX_CARRY 件） */
    private fun updateTransfers(dt: Double) {
        // ① 分派：空闲搬运工按「同一路线」一次接多件；等太久再让目标工站操作工自己去取
        for (job in jobs) {
            if (job.carrier != null) continue
            val free = carriers.firstOrNull { it.carryJobs.isEmpty() && !it.absent }
            if (free != null) {
                val route = jobs.filter { it.carrier == null && it.from == job.from && it.to == job.to }
                val oldest = route.maxOfOrNull { it.age } ?: 0.0
                if (route.size < 3 && oldest < 90.0) continue   // 攒够 3 件或等 90 秒才发车（原 20s 会让批量规则失效）
                val same = route.take(MAX_CARRY)
                for (j in same) {
                    j.carrier = free
                    j.phase = "toSrc"
                    free.carryJobs.add(j)
                }
                emitEvent(
                    "carry_assign", "worker" to free.cfg.id, "type" to job.type,
                    "from" to job.from, "to" to job.to, "n" to same.size,
                )
            }
        }
        // ② 推进：按第一位任务的阶段走，到位后成批切换 / 交付
        for (w in workers) {
            if (w.carryJobs.isEmpty()) continue
            val lead = w.carryJobs.first()
            val g = if (lead.phase == "toSrc") dockOf(lead.from) else dockOf(lead.to)
            val near = kotlin.math.hypot(w.x - g.first, w.y - g.second) < 1.2
            if (!near) continue
            if (lead.phase == "toSrc" && lead.dwellUntil == 0.0) lead.dwellUntil = simSec + 1.5
            if (lead.phase == "toSrc" && simSec < lead.dwellUntil) continue
            if (lead.phase == "toSrc") {
                for (j in w.carryJobs) {
                    val d = stations.firstOrNull { st -> st.id == j.from }
                    if (d != null) {
                        val left = (d.countReserved(j.type) - 1).coerceAtLeast(0)
                        if (left == 0) d.reservedOut.remove(j.type) else d.reservedOut[j.type] = left
                        d.outBuf[j.type] = (d.countOut(j.type) - 1).coerceAtLeast(0)
                    }
                    j.phase = "toDst"
                    j.dwellUntil = simSec + 2.0 + 0.5 * w.carryJobs.size
                }
                emitEvent("carry_pickup", "worker" to w.cfg.id, "type" to lead.type, "from" to lead.from, "n" to w.carryJobs.size)
                pushFeed(w.cfg.id, "从 ${lead.from} 取了 ${w.carryJobs.size} 件 ${lead.type}，送往 ${lead.to}")
            } else {
                if (simSec < lead.dwellUntil) continue
                for (j in w.carryJobs.toList()) {
                    stations.firstOrNull { st -> st.id == j.to }?.addIn(j.type)
                    emitEvent("carry_done", "worker" to w.cfg.id, "type" to j.type, "to" to j.to)
                    pushFeed(w.cfg.id, "把 ${j.type} 送到 ${j.to}")
                    jobs.remove(j)
                }
                w.carryJobs.clear()
                w.bubble = null
            }
        }
        for (j in jobs) {
            j.age += dt
            val c = j.carrier ?: continue
            j.x = c.x
            j.y = c.y
        }
    }

    private fun completeCycle(s: StationSim) {
        val c = s.cfg
        // 成品仓/OQC（produces 为空）：一个周期 = 一件成品入库
        if (c.produces.isEmpty()) {
            produced += 1
            if (produced % 10L == 0L) pushFeed("SYS", "累计产出 $produced 台")
            s.producedBy += 1
            return
        }
        if (s.outTotal + s.reservedOut.values.sum() >= c.outCap) {
            s.holdOutput = true
            return
        }
        for (p in c.produces) if (s.outTotal < c.outCap) s.addOut(p)
    }

    private fun emitStationEvents() {
        for (s in stations) {
            val prev = prevStationState[s.id]
            if (prev != s.state) {
                // 去抖：状态必须稳定 5 tick 才落事件，避免 RUNNING/STARVED 每拍抖动刷屏
                val streak = if (stateLastSeen[s.id] == s.state) (stateStreak[s.id] ?: 0) + 1 else 1
                stateLastSeen[s.id] = s.state
                stateStreak[s.id] = streak
                if (streak < 5 && prev != null) continue
                stateStreak[s.id] = 0
                prevStationState[s.id] = s.state
                when (s.state) {
                    "STARVED" -> {
                        emitEvent("station_starved", "station" to s.id, "missing" to s.lastBlockedReason)
                        pushFeed(s.operator ?: "SYS", "${s.cfg.name} 缺料停线")
                    }
                    "BLOCKED" -> {
                        emitEvent("station_blocked", "station" to s.id, "out" to s.outTotal, "out_cap" to s.cfg.outCap)
                        pushFeed(s.operator ?: "SYS", "${s.cfg.name} 下游堵了")
                    }
                    "UNATTENDED" -> {
                        emitEvent("station_unattended", "station" to s.id, "auto" to s.cfg.auto)
                        pushFeed("SYS", "${s.cfg.name} 无人值守")
                    }
                    "RUNNING" -> emitEvent("station_run", "station" to s.id)
                }
            }
        }
    }

    // ---------------------------------------------------------------- 快照

    fun wipTotal(): Int = stations.filter { it.cfg.kind != "warehouse" }.sumOf { it.inTotal + it.outTotal } + jobs.size

    fun snapshotJson(slim: Boolean = false): String {
        val sb = StringBuilder(6144)
        sb.append("{\"tick\":").append(tick)
        sb.append(",\"sim_time\":\"").append(clockStr(tod())).append('"')
        sb.append(",\"speed\":").append(speed)
        sb.append(",\"paused\":").append(paused)
        sb.append(",\"grid\":{\"w\":").append(cfg.gridW).append(",\"h\":").append(cfg.gridH)
        sb.append(",\"cell_m\":").append(J.n2(cfg.cellM)).append('}')

        sb.append(",\"workers\":[")
        workers.forEachIndexed { i, w ->
            if (i > 0) sb.append(',')
            sb.append("{\"id\":\"").append(w.cfg.id).append('"')
            if (!slim) {
                sb.append(",\"name\":\"").append(J.esc(w.cfg.name)).append('"')
                sb.append(",\"role\":\"").append(w.cfg.role).append('"')
                sb.append(",\"job\":\"").append(J.esc(w.cfg.job)).append('"')
            }
            sb.append(",\"pos\":[").append(J.n2(w.x)).append(',').append(J.n2(w.y)).append(']')
            sb.append(",\"facing\":").append(J.n2(((w.facing % 360) + 360) % 360))
            sb.append(",\"intent\":\"").append(w.intent).append('"')
            sb.append(",\"exec\":\"").append(w.exec).append('"')
            sb.append(",\"station\":").append(if (w.stationId == null) "null" else "\"${w.stationId}\"")
            sb.append(",\"bubble\":").append(if (w.bubble == null) "null" else "\"${J.esc(w.bubble!!)}\"")
            sb.append(",\"mood\":").append(if (w.mood == null) "null" else "\"" + J.esc(w.mood!!) + "\"")
            if (!slim) {
                sb.append(",\"avatar\":\"").append(J.esc(w.cfg.avatar)).append('"')
                sb.append(",\"tags\":[")
                w.tags.forEachIndexed { k, t -> if (k > 0) sb.append(','); sb.append('"').append(J.esc(t)).append('"') }
                sb.append(']')
            }
            // 视野扇形：班组长/安全员有，其余 null（字段先留好给 Phase B）
            if (w.patrolRoute.isNotEmpty() && onDutyNow() && !w.absent) {
                val range = if (w.cfg.role == "lead") cfg.sight.leadRange else cfg.sight.safetyRange
                sb.append(",\"fov\":{\"dir\":").append(J.n2(((w.facing % 360) + 360) % 360))
                sb.append(",\"range\":").append(range)
                sb.append(",\"cone\":").append(cfg.sight.coneDeg).append('}')
            } else {
                sb.append(",\"fov\":null")
            }
            sb.append('}')
        }
        sb.append(']')

        sb.append(",\"stations\":[")
        stations.forEachIndexed { i, s ->
            if (i > 0) sb.append(',')
            val c = s.cfg
            sb.append("{\"id\":\"").append(c.id).append('"')
            sb.append(",\"name\":\"").append(J.esc(c.name)).append('"')
            if (!slim) sb.append(",\"kind\":\"").append(c.kind).append('"')
            sb.append(",\"auto\":").append(c.auto)
            sb.append(",\"state\":\"").append(s.state).append('"')
            sb.append(",\"in\":").append(s.inTotal)
            sb.append(",\"out\":").append(s.outTotal)
            val inCapTotal = c.inCap * c.requires.size.coerceAtLeast(1)
            sb.append(",\"in_cap\":").append(inCapTotal)
            sb.append(",\"in_cap_per_part\":").append(c.inCap)
            sb.append(",\"out_cap\":").append(c.outCap)
            sb.append(",\"progress\":").append(J.num(s.progress.coerceIn(0.0, 1.0)))
            sb.append(",\"operator\":").append(if (s.operator == null) "null" else "\"${s.operator}\"")
            if (!slim) {
                sb.append(",\"cycle_ticks\":").append(c.cycleTicks)
            }
            sb.append(",\"rect\":[").append(c.rect.x).append(',').append(c.rect.y).append(',')
                .append(c.rect.w).append(',').append(c.rect.h).append(']')
            sb.append(",\"work_pos\":[").append(c.workPos.first).append(',').append(c.workPos.second).append(']')
            sb.append('}')
        }
        sb.append(']')

        val onsite = workers.count { !it.absent }
        val slacking = workers.count { it.intent == "slack" }
        sb.append(",\"parts\":[")
        jobs.forEachIndexed { i, job ->
            if (i > 0) sb.append(',')
            sb.append("{\"sn\":").append(job.sn)
            sb.append(",\"type\":\"").append(J.esc(job.type)).append('"')
            sb.append(",\"from\":\"").append(job.from).append('"')
            sb.append(",\"to\":\"").append(job.to).append('"')
            sb.append(",\"pos\":[").append(J.n2(job.x)).append(',').append(J.n2(job.y)).append("]")
            sb.append(",\"phase\":\"").append(job.phase).append('"')
            sb.append(",\"carrier\":").append(if (job.carrier == null) "null" else "\"" + J.esc(job.carrier!!.cfg.id) + "\"")
            sb.append('}')
        }
        sb.append(']')
        sb.append(",\"stats\":{\"produced\":").append(produced)
        sb.append(",\"scrapped\":").append(scrapped)
        sb.append(",\"onsite\":").append(onsite)
        sb.append(",\"slacking\":").append(slacking)
        sb.append(",\"caught\":").append(caught)
        sb.append(",\"conflicts\":").append(conflicts)
        sb.append(",\"wip\":").append(wipTotal())
        sb.append('}')

        if (slim) { sb.append("}"); return sb.toString() }
        sb.append(",\"feed\":[")
        feed.forEachIndexed { i, f ->
            if (i > 0) sb.append(',')
            sb.append("{\"t\":\"").append(J.esc(f["t"] ?: "")).append('"')
            sb.append(",\"who\":\"").append(J.esc(f["who"] ?: "")).append('"')
            sb.append(",\"text\":\"").append(J.esc(f["text"] ?: "")).append("\"}")
        }
        sb.append("]}")
        return sb.toString()
    }

    fun currentFrame(): String = lastFrame ?: snapshotJson().also { lastFrame = it }

    private fun writeFrame() {
        val json = snapshotJson()
        lastFrame = json
        if (simSec - lastKeyframeSec >= 10) {
            lastKeyframeSec = simSec
            onLine?.invoke("{\"t\":\"" + clockStr(tod()) + "\",\"tick\":" + tick +
                ",\"kind\":\"keyframe\",\"snapshot\":" + snapshotJson(slim = true) + "}")
        }
    }

    // ---------------------------------------------------------------- 控制

    fun applySpeed(v: Int) {
        speed = v.coerceIn(1, 100)
    }

    fun seek(hhmm: String) {
        simSec = parseClock(hhmm).toDouble()
        lastKeyframeSec = -1.0
    }
}
