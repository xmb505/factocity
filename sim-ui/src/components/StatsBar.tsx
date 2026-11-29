import { boardOffline } from '../simFlags'
import type { Snapshot } from '../types'
import type { Source } from '../useSim'
import ControlBar, { type ControlFeedback } from './ControlBar'

interface Props {
  snap: Snapshot | null
  source: Source
  onControl: (fb: ControlFeedback) => void
}

export default function StatsBar({ snap, source, onControl }: Props) {
  const st = snap?.stats
  const date = typeof snap?.sim_date === 'string' && snap.sim_date.trim() ? snap.sim_date : null
  // sim_date 自带 HH:MM:SS，主行只留纪年日期（时刻已在副行），避免顶栏挤成省略号
  const datePart = date ? date.replace(/\s*\d{1,2}:\d{2}(:\d{2})?\s*$/, '').trim() : null
  const clockMain = datePart || date || snap?.sim_time || '--:--:--'
  const clockTitle = date
    ? `${date}${snap?.sim_time ? ` · ${snap.sim_time}` : ''}${tickText(snap)}`
    : undefined
  const badge =
    source === 'live'
      ? { cls: 'badge live', txt: '● LIVE 8787' }
      : source === 'mock'
        ? { cls: 'badge mock', txt: '● MOCK 回退' }
        : { cls: 'badge conn', txt: '○ 连接中…' }

  return (
    <header className="topbar">
      <div className="brand">
        <b>河童一厂 · 白布</b>
        <span>幻想乡河童智造株式会社</span>
      </div>

      <div className={`clock${date ? ' dated' : ''}`} title={clockTitle}>
        <b>{clockMain}</b>
        <span>
          {date ? `${snap?.sim_time ?? '--:--:--'}${tickText(snap)}` : `模拟时钟${tickText(snap)}`}
        </span>
      </div>

      <div className="metrics">
        <Metric label="产量" value={st?.produced} />
        <Metric label="在岗" value={st?.onsite} />
        <Metric label="摸鱼人次" value={st?.slacking} warn />
        <Metric label="被抓" value={st?.caught} hot />
        <Metric label="WIP" value={st?.wip} />
      </div>

      <ControlBar snap={snap} onStatus={onControl} />

      {boardOffline(snap) ? (
        <span className="badge offline" title="模拟器 WAITING_LABEL / OFFLINE_ 本地发号：拿不到 SN，离线等恢复">
          <i className="offline-dot" />
          离线发号
        </span>
      ) : null}

      <span className={badge.cls}>{badge.txt}</span>
    </header>
  )
}

function tickText(snap: Snapshot | null) {
  return snap ? ` · 第 ${snap.tick} tick` : ''
}

function Metric({
  label,
  value,
  warn,
  hot,
}: {
  label: string
  value?: number
  warn?: boolean
  hot?: boolean
}) {
  return (
    <div className={`metric${warn ? ' warn' : ''}${hot ? ' hot' : ''}`}>
      <span>{label}</span>
      <b>{value ?? '–'}</b>
    </div>
  )
}
