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

      <div className="clock">
        <b>{snap?.sim_time ?? '--:--:--'}</b>
        <span>模拟时钟{tickText(snap)}</span>
      </div>

      <div className="metrics">
        <Metric label="产量" value={st?.produced} />
        <Metric label="在岗" value={st?.onsite} />
        <Metric label="摸鱼人次" value={st?.slacking} warn />
        <Metric label="被抓" value={st?.caught} hot />
        <Metric label="WIP" value={st?.wip} />
      </div>

      <ControlBar snap={snap} onStatus={onControl} />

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
