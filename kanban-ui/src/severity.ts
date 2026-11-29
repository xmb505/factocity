/**
 * 工站严重等级（看板口径，纯展示，不改任何后端数据、不做 clamp）。
 *
 * 三档，同一工站命中多档时取最高档：
 *  - error 红：边框描红 + 脉冲，仅严重异常 ——
 *      账面负库存、丢件复活次数 ≥ 3（升级到管理层）、WRONG_MATERIAL 错料。
 *  - warn  琥珀：只在卡片上亮琥珀色徽章/角标，卡片底色与边框保持正常 ——
 *      普通单件丢件（未升级）、入缓存爆容（in_buf 合计 > in_cap）。
 *  - none  清爽深蓝/绿：正常运行工站。
 *
 * 成品仓（kind === 'finished'）另走一套口径：不按 in_cap 判爆容，
 * 只展示「累计成品入仓 N 件」（取 in_buf 合计）。
 */
import type { KanbanAlert, StationFrame } from './types'

export type Severity = 'none' | 'warn' | 'error'

export interface StationLevel {
  level: Severity
  /** 上屏原因（严重原因在前），卡面底行直接 join(' · ') */
  reasons: string[]
  /** 普通/升级丢件件数 */
  lost: number
  /** 入缓存合计（成品仓即「累计成品入仓」件数） */
  inTotal: number
  /** 是否成品仓 */
  finished: boolean
  /** 账面有负值（in_buf 或 out_buf 任一品类 < 0） */
  negative: boolean
  /** 复活次数 ≥ 3 的丢件件数 */
  escalated: number
  /** WRONG_MATERIAL 告警条数 */
  wrong: number
  /** 入缓存合计是否超过 in_cap（成品仓恒为 false：按累计入仓口径，不判爆容） */
  over: boolean
}

export const EMPTY_LEVEL: StationLevel = {
  level: 'none',
  reasons: [],
  lost: 0,
  inTotal: 0,
  finished: false,
  negative: false,
  escalated: 0,
  wrong: 0,
  over: false,
}

export function bufTotal(buf: Record<string, number> | undefined): number {
  if (!buf) return 0
  let n = 0
  for (const k in buf) n += buf[k]
  return n
}

function hasNegative(buf: Record<string, number> | undefined): boolean {
  if (!buf) return false
  for (const k in buf) if (buf[k] < 0) return true
  return false
}

/**
 * 成品仓判定：优先认后端 state.stations[].kind === 'finished'（契约 v1 已下发）。
 * 兜底：万一某帧缺 kind（旧后端 / 降级首帧），用 id === 'ST09' ——
 * 拓扑（flow.ts 的 STATION_META）里 ST09 是唯一的成品仓/OQC，其余都是
 * warehouse / process / scrap，所以这个兜底不会把别的工站误判成成品仓。
 */
export function isFinishedStation(st: {
  station_id: string
  kind?: string | null
}): boolean {
  if (typeof st.kind === 'string' && st.kind) return st.kind === 'finished'
  return st.station_id === 'ST09'
}

export function stationLevel(st: StationFrame, alerts: KanbanAlert[]): StationLevel {
  const finished = isFinishedStation(st)
  const inTotal = bufTotal(st.in_buf)
  const lost = st.lost.length
  const worstStagnant = st.lost.reduce((m, it) => Math.max(m, it.overdue_sec), 0)
  const escalated = st.lost.filter((it) => it.revive_count >= 3).length
  const wrongMaterial = alerts.filter(
    (a) => a.station_id === st.station_id && a.code === 'WRONG_MATERIAL',
  ).length

  const severe: string[] = []
  const mild: string[] = []

  if (hasNegative(st.in_buf) || hasNegative(st.out_buf)) severe.push('负库存')
  if (escalated > 0) severe.push(`升级丢件 ${escalated}（复活≥3 次）`)
  if (wrongMaterial > 0) severe.push(`错料 ${wrongMaterial}`)

  if (lost > 0) mild.push(`丢件 ${lost} · 最长滞留 ${worstStagnant}s`)
  // 成品仓的 in_buf 是累计入仓件数，天然会超过 in_cap，不能当爆容
  const perPartCap = st.in_cap_per_part ?? st.in_cap
  const anyPartOver = Object.values(st.in_buf).some((v) => v > perPartCap)
  const isOver = !finished && (inTotal > st.in_cap || anyPartOver)
  if (isOver) mild.push(`入缓存爆容 ${inTotal}/${st.in_cap}`)

  const level: Severity =
    severe.length > 0 ? 'error' : mild.length > 0 ? 'warn' : 'none'
  return {
    level,
    reasons: [...severe, ...mild],
    lost,
    inTotal,
    finished,
    negative: hasNegative(st.in_buf) || hasNegative(st.out_buf),
    escalated,
    wrong: wrongMaterial,
    over: isOver,
  }
}

/* -------------------------------------------------------------- 告警已处理 */

export interface AlertContext {
  /** 全厂仍在途的丢件 serial（state.stations[].lost 的并集） */
  activeLost: Set<string>
  /** 账面仍有负值的工站 */
  negativeStations: Set<string>
}

export function alertContext(stations: StationFrame[]): AlertContext {
  const activeLost = new Set<string>()
  const negativeStations = new Set<string>()
  for (const st of stations) {
    for (const it of st.lost) activeLost.add(it.serial_no)
    if (hasNegative(st.in_buf) || hasNegative(st.out_buf)) negativeStations.add(st.station_id)
  }
  return { activeLost, negativeStations }
}

export interface AlertResolution {
  handled: boolean
  /** 判定依据，hover 提示用 */
  why: string
}

/**
 * 「已处理 / 未处理」判定。只看 state 里拿得到的东西，拿不到就算未处理（不猜）：
 *  1. 告警自带 enable=0（工件已封存）→ 已处理；
 *  2. 告警自带 acked=1 / resolved=true（班长已确认）→ 已处理；
 *  3. LOST 且该 serial 已不在全厂在途丢件里 → 已复活 / 已结案 → 已处理；
 *  4. DISHONESTY 且所在工站账面已无负值 → 账面已回正 → 已处理。
 */
export function alertResolution(a: KanbanAlert, ctx: AlertContext): AlertResolution {
  if (typeof a.enable === 'number' && a.enable === 0) {
    return { handled: true, why: '工件已封存（enable=0）' }
  }
  if ((typeof a.acked === 'number' && a.acked === 1) || a.resolved === true) {
    return { handled: true, why: '班长已确认' }
  }
  if (a.code === 'LOST' && a.serial_no && !ctx.activeLost.has(a.serial_no)) {
    return { handled: true, why: '该件已不在在途丢件里（已复活或已结案）' }
  }
  if (a.code === 'DISHONESTY' && a.station_id && !ctx.negativeStations.has(a.station_id)) {
    return { handled: true, why: '所在工站账面已无负值（账面已回正）' }
  }
  return { handled: false, why: '后端仍将其列为活跃告警' }
}
