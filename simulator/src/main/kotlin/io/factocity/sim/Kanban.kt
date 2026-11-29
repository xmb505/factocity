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
import java.util.concurrent.atomic.AtomicLong

// ---------------------------------------------------------------------------
// WP-2 · 物理工件与看板联机层
//
// 契约：docs/AI/联动契约_v1.md（v1 冻结）
//   - 300ms 超时，失败不重试（非幂等写端点禁止自动重试），失败返回 null
//   - 不给 --kanban-url 即离线模式：本地按 `ITEMTYPE_XXXXXXXX` 发号，与后端同格式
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
    /** 出库扫码时刻（模拟秒），用于超时件优先配送 */
    var issuedAt: Double = 0.0
    /** 丢件复活次数（契约 §9.3：达 3 次班长限时亲自入库） */
    var reviveCount: Int = 0
    /**
     * 这件实物是否已经入过库（scan/in 成功、或漏扫后本地已计账）。
     * 搬运重试 / 跨天残留任务重放时靠它挡住第二次入账（契约 §8 的 scan/in 只认一次）。
     */
    var scannedIn: Boolean = false
    override fun toString(): String = "${serialNo ?: "(未打标)"}@$stationId"
}

/** 契约 §2：alerts[] 固定 5 键 */
data class KanbanAlert(
    val level: String?,
    val code: String?,
    val serialNo: String?,
    val stationId: String?,
    val msg: String?,
)

/**
 * 看板后端客户端（JDK 21 内置 java.net.http，无额外依赖）。
 *
 * [baseUrl] 为 null/空白 → 离线模式：clock/scanIn 直接成功，scanOut 本地发号，不报错。
 */
private const val FAILURE_THRESHOLD = 5      // 连续 5 次写失败 → 熔断
private const val PROBE_INTERVAL_SEC = 30L   // 熔断后每 30 模拟秒探活一次

private val log = LoggerFactory.getLogger("Kanban")

class KanbanClient(
    baseUrl: String?,
    private val onAlert: (KanbanAlert) -> Unit = {},
) {
    val offline: Boolean = baseUrl.isNullOrBlank()
    private val base: String? = baseUrl?.trim()?.takeIf { it.isNotEmpty() }?.trimEnd('/')

    // ---- 熔断（#11）：连续 5 次写失败 → 降级本地发号；每 30 模拟秒探活一次 /health 自动恢复
    private var consecutiveFailures = 0
    @Volatile
    var tripped: Boolean = false
        private set
    private var lastProbeSimSec: Long = Long.MIN_VALUE

    private val http: HttpClient? = if (offline) null else HttpClient.newBuilder()
        .connectTimeout(Duration.ofMillis(TIMEOUT_MS))
        .version(HttpClient.Version.HTTP_1_1)
        .build()

    // ------------------------------------------------------------------ 端点

    /** POST /api/v1/clock（幂等，可重复发；失败只记 false，不降级 WAITING_LABEL） */
    fun clock(simUnix: Long, simDate: String, simTime: String, speed: Int, lineActive: Boolean): Boolean {
        if (offline) return true
        val body = "{\"sim_unix\":$simUnix,\"sim_date\":\"${J.esc(simDate)}\"," +
            "\"sim_time\":\"${J.esc(simTime)}\",\"speed\":$speed,\"line_active\":$lineActive}"
        return post("/api/v1/clock", body) != null
    }

    /** POST /api/v1/scan/out（非幂等！失败返回 null，调用方进 WAITING_LABEL，绝不自动重试） */
    fun scanOut(
        stationId: String,
        workerId: String,
        nfcId: String,
        itemType: String,
        simSec: Long,
        isPhantom: Boolean = false,
        defect: Boolean = false,
        defectCause: String? = null,
    ): String? {
        if (offline) return nextLocalSerial(itemType)
        if (tripped) {
            maybeProbe(simSec)
            if (tripped) return nextOfflineSerial(itemType)
        }
        val body = "{\"station_id\":\"${J.esc(stationId)}\",\"worker_id\":\"${J.esc(workerId)}\"," +
            "\"nfc_id\":\"${J.esc(nfcId)}\",\"item_type\":\"${J.esc(itemType)}\"," +
            "\"sim_unix\":$simSec,\"is_phantom\":$isPhantom,\"defect\":$defect" +
            (if (defectCause != null) ",\"defect_cause\":\"${J.esc(defectCause)}\"" else "") + "}"
        val node = post("/api/v1/scan/out", body)
        if (node == null) {
            bumpFailure(simSec)
            return null
        }
        val sn = node["serial_no"]?.takeIf { !it.isNull }?.asText()
        if (sn.isNullOrBlank()) {
            bumpFailure(simSec)
            return null
        }
        consecutiveFailures = 0
        return sn
    }

    /** POST /api/v1/scan/in（非幂等！失败返回 false，调用方进 WAITING_LABEL） */
    fun scanIn(stationId: String, workerId: String, serialNo: String, simSec: Long): Boolean {
        if (offline) return true
        if (tripped) {
            maybeProbe(simSec)
            if (tripped) return true
        }
        val body = "{\"station_id\":\"${J.esc(stationId)}\",\"worker_id\":\"${J.esc(workerId)}\"," +
            "\"serial_no\":\"${J.esc(serialNo)}\",\"sim_unix\":$simSec}"
        val node = post("/api/v1/scan/in", body)
        if (node == null) {
            bumpFailure(simSec)
            return false
        }
        consecutiveFailures = 0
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

    /** POST /api/v1/supervisor/spot_check（契约 §10，delta 固定 -1） */
    fun spotCheck(
        stationId: String,
        itemType: String,
        report: String,
        accountableWorkerId: String,
        operatorId: String,
        simSec: Long,
    ): Boolean {
        if (offline) return true
        val body = "{\"station_id\":\"${J.esc(stationId)}\",\"item_type\":\"${J.esc(itemType)}\"," +
            "\"delta\":-1,\"accountable_worker_id\":\"${J.esc(accountableWorkerId)}\"," +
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

    /** GET /api/v1/health */
    fun health(): Boolean {
        if (offline) return true
        val node = get("/api/v1/health") ?: return false
        return node["ok"]?.asBoolean() == true
    }

    /** 熔断后的本地发号：加 OFFLINE_ 前缀，一眼能看出没进看板 */
    fun nextOfflineSerial(itemType: String): String =
        "OFFLINE_" + nextLocalSerial(itemType)

    private fun bumpFailure(simSec: Long) {
        consecutiveFailures += 1
        if (consecutiveFailures >= FAILURE_THRESHOLD && !tripped) {
            tripped = true
            lastProbeSimSec = simSec
            log.warn("看板连续 {} 次写失败，熔断降级为本地发号（每 {} 模拟秒探活一次）",
                consecutiveFailures, PROBE_INTERVAL_SEC)
        }
    }

    /** 熔断期间每 30 模拟秒试一次 /health，通了就恢复在线 */
    private fun maybeProbe(simSec: Long) {
        if (simSec - lastProbeSimSec < PROBE_INTERVAL_SEC) return
        lastProbeSimSec = simSec
        if (health()) {
            tripped = false
            consecutiveFailures = 0
            log.info("看板探活成功，恢复在线发号")
        }
    }

    /** 离线发号：ITEMTYPE_8 位大写十六进制，全局自增，与后端 §3 同格式 */
    fun nextLocalSerial(itemType: String): String =
        String.format(Locale.ROOT, "%s_%08X", prefix(itemType), LOCAL_SEQ.incrementAndGet())

    // ------------------------------------------------------------------ HTTP

    private fun get(path: String): JsonNode? = call("GET", path, null)

    private fun post(path: String, json: String): JsonNode? = call("POST", path, json)

    private fun call(method: String, path: String, body: String?): JsonNode? {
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
                null                       // 400/404/409/503/500 一律当失败：不重试，交给 WAITING_LABEL
            } else {
                emitAlerts(node)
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
                )
            )
        }
    }

    companion object {
        const val TIMEOUT_MS = 300L
        private val MAPPER = ObjectMapper()
        private val LOCAL_SEQ = AtomicLong(0)

        /** 契约 §3：ITEMTYPE = item_type 全大写；非法字符替成下划线 */
        fun prefix(itemType: String): String =
            itemType.uppercase(Locale.ROOT).replace(Regex("[^A-Z0-9_]"), "_").ifEmpty { "ITEM" }
    }
}
