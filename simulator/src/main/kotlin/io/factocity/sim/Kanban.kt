package io.factocity.sim

import com.fasterxml.jackson.databind.JsonNode
import org.slf4j.LoggerFactory
import com.fasterxml.jackson.databind.ObjectMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Duration
import java.util.Locale

// ---------------------------------------------------------------------------
// WP-2 · 物理工件与看板联机层
//
// 契约：docs/AI/联动契约_v1.md（v1 冻结）
//   - 300ms 超时，失败不重试（非幂等写端点禁止自动重试），失败返回 null
//   - **不发本地号**：不给 --kanban-url 或缺席看板一律视为离线，scan/out 拿不到正式码就
//     返回 null（调用方进 WAITING_LABEL、全厂堵在出货口），绝不产生 OFFLINE_ 序列号
//   - 每次成功响应里的 alerts[] 转成 sim 事件（由 World 落 kanban_alert + 中文播报）
// ---------------------------------------------------------------------------

/** 一件看得见摸得着的实物（带真实 serial_no）。serialNo=null 表示已完工但还没扫码打标。 */
class PhysicalPart(
    var serialNo: String?,
    val itemType: String,
    var stationId: String,
    var defect: Boolean = false,
    var repairCount: Int = 0,
    val isPhantom: Boolean = false,
    /** 次品成因：supplier=来料隐蔽损坏 / skill=工艺裂缝（契约 §11.1 fault_type 的现场口径） */
    var defectCause: String? = null,
) {
    val scanned: Boolean get() = serialNo != null
    /** 已被转料任务预订，避免同一件被两个下游同时占用 */
    var reserved: Boolean = false
    /** 诞生时刻（模拟秒）：产出 / 补货 / 空气件落地的时刻，FIFO 领料按它升序取 */
    var createdAt: Double = 0.0
    /** 出库扫码时刻（模拟秒），用于超时件优先配送；旧件缺 createdAt 时回落用它 */
    var issuedAt: Double = 0.0
    /** FIFO 排序键：入缓存/产出时刻（复用 simSec 唯一时钟，不另造一套） */
    val fifoAt: Double get() = if (createdAt > 0.0) createdAt else issuedAt
    /** 丢件复活次数（契约 §9.3：达 3 次班长限时亲自入库） */
    var reviveCount: Int = 0
    /**
     * 这件实物是否已经入过库（scan/in 成功、或漏扫后本地已计账）。
     * 搬运重试 / 跨天残留任务重放时靠它挡住第二次入账（契约 §8 的 scan/in 只认一次）。
     */
    var scannedIn: Boolean = false
    override fun toString(): String = "${serialNo ?: "(未打标)"}@$stationId"
}

/**
 * 契约 §2 / §18 v1.3：alerts[] 9 键。
 * `itemType` / `workerId` 为结构化归因（物料码 / 当事人），无可靠归因时是 null ——
 * 消费方只认这两个字段，禁止再从中文 [msg] 里抠物料名/人名。
 */
data class KanbanAlert(
    val level: String?,
    val code: String?,
    val serialNo: String?,
    val stationId: String?,
    val msg: String?,
    val itemType: String? = null,
    val workerId: String? = null,
    /** 契约 v1.7：仅 DISHONESTY 携带，当前亏空绝对值（= -min_in_seen）；其余告警为 null */
    val deficitQty: Int? = null,
    /** 契约 v1.7：仅 DISHONESTY 携带，本轮首次转负的 sim_unix；其余告警为 null */
    val firstNegativeSimUnix: Long? = null,
)

/** scan/in 回执：`refund` 非空表示「已确认丢失的件又被下游扫中」，金额为负 = 把扣的工资补发回去。 */
class ScanInReceipt(
    val refundWorkerId: String? = null,
    /** 负数 = 补发（契约 v1.4 的 deduction_refund） */
    val refundAmount: Double = 0.0,
) {
    val refunded: Boolean get() = refundAmount != 0.0
}

/** confirm_lost 回执：谁被扣、扣了多少（供班长播报「先扣某某工资」）。 */
class ConfirmLostReceipt(
    val serialNo: String,
    val workerId: String,
    val workerName: String,
    val amount: Double,
)

/**
 * 看板后端客户端（JDK 21 内置 java.net.http，无额外依赖）。
 *
 * [baseUrl] 为 null/空白 → 离线模式：任何写请求都失败（返回 null/false），
 * 由 World 按「看板离线 = 全厂堵在出货口」处置；绝不本地发号。
 */
private val log = LoggerFactory.getLogger("Kanban")

class KanbanClient(
    baseUrl: String?,
    private val onAlert: (KanbanAlert) -> Unit = {},
) {
    val offline: Boolean = baseUrl.isNullOrBlank()
    @Volatile
    private var rollbackFlag: Boolean = false
    private val base: String? = baseUrl?.trim()?.takeIf { it.isNotEmpty() }?.trimEnd('/')

    private val http: HttpClient? = if (offline) null else HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(TIMEOUT_MS))
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    // ------------------------------------------------------------------ 端点

    /** 最近一次 clock 是否被后端以「时钟回拨」拒绝（400 INVALID_PARAM field=sim_unix）。
     *  这类失败不是断网，调用方必须区分，否则会把全厂扫码枪误标成 network 离线并陷入
     *  「探活成功→清离线→clock 仍失败→再标离线」的死循环。 */
    @Volatile
    var clockRollbackRejected: Boolean = false
        private set

    /** POST /api/v1/clock（幂等，可重复发；失败只记 false，不降级 WAITING_LABEL） */
    fun clock(simUnix: Long, simDate: String, simTime: String, speed: Int, lineActive: Boolean): Boolean {
        if (offline) return false
        val body = "{\"sim_unix\":$simUnix,\"sim_date\":\"${J.esc(simDate)}\"," +
            "\"sim_time\":\"${J.esc(simTime)}\",\"speed\":$speed,\"line_active\":$lineActive}"
        return post("/api/v1/clock", body) != null
    }

    /**
     * POST /api/v1/scan/out（非幂等！失败返回 null，调用方进 WAITING_LABEL，绝不自动重试）
     *
     * C10：请求体只有 4 个字段 `station_id / worker_id / item_type / sim_unix`。
     * 空气件、次品、次品成因这类「物理真相」只留在本地（World 的 PhysicalPart + JSONL），
     * 由看板从终端可见信号里自己发现，模拟器不再上帝视角上报。
     */
    fun scanOut(stationId: String, workerId: String, itemType: String, simSec: Long): String? {
        if (offline) return null                       // 离线：不发本地号，拿不到正式码即堵线
        val body = "{\"station_id\":\"${J.esc(stationId)}\",\"worker_id\":\"${J.esc(workerId)}\"," +
            "\"item_type\":\"${J.esc(itemType)}\",\"sim_unix\":$simSec}"
        val node = post("/api/v1/scan/out", body) ?: return null
        return node["serial_no"]?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() }
    }

    /** POST /api/v1/scan/in（非幂等！失败返回 null，调用方进 WAITING_LABEL）。
     *  成功回执里带 `refund`：该件之前被 confirm_lost 扣过款、这次又被扫中，金额为负表示补发。 */
    fun scanIn(stationId: String, workerId: String, serialNo: String, simSec: Long): ScanInReceipt? {
        if (offline) return null
        val body = "{\"station_id\":\"${J.esc(stationId)}\",\"worker_id\":\"${J.esc(workerId)}\"," +
            "\"serial_no\":\"${J.esc(serialNo)}\",\"sim_unix\":$simSec}"
        val node = post("/api/v1/scan/in", body) ?: return null
        val refund = node["refund"]?.takeIf { it.isObject }
        if (refund == null) return ScanInReceipt()
        return ScanInReceipt(
            refundWorkerId = refund["worker_id"]?.takeIf { !it.isNull }?.asText(),
            refundAmount = refund["amount"]?.asDouble() ?: 0.0,
        )
    }

    /** 最近一次 confirm_lost 的成功回执（扣款人/金额）；失败或离线时为 null。 */
    @Volatile
    var lastConfirmLost: ConfirmLostReceipt? = null
        private set

    /**
     * POST /api/v1/supervisor/confirm_lost（非幂等！失败返回 false，绝不重试）。
     * 只有 `state=lost` 的件能确认；成功后扣款人/金额放进 [lastConfirmLost] 供班长播报。
     */
    fun confirmLost(serialNo: String, operatorId: String, simSec: Long, report: String? = null): Boolean {
        lastConfirmLost = null
        if (offline) return false
        val body = "{\"serial_no\":\"${J.esc(serialNo)}\",\"operator_id\":\"${J.esc(operatorId)}\"," +
            "\"sim_unix\":$simSec" +
            (if (report != null) ",\"report\":\"${J.esc(report)}\"" else "") + "}"
        val node = post("/api/v1/supervisor/confirm_lost", body) ?: return false
        if (node["state"]?.asText() != "confirmed_lost") return false
        lastConfirmLost = ConfirmLostReceipt(
            serialNo = serialNo,
            workerId = node["deducted_worker_id"]?.takeIf { !it.isNull }?.asText().orEmpty(),
            workerName = node["deducted_worker_name"]?.takeIf { !it.isNull }?.asText().orEmpty(),
            amount = node["amount"]?.asDouble() ?: 0.0,
        )
        return true
    }

    /**
     * POST /api/v1/supervisor/revive（非幂等！失败返回 false，调用方等下一轮再判）。
     * mode: lost=复活丢件；qa=次品送 ST10 返修（此时 from_station 必填）。
     */
    fun revive(
        serialNo: String,
        mode: String,
        operatorId: String,
        simSec: Long,
        fromStation: String? = null,
    ): Boolean {
        if (offline) return true
        val body = "{\"serial_no\":\"${J.esc(serialNo)}\",\"mode\":\"${J.esc(mode)}\"," +
            "\"operator_id\":\"${J.esc(operatorId)}\",\"sim_unix\":$simSec" +
            (if (fromStation != null) ",\"from_station\":\"${J.esc(fromStation)}\"" else "") + "}"
        return post("/api/v1/supervisor/revive", body) != null
    }

    /** POST /api/v1/supervisor/spot_check（契约 §10；v1.7 起 delta 为任意非零整数） */
    fun spotCheck(
        stationId: String,
        itemType: String,
        report: String,
        accountableWorkerId: String,
        operatorId: String,
        simSec: Long,
        /** -1 消死库存 / +1 平负账（负库存闭环用 +1） */
        delta: Int = -1,
    ): Boolean {
        if (offline) return true
        val body = "{\"station_id\":\"${J.esc(stationId)}\",\"item_type\":\"${J.esc(itemType)}\"," +
            "\"delta\":$delta,\"accountable_worker_id\":\"${J.esc(accountableWorkerId)}\"," +
            "\"operator_id\":\"${J.esc(operatorId)}\",\"report\":\"${J.esc(report)}\"," +
            "\"sim_unix\":$simSec}"
        return post("/api/v1/supervisor/spot_check", body) != null
    }

    /** POST /api/v1/qa/resolve（契约 §11，ST10 结案） */
    fun qaResolve(serialNo: String, result: String, faultType: String?, simSec: Long): Boolean {
        if (offline) return true
        val body = "{\"serial_no\":\"${J.esc(serialNo)}\",\"result\":\"${J.esc(result)}\"," +
            (if (faultType != null) "\"fault_type\":\"${J.esc(faultType)}\"," else "") +
            "\"sim_unix\":$simSec}"
        return post("/api/v1/qa/resolve", body) != null
    }

    /** GET /api/v1/kanban/state（前端用；模拟器留口子做联调自检） */
    fun state(): JsonNode? = if (offline) null else get("/api/v1/kanban/state")

    /**
     * GET /api/v1/kanban/state，但**不**把响应里的 alerts[] 转成 sim 事件。
     * 班长复核 LOST 要周期性看活跃告警，同一批告警每 5 秒重发一次播报会刷屏，所以走静默口子。
     */
    fun stateQuiet(): JsonNode? = if (offline) null else call("GET", "/api/v1/kanban/state", null, false)

    /** GET /api/v1/health：离线/不可达一律 false（W05 修枪后靠它判断「修好没有」） */
    fun health(): Boolean {
        if (offline) return false
        val node = get("/api/v1/health") ?: return false
        return node["ok"]?.asBoolean() == true
    }

    // ------------------------------------------------------------------ HTTP

    private fun get(path: String): JsonNode? = call("GET", path, null)

    private fun post(path: String, json: String): JsonNode? = call("POST", path, json)

    private fun call(method: String, path: String, body: String?, emitAlertsOnSuccess: Boolean = true): JsonNode? {
        val h = http ?: return null
        val b = try {
            HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofMillis(TIMEOUT_MS))
                .header("Content-Type", "application/json; charset=utf-8")
                .header("Accept", "application/json")
        } catch (_: Exception) {
            return null
        }
        val req = try {
            if (body == null) b.method(method, HttpRequest.BodyPublishers.noBody())
            else b.method(method, HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8))
        } catch (_: Exception) {
            return null
        }
        return try {
            val resp = h.send(req.build(), HttpResponse.BodyHandlers.ofString(Charsets.UTF_8))
            val raw = resp.body()
            val node = if (raw.isNullOrBlank()) null else MAPPER.readTree(raw)
            val ok = resp.statusCode() in 200..299 && node?.get("ok")?.asBoolean() != false
            if (!ok) {
                // 「时钟回拨」是配置/会话问题，不是断网：单独打标，供 World 区分处理
                if (resp.statusCode() == 400 &&
                    node?.get("error")?.get("code")?.asText() == "INVALID_PARAM" &&
                    node?.get("error")?.get("field")?.asText() == "sim_unix"
                ) rollbackFlag = true
                null                       // 400/404/409/503/500 一律当失败：不重试，交给 WAITING_LABEL
            } else {
                if (emitAlertsOnSuccess) emitAlerts(node)
                node
            }
        } catch (_: Exception) {
            null                           // 超时、连不上、解析失败 —— 全部降级，不抛给仿真线程
        }
    }

    private fun emitAlerts(node: JsonNode?) {
        val arr = node?.get("alerts") ?: return
        if (!arr.isArray) return
        for (a in arr) {
            onAlert(
                KanbanAlert(
                    level = a["level"]?.takeIf { !it.isNull }?.asText(),
                    code = a["code"]?.takeIf { !it.isNull }?.asText(),
                    serialNo = a["serial_no"]?.takeIf { !it.isNull }?.asText(),
                    stationId = a["station_id"]?.takeIf { !it.isNull }?.asText(),
                    msg = a["msg"]?.takeIf { !it.isNull }?.asText(),
                    // v1.3 结构化归因（缺失 / null 都按 null 处理，绝不做字符串兜底）
                    itemType = a["item_type"]?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() },
                    workerId = a["worker_id"]?.takeIf { !it.isNull }?.asText()?.takeIf { it.isNotBlank() },
                    // v1.7 负库存去重字段（只有 DISHONESTY 带；缺失/ null 一律 null）
                    deficitQty = a["deficit_qty"]?.takeIf { !it.isNull }?.asInt()?.takeIf { it > 0 },
                    firstNegativeSimUnix = a["first_negative_sim_unix"]?.takeIf { !it.isNull }?.asLong(),
                )
            )
        }
    }

    companion object {
        // 1000× 联机时每秒数十次同步 POST + 后端 SQLite 写锁，300ms 会把正常抖动误判成
        // 「看板连不上」→ WAITING_LABEL 假离线。放宽到 2500ms；真断网仍由 clock 连续失败判定。
        const val TIMEOUT_MS = 2500L
        private val MAPPER = ObjectMapper()

        /** 契约 §3：ITEMTYPE = item_type 全大写；非法字符替成下划线 */
        fun prefix(itemType: String): String =
            itemType.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9_]"), "_").ifEmpty { "ITEM" }
    }
}
