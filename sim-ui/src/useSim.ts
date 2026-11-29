import { useEffect, useRef, useState } from 'react'
import type { Frame, Snapshot, Worker } from './types'

export type Source = 'connecting' | 'live' | 'mock'

/** 帧间隔（契约 v0 为 100ms/10Hz；后端现跑 20Hz/50ms，插值按实际帧间隔自适应） */
export const FRAME_MS = 100

export interface SimHandle {
  /** 最近两帧，供画布做帧间隔线性插值 */
  buffer: { prev: Frame | null; cur: Frame | null }
  /** 最近一帧（React 侧展示用，10Hz 重渲染） */
  frame: Frame | null
  source: Source
  error: string | null
}

const WORK_POS: [number, number][] = [
  [8, 5], [14, 5], [16, 5], [22, 5], [35, 5],
  [35, 12], [25, 12], [19, 12], [12, 12], [6, 12],
]
const LOITER: [number, number][] = [
  [17, 19.4], [28.5, 19.4], [24.5, 18.6], [4.5, 19.4], [36, 21.5],
  [20, 8.4], [30, 8.2], [11, 8.4], [15, 15.6], [33, 15.4],
]

const FEED_POOL = [
  'ST03 上游缺料，班组长在催 ST02',
  'W10 又溜去吸烟室，记一次',
  'W11 与 W09 因分工顶了两句，已拉开',
  'ST07 下游缓存满，暂停拉料',
  'W12 在来料仓找 adapter',
  'W05 回 ST04 工位继续装配',
  '安全员：通道堆了两个空箱，已清',
  'ST10 返修台防护罩未扣，叫停',
  'W13 带 W15 走一遍包装流程',
  'ST06 功能测试台空岗 5 分钟',
]

function pad(n: number) {
  return n < 10 ? '0' + n : String(n)
}

function clockFromSec(s: number) {
  const h = Math.floor(s / 3600) % 24
  const m = Math.floor(s / 60) % 60
  return `${pad(h)}:${pad(m)}:${pad(s % 60)}`
}

function dist(a: [number, number], b: [number, number]) {
  return Math.hypot(a[0] - b[0], a[1] - b[1])
}

/**
 * 本地 mock 引擎：后端没起时把 snapshot.json 跑起来，
 * 每 100ms 微动坐标 / 推进时钟 / 偶尔吐事件，保证画面一直是活的。
 */
class MockEngine {
  snap: Snapshot
  targets: Record<string, [number, number]> = {}
  private timer: number | null = null
  private t = 0
  private secs = 8 * 3600 + 12 * 60 + 1
  private onFrame: (s: Snapshot) => void

  constructor(base: Snapshot, onFrame: (s: Snapshot) => void) {
    this.snap = JSON.parse(JSON.stringify(base)) as Snapshot
    this.onFrame = onFrame
    for (const w of this.snap.workers) this.targets[w.id] = this.pickTarget(w)
  }

  private pickTarget(w: Worker): [number, number] {
    const near = w.station ? WORK_POS[Number(w.station.slice(2)) - 1] : null
    // 班组长/安全员不摸鱼：一直在通道里巡检
    if (w.role === 'lead' || w.role === 'safety') {
      w.intent = 'work'
      const lane = LOITER[Math.floor(Math.random() * LOITER.length)]
      return [lane[0] + (Math.random() - 0.5) * 2, lane[1] - 6 + (Math.random() - 0.5) * 3]
    }
    const r = Math.random()
    if (near && r < 0.55) {
      w.intent = 'work'
      return [near[0] + (Math.random() - 0.5) * 1.2, near[1] + (Math.random() - 0.5) * 1.0]
    }
    if (w.role === 'intern' && r < 0.75) {
      w.intent = 'work'
      return [16 + (Math.random() - 0.5) * 10, 12 + (Math.random() - 0.5) * 4]
    }
    const p = LOITER[Math.floor(Math.random() * LOITER.length)]
    w.intent = p[1] > 17 ? (w.tags?.includes('smoker') ? 'smoke' : 'slack') : 'slack'
    return [p[0] + (Math.random() - 0.5) * 1.4, p[1] + (Math.random() - 0.5) * 1.0]
  }

  start() {
    if (this.timer !== null) return
    this.timer = window.setInterval(() => this.step(), FRAME_MS)
  }

  stop() {
    if (this.timer !== null) {
      window.clearInterval(this.timer)
      this.timer = null
    }
  }

  private step() {
    this.t++
    this.secs += 1
    const snap = this.snap
    snap.tick += 1
    snap.sim_time = clockFromSec(this.secs)

    for (const w of snap.workers) {
      const tg = this.targets[w.id]
      const dx = tg[0] - w.pos[0]
      const dy = tg[1] - w.pos[1]
      const d = Math.hypot(dx, dy)
      if (d < 0.12) {
        if (Math.random() < 0.12) this.targets[w.id] = this.pickTarget(w)
        w.exec = 'waiting'
        w.bubble = null
      } else {
        const stepLen = Math.min(0.085, d)
        w.pos = [w.pos[0] + (dx / d) * stepLen, w.pos[1] + (dy / d) * stepLen]
        w.facing = (Math.atan2(dy, dx) * 180) / Math.PI
        w.exec = 'walking'
        if (w.fov) w.fov.dir = w.facing
      }
      // 站位状态：贴到工位附近就当在干活
      if (w.station) {
        const wp = WORK_POS[Number(w.station.slice(2)) - 1]
        const near = dist(w.pos, wp) < 2.2
        if (near) {
          w.exec = w.exec === 'walking' ? 'walking' : 'busy'
          w.intent = 'work'
        }
      }
      if (w.intent === 'slack' && d < 0.6 && w.bubble == null && Math.random() < 0.02) {
        w.bubble = ['就歇会', '别看我', '凭什么我干', '抽五分钟…'][Math.floor(Math.random() * 4)]
      }
    }

    // 时钟/产量微动
    if (this.t % 35 === 0) snap.stats.produced += 1
    if (this.t % 13 === 0) {
      snap.stats.wip = Math.max(0, snap.stats.wip + (Math.random() < 0.5 ? -1 : 1))
      snap.stats.onsite = 15 + (Math.random() < 0.3 ? 1 : 0)
      snap.stats.slacking = snap.workers.filter((w) => w.intent === 'slack' || w.intent === 'smoke').length
    }
    if (this.t % 30 === 0) {
      const s = snap.stations[Math.floor(Math.random() * snap.stations.length)]
      s.progress = Math.min(0.99, (s.progress ?? 0) + 0.06)
      if (s.progress >= 0.98) s.progress = 0
    }
    if (this.t % 40 === 0) {
      snap.feed.unshift({
        t: snap.sim_time,
        text: FEED_POOL[Math.floor(Math.random() * FEED_POOL.length)],
      })
      if (snap.feed.length > 30) snap.feed.length = 30
    }

    this.onFrame(snap)
  }
}

export function useSim(): SimHandle {
  const buffer = useRef<{ prev: Frame | null; cur: Frame | null }>({ prev: null, cur: null })
  const [frame, setFrame] = useState<Frame | null>(null)
  const [source, setSource] = useState<Source>('connecting')
  const [error, setError] = useState<string | null>(null)

  useEffect(() => {
    let alive = true
    let es: EventSource | null = null
    let mock: MockEngine | null = null
    let gotLive = false

    const emit = (snap: Snapshot) => {
      if (!alive) return
      const at = performance.now()
      buffer.current = { prev: buffer.current.cur, cur: { snap, at } }
      setFrame(buffer.current.cur)
    }

    const startMock = async () => {
      if (mock) return
      try {
        const res = await fetch('/mock/snapshot.json', { cache: 'no-cache' })
        if (!res.ok) throw new Error('HTTP ' + res.status)
        const base = (await res.json()) as Snapshot
        if (!alive) return
        mock = new MockEngine(base, emit)
        mock.start()
        setSource('mock')
      } catch (e) {
        setError('mock 加载失败：' + (e instanceof Error ? e.message : String(e)))
      }
    }

    const stopMock = () => {
      mock?.stop()
      mock = null
    }

    try {
      es = new EventSource('/events')
      es.addEventListener('hello', () => {
        gotLive = true
        setSource('live')
      })
      es.addEventListener('tick', (ev) => {
        const msg = ev as MessageEvent
        try {
          const snap = JSON.parse(msg.data) as Snapshot
          if (!snap || !Array.isArray(snap.workers)) return
          gotLive = true
          stopMock()
          setSource('live')
          setError(null)
          emit(snap)
        } catch {
          /* 坏帧直接丢 */
        }
      })
      es.addEventListener('error', () => {
        if (!gotLive) setSource((s) => (s === 'live' ? 'connecting' : s))
      })
    } catch {
      /* EventSource 构造失败也走 mock */
    }

    // 2.5s 内没收到任何一帧 → 认定后端没起，切 mock
    const fallback = window.setTimeout(() => {
      if (!gotLive) {
        es?.close()
        setSource((s) => (s === 'live' ? s : 'mock'))
        void startMock()
      }
    }, 2500)

    return () => {
      alive = false
      window.clearTimeout(fallback)
      es?.close()
      stopMock()
    }
  }, [])

  return { buffer: buffer.current, frame, source, error }
}
