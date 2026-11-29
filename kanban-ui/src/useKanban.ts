/**
 * 看板连接：实时推送主通道 + 快照兜底。
 * 断开后 3 秒退避重连；后端不可用时保持降级画面（不白屏、不无限 loading）。
 */
import { useCallback, useEffect, useRef, useState } from 'react'
import { fetchHealth, fetchState, fetchWorkers, streamUrl } from './api'
import type { HealthFrame, StateFrame, WorkerRoster } from './types'

export type ConnState = 'connecting' | 'open' | 'retrying' | 'offline'

const RETRY_MS = 3000

export interface KanbanConn {
  frame: StateFrame | null
  health: HealthFrame | null
  /** 花名册（id → 姓名/岗位/头像）；state.workers_meta 是兜底来源。 */
  workers: WorkerRoster
  conn: ConnState
  booted: boolean
  lastFrameAt: number | null
  error: string | null
  reload: () => void
}

export function useKanban(): KanbanConn {
  const [frame, setFrame] = useState<StateFrame | null>(null)
  const [health, setHealth] = useState<HealthFrame | null>(null)
  const [workers, setWorkers] = useState<WorkerRoster>({})
  const [conn, setConn] = useState<ConnState>('connecting')
  const [booted, setBooted] = useState(false)
  const [lastFrameAt, setLastFrameAt] = useState<number | null>(null)
  const [error, setError] = useState<string | null>(null)

  const aliveRef = useRef(true)
  const esRef = useRef<EventSource | null>(null)
  const timerRef = useRef<number | undefined>(undefined)
  const [reloadTick, setReloadTick] = useState(0)

  const reload = useCallback(() => setReloadTick((n) => n + 1), [])

  useEffect(() => {
    aliveRef.current = true
    setConn('connecting')

    const clearTimer = () => {
      if (timerRef.current !== undefined) {
        window.clearTimeout(timerRef.current)
        timerRef.current = undefined
      }
    }

    const loadSnapshot = async () => {
      const r = await fetchState()
      if (!aliveRef.current) return
      if (r.ok) {
        setFrame(r.data)
        setLastFrameAt(Date.now())
        setError(null)
      } else {
        setError(`${r.error.code}${r.error.field ? ' · ' + r.error.field : ''}：${r.error.message}`)
      }
    }

    const loadHealth = async () => {
      const r = await fetchHealth()
      if (aliveRef.current && r.ok) setHealth(r.data)
    }

    // 花名册单拉一次即可（纯人事档案，不随帧变化）；失败时退回 state.workers_meta。
    const loadWorkers = async () => {
      const r = await fetchWorkers()
      if (aliveRef.current && r.ok && r.data.workers) setWorkers(r.data.workers)
    }

    const closeStream = () => {
      if (esRef.current) {
        esRef.current.onerror = null
        esRef.current.close()
        esRef.current = null
      }
    }

    const scheduleRetry = () => {
      clearTimer()
      if (!aliveRef.current) return
      setConn('retrying')
      timerRef.current = window.setTimeout(async () => {
        if (!aliveRef.current) return
        // 每次重连前拉一次快照，保证降级期间数据也不至于完全停住
        await Promise.all([loadSnapshot(), loadHealth(), loadWorkers()])
        if (aliveRef.current) connect()
      }, RETRY_MS)
    }

    const connect = () => {
      if (!aliveRef.current) return
      closeStream()
      let es: EventSource
      try {
        es = new EventSource(streamUrl())
      } catch {
        scheduleRetry()
        return
      }
      esRef.current = es
      es.addEventListener('open', () => {
        if (aliveRef.current) setConn('open')
      })
      es.addEventListener('hello', () => {
        if (aliveRef.current) setConn('open')
      })
      es.addEventListener('state', (ev) => {
        if (!aliveRef.current) return
        try {
          const data = JSON.parse((ev as MessageEvent).data) as StateFrame
          if (data && data.stations) {
            setFrame(data)
            setLastFrameAt(Date.now())
            setError(null)
            setConn('open')
          }
        } catch {
          /* 单帧解析失败不影响后续帧 */
        }
      })
      es.onerror = () => {
        if (!aliveRef.current) return
        closeStream()
        scheduleRetry()
      }
    }

    const boot = async () => {
      await Promise.all([loadSnapshot(), loadHealth(), loadWorkers()])
      if (!aliveRef.current) return
      setBooted(true)
      connect()
    }

    void boot()

    return () => {
      aliveRef.current = false
      clearTimer()
      closeStream()
    }
  }, [reloadTick])

  return { frame, health, workers, conn, booted, lastFrameAt, error, reload }
}
