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

    // ---- 规则 6：借卡代扫 ---------------------------------------------------
    /** 无证人代班时 60% 借旁人工牌（后端 HSE 借卡），40% 硬刷自己的卡（后端 HSE 无证） */
    const val BORROW_CARD_PROB = 0.6
    /**
     * 「无证硬刷」的量：没资质的人在自己工位顺手打标，每班最多这么几批（每批 4~6 件 → HSE 20 上下）。
     * 不设上限的话 ST03/ST08 整天都是无证工在扫，HSE 会把 LOST/DISHONESTY 全盖掉（WP-2 的坑）。
     */
    const val UNLICENSED_BATCH_MAX = 4
    const val UNLICENSED_BATCH_PROB = 0.3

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

    // ---- ST10 返修（规则 7 的收尾）----------------------------------------
    /** 妹红每 60 模拟秒结一件（cfg.cycle_ticks=60 对齐） */
    const val QA_RESOLVE_SEC = 60.0
    /** 修得好 55%，修不好 45% */
    const val QA_REPAIR_PROB = 0.55
    /** 报废定责：60% 归 labor（扣款+申诉），40% skill（隐蔽缺陷不扣钱） */
    const val QA_LABOR_PROB = 0.6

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
    val workerId: String,
    val parts: MutableList<PhysicalPart>,
    val startedAt: Double,
) {
    var idx = 0
    var nextAt = 0.0
    var retryAfter = 0.0
    var lastProgressAt = 0.0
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

/** 一趟搬运里忘扫的那一件：实物已经到了下游，账面还挂在在途（班长可补扫）。 */
class SkippedPart(
    val serial: String,
    val stationId: String,
    val itemType: String,
    /** 源站：补扫失败时 revive(mode=lost) 要回填 from_station */
    val from: String,
    val at: Double,
)
