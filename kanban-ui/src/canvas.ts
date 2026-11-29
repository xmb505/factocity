/**
 * ShapeZ 风格无人物流画布（Canvas2D 手绘）。
 * 只画：工站方块、BOM 流向、双缓冲账本、署名污染、丢件/负库存红灯。
 * 不画人、不画坐标、不读任何物理快照。
 */
import { FLOW, ITEM_COLOR, PREV_SHIFT_ID, STATION_META } from './flow'
import { EMPTY_LEVEL, bufTotal, isFinishedStation } from './severity'
import type { StationLevel } from './severity'
import type { StationFrame, WorkerMeta, WorkerRoster } from './types'
import { itemLabel } from './util'

export const CANVAS_W = 980
export const CANVAS_H = 700

const NODE_W = 176
const NODE_H = 182
const COL_X = [14, 208, 402, 596, 790]
const ROW0_Y = 16
const ROW1_Y = 252
const BRANCH_Y = 484
const LANE_Y = [214, 226, 238]
const MID_Y = NODE_H / 2

export interface Box {
  x: number
  y: number
  w: number
  h: number
}

export const NODE_BOX: Record<string, Box> = {
  ST01: { x: COL_X[0], y: ROW0_Y, w: NODE_W, h: NODE_H },
  ST02: { x: COL_X[1], y: ROW0_Y, w: NODE_W, h: NODE_H },
  ST03: { x: COL_X[2], y: ROW0_Y, w: NODE_W, h: NODE_H },
  ST04: { x: COL_X[3], y: ROW0_Y, w: NODE_W, h: NODE_H },
  ST05: { x: COL_X[4], y: ROW0_Y, w: NODE_W, h: NODE_H },
  // 折返：主线在第 6 站换行，视觉上从右往左流
  ST06: { x: COL_X[3], y: ROW1_Y, w: NODE_W, h: NODE_H },
  ST07: { x: COL_X[2], y: ROW1_Y, w: NODE_W, h: NODE_H },
  ST08: { x: COL_X[1], y: ROW1_Y, w: NODE_W, h: NODE_H },
  ST09: { x: COL_X[0], y: ROW1_Y, w: NODE_W, h: NODE_H },
  ST10: { x: COL_X[0], y: BRANCH_Y, w: NODE_W, h: NODE_H },
}

const KIND_COLOR: Record<string, string> = {
  warehouse: '#f59e0b',
  process: '#38bdf8',
  finished: '#22c55e',
  scrap: '#ef4444',
}

const FONT_MONO = 'ui-monospace, SFMono-Regular, Menlo, Consolas, monospace'
const FONT_UI =
  'system-ui, -apple-system, "PingFang SC", "Hiragino Sans GB", "Microsoft YaHei", sans-serif'

type Pt = [number, number]
type Dir = 'r' | 'l' | 'd' | 'u'

interface Routed {
  pts: Pt[]
  dir: Dir
  labelAt: Pt
  labelAlign: CanvasTextAlign
}

function routeEdge(kind: string, from: Box, to: Box, lane: number): Routed {
  const cy = (b: Box) => b.y + MID_Y
  switch (kind) {
    case 'h': {
      const rightward = to.x > from.x
      const y = cy(from)
      const pts: Pt[] = rightward
        ? [
            [from.x + from.w, y],
            [to.x, y],
          ]
        : [
            [from.x, y],
            [to.x + to.w, y],
          ]
      const labelAt: Pt = [(pts[0][0] + pts[1][0]) / 2, y - 7]
      return { pts, dir: rightward ? 'r' : 'l', labelAt, labelAlign: 'center' }
    }
    case 'wrap': {
      // ST05 右出 → 右边距下折 → 走廊 → ST06 顶部入
      const y0 = cy(from)
      const laneX = 974
      const corridorY = 246
      const pts: Pt[] = [
        [from.x + from.w, y0],
        [laneX, y0],
        [laneX, corridorY],
        [to.x + to.w / 2, corridorY],
        [to.x + to.w / 2, to.y],
      ]
      return {
        pts,
        dir: 'd',
        labelAt: [(laneX + to.x + to.w / 2) / 2, corridorY - 7],
        labelAlign: 'center',
      }
    }
    case 'supply': {
      const laneY = LANE_Y[Math.min(lane, LANE_Y.length - 1)]
      const sx = from.x + from.w / 2
      const tx = to.x + to.w / 2
      const below = to.y > from.y
      const pts: Pt[] = [
        [sx, from.y + from.h],
        [sx, laneY],
        [tx, laneY],
        [tx, below ? to.y : to.y + to.h],
      ]
      return {
        pts,
        dir: below ? 'd' : 'u',
        labelAt: [(sx + tx) / 2, laneY - 4],
        labelAlign: 'center',
      }
    }
    case 'branch-in': {
      const sx = from.x + from.w / 2
      const pts: Pt[] = [
        [sx, from.y + from.h],
        [sx, to.y],
      ]
      return { pts, dir: 'd', labelAt: [sx + 10, 478], labelAlign: 'left' }
    }
    default: {
      // branch-out：ST10 右侧 → 下方通道 → ST09 底部入
      const sx = from.x + from.w
      const pts: Pt[] = [
        [sx, from.y + 76],
        [sx + 18, from.y + 76],
        [sx + 18, 452],
        [to.x + 140, 452],
        [to.x + 140, to.y + to.h],
      ]
      return {
        pts,
        dir: 'u',
        labelAt: [sx + 20, 522],
        labelAlign: 'left',
      }
    }
  }
}

function roundRect(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number) {
  const rr = Math.min(r, w / 2, h / 2)
  ctx.beginPath()
  ctx.moveTo(x + rr, y)
  ctx.lineTo(x + w - rr, y)
  ctx.quadraticCurveTo(x + w, y, x + w, y + rr)
  ctx.lineTo(x + w, y + h - rr)
  ctx.quadraticCurveTo(x + w, y + h, x + w - rr, y + h)
  ctx.lineTo(x + rr, y + h)
  ctx.quadraticCurveTo(x, y + h, x, y + h - rr)
  ctx.lineTo(x, y + rr)
  ctx.quadraticCurveTo(x, y, x + rr, y)
  ctx.closePath()
}

function ellipsis(ctx: CanvasRenderingContext2D, text: string, maxW: number): string {
  if (ctx.measureText(text).width <= maxW) return text
  let t = text
  while (t.length > 1 && ctx.measureText(t + '…').width > maxW) t = t.slice(0, -1)
  return t + '…'
}

function composeNodes(stations: StationFrame[] | null): Map<string, StationFrame> {
  const m = new Map<string, StationFrame>()
  if (stations) for (const s of stations) m.set(s.station_id, s)
  for (const meta of STATION_META) {
    if (!m.has(meta.id)) {
      m.set(meta.id, {
        station_id: meta.id,
        name: meta.name,
        kind: meta.kind,
        deactivate_on_in: meta.id !== 'ST01' && meta.id !== 'ST10',
        in_cap: meta.id === 'ST09' ? 12 : meta.id === 'ST01' ? 99 : 6,
        out_cap: meta.id === 'ST01' ? 24 : meta.id === 'ST09' ? 99 : 6,
        in_buf: {},
        out_buf: {},
        lost: [],
        taint: [],
      })
    }
  }
  return m
}

export interface SceneView {
  stations: StationFrame[] | null
  selected: string | null
  hover: string | null
  /** 花名册（id → 姓名/岗位/头像）：画布署名大头照只从这里取，不猜姓名。 */
  workers?: WorkerRoster | null
  /** 工站 → 活跃告警条数（外层按告警列表统计，只用于底行提示，不描红） */
  stationAlerts: Map<string, number>
  /** 工站 → 严重等级（severity.ts 统一判定，画布只负责上色） */
  stationLevels: Map<string, StationLevel>
}

let gridPattern: CanvasPattern | null = null

function grid(ctx: CanvasRenderingContext2D): CanvasPattern | null {
  if (gridPattern) return gridPattern
  const c = document.createElement('canvas')
  c.width = 24
  c.height = 24
  const g = c.getContext('2d')
  if (!g) return null
  g.fillStyle = '#0f1620'
  g.fillRect(0, 0, 24, 24)
  g.fillStyle = '#1b2735'
  g.fillRect(0, 0, 1.4, 1.4)
  gridPattern = ctx.createPattern(c, 'repeat')
  return gridPattern
}

function drawArrowHead(ctx: CanvasRenderingContext2D, p: Pt, dir: Dir, color: string) {
  const s = 7
  ctx.fillStyle = color
  ctx.beginPath()
  if (dir === 'r') {
    ctx.moveTo(p[0], p[1])
    ctx.lineTo(p[0] - s, p[1] - s * 0.62)
    ctx.lineTo(p[0] - s, p[1] + s * 0.62)
  } else if (dir === 'l') {
    ctx.moveTo(p[0], p[1])
    ctx.lineTo(p[0] + s, p[1] - s * 0.62)
    ctx.lineTo(p[0] + s, p[1] + s * 0.62)
  } else if (dir === 'd') {
    ctx.moveTo(p[0], p[1])
    ctx.lineTo(p[0] - s * 0.62, p[1] - s)
    ctx.lineTo(p[0] + s * 0.62, p[1] - s)
  } else {
    ctx.moveTo(p[0], p[1])
    ctx.lineTo(p[0] - s * 0.62, p[1] + s)
    ctx.lineTo(p[0] + s * 0.62, p[1] + s)
  }
  ctx.closePath()
  ctx.fill()
}

export function drawScene(ctx: CanvasRenderingContext2D, view: SceneView, tMs: number) {
  const pulse = 0.5 + 0.5 * Math.sin(tMs / 300)
  const nodes = composeNodes(view.stations)

  // 背景 + 网格
  ctx.fillStyle = '#0f1620'
  ctx.fillRect(0, 0, CANVAS_W, CANVAS_H)
  const pat = grid(ctx)
  if (pat) {
    ctx.fillStyle = pat
    ctx.fillRect(0, 0, CANVAS_W, CANVAS_H)
  }

  // 分支分隔线
  ctx.save()
  ctx.setLineDash([6, 6])
  ctx.strokeStyle = '#243447'
  ctx.lineWidth = 1
  ctx.beginPath()
  ctx.moveTo(8, 470)
  ctx.lineTo(CANVAS_W - 8, 470)
  ctx.stroke()
  ctx.restore()
  ctx.font = `9.5px ${FONT_UI}`
  ctx.fillStyle = '#6f8499'
  ctx.textAlign = 'left'
  ctx.fillText('返修分支', 12, 464)

  // 连线
  for (const e of FLOW) {
    const a = NODE_BOX[e.from]
    const b = NODE_BOX[e.to]
    if (!a || !b) continue
    const r = routeEdge(e.kind, a, b, e.lane ?? 0)
    const color = ITEM_COLOR[e.item] || '#8b9cb0'
    ctx.save()
    ctx.strokeStyle = color
    ctx.globalAlpha = e.kind === 'supply' ? 0.55 : 0.8
    ctx.lineWidth = e.kind === 'supply' ? 1.6 : 2
    if (e.kind === 'supply') ctx.setLineDash([5, 4])
    ctx.beginPath()
    ctx.moveTo(r.pts[0][0], r.pts[0][1])
    for (let i = 1; i < r.pts.length; i++) ctx.lineTo(r.pts[i][0], r.pts[i][1])
    ctx.stroke()
    ctx.setLineDash([])
    const end = r.pts[r.pts.length - 1]
    drawArrowHead(ctx, end, r.dir, color)
    // 标签
    ctx.font = `9px ${FONT_MONO}`
    ctx.textAlign = r.labelAlign
    const tw = ctx.measureText(e.label).width
    const bx = r.labelAlign === 'center' ? r.labelAt[0] - tw / 2 : r.labelAt[0]
    ctx.globalAlpha = 0.95
    ctx.fillStyle = '#0f1620'
    ctx.fillRect(bx - 3, r.labelAt[1] - 9, tw + 6, 12)
    ctx.fillStyle = color
    ctx.fillText(e.label, r.labelAt[0], r.labelAt[1])
    ctx.restore()
  }

  // 节点
  for (const meta of STATION_META) {
    const st = nodes.get(meta.id)
    if (!st) continue
    drawNode(ctx, st, NODE_BOX[meta.id], {
      selected: view.selected === meta.id,
      hover: view.hover === meta.id,
      pulse,
      counts: view.stationAlerts,
      level: view.stationLevels.get(meta.id) ?? EMPTY_LEVEL,
      workers: view.workers ?? null,
    })
  }
}

interface NodeFlags {
  selected: boolean
  hover: boolean
  pulse: number
  counts: Map<string, number>
  level: StationLevel
  workers: WorkerRoster | null
}

interface Badge {
  text: string
  color: string
  pulse: boolean
}

/**
 * 卡片角标：
 *  - error 红角标（会脉冲）——负库存 / 升级丢件 / 错料；
 *  - warn 琥珀角标（不脉冲）——普通丢件、爆容；卡片底色、边框都不动。
 */
function badgeFor(ls: StationLevel): Badge | null {
  if (ls.level === 'error') {
    const text = ls.lost > 0 ? `丢 ${ls.lost}` : ls.negative ? '负库存' : ls.wrong > 0 ? '错料' : '严重'
    return { text, color: '#ef4444', pulse: true }
  }
  if (ls.level === 'warn') {
    if (ls.lost > 0) return { text: `丢 ${ls.lost}`, color: '#f59e0b', pulse: false }
    if (ls.over) return { text: '爆容', color: '#f59e0b', pulse: false }
  }
  return null
}

/**
 * 成品仓（kind === 'finished'）：绿色展示「累计成品入仓 N 件」，N 取 in_buf 合计。
 * 成品仓的 in_cap 只是仓库容量参考，累计入仓天然会超过它，所以这里不做任何爆容判定。
 */
function drawFinishedTotal(
  ctx: CanvasRenderingContext2D,
  total: number,
  x: number,
  y: number,
  w: number,
  p: number,
) {
  ctx.font = `9.5px ${FONT_UI}`
  ctx.fillStyle = '#7790a8'
  ctx.textAlign = 'left'
  ctx.fillText('累计成品入仓', x + p, y + 62)
  ctx.font = `700 12.5px ${FONT_MONO}`
  ctx.fillStyle = '#22c55e'
  ctx.textAlign = 'right'
  ctx.fillText(`${total} 件`, x + w - p, y + 63)
  ctx.textAlign = 'left'
}

/** 花名册头像缓存：同一张图只 new 一次，加载完成后随 rAF 下一帧自动上屏。 */
const avatarCache = new Map<string, HTMLImageElement | null>()

function avatarImage(file: string | null | undefined): HTMLImageElement | null {
  if (!file) return null
  const cached = avatarCache.get(file)
  if (cached !== undefined) return cached
  const img = new Image()
  img.decoding = 'async'
  img.src = `/raw/${file}`
  avatarCache.set(file, img)
  return img
}

function drawAvatar(
  ctx: CanvasRenderingContext2D,
  cx: number,
  cy: number,
  r: number,
  meta: WorkerMeta | undefined,
  isPrev: boolean,
) {
  ctx.save()
  ctx.beginPath()
  ctx.arc(cx, cy, r, 0, Math.PI * 2)
  ctx.closePath()
  ctx.clip()
  const img = isPrev ? null : avatarImage(meta?.avatar)
  if (img && img.complete && img.naturalWidth > 0) {
    // object-fit: cover + object-position: top —— 取原图顶部居中的正方形
    const s = Math.min(img.naturalWidth, img.naturalHeight)
    const sx = (img.naturalWidth - s) / 2
    ctx.drawImage(img, sx, 0, s, s, cx - r, cy - r, r * 2, r * 2)
  } else {
    ctx.fillStyle = isPrev ? '#1b2836' : '#2a3a4c'
    ctx.fillRect(cx - r, cy - r, r * 2, r * 2)
    const ch = isPrev ? '班' : (meta?.name || '?').slice(0, 1)
    ctx.fillStyle = isPrev ? '#7f95aa' : '#c3d4e2'
    ctx.font = `700 ${Math.max(7, r * 1.15)}px ${FONT_UI}`
    ctx.textAlign = 'center'
    ctx.textBaseline = 'middle'
    ctx.fillText(ch, cx, cy + 0.5)
  }
  ctx.restore()
  ctx.beginPath()
  ctx.arc(cx, cy, r, 0, Math.PI * 2)
  ctx.strokeStyle = isPrev ? '#3d556b' : '#33475c'
  ctx.lineWidth = 1
  if (isPrev) ctx.setLineDash([2, 2])
  ctx.stroke()
  ctx.setLineDash([])
  ctx.textAlign = 'left'
  ctx.textBaseline = 'alphabetic'
}

function drawNode(ctx: CanvasRenderingContext2D, st: StationFrame, box: Box, flags: NodeFlags) {
  const { x, y, w, h } = box
  const ls = flags.level
  // 成品仓判定直接看工站自身（kind 优先，缺 kind 时 id 兜底），降级首帧也不走错口径
  const finished = isFinishedStation(st)
  const accent = KIND_COLOR[st.kind] || '#38bdf8'

  ctx.save()
  // 卡片
  roundRect(ctx, x, y, w, h, 13)
  ctx.fillStyle = flags.selected ? '#1b2a3a' : '#16212e'
  ctx.shadowColor = 'rgba(0,0,0,0.45)'
  ctx.shadowBlur = 12
  ctx.shadowOffsetY = 3
  ctx.fill()
  ctx.shadowColor = 'transparent'
  ctx.shadowBlur = 0
  ctx.shadowOffsetY = 0

  // 边框：只有红级（error）才描红 + 脉冲；warn 不改边框，卡片保持正常底色
  if (ls.level === 'error') {
    ctx.strokeStyle = `rgba(248,113,113,${0.45 + 0.55 * flags.pulse})`
    ctx.lineWidth = 2.6
    ctx.shadowColor = `rgba(239,68,68,${0.5 * flags.pulse})`
    ctx.shadowBlur = 16
  } else if (flags.selected) {
    ctx.strokeStyle = '#4fd1c5'
    ctx.lineWidth = 2.4
    ctx.shadowColor = 'rgba(79,209,197,0.5)'
    ctx.shadowBlur = 14
  } else if (flags.hover) {
    ctx.strokeStyle = '#4a6178'
    ctx.lineWidth = 2
  } else {
    ctx.strokeStyle = '#2b3c4f'
    ctx.lineWidth = 1.6
  }
  roundRect(ctx, x, y, w, h, 13)
  ctx.stroke()
  ctx.restore()

  const p = 12
  // 工站色点 + id
  roundRect(ctx, x + p, y + p - 1, 9, 9, 3)
  ctx.fillStyle = accent
  ctx.fill()

  ctx.textBaseline = 'alphabetic'
  ctx.textAlign = 'left'
  ctx.font = `700 13px ${FONT_MONO}`
  ctx.fillStyle = '#e2edf7'
  ctx.fillText(st.station_id, x + p + 15, y + p + 8)

  // 角标：红=严重（负库存/升级丢件/错料），琥珀=普通丢件/爆容
  const badge = badgeFor(ls)
  if (badge) {
    ctx.font = `700 9.5px ${FONT_MONO}`
    const tw = ctx.measureText(badge.text).width
    roundRect(ctx, x + w - p - tw - 12, y + p - 2, tw + 12, 16, 8)
    ctx.globalAlpha = badge.pulse ? 0.72 + 0.28 * flags.pulse : 1
    ctx.fillStyle = badge.color
    ctx.fill()
    ctx.globalAlpha = 1
    ctx.fillStyle = '#fff'
    ctx.fillText(badge.text, x + w - p - tw - 6, y + p + 9)
  }

  // 站名
  ctx.font = `11px ${FONT_UI}`
  ctx.fillStyle = '#8ea6bd'
  ctx.fillText(ellipsis(ctx, st.name, w - p * 2), x + p, y + p + 26)

  // 分隔
  ctx.strokeStyle = '#22303f'
  ctx.lineWidth = 1
  ctx.beginPath()
  ctx.moveTo(x + p, y + 45)
  ctx.lineTo(x + w - p, y + 45)
  ctx.stroke()

  const barX = x + p + 18
  const barW = w - p * 2 - 18 - 44

  // 负库存 → 红；爆容 → 琥珀（只是数字/条变色，卡面不描红）
  const drawBuf = (
    labelText: string,
    buf: Record<string, number> | undefined,
    cap: number,
    labelY: number,
    judgeOver: boolean,
  ) => {
    const sum = bufTotal(buf)
    const neg = sum < 0
    const over = judgeOver && sum > cap
    ctx.font = `9.5px ${FONT_UI}`
    ctx.fillStyle = '#7790a8'
    ctx.textAlign = 'left'
    ctx.fillText(labelText, x + p, labelY)

    // 容量条
    roundRect(ctx, barX, labelY - 8, barW, 7, 3.5)
    ctx.fillStyle = '#1f2c3b'
    ctx.fill()
    const ratio = cap > 0 ? Math.min(1, Math.max(0, sum / cap)) : 0
    if (ratio > 0) {
      roundRect(ctx, barX, labelY - 8, Math.max(3, barW * ratio), 7, 3.5)
      ctx.fillStyle = neg ? '#ef4444' : over ? '#f59e0b' : accent
      ctx.globalAlpha = 0.85
      ctx.fill()
      ctx.globalAlpha = 1
    }

    ctx.font = `9.5px ${FONT_MONO}`
    ctx.fillStyle = neg ? '#f87171' : over ? '#fbbf24' : '#b8cbdd'
    ctx.textAlign = 'right'
    ctx.fillText(`${sum}/${cap}`, x + w - p, labelY)
    ctx.textAlign = 'left'
  }

  if (finished) {
    // 成品仓（ST09）：不按 in_cap 判爆容，只展示累计入仓件数
    drawFinishedTotal(ctx, bufTotal(st.in_buf), x, y, w, p)
  } else {
    drawBuf('入', st.in_buf, st.in_cap, y + 62, true)
  }
  drawBuf('出', st.out_buf, st.out_cap, y + 92, true)

  // 品类明细
  const typeLine = (buf: Record<string, number> | undefined, baseline: number) => {
    const parts = Object.entries(buf || {})
    if (parts.length === 0) {
      ctx.font = `9.5px ${FONT_MONO}`
      ctx.fillStyle = '#4d6274'
      ctx.fillText('—', x + p, baseline)
      return
    }
    const neg = parts.some(([, v]) => v < 0)
    ctx.font = `9.5px ${FONT_MONO}`
    ctx.fillStyle = neg ? '#f87171' : '#94aabd'
    const txt = parts
      .slice(0, 2)
      .map(([k, v]) => `${itemLabel(k)} ${v}`)
      .join(' · ')
    const extra = parts.length > 2 ? ` +${parts.length - 2}` : ''
    ctx.fillText(ellipsis(ctx, txt + extra, w - p * 2), x + p, baseline)
  }
  if (!finished) typeLine(st.in_buf, y + 76)
  typeLine(st.out_buf, y + 106)

  // 署名污染
  ctx.strokeStyle = '#22303f'
  ctx.beginPath()
  ctx.moveTo(x + p, y + 116)
  ctx.lineTo(x + w - p, y + 116)
  ctx.stroke()

  ctx.font = `9.5px ${FONT_UI}`
  ctx.fillStyle = '#7790a8'
  ctx.fillText('署名', x + p, y + 133)

  const workers: string[] = []
  for (const pool of st.taint || []) {
    for (const wid of pool.workers) if (!workers.includes(wid)) workers.push(wid)
  }
  if (workers.length === 0) {
    ctx.font = `9.5px ${FONT_UI}`
    ctx.fillStyle = '#4d6274'
    ctx.fillText('无署名', x + p + 26, y + 133)
  } else {
    // canvas 里画不了 DOM：直接裁圆画花名册大头照（同 DOM 的 cover + top 对齐）。
    // 同屏最多 3 个，余量折成「+N」；头像下挂姓名（最多 3 字），未知工号原样显示，不编造。
    const AV_R = 6.5
    const SLOT = 34
    const cx0 = x + p + 26
    let drawn = 0
    for (const wid of workers) {
      if (drawn >= 3) break
      const meta: WorkerMeta | undefined = flags.workers?.[wid] ?? undefined
      const isPrev = wid === PREV_SHIFT_ID
      const name = isPrev ? '上一班' : meta?.name ?? wid
      const cx = cx0 + drawn * SLOT
      if (cx + SLOT > x + w - p + 6) break
      drawAvatar(ctx, cx + AV_R, y + 128, AV_R, meta, isPrev)
      ctx.font = `9px ${FONT_UI}`
      ctx.fillStyle = isPrev ? '#7f95aa' : '#94aabd'
      ctx.textAlign = 'left'
      ctx.fillText(ellipsis(ctx, name, SLOT - 4), cx, y + 146)
      drawn += 1
    }
    const rest = workers.length - drawn
    if (rest > 0) {
      ctx.font = `9px ${FONT_MONO}`
      ctx.fillStyle = '#7790a8'
      ctx.textAlign = 'left'
      ctx.fillText(`+${rest}`, Math.min(cx0 + drawn * SLOT, x + w - p - 16), y + 133)
    }
  }

  // 底部状态行：颜色跟最高等级走，文案列出全部原因
  const stationAlerts = flags.counts.get(st.station_id) ?? 0
  ctx.font = `9.5px ${FONT_UI}`
  if (ls.reasons.length > 0) {
    ctx.fillStyle = ls.level === 'error' ? '#f87171' : '#f59e0b'
    ctx.fillText(ellipsis(ctx, ls.reasons.join(' · '), w - p * 2), x + p, y + 158)
  } else if (stationAlerts > 0) {
    ctx.fillStyle = '#eab308'
    ctx.fillText(`工站告警 ${stationAlerts} 条（详见右侧）`, x + p, y + 158)
  } else {
    ctx.fillStyle = '#4d6274'
    ctx.fillText('在途正常', x + p, y + 158)
  }
}

export function hitTest(px: number, py: number): string | null {
  for (const id in NODE_BOX) {
    const b = NODE_BOX[id]
    if (px >= b.x && px <= b.x + b.w && py >= b.y && py <= b.y + b.h) return id
  }
  return null
}
