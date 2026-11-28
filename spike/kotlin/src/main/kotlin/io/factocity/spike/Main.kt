package io.factocity.spike

import io.ktor.http.ContentType
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.queryString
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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

// ---------------------------------------------------------------------------
// 消息类型：worker 之间、worker 与时钟之间只走 Channel，无共享可变仿真状态
// ---------------------------------------------------------------------------

data class Tick(val seq: Long, val simMs: Long, val dtMs: Long)

data class WorkerReport(
    val id: Int,
    val name: String,
    val role: String,
    val status: String,
    val progress: Double,
    val done: Int,
    val msgs: Long,
)

data class Snapshot(
    val tick: Long,
    val simMs: Long,
    val paused: Boolean,
    val speed: Double,
    val rssKb: Long,
    val buildMs: Long,
    val workers: List<WorkerReport>,
)

fun Snapshot.toJson(): String = buildString {
    append("{\"tick\":").append(tick)
    append(",\"simMs\":").append(simMs)
    append(",\"simSec\":").append(simMs / 1000.0)
    append(",\"paused\":").append(paused)
    append(",\"speed\":").append(speed)
    append(",\"rssKb\":").append(rssKb)
    append(",\"buildMs\":").append(buildMs)
    append(",\"workers\":[")
    workers.forEachIndexed { i, w ->
        if (i > 0) append(',')
        append("{\"id\":").append(w.id)
        append(",\"name\":\"").append(w.name).append('"')
        append(",\"role\":\"").append(w.role).append('"')
        append(",\"status\":\"").append(w.status).append('"')
        append(",\"progress\":").append((w.progress * 1000).toLong() / 1000.0)
        append(",\"done\":").append(w.done)
        append(",\"msgs\":").append(w.msgs)
        append('}')
    }
    append("]}")
}

// ---------------------------------------------------------------------------
// worker actor：每条消息驱动一次状态推进，答复写进 reports 通道
// ---------------------------------------------------------------------------

class Worker(
    val id: Int,
    val name: String,
    val role: String,
    private val reports: SendChannel<WorkerReport>,
) {
    val inbox = Channel<Tick>(Channel.BUFFERED) // 64
    private var progress = 0.0
    private var done = 0
    private var msgs = 0L
    // 每人节奏不同：把 dt 折算成"完成一个工件的进度"
    private val secPerUnit = 1.2 + (id % 7) * 0.35

    suspend fun run() {
        for (t in inbox) {
            msgs++
            if (t.dtMs > 0) {
                progress += (t.dtMs / 1000.0) / secPerUnit
                while (progress >= 1.0) {
                    progress -= 1.0
                    done++
                }
            }
            val status = when {
                t.dtMs == 0L -> "paused"
                progress > 0.85 -> "wrapping"
                else -> "working"
            }
            reports.send(WorkerReport(id, name, role, status, progress, done, msgs))
        }
    }
}

// ---------------------------------------------------------------------------
// 世界：10Hz ticker + 汇总器
// ---------------------------------------------------------------------------

class World {
    companion object {
        const val TICK_MS = 100L
        const val TICK_NANOS = TICK_MS * 1_000_000L
    }

    val paused = AtomicBoolean(false)
    val speed = AtomicReference(1.0)

    private val reports = Channel<WorkerReport>(Channel.BUFFERED)
    val snapshots = MutableSharedFlow<Snapshot>(replay = 1, extraBufferCapacity = 32, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    val latest = MutableStateFlow<Snapshot?>(null)

    private val roster = listOf(
        "Nitori" to "engineering",
        "Marisa" to "assembly",
        "Alice" to "assembly",
        "Sanae" to "quality",
        "Youmu" to "quality",
        "Reimu" to "management",
        "Sakuya" to "logistics",
        "Patchouli" to "engineering",
        "Cirno" to "idle",
        "Meiling" to "logistics",
        "Remilia" to "management",
        "Flandre" to "chaos",
        "Suwako" to "quality",
        "Kanako" to "engineering",
    )

    val workers = roster.mapIndexed { i, (n, r) -> Worker(i, n, r, reports) }

    fun start(scope: CoroutineScope) {
        workers.forEach { w -> scope.launch(Dispatchers.Default) { w.run() } }
        scope.launch(Dispatchers.Default) { tickerLoop() }
    }

    private suspend fun tickerLoop() {
        var next = System.nanoTime()
        var seq = 0L
        var simMs = 0L
        val t0 = System.currentTimeMillis()
        while (kotlinx.coroutines.currentCoroutineContext().isActive) {
            next += TICK_NANOS
            val sleepNanos = next - System.nanoTime()
            val sleepMs = sleepNanos / 1_000_000
            if (sleepMs > 0) delay(sleepMs)

            val dt = if (paused.get()) 0L else (TICK_MS * speed.get()).toLong()
            simMs += dt
            seq++

            // 清掉上一拍可能残留的迟到答复
            while (reports.tryReceive().isSuccess) { /* drain */ }

            workers.forEach { it.inbox.send(Tick(seq, simMs, dt)) }

            val collected = ArrayList<WorkerReport>(workers.size)
            withTimeoutOrNull(500) {
                while (collected.size < workers.size) collected.add(reports.receive())
            }

            val snap = Snapshot(
                tick = seq,
                simMs = simMs,
                paused = paused.get(),
                speed = speed.get(),
                rssKb = rssKb(),
                buildMs = System.currentTimeMillis() - t0,
                workers = collected.sortedBy { it.id },
            )
            latest.value = snap
            snapshots.emit(snap)
        }
    }
}

fun rssKb(): Long = try {
    java.io.File("/proc/self/status").readLines()
        .firstOrNull { it.startsWith("VmRSS:") }
        ?.trim()?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull() ?: -1L
} catch (e: Exception) {
    -1L
}

// ---------------------------------------------------------------------------
// HTTP 层
// ---------------------------------------------------------------------------

fun main(args: Array<String>) {
    val port = args.getOrNull(0)?.toIntOrNull() ?: 18080
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val world = World()
    world.start(scope)

    embeddedServer(Netty, port = port, host = "0.0.0.0") {
        install(SSE)
        routing {
            get("/health") {
                call.respondText("ok", ContentType.Text.Plain)
            }

            get("/state") {
                val snap = world.latest.value
                if (snap == null) call.respondText("{\"error\":\"warming up\"}", ContentType.Application.Json)
                else call.respondText(snap.toJson(), ContentType.Application.Json)
            }

            sse("/events") {
                world.snapshots.collect { snap ->
                    send(ServerSentEvent(data = snap.toJson(), event = "snapshot"))
                }
            }

            post("/control") {
                val body = try { call.receiveText() } catch (e: Exception) { "" }
                val blob = (body + " " + (call.request.queryString())).lowercase()
                when {
                    blob.contains("\"pause\"") || blob.contains("action=pause") -> world.paused.set(true)
                    blob.contains("\"resume\"") || blob.contains("action=resume") -> world.paused.set(false)
                    blob.contains("\"toggle\"") || blob.contains("action=toggle") -> world.paused.set(!world.paused.get())
                }
                Regex("\"speed\"\\s*:\\s*([0-9.]+)").find(body)?.let { m ->
                    world.speed.set(m.groupValues[1].toDouble().coerceIn(0.25, 8.0))
                }
                Regex("speed=([0-9.]+)").find(blob)?.let { m ->
                    world.speed.set(m.groupValues[1].toDouble().coerceIn(0.25, 8.0))
                }
                call.respondText(
                    "{\"ok\":true,\"paused\":${world.paused.get()},\"speed\":${world.speed.get()}}",
                    ContentType.Application.Json,
                )
            }
        }
    }.start(wait = true)
}
