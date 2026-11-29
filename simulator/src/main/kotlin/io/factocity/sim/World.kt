package io.factocity.sim

import com.fasterxml.jackson.databind.JsonNode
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
// 物料中文名（只用于播报/对账报告展示，不参与账本与接口字段）
// 与 backend/engine.py 的 DEFAULT_ITEM_LABELS 同源
// ---------------------------------------------------------------------------

private val ITEM_LABELS = mapOf(
    "pcb" to "主板",
    "shell_raw" to "外壳毛坯",
    "shell" to "外壳",
    "shell_ok" to "合格外壳",
    "router_bare" to "裸机",
    "router_fw" to "刷机件",
    "router_tested" to "测试机",
    "router_kit" to "整机套件",
    "router_packed" to "已装箱",
    "adapter" to "电源",
    "box" to "包装箱",
)

private fun itemLabel(itemType: String?): String =
    itemType?.let { ITEM_LABELS[it] ?: it } ?: "物料"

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

    // ---- WP-2 物理工件（不参与账本计数，只做「实物 + 真实码」的载体，供 WP-3 接管行为）
    /** 未扫码堆积区：完工但还没打标的件 */
    val unscannedOut = ArrayList<PhysicalPart>()
    /** 已扫码输出缓存：带真实 serial_no，等搬运工来取 */
    val outParts = ArrayList<PhysicalPart>()
    /** 拿不到 SN 的降级窗口（仅 UI/气泡用，不影响状态机） */
    var labelStateUntil = 0.0

    // ---- WP-4 扫码枪离线（看板先知、工人后觉）
    /** 扫码枪/打标机离线（设备故障或看板真断网），立刻进快照供看板标示 */
    var scannerOffline = false
    var scannerOfflineSince = 0.0
    /** device=设备故障可修；network=看板服务器真挂了 */
    var scannerCause = "device"
    /** 驻站工人/搬运工是否已经「按过扳机」发现打不出码 */
    var scannerAware = false
    /** 故障到工人发现之间的隐藏窗口（模拟秒） */
    var scannerHiddenUntil = 0.0
    /** 报修单去重：同一台枪同原因只开一单 */
    var scannerRepairPending = false
    /** 修好后强制立刻清空未扫码堆积（不等攒批） */
    var forceFlush = false
    /** 漏扫造成的账面短缺：一条 DISHONESTY 之后先锁住本站在此品类上的出库扫码，直到补扫平账 */
    var shortageLock = false

    // ---- WP-6 每日开工前「闭眼点检」：当天是否已点检 / 是否正在点检
    var inspectedToday = false
    var inspecting = false
    var inspectUntil = -1.0
    var inspectWorker: String? = null
    var inspectHonest = false
    var inspectDuration = 0.0
    var inspectBubble: String? = null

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
 * 厂区灭火器运行时：安全员 W02 每日早会后巡逻，路过 1.2 格内自动点检。
 * 点检结果恒为 ok，但「闭眼秒勾 / 认真看」的过程照样模拟。
 */
class ExtinguisherSim(val cfg: ExtinguisherCfg) {
    val id get() = cfg.id
    var inspectedToday = false
    var inspectingBy: String? = null
    var inspectUntil = -1.0
    var inspectHonest = false
    var inspectDuration = 0.0
    var inspectBubble: String? = null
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
    var part: PhysicalPart? = null,   // WP-2：这件货对应的实物（带 serial_no 才能 scan/in）
    /** WP-3：复活送 ST10 的次品后端已经记进 ST10 输入缓存，物理搬运不用再 scan/in */
    var noScanIn: Boolean = false,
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
    /** WP-2：拿不到 SN 时把气泡顶到这一刻（仅展示） */
    var labelBubbleUntil = -1e9
    var patrolRoute: List<Pair<Int, Int>> = emptyList()
    var patrolIdx = 0

    val path = ArrayDeque<Pair<Int, Int>>()
    var goalCell: Pair<Int, Int>? = null

    // 临时意图（摸鱼/厕所/抽烟）
    var overrideIntent: String? = null
    var overrideUntil = 0
    var overrideTarget: Pair<Int, Int>? = null

    // 班长当面对账：exec=reconciling、停步、暂停手头动作（但不计入 UNATTENDED）
    var reconciling = false
    var reconcileCell: Pair<Int, Int>? = null

    // Step 3 负库存闭环：班长平账时被点名的当事人原地配合核对（与上面丢件对账互不干扰）
    var deficitHold = false
    var deficitHoldCell: Pair<Int, Int>? = null

    // ---- WP-4：按扳机失败后才发现扫码枪坏了
    /** 此前一直显示 WAITING_LABEL 的执行态（仅展示；到点自动失效） */
    var waitingLabelUntil = -1e9
    /** 一次性气泡（喊话/修枪/私聊），优先于普通气泡 */
    var bubbleOverride: String? = null
    var bubbleOverrideUntil = -1e9
    /** 吃瓜围观时头顶那句（「又坏了？」/「正好歇会儿」） */
    var crowdBubble: String? = null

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

/** C12：时钟落盘间隔（模拟秒）——每推进这么久写一次 sim_unix.txt */
private const val CLOCK_PERSIST_EVERY_SEC = 30L

class World(val cfg: Config, seed: Long = 20261127L) {
    val grid: Grid = Grid.from(cfg)
    val rnd = Random(seed)
    val stations: List<StationSim> = cfg.stations.map { StationSim(it) }
    val workers: MutableList<WorkerAgent> = ArrayList()
    /** 厂区灭火器（配置驱动，安全员每日点检） */
    val extinguishers: List<ExtinguisherSim> = cfg.extinguishers.map { ExtinguisherSim(it) }

    var tick = 0L
    /**
     * UNIX 式单调计时：全厂唯一时钟（秒），`0` = 纪元第 1 年 1 月 1 日 00:00:00。
     * 跨零点只增不减，彻底消除「当天秒 tod 倒流」。
     */
    var simUnix = 0L
        private set
    /** 不足 1 秒的余量（20Hz 的 0.5s 步长不丢秒） */
    private var simUnixFrac = 0.0
    /** 内部高精度视角 = simUnix + 余量，所有冷却/概率 dt 判定继续用它 */
    val simSec: Double get() = simUnix + simUnixFrac
    val dayIndex: Long get() = Unix.dayIndex(simUnix)
    val timeOfDay: Int get() = Unix.timeOfDay(simUnix)
    /** C12：时钟落盘回调；null = 不落盘（headless 自检 / 离线自跑不挂） */
    private var clockPersist: ((Long) -> Unit)? = null
    private var lastClockPersistUnix = 0L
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
    /** WP-6：daily_inspect 外发回调（--inspect-url）；与物流看板完全解耦，失败由调用方静默丢弃 */
    var onInspectLine: ((String) -> Unit)? = null

    // ---- WP-2 看板联机层：由 Main.kt 构造后注入；null = 纯离线（不碰网络）
    var kanban: KanbanClient? = null
    /** 拿不到 SN 而降级的次数（验收用） */
    var labelWaits = 0L
    private var lastClockSimSec = -1e9
    private val labelBubble = "看板连不上，打标机出不了码啊！"

    // ---- WP-3 混乱 AI 状态（规则见 Chaos.kt / 施工图 §2）
    /** 工站批量打标任务（每站最多一个） */
    private val stationScans = LinkedHashMap<String, StationScanTask>()
    /** 搬运工到站后的逐件扫入库任务（每人最多一个） */
    private val inScans = LinkedHashMap<String, InScanTask>()
    /** 半路丢件的实物（等后端判 LOST、等 W01 来捡） */
    val droppedParts = ArrayList<DroppedPart>()
    /** 工位旁废料框：发现次品先丢这儿，等班长送 ST10 */
    private val discardBins = LinkedHashMap<String, MutableList<PhysicalPart>>()
    /** 已送进 ST10 待妹红结案的件 */
    private val qaQueue = ArrayList<PhysicalPart>()
    /** 空气件线索：等班长点检坐实 */
    private val phantomSightings = ArrayList<PhantomSighting>()
    /** 账实不符现场：等班长走过去核账 */
    private val negativeSightings = ArrayList<NegativeSighting>()
    /** 后端已经判 LOST 的码（搬运用它决定先复活再扫入） */
    private val lostSerials = HashSet<String>()
    /** 漏扫掉的码：实物已到下游、账面还在在途（不再重复复活，避免双计） */
    private val skippedSerials = HashSet<String>()
    /** 漏扫明细：班长走过去补扫用 */
    private val skippedParts = ArrayList<SkippedPart>()
    /** 待补扫（班长或现场工在站里把漏扫的实物补登记） */
    private val rescanQueue = ArrayList<SkippedPart>()
    /** 代班：工号 → (顶的工站, 到期时刻)，及原来的工位 */
    private val coverers = LinkedHashMap<String, Pair<String, Double>>()
    private val coverOrigin = HashMap<String, String?>()
    private var nextQaAt = 0.0
    private val spotCheckCooldown = HashMap<String, Double>()

    // ---- C9：班长 W01 复核全厂 LOST（数据源 = /kanban/state 的 alerts[] 结构化条目）
    /** 当前正在复核的一单（同一时刻 W01 只处理 1 单） */
    private var lostReview: LostReviewTask? = null
    /** 排队等复核的单（上限 Chaos.LOST_REVIEW_QUEUE_MAX） */
    private val lostReviewQueue = ArrayList<LostReviewTask>()
    /** 已经复核/已经由班长复活过的件号：同一 serial_no 只接一次单 */
    private val lostReviewedSerials = HashSet<String>()
    /** 已确认丢失、等下游「奇迹找回」冲正的件号（scan/in 时不再走 revive(lost)，直接扫入拿 refund） */
    private val confirmedLostSerials = HashSet<String>()
    private var nextLostPollAt = 0.0
    var lostReviewCount = 0L
    var confirmLostCount = 0L
    var lostRefundCount = 0L

    // ---- 班长当面对账（DISHONESTY / PHANTOM 现场闭环）
    /** 当前正在处理的对账单（null = 空闲） */
    private var reconcileTask: ReconcileTask? = null
    /** 排队等班长空出手的对账单（上限 Chaos.RECONCILE_QUEUE_MAX） */
    private val reconcileQueue = ArrayList<ReconcileTask>()
    /** 接单去抖：(当事人, 物料) → 上次接单时刻 */
    private val reconcileDebounce = HashMap<String, Double>()
    /** 已经对过账的件号，避免「点检坐实空气件」回推的告警再开一单死循环 */
    private val reconciledSerials = LinkedHashSet<String>()
    private var reconcileLeadLine = ""
    private var reconcileWorkerLine = ""
    var reconcileCount = 0L
    var reconcileDoneCount = 0L

    // ---- Step 3：负库存闭环（补扫优先 → 班长平账 +1），与丢件复核/对账状态机互不影响
    /** 当前正在处理的一单（null = 空闲） */
    private var deficitCase: DeficitCase? = null
    /** 排队等处理的单（同一 (站, 品类) 只排一单） */
    private val deficitQueue = ArrayList<DeficitCase>()
    /** 接单去抖："ST07/router_tested" → 上次接单时刻（300 模拟秒内不重复接单） */
    private val deficitDebounce = HashMap<String, Double>()
    /** 每站最近一次出库扫码的**实操人**（当事人）：班长平账时点名用 */
    private val lastOutWorker = HashMap<String, String>()
    var deficitRescanCount = 0L
    var deficitSettledCount = 0L
    var deficitProbeCount = 0L

    // ---- WP-4 扫码枪离线闭环状态
    /** 看板真断网（clock/健康检查连续失败）：全厂所有扫码枪都打不出码 */
    var plantOutage = false
    private var clockFailStreak = 0
    private var lastClockSkewWarnAt = -1e9
    private var nextNetworkProbeAt = 0.0
    /** 本班已经发生的设备故障台数（1~3 台封顶） */
    private var scannerFaultsThisShift = 0
    /** W05 的报修队列（同站同原因去重） */
    private val repairQueue = ArrayDeque<RepairTask>()
    private var repairTask: RepairTask? = null
    /** 社恐私聊：workerId → 小跑去找 W05 */
    private val shyAsks = LinkedHashMap<String, ShyAsk>()
    /** 吃瓜围观：workerId → 围观记录 */
    private val crowds = LinkedHashMap<String, CrowdWatch>()
    /** 待开围观的工站（报修后 12 秒内持续招募闲人） */
    private val crowdTargets = ArrayList<Pair<String, Double>>()
    // 验收统计（快照 stats 里给前端/报告）
    var scannerFaultCount = 0L
    var scannerRepairCount = 0L
    var scannerNetworkFailCount = 0L
    var scannerRecoverCount = 0L
    var refusedScanCount = 0L
    var crowdCount = 0L
    var privateAskCount = 0L
    var blockedScanInCount = 0L
    /** 最近一次远程扫码被拒的现场描述（/control scan_probe 回执用） */
    var lastScanRefusal: String? = null

    // 统计（报告与 /state 用）
    var scanOutCount = 0L
    var scanInCount = 0L
    var phantomCount = 0L
    var borrowCount = 0L
    var skipScanCount = 0L
    var dropCount = 0L
    var lostReviveCount = 0L
    var defectMadeCount = 0L
    var defectFoundCount = 0L
    var qaResolvedCount = 0L
    var repairCount = 0L
    var scrapCount = 0L
    var spotCheckCount = 0L
    var dishonestyCount = 0L
    var coverCount = 0L
    var hseCount = 0L
    /** 批量贴标任务的看护计数（ST02/ST05 死锁验收用） */
    var stationScanTimeoutCount = 0L
    var stationScanReassignCount = 0L
    var stationScanGiveupCount = 0L
    /** 工站 → 最近 SCAN_REASSIGN_WINDOW_SEC 内的改派时刻（防抖） */
    private val scanReassignAt = LinkedHashMap<String, ArrayDeque<Double>>()
    /** 本班已经发生的「无证硬刷」批次数（规则 6 限流） */
    private var unlicensedBatches = 0

    /** latest 全量快照（SSE 用 StateFlow 天然「只留最新帧」） */
    private var lastFrame: String? = null

    private var lastKeyframeSec = -1.0
    private var didShiftStart = false
    private var didMeeting = false
    private var didCleanup = false
    private var didShiftEnd = false
    /** 跨日重置的基准（dayIndex 变化即重置每日状态） */
    private var lastDayIndex = 0L
    private var didPreShift = false
    /** 本班已经落过的 daily_inspect 条数（报告/自检用） */
    var dailyInspectCount = 0L

    /** 每个工站的状态转移（边沿触发事件用） */
    private val prevStationState = HashMap<String, String>()
    private val stateStreak = HashMap<String, Int>()
    private val stateLastSeen = HashMap<String, String>()
    private val slackSpots: List<Pair<Int, Int>>
    private val gate: Pair<Int, Int>
    private var pendingBootWip: List<Pair<String, Int>> = emptyList()
    /** 热启动是否已经执行过（进程内只允许一次） */
    private var bootSeeded = false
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

        // 热启动 WIP：只登记计划，真正注入在 seedHotStartOnce()（kanban 已接线之后）里做一次
        simUnix = (cfg.shift.start - 300).toLong() // 07:55 开机（第 0 天），留出进厂时间
        if (simUnix < 0) simUnix += 86400
        lastDayIndex = dayIndex

        pushFeed("SYS", "开班热启动 WIP ${cfg.hotStartWip.values.sum()} 件（等待与看板对账）")
    }

    /**
     * 热启动预置：整个进程生命周期只执行一次（跨天不重跑，重启也不重复灌期初料）。
     *
     * 联机时以看板账本为准：把各工序工站 in_buf 镜像到本地缓存。否则进程重启后本地再灌一遍
     * hot_start.wip，会产生「本地有料、看板没料」的幽灵库存，后续 scan/out 会把看板扣成负数。
     * 离线（或读不到看板状态）时才按 hot_start.wip 本地预置。
     */
    fun seedHotStartOnce() {
        if (bootSeeded) return
        bootSeeded = true
        val snap = kanban?.takeIf { !it.offline }?.state()
        if (snap != null && snap.get("stations")?.isArray == true) {
            mirrorLedger(snap)
        } else {
            injectHotStart()
        }
        pushFeed("SYS", "开班热启动 WIP ${pendingBootWip.sumOf { it.second }} 件")
    }

    /** 联机镜像：只镜像真正投料的工序站；仓库/成品仓的账本是累计口径，不能当本地缓存 */
    private fun mirrorLedger(snap: JsonNode) {
        val nodes = snap.get("stations")
        val seeded = ArrayList<Pair<String, Int>>()
        var total = 0
        for (st in stations) {
            val c = st.cfg
            if (c.kind != "process" || c.requires.isEmpty() || c.produces.isEmpty()) continue
            val node = nodes.firstOrNull { it.get("station_id")?.asText() == st.id } ?: continue
            val inBufNode = node.get("in_buf") ?: continue
            for (req in c.requires) {
                val n = inBufNode.get(req)?.asInt() ?: 0
                if (n > 0) {
                    st.inBuf[req] = n
                    seeded.add(req to n)
                    total += n
                }
            }
        }
        pendingBootWip = seeded
        emitEvent("wip_partial", "stage" to "hot_start_mirror", "buffered" to total,
            "detail" to seeded.joinToString(",") { "${it.first}=${it.second}" })
    }

    /** 离线预置：按 requires 把在制品塞到下游工站（受 in_cap 限制） */
    private fun injectHotStart() {
        val seeded = ArrayList<Pair<String, Int>>()
        for ((part, n) in cfg.hotStartWip) {
            val target = stations.firstOrNull { s -> s.cfg.requires.contains(part) }
                ?: stations.firstOrNull { s -> s.cfg.produces.contains(part) }
            if (target != null) {
                val room = (target.cfg.inCap - target.inTotal).coerceAtLeast(0)
                val put = n.coerceAtMost(room)
                if (put > 0) target.addIn(part, put)
                seeded.add(part to put)
            }
        }
        pendingBootWip = seeded
        emitEvent("wip_partial", "stage" to "hot_start", "buffered" to seeded.sumOf { it.second },
            "detail" to seeded.joinToString(",") { "${it.first}=${it.second}" })
    }

    /** 当天秒 0..86399：内部作息判断继续用它（由单调 simUnix 派生，跨天不再倒流） */
    fun tod(): Int = timeOfDay

    /** 展示用纪年：`幻想乡 1年1月1日 07:55:00`（只做展示，不做真实历法换算） */
    fun simDateStr(): String = Unix.dateStr(cfg.calendar.epochLabel, simUnix)

    // ---------------------------------------------------------------- 事件

    fun emitEvent(type: String, vararg kv: Pair<String, Any?>) {
        val sb = StringBuilder(160)
        sb.append("{\"t\":\"").append(clockStr(tod()))
        sb.append("\",\"tick\":").append(tick)
        sb.append(",\"sim_unix\":").append(simUnix)
        sb.append(",\"sim_date\":\"").append(J.esc(simDateStr())).append('"')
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

    // ------------------------------------------------- WP-2 看板联机（最小接线）

    /** 每 10 模拟秒推一次外部时钟（契约 §6；clock 幂等，失败不降级） */
    private fun maybeClock() {
        val k = kanban ?: return
        if (simSec - lastClockSimSec < 10.0) return
        lastClockSimSec = simSec
        val ok = k.clock(simUnix, simDateStr(), clockStr(tod()), speed, onDutyNow())
        if (ok) {
            clockFailStreak = 0
            return
        }
        // 后端明确回「时钟回拨」= 会话/配置问题，不是断网：不能把全厂扫码枪误标成离线，
        // 否则会陷入「探活成功→清离线→clock 仍失败→再标离线」的死循环。
        if (k.clockRollbackRejected) {
            clockFailStreak = 0
            if (simSec - lastClockSkewWarnAt >= 60.0) {
                lastClockSkewWarnAt = simSec
                emitEvent("clock_skew", "sim_unix" to simUnix, "why" to "backend_ahead")
                pushFeed("SYS", "看板时钟比模拟器新，扫码枪能连上但取不到号；请重启看板后端或设 KANBAN_ALLOW_CLOCK_RESET=1")
            }
            return
        }
        // 连续两拍 clock 都失败 = 看板服务器真不可达；单次抖动不算断网
        clockFailStreak += 1
        if (clockFailStreak >= 2) markPlantNetworkDown()
    }

    /** 看板真断网：全厂扫码枪一起离线（看板端能立刻标出来，工人还得等按扳机才发觉） */
    private fun markPlantNetworkDown() {
        if (!plantOutage) {
            plantOutage = true
            nextNetworkProbeAt = simSec + Chaos.NETWORK_PROBE_SEC
            pushFeed("SYS", "看板服务器连不上了，全厂扫码枪离线")
        }
        var changed = false
        for (st in stations) {
            if (st.scannerOffline) continue
            st.scannerOffline = true
            st.scannerOfflineSince = simSec
            st.scannerCause = "network"
            st.scannerHiddenUntil = simSec + hiddenWindow()
            emitEvent("scanner_offline", "station" to st.id, "kind" to "network", "since" to simSec.toLong())
            changed = true
        }
        if (changed) nextNetworkProbeAt = minOf(nextNetworkProbeAt, simSec + Chaos.NETWORK_PROBE_SEC)
    }

    private fun hiddenWindow(): Double =
        Chaos.SCANNER_HIDDEN_MIN + rnd.nextDouble() * (Chaos.SCANNER_HIDDEN_MAX - Chaos.SCANNER_HIDDEN_MIN)

    /**
     * 该工站此刻是否要对外显示 WAITING_LABEL（仅展示，内部状态机不变）。
     * 设备故障：只有「按扳机」发现后的窗口；网络断网：看板先知道，
     * 但也要等 scanner_offline 落帧 NETWORK_LABEL_DELAY 秒之后才标，保证与 scanner_offline 不同帧。
     */
    fun stationWaitingLabel(s: StationSim): Boolean =
        simSec < s.labelStateUntil ||
            (s.scannerOffline && s.scannerAware) ||
            (s.scannerOffline && plantOutage && simSec - s.scannerOfflineSince >= Chaos.NETWORK_LABEL_DELAY)

    /** 快照里的展示状态：堵死优先报 BLOCKED；看板扫码枪离线期间其余一律 WAITING_LABEL */
    fun stationDisplayState(s: StationSim): String = when {
        s.state == "BLOCKED" -> "BLOCKED"
        stationWaitingLabel(s) -> "WAITING_LABEL"
        else -> s.state
    }

    /** 只有「按扳机失败」的当事人 / 本站操作工才亮「看板连不上」气泡（信息差） */
    private fun labelBlocked(stationId: String?): Boolean {
        val s = stationId?.let { id -> stations.firstOrNull { it.id == id } } ?: return false
        return simSec < s.labelStateUntil
    }

    /** 失败的出库扫码：工站挂 WAITING_LABEL、经手人举气泡、落一条事件（不重试同一次请求） */
    private fun markWaitingLabel(s: StationSim?, workerId: String, serial: String? = null) {
        labelWaits += 1
        val who = workerId
        val op = workers.firstOrNull { it.cfg.id == workerId }
        op?.labelBubbleUntil = simSec + 20
        if (s != null) s.labelStateUntil = simSec + 30
        emitEvent(
            "kanban_waiting", "station" to s?.id, "worker" to who, "serial" to serial,
            "wait" to (if (s != null) 30 else 20), "total" to labelWaits,
        )
        pushFeed(who, labelBubble)
    }

    // ------------------------------------------------------------------
    // WP-4 · 扫码枪离线闭环（设备故障 / 真断网 / W05 上门 / 性格分支）
    // ------------------------------------------------------------------

    private val shoutText = "喂！！这台扫码枪又连不上了！谁来修一下！！"
    private val shyAskText = "那个…荷取，我工位扫码枪连不上了…"
    private val shyInboundText = "那个…荷取，入库扫码枪连不上了…"
    private val engineerReply = "好，我这就去修"
    private val repairBubble = "检查扫码枪和网线中…"
    private val repairedBubble = "网线松了，修好了！"
    private val cannotRepairBubble = "扫码枪没坏，是看板服务器真挂了，修不了！"

    /** G：操作人当前坐标到目标工站 work_pos 的格距（Chebyshev，单位=格） */
    private fun scanDistance(w: WorkerAgent, st: StationSim): Double {
        val cx = st.cfg.workPos.first + 0.5
        val cy = st.cfg.workPos.second + 0.5
        return maxOf(kotlin.math.abs(w.x - cx), kotlin.math.abs(w.y - cy))
    }

    /** G：扫码硬约束——站在工站 work_pos 附近（默认 1 格）才允许按扳机 */
    private fun canScanAt(w: WorkerAgent, st: StationSim): Boolean =
        scanDistance(w, st) <= cfg.scanReachCell + 1e-9

    /** 拒绝一次远程扫码：账本零变更、落事件、不重试 */
    private fun guardScanAt(w: WorkerAgent, st: StationSim, action: String): Boolean {
        if (canScanAt(w, st)) return true
        refusedScanCount += 1
        val d = scanDistance(w, st)
        lastScanRefusal = "worker=${w.cfg.id} station=${st.id} distance=${J.n2(d)} " +
            "action=$action reach=${J.n2(cfg.scanReachCell)}"
        emitEvent(
            "scan_refused_not_at_station", "worker" to w.cfg.id, "station" to st.id,
            "distance" to J.n2(d), "action" to action, "reach" to J.n2(cfg.scanReachCell),
        )
        return false
    }

    /** 先走过去再扫：统一取工站 work_pos 最近的可走格（调用方的落点） */
    private fun scanSpot(st: StationSim): Pair<Int, Int> = nearestWalkable(st.cfg.workPos)

    /** 谁拿枪按扳机：本站在场操作工优先，其次按持证规则选人（他会先走过去） */
    private fun pickStationReporter(st: StationSim): WorkerAgent? {
        val op = st.operator?.let { id -> workers.firstOrNull { it.cfg.id == id && !it.absent } }
        if (op != null && op.cfg.id != "W05" && canScanAt(op, st)) return op
        val cand = pickScanWorker(st.id)
        return workers.firstOrNull { it.cfg.id == cand && !it.absent }
    }

    /** B1：随机给某个人工站挂「扫码枪离线」——看板立刻可见，但驻站工人此刻不知情 */
    private fun maybeTriggerDeviceFault(dt: Double) {
        if (!onDutyNow() || plantOutage) return
        if (scannerFaultsThisShift >= Chaos.SCANNER_FAULT_MAX_PER_SHIFT) return
        if (rnd.nextDouble() >= Chaos.SCANNER_FAULT_PER_SEC * dt) return
        val cands = stations.filter { !it.cfg.auto && it.cfg.produces.isNotEmpty() && !it.scannerOffline }
        if (cands.isEmpty()) return
        val st = cands[rnd.nextInt(cands.size)]
        scannerFaultsThisShift += 1
        st.scannerOffline = true
        st.scannerOfflineSince = simSec
        st.scannerCause = "device"
        st.scannerHiddenUntil = simSec + hiddenWindow()
        scannerFaultCount += 1
        emitEvent(
            "scanner_offline", "station" to st.id, "kind" to "device", "since" to simSec.toLong(),
        )
    }

    /** D3：工人拿枪按扳机那刻才失败 → WAITING_LABEL + 气泡「看板连不上…」+ 才报修 */
    private fun triggerScannerFailure(st: StationSim, w: WorkerAgent) {
        st.scannerAware = true
        st.labelStateUntil = simSec + 30
        labelWaits += 1
        w.waitingLabelUntil = simSec + 30
        w.labelBubbleUntil = simSec + 2.0
        emitEvent(
            "kanban_waiting", "station" to st.id, "worker" to w.cfg.id,
            "wait" to 30, "total" to labelWaits, "bubble" to labelBubble, "kind" to st.scannerCause,
        )
        emitEvent(
            "scanner_trigger", "station" to st.id, "worker" to w.cfg.id,
            "kind" to st.scannerCause, "pile" to st.unscannedOut.size,
        )
        reportScannerFault(st, w, "scan_out")
    }

    /** E：性格分支——外向大喊+吃瓜+W05 闻声出发；社恐不广播，自己走过去小声说 */
    private fun reportScannerFault(st: StationSim, w: WorkerAgent, action: String) {
        if (w.cfg.shy) {
            emitEvent(
                "scanner_report", "station" to st.id, "worker" to w.cfg.id,
                "style" to "private", "kind" to st.scannerCause, "action" to action,
            )
            val cur = shyAsks[w.cfg.id]
            if (cur != null && cur.stationId == st.id) return
            val walk = action == "scan_out" && w.carryJobs.isEmpty()
            shyAsks[w.cfg.id] = ShyAsk(w.cfg.id, st.id, st.scannerCause, walk, simSec)
            if (!walk) {
                // 手里还抱着下游的货：原地小声报修，件保持 in_transit，不硬塞 in_buf
                w.bubbleOverride = shyInboundText
                w.bubbleOverrideUntil = simSec + 12
                privateAskCount += 1
                emitEvent(
                    "scanner_private_ask", "station" to st.id, "worker" to w.cfg.id,
                    "engineer" to "W05", "text" to shyInboundText,
                )
                enqueueRepair(st, "private", w.cfg.id)
            }
        } else {
            w.bubbleOverride = shoutText
            w.bubbleOverrideUntil = simSec + 14
            emitEvent(
                "scanner_report", "station" to st.id, "worker" to w.cfg.id,
                "style" to "shout", "kind" to st.scannerCause, "action" to action,
            )
            emitEvent("scanner_shout", "station" to st.id, "worker" to w.cfg.id, "text" to shoutText)
            pushFeed(w.cfg.id, shoutText)
            crowdTargets.add(st.id to (simSec + 12.0))
            enqueueRepair(st, "shout", w.cfg.id)
        }
    }

    private fun enqueueRepair(st: StationSim, mode: String, reporterId: String) {
        if (st.scannerRepairPending) return
        st.scannerRepairPending = true
        repairQueue.addLast(RepairTask(st.id, st.scannerCause, mode, reporterId, simSec))
        emitEvent(
            "scanner_repair_request", "station" to st.id, "kind" to st.scannerCause,
            "mode" to mode, "reporter" to reporterId,
            "queue" to (repairQueue.size + if (repairTask != null) 1 else 0),
        )
    }

    /** E1：吃瓜围观——slack / 空等 / 断料的人按概率（×dt）走到故障工站旁看 10~15 秒 */
    private fun stepCrowd(dt: Double) {
        for (cw in crowds.values.toList()) {
            if (simSec < cw.until) continue
            crowds.remove(cw.workerId)
            val w = workers.firstOrNull { it.cfg.id == cw.workerId } ?: continue
            w.crowdBubble = null
            if (w.overrideIntent == "crowd") {
                w.overrideIntent = null
                w.overrideUntil = 0
                w.overrideTarget = null
                w.goalCell = null
            }
        }
        if (crowdTargets.isEmpty()) return
        crowdTargets.removeAll { simSec > it.second }
        for ((sid, _) in crowdTargets.toList()) {
            if (crowds.size >= Chaos.CROWD_MAX) break
            val st = stations.firstOrNull { it.id == sid } ?: continue
            for (w in workers) {
                if (crowds.size >= Chaos.CROWD_MAX) break
                if (w.absent || crowds.containsKey(w.cfg.id) || w.cfg.shy) continue
                if (w.cfg.role == "lead" || w.cfg.role == "safety" || w.cfg.role == "boss") continue
                if (w.cfg.id == "W05" || w.stationId == sid) continue
                if (w.carryJobs.isNotEmpty() || w.reconciling || w.huntTarget != null) continue
                if (w.overrideIntent != null && w.overrideIntent != "crowd") continue
                val slack = w.intent == "slack"
                val idle = w.exec == "waiting" ||
                    w.stationId?.let { stn -> stations.firstOrNull { it.id == stn }?.state == "STARVED" } == true
                if (!slack && !idle) continue
                val p = (if (slack) Chaos.CROWD_SLACK_PER_SEC else Chaos.CROWD_IDLE_PER_SEC) * dt
                if (rnd.nextDouble() >= p) continue
                val until = simSec + Chaos.CROWD_WATCH_MIN +
                    rnd.nextDouble() * (Chaos.CROWD_WATCH_MAX - Chaos.CROWD_WATCH_MIN)
                crowds[w.cfg.id] = CrowdWatch(w.cfg.id, sid, until)
                w.overrideIntent = "crowd"
                w.overrideUntil = tod() + ((until - simSec).toInt()).coerceAtLeast(1)
                w.overrideTarget = offsetCell(scanSpot(st), w.index)
                w.crowdBubble = if (rnd.nextBoolean()) "又坏了？" else "正好歇会儿"
                crowdCount += 1
                emitEvent(
                    "scanner_crowd", "station" to sid, "worker" to w.cfg.id, "bubble" to w.crowdBubble,
                )
                pushFeed(w.cfg.id, "${st.cfg.name} 扫码枪又坏了？凑过去看看")
            }
        }
    }

    /** E2：社恐自己走到 W05 旁边小声说，W05 回一句再独自出发 */
    private fun stepShyAsks() {
        for (ask in shyAsks.values.toList()) {
            if (!ask.walk) {
                shyAsks.remove(ask.workerId)
                continue
            }
            val w = workers.firstOrNull { it.cfg.id == ask.workerId }
            if (w == null) {
                shyAsks.remove(ask.workerId)
                continue
            }
            val eng = workers.firstOrNull { it.cfg.id == "W05" } ?: return
            when (ask.phase) {
                "go" -> {
                    val d = kotlin.math.hypot(w.x - eng.x, w.y - eng.y)
                    if (d < 1.6) {
                        ask.phase = "talk"
                        ask.until = simSec + 3.0
                        w.bubbleOverride = shyAskText
                        w.bubbleOverrideUntil = simSec + 6
                        eng.bubbleOverride = engineerReply
                        eng.bubbleOverrideUntil = simSec + 4
                        privateAskCount += 1
                        emitEvent(
                            "scanner_private_ask", "station" to ask.stationId,
                            "worker" to w.cfg.id, "engineer" to eng.cfg.id, "text" to shyAskText,
                        )
                    }
                }
                "talk" -> {
                    w.bubbleOverride = shyAskText
                    w.bubbleOverrideUntil = maxOf(w.bubbleOverrideUntil, simSec + 1)
                    eng.bubbleOverride = engineerReply
                    eng.bubbleOverrideUntil = maxOf(eng.bubbleOverrideUntil, simSec + 1)
                    if (simSec >= ask.until) {
                        val st = stations.firstOrNull { it.id == ask.stationId }
                        if (st != null) enqueueRepair(st, "private", w.cfg.id)
                        emitEvent(
                            "scanner_private_ack", "station" to ask.stationId,
                            "worker" to w.cfg.id, "engineer" to eng.cfg.id, "text" to engineerReply,
                        )
                        shyAsks.remove(ask.workerId)
                    }
                }
            }
        }
    }

    /** C：W05 上门——走过去、拆枪 5~8 秒、探 /health 决定修好还是「服务器真挂了」 */
    private fun stepRepairs() {
        if (repairTask == null && repairQueue.isNotEmpty()) {
            repairTask = repairQueue.removeFirst()
            emitEvent(
                "scanner_repair_enroute", "station" to repairTask!!.stationId,
                "by" to "W05", "mode" to repairTask!!.mode,
            )
        }
        val task = repairTask ?: return
        val st = stations.firstOrNull { it.id == task.stationId }
        val eng = workers.firstOrNull { it.cfg.id == "W05" }
        if (st == null || eng == null || eng.absent) {
            repairTask = null
            return
        }
        when (task.phase) {
            "queued", "enroute" -> {
                task.phase = "enroute"
                if (!canScanAt(eng, st)) return
                task.phase = "repairing"
                task.until = simSec + Chaos.REPAIR_SEC_MIN +
                    rnd.nextDouble() * (Chaos.REPAIR_SEC_MAX - Chaos.REPAIR_SEC_MIN)
                eng.bubbleOverride = repairBubble
                eng.bubbleOverrideUntil = task.until + 0.5
                emitEvent(
                    "scanner_repair_start", "station" to st.id, "by" to eng.cfg.id,
                    "kind" to st.scannerCause, "duration" to J.n2(task.until - simSec),
                )
                pushFeed(eng.cfg.id, "拎着工具包到 ${st.cfg.name}，蹲下检查扫码枪和网线")
            }
            "repairing" -> {
                eng.bubbleOverride = repairBubble
                eng.bubbleOverrideUntil = maxOf(eng.bubbleOverrideUntil, simSec + 1)
                if (simSec < task.until) return
                val healthy = kanban?.health() ?: false
                if (healthy) repairSuccess(st, task, eng) else repairFailNetwork(st, eng)
                repairTask = null
            }
            else -> repairTask = null
        }
    }

    private fun repairSuccess(st: StationSim, task: RepairTask, eng: WorkerAgent) {
        val kind = st.scannerCause
        clearScannerOffline(st)
        scannerRepairCount += 1
        st.forceFlush = true
        eng.bubbleOverride = repairedBubble
        eng.bubbleOverrideUntil = simSec + 8
        emitEvent(
            "scanner_repaired", "station" to st.id, "by" to eng.cfg.id,
            "kind" to task.kind, "cause" to kind,
        )
        pushFeed(eng.cfg.id, "${st.cfg.name} $repairedBubble")
        // 连通了：全厂 network 口径的离线一起解除
        if (plantOutage) {
            plantOutage = false
            clockFailStreak = 0
            for (other in stations) {
                if (other.scannerOffline && other.scannerCause == "network") {
                    clearScannerOffline(other)
                    other.forceFlush = other.unscannedOut.isNotEmpty()
                }
            }
        }
    }

    private fun repairFailNetwork(st: StationSim, eng: WorkerAgent) {
        scannerNetworkFailCount += 1
        st.scannerCause = "network"
        eng.bubbleOverride = cannotRepairBubble
        eng.bubbleOverrideUntil = simSec + 10
        emitEvent(
            "scanner_repair_failed", "station" to st.id, "by" to eng.cfg.id,
            "why" to "network", "text" to cannotRepairBubble,
        )
        pushFeed(eng.cfg.id, "$cannotRepairBubble（${st.cfg.name}）")
        markPlantNetworkDown()
        nextNetworkProbeAt = simSec + Chaos.NETWORK_PROBE_SEC
    }

    private fun clearScannerOffline(st: StationSim) {
        st.scannerOffline = false
        st.scannerAware = false
        st.scannerRepairPending = false
        st.scannerHiddenUntil = 0.0
        st.labelStateUntil = 0.0
    }

    /** 后端恢复：每 30 模拟秒探一次 /health，通了全厂自动复工 */
    private fun stepNetworkRecovery() {
        if (!plantOutage) return
        if (simSec < nextNetworkProbeAt) return
        nextNetworkProbeAt = simSec + Chaos.NETWORK_PROBE_SEC
        if (kanban?.health() != true) return
        plantOutage = false
        clockFailStreak = 0
        var n = 0
        for (st in stations) {
            if (st.scannerOffline && st.scannerCause == "network") {
                clearScannerOffline(st)
                st.forceFlush = st.unscannedOut.isNotEmpty()
                n += 1
            }
        }
        scannerRecoverCount += n
        emitEvent("scanner_recovered", "stations" to n, "by" to "probe")
        pushFeed("SYS", "看板服务器恢复了，全厂扫码枪自动复工")
    }

    /** 成功响应里的 alerts[] → sim 事件 + 中文播报（契约 §18 v1.3：9 键，读结构化归因） */
    fun onKanbanAlert(a: KanbanAlert) {
        emitEvent(
            "kanban_alert", "level" to a.level, "code" to a.code,
            "serial" to a.serialNo, "station" to a.stationId,
            "item_type" to a.itemType, "worker_id" to a.workerId, "msg" to a.msg,
        )
        val who = a.stationId?.let { sid -> stations.firstOrNull { it.id == sid }?.operator }
            ?: a.serialNo
            ?: "SYS"
        pushFeed(who, a.msg ?: "看板告警 ${a.code ?: ""}")
        // WP-3：告警进行为层（其余都只是统计）
        when (a.code) {
            "HSE" -> {
                hseCount += 1
                emitEvent(
                    "hse_alert", "station" to a.stationId, "serial" to a.serialNo,
                    "item_type" to a.itemType, "worker_id" to a.workerId, "msg" to a.msg,
                )
            }
            "LOST" -> {
                val sn = a.serialNo ?: return
                lostSerials.add(sn)
                emitEvent("lost_alert", "station" to a.stationId, "serial" to sn, "level" to a.level)
            }
            "DISHONESTY" -> {
                dishonestyCount += 1
                val st = a.stationId?.let { sid -> stations.firstOrNull { it.id == sid } } ?: return
                // 契约 v1.3：物料码只认结构化 item_type；为 null 就不建补扫/核账条目（不做 msg 字符串兜底）
                val type = a.itemType
                emitEvent(
                    "dishonesty", "station" to st.id, "item" to type, "serial" to a.serialNo,
                    "worker_id" to a.workerId, "msg" to a.msg,
                    "deficit_qty" to a.deficitQty,
                    "first_negative_sim_unix" to a.firstNegativeSimUnix,
                )
                // Step 3：负库存只走「补扫优先 → 班长平账 +1」这条新链路。
                // 旧的负库存点检(-1) / 当面对账(-1) 不再接 DISHONESTY，避免两种方向同时改同一本账。
                acceptDeficit(a)
            }
            "PHANTOM" -> {
                emitEvent(
                    "phantom_detected", "station" to a.stationId, "serial" to a.serialNo,
                    "item_type" to a.itemType, "worker_id" to a.workerId, "msg" to a.msg,
                )
                maybeStartReconcile(a)
            }
            "DEFECT" -> {
                emitEvent(
                    "defect_alert", "station" to a.stationId, "serial" to a.serialNo,
                    "item_type" to a.itemType, "worker_id" to a.workerId, "msg" to a.msg,
                )
            }
        }
    }

    // ------------------------------------------------------------------
    // 班长 W01 · 当面对账（DISHONESTY / PHANTOM 的现场闭环）
    //
    // 触发只认结构化归因（契约 §18 v1.3）：code ∈ {DISHONESTY, PHANTOM}、worker_id 能定位到在场的
    // 当事人、item_type 有值。LOST / worker_id 为 null 一律不接单。
    // 一单生命周期：chase（追人，跟随移动目标）→ talk（面对面 4~6 模拟秒）→ close（补扫/点检 1~2 秒）。
    // 闭环优先走已有的 scan/in 路径（当事人自己补扫）；没有实物可补时由班长 spot_check(delta=-1)。
    // ------------------------------------------------------------------

    private fun maybeStartReconcile(a: KanbanAlert) {
        val code = a.code ?: return
        if (code != "DISHONESTY" && code != "PHANTOM") return
        val wid = a.workerId ?: return
        val type = a.itemType ?: return
        val stationId = a.stationId ?: return
        val lead = leadWorker ?: return
        if (wid == lead.cfg.id) return                    // QA 复活等路径的 operator 就是班长本人
        val target = workers.firstOrNull { it.cfg.id == wid } ?: return
        if (target.absent) return                         // 不在场工人：定位不到就不接单
        val role = target.cfg.role
        if (role == "lead" || role == "safety" || role == "boss") return
        val sn = a.serialNo
        if (sn != null && sn in reconciledSerials) return  // 点检坐实空气件会回推同件号告警，别开第二单
        // 没有实物可补的负库存（站里没漏扫件）而该站该品类刚点检过：账已经记过一次，不重复揪人扣款；
        // 有漏扫件时不受这个冷却限制——补扫是平账不是罚款。
        val hasSkip = rescanQueue.any { it.stationId == stationId && it.itemType == type } ||
            skippedParts.any { it.stationId == stationId && it.itemType == type }
        if (!hasSkip &&
            simSec - (spotCheckCooldown["$stationId/$type"] ?: -1e9) < Chaos.SPOT_CHECK_COOLDOWN_SEC
        ) return
        val key = "$wid/$type"
        if (simSec - (reconcileDebounce[key] ?: -1e9) < Chaos.RECONCILE_DEBOUNCE_SEC) return
        if (reconcileTask?.let { it.targetWorkerId == wid && it.itemType == type } == true) return
        if (reconcileQueue.any { it.targetWorkerId == wid && it.itemType == type }) return
        reconcileDebounce[key] = simSec
        val task = ReconcileTask(wid, stationId, type, sn, code, simSec)
        if (reconcileTask == null) {
            reconcileTask = task
        } else if (reconcileQueue.size < Chaos.RECONCILE_QUEUE_MAX) {
            reconcileQueue.add(task)
        }
    }

    /** 班长此刻能不能抽身去对账（手里有货 / 正在揪人 / 已有核账单 / 正在复核丢件时先排队等着） */
    private fun canStartReconcile(lead: WorkerAgent): Boolean {
        if (!onDutyNow()) return false
        if (lead.carryJobs.isNotEmpty() || lead.huntTarget != null) return false
        if (recoverTarget != null || spotTask != null) return false
        if (lostReview != null) return false
        val ov = lead.overrideIntent
        if (ov != null && ov != "reconcile" && tod() < lead.overrideUntil) return false
        return true
    }

    private fun beginReconcile(lead: WorkerAgent, task: ReconcileTask) {
        val target = workers.firstOrNull { it.cfg.id == task.targetWorkerId } ?: return
        task.started = true
        reconcileCount += 1
        lead.overrideIntent = "reconcile"
        lead.overrideUntil = tod() + 1800
        lead.overrideTarget = null
        lead.bubble = "找${target.cfg.name}对账！"
        pushFeed(
            "W01",
            "找 ${target.cfg.name} 对账（${itemLabel(task.itemType)} " +
                (if (task.alertCode == "PHANTOM") "空气件" else "负库存") + "）",
        )
        emitEvent(
            "reconcile_start", "by" to lead.cfg.id, "target_worker_id" to target.cfg.id,
            "station" to task.stationId, "item" to task.itemType,
            "serial" to task.serialNo, "alert_code" to task.alertCode,
        )
    }

    /** 两套台词各随机一条（漏扫 / 空气件） */
    private fun pickReconcileLines(task: ReconcileTask) {
        val (leadLines, workerLines) = if (task.alertCode == "PHANTOM") {
            listOf("多扫个空气想骗计件？", "这张码是空气吧？", "没实物你也敢扫？") to
                listOf("班长我错了…", "这…顺手多扫了一下", "我错了，下次不敢了")
        } else {
            listOf("你刚才漏扫入库了吧？", "刚那件没扫码吧？", "这件怎么没扫进系统？") to
                listOf("啊忘了，我马上补扫！", "唉呀手滑，这就补扫", "马上补，别扣我钱")
        }
        task.leadLine = leadLines[rnd.nextInt(leadLines.size)]
        task.workerLine = workerLines[rnd.nextInt(workerLines.size)]
        reconcileLeadLine = task.leadLine
        reconcileWorkerLine = task.workerLine
    }

    /** 对账说完那 tick决定现场怎么闭环：有实物就补扫，没有就点检 -1 */
    private fun chooseClosure(task: ReconcileTask) {
        if (task.alertCode == "PHANTOM") {
            task.closedBy = "spot_check"
            reconcileLeadLine = "当场点检 -1"
            reconcileWorkerLine = "认罚…"
            return
        }
        val skip = rescanQueue.firstOrNull {
            it.stationId == task.stationId && it.itemType == task.itemType
        } ?: skippedParts.firstOrNull {
            it.stationId == task.stationId && it.itemType == task.itemType
        }
        if (skip != null) {
            task.closedBy = "rescan"
            task.closeSerial = skip.serial
            task.closeFrom = skip.from
            reconcileLeadLine = "看他补扫"
            reconcileWorkerLine = "补扫中…"
        } else {
            task.closedBy = "spot_check"
            reconcileLeadLine = "当场点检 -1"
            reconcileWorkerLine = "认罚…"
        }
    }

    /** 每 tick 推进对账；产线其它工站照常跑，不打断主线 */
    private fun stepReconcile(dt: Double) {
        val lead = leadWorker ?: return
        if (reconcileTask == null && reconcileQueue.isNotEmpty()) {
            reconcileTask = reconcileQueue.removeAt(0)
        }
        val task = reconcileTask ?: return
        val target = workers.firstOrNull { it.cfg.id == task.targetWorkerId }
        if (target == null || target.absent) {
            abortReconcile(task, "worker_gone")
            return
        }
        if (!onDutyNow()) {
            abortReconcile(task, "off_duty")
            return
        }
        if (!task.started) {
            if (!canStartReconcile(lead)) return
            beginReconcile(lead, task)
        }
        // 对账期间把班长的临时意图顶住，别的 step 一看 overrideIntent 就知道他正忙
        lead.overrideIntent = "reconcile"
        lead.overrideUntil = tod() + 1800
        when (task.phase) {
            "chase" -> {
                if (simSec - task.createdAt > Chaos.RECONCILE_CHASE_TIMEOUT_SEC) {
                    abortReconcile(task, "chase_timeout")
                    return
                }
                val dist = kotlin.math.hypot(lead.x - target.x, lead.y - target.y)
                lead.overrideTarget = nearestWalkable(target.x.toInt() to target.y.toInt())
                if (dist < Chaos.RECONCILE_CATCH_DIST) {
                    task.phase = "talk"
                    task.caughtAt = simSec
                    task.talkUntil = simSec + Chaos.RECONCILE_TALK_MIN +
                        rnd.nextDouble() * (Chaos.RECONCILE_TALK_MAX - Chaos.RECONCILE_TALK_MIN)
                    pickReconcileLines(task)
                    target.reconciling = true
                    target.reconcileCell = nearestWalkable(target.x.toInt() to target.y.toInt())
                    // 当事人停步：清掉临时意图与路径（手头的扫码/搬运进度由各 step 暂停）
                    target.overrideIntent = null
                    target.overrideUntil = 0
                    target.overrideTarget = null
                    target.path.clear()
                    lead.path.clear()
                    emitEvent(
                        "reconcile_meet", "by" to lead.cfg.id,
                        "target_worker_id" to target.cfg.id, "station" to task.stationId,
                        "item" to task.itemType, "serial" to task.serialNo, "dist" to J.n2(dist),
                    )
                    pushFeed("W01", "追上了 ${target.cfg.name}，当面问清楚")
                }
            }
            "talk" -> {
                target.reconciling = true
                if (target.reconcileCell == null) {
                    target.reconcileCell = nearestWalkable(target.x.toInt() to target.y.toInt())
                }
                // 双方相向：facing 互指（moveTo 停步后不会再被覆盖）
                val ang = Math.toDegrees(kotlin.math.atan2(target.y - lead.y, target.x - lead.x))
                lead.facing = ang
                target.facing = ang + 180.0
                if (simSec >= task.talkUntil) {
                    task.phase = "close"
                    task.closeUntil = simSec + Chaos.RECONCILE_CLOSE_MIN +
                        rnd.nextDouble() * (Chaos.RECONCILE_CLOSE_MAX - Chaos.RECONCILE_CLOSE_MIN)
                    chooseClosure(task)
                }
            }
            "close" -> {
                target.reconciling = true
                // G：对账补扫也必须在工站旁——当事人先走到 work_pos 附近再按扳机
                if (task.closedBy == "rescan" && task.closeSerial != null) {
                    val st = stations.firstOrNull { it.id == task.stationId }
                    if (st != null && !canScanAt(target, st)) {
                        val spot = scanSpot(st)
                        if (target.reconcileCell != spot) {
                            target.reconcileCell = spot
                            target.path.clear()
                            emitEvent(
                                "reconcile_goto_scan", "by" to target.cfg.id,
                                "station" to st.id, "serial" to task.closeSerial,
                            )
                        }
                        return
                    }
                }
                if (simSec >= task.closeUntil) finishReconcile(task, target)
            }
        }
    }

    /** 对账结束那一 tick：当事人补扫（已有 scan/in 路径）或班长当场点检 -1 */
    private fun finishReconcile(task: ReconcileTask, target: WorkerAgent) {
        val lead = leadWorker ?: return
        var ok = false
        var closedBy = task.closedBy
        val sn = task.closeSerial
        if (closedBy == "rescan" && sn != null) {
            ok = rescanBy(target.cfg.id, task.stationId, task.itemType, sn, task.closeFrom)
            if (ok) {
                emitEvent(
                    "rescan_in", "station" to task.stationId, "serial" to sn,
                    "item" to task.itemType, "by" to target.cfg.id, "via" to "reconcile",
                )
                negativeSightings.filter {
                    it.stationId == task.stationId && it.itemType == task.itemType && !it.handled
                }.forEach { it.handled = true }
                pushFeed("W01", "找 ${target.cfg.name} 对账，现场补扫平账")
            } else {
                emitEvent(
                    "rescan_failed", "station" to task.stationId, "serial" to sn,
                    "via" to "reconcile",
                )
                closedBy = "spot_check"                     // 实物补不上 → 退回点检兜底
            }
        }
        if (!ok) {
            closedBy = "spot_check"
            // 空气件的 -1 在「点检坐实」那一步就落过账了（PHANTOM 告警正是那次点检的回执），
            // 当面对账只做确认与指认，绝不重复扣款（重复扣只会把站内账面越扣越负、告警连环刷）。
            ok = if (task.alertCode == "PHANTOM") {
                confirmRevealedPhantom(task, target, lead)
            } else {
                doReconcileSpotCheck(task, target, lead)
            }
        }
        val duration = kotlin.math.round((simSec - task.createdAt) * 10.0) / 10.0
        reconcileDoneCount += 1
        emitEvent(
            "reconcile_done", "by" to lead.cfg.id, "target_worker_id" to target.cfg.id,
            "station" to task.stationId, "item" to task.itemType, "serial" to task.serialNo,
            "alert_code" to task.alertCode, "closed_by" to closedBy, "ok" to ok,
            "duration_sec" to duration,
        )
        if (!ok) pushFeed("W01", "找 ${target.cfg.name} 对账没闭环（$closedBy 失败）")
        if (task.serialNo != null) {
            reconciledSerials.add(task.serialNo)
            while (reconciledSerials.size > 300) reconciledSerials.remove(reconciledSerials.first())
        }
        cleanupReconcile(lead, target)
        reconcileTask = if (reconcileQueue.isNotEmpty()) reconcileQueue.removeAt(0) else null
    }

    /** PHANTOM 闭环：点检坐实已扣过 -1，这里只把当事人当面指认清楚并销线索 */
    private fun confirmRevealedPhantom(
        task: ReconcileTask,
        target: WorkerAgent,
        lead: WorkerAgent,
    ): Boolean {
        val st = stations.firstOrNull { it.id == task.stationId } ?: return false
        val type = task.itemType
        negativeSightings.filter { it.stationId == st.id && it.itemType == type && !it.handled }
            .forEach { it.handled = true }
        phantomSightings.filter { it.stationId == st.id && it.itemType == type && !it.handled }
            .forEach { it.handled = true }
        emitEvent(
            "spot_check_confirmed", "station" to st.id, "item" to type, "kind" to "reconcile",
            "serial" to task.serialNo, "by" to lead.cfg.id, "accountable" to target.cfg.id,
            "deducted" to false, "why" to "phantom_already_revealed",
        )
        pushFeed("W01", "找 ${target.cfg.name} 对账，空气件当场认账（-1 已在点检坐实时扣过）")
        return true
    }

    /** 无实物可补（空气件 / 找不到件）：班长当场 spot_check(delta=-1)，报告写清依据并指认当事人 */
    private fun doReconcileSpotCheck(
        task: ReconcileTask,
        target: WorkerAgent,
        lead: WorkerAgent,
    ): Boolean {
        val st = stations.firstOrNull { it.id == task.stationId } ?: return false
        val type = task.itemType
        if (!(st.cfg.requires.contains(type) || st.cfg.produces.contains(type))) {
            emitEvent(
                "spot_check_skipped", "station" to st.id, "item" to type,
                "kind" to "reconcile", "why" to "no_in_ledger",
            )
            return false
        }
        val key = "${st.id}/$type"
        if (simSec - (spotCheckCooldown[key] ?: -1e9) < Chaos.SPOT_CHECK_COOLDOWN_SEC) {
            emitEvent(
                "spot_check_skipped", "station" to st.id, "item" to type,
                "kind" to "reconcile", "why" to "cooldown",
            )
            return false
        }
        val report = "班长当面对账（${task.alertCode}）：${st.cfg.name} ${itemLabel(type)} 账实不符，" +
            "件号 ${task.serialNo ?: "未知"}，告警 ${task.alertCode}，" +
            "当事人 ${target.cfg.name}（${target.cfg.id}）无实物可补，按契约 delta=-1 当场点检扣款"
        val ok = kanban?.spotCheck(
            st.id, type, report, target.cfg.id, lead.cfg.id, simSec.toLong(),
        ) ?: true
        spotCheckCooldown[key] = simSec
        if (!ok) {
            emitEvent("spot_check_failed", "station" to st.id, "item" to type, "via" to "reconcile")
            return false
        }
        spotCheckCount += 1
        negativeSightings.filter { it.stationId == st.id && it.itemType == type && !it.handled }
            .forEach { it.handled = true }
        phantomSightings.filter { it.stationId == st.id && it.itemType == type && !it.handled }
            .forEach { it.handled = true }
        emitEvent(
            "spot_check", "station" to st.id, "item" to type, "kind" to "reconcile",
            "serial" to task.serialNo, "by" to lead.cfg.id, "accountable" to target.cfg.id,
            "report" to report,
        )
        pushFeed("W01", "找 ${target.cfg.name} 对账，当场点检 -1 扣款")
        return true
    }

    /** 放弃一单（人走了/下班/追太久）：落 reconcile_done(ok=false, closed_by=none)，把状态还回去 */
    private fun abortReconcile(task: ReconcileTask, why: String) {
        val lead = leadWorker
        val target = workers.firstOrNull { it.cfg.id == task.targetWorkerId }
        emitEvent(
            "reconcile_done", "by" to lead?.cfg?.id, "target_worker_id" to task.targetWorkerId,
            "station" to task.stationId, "item" to task.itemType, "serial" to task.serialNo,
            "alert_code" to task.alertCode, "closed_by" to "none", "ok" to false,
            "duration_sec" to (kotlin.math.round((simSec - task.createdAt) * 10.0) / 10.0),
            "why" to why,
        )
        if (lead != null) cleanupReconcile(lead, target)
        reconcileTask = if (reconcileQueue.isNotEmpty()) reconcileQueue.removeAt(0) else null
    }

    /** 收尾：双方停步状态/气泡/班长临时意图全部还原，班长接着巡视/查岗 */
    private fun cleanupReconcile(lead: WorkerAgent, target: WorkerAgent?) {
        target?.reconciling = false
        target?.reconcileCell = null
        target?.bubble = null
        lead.reconciling = false
        lead.reconcileCell = null
        lead.overrideIntent = null
        lead.overrideUntil = 0
        lead.overrideTarget = null
        lead.bubble = null
        reconcileLeadLine = ""
        reconcileWorkerLine = ""
    }

    /** 该 (工站, 物料) 已被对账单占住：现场补扫队列先别自动消化，留给班长当面闭环 */
    private fun reconcileReserved(stationId: String, itemType: String): Boolean {
        val cur = reconcileTask
        if (cur != null && cur.stationId == stationId && cur.itemType == itemType) return true
        return reconcileQueue.any { it.stationId == stationId && it.itemType == itemType }
    }

    // ------------------------------------------------------------------
    // Step 3 · 负库存闭环（补扫优先 → 班长平账 +1）
    //
    // 数据源只认 DISHONESTY 的结构化字段（station_id / item_type / deficit_qty）。
    // 与上面的「当面对账(-1)」「丢件复核」状态机完全分开，互不接管：
    //   ① 有实物漏扫件 → 派该站最近的合格在岗人现场补扫（已有 scan/in 补扫路径）；
    //   ② 补完账回正/变浅 → 结束不找人；无实物可补或补完仍负 → 班长 W01 找当事人平负账。
    // ------------------------------------------------------------------

    /** 接一张负库存单（结构化去重 + 队列上限 + 300 模拟秒去抖） */
    private fun acceptDeficit(a: KanbanAlert) {
        if (!onDutyNow()) return
        val stationId = a.stationId ?: return
        val itemType = a.itemType ?: return              // 契约 v1.3：绝不从 msg 抠物料名
        val st = stations.firstOrNull { it.id == stationId } ?: return
        val key = "$stationId/$itemType"
        if (simSec - (deficitDebounce[key] ?: -1e9) < Chaos.DEFICIT_COOLDOWN_SEC) return
        val cur = deficitCase
        if (cur != null && cur.stationId == stationId && cur.itemType == itemType) return
        if (deficitQueue.any { it.stationId == stationId && it.itemType == itemType }) return
        if (cur != null && deficitQueue.size >= Chaos.DEFICIT_QUEUE_MAX) return
        deficitDebounce[key] = simSec
        val case = DeficitCase(stationId, itemType, a.deficitQty ?: 1, simSec)
        if (cur == null) {
            deficitCase = case
            startDeficit(case)
        } else {
            deficitQueue.add(case)
        }
    }

    /** 新单开工：先看有没有实物可补，没有就直接转班长平账 */
    private fun startDeficit(c: DeficitCase) {
        val st = stations.firstOrNull { it.id == c.stationId } ?: return abortDeficit(c, "no_station")
        c.reporterId = reporterFor(st)
        c.localInAtAccept = st.countIn(c.itemType)
        val skips = deficitSkips(c)
        if (skips.isEmpty()) {
            escalateDeficit(c, "no_physical_part")     // 该站该品类根本没有在途漏扫件
            return
        }
        // 有实物漏扫：先锁住本站出库扫码（别继续把账扣得更深），再派最近的合格在岗人补扫
        if (!st.shortageLock) {
            st.shortageLock = true
            emitEvent(
                "shortage_lock", "station" to st.id, "item" to c.itemType,
                "serial" to skips.first().serial, "ready_in" to 0.0,
            )
        }
        assignDeficitRescan(c, st)
    }

    /** 派该站最近的合格在岗人去做现场补扫（找不到人就在 DEFICIT_PICK_TIMEOUT_SEC 后转班长） */
    private fun assignDeficitRescan(c: DeficitCase, st: StationSim) {
        val w = pickDeficitRescanWorker(st)
        if (w == null) {
            if (c.rescanAssignedAt < 0) c.rescanAssignedAt = simSec
            if (simSec - c.rescanAssignedAt > Chaos.DEFICIT_PICK_TIMEOUT_SEC) {
                escalateDeficit(c, "no_rescan_worker")
            }
            return
        }
        c.phase = "rescan"
        c.rescanWorkerId = w.cfg.id
        c.rescanAssignedAt = simSec
        w.overrideIntent = "deficit_rescan"
        w.overrideUntil = tod() + 3600
        w.overrideTarget = scanSpot(st)
        deficitRescanCount += 1
        emitEvent(
            "deficit_rescan_start", "station" to st.id, "item" to c.itemType,
            "worker" to w.cfg.id, "deficit_qty" to c.deficitQty, "parts" to deficitSkips(c).size,
        )
        pushFeed(w.cfg.id, "${st.cfg.name} ${itemLabel(c.itemType)} 账对不上，这批没入库，我补扫一下")
    }

    /** 该站该品类实物漏扫但未补扫的件（班长/工人补扫都走这个清单） */
    private fun deficitSkips(c: DeficitCase): List<SkippedPart> =
        skippedParts.filter { it.stationId == c.stationId && it.itemType == c.itemType }

    /** 当事人：上次在该站出库的实操人；没有就退回站长操作工 / 班长 */
    private fun reporterFor(st: StationSim): String {
        lastOutWorker[st.id]?.let { id -> if (workers.any { it.cfg.id == id }) return id }
        return st.operator ?: leadWorker?.cfg?.id ?: "W01"
    }

    /** 该站最近的合格（certified_stations 含本站）在岗人：排除班长/安全员/厂长与手上有活的人 */
    private fun pickDeficitRescanWorker(st: StationSim): WorkerAgent? {
        val spot = scanSpot(st)
        return workers.asSequence()
            .filter { !it.absent && it !== leadWorker }
            .filter { it.cfg.role != "lead" && it.cfg.role != "safety" && it.cfg.role != "boss" }
            .filter { isCertified(it, st.id) }
            .filter { it.carryJobs.isEmpty() && it.huntTarget == null && !it.reconciling && !it.deficitHold }
            .filter { inScans[it.cfg.id] == null }
            .filter {
                it.overrideIntent == null || it.overrideIntent == "work" ||
                    it.overrideIntent == "deficit_rescan"
            }
            .minByOrNull {
                kotlin.math.hypot(it.x - (spot.first + 0.5), it.y - (spot.second + 0.5))
            }
    }

    /** 该 (站, 品类) 正被负库存单占着：自动补扫队列先别抢（留给派出去的现场人） */
    private fun deficitReserved(stationId: String, itemType: String): Boolean {
        val cur = deficitCase
        if (cur != null && cur.stationId == stationId && cur.itemType == itemType) return true
        return deficitQueue.any { it.stationId == stationId && it.itemType == itemType }
    }

    /** 每 tick 推进负库存单；产线其它状态机照常跑 */
    private fun stepDeficit() {
        if (deficitCase == null && deficitQueue.isNotEmpty()) {
            val next = deficitQueue.removeAt(0)
            deficitCase = next
            startDeficit(next)
        }
        val c = deficitCase ?: return
        if (!onDutyNow()) { abortDeficit(c, "off_duty"); return }
        when (c.phase) {
            "rescan" -> stepDeficitRescan(c)
            "supervisor", "talk" -> stepDeficitSupervisor(c)
            else -> abortDeficit(c, "bad_phase:" + c.phase)
        }
    }

    /** 补扫阶段：派出去的人走到工站旁再逐件 scan/in；补完按亏空深浅决定收工还是转班长 */
    private fun stepDeficitRescan(c: DeficitCase) {
        val st = stations.firstOrNull { it.id == c.stationId } ?: return abortDeficit(c, "no_station")
        val workerId = c.rescanWorkerId
        if (workerId == null) {
            assignDeficitRescan(c, st)
            return
        }
        val w = workers.firstOrNull { it.cfg.id == workerId }
        if (w == null || w.absent) {
            c.rescanWorkerId = null
            if (simSec - c.createdAt > Chaos.DEFICIT_RESCAN_TIMEOUT_SEC) {
                escalateDeficit(c, "rescan_worker_gone")
            }
            return
        }
        // 保活：人还在路上就持续把目标点压在工站扫描位（不远程代扫）
        w.overrideIntent = "deficit_rescan"
        w.overrideUntil = tod() + 3600
        w.overrideTarget = scanSpot(st)
        if (!canScanAt(w, st)) {
            if (simSec - c.rescanAssignedAt > Chaos.DEFICIT_RESCAN_TIMEOUT_SEC) {
                emitEvent(
                    "deficit_rescan_timeout", "station" to st.id,
                    "item" to c.itemType, "worker" to workerId,
                )
                escalateDeficit(c, "rescan_timeout")
            }
            return
        }
        // 到场：走已有补扫路径（guardScanAt + revive + scan/in）；每 tick 最多 3 件
        var done = 0
        for (skip in deficitSkips(c)) {
            if (done >= 3) break
            if (rescanBy(w.cfg.id, st.id, skip.itemType, skip.serial, skip.from)) {
                c.rescanned += 1
                done += 1
                emitEvent(
                    "rescan_in", "station" to st.id, "serial" to skip.serial,
                    "item" to skip.itemType, "by" to w.cfg.id, "via" to "deficit",
                )
            } else {
                c.failedRescans += 1
                emitEvent(
                    "rescan_failed", "station" to st.id, "serial" to skip.serial,
                    "via" to "deficit",
                )
                // 同一件反复补不上：把这条漏扫线索移出队列，别无限重试同一件
                skippedParts.removeAll { it.serial == skip.serial }
                rescanQueue.removeAll { it.serial == skip.serial }
                break
            }
        }
        if (deficitSkips(c).isNotEmpty()) return
        val left = (c.deficitQty - c.rescanned).coerceAtLeast(0)
        if (c.rescanned > 0) {
            // 补扫把漏掉的实物补回账面：回正或缺口变浅 → 结束，不再找人
            if (st.shortageLock) st.shortageLock = false
            settleDeficit(c, "rescan", c.rescanned, w.cfg.id, left)
        } else {
            escalateDeficit(c, if (c.failedRescans > 0) "rescan_failed" else "no_physical_part")
        }
    }

    /** 无实物可补 / 补完仍负：派班长 W01 走到该站找当事人面对面对账，谈完 +1 平账 */
    private fun escalateDeficit(c: DeficitCase, why: String) {
        val st = stations.firstOrNull { it.id == c.stationId } ?: return abortDeficit(c, "no_station")
        // 补扫人手里的临时意图收回来（人还站着，不用再跑）
        c.rescanWorkerId?.let { id ->
            workers.firstOrNull { it.cfg.id == id }?.let { w ->
                if (w.overrideIntent == "deficit_rescan") {
                    w.overrideIntent = null
                    w.overrideUntil = 0
                    w.overrideTarget = null
                }
            }
        }
        val reporter = c.reporterId ?: reporterFor(st)
        c.reporterId = reporter
        c.phase = "supervisor"
        c.supervisorSince = simSec
        emitEvent(
            "deficit_went_to_supervisor", "station" to st.id, "item" to c.itemType,
            "reporter" to reporter, "why" to why,
            "deficit_qty" to c.deficitQty, "rescanned" to c.rescanned,
        )
        pushFeed("W01", "${st.cfg.name} ${itemLabel(c.itemType)} 账对不上（$why），无实物可补，去平账")
    }

    /** 班长阶段：走到当事人 → 面对面 3~4 模拟秒 → spot_check(delta=+1) 平负账 1 件 */
    private fun stepDeficitSupervisor(c: DeficitCase) {
        val lead = leadWorker ?: return abortDeficit(c, "no_lead")
        val st = stations.firstOrNull { it.id == c.stationId } ?: return abortDeficit(c, "no_station")
        if (simSec - c.supervisorSince > Chaos.DEFICIT_SETTLE_TIMEOUT_SEC) {
            emitEvent(
                "deficit_settle_timeout", "station" to st.id, "item" to c.itemType,
                "reporter" to c.reporterId,
            )
            return abortDeficit(c, "supervisor_timeout")
        }
        val reporter = c.reporterId?.let { id -> workers.firstOrNull { it.cfg.id == id } }
        val reporterHere = reporter != null && !reporter.absent
        if (c.phase == "supervisor") {
            // 班长手上别的活没忙完就先等（有货/揪人/丢件复核/点检/旧对账）
            if (lead.carryJobs.isNotEmpty() || lead.huntTarget != null) return
            if (recoverTarget != null || spotTask != null || lostReview != null ||
                reconcileTask?.started == true
            ) return
            if (lead.overrideIntent != null && lead.overrideIntent != "deficit_settle" &&
                tod() < lead.overrideUntil
            ) return
            val stationSpot = scanSpot(st)
            val target = if (reporterHere) {
                nearestWalkable(reporter!!.x.toInt() to reporter.y.toInt())
            } else {
                stationSpot
            }
            lead.overrideIntent = "deficit_settle"
            lead.overrideUntil = tod() + Chaos.DEFICIT_SETTLE_TIMEOUT_SEC.toInt()
            lead.overrideTarget = target
            val dist = if (reporterHere) {
                kotlin.math.hypot(lead.x - reporter!!.x, lead.y - reporter.y)
            } else {
                kotlin.math.hypot(
                    lead.x - (stationSpot.first + 0.5), lead.y - (stationSpot.second + 0.5),
                )
            }
            if (dist > Chaos.DEFICIT_CATCH_DIST) return
            // 追上了：当场对账 3~4 模拟秒（当事人原地停步配合）
            c.phase = "talk"
            c.caughtAt = simSec
            c.talkUntil = simSec + Chaos.DEFICIT_TALK_MIN +
                rnd.nextDouble() * (Chaos.DEFICIT_TALK_MAX - Chaos.DEFICIT_TALK_MIN)
            if (reporterHere) {
                reporter!!.deficitHold = true
                reporter.deficitHoldCell =
                    nearestWalkable(reporter.x.toInt() to reporter.y.toInt())
                c.reporterHeld = true
                reporter.bubbleOverride = "我看看账…"
                reporter.bubbleOverrideUntil = simSec + 8
            }
            emitEvent(
                "deficit_face_to_face", "station" to st.id, "item" to c.itemType,
                "reporter" to c.reporterId, "by" to lead.cfg.id,
                "dist" to J.n2(dist), "talk_sec" to J.n2(c.talkUntil - simSec),
            )
            pushFeed("W01", "这账对不上，过来对一下（${st.cfg.name} ${itemLabel(c.itemType)}）")
            return
        }
        // talk：双方原地站定，时间到就平账
        lead.overrideIntent = "deficit_settle"
        lead.overrideUntil = tod() + Chaos.DEFICIT_SETTLE_TIMEOUT_SEC.toInt()
        lead.overrideTarget = nearestWalkable(lead.x.toInt() to lead.y.toInt())
        if (reporterHere && reporter!!.deficitHold) {
            reporter.deficitHoldCell = reporter.deficitHoldCell ?: nearestWalkable(
                reporter.x.toInt() to reporter.y.toInt(),
            )
        }
        if (simSec < c.talkUntil) return
        settleDeficitBySpotCheck(c, st, reporter, lead)
    }

    /** 班长平账：spot_check(delta=+1)，责任人 = 当事人，报告写清「无实物可补」 */
    private fun settleDeficitBySpotCheck(
        c: DeficitCase,
        st: StationSim,
        reporter: WorkerAgent?,
        lead: WorkerAgent,
    ) {
        val type = c.itemType
        if (!(st.cfg.requires.contains(type) || st.cfg.produces.contains(type))) {
            emitEvent(
                "spot_check_skipped", "station" to st.id, "item" to type,
                "kind" to "deficit", "why" to "no_in_ledger",
            )
            return abortDeficit(c, "no_in_ledger")
        }
        // 走到/work 到平账之间，缺口可能已经被在途到货填平：账不欠了就不许再 +1（否则凭空造死库存）
        val cur = backendInBuf(st.id, type)
        if (cur != null && cur >= 0) {
            emitEvent(
                "deficit_already_clear", "station" to st.id, "item" to type, "in_buf" to cur,
            )
            pushFeed("W01", "${st.cfg.name} ${itemLabel(type)} 账已经平了，不用再动")
            return settleDeficit(c, "recovered", 0, c.reporterId)
        }
        val accountable = c.reporterId ?: st.operator ?: lead.cfg.id
        val report = "班长现场核账：${st.cfg.name} ${itemLabel(type)} 无实物可补，平负账 1 件"
        val ok = kanban?.spotCheck(
            st.id, type, report, accountable, lead.cfg.id, simSec.toLong(), delta = 1,
        ) ?: true
        if (!ok) {
            emitEvent("spot_check_failed", "station" to st.id, "item" to type, "via" to "deficit")
            return abortDeficit(c, "spot_check_failed")
        }
        spotCheckCount += 1
        emitEvent(
            "spot_check", "station" to st.id, "item" to type, "kind" to "deficit",
            "delta" to 1, "by" to lead.cfg.id, "accountable" to accountable,
            "reporter" to c.reporterId, "report" to report,
        )
        pushFeed("W01", "${st.cfg.name} ${itemLabel(type)} 无实物可补，平负账 1 件，扣 $accountable")
        settleDeficit(c, "spot_check", 1, accountable)
    }

    /** 拉到后端该站该品类当前账面 in_buf（静默 GET /kanban/state）；离线/取不到返回 null */
    private fun backendInBuf(stationId: String, itemType: String): Int? {
        val node = kanban?.stateQuiet() ?: return null
        val arr = node["stations"] ?: return null
        if (!arr.isArray) return null
        for (s in arr) {
            if (s["station_id"]?.takeIf { !it.isNull }?.asText() != stationId) continue
            val ib = s["in_buf"] ?: return 0
            if (!ib.isObject) return 0
            // /kanban/state 的 in_buf 只列非零项：没有该品类 = 账面 0
            return ib[itemType]?.takeIf { !it.isNull }?.asInt() ?: 0
        }
        return null
    }

    /** 收一单：清掉当事人的按住状态、解出库锁、落 deficit_settled，再接下一单 */
    private fun settleDeficit(
        c: DeficitCase,
        via: String,
        delta: Int,
        workerId: String?,
        deficitLeft: Int = -1,
    ) {
        releaseDeficitHold(c)
        val st = stations.firstOrNull { it.id == c.stationId }
        if (st != null && deficitSkips(c).isEmpty()) st.shortageLock = false
        deficitSettledCount += 1
        emitEvent(
            "deficit_settled", "station" to c.stationId, "item" to c.itemType,
            "worker" to workerId, "delta" to delta, "via" to via,
            "deficit_qty" to c.deficitQty, "rescanned" to c.rescanned,
            "deficit_left" to if (deficitLeft >= 0) deficitLeft else null,
        )
        finishDeficit()
    }

    /** 放弃一单（下班/人没了/超时/账本没法扣）：留事件，别把班长钉死 */
    private fun abortDeficit(c: DeficitCase, why: String) {
        releaseDeficitHold(c)
        c.rescanWorkerId?.let { id ->
            workers.firstOrNull { it.cfg.id == id }?.let { w ->
                if (w.overrideIntent == "deficit_rescan") {
                    w.overrideIntent = null
                    w.overrideUntil = 0
                    w.overrideTarget = null
                }
            }
        }
        leadWorker?.let { lead ->
            if (lead.overrideIntent == "deficit_settle") {
                lead.overrideIntent = null
                lead.overrideUntil = 0
                lead.overrideTarget = null
            }
        }
        emitEvent(
            "deficit_aborted", "station" to c.stationId, "item" to c.itemType,
            "phase" to c.phase, "why" to why, "deficit_qty" to c.deficitQty,
        )
        finishDeficit()
    }

    private fun releaseDeficitHold(c: DeficitCase) {
        if (!c.reporterHeld) return
        c.reporterId?.let { id ->
            workers.firstOrNull { it.cfg.id == id }?.let { w ->
                w.deficitHold = false
                w.deficitHoldCell = null
            }
        }
        c.reporterHeld = false
    }

    /** 把当前单放掉、立刻接队首（排队的单不再重复走接单去抖） */
    private fun finishDeficit() {
        deficitCase = if (deficitQueue.isNotEmpty()) deficitQueue.removeAt(0) else null
        deficitCase?.let { startDeficit(it) }
    }

    // ------------------------------------------------------------------
    // WP-3 · 规则 1：先囤积，再批量扫码出库
    // ------------------------------------------------------------------

    private fun isCertified(w: WorkerAgent, stationId: String): Boolean =
        w.cfg.certifiedStations.contains(stationId)

    /**
     * 出库扫码人（修正 WP-2 遗留坑）：先挑 certified_stations 含本站的人，HSE 才不会被无证刷屏盖掉。
     * 顺序：① 本站持证操作工 → ② 无证代班的人（规则 6，交给后端判 HSE）→ ③ 本站其他持证同事
     *      → ④ 持证的搬运/跑腿 → ⑤ 持证的游走岗 → ⑥ 自己工站正停着的持证人 → ⑦ 班长 → ⑧ 无证操作工 → W01
     */
    private fun pickScanWorker(stationId: String): String {
        // 同一个贴标人一次只挂一个工站：一对多会让 desired() 只认第一个任务，
        // 另一个站永远等不到人（ST02/ST05 永久占坑的根因）。
        val busy = stationScans.values.map { it.workerId }.toSet()
        val op = stations.firstOrNull { it.id == stationId }?.operator
            ?.let { id -> workers.firstOrNull { it.cfg.id == id } }
        if (op != null && isCertified(op, stationId) && !busy.contains(op.cfg.id)) return op.cfg.id
        if (op != null && coverers.containsKey(op.cfg.id) && !busy.contains(op.cfg.id)) return op.cfg.id
        val free = workers.filter {
            !it.absent && isCertified(it, stationId) && it.carryJobs.isEmpty() && it.huntTarget == null &&
                (it.overrideIntent == null || it.overrideIntent == "work") &&
                it.cfg.role != "boss" && it.cfg.role != "safety" && !busy.contains(it.cfg.id)
        }
        free.firstOrNull { it.stationId == stationId }?.let { return it.cfg.id }
        // 规则 6：没资质的人在自己工位上手打标（硬刷自己的卡）——限量，避免 HSE 刷屏
        if (op != null && !isCertified(op, stationId) && !busy.contains(op.cfg.id) &&
            unlicensedBatches < Chaos.UNLICENSED_BATCH_MAX &&
            rnd.nextDouble() < Chaos.UNLICENSED_BATCH_PROB
        ) {
            unlicensedBatches += 1
            emitEvent(
                "unlicensed_batch", "worker" to op.cfg.id, "station" to stationId,
                "n" to unlicensedBatches,
            )
            return op.cfg.id
        }
        free.firstOrNull {
            it.cfg.job.contains("搬运") || it.cfg.job.contains("跑腿") || it.cfg.job.contains("找料")
        }?.let { return it.cfg.id }
        free.firstOrNull { it.stationId == null && it.cfg.role != "lead" }?.let { return it.cfg.id }
        free.firstOrNull { w ->
            w.stationId?.let { sid -> stations.firstOrNull { it.id == sid }?.state != "RUNNING" } == true
        }?.let { return it.cfg.id }
        free.firstOrNull { it.cfg.role == "lead" }?.let { return it.cfg.id }
        free.firstOrNull()?.let { return it.cfg.id }
        // 持证的人都腾不出手：退一步挑「没在贴标的人」，实在没有才叠任务（叠了也会被超时改派拆开）
        workers.firstOrNull {
            !it.absent && !busy.contains(it.cfg.id) && it.cfg.role != "boss" && it.cfg.role != "safety"
        }?.let { return it.cfg.id }
        if (op != null && !busy.contains(op.cfg.id)) return op.cfg.id
        return "W01"
    }

    /**
     * 工牌口径（C10 / C11）：返回「刷上去的那张牌的主人」——也就是上报给看板的 worker_id。
     * 现实终端只读得到刷上去的牌子，借卡代扫时看板只能看到牌主；实操人只留在物理 JSONL 里
     * （borrow_card 的 real_worker），不再作为 HSE 依据上报后端。
     *
     * - 持证的人：刷自己的卡
     * - 无证的人：**每次扫码**独立判定（不乘 dt）——90% 借同站/附近（Chaos.BORROW_CARD_NEAR_CELLS 格）
     *   在场持证工友的牌，
     *   10% 或找不到持证工友时硬刷自己的卡（看板冒稀缺而真实的 HSE）
     * - 借卡不放松物理校验：调用前 guardScanAt 已保证实操人就在目标工站 1 格内；
     *   候选人也必须「在场」（!absent），绝不凭空引用不在场的人
     */
    private fun pickCardOwner(w: WorkerAgent, stationId: String, itemType: String): String {
        if (isCertified(w, stationId)) return w.cfg.id
        if (rnd.nextDouble() < Chaos.BORROW_CARD_PROB) {
            val cands = workers.filter {
                it !== w && !it.absent && isCertified(it, stationId) &&
                    (it.stationId == stationId ||
                        kotlin.math.hypot(it.x - w.x, it.y - w.y) <= Chaos.BORROW_CARD_NEAR_CELLS)
            }
            val lender = if (cands.isEmpty()) null else cands[rnd.nextInt(cands.size)]
            if (lender != null) {
                borrowCount += 1
                w.bubble = "借${lender.cfg.name}工牌滴一下"
                emitEvent(
                    "borrow_card", "real_worker" to w.cfg.id, "card_owner" to lender.cfg.id,
                    "station" to stationId, "item" to itemType,
                )
                return lender.cfg.id
            }
        }
        emitEvent(
            "no_cert_card", "real_worker" to w.cfg.id, "card_owner" to w.cfg.id,
            "station" to stationId, "item" to itemType,
        )
        return w.cfg.id
    }

    private fun batchTargetFor(st: StationSim): Int {
        val op = st.operator?.let { id -> workers.firstOrNull { it.cfg.id == id } }
            ?: workers.firstOrNull { it.stationId == st.id && !it.absent }
        return Chaos.batchTarget(op?.cfg?.batchHabit ?: 0.4, st.cfg.batchScanMin, st.cfg.batchScanMax)
    }

    /** 下游是否在等这个站的货（断料或该品类在途为 0） */
    private fun consumerUrged(donor: StationSim): Boolean {
        val types = donor.cfg.produces
        if (types.isEmpty()) return false
        for (c in stations) {
            if (c === donor) continue
            val need = c.cfg.requires.filter { types.contains(it) }
            if (need.isEmpty()) continue
            if (c.state == "STARVED") return true
            for (tp in need) if (c.countIn(tp) + inFlightTo(c.id, tp) <= 0) return true
        }
        return false
    }

    /** 触发条件：囤够批次 / 临近午休下班 / 下游催料 / 快堵死 */
    private fun maybeScanStations() {
        if (!onDutyNow()) return
        val t = tod()
        val nearBreak = (t >= cfg.shift.morningEnd - Chaos.BREAK_FLUSH_SEC && t < cfg.shift.morningEnd) ||
            (t >= cfg.shift.end - Chaos.BREAK_FLUSH_SEC && t < cfg.shift.end)
        for (st in stations) {
            if (st.cfg.produces.isEmpty() || st.unscannedOut.isEmpty()) continue
            if (stationScans.containsKey(st.id)) continue
            if (st.inspecting) continue                         // WP-6：开工点检期间先不贴标
            val pile = st.unscannedOut.size
            val batch = batchTargetFor(st)
            val blocking = st.outTotal + st.reservedOut.values.sum() >=
                (st.cfg.outCap - Chaos.BLOCK_FLUSH_SLACK).coerceAtLeast(1)
            val urged = consumerUrged(st)
            // ---- WP-4：扫码枪离线。工人此刻未必知情：照常干活、照常堆，等「按扳机」才失败
            if (st.scannerOffline) {
                if (st.scannerAware) continue                   // 已经发现了，等 W05 上门
                if (simSec < st.scannerHiddenUntil) continue    // 信息差窗口：还没人知道
                val wouldPull = blocking || nearBreak || urged || pile >= batch
                if (!wouldPull) continue
                val reporter = pickStationReporter(st) ?: continue
                if (!canScanAt(reporter, st)) continue          // 等人走到工站旁再按扳机（先走过去再扫）
                triggerScannerFailure(st, reporter)
                continue
            }
            if (simSec < st.labelStateUntil) continue           // 断网降级窗口里别硬刷
            // 漏扫造成的账面短缺：先锁住本站出库扫码，等补扫平账（同一件不重复报 DISHONESTY）
            if (st.shortageLock) {
                val stillShort = skippedParts.any { it.stationId == st.id } ||
                    rescanQueue.any { it.stationId == st.id }
                if (stillShort) continue else st.shortageLock = false
            }
            val forced = st.forceFlush
            val why = when {
                forced -> "修好补扫"
                blocking -> "快堵死"
                nearBreak -> "临近午休/下班"
                urged -> "下游催料"
                pile >= batch -> "囤够 $batch 件"
                else -> null
            } ?: continue
            val scanner = pickScanWorker(st.id)
            val task = StationScanTask(st.id, scanner, st.unscannedOut.toMutableList(), simSec)
            task.nextAt = simSec + 0.5
            task.lastProgressAt = simSec
            stationScans[st.id] = task
            st.forceFlush = false
            emitEvent(
                "batch_scan_start", "station" to st.id, "worker" to scanner, "n" to pile,
                "why" to why, "batch" to batch,
            )
            pushFeed(scanner, "${st.cfg.name} 堆了 $pile 件，开扫贴标（$why）")
            workers.firstOrNull { it.cfg.id == scanner }?.let { if (it.stationId != st.id) it.bubble = "去贴标" }
        }
    }

    private fun stepStationScans() {
        if (stationScans.isEmpty()) return
        for (task in stationScans.values.toList()) {
            val st = stations.firstOrNull { it.id == task.stationId }
            val w = workers.firstOrNull { it.cfg.id == task.workerId }
            if (st == null || w == null) { stationScans.remove(task.stationId); continue }
            if (w.absent || w.intent != "work") {
                if (simSec - task.lastProgressAt > 120) cancelStationScan(task, "工人离岗")
                continue
            }
            // 被班长揪去对账：手头打标暂停（任务保留，对账完接着扫）
            if (w.reconciling) continue
            if (!onDutyNow()) { cancelStationScan(task, "非作业时段"); continue }
            // G：先走过去再扫——人还没到工站 work_pos 附近就不按扳机（不远程代扫）
            // ST02/ST05 死锁：贴标人被别的事拉住一直走不到 → 超时改派，绝不永久占坑把下游饿死
            if (!canScanAt(w, st)) {
                val waited = simSec - task.lastProgressAt
                if (waited > Chaos.SCAN_TASK_STALL_SEC) {
                    stationScanTimeoutCount += 1
                    emitEvent(
                        "station_scan_timeout", "station" to st.id, "worker" to w.cfg.id,
                        "waited" to J.n2(waited),
                    )
                    reassignStationScan(st, task, w)
                }
                continue
            }
            if (st.scannerOffline) continue                     // 枪坏了/断网，等工程师
            if (st.shortageLock) continue                       // 账没平前不再出库扫码
            if (simSec < task.retryAfter || simSec < task.nextAt) continue
            val part = task.parts.getOrNull(task.idx)
            if (part == null) { finishStationScan(st, task); continue }
            if (part.serialNo != null) {                          // 已经被别处扫过
                task.idx += 1
                task.lastProgressAt = simSec
                if (task.idx >= task.parts.size) finishStationScan(st, task)
                continue
            }
            if (!scanOneOut(st, part, w)) {                       // 扫码失败：进 WAITING_LABEL，等窗口过去再续
                task.retryAfter = simSec + 30
                continue
            }
            task.idx += 1
            task.lastProgressAt = simSec
            task.nextAt = simSec + Chaos.scanPartSec(rnd)
            if (task.idx >= task.parts.size) finishStationScan(st, task)
        }
    }

    /** 扫一件出库：拿真实 serial_no → 实物从「未扫码堆积」移到「已扫码输出缓存」 */
    private fun scanOneOut(st: StationSim, part: PhysicalPart, w: WorkerAgent): Boolean {
        // G：物理硬约束最高优先级——账本零变更，落 scan_refused_not_at_station，绝不远程代扫
        if (!guardScanAt(w, st, "scan_out")) return false
        val k = kanban ?: return false
        // C10：上报口径统一——worker_id 就是刷上去那张牌的主人（牌主 = 看板唯一可知的实操人）。
        // 实操人只在物理 JSONL 的 scan_out 事件里留痕，绝不带给看板。
        val owner = pickCardOwner(w, st.id, part.itemType)
        val sn = k.scanOut(st.id, owner, part.itemType, simSec.toLong())
        if (sn == null) {
            markWaitingLabel(st, w.cfg.id)
            emitEvent("scan_out_failed", "station" to st.id, "worker" to w.cfg.id, "item" to part.itemType)
            return false
        }
        part.serialNo = sn
        part.stationId = st.id
        part.issuedAt = simSec
        st.unscannedOut.remove(part)
        st.outParts.add(part)
        scanOutCount += 1
        // Step 3：记下该站最近一次出库的实操人（班长平账时点名的「当事人」）
        lastOutWorker[st.id] = w.cfg.id
        emitEvent(
            "scan_out", "station" to st.id, "worker" to w.cfg.id, "nfc" to owner,
            "serial" to sn, "item" to part.itemType, "defect" to part.defect,
        )
        // 规则 5：顺手多刷一次空气件（phantom_prob 是「每次扫码」的事件概率，不乘 dt）。
        // 现实中枪在谁手里不一定，但「爱占便宜的人在这个工站」就够触发；取本站在场最高值，
        // 否则 W19（0.008）不在打标岗上，一班连一次空气件都刷不出来（实测 run5 = 0）。
        val phantomP = stationPhantomProb(st, w)
        if (phantomP > 0.0 && rnd.nextDouble() < phantomP) scanPhantom(st, w, owner)
        return true
    }

    /** 本站在场（含打标人）最高的 phantom_prob：枪在谁手里不知道，但人还在工位上 */
    private fun stationPhantomProb(st: StationSim, scanner: WorkerAgent): Double {
        var p = scanner.cfg.phantomProb
        for (w in workers) {
            if (w === scanner || w.absent) continue
            if (!nearStation(w, st, 3.0)) continue
            if (w.cfg.phantomProb > p) p = w.cfg.phantomProb
        }
        return p
    }

    /** 空气件：发号、计件、不扣料，外观与真码完全一致（契约 §7.3 第 5 步）。
     *  C10：枪里还是刚才那张牌（[cardOwner]），物理真相（isPhantom）只留本地、不再上报。 */
    private fun scanPhantom(st: StationSim, w: WorkerAgent, cardOwner: String) {
        if (!guardScanAt(w, st, "scan_out_phantom")) return
        val k = kanban ?: return
        val type = st.cfg.produces.firstOrNull() ?: return
        val sn = k.scanOut(st.id, cardOwner, type, simSec.toLong())
        if (sn == null) { markWaitingLabel(st, w.cfg.id); return }
        val p = PhysicalPart(sn, type, st.id, isPhantom = true)
        p.createdAt = simSec
        p.issuedAt = simSec
        st.outParts.add(p)
        st.addOut(type)                     // 账面也凭空多一件，下游才取得到（后端同样 +1）
        phantomCount += 1
        phantomSightings.add(PhantomSighting(sn, type, st.id, simSec))
        emitEvent("phantom_scan", "station" to st.id, "worker" to w.cfg.id, "serial" to sn, "item" to type)
        pushFeed(w.cfg.id, "手一滑多扫了一下，凭空多出一张码 ${sn}")
    }

    private fun finishStationScan(st: StationSim, task: StationScanTask) {
        stationScans.remove(st.id)
        emitEvent("batch_scan_done", "station" to st.id, "worker" to task.workerId, "n" to task.idx)
        val w = workers.firstOrNull { it.cfg.id == task.workerId }
        if (w != null && w.bubble == "去贴标") w.bubble = null
    }

    private fun cancelStationScan(task: StationScanTask, why: String) {
        stationScans.remove(task.stationId)
        emitEvent("batch_scan_cancel", "station" to task.stationId, "worker" to task.workerId, "why" to why)
        val w = workers.firstOrNull { it.cfg.id == task.workerId }
        if (w != null && w.bubble == "去贴标") w.bubble = null
    }

    /** 该工站最近 SCAN_REASSIGN_WINDOW_SEC 秒内改派了几次（防抖计数） */
    private fun recentReassigns(stationId: String): Int {
        val q = scanReassignAt[stationId] ?: return 0
        while (q.isNotEmpty() && simSec - q.first() > Chaos.SCAN_REASSIGN_WINDOW_SEC) q.removeFirst()
        if (q.isEmpty()) scanReassignAt.remove(stationId)
        return q.size
    }

    /**
     * 就近改派：只在本站有资质（或被允许代扫的顶班人）里挑，按到扫描点的距离取最近，
     * 且排除已经在给别人贴标的人（否则一个任务会被 desired() 抢成假进度）。
     */
    private fun pickReassignScanner(st: StationSim, excludeId: String): WorkerAgent? {
        val busy = stationScans.values.map { it.workerId }.toSet()
        val spot = scanSpot(st)
        val cands = workers.filter { w ->
            w.cfg.id != excludeId && !w.absent && !busy.contains(w.cfg.id) &&
                (isCertified(w, st.id) || coverers.containsKey(w.cfg.id)) &&
                w.cfg.role != "boss" && w.cfg.role != "safety" &&
                w.huntTarget == null && w.carryJobs.isEmpty() && !w.reconciling &&
                (w.overrideIntent == null || w.overrideIntent == "work")
        }
        return cands.minByOrNull {
            kotlin.math.hypot(it.x - (spot.first + 0.5), it.y - (spot.second + 0.5))
        }
    }

    /** 未到岗超时：能改派就改派，同一任务/120 秒内改派到 3 次就放弃、让该站重新排队 */
    private fun reassignStationScan(st: StationSim, task: StationScanTask, stuck: WorkerAgent) {
        val prev = stuck.cfg.id
        // 「120 秒窗口内」与「本任务累计」取大者：60 秒一档的超时不改这条上限就永远够不着
        val already = maxOf(recentReassigns(st.id), task.reassigns)
        val capped = already >= Chaos.SCAN_REASSIGN_MAX
        val next = if (capped) null else pickReassignScanner(st, prev)
        if (next == null) {
            stationScanGiveupCount += 1
            val reason = if (capped) "改派超 ${Chaos.SCAN_REASSIGN_MAX} 次" else "无合格贴标人"
            emitEvent(
                "station_scan_giveup", "station" to st.id, "reason" to reason,
                "count" to already, "worker" to prev,
            )
            cancelStationScan(task, "放弃贴标：$reason")
            return
        }
        task.workerId = next.cfg.id
        task.reassigns += 1
        task.lastProgressAt = simSec
        task.retryAfter = 0.0
        task.nextAt = simSec + 0.5
        scanReassignAt.getOrPut(st.id) { ArrayDeque() }.addLast(simSec)
        stationScanReassignCount += 1
        emitEvent("station_scan_reassign", "station" to st.id, "from" to prev, "to" to next.cfg.id)
        if (stuck.bubble == "去贴标") stuck.bubble = null
        if (next.stationId != st.id) next.bubble = "去贴标"
        pushFeed(next.cfg.id, "${st.cfg.name} 的贴标人没到岗，被叫去接手")
    }

    // ------------------------------------------------------------------
    // WP-3 · 规则 2：搬运工到下游，逐件扫入库（exec=scanning_in）
    // ------------------------------------------------------------------

    private fun startInScan(w: WorkerAgent, dest: StationSim, lead: TransferJob) {
        val jobsToDeliver = w.carryJobs.toMutableList()
        val task = InScanTask(w.cfg.id, dest.id, jobsToDeliver, simSec)
        task.nextAt = simSec + 1.0
        // 规则 4：这一趟最多漏扫一件（每趟夹一件忘扫）
        if (rnd.nextDouble() < w.cfg.skipScanProb) {
            task.skipIndex = rnd.nextInt(jobsToDeliver.size)
        }
        inScans[w.cfg.id] = task
        w.bubble = "扫入库"
        emitEvent("scan_in_start", "station" to dest.id, "worker" to w.cfg.id, "n" to jobsToDeliver.size)
    }

    private fun stepInScans() {
        if (inScans.isEmpty()) return
        for ((wid, task) in inScans.toList()) {
            val w = workers.firstOrNull { it.cfg.id == wid }
            if (w == null) { inScans.remove(wid); continue }
            val dest = stations.firstOrNull { it.id == task.dest }
            if (dest == null) { inScans.remove(wid); w.carryJobs.clear(); continue }
            if (w.absent || !onDutyNow()) { abortInScan(w, task); continue }
            // 对账期间暂停手头扫入库（任务保留，人走回来再续）
            if (w.reconciling) continue
            // G：先走到下游工站 work_pos 旁再按入库枪
            if (!canScanAt(w, dest)) continue
            // F：目标工站的入库扫码枪离线 → 立刻发现、禁止入库，件保持 in_transit 原地等
            if (dest.scannerOffline) {
                if (simSec >= task.retryAfter && !dest.scannerAware) {
                    dest.scannerAware = true
                    dest.labelStateUntil = simSec + 30
                    w.waitingLabelUntil = simSec + 30
                    blockedScanInCount += 1
                    val j = task.jobs.getOrNull(task.idx)
                    emitEvent(
                        "scan_in_blocked_scanner_offline", "station" to dest.id,
                        "worker" to w.cfg.id, "serial" to j?.part?.serialNo, "item" to j?.type,
                        "n" to task.jobs.size, "in_transit" to true,
                    )
                    reportScannerFault(dest, w, "scan_in")
                }
                task.retryAfter = simSec + 15
                continue
            }
            if (simSec < task.retryAfter || simSec < task.nextAt) continue
            deliverOne(w, task, dest)
            if (task.idx >= task.jobs.size) finishInScan(w, task, dest)
        }
    }

    /** 逐件交付：扫入库 → 放料（或漏扫 / 挑出次品丢废料框） */
    private fun deliverOne(w: WorkerAgent, task: InScanTask, dest: StationSim) {
        if (!guardScanAt(w, dest, "scan_in")) return
        val j = task.jobs.getOrNull(task.idx) ?: return
        val k = kanban ?: return
        val part = j.part
        val serial = part?.serialNo
        // 重试/跨天残留任务重放：这件实物已经入过账，绝不能再 scan/in 一次（契约 §8 只认一次）
        if (part != null && part.scannedIn && !j.noScanIn) {
            emitEvent(
                "scan_in_duplicate_blocked", "station" to dest.id, "serial" to part.serialNo,
                "item" to j.type, "worker" to w.cfg.id,
            )
            jobs.remove(j)
            task.idx += 1
            task.nextAt = simSec + Chaos.scanPartSec(rnd)
            return
        }
        val skipped = task.idx == task.skipIndex && !j.noScanIn
        if (part != null && serial != null) {
            if (skipped) {
                part.scannedIn = true      // 实物已计进本地缓存，看板靠后补扫补齐
                skipScanCount += 1
                skippedSerials.add(serial)
                val miss = SkippedPart(
                    serial, dest.id, j.type, j.from, simSec,
                    readyAt = simSec + Chaos.RESCAN_DELAY_MIN +
                        rnd.nextDouble() * (Chaos.RESCAN_DELAY_MAX - Chaos.RESCAN_DELAY_MIN),
                )
                skippedParts.add(miss)
                if (skippedParts.size > 200) skippedParts.removeAt(0)
                // 实物就摆在站里、账上却少一笔：直接排进补扫队列（DISHONESTY 仍按契约照常触发）
                if (rescanQueue.none { it.serial == serial }) rescanQueue.add(miss)
                emitEvent(
                    "skip_scan_in", "station" to dest.id, "worker" to w.cfg.id,
                    "serial" to serial, "item" to j.type,
                )
                pushFeed(w.cfg.id, "${serial} 忘了扫入库，放下就走")
            } else if (!j.noScanIn) {
                // 后端已经判丢的码：先复活再扫入，否则 409。
                // 班长已确认丢失（confirmed_lost）的件反过来：不能再 revive（409），直接扫入拿 refund 冲正。
                if (serial in lostSerials && serial !in confirmedLostSerials) {
                    val back = k.revive(serial, "lost", "W01", simSec.toLong(), fromStation = j.from)
                    if (!back) { task.retryAfter = simSec + 20; return }
                    lostSerials.remove(serial)
                    part.reviveCount += 1
                    emitEvent(
                        "lost_revive_auto", "serial" to serial, "station" to j.from,
                        "revive_count" to part.reviveCount,
                    )
                }
                val receipt = k.scanIn(dest.id, w.cfg.id, serial, simSec.toLong())
                if (receipt == null) {
                    markWaitingLabel(dest, w.cfg.id, serial)
                    task.retryAfter = simSec + 30
                    emitEvent(
                        "scan_in_failed", "station" to dest.id, "worker" to w.cfg.id,
                        "serial" to serial,
                    )
                    return
                }
                part.scannedIn = true
                scanInCount += 1
                lostSerials.remove(serial)
                lostReviewedSerials.add(serial)
                emitEvent(
                    "scan_in", "station" to dest.id, "worker" to w.cfg.id, "serial" to serial,
                    "item" to j.type, "from" to j.from,
                )
                if (receipt.refunded) onLostRefund(w, dest, j.type, serial, receipt)
                // 空气件骗进下游：下游留下永久正数死库存（等班长点检）
                phantomSightings.firstOrNull { it.serial == serial && !it.handled }?.let {
                    it.stationId = dest.id
                }
            }
        }
        // 规则 7：下游挑出次品 → 丢进工位旁废料框，班长来收
        val discover = part != null && part.defect && !part.isPhantom && !j.noScanIn && !skipped &&
            dest.cfg.requires.isNotEmpty() && dest.cfg.kind != "warehouse" &&
            rnd.nextDouble() < Chaos.DEFECT_DISCOVER_PROB
        if (discover) {
            defectFoundCount += 1
            part!!.stationId = dest.id
            discardBins.getOrPut(dest.id) { mutableListOf() }.add(part)
            emitEvent(
                "defect_found", "station" to dest.id, "worker" to w.cfg.id,
                "serial" to part.serialNo, "item" to j.type, "cause" to part.defectCause,
            )
            pushFeed(w.cfg.id, "${part.serialNo} 一看就是次品，丢进 ${dest.cfg.name} 废料框")
        } else if (part != null && j.noScanIn) {
            // 复活送 ST10 的次品：后端已记进 ST10 输入缓存，物理搬到就行
            part.scannedIn = true
            dest.addIn(j.type)
            qaQueue.add(part)
            emitEvent("qa_arrived", "station" to dest.id, "serial" to part.serialNo, "item" to j.type)
        } else if (part?.isPhantom != true) {
            dest.addIn(j.type)
        }
        // 空气件不投料：看板上它是「永久正数死库存」，本地一投料就会把这 +1 吃掉，
        // 后面点检 -1 变成凭空多扣一件 → 账面永久 -1，每个节拍都刷一条 DISHONESTY（实测一下午 261 条）。
        // 本地不投，点检坐实时正好把这 +1 销平，账实一致。
        jobs.remove(j)
        task.idx += 1
        task.nextAt = simSec + Chaos.scanPartSec(rnd)
    }

    private fun finishInScan(w: WorkerAgent, task: InScanTask, dest: StationSim) {
        inScans.remove(w.cfg.id)
        w.carryJobs.clear()
        w.bubble = null
        emitEvent("carry_done", "worker" to w.cfg.id, "to" to dest.id, "n" to task.jobs.size)
        pushFeed(w.cfg.id, "把 ${task.jobs.size} 件货送到 ${dest.cfg.name}")
    }

    /** 人不在岗（午饭/下班/离岗）：这批货先搁在门口，下一轮到点再续 */
    private fun abortInScan(w: WorkerAgent, task: InScanTask) {
        inScans.remove(w.cfg.id)
        // 保持 dwellUntil 不动：重新开扫必须再等一小会儿，避免每 tick 建/撤任务空转
        for (j in task.jobs) j.dwellUntil = maxOf(j.dwellUntil, simSec + 5.0)
    }

    // ------------------------------------------------------------------
    // WP-3 · 规则 3：半路尿急/抽烟/摸鱼 → 随手把带码件丢下
    // ------------------------------------------------------------------

    private fun maybeInterruptCarrier(dt: Double) {
        if (!onDutyNow()) return
        for (w in workers) {
            if (w.absent || w.carryJobs.isEmpty() || inScans.containsKey(w.cfg.id)) continue
            val lead = w.carryJobs.first()
            if (lead.phase != "toDst") continue
            if (w.overrideIntent != null && tod() < w.overrideUntil) continue
            if (simSec < w.noSlackUntil) continue
            if (rnd.nextDouble() >= Chaos.DROP_PER_SEC * dt) continue
            dropCarried(w)
        }
    }

    private fun dropCarried(w: WorkerAgent) {
        val t = tod()
        val sh = cfg.shift
        val lead = w.carryJobs.first()
        val why = when {
            w.cfg.smoker && t >= sh.smokeStart - 60 -> "smoke"
            rnd.nextDouble() < 0.5 -> "toilet"
            else -> "slack"
        }
        val serials = ArrayList<String>()
        for (j in w.carryJobs.toList()) {
            val p = j.part ?: continue
            droppedParts.add(DroppedPart(p, j.from, j.to, w.x, w.y, simSec))
            serials.add(p.serialNo ?: "?")
            jobs.remove(j)
        }
        w.carryJobs.clear()
        if (serials.isEmpty()) return
        dropCount += serials.size
        val target = when (why) {
            "toilet" -> spread(cfg.zone("Z_TOILET")!!.rect, rnd.nextInt(8))
            "smoke" -> spread(cfg.zone("Z_SMOKE")!!.rect, w.index)
            else -> slackSpots[rnd.nextInt(slackSpots.size)]
        }
        w.overrideIntent = why
        w.overrideUntil = t + 120 + rnd.nextInt(180)
        w.overrideTarget = target
        w.bubble = "先搁这儿"
        emitEvent(
            "part_dropped", "worker" to w.cfg.id, "serial" to serials.first(),
            "serials" to serials.joinToString(","), "n" to serials.size,
            "x" to J.n2(w.x), "y" to J.n2(w.y), "why" to why,
            "from" to lead.from, "to" to lead.to,
        )
        pushFeed(w.cfg.id, "内急，把 ${serials.size} 件货随手搁在走廊（$why）")
    }

    // ------------------------------------------------------------------
    // C9 · 班长 W01 复核全厂 LOST（不止走廊丢件：alerts[] 里所有 code=LOST 的结构化条目）
    //
    // 数据源：GET /kanban/state 的 alerts[]（code=LOST + serial_no + station_id，禁止抠 msg）。
    // 接单：同一 serial_no 只复核一次、同一时刻只处理 1 单、排队上限 2、acked 的不接。
    // 判定：本地找得到实物（工站 outParts / 走廊 droppedParts / 搬运工手里）→ revive；
    //       找不到（空气件、或件在摸鱼搬运工身上但人不在现场）→ confirm_lost 扣出产人工资。
    // 之后若该件又被下游扫中（scanIn 回执带 refund）→ 播报「扣的钱退回来了」并落 lost_refund。
    // ------------------------------------------------------------------

    /** 轮询活跃 LOST 告警并接单（每 Chaos.LOST_POLL_SEC 一次，静默取 state 不重复播报） */
    private fun pollLostAlerts() {
        if (simSec < nextLostPollAt) return
        nextLostPollAt = simSec + Chaos.LOST_POLL_SEC
        val node = kanban?.stateQuiet() ?: return
        val alerts = node["alerts"] ?: return
        if (!alerts.isArray) return
        for (a in alerts) {
            if (a["code"]?.asText() != "LOST") continue
            // 已处理（acked）的告警不接；/kanban/state 只回 acked=0，这里防御性再判一次
            if (a["acked"]?.asBoolean() == true) continue
            val sn = a["serial_no"]?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() } ?: continue
            val sid = a["station_id"]?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() } ?: continue
            val type = a["item_type"]?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }
            acceptLostReview(sn, sid, type)
        }
    }

    /** 接一张 LOST 复核单（去重 + 排队上限）；真正的派单在 [stepLostReviews] 里做 */
    private fun acceptLostReview(serial: String, stationId: String, itemType: String?) {
        if (serial in lostReviewedSerials) return                  // 同一件只复核一次
        if (lostReview?.serial == serial) return
        if (lostReviewQueue.any { it.serial == serial }) return
        if (recoverTarget?.part?.serialNo == serial) return        // 走廊捡件路径已经在处理
        if (lostReviewQueue.size >= Chaos.LOST_REVIEW_QUEUE_MAX) return
        lostSerials.add(serial)
        val dropped = droppedParts.firstOrNull { it.part.serialNo == serial && !it.revived }
        val skip = skippedParts.firstOrNull { it.serial == serial }
        val st = stations.firstOrNull { it.id == stationId }
        val findAt = skip?.stationId ?: stationId
        val target = when {
            dropped != null -> nearestWalkable(dropped.x.toInt() to dropped.y.toInt())
            else -> stations.firstOrNull { it.id == findAt }?.cfg?.workPos ?: dockCell(findAt)
        }
        lostReviewQueue.add(
            LostReviewTask(
                serial, stationId, itemType ?: dropped?.part?.itemType, target,
                dropped?.let { it.x to it.y }, skip?.stationId, simSec,
            ),
        )
    }

    /** 这件是否已经派给「复核 LOST」路径（走廊捡件路径别抢同一件） */
    private fun lostReviewReserved(serial: String?): Boolean =
        serial != null && (lostReview?.serial == serial || lostReviewQueue.any { it.serial == serial })

    /** 每 tick 推进复核单：派单 → 寻路到场 → 现场翻找 3~4 秒 → 判定 → 恢复巡视 */
    private fun stepLostReviews(dt: Double) {
        if (!onDutyNow()) {
            lostReview = null
            lostReviewQueue.clear()
            return
        }
        val lead = leadWorker ?: return
        pollLostAlerts()

        // ① 没有在复核的单就从队列取一张（把班长别的活都排前面，硬抢优先级会打断对账）
        if (lostReview == null && lostReviewQueue.isNotEmpty() &&
            lead.carryJobs.isEmpty() && lead.huntTarget == null && !lead.reconciling &&
            reconcileTask == null && spotTask == null && recoverTarget == null &&
            (lead.overrideIntent == null || lead.overrideIntent == "lost_review")
        ) {
            val task = lostReviewQueue.removeAt(0)
            lostReview = task
            lead.overrideIntent = "lost_review"
            lead.overrideTarget = task.target
            lead.overrideUntil = tod() + Chaos.LOST_REVIEW_TIMEOUT_SEC.toInt() + 300
            lead.bubbleOverride = "来复核丢件 ${task.serial}…"
            lead.bubbleOverrideUntil = simSec + 900
            lostReviewCount += 1
            emitEvent(
                "lost_review", "serial" to task.serial, "station" to task.stationId,
                "item" to task.itemType, "by" to lead.cfg.id,
                "at_corridor" to (task.droppedAt != null),
            )
            pushFeed(lead.cfg.id, "去复核丢件 ${task.serial}")
        }

        val cur = lostReview ?: return
        if (lead.carryJobs.isNotEmpty() || lead.huntTarget != null || lead.reconciling) return
        // 走路超时（卡在死角/被人流挤住）：放弃这一单，别把班长钉死在路上
        if (cur.arrivedAt < 0 &&
            (simSec - cur.acceptedAt > Chaos.LOST_REVIEW_TIMEOUT_SEC || lead.overrideIntent != "lost_review")
        ) {
            giveUpLostReview(lead, cur, "walk_timeout")
            return
        }
        val d = kotlin.math.hypot(
            lead.x - (cur.target.first + 0.5),
            lead.y - (cur.target.second + 0.5),
        )
        if (d > Chaos.LOST_REVIEW_REACH) return          // 还没到 1.0 格内，继续走
        if (cur.arrivedAt < 0) {                          // 刚到现场：站定翻找 3~4 模拟秒（×dt 计时）
            cur.arrivedAt = simSec
            cur.judgeUntil = simSec + Chaos.LOST_REVIEW_SEC_MIN +
                rnd.nextDouble() * (Chaos.LOST_REVIEW_SEC_MAX - Chaos.LOST_REVIEW_SEC_MIN)
            lead.overrideTarget = nearestWalkable(lead.x.toInt() to lead.y.toInt())
            lead.overrideUntil = tod() + 600
            lead.bubbleOverride = "来复核丢件 ${cur.serial}…"
            lead.bubbleOverrideUntil = simSec + 300
            return
        }
        if (simSec < cur.judgeUntil) return
        judgeLost(lead, cur)
    }

    /** 判定：本地有实物就复活，找不到就确认丢失扣出产人工资 */
    private fun judgeLost(lead: WorkerAgent, task: LostReviewTask) {
        // 漏扫件：实物就在下游 inBuf 里（这趟搬运忘了扫），当场补扫平账——不扣钱、不复活
        val skipStation = task.rescanStation
        if (skipStation != null) {
            val skip = skippedParts.firstOrNull { it.serial == task.serial }
            lead.bubbleOverride = "找到了，补扫 ${task.serial}"
            lead.bubbleOverrideUntil = simSec + 6
            lostReviewedSerials.add(task.serial)
            emitEvent(
                "lost_review_found", "serial" to task.serial, "station" to task.stationId,
                "where" to "inbuf", "rescan_station" to skipStation, "by" to lead.cfg.id,
            )
            if (skip == null || rescanBy(lead.cfg.id, skipStation, skip.itemType, skip.serial, skip.from)) {
                // skip==null：来之前现场已经补扫平账（rescanQueue），复核结论仍是「找到了」
                pushFeed(lead.cfg.id, "复核找到 ${task.serial}（漏扫在 $skipStation），当场补扫平账")
            } else {
                emitEvent("lost_review_rescan_failed", "serial" to task.serial, "station" to skipStation)
                lead.bubbleOverride = "找到了但补扫失败"
                lead.bubbleOverrideUntil = simSec + 4
            }
            lostReview = null
            lead.overrideIntent = null
            lead.overrideTarget = null
            return
        }
        val found = findPartLocally(task.serial)
        if (found != null) {
            reviveLostPart(lead, task, found)
        } else {
            confirmLostPart(lead, task)
        }
        lostReview = null
        lostReviewedSerials.add(task.serial)
        lead.overrideIntent = null
        lead.overrideTarget = null
        // 结论气泡再挂几秒（updateWorker 每 tick 会用 decide 的气泡覆盖普通 bubble）
        lead.bubbleOverrideUntil = simSec + 6
    }

    /** 本地可知的现场：走廊 droppedParts / 工站 outParts / 搬运工手里 / 工位旁废料框（空气件不算实物） */
    private fun findPartLocally(serial: String): FoundPart? {
        droppedParts.firstOrNull { it.part.serialNo == serial && !it.revived }?.let {
            return FoundPart(it.part, "corridor", it)
        }
        for (st in stations) {
            st.outParts.firstOrNull { it.serialNo == serial && !it.isPhantom }?.let {
                return FoundPart(it, "shelf", null)
            }
        }
        for (w in workers) {
            w.carryJobs.firstOrNull { it.part?.serialNo == serial }?.let {
                return FoundPart(it.part!!, "carrier", null)
            }
        }
        for ((stationId, bin) in discardBins) {
            bin.firstOrNull { it.serialNo == serial }?.let {
                emitEvent("lost_review_bin", "serial" to serial, "station" to stationId)
                return FoundPart(it, "bin", null)
            }
        }
        return null
    }

    /** 找到了 → 走现有 revive 路径（走廊丢件沿用 doReviveLost，含第 3 次「亲自限时护送」） */
    private fun reviveLostPart(lead: WorkerAgent, task: LostReviewTask, found: FoundPart) {
        val sn = task.serial
        val part = found.part
        if (found.where == "corridor") {
            val d = found.dropped ?: return
            lead.bubbleOverride = "找到了，复活 $sn"
            lead.bubbleOverrideUntil = simSec + 6
            lostReviewedSerials.add(sn)
            // doReviveLost 自己落 lost_revived / lost_escort 并建护送任务（第 3 次以上）
            doReviveLost(lead, d)
            return
        }
        val ok = kanban?.revive(sn, "lost", lead.cfg.id, simUnix, fromStation = task.stationId) ?: false
        if (!ok) {
            emitEvent("lost_review_revive_failed", "serial" to sn, "station" to task.stationId,
                "where" to found.where, "by" to lead.cfg.id)
            lead.bubbleOverride = "复活失败，回头再说"
            lead.bubbleOverrideUntil = simSec + 4
            return
        }
        lostSerials.remove(sn)
        lostReviewedSerials.add(sn)
        part.reviveCount += 1
        lostReviveCount += 1
        emitEvent(
            "lost_revived", "serial" to sn, "station" to task.stationId, "where" to found.where,
            "revive_count" to part.reviveCount, "by" to lead.cfg.id,
        )
        lead.bubbleOverride = "找到了，复活 $sn"
        lead.bubbleOverrideUntil = simSec + 6
        pushFeed(lead.cfg.id, "复核找到 $sn（${found.where}），第 ${part.reviveCount} 次复活")
        // 第 3 次复活：沿用「班长亲自限时护送」口径，把这件直接带到下游（废料框里的件另有 QA 流程，不抢）
        if (part.reviveCount >= Chaos.REVIVE_ESCORT_AT && found.where == "shelf") {
            startLostEscort(lead, part, task.stationId)
        }
    }

    /**
     * 班长亲自限时护送（契约 §9.3 第 3 次复活）：件还在货架上时按取货口径先扣出库数，
     * 否则 out_buf 会虚高把工站堵成 BLOCKED。
     */
    private fun startLostEscort(lead: WorkerAgent, part: PhysicalPart, fromStation: String) {
        val dest = stations.firstOrNull {
            it.cfg.kind != "warehouse" && it.cfg.requires.contains(part.itemType)
        } ?: return
        val src = stations.firstOrNull { it.id == fromStation }
        if (src != null && src.outParts.remove(part)) {
            src.outBuf[part.itemType] = (src.countOut(part.itemType) - 1).coerceAtLeast(0)
            val left = (src.countReserved(part.itemType) - 1).coerceAtLeast(0)
            if (left == 0) src.reservedOut.remove(part.itemType) else src.reservedOut[part.itemType] = left
            part.reserved = false
        }
        val j = TransferJob(++partSeq, part.itemType, fromStation, dest.id, "toDst", lead.x, lead.y, part = part)
        j.dwellUntil = simSec + 1.0
        jobs.add(j)
        j.carrier = lead
        lead.carryJobs.add(j)
        emitEvent(
            "lost_escort", "serial" to part.serialNo, "by" to lead.cfg.id,
            "to" to dest.id, "revive_count" to part.reviveCount,
        )
        pushFeed(lead.cfg.id, "第 ${part.reviveCount} 次了，亲自把 ${part.serialNo} 送到 ${dest.cfg.name}")
    }

    /** 真找不到 → confirm_lost（非幂等，失败只记事件不重试），播报「先扣某某工资」 */
    private fun confirmLostPart(lead: WorkerAgent, task: LostReviewTask) {
        val sn = task.serial
        val ok = kanban?.confirmLost(sn, lead.cfg.id, simUnix, "班长复核未找到") ?: false
        if (!ok) {
            emitEvent(
                "confirm_lost_failed", "serial" to sn, "station" to task.stationId,
                "by" to lead.cfg.id,
            )
            lead.bubbleOverride = "没找着…回头再确认"
            lead.bubbleOverrideUntil = simSec + 4
            return
        }
        confirmLostCount += 1
        confirmedLostSerials.add(sn)
        lostSerials.remove(sn)
        val receipt = kanban?.lastConfirmLost
        val name = receipt?.workerName?.takeIf { it.isNotBlank() }
            ?: receipt?.workerId?.takeIf { it.isNotBlank() } ?: "出产人"
        val amount = receipt?.amount ?: 0.0
        emitEvent(
            "confirm_lost", "serial" to sn, "station" to task.stationId,
            "worker" to receipt?.workerId, "worker_name" to name, "amount" to amount,
            "by" to lead.cfg.id, "report" to "班长复核未找到",
        )
        pushFeed(lead.cfg.id, "复核 $sn 没找着，确认丢失，先扣${name}工资 ${amount} 元")
        lead.bubbleOverride = "没找着！确认丢失，先扣${name}工资！"
        lead.bubbleOverrideUntil = simSec + 10
    }

    private fun giveUpLostReview(lead: WorkerAgent, cur: LostReviewTask, why: String) {
        lostReview = null
        lostReviewedSerials.add(cur.serial)
        if (lead.overrideIntent == "lost_review") lead.overrideIntent = null
        lead.overrideTarget = null
        lead.bubbleOverride = null
        emitEvent("lost_review_giveup", "serial" to cur.serial, "station" to cur.stationId, "why" to why)
    }

    /**
     * 奇迹找回：班长确认丢失扣过款的件又被下游扫中，后端已自动冲正（refund.amount 为负）。
     * 播报「扣的钱退回来了」，并落 lost_refund 事件供看板/验收对账。
     */
    private fun onLostRefund(
        w: WorkerAgent,
        dest: StationSim,
        itemType: String?,
        serial: String,
        receipt: ScanInReceipt,
    ) {
        lostRefundCount += 1
        confirmedLostSerials.remove(serial)
        lostSerials.remove(serial)
        emitEvent(
            "lost_refund", "serial" to serial, "station" to dest.id, "item" to itemType,
            "worker" to receipt.refundWorkerId, "amount" to receipt.refundAmount,
            "by" to w.cfg.id,
        )
        pushFeed("SYS", "居然找到了！$serial 在 ${dest.cfg.name} 扫入，扣的钱退回来了！")
        w.bubbleOverride = "扣的钱退回来了！"
        w.bubbleOverrideUntil = simSec + 6
    }

    /** 班长 W01 巡检捡丢件：后端判 LOST 后复活，最多 3 次，第 3 次亲自限时送到下游 */
    private fun stepLostRecovery(dt: Double) {
        if (!onDutyNow()) { recoverTarget = null; return }
        val lead = leadWorker ?: return
        for (d in droppedParts) if (!d.revived) d.ageOnDuty += dt
        val cur = recoverTarget
        if (cur != null) {
            if (!droppedParts.contains(cur)) { recoverTarget = null; return }
            if (kotlin.math.hypot(lead.x - cur.x, lead.y - cur.y) < 1.8) {
                doReviveLost(lead, cur)
                recoverTarget = null
                lead.overrideIntent = null
                lead.overrideTarget = null
                lead.bubble = null
            } else if (tod() > lead.overrideUntil) {
                recoverTarget = null
                lead.overrideIntent = null
            }
            return
        }
        if (lead.carryJobs.isNotEmpty() || lead.huntTarget != null) return
        if (lead.overrideIntent != null && tod() < lead.overrideUntil) return
        val cand = droppedParts.filter {
            !it.revived && it.tries < Chaos.REVIVE_MAX_TRIES &&
                !lostReviewReserved(it.part.serialNo) &&
                it.ageOnDuty >= lostTimeoutOf(it.from) + Chaos.REVIVE_GRACE_SEC &&
                simSec - it.lastTryAt >= Chaos.REVIVE_RETRY_SEC
        }.minByOrNull { it.droppedAt } ?: return
        recoverTarget = cand
        lead.overrideIntent = "recover"
        lead.overrideTarget = nearestWalkable(cand.x.toInt() to cand.y.toInt())
        lead.overrideUntil = tod() + 600
        lead.bubble = "去捡丢件"
        emitEvent(
            "lost_found", "by" to lead.cfg.id, "serial" to cand.part.serialNo,
            "x" to J.n2(cand.x), "y" to J.n2(cand.y), "age" to cand.ageOnDuty.toInt(),
        )
    }

    private fun doReviveLost(lead: WorkerAgent, d: DroppedPart) {
        val part = d.part
        val sn = part.serialNo ?: run { droppedParts.remove(d); return }
        d.lastTryAt = simSec
        d.tries += 1
        val ok = kanban?.revive(sn, "lost", lead.cfg.id, simSec.toLong(), fromStation = d.from) ?: true
        if (!ok) {
            emitEvent("lost_revive_failed", "serial" to sn, "station" to d.from, "try" to d.tries)
            if (d.tries >= Chaos.REVIVE_MAX_TRIES) {
                // 后端始终不认（比如被别的路径结案）：把件放回上游码区，别让产线永远缺件
                val src = stations.firstOrNull { it.id == d.from }
                if (src != null) {
                    part.stationId = src.id
                    src.outParts.add(part)
                    src.addOut(part.itemType)
                }
                droppedParts.remove(d)
                emitEvent("lost_giveup", "serial" to sn, "station" to d.from)
            }
            return
        }
        d.revived = true
        droppedParts.remove(d)
        lostSerials.remove(sn)
        lostReviewedSerials.add(sn)      // 走廊捡件也算复核过：同一件不再开复核单
        lostReviveCount += 1
        part.reviveCount += 1
        emitEvent(
            "lost_revived", "serial" to sn, "station" to d.from, "to" to d.to,
            "revive_count" to part.reviveCount, "by" to lead.cfg.id,
        )
        pushFeed(lead.cfg.id, "在走廊捡到 $sn，第 ${part.reviveCount} 次复活，送 ${d.to}")
        val escort = part.reviveCount >= Chaos.REVIVE_ESCORT_AT
        val j = TransferJob(++partSeq, part.itemType, d.from, d.to, "toDst", lead.x, lead.y, part = part)
        j.dwellUntil = simSec + 1.0
        jobs.add(j)
        val carrier = if (escort) lead
        else carriers.firstOrNull { it.carryJobs.isEmpty() && !it.absent } ?: lead
        if (escort) emitEvent("lost_escort", "serial" to sn, "by" to lead.cfg.id, "to" to d.to)
        j.carrier = carrier
        carrier.carryJobs.add(j)
        if (carrier === lead) {
            lead.overrideIntent = null
            lead.overrideTarget = null
            lead.bubble = "亲自送过去"
        }
    }

    // ------------------------------------------------------------------
    // WP-3 · 规则 7：次品 → 废料框 → W01 送 ST10 → 妹红返修/报废
    // ------------------------------------------------------------------

    private fun stepQaFlow() {
        if (!onDutyNow()) return
        val lead = leadWorker ?: return
        // ① 班长把废料框里的次品 revive(qa) 送 ST10
        if (recoverTarget == null && lead.carryJobs.isEmpty() && lead.huntTarget == null) {
            val pending = discardBins.entries.firstOrNull { it.value.isNotEmpty() }
            if (pending != null && (lead.overrideIntent == null || lead.overrideIntent == "qa_revive")) {
                val sid = pending.key
                val g = dockCell(sid)
                if (kotlin.math.hypot(lead.x - (g.first + 0.5), lead.y - (g.second + 0.5)) < 2.0) {
                    doReviveQa(lead, sid, pending.value.first())
                    lead.overrideIntent = null
                    lead.overrideTarget = null
                } else {
                    lead.overrideIntent = "qa_revive"
                    lead.overrideTarget = g
                    lead.overrideUntil = tod() + 600
                    lead.bubble = "去收次品"
                }
            }
        }
        // ② ST10 的 W22 逐件结案
        if (qaQueue.isEmpty() || simSec < nextQaAt) return
        val qa = workers.firstOrNull { it.cfg.id == "W22" } ?: return
        val st10 = stations.firstOrNull { it.id == "ST10" } ?: return
        if (qa.absent || qa.intent != "work" || !nearStation(qa, st10, 4.0)) return
        resolveOneQa(qa, st10)
    }

    private fun doReviveQa(lead: WorkerAgent, stationId: String, part: PhysicalPart) {
        val sn = part.serialNo
        val bin = discardBins[stationId]
        if (sn == null) { bin?.remove(part); return }
        val ok = kanban?.revive(sn, "qa", lead.cfg.id, simSec.toLong(), fromStation = stationId) ?: true
        bin?.remove(part)
        if (!ok) {
            emitEvent("qa_revive_failed", "serial" to sn, "station" to stationId)
            return
        }
        emitEvent(
            "defect_to_qa", "serial" to sn, "station" to stationId, "by" to lead.cfg.id,
            "item" to part.itemType,
        )
        pushFeed(lead.cfg.id, "${sn} 从废料框里拎出来送 ST10 返修")
        val j = TransferJob(
            ++partSeq, part.itemType, stationId, "ST10", "toDst", lead.x, lead.y,
            part = part, noScanIn = true,
        )
        j.dwellUntil = simSec + 1.0
        jobs.add(j)
        val carrier = carriers.firstOrNull { it.carryJobs.isEmpty() && !it.absent } ?: lead
        j.carrier = carrier
        carrier.carryJobs.add(j)
    }

    private fun resolveOneQa(operator: WorkerAgent, st10: StationSim) {
        val part = qaQueue.firstOrNull() ?: return
        val sn = part.serialNo ?: run { qaQueue.remove(part); return }
        val repaired = rnd.nextDouble() < Chaos.QA_REPAIR_PROB
        val fault = if (repaired) null else if (rnd.nextDouble() < Chaos.QA_LABOR_PROB) "labor" else "skill"
        val ok = kanban?.qaResolve(sn, if (repaired) "repaired" else "scrapped", fault, simSec.toLong()) ?: true
        if (!ok) {
            nextQaAt = simSec + 60
            emitEvent("qa_resolve_failed", "serial" to sn)
            return
        }
        qaQueue.remove(part)
        qaResolvedCount += 1
        st10.addIn(part.itemType, -1)
        if (repaired) {
            part.repairCount += 1
            repairCount += 1
            stations.firstOrNull { it.id == "ST09" }?.addIn(part.itemType)
            emitEvent(
                "repair_done", "serial" to sn, "station" to "ST10", "to" to "ST09",
                "item" to part.itemType, "repair_count" to part.repairCount,
            )
            pushFeed(operator.cfg.id, "${sn} 修好了，打标 修复x${part.repairCount} 回流成品仓")
        } else {
            scrapCount += 1
            emitEvent("qa_scrapped", "serial" to sn, "station" to "ST10", "fault" to fault)
            pushFeed(operator.cfg.id, "${sn} 修不好，报废（$fault）")
        }
        nextQaAt = simSec + Chaos.QA_RESOLVE_SEC
    }

    // ------------------------------------------------------------------
    // WP-3 · 规则 4/5 收尾：班长点检核账（spot_check）
    // ------------------------------------------------------------------

    private fun stepSpotChecks() {
        if (!onDutyNow()) { spotTask = null; return }
        val lead = leadWorker ?: return
        val cur = spotTask
        if (cur == null) {
            if (lead.carryJobs.isNotEmpty() || lead.huntTarget != null || recoverTarget != null) return
            if (lead.overrideIntent != null && tod() < lead.overrideUntil) return
            val neg = negativeSightings.firstOrNull {
                !it.handled && simSec - it.createdAt >= Chaos.SPOT_CHECK_MIN_AGE &&
                    simSec - (spotCheckCooldown["${it.stationId}/${it.itemType}"] ?: -1e9) >
                    Chaos.SPOT_CHECK_COOLDOWN_SEC
            }
            val ph = phantomSightings.firstOrNull {
                !it.handled && simSec - it.createdAt >= Chaos.PHANTOM_CHECK_MIN_AGE
            }
            val task = when {
                ph != null -> SpotTask(ph.stationId, ph.itemType, ph.serial, "phantom")
                neg != null -> SpotTask(neg.stationId, neg.itemType, neg.serial, "negative")
                else -> return
            }
            spotTask = task
            lead.overrideIntent = "spot_check"
            lead.overrideTarget = dockCell(task.stationId)
            lead.overrideUntil = tod() + 900
            lead.bubble = if (task.kind == "rescan") "去补扫" else "去核账"
            return
        }
        if (lead.carryJobs.isNotEmpty() || lead.huntTarget != null) { spotTask = null; return }
        val g = dockCell(cur.stationId)
        if (kotlin.math.hypot(lead.x - (g.first + 0.5), lead.y - (g.second + 0.5)) < 2.2) {
            doSpotCheck(lead, cur)
            spotTask = null
            lead.overrideIntent = null
            lead.overrideTarget = null
            lead.bubble = null
        } else if (tod() > lead.overrideUntil) {
            spotTask = null
            lead.overrideIntent = null
        }
    }

    /** 班长补扫：把漏扫的实物补登记，账面负库存自然回正（契约 §8 的 scan/in 迟扫场景） */
    private fun doRescan(lead: WorkerAgent, task: SpotTask) {
        val sn = task.serial ?: return
        val skip = skippedParts.firstOrNull { it.serial == sn }
        if (!rescanBy(lead.cfg.id, task.stationId, task.itemType, sn, skip?.from)) {
            emitEvent("rescan_failed", "station" to task.stationId, "serial" to sn)
            return
        }
        negativeSightings.filter { it.stationId == task.stationId && it.itemType == task.itemType && !it.handled }
            .forEach { it.handled = true }
        emitEvent(
            "rescan_in", "station" to task.stationId, "serial" to sn,
            "item" to task.itemType, "by" to lead.cfg.id,
        )
        pushFeed(lead.cfg.id, "把漏扫的 ${sn} 补扫进 ${task.stationId}，账平了")
    }

    /** 补扫一件：先过物理扫码校验（人必须走到工站旁），后端已经判丢的先复活，再 scan/in */
    private fun rescanBy(
        workerId: String,
        stationId: String,
        itemType: String,
        serial: String,
        fromStation: String?,
    ): Boolean {
        val k = kanban ?: return false
        val actor = workers.firstOrNull { it.cfg.id == workerId } ?: return false
        val st = stations.firstOrNull { it.id == stationId } ?: return false
        if (!guardScanAt(actor, st, "scan_in_rescan")) return false
        if (serial in lostSerials && serial !in confirmedLostSerials) {
            if (!k.revive(serial, "lost", workerId, simSec.toLong(), fromStation = fromStation)) return false
            lostSerials.remove(serial)
        }
        val receipt = k.scanIn(stationId, workerId, serial, simSec.toLong()) ?: return false
        scanInCount += 1
        lostSerials.remove(serial)
        lostReviewedSerials.add(serial)
        if (receipt.refunded) onLostRefund(actor, st, itemType, serial, receipt)
        skippedParts.removeAll { it.serial == serial }
        rescanQueue.removeAll { it.serial == serial }
        skippedSerials.remove(serial)
        // 这一站的短缺已经补上：解除出库锁，允许继续扫码（同一件不会重复报）
        val stillShort = skippedParts.any { it.stationId == stationId && it.itemType == itemType } ||
            rescanQueue.any { it.stationId == stationId && it.itemType == itemType }
        if (!stillShort) st.shortageLock = false
        return true
    }

    /**
     * 现场补扫：负库存告警来自漏扫，工位上的操作工顺手把实物补登记（比等班长走过来快，
     * 也不至于让账面一直负着刷屏）。班长照旧会到场核账（规则 4 的 spot_check）。
     * 延迟 60~120 模拟秒（用户拍板）：先让后端记一条 DISHONESTY，再补扫平账。
     */
    private fun stepRescanQueue() {
        if (rescanQueue.isEmpty() || !onDutyNow()) return
        for (req in rescanQueue.toList()) {
            if (simSec < req.readyAt) continue
            if (simSec - req.at < Chaos.RESCAN_MIN_AGE) continue
            // 这一单已经派给班长当面对账了：别让工位上的操作工抢先自动消化，否则对账到场就无实物可补、
            // 反而会多打一次 spot_check -1（账面已经平了）。
            if (reconcileReserved(req.stationId, req.itemType)) continue
            // Step 3 负库存单正占着这个 (站, 品类)：补扫留给派出去的现场人，别抢先自动消化
            if (deficitReserved(req.stationId, req.itemType)) continue
            val st = stations.firstOrNull { it.id == req.stationId }
            if (st == null) { rescanQueue.remove(req); continue }
            val op = st.operator?.let { id -> workers.firstOrNull { it.cfg.id == id } }
            val actor = op ?: leadWorker ?: continue
            if (actor.absent) continue
            // G：先走过去再扫，人没到工站旁就等（不做远程补扫）
            if (!canScanAt(actor, st)) continue
            if (rescanBy(actor.cfg.id, st.id, req.itemType, req.serial, req.from)) {
                emitEvent(
                    "rescan_in", "station" to st.id, "serial" to req.serial,
                    "item" to req.itemType, "by" to actor.cfg.id,
                )
                pushFeed(actor.cfg.id, "把漏扫的 ${req.serial} 补扫进 ${st.cfg.name}，账平了")
                negativeSightings
                    .filter { it.stationId == st.id && it.itemType == req.itemType && !it.handled }
                    .forEach { it.handled = true }
            } else {
                rescanQueue.remove(req)
                emitEvent("rescan_failed", "station" to st.id, "serial" to req.serial)
            }
        }
    }

    private fun doSpotCheck(lead: WorkerAgent, task: SpotTask) {
        val st = stations.firstOrNull { it.id == task.stationId } ?: return
        // 账本里没有对应品类就扣不出东西：来料仓/返修站 requires 为空；空气件的品类若不在本站
        // requires 里，说明它从未进过本站 in_buf（只是在本站被刷出来的码）。硬打 delta=-1 只会
        // 把 ST01/该品类扣成负数，那不是真实领料。这里只销线索、不写负数。
        val itemInLedger = st.cfg.requires.contains(task.itemType)
        if (st.cfg.requires.isEmpty() || (task.kind == "phantom" && !itemInLedger)) {
            negativeSightings.filter { it.stationId == st.id && it.itemType == task.itemType && !it.handled }
                .forEach { it.handled = true }
            phantomSightings.filter { it.stationId == st.id && it.itemType == task.itemType && !it.handled }
                .forEach { it.handled = true }
            emitEvent(
                "spot_check_skipped", "station" to st.id, "item" to task.itemType,
                "kind" to task.kind, "why" to "no_in_ledger",
            )
            pushFeed(lead.cfg.id, "${st.cfg.name} 没有入库流水，账面扣不动，记条线索算了")
            return
        }
        val accountable = st.operator ?: "W01"
        val report = "班长点检 ${st.cfg.name} ${task.itemType}：账实不符（${task.kind}）" +
            "${task.serial?.let { "，件号 $it" } ?: ""}，按契约 delta=-1 记账"
        val ok = kanban?.spotCheck(
            st.id, task.itemType, report, accountable, lead.cfg.id, simSec.toLong(),
        ) ?: true
        spotCheckCooldown["${st.id}/${task.itemType}"] = simSec
        if (!ok) {
            emitEvent("spot_check_failed", "station" to st.id, "item" to task.itemType)
            return
        }
        spotCheckCount += 1
        negativeSightings.filter { it.stationId == st.id && it.itemType == task.itemType && !it.handled }
            .forEach { it.handled = true }
        phantomSightings.filter { it.stationId == st.id && it.itemType == task.itemType && !it.handled }
            .forEach { it.handled = true }
        emitEvent(
            "spot_check", "station" to st.id, "item" to task.itemType, "kind" to task.kind,
            "serial" to task.serial, "by" to lead.cfg.id, "report" to report,
        )
        pushFeed(lead.cfg.id, "${st.cfg.name} ${task.itemType} 账实不符，按 -1 记账并扣 ${accountable}")
    }

    // ------------------------------------------------------------------
    // WP-3 · 规则 6 前置：空岗派人代班（无证顶班才会出借卡/无证 HSE）
    // ------------------------------------------------------------------

    private fun maybeDispatchCover(dt: Double) {
        // 还岗：到点、下班、或原岗位已经有人（工站不再 UNATTENDED）就交回去
        for ((wid, v) in coverers.toList()) {
            val st = stations.firstOrNull { it.id == v.first }
            val aged = simSec - (v.second - Chaos.COVER_SEC)
            // 只有「别人接管了这个工站」才算还岗；顶班的人自己杵着不算，否则会来回甩
            val relieved = simSec >= v.second ||
                (st != null && st.operator != null && st.operator != wid && aged > Chaos.COVER_MIN_SEC)
            if (!relieved) continue
            coverers.remove(wid)
            workers.firstOrNull { it.cfg.id == wid }?.stationId = coverOrigin.remove(wid)
        }
        if (!onDutyNow()) return
        // 早会/集体活动期间全员离岗，不是「单点空岗」，别把人从会场派出去乱顶班
        val meetingEnd = cfg.shift.start + cfg.shift.meetingMinutes * 60
        if (inWindow(tod(), cfg.shift.start, meetingEnd)) return
        val holes = stations.count { it.cfg.requires.isNotEmpty() && !it.cfg.auto && it.state == "UNATTENDED" }
        if (holes > 2) return                       // 三站以上同时没人 = 集体离岗，不派
        for (st in stations) {
            if (st.cfg.requires.isEmpty() || st.cfg.auto) continue
            if (st.state != "UNATTENDED") continue
            if (simSec - (unattendedSince[st.id] ?: simSec) < Chaos.COVER_UNATTENDED_SEC) continue
            if (coverers.values.any { it.first == st.id }) continue
            if (rnd.nextDouble() >= Chaos.COVER_PER_SEC * dt) continue
            val cands = workers.filter { w ->
                !w.absent && (w.cfg.role == "worker" || w.cfg.role == "intern") &&
                    w.patrolRoute.isEmpty() && w.huntTarget == null && w.carryJobs.isEmpty() &&
                    (w.overrideIntent == null || w.overrideIntent == "work") &&
                    !isCertified(w, st.id) && w.stationId != st.id &&
                    !w.cfg.job.contains("所长") && !w.cfg.job.contains("厂报") &&
                    !w.cfg.job.contains("办公室") && !w.cfg.job.contains("配方") &&
                    // 不能把别人工站唯一的人抽走，否则空岗会连锁传染
                    w.stationId?.let { sid ->
                        stations.firstOrNull { it.id == sid }?.operator != w.cfg.id
                    } != false
            }
            // 实习生先上（规则 6 的主角），其次线边工人，最后才是游走岗
            val cand = cands.firstOrNull { it.cfg.role == "intern" }
                ?: cands.firstOrNull { it.stationId != null }
                ?: cands.firstOrNull()
                ?: continue
            coverOrigin[cand.cfg.id] = cand.stationId
            cand.stationId = st.id
            coverers[cand.cfg.id] = st.id to (simSec + Chaos.COVER_SEC)
            coverCount += 1
            emitEvent(
                "cover_dispatch", "worker" to cand.cfg.id, "station" to st.id,
                "cert" to isCertified(cand, st.id),
            )
            pushFeed(cand.cfg.id, "${st.cfg.name} 没人盯着，被叫去顶班")
        }
    }

    // ---------------------------------------------------------------- 小工具

    private val leadWorker: WorkerAgent?
        get() = workers.firstOrNull { it.cfg.role == "lead" }

    private var recoverTarget: DroppedPart? = null
    private var spotTask: SpotTask? = null

    private fun lostTimeoutOf(stationId: String): Double =
        (stations.firstOrNull { it.id == stationId }?.cfg?.lostTimeoutSec ?: 300).toDouble()

    private fun nearStation(w: WorkerAgent, st: StationSim, tol: Double = 3.0): Boolean {
        val c = st.cfg.workPos
        return kotlin.math.abs(w.x - (c.first + 0.5)) < tol &&
            kotlin.math.abs(w.y - (c.second + 0.5)) < tol
    }

    // ---------------------------------------------------------------- 主循环

    fun step(dtSec: Double) {
        if (dtSec <= 0) return
        // UNIX 式累加：整数进 simUnix，小数余量留着（20Hz 的 0.5s 步长不丢秒）
        simUnixFrac += dtSec
        if (simUnixFrac >= 1.0) {
            val whole = simUnixFrac.toLong()
            simUnix += whole
            simUnixFrac -= whole
        }
        // C12：每推进 30 模拟秒把时钟落盘（headless 未挂回调，天然不写）
        val persistClock = clockPersist
        if (persistClock != null && simUnix - lastClockPersistUnix >= CLOCK_PERSIST_EVERY_SEC) {
            lastClockPersistUnix = simUnix
            persistClock(simUnix)
        }
        tick += 1
        // 跨日重置：dayIndex 变化 → 早会/吸烟/工站与灭火器点检等每日状态全部归零
        if (dayIndex != lastDayIndex) {
            lastDayIndex = dayIndex
            resetDailyState()
        }

        maybeClock()
        handleSchedule()
        for (w in workers) updateWorker(w, dtSec)
        for (s in stations) stepStation(s, dtSec)
        stepExtinguishers()
        // ---- WP-4 扫码枪离线闭环（设备故障 → 按扳机发现 → 报修 → W05 上门 → 探活）
        maybeTriggerDeviceFault(dtSec)
        stepShyAsks()
        stepRepairs()
        stepCrowd(dtSec)
        stepNetworkRecovery()
        // ---- WP-3 混乱 AI（八条规则的行为层，逻辑集中在下面各 step 函数里）
        maybeDispatchCover(dtSec)      // 规则 6 前置：空岗派人代班（无证顶班）
        maybeScanStations()            // 规则 1：囤够批次/催料/临休 → 批量扫码
        stepStationScans()             // 规则 1/5：逐件 scan/out，偶发空气件
        maybeInterruptCarrier(dtSec)   // 规则 3：搬半路去厕所/抽烟 → 丢件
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
        stepInScans()                  // 规则 2/4：到下游逐件 scan/in（偶发漏扫）
        stepLostRecovery(dtSec)        // 规则 3：班长捡丢件复活（最多 3 次）
        stepLostReviews(dtSec)         // C9：班长复核全厂 LOST（复活 or 确认丢失扣款）
        stepQaFlow()                   // 规则 7：次品送 ST10、妹红返修/报废
        stepRescanQueue()              // 规则 4：漏扫件现场补扫，负库存回正
        stepDeficit()                  // Step 3：负库存闭环（补扫优先 → 班长平账 +1）
        stepReconcile(dtSec)           // 班长当面找当事人对账（DISHONESTY / PHANTOM 现场闭环）
        stepSpotChecks()               // 规则 4/5：班长点检核账 / 坐实空气件
        emitStationEvents()
        writeFrame()
    }

    // ------------------------------------------------ WP-6 每日点检（工站 + 灭火器）

    /** 跨日重置：早会/吸烟/工站点检/灭火器点检归零；摸鱼/上厕所冷却不重置 */
    private fun resetDailyState() {
        didShiftStart = false
        didMeeting = false
        didCleanup = false
        didShiftEnd = false
        didPreShift = false
        scannerFaultsThisShift = 0
        for (s in stations) {
            s.inspectedToday = false
            s.inspecting = false
            s.inspectUntil = -1.0
            s.inspectWorker = null
            s.inspectBubble = null
        }
        for (e in extinguishers) {
            e.inspectedToday = false
            e.inspectingBy = null
            e.inspectUntil = -1.0
            e.inspectBubble = null
        }
        for (w in workers) {
            w.smokeDone = false
            if (w.patrolRoute.isNotEmpty()) w.patrolIdx = 0
        }
        emitEvent("day_rollover", "day" to dayIndex + 1, "date" to simDateStr())
        pushFeed("SYS", "跨日 ${simDateStr()}（第 ${dayIndex + 1} 天）")
    }

    /** 形式主义点检：80% 闭眼秒勾 1~2s；20% 认真看 6~10s（结果恒为 ok） */
    private fun rollInspect(): Pair<Double, Boolean> {
        val honest = rnd.nextDouble() >= 0.8
        val dur = if (honest) 6.0 + rnd.nextDouble() * 4.0 else 1.0 + rnd.nextDouble()
        return dur to honest
    }

    private fun inspectBubble(honest: Boolean, what: String): String =
        if (honest) "${what}点检中…" else "全正常✔（闭眼秒勾）"

    /** 返回 true：本 tick 该工站在点检中（不产出，但按正常作业算，不报 UNATTENDED） */
    private fun stepStationInspect(s: StationSim, present: List<WorkerAgent>): Boolean {
        val meetingEnd = cfg.shift.start + cfg.shift.meetingMinutes * 60
        if (s.inspectedToday || s.cfg.auto || present.isEmpty()) return false
        if (!onDutyNow() || tod() < meetingEnd) return false
        if (!s.inspecting) {
            val (dur, honest) = rollInspect()
            s.inspecting = true
            s.inspectUntil = simSec + dur
            s.inspectDuration = dur
            s.inspectHonest = honest
            s.inspectWorker = present.first().cfg.id
            s.inspectBubble = inspectBubble(honest, "开机")
        }
        if (simSec < s.inspectUntil) return true
        s.inspecting = false
        s.inspectedToday = true
        val wid = s.inspectWorker ?: present.first().cfg.id
        emitDailyInspect("station", s.id, wid, s.inspectHonest, s.inspectDuration)
        pushFeed(wid, "${s.cfg.name} 开工点检完成")
        s.inspectWorker = null
        s.inspectBubble = null
        return false
    }

    /** 安全员 W02 巡逻路过灭火器 1.2 格内 → 自动点检（与工站共用 daily_inspect 事件） */
    private fun stepExtinguishers() {
        val safety = workers.firstOrNull { it.cfg.role == "safety" && !it.absent } ?: return
        val meetingEnd = cfg.shift.start + cfg.shift.meetingMinutes * 60
        if (!onDutyNow() || tod() < meetingEnd) return
        for (e in extinguishers) {
            if (e.inspectedToday) continue
            if (e.inspectingBy == null) {
                val dx = safety.x - (e.cfg.pos.first + 0.5)
                val dy = safety.y - (e.cfg.pos.second + 0.5)
                if (kotlin.math.hypot(dx, dy) > 1.2) continue
                val (dur, honest) = rollInspect()
                e.inspectingBy = safety.cfg.id
                e.inspectUntil = simSec + dur
                e.inspectDuration = dur
                e.inspectHonest = honest
                e.inspectBubble = inspectBubble(honest, "灭火器")
            }
            if (simSec >= e.inspectUntil) {
                e.inspectedToday = true
                emitDailyInspect(
                    "extinguisher", e.cfg.id, e.inspectingBy ?: safety.cfg.id,
                    e.inspectHonest, e.inspectDuration,
                )
                pushFeed(safety.cfg.id, "${e.cfg.name} 点检完成")
                e.inspectingBy = null
                e.inspectBubble = null
            }
        }
    }

    /** 落一条 JSONL daily_inspect（字段严格按 WP-6：不含 tick/kind） */
    private fun emitDailyInspect(
        targetType: String,
        targetId: String,
        workerId: String,
        honest: Boolean,
        durationSec: Double,
    ) {
        dailyInspectCount += 1
        val line = "{\"type\":\"daily_inspect\",\"sim_unix\":" + simUnix +
            ",\"sim_date\":\"" + J.esc(simDateStr()) + "\"" +
            ",\"t\":\"" + clockStr(tod()) + "\"" +
            ",\"target_type\":\"" + J.esc(targetType) + "\"" +
            ",\"target_id\":\"" + J.esc(targetId) + "\"" +
            ",\"worker_id\":\"" + J.esc(workerId) + "\"" +
            ",\"result\":\"ok\",\"honest\":" + honest +
            ",\"duration_sec\":" + String.format(Locale.ROOT, "%.1f", durationSec) + "}"
        onLine?.invoke(line)
        onInspectLine?.invoke(line)
    }

    private fun handleSchedule() {
        val t = tod()
        val sh = cfg.shift
        // 跨日后重新排队进厂：07:30（提前 30 分钟）清掉昨天的刷卡标记
        val preShiftStart = sh.start - 30 * 60
        if (!didPreShift && t >= preShiftStart && t < sh.start) {
            didPreShift = true
            for (w in workers) w.gateLogged = false
        }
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
        // WP-4：一次性喊话/修枪/私聊气泡 > 「看板连不上」降级气泡 > 吃瓜气泡
        if (w.bubbleOverride != null && simSec < w.bubbleOverrideUntil) {
            w.bubble = w.bubbleOverride
        } else if (simSec < w.labelBubbleUntil || labelBlocked(w.stationId)) {
            w.bubble = labelBubble
        } else if (crowds.containsKey(w.cfg.id)) {
            w.bubble = w.crowdBubble
        }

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
        // WP-3：新增 exec 只影响前端展示与节拍，不参与任何状态机判定
        val labelTask = stationScans.values.firstOrNull { it.workerId == w.cfg.id }
        if (labelTask != null && w.intent == "work") {
            val st = stations.firstOrNull { it.id == labelTask.stationId }
            if (st != null && canScanAt(w, st)) w.exec = "scanning"
        }
        val inTask = inScans[w.cfg.id]
        if (inTask != null && w.intent == "carry") {
            val dest = stations.firstOrNull { it.id == inTask.dest }
            if (dest != null && canScanAt(w, dest)) w.exec = "scanning_in"
        }
        // WP-4：W05 上门修扫码枪 → exec=repairing_scanner（走过去途中是 walking）
        val rt = repairTask
        if (rt != null && w.cfg.id == "W05") {
            val st = stations.firstOrNull { it.id == rt.stationId }
            if (rt.phase == "repairing" && st != null && canScanAt(w, st)) w.exec = "repairing_scanner"
        }
        // WP-6：每日开工前点检 → exec=inspecting（工站与灭火器共用）
        val inspStation = stations.firstOrNull { it.inspecting && it.inspectWorker == w.cfg.id }
        if (inspStation != null && nearStation(w, inspStation)) {
            w.exec = "inspecting"
            w.bubble = inspStation.inspectBubble
        }
        val extTask = extinguishers.firstOrNull { it.inspectingBy == w.cfg.id }
        if (extTask != null) {
            w.exec = "inspecting"
            w.bubble = extTask.inspectBubble
        }
        // 班长当面对账：当事人与班长在面对面/闭环阶段都显示 exec=reconciling（停步 + 暂停手头动作）
        if (w.reconciling || (w === leadWorker &&
                reconcileTask?.let { it.started && it.phase != "chase" } == true)
        ) {
            w.exec = "reconciling"
        }
        // Step 3：班长平账当口，被点名的当事人也显示 reconciling（停步 + 暂停手头动作）
        if (w.deficitHold || (w === leadWorker &&
                deficitCase?.let { it.phase == "talk" } == true)
        ) {
            w.exec = "reconciling"
        }
        // WP-4 信息差：只有「按扳机失败」之后本人执行态才变成 WAITING_LABEL（看板端 scanner_offline 早就亮了）
        if (simSec < w.waitingLabelUntil) w.exec = "WAITING_LABEL"
    }

    private fun decide(w: WorkerAgent, t: Int, dt: Double): Desired {
        val sh = cfg.shift
        if (w.absent) return Desired("absent", null, null, null)

        // 0.01 被班长揪住对账：原地停步、暂停手头动作（站里照常算有人，不算 UNATTENDED）
        if (w.reconciling) {
            val cell = w.reconcileCell ?: (w.x.toInt() to w.y.toInt())
            return Desired("work", cell, w.stationId, reconcileWorkerLine)
        }

        // 0.015 负库存闭环：班长平账时被点名的当事人原地停步配合核对（与上面的丢件对账分开）
        if (w.deficitHold) {
            val cell = w.deficitHoldCell ?: (w.x.toInt() to w.y.toInt())
            return Desired("work", cell, w.stationId, "我看看账…")
        }

        // 0.02 班长正在对账：追击阶段跟着当事人实时位置走，面对面阶段原地不动
        if (w === leadWorker) {
            val task = reconcileTask
            if (task != null && task.started) {
                if (task.phase == "chase") {
                    val tgt = workers.firstOrNull { it.cfg.id == task.targetWorkerId }
                    if (tgt != null) {
                        return Desired(
                            "reconcile", nearestWalkable(tgt.x.toInt() to tgt.y.toInt()), null,
                            "找${tgt.cfg.name}对账！",
                        )
                    }
                } else {
                    val cell = nearestWalkable(w.x.toInt() to w.y.toInt())
                    return Desired("reconcile", cell, null, reconcileLeadLine.ifEmpty { "对账中" })
                }
            }
        }

        // 0.03 WP-4：W05 拎着工具包去修扫码枪（设备工程师的最高优先级）
        if (w.cfg.id == "W05") {
            val rt = repairTask
            if (rt != null) {
                val st = stations.firstOrNull { it.id == rt.stationId }
                if (st != null) {
                    val b = if (rt.phase == "repairing") repairBubble else "去修扫码枪"
                    return Desired("work", scanSpot(st), null, b)
                }
            }
        }
        // 0.04 WP-4：社恐不广播，自己抱着事走到 W05 旁边小声说
        val ask = shyAsks[w.cfg.id]
        if (ask != null && ask.walk) {
            val eng = workers.firstOrNull { it.cfg.id == "W05" }
            if (eng != null) {
                return Desired(
                    "work", nearestWalkable(eng.x.toInt() to eng.y.toInt()), null, "去找荷取",
                )
            }
        }

        // 0. 手里有料 → 先去取/送，别的一律靠后（一趟可带多件）
        val cj = w.carryJobs.firstOrNull()
        if (cj != null) {
            // G：送到下游要停在该工站 work_pos 旁（入库扫码枪就在那儿），不再在码头远程扫
            val dest = stations.firstOrNull { it.id == cj.to }
            val src = stations.firstOrNull { it.id == cj.from }
            val cell = if (cj.phase == "toSrc") dockCell(cj.from) else (dest?.let { scanSpot(it) } ?: dockCell(cj.to))
            val n = w.carryJobs.size
            val toName = dest?.cfg?.name ?: cj.to
            val fromName = src?.cfg?.name ?: cj.from
            val label = if (cj.phase == "toDst") "送料到 ${toName}${if (n > 1) " ×$n" else ""}"
            else "去 ${fromName} 取料"
            return Desired("carry", cell, null, label)
        }

        // 0.5 有目标就去揪人（领导发现岗位没人 → 直奔厕所/吸烟室/早会区）
        val hunt = w.huntTarget
        if (hunt != null) {
            return Desired("work", ((hunt.x.toInt()).coerceAtLeast(0)) to ((hunt.y.toInt()).coerceAtLeast(0)), null, "去揪人")
        }

        // 0.6 WP-6：正在点检灭火器 → 站定点位旁看完（1~10 模拟秒），不做别的
        val extTask = extinguishers.firstOrNull { it.inspectingBy == w.cfg.id }
        if (extTask != null) return Desired("work", extTask.cfg.pos, null, "点检灭火器")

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
                "recover" -> "去捡丢件"
                "lost_review" -> "去复核丢件"
                "spot_check" -> "去核账"
                "qa_revive" -> "去收次品"
                // Step 3 负库存闭环：现场补扫 / 班长找当事人平账
                "deficit_rescan" -> "这批没入库，我补扫一下"
                "deficit_settle" -> "这账对不上，过来对一下"
                "crowd" -> w.crowdBubble ?: "凑热闹"
                else -> null
            })
        }
        if (ov != null) {
            w.overrideIntent = null
            w.overrideTarget = null
        }
        // 5.5 WP-3 规则 1：被派去贴标 → 优先走到该工站的扫描点（临时差事压过原工位任务；
        //     用 scanSpot 而不是 work_pos，work_pos 可能不可走，走不到就成了永久占坑）
        val labelTask = stationScans.values.firstOrNull { it.workerId == w.cfg.id }
        if (labelTask != null) {
            val st = stations.firstOrNull { it.id == labelTask.stationId }
            if (st != null) {
                val bubble = if (nearStation(w, st)) "贴标中" else "去贴标"
                return Desired("work", scanSpot(st), null, bubble)
            }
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
        // 对账期间当事人停步暂停手头动作：仍按「有人在岗」算，不计入 UNATTENDED、不触发查岗
        val reconcilingHere = workers.any { it.reconciling && it.stationId == s.id }
        // 被派去给别人贴标的人暂时不在自己的工位上：这是任务使然，不算本工站空岗
        val labelingElsewhere = workers.any { w ->
            w.stationId == s.id && !w.absent && w.intent == "work" &&
                stationScans.values.any { it.workerId == w.cfg.id && it.stationId != s.id }
        }
        val attended = c.auto || present.isNotEmpty() || reconcilingHere || labelingElsewhere
        val cleanup = tod() >= cfg.shift.end - cfg.shift.cleanupMinutes * 60 && tod() < cfg.shift.end
        val eff = if (cleanup) 0.5 else 1.0

        // WP-6：早会后、当天首次投产前必须先点检；点检中按正常作业算（不告警、不产出）
        if (stepStationInspect(s, present)) {
            s.state = "RUNNING"
            return
        }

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
        // 出库位已满就不许开工：否则本周期扣掉的料会随「产物放不下」一起蒸发，
        // 而看板只在 scan/out 时扣 in_buf，账面输入缓存会永久多出一份（实测 ST03 两班 +357）。
        if (s.outTotal >= c.outCap) {
            s.holdOutput = true
            s.state = "BLOCKED"
            s.lastBlockedReason = "out_cap"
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
            val target = c.produces.minByOrNull { s.countOut(it) } ?: return
            // 货架只囤少量：囤满出库区会让原料在「已出库未扫入」里放超过 lost_timeout 被误判丢件
            if (s.outTotal >= c.outCap || s.countOut(target) >= Chaos.RAW_SHELF_TARGET) {
                s.progress = 1.0
                return
            }
            s.progress -= 1.0
            s.addOut(target)
            // WP-3 规则 1 前置：仓库出料也必须是「实物」，先囤在未扫码区，等仓管批量 scan/out 打码。
            // 之前这里只有计数没有实物，下游一直漏扫、扣成负数（联机实测 149 条 DISHONESTY 的根因）。
            val part = PhysicalPart(null, target, s.id)
            part.createdAt = simSec
            if (rnd.nextDouble() < Chaos.RAW_DEFECT_PROB) {      // 供应商来料隐蔽损坏
                part.defect = true
                part.defectCause = "supplier"
                defectMadeCount += 1
            }
            s.unscannedOut.add(part)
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
            val donor = stations.firstOrNull { it !== s && it.cfg.produces.contains(p) } ?: continue
            // WP-3：只搬「已经扫码打标、带真实 serial_no」的实物。
            // 未扫码堆积（unscannedOut）在打标之前不能往下游走，否则下游扫不进、账越扣越负。
            // FIFO：按入缓存/产出时刻升序取，先出库的先搬——老件不再被新件插队压在货架上吃灰。
            val part = donor.outParts
                .filter { it.itemType == p && !it.reserved }
                .minByOrNull { it.fifoAt }
                ?: continue
            part.reserved = true
            donor.reservedOut[p] = donor.countReserved(p) + 1   // 只预留，不真扣，上游才看得到堵
            val a = dockOf(donor.id)
            if (jobs.size < 400) {
                jobs.add(
                    TransferJob(++partSeq, p, donor.id, s.id, "waiting", a.first, a.second, part = part),
                )
            }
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
                // WP-3：打标后下游等不起 90 秒，60 秒还没凑够 3 件也发车（不改变「一趟最多 4 件」）
                if (route.size < 3 && oldest < 60.0) continue
                val same = route.take(MAX_CARRY)
                for (j in same) {
                    j.carrier = free
                    j.phase = "toSrc"
                    free.carryJobs.add(j)
                }
                emitEvent(
                    "carry_assign", "worker" to free.cfg.id, "item" to job.type,
                    "from" to job.from, "to" to job.to, "n" to same.size,
                )
            }
        }
        // ② 推进：按第一位任务的阶段走，到位后成批切换 / 交付
        for (w in workers) {
            if (w.carryJobs.isEmpty()) continue
            if (inScans.containsKey(w.cfg.id)) continue          // 正在下游逐件扫入库，别打断
            val lead = w.carryJobs.first()
            val near = if (lead.phase == "toSrc") {
                val g = dockOf(lead.from)
                kotlin.math.hypot(w.x - g.first, w.y - g.second) < 1.2
            } else {
                // G：送到工站后要走到 work_pos 旁才能按入库枪
                val dest = stations.firstOrNull { it.id == lead.to }
                dest != null && canScanAt(w, dest)
            }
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
                        // WP-3：实物跟着任务走（只在 pullInputs 里挑过已打标的件）
                        val p = j.part
                        if (p != null) {
                            d.outParts.remove(p)
                            p.reserved = false
                        }
                    }
                    j.phase = "toDst"
                    j.dwellUntil = simSec + 2.0 + 0.5 * w.carryJobs.size
                }
                emitEvent(
                    "carry_pickup", "worker" to w.cfg.id, "item" to lead.type,
                    "from" to lead.from, "n" to w.carryJobs.size,
                    "serial" to lead.part?.serialNo,
                )
                pushFeed(w.cfg.id, "从 ${lead.from} 取了 ${w.carryJobs.size} 件 ${lead.type}，送往 ${lead.to}")
            } else {
                if (simSec < lead.dwellUntil) continue
                val dest = stations.firstOrNull { st -> st.id == lead.to } ?: continue
                // WP-3：只在作业时段开扫；午休/下班时货先压在手里，避免反复建/撤任务空转
                if (!onDutyNow()) continue
                // WP-3 规则 2：到下游切 exec="scanning_in"，逐件 scan/in 再放进 inBuf
                startInScan(w, dest, lead)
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
        if (s.outTotal >= c.outCap) {   // 只看物理占位：reservedOut 的件已在 outBuf 里，重复计入会假堵
            s.holdOutput = true
            return
        }
        // 规则 7：分心/新手容易出次品（defect_prob 是「每件」事件概率，不乘 dt）
        val op = s.operator?.let { id -> workers.firstOrNull { it.cfg.id == id } }
        val defectP = op?.cfg?.defectProb ?: 0.015
        for (p in c.produces) if (s.outTotal < c.outCap) {
            s.addOut(p)
            val part = PhysicalPart(null, p, s.id)
            part.createdAt = simSec
            if (rnd.nextDouble() < defectP) {
                part.defect = true
                part.defectCause = if (rnd.nextDouble() < 0.4) "supplier" else "skill"
                defectMadeCount += 1
                emitEvent(
                    "defect_made", "station" to s.id, "worker" to op?.cfg?.id, "item" to p,
                    "cause" to part.defectCause,
                )
            }
            s.unscannedOut.add(part)   // 规则 1：先堆着，攒批再打标
        }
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
        sb.append(",\"sim_unix\":").append(simUnix)
        sb.append(",\"sim_date\":\"").append(J.esc(simDateStr())).append('"')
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
            // WP-4：携带物（给前端在头像旁画物料）——只算真正取到手的，空手为 []
            val carried = LinkedHashMap<String, Int>()
            for (j in w.carryJobs) {
                if (j.phase != "toDst") continue
                carried[j.type] = (carried[j.type] ?: 0) + 1
            }
            sb.append(",\"carrying\":[")
            var ck = 0
            for ((t, n) in carried) {
                if (ck > 0) sb.append(',')
                sb.append("{\"item\":\"").append(J.esc(t)).append("\",\"qty\":").append(n).append('}')
                ck += 1
                if (ck >= 2) break
            }
            sb.append(']')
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
            // WP-2/WP-4：拿不到 SN 的窗口 / 扫码枪离线 → 对外显示 WAITING_LABEL（只改展示，内部状态机不变）
            sb.append(",\"state\":\"").append(stationDisplayState(s)).append('"')
            // WP-4：看板先知道扫码枪离线（device / network），工人要等按扳机才 WAITING_LABEL
            sb.append(",\"scanner_offline\":").append(s.scannerOffline)
            sb.append(",\"scanner_cause\":").append(if (s.scannerCause == "network") "\"network\"" else "\"device\"")
            sb.append(",\"scanner_aware\":").append(s.scannerAware)
            sb.append(",\"in\":").append(s.inTotal)
            sb.append(",\"out\":").append(s.outTotal)
            // WP-4：未扫码堆积区件数 + 已打标待运件数（前端角标用）
            sb.append(",\"unscanned_out\":").append(s.unscannedOut.size)
            sb.append(",\"out_parts\":").append(s.outParts.size)
            val inCapTotal = c.inCap * c.requires.size.coerceAtLeast(1)
            sb.append(",\"in_cap\":").append(inCapTotal)
            sb.append(",\"in_cap_per_part\":").append(c.inCap)
            sb.append(",\"out_cap\":").append(c.outCap)
            sb.append(",\"progress\":").append(J.num(s.progress.coerceIn(0.0, 1.0)))
            // WP-6：当日开工点检是否已完成（只增字段）
            sb.append(",\"inspected_today\":").append(s.inspectedToday)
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

        // WP-6：厂区灭火器点位与当日点检状态
        sb.append(",\"extinguishers\":[")
        extinguishers.forEachIndexed { i, e ->
            if (i > 0) sb.append(',')
            sb.append("{\"id\":\"").append(J.esc(e.cfg.id)).append('"')
            sb.append(",\"name\":\"").append(J.esc(e.cfg.name)).append('"')
            sb.append(",\"pos\":[").append(e.cfg.pos.first).append(',').append(e.cfg.pos.second).append(']')
            sb.append(",\"owner_id\":\"").append(J.esc(e.cfg.ownerId)).append('"')
            sb.append(",\"inspected_today\":").append(e.inspectedToday)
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
        // WP-3 混乱统计（前端/验收用，字段只增不改）
        sb.append(",\"scan_out\":").append(scanOutCount)
        sb.append(",\"scan_in\":").append(scanInCount)
        sb.append(",\"phantom\":").append(phantomCount)
        sb.append(",\"borrow_card\":").append(borrowCount)
        // 贴标任务看护（ST02/ST05 死锁验收用，字段只增不改）
        sb.append(",\"station_scan_timeout\":").append(stationScanTimeoutCount)
        sb.append(",\"station_scan_reassign\":").append(stationScanReassignCount)
        sb.append(",\"station_scan_giveup\":").append(stationScanGiveupCount)
        sb.append(",\"skip_scan\":").append(skipScanCount)
        sb.append(",\"dropped\":").append(droppedParts.size)
        sb.append(",\"discard\":").append(discardBins.values.sumOf { it.size })
        sb.append(",\"qa_queue\":").append(qaQueue.size)
        sb.append(",\"defect_made\":").append(defectMadeCount)
        sb.append(",\"defect_found\":").append(defectFoundCount)
        sb.append(",\"repaired\":").append(repairCount)
        sb.append(",\"spot_check\":").append(spotCheckCount)
        sb.append(",\"reconcile_started\":").append(reconcileCount)
        sb.append(",\"reconcile_done\":").append(reconcileDoneCount)
        // WP-4 验收字段（只增不改）
        sb.append(",\"scanner_faults\":").append(scannerFaultCount)
        sb.append(",\"scanner_repaired\":").append(scannerRepairCount)
        sb.append(",\"scanner_network_failed\":").append(scannerNetworkFailCount)
        sb.append(",\"scanner_recovered\":").append(scannerRecoverCount)
        sb.append(",\"scan_refused_not_at_station\":").append(refusedScanCount)
        sb.append(",\"scan_in_blocked\":").append(blockedScanInCount)
        sb.append(",\"crowd\":").append(crowdCount)
        sb.append(",\"private_ask\":").append(privateAskCount)
        sb.append(",\"plant_network_down\":").append(plantOutage)
        // C9：班长复核全厂 LOST 的验收字段（只增不改）
        sb.append(",\"lost_review\":").append(lostReviewCount)
        sb.append(",\"lost_review_queue\":").append(lostReviewQueue.size)
        sb.append(",\"confirm_lost\":").append(confirmLostCount)
        sb.append(",\"lost_refund\":").append(lostRefundCount)
        // Step 3：负库存闭环验收字段（只增不改）
        sb.append(",\"deficit_rescan\":").append(deficitRescanCount)
        sb.append(",\"deficit_settled\":").append(deficitSettledCount)
        sb.append(",\"deficit_active\":").append(if (deficitCase != null) 1 else 0)
        sb.append(",\"deficit_queue\":").append(deficitQueue.size)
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
                ",\"sim_unix\":" + simUnix + ",\"sim_date\":\"" + J.esc(simDateStr()) + "\"" +
                ",\"kind\":\"keyframe\",\"snapshot\":" + snapshotJson(slim = true) + "}")
        }
    }

    // ---------------------------------------------------------------- 控制

    fun applySpeed(v: Int) {
        // 上限 1000×：主循环把每个 tick 的目标时长拆成 ≤0.5 模拟秒的子步，物理精度不随倍速下降
        speed = v.coerceIn(1, 1000)
    }

    /**
     * 验收构造（POST /control action=lost_confirm_probe）：直接让 W01 对一件活跃 LOST 走确认丢失分支
     * （不等寻路，用来稳定复现扣款回执/气泡/事件）。正常节拍里由 [stepLostReviews] 自动走同一条路径。
     */
    fun debugLostConfirmProbe(serial: String? = null): String {
        val k = kanban ?: return "{\"ok\":false,\"why\":\"offline\"}"
        val lead = leadWorker ?: return "{\"ok\":false,\"why\":\"no_lead\"}"
        var sn = serial?.takeIf { it.isNotBlank() }
        var sid = ""
        var type: String? = null
        val node = k.stateQuiet()
        val alerts = node?.get("alerts")
        if (sn != null) {
            alerts?.firstOrNull { it["serial_no"]?.asText() == sn }?.let {
                sid = it["station_id"]?.takeIf { v -> !v.isNull }?.asText().orEmpty()
                type = it["item_type"]?.takeIf { v -> !v.isNull }?.asText()
            }
        } else if (alerts != null && alerts.isArray) {
            val hit = alerts.firstOrNull {
                it["code"]?.asText() == "LOST" &&
                    it["acked"]?.asBoolean() != true &&
                    it["serial_no"]?.takeIf { v -> !v.isNull }?.asText()?.isNotBlank() == true &&
                    it["station_id"]?.takeIf { v -> !v.isNull }?.asText()?.isNotBlank() == true
            }
            if (hit != null) {
                sn = hit["serial_no"].asText()
                sid = hit["station_id"].asText()
                type = hit["item_type"]?.takeIf { v -> !v.isNull }?.asText()
            }
        }
        val serialNo = sn ?: return "{\"ok\":false,\"why\":\"no_lost_alert\"}"
        confirmLostPart(lead, LostReviewTask(serialNo, sid, type, (0 to 0), null, null, simSec))
        lostReviewedSerials.add(serialNo)
        // 给验收/复盘留痕：这条 confirm_lost 是 /control 构造的，不是自然复核
        emitEvent("lost_probe_constructed", "mode" to "confirm_lost", "serial" to serialNo)
        val r = k.lastConfirmLost
        return "{\"ok\":" + (r != null) + ",\"constructed\":true,\"serial\":\"${J.esc(serialNo)}\"," +
            "\"station\":\"$sid\",\"worker\":\"${J.esc(r?.workerId ?: "")}\"," +
            "\"worker_name\":\"${J.esc(r?.workerName ?: "")}\",\"amount\":" + J.n2(r?.amount ?: 0.0) + "}"
    }

    /**
     * 验收构造（POST /control action=deficit_probe，`{"station":"ST07","item":"router_tested"}`）：
     * 让 W01 立刻走**班长平账分支**（跳过补扫判定），验证 spot_check(delta=+1) 全链路。
     * 正常节拍里由 [onKanbanAlert] 的 DISHONESTY 自动接单，这个口子只在后端还没落地时单独验。
     */
    fun debugDeficitProbe(stationId: String?, itemType: String?): String {
        val st = stationId?.takeIf { it.isNotBlank() }?.let { id ->
            stations.firstOrNull { it.id == id }
        } ?: return "{\"ok\":false,\"why\":\"no_station\"}"
        val type = itemType?.takeIf { it.isNotBlank() }
            ?: st.cfg.requires.firstOrNull() ?: st.cfg.produces.firstOrNull()
            ?: return "{\"ok\":false,\"why\":\"no_item_type\"}"
        if (!(st.cfg.requires.contains(type) || st.cfg.produces.contains(type))) {
            return "{\"ok\":false,\"why\":\"item_not_in_station\",\"station\":\"${st.id}\"}"
        }
        val lead = leadWorker ?: return "{\"ok\":false,\"why\":\"no_lead\"}"
        // 同站同品类已有在途单：先让位（构造优先，别叠单）
        deficitCase?.let { cur ->
            if (cur.stationId != st.id || cur.itemType != type) abortDeficit(cur, "replaced_by_probe")
        }
        deficitQueue.removeAll { true }
        deficitDebounce.remove("${st.id}/$type")
        val c = DeficitCase(st.id, type, 1, simSec)
        c.reporterId = reporterFor(st)
        c.localInAtAccept = st.countIn(type)
        deficitCase = c
        deficitProbeCount += 1
        emitEvent(
            "deficit_probe_constructed", "station" to st.id, "item" to type,
            "reporter" to c.reporterId, "by" to lead.cfg.id,
        )
        escalateDeficit(c, "probe")
        return "{\"ok\":true,\"constructed\":true,\"station\":\"${st.id}\"," +
            "\"item\":\"${J.esc(type)}\",\"reporter\":\"${J.esc(c.reporterId ?: "")}\"," +
            "\"phase\":\"${c.phase}\",\"deficit_qty\":${c.deficitQty}}"
    }

    /**
     * 验收构造（POST /control action=lost_refund_probe）：把一件班长已确认丢失的件在下游「奇迹找回」
     * 扫入一次，验证 scan/in 的 refund 冲正 + 「扣的钱退回来了」播报链路。
     * 正常节拍几乎不会自然出现（复核没找到 = 本地确实没有实物），所以只留这个显式入口做联调演示。
     */
    fun debugLostRefundProbe(serial: String? = null): String {
        val k = kanban ?: return "{\"ok\":false,\"why\":\"offline\"}"
        val sn = serial?.takeIf { it.isNotBlank() } ?: confirmedLostSerials.firstOrNull()
            ?: return "{\"ok\":false,\"why\":\"no_confirmed_lost\"}"
        val dest = stations.firstOrNull { it.cfg.deactivateOnIn && it.cfg.kind != "warehouse" }
            ?: stations.firstOrNull { it.cfg.kind == "process" }
            ?: return "{\"ok\":false,\"why\":\"no_station\"}"
        val actor = dest.operator?.let { id -> workers.firstOrNull { it.cfg.id == id } }
            ?: leadWorker ?: return "{\"ok\":false,\"why\":\"no_worker\"}"
        val receipt = k.scanIn(dest.id, actor.cfg.id, sn, simUnix)
            ?: return "{\"ok\":false,\"why\":\"scan_in_failed\",\"serial\":\"${J.esc(sn)}\"}"
        scanInCount += 1
        if (receipt.refunded) onLostRefund(actor, dest, null, sn, receipt)
        emitEvent("lost_probe_constructed", "mode" to "lost_refund", "serial" to sn)
        return "{\"ok\":true,\"constructed\":true,\"serial\":\"${J.esc(sn)}\"," +
            "\"station\":\"${dest.id}\",\"worker\":\"${actor.cfg.id}\"," +
            "\"refund_worker\":\"${J.esc(receipt.refundWorkerId ?: "")}\"," +
            "\"refund_amount\":" + J.n2(receipt.refundAmount) + "}"
    }

    /** 验收①：构造一次远程扫码（人离目标工站很远）→ 必须被拒、事件落盘、账本零变更 */
    fun debugRemoteScanProbe(): String {
        val st = stations.firstOrNull { it.cfg.produces.isNotEmpty() }
            ?: return "{\"ok\":false,\"why\":\"no_station\"}"
        val far = workers.firstOrNull { !it.absent && !canScanAt(it, st) }
            ?: return "{\"ok\":false,\"why\":\"everyone_is_at_station\"}"
        val before = refusedScanCount
        val part = PhysicalPart(null, st.cfg.produces.first(), st.id)
        val accepted = scanOneOut(st, part, far)
        val refused = refusedScanCount > before
        return "{\"ok\":true,\"accepted\":" + accepted + ",\"refused\":" + refused +
            ",\"serial_assigned\":" + (part.serialNo != null) +
            ",\"scan_refused_not_at_station\":" + refusedScanCount +
            ",\"detail\":\"" + J.esc(lastScanRefusal ?: "") + "\"}"
    }

    /**
     * 样本构造（/control sim_fault）：立刻给指定工站挂设备故障。
     * value 形如 `ST04` 或 `ST04:W15`（指定按扳机的人，用于外向/社恐对照）。
     */
    fun debugForceScannerFault(stationId: String, reporterId: String?, immediate: Boolean = true): String {
        val st = stations.firstOrNull { it.id == stationId }
            ?: return "{\"ok\":false,\"why\":\"no_station\"}"
        val rep = reporterId?.takeIf { it.isNotBlank() }?.let { id ->
            workers.firstOrNull { it.cfg.id == id }
        }
        if (reporterId?.isNotBlank() == true && rep == null) {
            return "{\"ok\":false,\"why\":\"no_worker\"}"
        }
        st.scannerOffline = true
        st.scannerOfflineSince = simSec
        st.scannerCause = "device"
        st.scannerHiddenUntil = if (immediate) simSec else simSec + hiddenWindow()
        emitEvent("scanner_offline", "station" to st.id, "kind" to "device", "synthetic" to true)
        var triggered = false
        if (immediate && rep != null) {
            if (!canScanAt(rep, st)) {
                // 仅构造用：把人挪到枪前，模拟他此刻正好在按扳机
                val spot = scanSpot(st)
                rep.x = spot.first + 0.5
                rep.y = spot.second + 0.5
                rep.goalCell = null
                rep.path.clear()
            }
            triggered = true
            triggerScannerFailure(st, rep)
        }
        return "{\"ok\":true,\"station\":\"" + st.id + "\",\"worker\":\"" + (rep?.cfg?.id ?: "") +
            "\",\"triggered\":" + triggered + ",\"scanner_offline\":true}"
    }

    // ------------------------------------------------------------ C12 时钟落盘

    /** C12：挂上时钟落盘回调（非 headless 才挂，headless 不读写正式时钟）。
     *  挂上即写一次，保证 `simulator/sim_unix.txt` 立刻存在；之后每推进 30 模拟秒写一次。 */
    fun attachClockPersist(write: (Long) -> Unit) {
        clockPersist = write
        lastClockPersistUnix = simUnix
        write(simUnix)
    }

    /** C12 续跑：把落盘值/后端 state 的新时钟接进来（只增不减，绝不回拨）。 */
    fun resumeClock(unix: Long) {
        if (unix <= simUnix) return
        simUnix = unix
        simUnixFrac = 0.0
        lastDayIndex = dayIndex
        lastKeyframeSec = -1.0
    }

    /**
     * 跳转时钟：`HH:MM` = 当前 dayIndex 的该时刻；`D:HH:MM` = 第 D 天（0 起）的该时刻。
     */
    fun seek(spec: String) {
        val parts = spec.trim().split(':')
        val target = if (parts.size >= 3) {
            val d = parts[0].toLongOrNull() ?: 0L
            d * Unix.DAY_SECONDS + parseClock(parts.drop(1).joinToString(":"))
        } else {
            dayIndex * Unix.DAY_SECONDS + parseClock(spec)
        }
        simUnix = target.coerceAtLeast(0L)
        simUnixFrac = 0.0
        if (dayIndex != lastDayIndex) {
            lastDayIndex = dayIndex
            resetDailyState()
        }
        lastKeyframeSec = -1.0
    }
}
