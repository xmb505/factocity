import { ALERT_CODE_MAP, EVENT_LABEL, stationName } from '../flow'
import { STATE_LABEL } from '../types'
import type { ApiErrorBody, HistoryRow, ItemDetail, WorkerRoster } from '../types'
import { codeLabel, fmtClock, fmtMoney, itemLabel } from '../util'
import WorkerChip from './WorkerChip'

type MoneyEvent = 'lost_confirmed' | 'deduction_refund'

/** 工资流水：后端可能把原因放在 event 或 reason 字段，两个都认。 */
function moneyEventOf(h: HistoryRow): MoneyEvent | null {
  for (const v of [h.event, h.reason]) {
    if (v === 'lost_confirmed' || v === 'deduction_refund') return v
  }
  return null
}

interface Props {
  serial: string
  onSerial: (s: string) => void
  onQuery: () => void
  detail: ItemDetail | null
  error: ApiErrorBody | null
  loading: boolean
  hint: string | null
  /** 花名册：原始产出人 / 经手链都换成大头照 + 姓名 */
  workers: WorkerRoster
}

export default function TracePanel({
  serial,
  onSerial,
  onQuery,
  detail,
  error,
  loading,
  hint,
  workers,
}: Props) {
  return (
    <section className="card trace">
      <div className="card-head">
        <h2>拆机溯源</h2>
        <span className="card-sub" title="接口：GET /items/{serial_no}；原始产出人与经手链只读、不可篡改">
          只读 · 原始产出人与经手链不可篡改
        </span>
      </div>

      <div className="form-row">
        <input
          className="input mono"
          placeholder="输入序列号查旧码，如 ROUTER_BARE_00001521"
          value={serial}
          onChange={(e) => onSerial(e.target.value)}
          onKeyDown={(e) => {
            if (e.key === 'Enter') onQuery()
          }}
        />
        <button className="btn" onClick={onQuery} disabled={loading || !serial.trim()}>
          {loading ? '查询中…' : '查询'}
        </button>
      </div>
      {hint && <div className="msg info">{hint}</div>}
      {error && (
        <div className="msg err">
          <b>{error.code}</b>
          {error.field ? (
            <span className="field">
              字段 <code>{error.field}</code>
            </span>
          ) : null}
          <div>{error.message}</div>
        </div>
      )}

      {detail && (
        <div className="trace-body">
          <div className="trace-title mono">{detail.serial_no}</div>
          <div className="trace-grid">
            <div>
              <span className="k" title="工件最初产出的工站">
                原始产出工站
              </span>
              <span className="v strong" title={detail.origin_station_id ?? undefined}>
                {detail.origin_station_id ? stationName(detail.origin_station_id) : '—'}
              </span>
            </div>
            <div>
              <span className="k" title="工件最初产出的操作人（不可篡改）">
                原始产出人
              </span>
              <span className="v">
                {detail.producer_worker_id ? (
                  <WorkerChip
                    key={detail.producer_worker_id}
                    id={detail.producer_worker_id}
                    meta={workers}
                    size={18}
                  />
                ) : (
                  '—'
                )}
              </span>
            </div>
            <div>
              <span className="k" title="工件当前所在工站">
                当前工站
              </span>
              <span className="v" title={detail.current_station_id ?? undefined}>
                {detail.current_station_id ? stationName(detail.current_station_id) : '—'}
              </span>
            </div>
            <div>
              <span className="k" title="工件是否仍在场（封存后只读留底）">
                工件状态
              </span>
              <span className="v">
                {detail.enable ? '在场/活跃' : '已归档（只读留底）'}
              </span>
            </div>
            <div>
              <span className="k" title="物料品类与当前件状态">
                品类 / 件状态
              </span>
              <span className="v" title={`物料代码 ${detail.item_type} · 状态 ${detail.state ?? '—'}`}>
                {itemLabel(detail.item_type)} · {STATE_LABEL[detail.state ?? ''] ?? detail.state ?? '—'}
              </span>
            </div>
            <div>
              <span className="k" title="历史修复次数 / 丢件复活次数">
                修复次数 / 复活次数
              </span>
              <span className="v mono">
                {detail.repair_count} / {detail.revive_count ?? 0}
              </span>
            </div>
            <div>
              <span className="k" title="是否为空气件 / 次品">
                空气件 / 次品
              </span>
              <span className="v">
                {detail.phantom ? <span className="tag red">空气件</span> : <span className="dim">否</span>}
                {detail.defect ? <span className="tag red">次品</span> : null}
              </span>
            </div>
            <div>
              <span className="k" title="报废或次品的缺陷原因">
                缺陷原因
              </span>
              <span className="v">{detail.defect_cause ?? '—'}</span>
            </div>
          </div>

          <h3 title="该件经手过的全部人员，按时间沉淀">经手链署名</h3>
          <div className="chips">
            {detail.tainted_by.length === 0 ? (
              <span className="dim">无</span>
            ) : (
              detail.tainted_by.map((w) => <WorkerChip key={w} id={w} meta={workers} size={18} />)
            )}
          </div>

          <h3 title="该件的提交记录时间线；扣款红、补发绿，责任人按花名册显示头像与姓名">
            提交记录时间线
          </h3>
          {detail.history.length === 0 ? (
            <div className="empty small">没有可展示的提交记录。</div>
          ) : (
            <ol className="timeline">
              {detail.history.map((h, i) => {
                // 确认丢失扣款（红 −¥）与找回补发（绿 +¥）：责任人一律过 WorkerChip，未知 id 灰字原样。
                const money = moneyEventOf(h)
                if (money) {
                  const refund = money === 'deduction_refund'
                  const amount = typeof h.amount === 'number' ? Math.abs(h.amount) : 0
                  return (
                    <li key={i} className={`money ${refund ? 'plus' : 'minus'}`}>
                      <span className="t">{fmtClock(h.sim_sec ?? h.sim_unix)}</span>
                      <span className={`ev money ${refund ? 'plus' : 'minus'}`}>
                        {refund ? '找回补发' : '确认丢失扣款'} {refund ? '+' : '-'}¥
                        {fmtMoney(amount)}
                      </span>
                      <span className="who">
                        <span className="dim">·</span>{' '}
                        {h.worker_id ? (
                          <WorkerChip key={h.worker_id} id={h.worker_id} meta={workers} size={16} />
                        ) : (
                          <span className="dim">责任人未知</span>
                        )}
                      </span>
                      <span className="st" title={h.station_id ?? '工资流水'}>
                        {h.station_id ? stationName(h.station_id) : '工资流水'}
                      </span>
                    </li>
                  )
                }
                return (
                  <li key={i}>
                    <span className="t">{fmtClock(h.sim_sec ?? h.sim_unix)}</span>
                    <span className="ev">{EVENT_LABEL[h.event] ?? h.event}</span>
                    <span className="st" title={h.station_id ?? undefined}>
                      {h.station_id ? stationName(h.station_id) : '—'}
                    </span>
                    <span className="who">
                      {h.worker_id ? (
                        <WorkerChip key={h.worker_id} id={h.worker_id} meta={workers} size={16} />
                      ) : (
                        <span className="dim">—</span>
                      )}
                    </span>
                  </li>
                )
              })}
            </ol>
          )}

          {detail.alerts.length > 0 && (
            <>
              <h3>该件相关告警</h3>
              <ul className="mini-alerts">
                {detail.alerts.slice(0, 6).map((a, i) => (
                  <li key={i} className={a.level}>
                    <span
                      className="code-tag"
                      style={{ ['--chip' as string]: ALERT_CODE_MAP[a.code]?.color ?? '#94a3b8' }}
                      title={`接口代码 ${a.code}`}
                    >
                      {codeLabel(a.code)}
                    </span>
                    <span className="mini-msg">{a.msg}</span>
                  </li>
                ))}
              </ul>
            </>
          )}
        </div>
      )}
    </section>
  )
}
