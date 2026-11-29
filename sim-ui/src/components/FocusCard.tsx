import { workerLabel } from '../draw'
import type { Snapshot, Worker } from '../types'

const ROLE_CN: Record<string, string> = {
  lead: '班组长',
  safety: '安全员',
  worker: '作业员',
  mentor: '带教师傅',
  intern: '实习生',
  mediator: '和事佬',
}

function intentClass(intent?: string) {
  switch (intent) {
    case 'work':
      return 'work'
    case 'slack':
      return 'slack'
    case 'smoke':
    case 'toilet':
      return 'away'
    case 'meeting':
    case 'lunch':
      return 'meeting'
    default:
      return 'off'
  }
}

interface Props {
  worker: Worker | null
  snap: Snapshot | null
}

export default function FocusCard({ worker, snap }: Props) {
  const station = worker?.station
    ? snap?.stations.find((s) => s.id === worker.station)
    : undefined

  return (
    <section className="focus">
      <div className="portrait">
        {worker?.avatar ? (
          <img src={`/raw/${worker.avatar}`} alt={worker.name} />
        ) : (
          <div className="empty">点画布上的小人<br />看立绘与状态</div>
        )}
      </div>

      <div className="focus-info">
        {worker ? (
          <>
            <div className="name">
              {worker.name}
              <small>{worker.id}</small>
            </div>
            <div className="job">
              {worker.job ?? ROLE_CN[worker.role] ?? '作业员'} · {ROLE_CN[worker.role] ?? worker.role}
            </div>
            <dl className="kv">
              <dt>状态</dt>
              <dd>
                <span className={`pill ${intentClass(worker.intent)}`}>
                  {workerLabel(worker.intent)}
                </span>
                {worker.exec === 'walking' ? (
                  <span style={{ marginLeft: 6, fontSize: 11, color: '#94a3b8' }}>走动中</span>
                ) : worker.exec === 'busy' ? (
                  <span style={{ marginLeft: 6, fontSize: 11, color: '#94a3b8' }}>作业中</span>
                ) : worker.exec === 'inspecting' ? (
                  <span style={{ marginLeft: 6, fontSize: 11, color: '#d97706' }}>点检中</span>
                ) : (
                  <span style={{ marginLeft: 6, fontSize: 11, color: '#94a3b8' }}>待命</span>
                )}
              </dd>
              <dt>所在站</dt>
              <dd>{station ? `${station.id} ${station.name}` : '不在工站（走动/离岗）'}</dd>
              <dt>坐标</dt>
              <dd style={{ fontFamily: 'var(--mono)', fontSize: 11 }}>
                ({worker.pos[0].toFixed(1)}, {worker.pos[1].toFixed(1)})
              </dd>
            </dl>
            <div className="bubble-quote">
              {worker.bubble ? `「${worker.bubble}」` : '（没说话）'}
            </div>
          </>
        ) : (
          <>
            <div className="name">未选中</div>
            <div className="job">在左侧画布点一个小人</div>
            <div className="bubble-quote" style={{ marginTop: 8 }}>
              画布上：头像圆片 + 状态色环 + 头顶气泡；班组长/安全员带半透明视野扇形。
            </div>
          </>
        )}
      </div>
    </section>
  )
}
