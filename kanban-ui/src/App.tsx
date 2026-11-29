import { useCallback, useEffect, useMemo, useRef, useState } from 'react'
import AlertRail from './components/AlertRail'
import FlowCanvas from './components/FlowCanvas'
import OperatorConsole from './components/OperatorConsole'
import type { LostAsk } from './components/OperatorConsole'
import StationDetail from './components/StationDetail'
import TopBar from './components/TopBar'
import TracePanel from './components/TracePanel'
import { fetchItem } from './api'
import { ITEM_COLOR, ITEM_LABEL, STATION_META, alertCodeOf } from './flow'
import { stationLevel } from './severity'
import type { StationLevel } from './severity'
import type { ApiErrorBody, ItemDetail, StationFrame } from './types'
import { fmtMoney } from './util'
import { useKanban } from './useKanban'

export default function App() {
  const { frame, health, conn, booted, error, reload, workers: rosterApi } = useKanban()
  const [selected, setSelected] = useState<string>('ST04')
  const [filter, setFilter] = useState<string | null>(null)
  const [reviveSerial, setReviveSerial] = useState('')
  const [lostAsk, setLostAsk] = useState<LostAsk | null>(null)
  const [traceSerial, setTraceSerial] = useState('')
  const [detail, setDetail] = useState<ItemDetail | null>(null)
  const workers = useMemo(
    () => ({ ...(frame?.workers_meta ?? {}), ...rosterApi }),
    [frame, rosterApi],
  )
  const [traceErr, setTraceErr] = useState<ApiErrorBody | null>(null)
  const [traceLoading, setTraceLoading] = useState(false)
  const [traceHint, setTraceHint] = useState<string | null>(null)
  const seqRef = useRef(0)
  const autoRef = useRef(false)

  const queryTrace = useCallback(async (serialRaw: string) => {
    const serial = serialRaw.trim()
    setTraceSerial(serial)
    if (!serial) {
      setDetail(null)
      setTraceErr(null)
      return
    }
    const my = ++seqRef.current
    setTraceLoading(true)
    setTraceErr(null)
    const r = await fetchItem(serial)
    if (my !== seqRef.current) return
    setTraceLoading(false)
    if (r.ok) {
      setDetail(r.data)
      setTraceErr(null)
    } else {
      setDetail(null)
      setTraceErr(r.error)
    }
  }, [])

  // 深链 ?trace=XXX 优先；否则首帧到达后自动查第一条丢件（首屏即展示时间线）
  useEffect(() => {
    if (autoRef.current) return
    const fromUrl = new URLSearchParams(window.location.search).get('trace')
    if (fromUrl) {
      autoRef.current = true
      setTraceHint(`已按 URL 参数查询：?trace=${fromUrl}`)
      void queryTrace(fromUrl)
      return
    }
    if (!frame) return
    autoRef.current = true
    const lostCode = alertCodeOf('丢件滞留')
    const lost = frame.alerts.find((a) => a.code === lostCode && a.serial_no)
    if (lost?.serial_no) {
      setTraceHint('首屏默认查一条在途丢件；输入任意 serial_no 可换。')
      void queryTrace(lost.serial_no)
    }
  }, [frame, queryTrace])

  const stationAlerts = useMemo(() => {
    const m = new Map<string, number>()
    for (const a of frame?.alerts ?? []) {
      if (a.station_id) m.set(a.station_id, (m.get(a.station_id) ?? 0) + 1)
    }
    return m
  }, [frame])

  // 严重等级统一在这里算（severity.ts），画布只上色：红=负库存/升级丢件/错料，琥珀=普通丢件/爆容
  const stationLevels = useMemo(() => {
    const m = new Map<string, StationLevel>()
    for (const st of frame?.stations ?? []) m.set(st.station_id, stationLevel(st, frame?.alerts ?? []))
    return m
  }, [frame])

  const station: StationFrame | null = useMemo(() => {
    const live = frame?.stations.find((s) => s.station_id === selected)
    if (live) return live
    const meta = STATION_META.find((m) => m.id === selected)
    if (!meta) return null
    return {
      station_id: meta.id,
      name: meta.name,
      kind: meta.kind,
      deactivate_on_in: meta.id !== 'ST01' && meta.id !== 'ST10',
      in_cap: meta.id === 'ST01' ? 99 : meta.id === 'ST09' ? 12 : 6,
      out_cap: meta.id === 'ST01' ? 24 : meta.id === 'ST09' ? 99 : 6,
      in_buf: {},
      out_buf: {},
      lost: [],
      taint: [],
    }
  }, [frame, selected])

  const offline = conn !== 'open'

  // 扣款流水：补发/冲正在 stats.deductions 里是负数，展示时拆成正向「扣款」与绿色「补发 +¥」
  const deductions = frame?.stats.deductions ?? []
  const deductedGross = deductions.reduce((s, d) => s + (d.amount_yuan > 0 ? d.amount_yuan : 0), 0)
  const refundTotal = deductions.reduce((s, d) => s + (d.amount_yuan < 0 ? -d.amount_yuan : 0), 0)

  return (
    <div className="app">
      {offline && (
        <div className="banner-warn">
          <b>看板后端未连接</b>
          <span>
            {conn === 'retrying'
              ? '实时通道断开，3 秒退避重连中'
              : conn === 'connecting'
                ? '正在连接实时通道'
                : '未连接'}
            ；当前显示
            {frame ? `最近一帧（${frame.sim_date ?? '业务时刻未下发'}）的账面，可能已过期` : '降级空账本'}，页面照常可点。
          </span>
          {error && <code>{error}</code>}
          <button className="btn ghost tiny" onClick={reload}>
            立即重连
          </button>
        </div>
      )}

      <TopBar frame={frame} health={health} conn={conn} error={error} onReload={reload} />

      <main className="body">
        <section className="left">
          <div className="card canvas-card">
            <div className="card-head">
              <h2>无人物流画布 · BOM 流向与账面</h2>
              <span className="card-sub">
                圆角方块=工站 · 箭头=物料流向 · 条=缓存/容量 · 署名=该品类经手人头像（最多 3 个+N） · 红边=负库存 /
                升级丢件 / 错料 · 琥珀角标=普通丢件 / 爆容（卡片不描红）
              </span>
            </div>
            <FlowCanvas
              stations={frame?.stations ?? null}
              selected={selected}
              stationAlerts={stationAlerts}
              stationLevels={stationLevels}
              workers={workers}
              onSelect={setSelected}
            />
            <div className="legend">
              <span className="legend-hint">图例</span>
              {Object.entries(ITEM_LABEL).map(([k, v]) => (
                <span className="legend-item" key={k} title={`物料代码 ${k}`}>
                  <i style={{ background: colorOf(k) }} />
                  {v}
                </span>
              ))}
            </div>
            {!booted && !frame && (
              <div className="canvas-skeleton">正在首次拉取看板快照…（后端不可用时会自动进入降级态）</div>
            )}
          </div>

          <div className="stats-strip">
            <div>
              <span>累计发号</span>
              <b>{frame?.stats.issued_total ?? '—'}</b>
            </div>
            <div>
              <span>累计扫入</span>
              <b>{frame?.stats.scanned_in_total ?? '—'}</b>
            </div>
            <div>
              <span>当前丢件</span>
              <b className={frame?.stats.lost_active ? 'bad' : ''}>{frame?.stats.lost_active ?? '—'}</b>
            </div>
            <div>
              <span>修复 / 报废</span>
              <b>
                {frame?.stats.repaired_total ?? '—'} / {frame?.stats.scrapped_total ?? '—'}
              </b>
            </div>
            <div>
              <span>空气件坐实</span>
              <b className={frame?.stats.phantom_detected_total ? 'bad' : ''}>
                {frame?.stats.phantom_detected_total ?? '—'}
              </b>
            </div>
            <div>
              <span>HSE 累计</span>
              <b>{frame?.stats.hse_alert_total ?? '—'}</b>
            </div>
            <div className="grow" title="扣款流水：补发/冲正按绿色 +¥ 展示，不出现 ¥ 后直接跟负号">
              <span>扣款记录</span>
              <b>
                {deductions.length === 0 ? (
                  '—'
                ) : refundTotal > 0 ? (
                  <>
                    扣款 ¥{fmtMoney(deductedGross)}{' '}
                    <span className="money-plus">补发 +¥{fmtMoney(refundTotal)}</span>
                  </>
                ) : (
                  `¥${fmtMoney(deductedGross)}`
                )}
              </b>
            </div>
          </div>
        </section>

        <aside className="right">
          <AlertRail
            alerts={frame?.alerts ?? []}
            stations={frame?.stations ?? []}
            filter={filter}
            onFilter={setFilter}
            onTrace={(s) => void queryTrace(s)}
          />

          <StationDetail
            station={station}
            alerts={frame?.alerts ?? []}
            archives={frame?.archives ?? []}
            workers={workers}
            onTrace={(s) => void queryTrace(s)}
            onRevivePrefill={(s) => setReviveSerial(s)}
            onConfirmLost={(s) => {
              setReviveSerial(s)
              setLostAsk({ serial: s, nonce: Date.now() })
            }}
          />

          <OperatorConsole
            frame={frame}
            workers={workers}
            reviveSerial={reviveSerial}
            onReviveSerial={setReviveSerial}
            onAfterWrite={reload}
            lostAsk={lostAsk}
          />

          <TracePanel
            serial={traceSerial}
            onSerial={setTraceSerial}
            onQuery={() => void queryTrace(traceSerial)}
            detail={detail}
            error={traceErr}
            loading={traceLoading}
            hint={traceHint}
            workers={workers}
          />
        </aside>
      </main>
    </div>
  )
}

function colorOf(item: string): string {
  return ITEM_COLOR[item] ?? '#94a3b8'
}
