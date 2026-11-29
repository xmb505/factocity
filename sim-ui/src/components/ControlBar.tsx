import { useRef, useState } from 'react'
import type { Snapshot } from '../types'

/** 顶栏仿真控制：暂停/继续、倍速、整点跳转，全部走 POST /control */
export interface ControlFeedback {
  ok: boolean
  text: string
}

interface Props {
  snap: Snapshot | null
  onStatus: (fb: ControlFeedback) => void
}

const SPEEDS = [1, 4, 10, 100, 1000]
const SEEKS = ['08:00', '12:00', '13:30', '17:00']

export default function ControlBar({ snap, onStatus }: Props) {
  const [busy, setBusy] = useState<string | null>(null)
  const [flash, setFlash] = useState<string | null>(null)
  const [custom, setCustom] = useState('09:00')
  const [local, setLocal] = useState<{ paused: boolean; speed: number } | null>(null)
  const flashTimer = useRef<number | null>(null)

  // 暂停后后端不再推帧（/state、SSE 都停在最后一帧），所以本地记住控制结果，
  // 否则按钮会一直显示「暂停」而实际已停。
  const paused = local ? local.paused : !!snap?.paused
  const speed = local ? local.speed : (snap?.speed ?? 1)

  async function send(action: string, value: string | number | undefined, label: string) {
    const key = `${action}:${value ?? ''}`
    setBusy(key)
    try {
      const res = await fetch('/control', {
        method: 'POST',
        headers: { 'Content-Type': 'application/json' },
        body: JSON.stringify(value === undefined ? { action } : { action, value }),
      })
      const raw = await res.text()
      let data: { ok?: boolean; state?: { paused?: boolean; speed?: number; sim_time?: string }; error?: string; reason?: string } | null =
        null
      try {
        data = JSON.parse(raw)
      } catch {
        /* 非 JSON 响应下面统一报错 */
      }
      if (!res.ok) throw new Error(`HTTP ${res.status}${data?.error ? ' · ' + data.error : ''}`)
      if (!data) throw new Error(`响应不是 JSON：${raw.slice(0, 60) || '（空）'}`)
      if (data.ok === false) throw new Error(String(data.error ?? data.reason ?? '后端拒绝'))
      const st = data.state ?? {}
      if (typeof st.paused === 'boolean' || typeof st.speed === 'number') {
        setLocal({
          paused: typeof st.paused === 'boolean' ? st.paused : paused,
          speed: typeof st.speed === 'number' ? st.speed : speed,
        })
      }
      const time = st.sim_time ?? snap?.sim_time ?? '--:--'
      const stateTxt = `${time}${st.paused ? ' · 已暂停' : typeof st.speed === 'number' ? ` · ${st.speed}×` : ''}`
      onStatus({ ok: true, text: `✓ ${label} · 后端 ${stateTxt}` })
      if (action === 'seek') {
        setFlash(String(value))
        if (flashTimer.current) window.clearTimeout(flashTimer.current)
        flashTimer.current = window.setTimeout(() => setFlash(null), 1400)
      }
    } catch (e) {
      const msg = e instanceof Error ? e.message : String(e)
      onStatus({ ok: false, text: `✗ ${label}失败：${msg}` })
    } finally {
      setBusy(null)
    }
  }

  const disabled = busy !== null

  return (
    <div className="controls" role="group" aria-label="仿真控制">
      <button
        className={`ctl pause${paused ? ' on' : ''}`}
        disabled={disabled}
        title={paused ? '继续仿真' : '暂停仿真'}
        onClick={() => send(paused ? 'resume' : 'pause', undefined, paused ? '继续' : '暂停')}
      >
        {busy === 'pause:' || busy === 'resume:' ? '…' : paused ? '继续' : '暂停'}
      </button>

      <span className="ctl-sep" />

      {SPEEDS.map((v) => (
        <button
          key={v}
          className={`ctl speed${!paused && speed === v ? ' on' : ''}`}
          disabled={disabled}
          title={`${v} 倍速`}
          onClick={() => send('speed', v, `${v}×`)}
        >
          {v}×
        </button>
      ))}

      <span className="ctl-sep" />

      {SEEKS.map((t) => (
        <button
          key={t}
          className={`ctl seek${flash === t ? ' on' : ''}`}
          disabled={disabled}
          title={`跳到 ${t}`}
          onClick={() => send('seek', t, `跳到 ${t}`)}
        >
          跳到 {t}
        </button>
      ))}

      <span className="ctl-sep" />

      <input
        className="ctl-time"
        type="time"
        value={custom}
        disabled={disabled}
        title="自定义时间（HH:MM）"
        onChange={(e) => setCustom(e.target.value)}
      />
      <button
        className={`ctl seek${flash === custom ? ' on' : ''}`}
        disabled={disabled || !/^\d{2}:\d{2}$/.test(custom)}
        title={`跳到自定义时间 ${custom}`}
        onClick={() => send('seek', custom, `跳到 ${custom}`)}
      >
        跳转
      </button>
    </div>
  )
}
