import { useMemo, useState } from 'react'
import WorkerSelect from './WorkerSelect'
import WorkerChip from './WorkerChip'
import { postQaResolve, postRevive, postSpotCheck } from '../api'
import { STATION_META } from '../flow'
import type { ApiErrorBody, StateFrame, WorkerRoster } from '../types'
import {
  QA_FAULT_CODE,
  QA_FAULT_LABEL,
  QA_RESULT_CODE,
  type QaFaultLabel,
  type QaResultLabel,
} from '../types'
import { itemLabel } from '../util'

interface Props {
  frame: StateFrame | null
  /** 花名册：责任人下拉与结果回执都用姓名 + 大头照 */
  workers: WorkerRoster
  reviveSerial: string
  onReviveSerial: (s: string) => void
  onAfterWrite: () => void
}

function ErrBox({ err }: { err: ApiErrorBody }) {
  return (
    <div className="msg err">
      <b>{err.code}</b>
      {err.field ? (
        <span className="field">
          字段 <code>{err.field}</code>
        </span>
      ) : null}
      <div>{err.message}</div>
    </div>
  )
}

/** 切工站时把品类带回该站的首个物料，避免残留上一个站的品类。 */
function defaultTypeFor(stationId: string): string {
  const meta = STATION_META.find((m) => m.id === stationId)
  return meta?.types[0] ?? ''
}

/** 回执里只写人名（花名册没有就原样写工号，不编造）。 */
function personName(workers: WorkerRoster, id: string | null | undefined): string {
  if (!id) return '—'
  const w = workers[id]
  return w ? `${w.name}（${id}）` : id
}

export default function OperatorConsole({
  frame,
  workers,
  reviveSerial,
  onReviveSerial,
  onAfterWrite,
}: Props) {
  // 写操作以 state.sim_unix 为业务时钟提交；读不到就禁用，不让前端拿本机时钟凑数。
  const simUnix = typeof frame?.sim_unix === 'number' ? frame.sim_unix : null
  const writable = simUnix !== null
  const submitClock = simUnix ?? 0
  const lostSerials = useMemo(
    () => (frame ? frame.stations.flatMap((s) => s.lost.map((l) => l.serial_no)) : []),
    [frame],
  )

  // 丢件复活
  const [revPending, setRevPending] = useState(false)
  const [revErr, setRevErr] = useState<ApiErrorBody | null>(null)
  const [revDone, setRevDone] = useState<string | null>(null)

  // 点检 -1
  const [spotStation, setSpotStation] = useState('ST04')
  const [spotType, setSpotType] = useState('pcb')
  const [spotOwner, setSpotOwner] = useState('')
  const [spotReport, setSpotReport] = useState('')
  const [spotPending, setSpotPending] = useState(false)
  const [spotErr, setSpotErr] = useState<ApiErrorBody | null>(null)
  const [spotDone, setSpotDone] = useState<string | null>(null)

  // 质检结案（界面只持中文业务口径，枚举值在 api 层换算）
  const [qaSerial, setQaSerial] = useState('')
  const [qaResult, setQaResult] = useState<QaResultLabel>('修复回流')
  const [qaFault, setQaFault] = useState<QaFaultLabel>('隐蔽来料缺陷（不扣款，转供应商索赔）')
  const [qaPending, setQaPending] = useState(false)
  const [qaErr, setQaErr] = useState<ApiErrorBody | null>(null)
  const [qaDone, setQaDone] = useState<string | null>(null)

  const typeOptions = useMemo(() => {
    const set = new Set<string>()
    const live = frame?.stations.find((s) => s.station_id === spotStation)
    if (live) {
      Object.keys(live.in_buf).forEach((k) => set.add(k))
      Object.keys(live.out_buf).forEach((k) => set.add(k))
    }
    STATION_META.find((m) => m.id === spotStation)?.types.forEach((t) => set.add(t))
    return [...set]
  }, [frame, spotStation])

  const submitRevive = async () => {
    if (!writable || !reviveSerial.trim() || revPending) return
    setRevPending(true)
    setRevErr(null)
    setRevDone(null)
    const r = await postRevive(reviveSerial.trim(), submitClock)
    setRevPending(false)
    if (r.ok) {
      setRevDone(
        `已把 ${r.data.serial_no} 放回 ${r.data.station_id ?? '—'} · 累计第 ${r.data.revive_count} 次${
          r.data.escalated ? '（已升级管理层）' : ''
        }`,
      )
      onAfterWrite()
    } else {
      setRevErr(r.error)
    }
  }

  const submitSpot = async () => {
    if (!writable || spotPending) return
    if (!spotReport.trim()) {
      setSpotErr({ code: 'CLIENT_CHECK', message: '点检报告必填（1~500 字）', field: 'report' })
      return
    }
    setSpotPending(true)
    setSpotErr(null)
    setSpotDone(null)
    const r = await postSpotCheck({
      station_id: spotStation,
      item_type: spotType,
      report: spotReport.trim(),
      sim_unix: submitClock,
      accountable_worker_id: spotOwner || undefined,
    })
    setSpotPending(false)
    if (r.ok) {
      setSpotDone(
        `已扣 ${r.data.station_id} ${itemLabel(r.data.item_type)} 1 件 · 扣后账面 ${
          r.data.in_buf[r.data.item_type]
        } 件 · 责任人 ${personName(workers, r.data.accountable_worker_id)}（报告 #${
          r.data.report_id
        }）${r.data.phantom_detected ? ' · 坐实一条空气件' : ''}`,
      )
      onAfterWrite()
    } else {
      setSpotErr(r.error)
    }
  }

  const submitQa = async () => {
    if (!writable || qaPending) return
    if (!qaSerial.trim()) {
      setQaErr({ code: 'CLIENT_CHECK', message: '请填写待结案的序列号', field: 'serial_no' })
      return
    }
    const resultLabel = qaResult
    setQaPending(true)
    setQaErr(null)
    setQaDone(null)
    const r = await postQaResolve(
      qaSerial.trim(),
      QA_RESULT_CODE[resultLabel],
      submitClock,
      resultLabel === '报废结案' ? QA_FAULT_CODE[qaFault] : undefined,
    )
    setQaPending(false)
    if (r.ok) {
      setQaDone(
        resultLabel === '修复回流'
          ? `已修复 ${r.data.serial_no} · 累计修复 ${r.data.repair_count} 次 · 已回流 ${
              r.data.to_station ?? '—'
            }`
          : `已报废 ${r.data.serial_no} · 工件已封存 · 定责 ${personName(
              workers,
              r.data.accountable_worker_id,
            )}（${QA_FAULT_LABEL[r.data.fault_type ?? ''] ?? '—'}）`,
      )
      onAfterWrite()
    } else {
      setQaErr(r.error)
    }
  }

  return (
    <section className="card console">
      <div className="card-head">
        <h2>班组长操控台</h2>
        <span
          className="card-sub"
          title="请求体统一用后端主时钟字段 sim_unix 提交；读不到 state.sim_unix 时禁用写操作"
        >
          {writable ? `按后端时钟提交（第 ${simUnix} 秒）` : '读不到后端时钟（未连接），写操作已禁用'}
        </span>
      </div>

      <div className="op-block">
        <h3 title="接口：POST /supervisor/revive（mode=lost）">
          ① 丢件复活 <span className="hint">把在途丢件放回原工站</span>
        </h3>
        <div className="form-row">
          <input
            className="input"
            list="lost-serials"
            placeholder="输入或选择序列号"
            value={reviveSerial}
            onChange={(e) => onReviveSerial(e.target.value)}
            disabled={!writable || revPending}
          />
          <datalist id="lost-serials">
            {lostSerials.slice(0, 200).map((s) => (
              <option key={s} value={s} />
            ))}
          </datalist>
          <button
            className="btn primary"
            onClick={submitRevive}
            disabled={!writable || revPending || !reviveSerial.trim()}
          >
            {revPending ? '提交中…' : '执行复活'}
          </button>
        </div>
        {revErr && <ErrBox err={revErr} />}
        {revDone && <div className="msg ok">{revDone}</div>}
      </div>

      <div className="op-block">
        <h3 title="接口：POST /supervisor/spot_check（delta=-1，report 必填）">
          ② 点检 -1 <span className="hint">按报告扣减 1 件，可指定责任人</span>
        </h3>
        <div className="form-row">
          <select
            className="select"
            value={spotStation}
            onChange={(e) => {
              setSpotStation(e.target.value)
              setSpotType(defaultTypeFor(e.target.value))
            }}
            disabled={!writable || spotPending}
          >
            {STATION_META.map((m) => (
              <option key={m.id} value={m.id}>
                {m.id} {m.name}
              </option>
            ))}
          </select>
          <select
            className="select"
            value={spotType}
            onChange={(e) => setSpotType(e.target.value)}
            disabled={!writable || spotPending}
          >
            {(typeOptions.length ? typeOptions : ['—']).map((t) => (
              <option key={t} value={t} title={`物料代码 ${t}`}>
                {itemLabel(t)}
              </option>
            ))}
          </select>
          <WorkerSelect
            value={spotOwner}
            workers={workers}
            onChange={setSpotOwner}
            disabled={!writable || spotPending}
            emptyLabel="留空 = 记班长"
          />
        </div>
        <textarea
          className="textarea"
          rows={2}
          placeholder="点检报告（必填，1~500 字，会落盘留档）"
          value={spotReport}
          onChange={(e) => setSpotReport(e.target.value)}
          disabled={!writable || spotPending}
          maxLength={500}
        />
        <div className="form-row end">
          <span className="dim small">
            {spotReport.trim().length}/500 字
            {spotOwner ? (
              <span className="selected-owner">
                <WorkerChip id={spotOwner} meta={workers} size={16} />
              </span>
            ) : null}
          </span>
          <button
            className="btn primary"
            onClick={submitSpot}
            disabled={!writable || spotPending || !spotReport.trim()}
          >
            {spotPending ? '提交中…' : '点检 -1'}
          </button>
        </div>
        {spotErr && <ErrBox err={spotErr} />}
        {spotDone && <div className="msg ok">{spotDone}</div>}
      </div>

      <div className="op-block">
        <h3 title="接口：POST /qa/resolve；报废时必须选定责口径">
          ③ 质检结案 <span className="hint">修复回流或报废定责</span>
        </h3>
        <div className="form-row">
          <input
            className="input"
            placeholder="待结案序列号（须在返修/报废站 ST10）"
            value={qaSerial}
            onChange={(e) => setQaSerial(e.target.value)}
            disabled={!writable || qaPending}
          />
          <select
            className="select"
            value={qaResult}
            onChange={(e) => setQaResult(e.target.value as QaResultLabel)}
            disabled={!writable || qaPending}
          >
            <option value="修复回流">修复回流</option>
            <option value="报废结案">报废结案</option>
          </select>
          <select
            className="select"
            value={qaFault}
            onChange={(e) => setQaFault(e.target.value as QaFaultLabel)}
            disabled={!writable || qaPending || qaResult === '修复回流'}
            title="报废必填：隐蔽来料缺陷不扣款、转供应商索赔；技术疏忽扣 100 元并生成申诉单"
          >
            <option value="隐蔽来料缺陷（不扣款，转供应商索赔）">
              隐蔽来料缺陷（不扣款，转供应商索赔）
            </option>
            <option value="技术疏忽（扣款 100 元 + 生成申诉单）">
              技术疏忽（扣款 100 元 + 生成申诉单）
            </option>
          </select>
          <button
            className="btn primary"
            onClick={submitQa}
            disabled={!writable || qaPending || !qaSerial.trim()}
          >
            {qaPending ? '提交中…' : '结案'}
          </button>
        </div>
        {qaErr && <ErrBox err={qaErr} />}
        {qaDone && <div className="msg ok">{qaDone}</div>}
      </div>

      <p className="console-foot">
        写操作失败只回显后端的错误码与字段说明，<b>不会自动重试</b>（避免重复扣款/重复结案）。
      </p>
    </section>
  )
}
