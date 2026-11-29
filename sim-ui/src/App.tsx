import { useEffect, useMemo, useState } from 'react'
import Board from './components/Board'
import StatsBar from './components/StatsBar'
import FocusCard from './components/FocusCard'
import Feed from './components/Feed'
import type { ControlFeedback } from './components/ControlBar'
import { useSim } from './useSim'

const CONTROL_HINT = '控制：暂停 / 1×4×10× / 跳到 08:00·12:00·13:30·17:00（POST /control）'

export default function App() {
  const { buffer, frame, source, error } = useSim()
  const [selectedId, setSelectedId] = useState<string | null>(null)
  const [picked, setPicked] = useState(false)
  const [ctl, setCtl] = useState<ControlFeedback | null>(null)

  const snap = frame?.snap ?? null

  // 首帧到达后默认选班组长，让右侧焦点卡有东西看
  useEffect(() => {
    if (picked || !snap) return
    const lead = snap.workers.find((w) => w.role === 'lead') ?? snap.workers[0]
    if (lead) {
      setSelectedId(lead.id)
      setPicked(true)
    }
  }, [snap, picked])

  const worker = useMemo(
    () => snap?.workers.find((w) => w.id === selectedId) ?? null,
    [snap, selectedId],
  )

  const feed = useMemo(() => (snap?.feed ?? []).slice(0, 30), [snap])

  const statusErr = !!error || (ctl !== null && !ctl.ok)
  const statusText = error ? error : (ctl?.text ?? CONTROL_HINT)

  return (
    <div className="app">
      <StatsBar snap={snap} source={source} onControl={setCtl} />
      <div className="main">
        <Board buffer={buffer} frame={frame} selectedId={selectedId} onSelect={setSelectedId} />
        <aside className="side">
          <div className="side-head">
            <b>焦点</b>
            <span>{source === 'mock' ? 'mock 数据' : '实时数据'}</span>
          </div>
          <FocusCard worker={worker} snap={snap} />
          <Feed items={feed} total={snap?.feed.length ?? 0} />
          <div className={`status-line${statusErr ? ' err' : ctl?.ok ? ' ok' : ''}`}>{statusText}</div>
        </aside>
      </div>
    </div>
  )
}
