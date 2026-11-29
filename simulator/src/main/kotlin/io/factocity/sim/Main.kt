package io.factocity.sim

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import io.ktor.http.ContentType
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.sse.SSE
import io.ktor.server.sse.sse
import io.ktor.sse.ServerSentEvent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedWriter
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

// ---------------------------------------------------------------------------
// 入口：默认跑 10Hz 真实速度 HTTP 服务；--headless 快速跑完一整班做自检
// ---------------------------------------------------------------------------

private class Opts(
    val port: Int,
    val speed: Int,
    val headless: Boolean,
    val until: String?,
    val configDir: String?,
    val seed: Long,
    val noJsonl: Boolean,
    val listOnly: Boolean,
    val hz: Int,
    val kanbanUrl: String?,
    val inspectUrl: String?,
)

private fun parseArgs(args: Array<String>): Opts {
    var port = System.getenv("KAPPA_PORT")?.toIntOrNull() ?: 8787
    var speed = 1
    var headless = false
    var until: String? = null
    var configDir: String? = null
    var seed = 20261127L
    var noJsonl = false
    var listOnly = false
    var hz = System.getenv("KAPPA_HZ")?.toIntOrNull() ?: 20
    // WP-2：不给 --kanban-url 即离线模式（本地发号，不碰网络）
    var kanbanUrl: String? = System.getenv("KAPPA_KANBAN_URL")
    // WP-6：可选把 daily_inspect 异步 POST 到外部点位（与看板完全解耦）
    var inspectUrl: String? = System.getenv("KAPPA_INSPECT_URL")?.takeIf { it.isNotBlank() }
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "--port" -> { port = args.getOrNull(++i)?.toIntOrNull() ?: port }
            "--speed" -> { speed = args.getOrNull(++i)?.toIntOrNull() ?: speed }
            "--headless" -> headless = true
            "--until" -> { until = args.getOrNull(++i) }
            "--config" -> { configDir = args.getOrNull(++i) }
            "--seed" -> { seed = args.getOrNull(++i)?.toLongOrNull() ?: seed }
            "--no-jsonl" -> noJsonl = true
            "--list" -> listOnly = true
            "--hz" -> { hz = args.getOrNull(++i)?.toIntOrNull() ?: hz }
            "--kanban-url" -> { kanbanUrl = args.getOrNull(++i) ?: kanbanUrl }
            "--inspect-url" -> { inspectUrl = args.getOrNull(++i) ?: inspectUrl }
            else -> when {
                a.startsWith("--port=") -> port = a.substringAfter('=').toIntOrNull() ?: port
                a.startsWith("--kanban-url=") -> kanbanUrl = a.substringAfter('=')
                a.startsWith("--inspect-url=") -> inspectUrl = a.substringAfter('=')
            }
        }
        i++
    }
    return Opts(port, speed, headless, until, configDir, seed, noJsonl, listOnly, hz, kanbanUrl, inspectUrl)
}

private class JsonlSink(val file: File, private val flushEvery: Int = 4) {
    private val w = BufferedWriter(file.bufferedWriter(), 1 shl 16)
    private var n = 0
    @Synchronized
    fun write(line: String) {
        try {
            w.write(line)
            w.newLine()
            n++
            if (n % flushEvery == 0) w.flush()
        } catch (_: Exception) {
            // 落盘失败绝不能拖垮仿真线程
        }
    }

    @Synchronized
    fun close() {
        try { w.flush(); w.close() } catch (_: Exception) {}
    }
}

/**
 * daily_inspect 异步外发：单守护线程 + 有界队列（满即丢）。
 * 不重试、不阻塞主循环、失败静默丢弃，与物流看板完全解耦。
 */
private class InspectPoster(url: String) {
    private val uri = java.net.URI(url)
    private val queue = java.util.concurrent.ArrayBlockingQueue<String>(64)
    private val client = java.net.http.HttpClient.newBuilder()
        .connectTimeout(java.time.Duration.ofSeconds(2))
        .build()

    private val worker = Thread({
        while (true) {
            val body = try {
                queue.poll(1, java.util.concurrent.TimeUnit.SECONDS) ?: continue
            } catch (_: InterruptedException) {
                break
            }
            try {
                val req = java.net.http.HttpRequest.newBuilder(uri)
                    .timeout(java.time.Duration.ofMillis(1500))
                    .header("Content-Type", "application/json")
                    .POST(java.net.http.HttpRequest.BodyPublishers.ofString(body, Charsets.UTF_8))
                    .build()
                client.send(req, java.net.http.HttpResponse.BodyHandlers.discarding())
            } catch (_: Exception) {
                // 静默丢弃：不重试、不影响主循环
            }
        }
    }, "inspect-post").apply {
        isDaemon = true
        start()
    }

    /** 非阻塞投递；队列满直接丢，绝不拖慢仿真 */
    fun offer(body: String) {
        queue.offer(body)
    }
}

private fun rssKb(): Long = try {
    File("/proc/self/status").readLines().firstOrNull { it.startsWith("VmRSS:") }
        ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: -1L
} catch (_: Exception) { -1L }

fun main(args: Array<String>) {
    val tStart = System.currentTimeMillis()
    val o = parseArgs(args)
    val cfgDir = findConfigDir(o.configDir)
    val cfg = loadConfig(cfgDir)
    val world = World(cfg, o.seed)

    // ---- WP-2 看板联机层：给了 --kanban-url 才联网，不给就是纯离线发号
    val kanban = KanbanClient(o.kanbanUrl) { alert -> world.onKanbanAlert(alert) }
    world.kanban = kanban

    println("kappa-sim · ${cfg.name} · grid ${cfg.gridW}x${cfg.gridH} · ${cfg.people.size} people · ${cfg.stations.size} stations")
    println("config=${cfgDir.absolutePath}")
    println("kanban=" + (if (kanban.offline) "offline（看板离线：全厂堵出货口，不发本地号）" else o.kanbanUrl))

    if (o.listOnly) {
        for (w in world.workers) println("worker ${w.cfg.id} ${w.cfg.name} ${w.cfg.role} station=${w.stationId} absent=${w.absent}")
        for (s in world.stations) println("station ${s.id} ${s.cfg.name} auto=${s.cfg.auto} in=${s.inTotal} out=${s.outTotal}")
        return
    }

    // ---- JSONL 落盘
    if (!o.noJsonl) {
        val runs = File("runs").apply { mkdirs() }
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val f = File(runs, "$stamp.jsonl")
        val sink = JsonlSink(f)
        world.onLine = { line -> sink.write(line) }
        Runtime.getRuntime().addShutdownHook(Thread { sink.close() })
        println("jsonl=runs/$stamp.jsonl")
    }

    // ---- WP-6 daily_inspect 外发（可选；不给 --inspect-url 就只落 JSONL）
    if (o.inspectUrl != null) {
        val poster = InspectPoster(o.inspectUrl!!)
        world.onInspectLine = { line -> poster.offer(line) }
        println("inspect_url=${o.inspectUrl}（异步投递，失败静默丢弃）")
    } else {
        println("inspect_url=off（daily_inspect 只落 JSONL）")
    }

    // 热启动预置只做一次（此时 onLine 已挂好）：联机以看板账本为准，重启不重复灌期初 WIP
    world.seedHotStartOnce()

    // ---- headless 自检：把一整班跑完，不碰网络
    if (o.headless) {
        // --until：`HH:MM`（第 0 天该时刻，若早于开机时刻则顺延到次日）或 `D:HH:MM`（第 D 天，跨天用）
        val targetUnix = resolveUntil(o.until, world.simUnix, cfg.shift.end)
        val stepSec = 0.5   // headless 用 0.5s 步长，和实时 20Hz 行为一致
        val t0 = System.currentTimeMillis()
        var remaining = (targetUnix - world.simUnix).toDouble()
        while (remaining > 1e-9) {
            val sub = if (remaining > stepSec) stepSec else remaining
            world.step(sub)
            remaining = (targetUnix - world.simUnix).toDouble()
            if (System.getenv("KAPPA_DEBUG") != null && world.tick % 200L == 0L) {
                println("-- tick=${world.tick} t=${clockStr(world.tod())} sim_unix=${world.simUnix} produced=${world.produced} wip=${world.wipTotal()}")
                for (st in world.stations) println("   ${st.id} ${st.state} in=${st.inTotal}${st.inBuf} out=${st.outTotal}${st.outBuf} cyc=${st.cycling} p=${J.n2(st.progress)} op=${st.operator}")
                for (w in world.workers) {
                    println("   ${w.cfg.id} pos=(${J.n2(w.x)},${J.n2(w.y)}) intent=${w.intent} exec=${w.exec} " +
                        "goal=${w.goalCell} path=${w.path.size} st=${w.stationId} abs=${w.absent} ov=${w.overrideIntent}")
                }
            }
        }
        val ms = System.currentTimeMillis() - t0
        println("headless done: sim ${clockStr(world.tod())} sim_unix=${world.simUnix} " +
            "sim_date=${world.simDateStr()} ticks=${world.tick} wall=${ms}ms " +
            "produced=${world.produced} wip=${world.wipTotal()} inspect=${world.dailyInspectCount} rss=${rssKb()}kB")
        println("kanban: mode=${if (kanban.offline) "offline" else "online"} label_waits=${world.labelWaits}")
        println(
            "scanner: faults=${world.scannerFaultCount} repaired=${world.scannerRepairCount} " +
                "network_failed=${world.scannerNetworkFailCount} recovered=${world.scannerRecoverCount} " +
                "refused_not_at_station=${world.refusedScanCount} blocked_scan_in=${world.blockedScanInCount} " +
                "plant_network_down=${world.plantOutage}",
        )
        for (s in world.stations) println("  ${s.id} ${s.cfg.name} state=${world.stationDisplayState(s)} in=${s.inTotal} out=${s.outTotal}")
        return
    }

    // ---- 10Hz 实时 ticker
    val frames = MutableStateFlow<String?>(null)
    world.applySpeed(o.speed)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    scope.launch(Dispatchers.Default) {
        val tickMs = (1000L / o.hz.coerceIn(1, 60)).coerceAtLeast(16L)
        var base = System.nanoTime()
        var i = 0L
        while (isActive) {
            i++
            val target = base + i * tickMs * 1_000_000L
            val sleepMs = (target - System.nanoTime()) / 1_000_000L
            if (sleepMs > 0) delay(sleepMs)
            if (!world.paused) {
                var remain = world.speed * tickMs / 1000.0
                while (remain > 1e-9) {
                    val sub = if (remain > 0.5) 0.5 else remain
                    world.step(sub)
                    remain -= sub
                }
            }
            frames.value = world.currentFrame()
            // 落后超过 1s（GC/宿主机卡顿）就重新对时，不追帧
            if (System.nanoTime() - target > 1_000_000_000L) {
                base = System.nanoTime()
                i = 0
            }
        }
    }
    // 先出第一帧，保证 /state 不空
    waitFirstFrame(world, frames, tStart)

    val mapper = jacksonObjectMapper()
    embeddedServer(Netty, port = o.port, host = "0.0.0.0") {
        install(SSE)
        routing {
            get("/health") {
                call.respondText(
                    "{\"ok\":true,\"server\":\"kappa-sim\",\"tick\":${world.tick},\"paused\":${world.paused}," +
                        "\"speed\":${world.speed},\"rss_kb\":${rssKb()}}",
                    ContentType.Application.Json,
                )
            }

            get("/state") {
                call.respondText(world.currentFrame(), ContentType.Application.Json)
            }

            sse("/events") {
                send(
                    ServerSentEvent(
                        event = "hello",
                        data = "{\"server\":\"kappa-sim\",\"contract\":0,\"tick\":${world.tick}}",
                    )
                )
                frames.filterNotNull().collect { frame ->
                    send(ServerSentEvent(event = "tick", data = frame))
                }
            }

            post("/control") {
                val body = try { call.receiveText() } catch (_: Exception) { "" }
                var action: String? = null
                var value: JsonNode? = null
                if (body.isNotBlank()) {
                    try {
                        val node = mapper.readTree(body)
                        action = node["action"]?.asText()
                        value = node["value"]
                    } catch (_: Exception) {
                        // 退化为 query 参数
                    }
                }
                val q = call.request.queryParameters
                if (action == null) action = q["action"]
                if (value == null && q["value"] != null) {
                    value = mapper.readTree("\"" + q["value"] + "\"")
                }
                val resp = StringBuilder("{\"ok\":true,\"state\":{\"paused\":")
                when (action) {
                    "pause" -> world.paused = true
                    "resume" -> world.paused = false
                    "speed" -> {
                        val v = value?.asInt() ?: value?.asText()?.toIntOrNull() ?: world.speed
                        world.applySpeed(v)
                    }
                    "seek" -> {
                        val v = value?.asText()
                        if (v != null) world.seek(v)
                    }
                    // WP-4 验收：构造远程扫码（必须被拒）/ 构造扫码枪故障（外向、社恐样本）
                    "scan_probe" -> {
                        call.respondText(world.debugRemoteScanProbe(), ContentType.Application.Json)
                        return@post
                    }
                    "sim_fault" -> {
                        val v = value?.asText() ?: ""
                        val parts = v.split(':')
                        call.respondText(
                            world.debugForceScannerFault(parts[0], parts.getOrNull(1)),
                            ContentType.Application.Json,
                        )
                        return@post
                    }
                    // C9 验收构造：把一件已确认丢失的件在下游「奇迹找回」扫入，验证 refund 冲正播报
                    "lost_refund_probe" -> {
                        call.respondText(
                            world.debugLostRefundProbe(value?.asText()),
                            ContentType.Application.Json,
                        )
                        return@post
                    }
                    // C9 验收构造：直接走「确认丢失」分支，稳定复现扣款回执/事件
                    "lost_confirm_probe" -> {
                        call.respondText(
                            world.debugLostConfirmProbe(value?.asText()),
                            ContentType.Application.Json,
                        )
                        return@post
                    }
                    null -> {}
                    else -> {}
                }
                resp.append(world.paused).append(",\"speed\":").append(world.speed)
                resp.append(",\"sim_unix\":").append(world.simUnix)
                resp.append(",\"sim_date\":\"").append(J.esc(world.simDateStr())).append("\"")
                resp.append(",\"sim_time\":\"").append(clockStr(world.tod())).append("\"}}")
                call.respondText(resp.toString(), ContentType.Application.Json)
            }
        }
    }.start(wait = true)
}

/** 等 ticker 出第一帧；同时报「进程启动 → 可服务」的墙钟时间 */
private fun waitFirstFrame(world: World, frames: MutableStateFlow<String?>, tStart: Long) {
    val t0 = System.currentTimeMillis()
    while (frames.value == null && System.currentTimeMillis() - t0 < 3000) Thread.sleep(10)
    frames.value = world.currentFrame()
    println("ready in ${System.currentTimeMillis() - tStart}ms since JVM start")
}

/** 把 --until 解析成绝对 simUnix：`HH:MM` 第 0 天；`D:HH:MM` 第 D 天（0 起）。 */
private fun resolveUntil(spec: String?, startUnix: Long, shiftEnd: Int): Long {
    if (spec == null) return Unix.dayIndex(startUnix) * Unix.DAY_SECONDS + shiftEnd
    val parts = spec.trim().split(':')
    if (parts.size >= 3) {
        val d = parts[0].toLongOrNull() ?: 0L
        return d * Unix.DAY_SECONDS + parseClock(parts.drop(1).joinToString(":"))
    }
    val day0 = Unix.dayIndex(startUnix) * Unix.DAY_SECONDS
    val t = day0 + parseClock(spec)
    // 当天该时刻已过（早于开机 07:55）→ 顺延到次日，保留旧 headless 的「跑满一天」语义
    return if (t <= startUnix) t + Unix.DAY_SECONDS else t
}
