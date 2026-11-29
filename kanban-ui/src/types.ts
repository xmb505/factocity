/**
 * 联动契约 v1 / v1.1 的前端类型镜像。
 * 只有三类数据：工站账本、告警、工件提交记录 —— 没有任何“人”的位置/状态字段。
 */

export interface KanbanAlert {
  level: 'warn' | 'error' | string
  code: string
  serial_no: string | null
  station_id: string | null
  msg: string
  /** 契约 v1.2：告警自身的单调时钟时刻（整数）。 */
  sim_unix?: number | null
  /** 契约 v1.2：后端格式化的纪年串，如「幻想乡 1年1月2日 09:00:00」；可能为 null。 */
  sim_date?: string | null
  /** 后端口径扩展（可选）：工件封存状态；enable=0 视为告警已处理。 */
  enable?: number | null
  /** 后端口径扩展（可选）：班长已确认；acked=1 视为告警已处理。 */
  acked?: number | null
  /** 后端口径扩展（可选）：后端直接标记已处理。 */
  resolved?: boolean | null
}

export interface LostItem {
  serial_no: string
  item_type: string
  overdue_sec: number
  revive_count: number
}

export interface TaintPool {
  item_type: string
  workers: string[]
}

export interface StationFrame {
  station_id: string
  name: string
  kind: string
  deactivate_on_in: boolean
  in_cap: number
  in_cap_per_part?: number
  out_cap: number
  in_buf: Record<string, number>
  out_buf: Record<string, number>
  lost: LostItem[]
  taint: TaintPool[]
}

export interface PieceworkRow {
  worker_id: string
  qty: number
}

export interface DeductionRow {
  worker_id: string
  amount_yuan: number
  reason: string
  sim_sec: number
}

export interface Stats {
  issued_total: number
  scanned_in_total: number
  lost_active: number
  repaired_total: number
  scrapped_total: number
  phantom_detected_total: number
  hse_alert_total: number
  piecework: PieceworkRow[]
  deductions: DeductionRow[]
}

export interface ArchiveRow {
  serial_no: string
  station_id: string
  item_type: string
  archived_at_sim_sec: number
}

/** 花名册人员档案（GET /api/v1/workers，纯人事信息，无位置/状态字段）。 */
export interface WorkerMeta {
  id: string
  name: string
  job: string
  role: string
  avatar: string | null
}

export type WorkerRoster = Record<string, WorkerMeta>

export interface WorkersFrame {
  ok: boolean
  workers: WorkerRoster
}

/** 质检结案口径：界面只持中文标签，枚举值统一在契约层换算（组件里不出现英文枚举）。 */
export type QaResult = 'repaired' | 'scrapped'
export type QaFault = 'labor' | 'skill'

export type QaResultLabel = '修复回流' | '报废结案'
export type QaFaultLabel = '隐蔽来料缺陷（不扣款，转供应商索赔）' | '技术疏忽（扣款 100 元 + 生成申诉单）'

export const QA_RESULT_CODE: Record<QaResultLabel, QaResult> = {
  修复回流: 'repaired',
  报废结案: 'scrapped',
}

/** labor=隐蔽来料损坏（不扣款、转供应商索赔）；skill=技术/分心疏忽（扣 100 元并生成申诉单）。 */
export const QA_FAULT_CODE: Record<QaFaultLabel, QaFault> = {
  '隐蔽来料缺陷（不扣款，转供应商索赔）': 'labor',
  '技术疏忽（扣款 100 元 + 生成申诉单）': 'skill',
}

/** 工件状态（后端 state 英文枚举 → 中文）。 */
export const STATE_LABEL: Record<string, string> = {
  in_transit: '在途',
  in_buffer: '在缓存',
  lost: '已丢件',
  archived: '已归档',
  consumed: '已投料',
  qa_pending: '待质检',
  scrapped: '已报废',
  repaired: '已修复回流',
  confirmed_lost: '确认丢失',
}

export const QA_FAULT_LABEL: Record<string, string> = {
  labor: '隐蔽来料缺陷',
  skill: '技术疏忽',
}

export interface StateFrame {
  ok: boolean
  contract: string
  /** 契约 v1.2 主时钟：单调递增的仿真 UNIX 秒。 */
  sim_unix?: number
  /** 契约 v1.2：后端按 calendar.epoch_label 格式化的纪年串。 */
  sim_date?: string | null
  sim_sec: number
  sim_time: string
  line_active: boolean
  stations: StationFrame[]
  /** 契约 v1.3：花名册档案（id → 姓名/岗位/头像），只读人事信息。 */
  workers_meta?: WorkerRoster
  alerts: KanbanAlert[]
  stats: Stats
  archives: ArchiveRow[]
  updated_at_sim_sec: number
}

export interface HealthFrame {
  ok: boolean
  service?: string
  contract?: string
  db?: string
  items?: number
  alerts?: number
}

export interface HistoryRow {
  station_id: string | null
  event: string
  worker_id: string | null
  sim_sec: number
  /** 契约扩展：扣款/补发流水的原因（lost_confirmed=确认丢失扣款，deduction_refund=找回补发）。 */
  reason?: string | null
  /** 契约扩展：流水金额；展示时按事件取绝对值加符号，不依赖后端正负。 */
  amount?: number | null
  /** 契约扩展：扣款/补发记录也可能只下发 sim_unix（与 sim_sec 同值）。 */
  sim_unix?: number | null
}

export interface ItemDetail {
  ok: boolean
  serial_no: string
  item_type: string
  origin_station_id: string | null
  producer_worker_id: string | null
  current_station_id: string | null
  phantom: boolean
  enable: number
  repair_count: number
  defect: boolean
  defect_cause: string | null
  tainted_by: string[]
  history: HistoryRow[]
  alerts: KanbanAlert[]
  state?: string
  station_id?: string | null
  revive_count?: number
}

export interface ApiErrorBody {
  code: string
  message: string
  field?: string
}

export type Result<T> =
  | { ok: true; data: T }
  | { ok: false; error: ApiErrorBody; http: number }

export interface ReviveResp {
  ok: boolean
  serial_no: string
  mode: string
  station_id: string | null
  to_station: string | null
  revive_count: number
  escalated: boolean
  in_buf: Record<string, number>
  alerts: KanbanAlert[]
}

export interface SpotCheckResp {
  ok: boolean
  station_id: string
  item_type: string
  delta: number
  in_buf: Record<string, number>
  accountable_worker_id: string
  report_id: number
  phantom_detected: boolean
  alerts: KanbanAlert[]
}

export interface ConfirmLostResp {
  ok: boolean
  serial_no: string
  state: string
  deducted_worker_id: string | null
  deducted_worker_name: string | null
  amount: number
  sim_unix: number
}

export interface QaResolveResp {
  ok: boolean
  serial_no: string
  result: string
  repair_count: number
  enable: number
  to_station: string | null
  fault_type: string | null
  accountable_worker_id: string | null
  alerts: KanbanAlert[]
}
