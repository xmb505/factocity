/**
 * 看板拓扑（静态展示数据，来自工厂 BOM 与工序顺序）。
 * 只描述“工站 → 工站”的物料依赖，不含任何人员/坐标信息。
 */

export const STATION_ORDER = [
  'ST01',
  'ST02',
  'ST03',
  'ST04',
  'ST05',
  'ST06',
  'ST07',
  'ST08',
  'ST09',
  'ST10',
] as const

export interface StationMeta {
  id: string
  name: string
  kind: 'warehouse' | 'process' | 'finished' | 'scrap'
  types: string[]
}

/** 首帧未到 / 后端离线时的降级拓扑，名称与品类取自工厂 BOM。 */
export const STATION_META: StationMeta[] = [
  { id: 'ST01', name: '香霖堂批发市场', kind: 'warehouse', types: ['pcb', 'shell_raw', 'adapter', 'box'] },
  { id: 'ST02', name: '外壳注塑', kind: 'process', types: ['shell_raw', 'shell'] },
  { id: 'ST03', name: '去毛刺/试装', kind: 'process', types: ['shell', 'shell_ok'] },
  { id: 'ST04', name: '主板入壳+天线', kind: 'process', types: ['shell_ok', 'pcb', 'router_bare'] },
  { id: 'ST05', name: '刷 OpenWRT', kind: 'process', types: ['router_bare', 'router_fw'] },
  { id: 'ST06', name: '功能测试', kind: 'process', types: ['router_fw', 'router_tested'] },
  { id: 'ST07', name: '装电源/配件', kind: 'process', types: ['router_tested', 'adapter', 'router_kit'] },
  { id: 'ST08', name: '包装装箱', kind: 'process', types: ['router_kit', 'box', 'router_packed'] },
  { id: 'ST09', name: '成品仓/OQC', kind: 'finished', types: ['router_packed'] },
  { id: 'ST10', name: '是非曲直厅', kind: 'scrap', types: [] },
]

/** 上一班遗留的署名占位（后端 taint 池里的特殊 id，不是真人）。 */
export const PREV_SHIFT_ID = '__PREV_SHIFT__'

export function stationName(id: string | null | undefined): string {
  if (!id) return '—'
  return STATION_META.find((m) => m.id === id)?.name ?? id
}

/** 工站类型（后端 kind 是英文枚举，界面只显示中文）。 */
export const KIND_LABEL: Record<string, string> = {
  warehouse: '仓库',
  process: '工序',
  finished: '成品仓',
  scrap: '返修报废',
}

export const ITEM_LABEL: Record<string, string> = {
  pcb: '主板',
  shell_raw: '外壳毛坯',
  shell: '外壳',
  shell_ok: '合格外壳',
  router_bare: '裸机',
  router_fw: '刷机件',
  router_tested: '测试机',
  router_kit: '整机套件',
  router_packed: '已装箱',
  adapter: '电源',
  box: '包装箱',
}

export const ITEM_COLOR: Record<string, string> = {
  pcb: '#e8a24a',
  shell_raw: '#a78bfa',
  shell: '#8f7bf0',
  shell_ok: '#6f8cf5',
  router_bare: '#38bdf8',
  router_fw: '#22c9a8',
  router_tested: '#4ade80',
  router_kit: '#a3e635',
  router_packed: '#facc15',
  adapter: '#f472b6',
  box: '#c084fc',
}

export type EdgeKind = 'h' | 'wrap' | 'supply' | 'branch-in' | 'branch-out'

export interface FlowEdge {
  from: string
  to: string
  item: string
  label: string
  kind: EdgeKind
  lane?: number
}

/** 主链路 ST01→ST09（第 6 站折返），分支 ST10 返修单独一条。 */
export const FLOW: FlowEdge[] = [
  { from: 'ST01', to: 'ST02', item: 'shell_raw', label: '外壳毛坯', kind: 'h' },
  { from: 'ST02', to: 'ST03', item: 'shell', label: '外壳', kind: 'h' },
  { from: 'ST03', to: 'ST04', item: 'shell_ok', label: '合格外壳', kind: 'h' },
  { from: 'ST04', to: 'ST05', item: 'router_bare', label: '裸机', kind: 'h' },
  { from: 'ST01', to: 'ST04', item: 'pcb', label: '主板', kind: 'supply', lane: 0 },
  { from: 'ST05', to: 'ST06', item: 'router_fw', label: '刷机件', kind: 'wrap' },
  { from: 'ST06', to: 'ST07', item: 'router_tested', label: '测试机', kind: 'h' },
  { from: 'ST07', to: 'ST08', item: 'router_kit', label: '整机套件', kind: 'h' },
  { from: 'ST08', to: 'ST09', item: 'router_packed', label: '已装箱', kind: 'h' },
  { from: 'ST01', to: 'ST07', item: 'adapter', label: '电源', kind: 'supply', lane: 1 },
  { from: 'ST01', to: 'ST08', item: 'box', label: '包装箱', kind: 'supply', lane: 2 },
  { from: 'ST09', to: 'ST10', item: 'router_packed', label: '次品入', kind: 'branch-in' },
  { from: 'ST10', to: 'ST09', item: 'router_packed', label: '修复回流', kind: 'branch-out' },
]

export interface AlertCodeMeta {
  /** 界面展示用的中文名（英文 code 只作接口值与 title）。 */
  name: string
  desc: string
  color: string
}

/** 告警码是后端契约值，前端只在 title / 接口字段里出现；界面一律读 name。 */
export const ALERT_CODE_MAP: Record<string, AlertCodeMeta> = {
  LOST: { name: '丢件滞留', desc: '工件在工站滞留超时、疑似丢件', color: '#f59e0b' },
  DISHONESTY: { name: '不诚信（负库存）', desc: '账面被扣成负值，疑似漏扫入库或顺手抓料', color: '#ef4444' },
  PHANTOM: { name: '空气件', desc: '不存在的工件被扫入，空气件被坐实', color: '#dc2626' },
  HSE: { name: 'HSE 越权', desc: '安全/借卡无证等 HSE 越权行为', color: '#eab308' },
  DEFECT: { name: '次品报废', desc: '质检判废并定责', color: '#f97316' },
  WRONG_MATERIAL: { name: '错料流入', desc: '错误物料流入了不该进的工站', color: '#a855f7' },
  REFUND: {
    name: '找回补发',
    desc: '确认丢失后又被下游扫中，扣款已全额补发（历史喜报，无需处理）',
    color: '#22d3ee',
  },
}

export interface AlertCodeEntry extends AlertCodeMeta {
  code: string
}

export const ALERT_CODES: AlertCodeEntry[] = Object.entries(ALERT_CODE_MAP).map(([code, meta]) => ({
  code,
  ...meta,
}))

/** 中文名 → 告警码。组件里比较告警类型时用中文查码，避免写死英文枚举。 */
export function alertCodeOf(name: string): string | undefined {
  return Object.keys(ALERT_CODE_MAP).find((code) => ALERT_CODE_MAP[code].name === name)
}

export const EVENT_LABEL: Record<string, string> = {
  scan_out: '扫出库',
  scan_in: '扫入库',
  revive: '班长复活',
  qa_resolve: '质检结案',
  lost_confirmed: '确认丢失扣款',
  deduction_refund: '找回补发',
  confirm_lost: '确认丢失',
}
