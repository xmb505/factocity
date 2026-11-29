package io.factocity.sim

import java.util.Random

// ---------------------------------------------------------------------------
// WP-3 · 混乱 AI：常数与状态载体
//
// 施工图 §2「真实工厂人物行为与混乱场景矩阵」八条规则的参数全部集中在这里。
// 约定：
//   * 凡是「每秒」概率（摸鱼、丢件、代班…）一律 × dt 再用，20Hz 下不会放大 20 倍；
//   * 凡是「每件 / 每趟 / 每次扫码」的事件概率（空气件、漏扫、次品）不乘 dt。
// 每个常数后面都标了真实量级，便于和「每班 2~3 次」这种口径对账。
// ---------------------------------------------------------------------------

object Chaos {

    // ---- 规则 1：先囤积后批量扫码 -------------------------------------------
    /** 每件扫码耗时 1.5~2.5 模拟秒（施工图 §2.1） */
    const val SCAN_PART_SEC_MIN = 1.5
    const val SCAN_PART_SEC_MAX = 2.5
    /** 下游某品类可用量低于此值即视为「催料」 → 立刻清空囤积 */
    const val URGE_LOW_STOCK = 2
    /** 距午休/下班不足 5 分钟 → 清空囤积 */
    const val BREAK_FLUSH_SEC = 300
    /** 囤积到 out_cap-1 必须清，否则工站 BLOCKED 停摆 */
    const val BLOCK_FLUSH_SLACK = 1
    /**
     * 来料仓货架每品类最多囤几件。
     * 后端只按「已出库未扫入」计丢件计时，货架囤满（out_cap=24）会有一半原料放超过 300 秒
     * 被误判 LOST（实测 1042 条），所以仓库改成「少量多次」补货，货架 FIFO 能在 150 秒内转一圈。
     */
    const val RAW_SHELF_TARGET = 3

    // ---- 规则 3：半路丢件 ---------------------------------------------------
    /**
     * 搬运行走中每秒触发 toilet/smoke/slack 的概率。
     * 每班搬运在途时间约 4000~6000 秒，0.0008/s ≈ 每班 3~5 次丢件。
     */
    const val DROP_PER_SEC = 0.0012
    /** 丢件最多复活 3 次，第 3 次班长亲自限时送到下游（契约 §9.3） */
    const val REVIVE_ESCORT_AT = 3
    /** 超过 lost_timeout 再多等 20 秒才找班长（后端此时已判 LOST，避免 409 空转） */
    const val REVIVE_GRACE_SEC = 20.0
    /** 复活失败（后端还没判丢）后隔 90 秒再来一次 */
    const val REVIVE_RETRY_SEC = 90.0
    const val REVIVE_MAX_TRIES = 4

    // ---- 规则 4：漏扫入库 ---------------------------------------------------
    /**
     * 漏扫按「每趟搬运忘扫一件」判定，再 ×0.4 校准。
     * 每班约 1500 趟 × 平均 0.04 × 0.4 ≈ 20 次，落在「每班二三十次」的量级；
     * 若按每件扫入独立判定，一班 7000 次扫入会漏 280 件，负库存告警直接刷爆。
     */
    // 已按用户拍板把 ×0.4 烘焙进 config/cast.json，代码不再缩放
    const val SKIP_SCAN_TRIP_SCALE = 1.0
    /**
     * 漏扫后的自动补扫延迟 60~120 模拟秒（用户拍板）：
     * 先让下游真的扣一次料、后端报 1 条 DISHONESTY，再补扫把账回正；
     * 同一件不得重复报（补扫一到位就解掉本站的短缺锁）。
     */
    const val RESCAN_DELAY_MIN = 60.0
    const val RESCAN_DELAY_MAX = 120.0

    // ---- 规则 6：借卡代扫 ---------------------------------------------------
    /**
     * C11：无证人扫码时 **90%** 借同站/附近在场持证工友的牌、**10%** 嫌麻烦硬刷自己的卡；
     * 找不到持证工友时同样硬刷自己 → 让看板冒稀缺而真实的 HSE。
     * 概率按「每次扫码一次」判定，不乘 dt。C10 铁律：终端只读得到刷上去的牌 →
     * 上报的 worker_id 等于牌主；借卡/无证只在物理 JSONL 留痕。
     */
    const val BORROW_CARD_PROB = 0.9
    /**
     * 借牌候选的「附近」半径（格）：同站，或离扫码人 ≤N 格且在场（!absent）。
     *
     * 取 7 格 = 同排相邻工站的间距：实测唯一会无证扫码的 ST03（W05）与持 ST03 证的
     * W15（工位 ST04，6.1 格）/ W27（工位 ST08，8.6 格）从不同处一格内，3 格内整班
     * 0 候选（borrow_card=0、HSE 7 条全是硬刷）。改成 7 格后同排相邻工站的持证工友
     * 可借 → 实测 borrow_card=4、对应 serial 的 HSE=0、全厂 HSE 7→2。
     * 想回到「只借同站/贴身 3 格」：把这里改回 3.0 即可，无其他联动。
     */
    const val BORROW_CARD_NEAR_CELLS = 7.0
    /**
     * 「无证硬刷」的量：没资质的人在自己工位顺手打标，每班最多这么几批（每批 4~6 件 → HSE 20 上下）。
     * 不设上限的话 ST03/ST08 整天都是无证工在扫，HSE 会把 LOST/DISHONESTY 全盖掉（WP-2 的坑）。
     */
    const val UNLICENSED_BATCH_MAX = 4
    const val UNLICENSED_BATCH_PROB = 0.3

    // ---- 规则 1：批量贴标任务的看护（ST02/ST05 自动站死锁）------------------
    /**
     * 代扫人被别的事拉住、一直走不到工站：超过这么久没有任何一件扫码进度就判「未到岗」。
     * 不改派的话 stationScans[st] 会永久占坑（ST02 卡在 unscanned=8/out_parts=0，下游全线饿死）。
     */
    const val SCAN_TASK_STALL_SEC = 60.0
    /** 同一工站 120 秒内允许的改派次数上限，超了就放弃本次任务、让该站正常排队 */
    const val SCAN_REASSIGN_WINDOW_SEC = 120.0
    const val SCAN_REASSIGN_MAX = 3

    // ---- 规则 7：次品流转 ---------------------------------------------------
    /**
     * defect_prob 契约区间 0.01~0.05，是「一件产品出次品的概率」；
     * 摊到每个中间件上必须缩，否则一班 3900 件中间件会出 80+ 件次品、产线被返修吃穿。
     * 0.25 缩放后每班 10~20 件次品，正好落在「每班十几件」的量级。
     */
    // 已按用户拍板把 ×0.25 烘焙进 config/cast.json，代码不再缩放
    const val DEFECT_SCALE = 1.0
    /** 供应商来料不良：每件原料 0.6%，每班约 10 件 */
    const val RAW_DEFECT_PROB = 0.006
    /** 下游挑出次品的概率（有就被发现，0.6 留出「漏检流下去」的余地） */
    const val DEFECT_DISCOVER_PROB = 0.6

    // ---- 代班（规则 6 的行为前置）------------------------------------------
    /**
     * 空岗满 120 秒后，每秒 1% 概率派人顶班（每班约 8~15 次）。
     * 顶班的人一到位就算「到岗」，原主回来（工站重新有人）就立刻还岗——
     * 不然一个无证实习生会在别人的工站上刷一整个班，HSE 会把别的告警全盖掉。
     */
    const val COVER_PER_SEC = 0.01
    const val COVER_UNATTENDED_SEC = 120.0
    const val COVER_SEC = 600.0
    /** 顶班至少待这么久才允许还岗（避免刚落脚就走） */
    const val COVER_MIN_SEC = 120.0

    // ---- 班长点检（规则 4/5 的收尾）----------------------------------------
    /** 负库存告警出现后多久班长走过去核账（给现场一点「反应时间」） */
    const val SPOT_CHECK_MIN_AGE = 60.0
    /** 漏扫补扫：现场工发现后很快就能把实物补登记（否则账面负着会一直刷告警） */
    const val RESCAN_MIN_AGE = 5.0
    /** 空气件要过这么久才「被班长察觉」 */
    const val PHANTOM_CHECK_MIN_AGE = 120.0
    /** 同一个工站同类账实不符只核一次，避免刷屏 */
    const val SPOT_CHECK_COOLDOWN_SEC = 1800.0

    // ---- WP-4：扫码枪离线 / 工程师上门 --------------------------------------
    /**
     * 设备故障（可修）：每班 1~3 次（SCANNER_FAULT_MAX_PER_SHIFT 封顶）。
     * 按秒概率 ×dt 使用；量级 = 每上午（08:00~12:00 ≈ 4h）约 2~3 台，整班封顶 3 台。
     * 纯离线（看板根本连不上）不再叠设备故障，直接走 network 口径。
     */
    const val SCANNER_FAULT_PER_SEC = 1.0 / 3000.0
    /** 一班最多这么多台扫码枪故障（随机抽签，不可无限刷） */
    const val SCANNER_FAULT_MAX_PER_SHIFT = 3
    /** 故障瞬间看板已知，但驻站工人要等「按扳机」才发现：隐藏窗口 6~18 模拟秒 */
    const val SCANNER_HIDDEN_MIN = 6.0
    const val SCANNER_HIDDEN_MAX = 18.0
    /** 网络离线时看板端先标 WAITING_LABEL，至少比 scanner_offline 晚这么多模拟秒 */
    const val NETWORK_LABEL_DELAY = 20.0
    /** W05 修枪耗时 5~8 模拟秒 */
    const val REPAIR_SEC_MIN = 5.0
    const val REPAIR_SEC_MAX = 8.0
    /** 后端真挂了：W05 修不了，每 30 模拟秒探一次 /health，通了自动复工 */
    const val NETWORK_PROBE_SEC = 30.0
    /** 吃瓜围观：站旁边看 10~15 模拟秒，全厂最多 3 个闲人同时围观 */
    const val CROWD_WATCH_MIN = 10.0
    const val CROWD_WATCH_MAX = 15.0
    const val CROWD_MAX = 3
    /** 吃瓜概率（每秒，×dt）：摸鱼的人最积极，空等/断料的人次之 */
    const val CROWD_SLACK_PER_SEC = 0.18
    const val CROWD_IDLE_PER_SEC = 0.05

    // ---- ST10 返修（规则 7 的收尾）----------------------------------------
    /** 妹红每 60 模拟秒结一件（cfg.cycle_ticks=60 对齐） */
    const val QA_RESOLVE_SEC = 60.0
    /** 修得好 55%，修不好 45% */
    const val QA_REPAIR_PROB = 0.55
    /** 报废定责：60% 归 labor（扣款+申诉），40% skill（隐蔽缺陷不扣钱） */
    const val QA_LABOR_PROB = 0.6

    // ---- 班长当面对账（DISHONESTY / PHANTOM 现场闭环）-----------------------
    /** 同一个 (当事人, 物料) 10 模拟秒内只接一单（同一件事连环告警不去重就成排队刷屏） */
    const val RECONCILE_DEBOUNCE_SEC = 10.0
    /** 一单未完成时最多再排队 2 单，超出的直接丢（宁可漏，不许堆） */
    const val RECONCILE_QUEUE_MAX = 2
    /** 追上判定：两人距离 < 1.8 格（追击途中每 tick 按实时位置重算） */
    const val RECONCILE_CATCH_DIST = 1.8
    /** 面对面对账持续 4~6 模拟秒随机 */
    const val RECONCILE_TALK_MIN = 4.0
    const val RECONCILE_TALK_MAX = 6.0
    /** 现场闭环（当事人补扫 / 班长点检）各 1~2 模拟秒，期间双方仍在原地 */
    const val RECONCILE_CLOSE_MIN = 1.0
    const val RECONCILE_CLOSE_MAX = 2.0
    /** 追击超时（模拟秒）：找不到人就放弃，别让班长满厂转一整天 */
    const val RECONCILE_CHASE_TIMEOUT_SEC = 180.0

    // ---- Step 3：负库存闭环（补扫优先 → 班长平账 +1）------------------------
    /** 同一 (工站, 品类) 300 模拟秒内不重复接单（后端已按 §7.3 去重，模拟器也别刷） */
    const val DEFICIT_COOLDOWN_SEC = 300.0
    /** 一单在处理时最多再排队 2 单 */
    const val DEFICIT_QUEUE_MAX = 2
    /** 现场补扫：派出去的人在多少模拟秒内走不到工站就转班长平账 */
    const val DEFICIT_RESCAN_TIMEOUT_SEC = 240.0
    /** 班长当面核对持续 3~4 模拟秒（谈完才调 spot_check） */
    const val DEFICIT_TALK_MIN = 3.0
    const val DEFICIT_TALK_MAX = 4.0
    /** 从「转班长」到打完电话平账的兜底（走不到也放弃，别把班长钉死） */
    const val DEFICIT_SETTLE_TIMEOUT_SEC = 300.0
    /** 派补扫时找不到合格在岗人：等这么久还没人就直接转班长 */
    const val DEFICIT_PICK_TIMEOUT_SEC = 60.0
    /** 班长追上当事人的距离（格） */
    const val DEFICIT_CATCH_DIST = 2.0

    // ---- C9：班长 W01 复核全厂 LOST -----------------------------------------
    /** 每 5 模拟秒拉一次 /kanban/state 的活跃告警（轮询用 simSec 计时，不按 tick 数） */
    const val LOST_POLL_SEC = 5.0
    /** 走到工站 work_pos / 走廊丢件点 1.0 格内才算到场 */
    const val LOST_REVIEW_REACH = 1.0
    /** 到场后现场翻找 3~4 模拟秒 */
    const val LOST_REVIEW_SEC_MIN = 3.0
    const val LOST_REVIEW_SEC_MAX = 4.0
    /** 一单未完成时最多再排队 2 单（再多直接丢了，宁可漏不许堆） */
    const val LOST_REVIEW_QUEUE_MAX = 2
    /** 单张复核单最多耗 10 分钟（走不到就放弃，别把班长钉死在路上） */
    const val LOST_REVIEW_TIMEOUT_SEC = 600.0

    // ---- 小程序 -------------------------------------------------------------

    /** 每件扫码耗时（模拟秒） */
    fun scanPartSec(rnd: Random): Double =
        SCAN_PART_SEC_MIN + rnd.nextDouble() * (SCAN_PART_SEC_MAX - SCAN_PART_SEC_MIN)

    /** 工站批次目标：batch_habit 越高越晚才扫（0=下限，1=上限） */
    fun batchTarget(habit: Double, min: Int, max: Int): Int {
        val lo = min.coerceAtLeast(1)
        val hi = max.coerceAtLeast(lo)
        val h = habit.coerceIn(0.0, 1.0)
        return (lo + h * (hi - lo)).toInt().coerceIn(lo, hi)
    }
}

// ---------------------------------------------------------------------------
// 状态载体（都被 World 持有，逻辑集中在 World，结构放这里便于阅读）
// ---------------------------------------------------------------------------

/**
 * 一个工站的「批量打标」任务：把 unscannedOut 里的实物逐件扫出库。
 * 每件间隔 1.5~2.5 模拟秒；失败一次就挂着，等 labelStateUntil 过去再续。
 */
class StationScanTask(
    val stationId: String,
    /** 当前被派去贴标的人；超时未到岗时会被改派（同一站一次只挂一个任务） */
    var workerId: String,
    val parts: MutableList<PhysicalPart>,
    val startedAt: Double,
) {
    var idx = 0
    var nextAt = 0.0
    var retryAfter = 0.0
    var lastProgressAt = 0.0
    /** 本任务已被改派过几次（同一任务最多 3 次，超了就放弃、让工站重新排队） */
    var reassigns = 0
}

/**
 * 搬运工到下游后的「扫入库」任务：手里最多 4 件，逐件 POST /scan/in。
 * [skipIndex] 是这一趟被漏扫的那一件（-1 = 没漏）。
 */
class InScanTask(
    val workerId: String,
    val dest: String,
    val jobs: MutableList<TransferJob>,
    val startedAt: Double,
) {
    var idx = 0
    var nextAt = 0.0
    var retryAfter = 0.0
    var skipIndex = -1
}

/** 半路丢在走廊/货架旁的带码工件（后端计时判 LOST，班长来捡）。 */
class DroppedPart(
    val part: PhysicalPart,
    /** 上游站：revive(mode=lost) 的 from_station */
    val from: String,
    /** 原本要送去的下游站 */
    val to: String,
    val x: Double,
    val y: Double,
    val droppedAt: Double,
) {
    /** 只在产线有效时段累加的滞留时间（对齐契约 §4.5 line_active） */
    var ageOnDuty = 0.0
    var tries = 0
    var lastTryAt = -1e9
    var revived = false
}

/** 空气件：后端会有 phantom=1 的记录，等班长点检坐实。 */
class PhantomSighting(
    val serial: String,
    val itemType: String,
    var stationId: String,
    val createdAt: Double,
) {
    var handled = false
}

/** 账实不符（负库存/空账）现场，等班长走过去核账。 */
class NegativeSighting(
    val stationId: String,
    val itemType: String,
    val serial: String?,
    val createdAt: Double,
) {
    var handled = false
}

/** 班长手头的一张点检单（negative=核负库存，phantom=坐实空气件，rescan=补扫漏扫件）。 */
class SpotTask(
    val stationId: String,
    val itemType: String,
    val serial: String?,
    val kind: String,
)

/**
 * C9：班长 W01 的一张 LOST 复核单（接单 → 走到现场 → 现场看 3~4 秒 → 复活 or 确认丢失）。
 * 数据源只认 /kanban/state 的 alerts[]：code=LOST 且带 serial_no + station_id 的结构化条目。
 */
class LostReviewTask(
    val serial: String,
    val stationId: String,
    val itemType: String?,
    /** 寻路目标格：走廊丢件点或工站 work_pos */
    val target: Pair<Int, Int>,
    /** 有走廊实物才填；null = 去工站找 */
    val droppedAt: Pair<Double, Double>?,
    /** 这趟搬运漏扫了（实物就在该下游 inBuf 里）：去这个工站补扫，不扣款 */
    val rescanStation: String?,
    val acceptedAt: Double,
) {
    /** 第一次到现场的模拟秒（<0 = 还在路上） */
    var arrivedAt = -1.0
    /** 翻找结束时刻 */
    var judgeUntil = 0.0
}

/** 复核时在本地找到的实物及其现场位置：corridor=走廊地上 / shelf=工站输出缓存 / carrier=搬运工手里。 */
class FoundPart(val part: PhysicalPart, val where: String, val dropped: DroppedPart?)

/** 一趟搬运里忘扫的那一件：实物已经到了下游，账面还挂在在途（班长可补扫）。 */
class SkippedPart(
    val serial: String,
    val stationId: String,
    val itemType: String,
    /** 源站：补扫失败时 revive(mode=lost) 要回填 from_station */
    val from: String,
    val at: Double,
    /** 允许自动补扫的最早时刻（at + 60~120 模拟秒）：先让后端记一次 DISHONESTY */
    val readyAt: Double = at,
)

/**
 * 班长 W01 的「当面找当事人对账」单（DISHONESTY / PHANTOM 的现场闭环）。
 *
 * 生命周期：chase（追人）→ talk（面对面 4~6 秒）→ close（补扫/点检 1~2 秒）→ 出 reconcile_done。
 * 当事人由告警的 `worker_id` 定位；`serial_no` / `alert_code` 原样留档，闭环报告与事件都带上。
 */
class ReconcileTask(
    val targetWorkerId: String,
    val stationId: String,
    val itemType: String,
    val serialNo: String?,
    val alertCode: String,
    val createdAt: Double,
) {
    var started = false
    /** chase / talk / close */
    var phase = "chase"
    var caughtAt = -1.0
    var talkUntil = 0.0
    var closeUntil = 0.0
    /** 现场闭环走哪条路：rescan（当事人补扫）/ spot_check（当场点检 -1） */
    var closedBy = ""
    var closeSerial: String? = null
    var closeFrom: String? = null
    var leadLine = ""
    var workerLine = ""
}

/**
 * Step 3：一条负库存闭环单（同一 `(station_id, item_type)` 同一时刻只有一单）。
 *
 * 数据源只认 `DISHONESTY` 告警的结构化字段（`station_id` / `item_type` / `deficit_qty`），
 * 绝不从中文 msg 里抠。生命周期：
 *
 * 1. `rescan`：先查该站该品类有没有实物漏扫件（[SkippedPart]）。有 → 派该站**最近的合格在岗人**
 *    走过去现场补扫（走已有 scan/in 补扫路径），补完账就回正/变浅 → 结束，不找班长。
 * 2. `supervisor`：无实物可补，或补完仍负 → 派班长 W01 找到**当事人**（上次在该站出库的人）
 *    面对面对账 3~4 模拟秒，然后 `spot_check(delta=+1)` 平负账 1 件。
 *
 * 与旧的「丢件复核 / 当面对账(-1)」状态机完全分开：DISHONESTY 只进这一条新链路。
 */
class DeficitCase(
    val stationId: String,
    val itemType: String,
    /** 告警带的亏空绝对值（-in_buf）；没有该字段时按 1 计 */
    val deficitQty: Int,
    val createdAt: Double,
) {
    /** rescan / supervisor / talk / done */
    var phase = "rescan"
    /** 补扫派给谁（null = 还没找到合格在岗人） */
    var rescanWorkerId: String? = null
    /** 当事人：上次在该站出库的实操人（找不到时退回站长操作工 / W01） */
    var reporterId: String? = null
    /** 本单已经补扫成功的件数（每件后端 in_buf += 1，亏空相应变浅） */
    var rescanned = 0
    /** 本单补扫失败次数（同一件反复补不上就把线索移出队列，别无限重试） */
    var failedRescans = 0
    /** 接单时的本地账面（只留档，不参与判定） */
    var localInAtAccept = 0
    /** 派补扫 / 转班长 的时刻（-1 = 还没开始） */
    var rescanAssignedAt = -1.0
    var supervisorSince = -1.0
    /** 班长追上当事人的时刻 / 面对面结束时刻 */
    var caughtAt = -1.0
    var talkUntil = 0.0
    /** 当事人是否已被班长按住（防重复置位/清理） */
    var reporterHeld = false
}

/**
 * WP-4：一台扫码枪的报修单（W05 设备工程师上门）。
 *
 * 生命周期：queued（排队）→ enroute（走过去）→ repairing（拆枪 5~8s）→
 *           done（/health 通，修好）｜ probe_wait（/health 不通，摊手离开，等后端恢复）。
 * 同站同原因只开一单（scannerRepairPending 去重）。
 */
class RepairTask(
    val stationId: String,
    /** device（设备故障，可修）/ network（看板服务器真挂了） */
    val kind: String,
    /** shout（外向，闻声出发）/ private（社恐，小声来叫） */
    val mode: String,
    val reporterId: String,
    val requestedAt: Double,
) {
    var phase = "queued"
    var until = 0.0
    var probeAt = 0.0
}

/**
 * WP-4：社恐报修——自己走到 W05 旁边小声说，说完回工位等（不广播、不围观）。
 * [walk] = false 时只悄悄发一条私聊事件（下游入库被拦，手里还抱着货，不离开原地）。
 */
class ShyAsk(
    val workerId: String,
    val stationId: String,
    val kind: String,
    val walk: Boolean,
    val createdAt: Double,
) {
    var phase = "go"        // go / talk（说完）/ done
    var until = 0.0
}

/** WP-4：吃瓜围观记录（走到故障工站旁看 10~15 秒）。 */
class CrowdWatch(
    val workerId: String,
    val stationId: String,
    val until: Double,
)
