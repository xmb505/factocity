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
            else -> if (a.startsWith("--port=")) port = a.substringAfter('=').toIntOrNull() ?: port
        }
        i++
    }
    return Opts(port, speed, headless, until, configDir, seed, noJsonl, listOnly, hz)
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

    println("kappa-sim · ${cfg.name} · grid ${cfg.gridW}x${cfg.gridH} · ${cfg.people.size} people · ${cfg.stations.size} stations")
    println("config=${cfgDir.absolutePath}")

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

    world.emitBootEvents()

    // ---- headless 自检：把一整班跑完，不碰网络
    if (o.headless) {
        val target = o.until?.let { parseClock(it) } ?: cfg.shift.end
        val stepSec = 0.5   // headless 用 0.5s 步长，和实时 20Hz 行为一致
        var elapsed = 0.0
        val startTod = world.tod()
        val total = ((target - startTod) + 86400) % 86400
        val t0 = System.currentTimeMillis()
        while (elapsed < total.toDouble()) {
            world.step(stepSec)
            elapsed += stepSec
            if (System.getenv("KAPPA_DEBUG") != null && world.tick % 200L == 0L) {
                println("-- tick=${world.tick} t=${clockStr(world.tod())} produced=${world.produced} wip=${world.wipTotal()}")
                for (st in world.stations) println("   ${st.id} ${st.state} in=${st.inTotal}${st.inBuf} out=${st.outTotal}${st.outBuf} cyc=${st.cycling} p=${J.n2(st.progress)} op=${st.operator}")
                for (w in world.workers) {
                    println("   ${w.cfg.id} pos=(${J.n2(w.x)},${J.n2(w.y)}) intent=${w.intent} exec=${w.exec} " +
                        "goal=${w.goalCell} path=${w.path.size} st=${w.stationId} abs=${w.absent} ov=${w.overrideIntent}")
                }
            }
        }
        val ms = System.currentTimeMillis() - t0
        println("headless done: sim ${clockStr(world.tod())} ticks=${world.tick} wall=${ms}ms " +
            "produced=${world.produced} wip=${world.wipTotal()} rss=${rssKb()}kB")
        for (s in world.stations) println("  ${s.id} ${s.cfg.name} state=${s.state} in=${s.inTotal} out=${s.outTotal}")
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
                    null -> {}
                    else -> {}
                }
                resp.append(world.paused).append(",\"speed\":").append(world.speed)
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
