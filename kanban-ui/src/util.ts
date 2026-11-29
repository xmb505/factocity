/** 展示用格式化工具（业务时间一律来自后端 sim_unix / sim_date，不取本机时钟）。 */
import { ALERT_CODE_MAP, ITEM_LABEL } from './flow'

export function fmtClock(sec: number | null | undefined): string {
  if (sec === null || sec === undefined || Number.isNaN(sec)) return '--:--:--'
  const s = Math.max(0, Math.floor(sec)) % 86400
  const hh = String(Math.floor(s / 3600)).padStart(2, '0')
  const mm = String(Math.floor((s % 3600) / 60)).padStart(2, '0')
  const ss = String(s % 60).padStart(2, '0')
  return `${hh}:${mm}:${ss}`
}

export function fmtSec(sec: number | null | undefined): string {
  if (sec === null || sec === undefined) return '—'
  return `${Math.floor(sec)}s`
}

export interface AlertTime {
  /** 列表里显示的 HH:MM:SS；两个时间字段都缺失时给「—」。 */
  text: string
  /** hover 提示：完整 sim_date + sim_unix。 */
  title: string
}

/**
 * 告警时间列：直接用告警自身的 sim_date / sim_unix。
 * 优先取 sim_date 末尾的时刻部分；sim_date 缺失时用 sim_unix 换算时刻，并在 title 里说明。
 */
export function alertTime(a: {
  sim_unix?: number | null
  sim_date?: string | null
}): AlertTime {
  const full = (a.sim_date ?? '').trim()
  const hasUnix = typeof a.sim_unix === 'number' && Number.isFinite(a.sim_unix)
  const m = /(\d{2}:\d{2}:\d{2})\s*$/.exec(full)
  if (m) {
    return {
      text: m[1],
      title: hasUnix ? `${full} · sim_unix ${a.sim_unix}` : full,
    }
  }
  if (hasUnix) {
    return {
      text: fmtClock(a.sim_unix as number),
      title: `sim_unix ${a.sim_unix}（后端本帧未下发 sim_date，时刻由 sim_unix 换算）`,
    }
  }
  return { text: '—', title: '后端未下发该告警的 sim_unix / sim_date' }
}

/** 告警码 → 中文名；找不到映射才回退原 code。 */
export function codeLabel(code: string): string {
  return ALERT_CODE_MAP[code]?.name ?? code
}

/** 物料 key → 中文物料名；找不到映射才回退原 key。 */
export function itemLabel(key: string): string {
  return ITEM_LABEL[key] ?? key
}

/** 金额展示：最多两位小数，整数不拖 .0。 */
export function fmtMoney(n: number | null | undefined): string {
  if (n === null || n === undefined || !Number.isFinite(n)) return '0'
  const v = Math.round(n * 100) / 100
  return Number.isInteger(v) ? String(v) : v.toFixed(2)
}

/** 带符号金额：正数 +¥N、负数 -¥N（扣款/补发流水用）。 */
export function fmtSignedMoney(n: number | null | undefined): string {
  const v = typeof n === 'number' && Number.isFinite(n) ? n : 0
  return `${v < 0 ? '-' : '+'}¥${fmtMoney(Math.abs(v))}`
}

export function clampText(s: string, n: number): string {
  return s.length > n ? s.slice(0, n) + '…' : s
}

export function bytesOf(obj: Record<string, number> | undefined): string {
  if (!obj) return '—'
  const parts = Object.entries(obj)
  if (parts.length === 0) return '空'
  return parts.map(([k, v]) => `${itemLabel(k)} ${v}`).join(' · ')
}
