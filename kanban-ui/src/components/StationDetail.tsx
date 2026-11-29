import { useMemo } from 'react'
import WorkerChip from './WorkerChip'
import { ALERT_CODE_MAP, KIND_LABEL } from '../flow'
import { bufTotal, isFinishedStation } from '../severity'
import type { ArchiveRow, KanbanAlert, StationFrame, WorkerRoster } from '../types'
import { codeLabel, fmtSec, itemLabel } from '../util'

interface Props {
  station: StationFrame | null
  alerts: KanbanAlert[]
  archives: ArchiveRow[]
  /** 花名册：署名池里的工号换成大头照 + 姓名 */
  workers: WorkerRoster
  onTrace: (serial: string) => void
  onRevivePrefill: (serial: string) => void
  /** 快捷确认丢失：预填序号并打开操控台的二次确认条 */
  onConfirmLost: (serial: string) => void
}

export default function StationDetail({
  station,
  alerts,
  archives,
  workers,
  onTrace,
  onRevivePrefill,
  onConfirmLost,
}: Props) {
  const finished = station ? isFinishedStation(station) : false

  const diffs = useMemo(() => {
    if (!station) return []
    const out: { kind: 'neg' | 'over' | 'lost'; text: string }[] = []
    for (const [k, v] of Object.entries(station.in_buf)) {
      if (v < 0) out.push({ kind: 'neg', text: `入缓存负库存 ${itemLabel(k)} ${v}（疑似漏扫入库）` })
    }
    for (const [k, v] of Object.entries(station.out_buf)) {
      if (v < 0) out.push({ kind: 'neg', text: `出缓存负值 ${itemLabel(k)} ${v}` })
    }
    // 成品仓的 in_buf 是累计入仓件数，天然超过 in_cap，不能当爆容
    if (!finished && bufTotal(station.in_buf) > station.in_cap) {
      out.push({ kind: 'over', text: `入缓存超容 ${bufTotal(station.in_buf)}/${station.in_cap}` })
    }
    if (bufTotal(station.out_buf) > station.out_cap) {
      out.push({ kind: 'over', text: `出缓存超容 ${bufTotal(station.out_buf)}/${station.out_cap}` })
    }
    for (const l of station.lost.slice(0, 6)) {
      out.push({
        kind: 'lost',
        text: `在途滞留 ${l.serial_no} · ${l.overdue_sec}s · 已复活 ${l.revive_count} 次`,
      })
    }
    return out
  }, [station])

  const stationAlerts = useMemo(
    () => (station ? alerts.filter((a) => a.station_id === station.station_id) : []),
    [alerts, station],
  )

  const archived = useMemo(
    () => (station ? archives.filter((a) => a.station_id === station.station_id).slice(0, 4) : []),
    [archives, station],
  )

  if (!station) {
    return (
      <section className="card">
        <div className="card-head">
          <h2>工站详情</h2>
        </div>
        <p className="empty">点击左侧画布上的工站方块查看该站告警、最近工件与账本差异。</p>
      </section>
    )
  }

  const bufRows = (buf: Record<string, number>, cap: number) =>
    Object.entries(buf).length === 0 ? (
      <div className="empty small">空</div>
    ) : (
      Object.entries(buf).map(([k, v]) => {
        // 与画布同口径：负库存红、爆容琥珀
        const neg = v < 0
        const over = v > cap
        return (
          <div className="buf-row" key={k}>
            <span className="buf-type" title={`物料代码 ${k}`}>
            {itemLabel(k)}
          </span>
            <span className="buf-bar">
              <i
                style={{
                  width: `${cap > 0 ? Math.min(100, Math.max(0, (v / cap) * 100)) : 0}%`,
                  background: neg ? '#ef4444' : over ? '#f59e0b' : '#38bdf8',
                }}
              />
            </span>
            <span className={`buf-val ${neg ? 'bad' : over ? 'warn' : ''}`}>
              {v}/{cap}
            </span>
          </div>
        )
      })
    )

  return (
    <section className="card station-detail">
      <div className="card-head">
        <h2>
          <span className="mono">{station.station_id}</span> {station.name}
        </h2>
        <span className="card-sub">
          {KIND_LABEL[station.kind] ?? station.kind} ·{' '}
          {finished ? `累计入仓 ${bufTotal(station.in_buf)} 件` : `入容 ${station.in_cap}`} · 出容{' '}
          {station.out_cap} · {station.deactivate_on_in ? '扫入即归档上游' : '保留活跃记录'}
        </span>
      </div>

      <div className="two-col">
        <div>
          <h3>入缓存</h3>
          {finished ? (
            <>
              {/* 成品仓口径：不按 in_cap 判爆容，只报累计入仓 */}
              <div className="finished-total">
                累计成品入仓 <b>{bufTotal(station.in_buf)}</b> 件
              </div>
              <div className="type-counts">
                {Object.entries(station.in_buf).map(([k, v]) => (
                  <span key={k} className={`type-count ${v < 0 ? 'bad' : ''}`} title={`物料代码 ${k}`}>
                    {itemLabel(k)} {v}
                  </span>
                ))}
              </div>
            </>
          ) : (
            bufRows(station.in_buf, station.in_cap_per_part ?? station.in_cap)
          )}
        </div>
        <div>
          <h3>出缓存</h3>
          {bufRows(station.out_buf, station.out_cap)}
        </div>
      </div>

      <h3>账本差异</h3>
      {diffs.length === 0 ? (
        <div className="ok-line">账实相符：无负库存、无超容、无在途滞留。</div>
      ) : (
        <ul className="diff-list">
          {diffs.map((d, i) => (
            <li key={i} className={`diff ${d.kind}`}>
              {d.text}
            </li>
          ))}
        </ul>
      )}

      <h3>该站经手人（署名池）</h3>
      {station.taint.length === 0 ? (
        <div className="empty small">该站当前没有署名污染记录。</div>
      ) : (
        <ul className="taint-list">
          {station.taint.map((pool) => (
            <li key={pool.item_type}>
              <span className="taint-item" title={`物料代码 ${pool.item_type}`}>
                {itemLabel(pool.item_type)}
              </span>
              <span className="taint-people">
                {pool.workers.map((wid) => (
                  <WorkerChip key={wid} id={wid} meta={workers} size={18} />
                ))}
              </span>
            </li>
          ))}
        </ul>
      )}

      <h3>该站告警（{stationAlerts.length}）</h3>
      {stationAlerts.length === 0 ? (
        <div className="empty small">该站当前无活跃告警。</div>
      ) : (
        <ul className="mini-alerts">
          {stationAlerts.slice(0, 5).map((a, i) => (
            <li key={i} className={a.level}>
              <span
                className="code-tag"
                style={{ ['--chip' as string]: ALERT_CODE_MAP[a.code]?.color ?? '#94a3b8' }}
                title={`接口代码 ${a.code}`}
              >
                {codeLabel(a.code)}
              </span>
              {a.serial_no ? (
                <button className="link" onClick={() => onTrace(a.serial_no as string)}>
                  {a.serial_no}
                </button>
              ) : (
                <span className="dim">—</span>
              )}
              <span className="mini-msg">{a.msg}</span>
            </li>
          ))}
        </ul>
      )}

      <h3>最近工件</h3>
      {station.lost.length === 0 && archived.length === 0 ? (
        <div className="empty small">该站暂无可追溯工件。</div>
      ) : (
        <ul className="artifact-list">
          {station.lost.slice(0, 5).map((l) => (
            <li key={l.serial_no}>
              <button className="link strong" onClick={() => onTrace(l.serial_no)}>
                {l.serial_no}
              </button>
              <span className="tag red">滞留 {fmtSec(l.overdue_sec)}</span>
              <span className="dim small" title={`物料代码 ${l.item_type}`}>
                {itemLabel(l.item_type)}
              </span>
              <button className="btn tiny" onClick={() => onRevivePrefill(l.serial_no)}>
                填入复活
              </button>
              <button
                className="btn tiny danger"
                onClick={() => onConfirmLost(l.serial_no)}
                title="该件状态为 lost：扣出库人工资；下游扫入后自动冲正补发"
              >
                确认丢失
              </button>
            </li>
          ))}
          {archived.map((a) => (
            <li key={a.serial_no}>
              <button className="link" onClick={() => onTrace(a.serial_no)}>
                {a.serial_no}
              </button>
              <span className="tag">归档 @{a.archived_at_sim_sec}s</span>
              <span className="dim small" title={`物料代码 ${a.item_type}`}>
                {itemLabel(a.item_type)}
              </span>
              {/* 非 lost 状态置灰；title 挂在外层 span，disabled 按钮自身不派发 hover */}
              <span title="仅状态为 lost 的工件可确认丢失；该件已归档，不可扣款">
                <button className="btn tiny" disabled>
                  确认丢失
                </button>
              </span>
            </li>
          ))}
        </ul>
      )}
    </section>
  )
}
