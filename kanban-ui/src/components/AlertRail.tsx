import { useMemo, useState } from 'react'
import { ALERT_CODE_MAP, ALERT_CODES, stationName } from '../flow'
import { alertContext, alertResolution } from '../severity'
import type { AlertResolution } from '../severity'
import type { KanbanAlert, StationFrame } from '../types'
import { alertTime, clampText, codeLabel } from '../util'

interface Props {
  alerts: KanbanAlert[]
  /** 用来判断「已处理」：全厂在途丢件 + 账面负值（只读 state，不猜） */
  stations: StationFrame[]
  filter: string | null
  onFilter: (code: string | null) => void
  onTrace: (serial: string) => void
}

interface Row {
  alert: KanbanAlert
  res: AlertResolution
}

export default function AlertRail({ alerts, stations, filter, onFilter, onTrace }: Props) {
  // 默认只看未处理（已结案折叠）；可与「仅看严重」叠加。纯前端过滤，切换不重新拉数据。
  const [onlyUnhandled, setOnlyUnhandled] = useState(true)
  const [onlySevere, setOnlySevere] = useState(false)

  const counts = useMemo(() => {
    const m = new Map<string, number>()
    for (const a of alerts) m.set(a.code, (m.get(a.code) ?? 0) + 1)
    return m
  }, [alerts])

  const ctx = useMemo(() => alertContext(stations), [stations])

  const noted: Row[] = useMemo(
    () => alerts.map((alert) => ({ alert, res: alertResolution(alert, ctx) })),
    [alerts, ctx],
  )

  const severeCount = useMemo(
    () => alerts.filter((a) => a.level === 'error').length,
    [alerts],
  )
  const unhandledCount = useMemo(() => noted.filter((r) => !r.res.handled).length, [noted])
  const handledCount = alerts.length - unhandledCount

  const rows = useMemo(() => {
    let r = noted
    if (onlyUnhandled) r = r.filter((x) => !x.res.handled)
    if (onlySevere) r = r.filter((x) => x.alert.level === 'error')
    if (filter) r = r.filter((x) => x.alert.code === filter)
    return r
  }, [noted, filter, onlySevere, onlyUnhandled])

  const filterText =
    [
      onlyUnhandled ? '仅未处理' : null,
      onlySevere ? '仅严重' : null,
      filter ? `筛「${codeLabel(filter)}」` : null,
    ]
      .filter(Boolean)
      .join(' + ') || '全部'

  return (
    <section className="card alert-rail">
      <div className="card-head">
        <h2>告警灯条</h2>
        <span
          className="card-sub"
          title="时间列取告警自身的时间字段；已处理=工件已封存 / 班长已确认 / 该件已复活结案 / 负库存账面已回正"
        >
          共 {alerts.length} 条 · 未处理 {unhandledCount} 条 · 严重 {severeCount} 条 · {filterText}
        </span>
      </div>

      <div className="code-chips">
        <button
          className={`code-chip ${filter === null ? 'active' : ''}`}
          onClick={() => onFilter(null)}
        >
          全部<b>{alerts.length}</b>
        </button>
        <button
          className={`code-chip unhandled ${onlyUnhandled ? 'active' : ''}`}
          title="只看还没结案的告警；已结案（已复活 / 已封存 / 账面回正）的默认折叠"
          onClick={() => setOnlyUnhandled((v) => !v)}
        >
          <i />
          仅看未处理<b>{unhandledCount}</b>
        </button>
        <button
          className={`code-chip severe ${onlySevere ? 'active' : ''}`}
          title="只看严重告警（负库存 / 升级丢件 / 错料），可与未处理过滤叠加"
          onClick={() => setOnlySevere((v) => !v)}
        >
          <i />
          仅看严重<b>{severeCount}</b>
        </button>
        {ALERT_CODES.map((c) => {
          const n = counts.get(c.code) ?? 0
          return (
            <button
              key={c.code}
              className={`code-chip ${filter === c.code ? 'active' : ''} ${n === 0 ? 'zero' : ''}`}
              style={{ ['--chip' as string]: c.color }}
              title={`${c.desc}（接口代码 ${c.code}）`}
              onClick={() => onFilter(filter === c.code ? null : c.code)}
            >
              <i />
              {c.name}
              <b>{n}</b>
            </button>
          )
        })}
      </div>

      <ul className="alert-list">
        {rows.length === 0 && (
          <li className="empty">
            {handledCount > 0 && onlyUnhandled
              ? `当前 ${handledCount} 条告警均已结案（已折叠），没有未处理项。`
              : '当前没有符合过滤条件的告警。'}
          </li>
        )}
        {rows.slice(0, 120).map(({ alert: a, res }, i) => {
          const t = alertTime(a)
          const meta = ALERT_CODE_MAP[a.code]
          return (
            <li
              key={`${a.code}-${a.serial_no ?? 'na'}-${i}`}
              className={`alert-row ${a.level} ${res.handled ? 'handled' : ''}`}
            >
              <div className="ar-top">
                <span className="ar-time" title={t.title}>
                  {t.text}
                </span>
                <span
                  className="code-tag"
                  style={{ ['--chip' as string]: meta?.color ?? '#94a3b8' }}
                  title={`接口代码 ${a.code}`}
                >
                  {meta?.name ?? a.code}
                </span>
                <span className="ar-st" title={a.station_id ?? '未关联工站'}>
                  {stationName(a.station_id)}
                </span>
                {a.serial_no ? (
                  <button className="ar-serial" onClick={() => onTrace(a.serial_no as string)}>
                    {a.serial_no}
                  </button>
                ) : (
                  <span className="ar-serial dim">—</span>
                )}
                {res.handled && (
                  <span className="handled-tag" title={res.why}>
                    已处理
                  </span>
                )}
              </div>
              <div className="ar-msg">{clampText(a.msg, 160)}</div>
            </li>
          )
        })}
      </ul>
    </section>
  )
}
