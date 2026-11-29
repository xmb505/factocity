import type { HealthFrame, StateFrame } from '../types'
import type { ConnState } from '../useKanban'

interface Props {
  frame: StateFrame | null
  health: HealthFrame | null
  conn: ConnState
  error: string | null
  onReload: () => void
}

const CONN_TEXT: Record<ConnState, string> = {
  connecting: '连接中…',
  open: '实时通道已连接',
  retrying: '断线 · 3 秒退避重连',
  offline: '未连接',
}

export default function TopBar({ frame, health, conn, error, onReload }: Props) {
  const stats = frame?.stats
  const alerts = frame?.alerts ?? []
  // 主显后端下发的纪年串；UNIX 秒只放 hover，不再占一行。
  const simDate = frame?.sim_date ?? null
  const simUnix = typeof frame?.sim_unix === 'number' ? frame.sim_unix : null
  const clockTitle = [
    simDate ? `业务纪年 ${simDate}` : null,
    simUnix !== null ? `后端单调时钟 ${simUnix} UNIX 秒` : null,
  ]
    .filter(Boolean)
    .join('\n')
  const dbText =
    health?.db === 'ok'
      ? '数据库正常'
      : health?.db
        ? `数据库 ${health.db}`
        : '数据库状态未知'

  return (
    <header className="topbar">
      <div className="brand">
        <div className="brand-title">
          FACTOCITY<span>物流对抗看板</span>
        </div>
        <div className="brand-sub">管理方视角 · 只读系统提交记录 · 不渲染人员位置与坐标</div>
      </div>

      <div className="clockbox" title={clockTitle || '后端未下发业务时钟'}>
        <span className="clock-date">{simDate ?? '—'}</span>
      </div>

      <div className="pills">
        <span className={`pill ${frame?.line_active ? 'ok' : 'warn'}`}>
          {frame ? (frame.line_active ? '产线运行' : '产线停线') : '产线未知'}
        </span>
        <span className="pill" title="前后端联动契约版本">
          对接规范 {frame?.contract ?? health?.contract ?? 'v1'}
        </span>
        <span className={`pill ${alerts.length ? 'danger' : ''}`}>告警 {alerts.length}</span>
        <span className="pill">丢件 {stats?.lost_active ?? '—'}</span>
        <span className="pill">发号 {stats?.issued_total ?? '—'}</span>
      </div>

      <div className="connbox">
        <span className={`dot ${conn === 'open' ? 'on' : conn === 'retrying' ? 'mid' : 'off'}`} />
        <span className="conn-text">{CONN_TEXT[conn]}</span>
        {health && (
          <span className="conn-sub">
            {dbText} · 归档工件 {health.items ?? '—'} 件
          </span>
        )}
        <button className="btn ghost small" onClick={onReload} title="重新拉取快照并重连实时通道">
          重连
        </button>
      </div>

      {error && conn !== 'open' && (
        <div className="topbar-note" title={error}>
          {error}
        </div>
      )}
    </header>
  )
}
