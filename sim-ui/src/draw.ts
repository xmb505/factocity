import type { Frame, Snapshot, Station, StationState, Worker } from './types'
import { FLOWS, GRID, PATROLS, STATION_RECTS, ZONES } from './layout'
import { nearestStationId, unscannedOf } from './simFlags'

export const CELL = 26
export const MIN_ZOOM = 0.5
export const MAX_ZOOM = 4

export interface View {
  zoom: number
  panX: number
  panY: number
}

export interface Hit {
  id: string
  x: number
  y: number
  r: number
  /** 命中类型：工人可选中；灭火器/携带物只做悬停提示，不改变焦点卡的选中语义 */
  kind?: 'worker' | 'ext' | 'carry'
  /** 灭火器悬停标签（id + name + 今日点检状态） */
  label?: string
}

export interface DrawParams {
  ctx: CanvasRenderingContext2D
  cssW: number
  cssH: number
  dpr: number
  view: View
  prev: Frame | null
  cur: Frame | null
  alpha: number
  avatars: Map<string, HTMLImageElement>
  selectedId: string | null
  hoverId: string | null
}

const STATE_STYLE: Record<
  StationState,
  { fill: string; stroke: string; chip: string; label: string }
> = {
  RUNNING: { fill: 'rgba(34,197,94,0.15)', stroke: '#16a34a', chip: '#16a34a', label: '运行' },
  STARVED: { fill: 'rgba(234,179,8,0.18)', stroke: '#ca8a04', chip: '#ca8a04', label: '缺料' },
  BLOCKED: { fill: 'rgba(249,115,22,0.18)', stroke: '#ea580c', chip: '#ea580c', label: '堵料' },
  UNATTENDED: { fill: 'rgba(148,163,184,0.22)', stroke: '#64748b', chip: '#64748b', label: '无人' },
  FAULT: { fill: 'rgba(239,68,68,0.20)', stroke: '#dc2626', chip: '#dc2626', label: '故障' },
  IDLE: { fill: 'rgba(203,213,225,0.28)', stroke: '#94a3b8', chip: '#94a3b8', label: '待机' },
  // WP-2：后端熔断/拿不到 SN 的窗口，工站对外显示「离线」
  WAITING_LABEL: { fill: 'rgba(239,68,68,0.14)', stroke: '#dc2626', chip: '#dc2626', label: '离线' },
}

/** 料号配色：前端按 type 上色，未知料号走灰 */
const PART_COLOR: Record<string, string> = {
  shell: '#2563eb',
  pcb: '#16a34a',
  shell_ok: '#0ea5e9',
  board: '#0d9488',
  fw: '#7c3aed',
  tested: '#ca8a04',
  adapter: '#f97316',
  kit: '#db2777',
  boxed: '#78716c',
  router: '#111827',
}

/**
 * 携带物：料号 → 中文名。快照只给英文料号（shell / adapter / box …），
 * 未知料号原样显示，不猜、不编造。
 */
const ITEM_CN: Record<string, string> = {
  shell: '外壳',
  shell_raw: '外壳毛坯',
  shell_ok: '外壳成品',
  pcb: '主板',
  board: '主板',
  adapter: '电源适配器',
  box: '彩盒',
  fw: '固件',
  tested: '整机（已测）',
  kit: '套件',
  router: '整机',
  router_bare: '整机（裸机）',
  router_fw: '整机（已刷）',
  router_tested: '整机（已测）',
  router_kit: '整机套件',
  router_packed: '整机（已装）',
}

/** 携带物配色：沿用现有料号配色（PART_COLOR），站内料号补近似主色，未知料号按名字稳定 hash 取色 */
const ITEM_COLOR: Record<string, string> = {
  ...PART_COLOR,
  box: '#78716c',
  shell_raw: '#60a5fa',
  router_bare: '#334155',
  router_fw: '#6d28d9',
  router_tested: '#a16207',
  router_kit: '#be185d',
  router_packed: '#57534e',
}

/** 未知料号的备选色（按料号名字稳定 hash 取，不用随机数） */
const HASH_COLORS = ['#2563eb', '#16a34a', '#0ea5e9', '#7c3aed', '#ca8a04', '#f97316', '#db2777', '#0d9488']

function stableHash(s: string) {
  let h = 0
  for (let i = 0; i < s.length; i++) h = (h * 31 + s.charCodeAt(i)) | 0
  return Math.abs(h)
}

export function itemColor(item: string) {
  return ITEM_COLOR[item] ?? HASH_COLORS[stableHash(item) % HASH_COLORS.length]
}

export function itemName(item: string) {
  return ITEM_CN[item] ?? item
}

/** 送料目的地：优先取工人自己的 station 字段；没有就找「这人在搬」的转料任务的 to。取不到返回 null。 */
function carryDest(w: Worker, snap: Snapshot): string | null {
  if (w.station) return w.station
  const part = (snap.parts ?? []).find((pt) => pt.carrier === w.id)
  return part?.to ?? null
}

const INTENT_RING: Record<string, string> = {
  work: '#16a34a',
  carry: '#0891b2',
  slack: '#f59e0b',
  smoke: '#8b5cf6',
  toilet: '#8b5cf6',
  meeting: '#0ea5e9',
  lunch: '#14b8a6',
  off_shift: '#94a3b8',
  absent: '#94a3b8',
}

const ROLE_BADGE: Record<string, { txt: string; color: string }> = {
  lead: { txt: '班', color: '#e11d48' },
  safety: { txt: '安', color: '#0891b2' },
  mediator: { txt: '和', color: '#7c3aed' },
  mentor: { txt: '师', color: '#0f766e' },
  intern: { txt: '实', color: '#d97706' },
}

/** 扫码光束配色（淡蓝，WP-4 视觉层） */
const SCAN_RGB = '96,165,250'

/** 视野扇形 / 巡逻线共用配色（lead 黄，其余天蓝） */
const FOV_RGB: Record<string, string> = { lead: '250,204,21', safety: '56,189,248' }

/** 巡逻线标签文字色（白底上可读的深色版本） */
const PATROL_INK: Record<string, string> = { lead: '#a16207', safety: '#0369a1' }

export function workerLabel(intent?: string) {
  switch (intent) {
    case 'work':
      return '在岗作业'
    case 'slack':
      return '摸鱼'
    case 'smoke':
      return '抽烟'
    case 'toilet':
      return '离岗'
    case 'meeting':
      return '开会'
    case 'lunch':
      return '午休'
    case 'off_shift':
      return '下班'
    case 'absent':
      return '缺勤'
    default:
      return '未知'
  }
}

function rr(ctx: CanvasRenderingContext2D, x: number, y: number, w: number, h: number, r: number) {
  const rad = Math.min(r, w / 2, h / 2)
  ctx.beginPath()
  ctx.moveTo(x + rad, y)
  ctx.arcTo(x + w, y, x + w, y + h, rad)
  ctx.arcTo(x + w, y + h, x, y + h, rad)
  ctx.arcTo(x, y + h, x, y, rad)
  ctx.arcTo(x, y, x + w, y, rad)
  ctx.closePath()
}

function measureText(ctx: CanvasRenderingContext2D, text: string, font: string) {
  ctx.font = font
  return ctx.measureText(text).width
}

function ellipsis(ctx: CanvasRenderingContext2D, text: string, font: string, maxW: number) {
  ctx.font = font
  if (ctx.measureText(text).width <= maxW) return text
  let s = text
  while (s.length > 1 && ctx.measureText(s + '…').width > maxW) s = s.slice(0, -1)
  return s + '…'
}

function clamp(v: number, lo: number, hi: number) {
  return Math.min(hi, Math.max(lo, v))
}

type Rect = { x: number; y: number; w: number; h: number }

function hitRect(a: Rect, b: Rect) {
  return a.x < b.x + b.w && a.x + a.w > b.x && a.y < b.y + b.h && a.y + a.h > b.y
}

function circleRectHit(cx: number, cy: number, r: number, rect: Rect) {
  const nx = clamp(cx, rect.x, rect.x + rect.w)
  const ny = clamp(cy, rect.y, rect.y + rect.h)
  return (cx - nx) * (cx - nx) + (cy - ny) * (cy - ny) < r * r
}

/** 矩形中心（格坐标） */
function rectCenter(rect: [number, number, number, number]): [number, number] {
  return [rect[0] + rect[2] / 2, rect[1] + rect[3] / 2]
}

/**
 * 从矩形中心朝 (tx,ty) 射出，返回矩形边界上的点（格坐标）。
 * margin 让点落在边框外一点点，箭头从出料侧「末尾」出发。
 */
function rectEdge(
  rect: [number, number, number, number],
  tx: number,
  ty: number,
  margin = 0,
): [number, number] {
  const [cx, cy] = rectCenter(rect)
  const dx = tx - cx
  const dy = ty - cy
  if (dx === 0 && dy === 0) return [cx, cy]
  const sx = dx !== 0 ? (rect[2] / 2 + margin) / Math.abs(dx) : Infinity
  const sy = dy !== 0 ? (rect[3] / 2 + margin) / Math.abs(dy) : Infinity
  const t = Math.min(sx, sy)
  return [cx + dx * t, cy + dy * t]
}

/** 三角箭头（屏幕坐标，指向 (x,y) 的入射方向） */
function arrowHead(
  ctx: CanvasRenderingContext2D,
  x: number,
  y: number,
  angle: number,
  size: number,
  color: string,
) {
  ctx.beginPath()
  ctx.moveTo(x, y)
  ctx.lineTo(x - Math.cos(angle - 0.42) * size, y - Math.sin(angle - 0.42) * size)
  ctx.lineTo(x - Math.cos(angle + 0.42) * size, y - Math.sin(angle + 0.42) * size)
  ctx.closePath()
  ctx.fillStyle = color
  ctx.fill()
}

/** 线性插值两帧之间的工人位置 */
function interpolate(prev: Snapshot | null, cur: Snapshot, alpha: number): Worker[] {
  const a = Math.min(1, Math.max(0, alpha))
  if (!prev) return cur.workers
  const old = new Map<string, Worker>()
  for (const w of prev.workers) old.set(w.id, w)
  return cur.workers.map((w) => {
    const p = old.get(w.id)
    if (!p || !Array.isArray(p.pos)) return w
    const x = p.pos[0] + (w.pos[0] - p.pos[0]) * a
    const y = p.pos[1] + (w.pos[1] - p.pos[1]) * a
    // 朝向插值（处理 ±180 跨界）
    let f = w.facing ?? 0
    if (typeof p.facing === 'number' && typeof w.facing === 'number') {
      let d = w.facing - p.facing
      while (d > 180) d -= 360
      while (d < -180) d += 360
      f = p.facing + d * a
    }
    return { ...w, pos: [x, y] as [number, number], facing: f }
  })
}

export function drawBoard(p: DrawParams): Hit[] {
  const { ctx, cssW, cssH, dpr, view, cur, alpha, avatars, selectedId, hoverId } = p
  const zoom = view.zoom
  const hits: Hit[] = []

  ctx.setTransform(1, 0, 0, 1, 0, 0)
  ctx.clearRect(0, 0, cssW * dpr, cssH * dpr)
  // 底色（厂区外）
  ctx.fillStyle = '#e9eef5'
  ctx.fillRect(0, 0, cssW * dpr, cssH * dpr)

  const sx = (gx: number) => gx * CELL * zoom + view.panX
  const sy = (gy: number) => gy * CELL * zoom + view.panY

  // ── 地面 + 网格（设备像素对齐，缩放不糊） ──────────────
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
  ctx.fillStyle = '#fbfdff'
  ctx.fillRect(sx(0), sy(0), GRID.w * CELL * zoom, GRID.h * CELL * zoom)

  const snapX = (v: number) => (Math.round(v * dpr) + 0.5) / dpr
  const snapY = (v: number) => (Math.round(v * dpr) + 0.5) / dpr
  ctx.lineWidth = 1 / dpr
  const x0 = sx(0)
  const x1 = sx(GRID.w)
  const y0 = sy(0)
  const y1 = sy(GRID.h)

  ctx.beginPath()
  for (let i = 0; i <= GRID.w; i++) {
    const X = snapX(sx(i))
    ctx.moveTo(X, y0)
    ctx.lineTo(X, y1)
  }
  for (let j = 0; j <= GRID.h; j++) {
    const Y = snapY(sy(j))
    ctx.moveTo(x0, Y)
    ctx.lineTo(x1, Y)
  }
  ctx.strokeStyle = '#e5ebf3'
  ctx.stroke()

  // 每 5 格加重
  ctx.beginPath()
  for (let i = 0; i <= GRID.w; i += 5) {
    const X = snapX(sx(i))
    ctx.moveTo(X, y0)
    ctx.lineTo(X, y1)
  }
  for (let j = 0; j <= GRID.h; j += 5) {
    const Y = snapY(sy(j))
    ctx.moveTo(x0, Y)
    ctx.lineTo(x1, Y)
  }
  ctx.strokeStyle = '#cbd5e1'
  ctx.stroke()

  // 厂区边框
  ctx.lineWidth = 1.6 / dpr
  ctx.strokeStyle = '#94a3b8'
  ctx.strokeRect(snapX(x0), snapY(y0), Math.round((x1 - x0) * dpr) / dpr, Math.round((y1 - y0) * dpr) / dpr)

  if (!cur) return hits
  const snap = cur.snap

  // ── 世界坐标系（1 单位 = 1 格 × CELL 像素） ────────────
  ctx.setTransform(dpr * zoom, 0, 0, dpr * zoom, dpr * view.panX, dpr * view.panY)
  ctx.textBaseline = 'alphabetic'

  // 区域（早会区/厕所/吸烟室…）
  for (const z of ZONES) {
    const [gx, gy, gw, gh] = z.rect
    const X = gx * CELL
    const Y = gy * CELL
    const W = gw * CELL
    const H = gh * CELL
    ctx.fillStyle = z.outside ? 'rgba(148,163,184,0.10)' : 'rgba(56,189,248,0.07)'
    rr(ctx, X, Y, W, H, 6 * Math.max(0.6, zoom * 0.6))
    ctx.fill()
    ctx.setLineDash([4, 3])
    ctx.lineWidth = 1 / zoom
    ctx.strokeStyle = z.outside ? '#b6c2d1' : '#bae6fd'
    ctx.stroke()
    ctx.setLineDash([])
    ctx.font = '500 10px "Noto Sans SC", system-ui, sans-serif'
    ctx.fillStyle = z.outside ? '#94a3b8' : '#7dd3fc'
    ctx.fillText(z.name, X + 4, Y + 12)
  }

  // 工站
  for (const st of snap.stations) {
    const def = STATION_RECTS[st.id]
    const rect = def?.rect ?? null
    if (!rect) continue
    const [gx, gy, gw, gh] = rect
    const X = gx * CELL
    const Y = gy * CELL
    const W = gw * CELL
    const H = gh * CELL
    const style = STATE_STYLE[st.state] ?? STATE_STYLE.IDLE

    ctx.save()
    rr(ctx, X + 2, Y + 2, W - 4, H - 4, 7)
    ctx.fillStyle = style.fill
    ctx.fill()

    // FAULT 斜纹
    if (st.state === 'FAULT') {
      ctx.save()
      rr(ctx, X + 2, Y + 2, W - 4, H - 4, 7)
      ctx.clip()
      ctx.strokeStyle = 'rgba(239,68,68,0.22)'
      ctx.lineWidth = 2 / Math.max(0.7, zoom)
      for (let k = -H; k < W; k += 14) {
        ctx.beginPath()
        ctx.moveTo(X + k, Y + H)
        ctx.lineTo(X + k + H, Y)
        ctx.stroke()
      }
      ctx.restore()
    }

    ctx.lineWidth = (st.state === 'RUNNING' ? 2 : 1.6) / Math.max(0.75, zoom)
    ctx.strokeStyle = style.stroke
    if (st.state === 'UNATTENDED') ctx.setLineDash([6, 4])
    ctx.stroke()
    ctx.setLineDash([])
    ctx.restore()

    const pad = 7
    const nameFontBase = '600 11px "Noto Sans SC", system-ui, sans-serif'
    const badgeFont = '600 9px "Noto Sans SC", system-ui, sans-serif'
    const autoFont = '500 8.5px "Noto Sans SC", system-ui, sans-serif'
    const badgeH = 13
    const innerW = Math.max(0, W - pad * 2)

    // 右上角独立状态徽标（绝不与入/出行同排）
    const statusTxt = style.label
    ctx.font = badgeFont
    let statusW = Math.round(ctx.measureText(statusTxt).width) + 10
    statusW = Math.min(statusW, innerW)
    const showStatus = statusW >= 16
    const badgeTop = Y + 6

    if (showStatus) {
      rr(ctx, X + W - pad - statusW, badgeTop, statusW, badgeH, 4)
      ctx.fillStyle = style.chip
      ctx.fill()
      ctx.font = badgeFont
      ctx.fillStyle = '#fff'
      ctx.textAlign = 'center'
      ctx.fillText(statusTxt, X + W - pad - statusW / 2, badgeTop + 10)
      ctx.textAlign = 'left'
    }

    // 「自动」徽标紧随状态徽标左侧，宽度不够就隐藏
    if (st.auto) {
      ctx.font = autoFont
      const autoW = Math.round(ctx.measureText('自动').width) + 8
      const autoRight = X + W - pad - (showStatus ? statusW + 4 : 0)
      if (autoRight - autoW >= X + pad + 2) {
        rr(ctx, autoRight - autoW, badgeTop, autoW, badgeH, 3)
        ctx.fillStyle = 'rgba(255,255,255,0.9)'
        ctx.fill()
        ctx.fillStyle = '#64748b'
        ctx.textAlign = 'center'
        ctx.fillText('自动', autoRight - autoW / 2, badgeTop + 10)
        ctx.textAlign = 'left'
      }
    }

    // WP-6：当日开工点检标记，挂左上角，不抢右侧「运行/缺料」状态灯
    if (st.inspected_today === false) {
      const inspFont = '600 8px "Noto Sans SC", system-ui, sans-serif'
      const txt = '未检'
      ctx.font = inspFont
      const chipW = Math.ceil(ctx.measureText(txt).width) + 9
      const chipH = 12
      const zoomGuard = Math.max(0.75, zoom)
      rr(ctx, X + pad, badgeTop, chipW, chipH, 3)
      ctx.fillStyle = 'rgba(255,255,255,0.94)'
      ctx.fill()
      ctx.strokeStyle = '#cbd5e1'
      ctx.lineWidth = 1 / zoomGuard
      ctx.setLineDash([3 / zoomGuard, 2 / zoomGuard])
      ctx.stroke()
      ctx.setLineDash([])
      ctx.fillStyle = '#94a3b8'
      ctx.textAlign = 'center'
      ctx.fillText(txt, X + pad + chipW / 2, badgeTop + 9)
      ctx.textAlign = 'left'
    } else if (st.inspected_today === true) {
      // 已点检：左上角小绿勾（无文字，弱提示）
      const cx0 = X + pad + 4
      const cy0 = badgeTop + 5
      ctx.beginPath()
      ctx.arc(cx0, cy0, 4.2, 0, Math.PI * 2)
      ctx.fillStyle = '#16a34a'
      ctx.fill()
      ctx.fillStyle = '#fff'
      ctx.font = '700 6.5px "Noto Sans SC", system-ui, sans-serif'
      ctx.textAlign = 'center'
      ctx.textBaseline = 'middle'
      ctx.fillText('✓', cx0, cy0 + 0.5)
      ctx.textAlign = 'left'
      ctx.textBaseline = 'alphabetic'
    }

    // 站名：徽标单独一行，站名整行可用；过长先缩字号再省略
    let nameFont = nameFontBase
    let nameTxt = st.name
    ctx.font = nameFont
    if (ctx.measureText(st.name).width > innerW) {
      for (let fs = 10.5; fs >= 8.5; fs -= 0.5) {
        const f = `600 ${fs}px "Noto Sans SC", system-ui, sans-serif`
        ctx.font = f
        if (ctx.measureText(st.name).width <= innerW) {
          nameFont = f
          break
        }
        if (fs <= 8.5) nameFont = f
      }
      ctx.font = nameFont
      if (ctx.measureText(st.name).width > innerW) {
        nameTxt = ellipsis(ctx, st.name, nameFont, innerW)
      }
    }
    ctx.font = nameFont
    ctx.fillStyle = '#0f172a'
    if (innerW >= 20) ctx.fillText(nameTxt, X + pad, Y + 31)

    // 入/出：左右两列，窄工位降字号 + 各自省略，永不越界
    const inTxt = `入 ${st.in ?? 0}/${st.in_cap ?? '-'}`
    const outTxt = `出 ${st.out ?? 0}/${st.out_cap ?? '-'}`
    const ioY = Y + 46
    let ioFont = '500 9px "Noto Sans SC", system-ui, sans-serif'
    const gap = Math.min(10, innerW * 0.12)
    ctx.font = ioFont
    let wi = ctx.measureText(inTxt).width
    let wo = ctx.measureText(outTxt).width
    if (wi + wo + gap > innerW) {
      ioFont = '500 8px "Noto Sans SC", system-ui, sans-serif'
      ctx.font = ioFont
      wi = ctx.measureText(inTxt).width
      wo = ctx.measureText(outTxt).width
    }
    const half = Math.max(0, (innerW - gap) / 2)
    ctx.font = ioFont
    ctx.fillStyle = '#475569'
    ctx.textAlign = 'left'
    ctx.fillText(ellipsis(ctx, inTxt, ioFont, half), X + pad, ioY)
    ctx.textAlign = 'right'
    ctx.fillText(ellipsis(ctx, outTxt, ioFont, half), X + W - pad, ioY)
    ctx.textAlign = 'left'

    // 进度条
    const barY = Y + H - 10
    const barW = W - pad * 2
    rr(ctx, X + pad, barY, barW, 4, 2)
    ctx.fillStyle = 'rgba(255,255,255,0.9)'
    ctx.fill()
    const pr = Math.max(0, Math.min(1, st.progress ?? 0))
    if (pr > 0.01) {
      rr(ctx, X + pad, barY, Math.max(2, barW * pr), 4, 2)
      ctx.fillStyle = style.stroke
      ctx.fill()
    }
  }

  // ── WP-4 视觉层 B：工站右上角「未扫码堆积」角标（正常琥珀「待扫 N」，离线红色「离线堵 N」）──
  // 只吃模拟器快照的 unscanned_out（WP-3 扩展）；旧快照没有该字段就不画，不拿输出缓冲冒充。
  {
    const minZoom = Math.max(0.7, zoom)
    for (const st of snap.stations) {
      const def = STATION_RECTS[st.id]
      const n = unscannedOf(st)
      if (!def || n === null || n <= 0) continue
      const [gx, gy, gw] = def.rect
      const X = gx * CELL
      const Y = gy * CELL
      const W = gw * CELL
      const offline = st.state === 'WAITING_LABEL'
      const numTxt = n > 99 ? '99+' : String(n)
      const txt = offline ? `离线堵 ${numTxt}` : `待扫 ${numTxt}`
      const bh = 15 / minZoom
      const padX = 5 / minZoom
      ctx.font = `700 ${9.5 / minZoom}px "Noto Sans SC", system-ui, sans-serif`
      const bw = Math.max(bh, ctx.measureText(txt).width + padX * 2)
      const bx = X + W - bw + 2 / minZoom
      const by = Y - bh * 0.85
      rr(ctx, bx, by, bw, bh, 4 / minZoom)
      ctx.fillStyle = offline ? '#dc2626' : '#d97706'
      ctx.fill()
      ctx.strokeStyle = 'rgba(255,255,255,0.95)'
      ctx.lineWidth = 1.2 / minZoom
      ctx.stroke()
      ctx.fillStyle = '#fff'
      ctx.textAlign = 'center'
      ctx.textBaseline = 'middle'
      ctx.fillText(txt, bx + bw / 2, by + bh / 2 + 0.5 / minZoom)
      ctx.textAlign = 'left'
      ctx.textBaseline = 'alphabetic'
    }
  }

  // ── 零件（转料中/等待搬运）：小方块，搬运中的带白圈提示 ──
  for (const pt of (cur.snap as any).parts ?? []) {
    const [gx, gy] = pt.pos as [number, number]
    const X = gx * CELL
    const Y = gy * CELL
    const s = 7
    const carried = pt.phase === 'toDst'
    ctx.fillStyle = PART_COLOR[(pt.type as string)] ?? '#94a3b8'
    ctx.strokeStyle = carried ? 'rgba(255,255,255,0.95)' : 'rgba(15,23,42,0.35)'
    ctx.lineWidth = carried ? 1.6 / zoom : 1 / zoom
    rr(ctx, X - s / 2, Y - s / 2, s, s, 1.6)
    ctx.fill()
    ctx.stroke()
  }

  // 世界坐标系内的坐标换算：格 → 像素（zoom/pan 已由 setTransform 处理，这里只能乘 CELL）
  const wx = (g: number) => g * CELL
  const wy = (g: number) => g * CELL

  // ── 工位间零件流向（左右/上下最近的出料侧 → 入料侧）────
  for (const f of FLOWS) {
    const A = STATION_RECTS[f.from]
    const B = STATION_RECTS[f.to]
    if (!A || !B) continue
    const ac = rectCenter(A.rect)
    const bc = rectCenter(B.rect)

    if (f.rework) {
      // 逆向返修：从 ST06 底部向下绕到 ST10 底部，虚线 + 逆箭头，走站行下方走廊
      const x0 = ac[0]
      const y0 = A.rect[1] + A.rect[3] + 0.15
      const x1 = bc[0]
      const y1 = B.rect[1] + B.rect[3] + 0.15
      const yMid = Math.max(y0, y1) + 1.15
      const color = 'rgba(100,116,139,0.72)'
      ctx.beginPath()
      ctx.moveTo(wx(x0), wy(y0))
      ctx.lineTo(wx(x0), wy(yMid))
      ctx.lineTo(wx(x1), wy(yMid))
      ctx.lineTo(wx(x1), wy(y1))
      ctx.strokeStyle = color
      ctx.lineWidth = 1.5 / zoom
      ctx.setLineDash([5 / zoom, 4 / zoom])
      ctx.lineJoin = 'round'
      ctx.stroke()
      ctx.setLineDash([])
      arrowHead(ctx, wx(x1), wy(y1), -Math.PI / 2, 8 / zoom, color)
      continue
    }

    const p1 = rectEdge(A.rect, bc[0], bc[1], 0.16)
    const p2 = rectEdge(B.rect, ac[0], ac[1], 0.02)
    const x1 = wx(p1[0])
    const y1 = wy(p1[1])
    const x2 = wx(p2[0])
    const y2 = wy(p2[1])
    const len = Math.hypot(x2 - x1, y2 - y1)
    if (len < 10) continue
    const ang = Math.atan2(y2 - y1, x2 - x1)
    const color = 'rgba(100,116,139,0.58)'
    ctx.beginPath()
    ctx.moveTo(x1, y1)
    ctx.lineTo(x2 - Math.cos(ang) * (7 / zoom), y2 - Math.sin(ang) * (7 / zoom))
    ctx.strokeStyle = color
    ctx.lineWidth = 1.6 / zoom
    ctx.stroke()
    arrowHead(ctx, x2, y2, ang, 8 / zoom, color)
  }

  // ── 班组长 / 安全员巡逻路线（虚线 + 首点标签，配色同视野扇形）──
  // 路线不压工站卡片：evenodd 裁剪掉所有工站矩形，线在设备后面穿行
  ctx.save()
  ctx.beginPath()
  ctx.rect(-10000, -10000, 20000, 20000)
  for (const def of Object.values(STATION_RECTS)) {
    const [gx, gy, gw, gh] = def.rect
    ctx.rect(gx * CELL + 2, gy * CELL + 2, gw * CELL - 4, gh * CELL - 4)
  }
  ctx.clip('evenodd')
  for (const patrol of PATROLS) {
    const rgb = FOV_RGB[patrol.id] ?? FOV_RGB.safety
    const pts = patrol.points.map(([gx, gy]) => [wx(gx), wy(gy)] as [number, number])
    if (!pts.length) continue
    ctx.strokeStyle = `rgba(${rgb},0.55)`
    ctx.lineWidth = 1.6 / zoom
    ctx.lineJoin = 'round'
    ctx.setLineDash([6 / zoom, 5 / zoom])
    ctx.beginPath()
    ctx.moveTo(pts[0][0], pts[0][1])
    for (let i = 1; i < pts.length; i++) ctx.lineTo(pts[i][0], pts[i][1])
    ctx.stroke()
    ctx.setLineDash([])
    // 折点小圆点
    ctx.fillStyle = `rgba(${rgb},0.6)`
    for (const [px, py] of pts) {
      ctx.beginPath()
      ctx.arc(px, py, 2 / zoom, 0, Math.PI * 2)
      ctx.fill()
    }
  }
  ctx.restore()

  // 首点标签：贴着起点右侧，像挂在线上的牌子
  for (const patrol of PATROLS) {
    const rgb = FOV_RGB[patrol.id] ?? FOV_RGB.safety
    const pts = patrol.points.map(([gx, gy]) => [wx(gx), wy(gy)] as [number, number])
    if (!pts.length) continue
    const [fx, fy] = pts[0]
    const font = `600 ${10 / zoom}px "Noto Sans SC", system-ui, sans-serif`
    ctx.font = font
    const tw = ctx.measureText(patrol.label).width + 14 / zoom
    const bh = 17 / zoom
    const bx = fx + 8 / zoom
    const by = fy - bh / 2
    rr(ctx, bx, by, tw, bh, 5 / zoom)
    ctx.fillStyle = 'rgba(255,255,255,0.92)'
    ctx.fill()
    ctx.strokeStyle = `rgba(${rgb},0.7)`
    ctx.lineWidth = 1 / zoom
    ctx.stroke()
    ctx.fillStyle = PATROL_INK[patrol.id] ?? '#475569'
    ctx.textAlign = 'center'
    ctx.textBaseline = 'middle'
    ctx.fillText(patrol.label, bx + tw / 2, by + bh / 2 + 0.5 / zoom)
    ctx.textAlign = 'left'
    ctx.textBaseline = 'alphabetic'
  }

  // ── WP-6：厂区灭火器（世界坐标：格 → ×CELL，不二次做屏幕变换）──
  for (const e of snap.extinguishers ?? []) {
    const pos = e.pos
    if (!Array.isArray(pos) || pos.length < 2) continue
    const [gx, gy] = pos
    if (!Number.isFinite(gx) || !Number.isFinite(gy)) continue
    const cx = wx(gx + 0.5)
    const cy = wy(gy + 0.5)
    const inspected = e.inspected_today === true

    // 落地阴影
    ctx.beginPath()
    ctx.ellipse(cx, cy + 9, 8, 2.6, 0, 0, Math.PI * 2)
    ctx.fillStyle = 'rgba(15,23,42,0.14)'
    ctx.fill()

    // 喷管（左上小弯钩）
    ctx.beginPath()
    ctx.moveTo(cx - 5, cy - 7)
    ctx.quadraticCurveTo(cx - 11, cy - 10, cx - 9.5, cy - 14)
    ctx.strokeStyle = '#991b1b'
    ctx.lineWidth = 1.8
    ctx.lineCap = 'round'
    ctx.stroke()
    ctx.lineCap = 'butt'

    // 红色瓶体 + 白描边
    rr(ctx, cx - 5.5, cy - 7, 11, 15, 2.6)
    ctx.fillStyle = '#dc2626'
    ctx.fill()
    ctx.strokeStyle = 'rgba(255,255,255,0.95)'
    ctx.lineWidth = 1.2
    ctx.stroke()

    // 顶盖/压把
    rr(ctx, cx - 2.6, cy - 9.6, 5.2, 3, 1)
    ctx.fillStyle = '#7f1d1d'
    ctx.fill()

    // 白色 FE 字样
    ctx.font = '700 6.5px "Noto Sans SC", system-ui, sans-serif'
    ctx.fillStyle = '#fff'
    ctx.textAlign = 'center'
    ctx.textBaseline = 'middle'
    ctx.fillText('FE', cx, cy + 0.5)
    ctx.textAlign = 'left'
    ctx.textBaseline = 'alphabetic'

    // 今日点检状态点：灰=未检 / 绿=已检
    ctx.beginPath()
    ctx.arc(cx + 6.5, cy - 8, 3.2, 0, Math.PI * 2)
    ctx.fillStyle = inspected ? '#16a34a' : '#94a3b8'
    ctx.fill()
    ctx.strokeStyle = '#fff'
    ctx.lineWidth = 1.2
    ctx.stroke()

    // id 小标签
    ctx.font = '600 7px "Noto Sans SC", system-ui, sans-serif'
    ctx.fillStyle = '#475569'
    ctx.textAlign = 'center'
    ctx.fillText(e.id, cx, cy + 16.5)
    ctx.textAlign = 'left'

    hits.push({
      id: e.id,
      x: sx(gx + 0.5),
      y: sy(gy + 0.5),
      r: 13,
      kind: 'ext',
      label: `${e.id} ${e.name ?? ''} · ${inspected ? '今日已检' : '今日未检'}`,
    })
  }

  // ── 工人：插值后的位置（缺勤的人不在场，直接跳过） ───────────────────────────────
  const workers = interpolate(p.prev?.snap ?? null, snap, alpha)

  // ── WP-4 视觉层 A：扫码光束（exec=scanning / scanning_in 的人 → 所属工站）──
  // 淡蓝光带 + 流动虚线，扫码瞬间一眼能看出「谁在刷哪台机器」
  {
    const now = performance.now()
    const minZoom = Math.max(0.7, zoom)
    const liveParts = ((cur.snap as any).parts ?? []) as Array<{ pos: [number, number] }>
    for (const w of workers) {
      if (w.exec !== 'scanning' && w.exec !== 'scanning_in') continue
      // 扫码枪固定在工站旁：先确认工人确实紧挨着某个工站
      const sid = nearestStationId(w.pos)
      const def = sid ? STATION_RECTS[sid] : undefined
      if (!def) continue
      const [rx, ry, rw, rh] = def.rect
      const x0 = w.pos[0] * CELL
      const y0 = w.pos[1] * CELL
      const stCx = (rx + rw / 2) * CELL
      const stCy = (ry + rh / 2) * CELL
      if (Math.hypot(stCx - x0, stCy - y0) > (Math.max(rw, rh) / 2 + 2.6) * CELL) continue

      // 优先二点一线连到离工人/该站最近的真实工件中心，避免吸附到工站空网格交点
      let x1: number | null = null
      let y1: number | null = null
      let bestPartD = 4.5 * CELL
      for (const pt of liveParts) {
        const px = pt.pos[0] * CELL
        const py = pt.pos[1] * CELL
        const d = Math.hypot(px - x0, py - y0)
        if (d > 4 && d < bestPartD) {
          bestPartD = d
          x1 = px
          y1 = py
        }
      }
      // 站内未生成转料方块的待扫件：落在该工站靠近工人的边缘点（不指空网格中心）
      let fallbackDot = false
      if (x1 === null || y1 === null) {
        const padX = Math.min(0.6, rw * 0.25) * CELL
        const padY = Math.min(0.6, rh * 0.25) * CELL
        x1 = Math.max(rx * CELL + padX, Math.min((rx + rw) * CELL - padX, x0))
        y1 = Math.max(ry * CELL + padY, Math.min((ry + rh) * CELL - padY, y0))
        fallbackDot = true
      }
      const len = Math.hypot(x1 - x0, y1 - y0)
      if (len < 0.5) continue
      const pulse = 0.5 + 0.5 * Math.sin(now / 220)
      ctx.save()
      ctx.lineCap = 'round'
      // 宽光带
      ctx.beginPath()
      ctx.moveTo(x0, y0)
      ctx.lineTo(x1, y1)
      ctx.strokeStyle = `rgba(${SCAN_RGB},${(0.10 + 0.12 * pulse).toFixed(3)})`
      ctx.lineWidth = 8 / minZoom
      ctx.stroke()
      // 核心流动虚线
      ctx.beginPath()
      ctx.moveTo(x0, y0)
      ctx.lineTo(x1, y1)
      ctx.strokeStyle = `rgba(${SCAN_RGB},0.62)`
      ctx.lineWidth = 1.7 / minZoom
      ctx.setLineDash([7 / minZoom, 6 / minZoom])
      ctx.lineDashOffset = -(now / 34) % (13 / minZoom)
      ctx.stroke()
      ctx.setLineDash([])
      // 扫码头（工人端小光点）
      ctx.beginPath()
      ctx.arc(x0, y0, 3 / minZoom, 0, Math.PI * 2)
      ctx.fillStyle = `rgba(56,189,248,${(0.55 + 0.35 * pulse).toFixed(3)})`
      ctx.fill()
      // 工件端落点光环（若为站内待扫件，显示小焦点避免指向空白）
      ctx.beginPath()
      ctx.arc(x1, y1, (fallbackDot ? 3.2 : 4.2) / minZoom, 0, Math.PI * 2)
      ctx.strokeStyle = `rgba(56,189,248,${(0.45 + 0.4 * pulse).toFixed(3)})`
      ctx.lineWidth = 1.4 / minZoom
      ctx.stroke()
      ctx.restore()
    }
  }

  // 视野扇形（在头像之前画，压在地面上）
  for (const w of workers) {
    // 缺勤的人不在场（后端已把位置挪到厂区外），直接跳过不画
    if (w.intent === 'absent') continue
    const fov = w.fov
    if (!fov || !fov.range) continue
    const cx = w.pos[0] * CELL
    const cy = w.pos[1] * CELL
    const rad = fov.range * CELL
    const dir = ((fov.dir ?? w.facing ?? 0) * Math.PI) / 180
    const cone = ((fov.cone ?? 30) * Math.PI) / 180
    const g = ctx.createRadialGradient(cx, cy, rad * 0.15, cx, cy, rad)
    const base = FOV_RGB[w.role] ?? FOV_RGB.safety
    g.addColorStop(0, `rgba(${base},0.28)`)
    g.addColorStop(1, `rgba(${base},0)`)
    ctx.beginPath()
    ctx.moveTo(cx, cy)
    ctx.arc(cx, cy, rad, dir - cone, dir + cone)
    ctx.closePath()
    ctx.fillStyle = g
    ctx.fill()
    ctx.strokeStyle = `rgba(${base},0.35)`
    ctx.lineWidth = 1 / Math.max(0.7, zoom)
    ctx.stroke()
  }

  // ── 头像层：屏幕像素恒定，半径 18px ──────────────────
  ctx.setTransform(dpr, 0, 0, dpr, 0, 0)
  const R = 18

  // 同格 / 相邻（<1.2 格）聚簇 → 簇内按 id 排序做确定性散开（半径 0.28 格，不随机抖动）
  const placed: { w: Worker; cx: number; cy: number; dir: number }[] = []
  {
    const n = workers.length
    const parent = workers.map((_, i) => i)
    const find = (i: number): number => {
      while (parent[i] !== i) {
        parent[i] = parent[parent[i]]
        i = parent[i]
      }
      return i
    }
    const union = (a: number, b: number) => {
      const ra = find(a)
      const rb = find(b)
      if (ra !== rb) parent[ra] = rb
    }
    for (let i = 0; i < n; i++) {
      for (let j = i + 1; j < n; j++) {
        const a = workers[i].pos
        const b = workers[j].pos
        if (Math.hypot(a[0] - b[0], a[1] - b[1]) <= 1.2) union(i, j)
      }
    }
    const groups = new Map<number, number[]>()
    workers.forEach((_, i) => {
      const r = find(i)
      const g = groups.get(r)
      if (g) g.push(i)
      else groups.set(r, [i])
    })
    for (const idxs of groups.values()) {
      const members = idxs.map((i) => workers[i])
      const gx = members.reduce((s, w) => s + w.pos[0], 0) / members.length
      const gy = members.reduce((s, w) => s + w.pos[1], 0) / members.length
      const order = [...members].sort((a, b) => a.id.localeCompare(b.id))
      const cnt = order.length
      order.forEach((w, k) => {
        const ang = -Math.PI / 2 + (k * Math.PI * 2) / cnt
        const ox = cnt > 1 ? Math.cos(ang) * 0.28 * CELL * zoom : 0
        const oy = cnt > 1 ? Math.sin(ang) * 0.28 * CELL * zoom : 0
        const cx = sx(w.pos[0]) + ox
        const cy = sy(w.pos[1]) + oy
        // 姓名标签朝外（从簇中心指向自己）；单人朝下
        let dir = Math.PI / 2
        if (cnt > 1) {
          const ddx = cx - sx(gx)
          const ddy = cy - sy(gy)
          if (Math.hypot(ddx, ddy) > 0.5) dir = Math.atan2(ddy, ddx)
        }
        placed.push({ w, cx, cy, dir })
      })
    }
  }
  // 靠下的先画、靠上的压在上面，符合俯视层次
  placed.sort((a, b) => a.cy - b.cy)

  /** 携带物图标的屏幕占位（姓名标签避让用，别压住图标） */
  const carryRects: Rect[] = []

  for (const pl of placed) {
    const w = pl.w
    const cx = pl.cx
    const cy = pl.cy
    const ring = INTENT_RING[w.intent ?? 'work'] ?? '#16a34a'
    const isSel = w.id === selectedId
    const isHover = w.id === hoverId
    hits.push({ id: w.id, x: cx, y: cy, r: R + 4 })

    // 阴影
    ctx.beginPath()
    ctx.ellipse(cx, cy + R - 1, R * 0.8, R * 0.32, 0, 0, Math.PI * 2)
    ctx.fillStyle = 'rgba(15,23,42,0.13)'
    ctx.fill()

    // 选中光环
    if (isSel) {
      ctx.beginPath()
      ctx.arc(cx, cy, R + 6, 0, Math.PI * 2)
      ctx.strokeStyle = 'rgba(14,165,233,0.35)'
      ctx.lineWidth = 6
      ctx.stroke()
    }

    // 白色底圈 + 状态色环
    ctx.beginPath()
    ctx.arc(cx, cy, R + 2.5, 0, Math.PI * 2)
    ctx.fillStyle = '#fff'
    ctx.fill()

    const img = w.avatar ? avatars.get(w.avatar) : undefined
    ctx.save()
    ctx.beginPath()
    ctx.arc(cx, cy, R, 0, Math.PI * 2)
    ctx.clip()
    if (img && img.complete && img.naturalWidth > 0) {
      // thumb/ 是 128×128 方图（头部裁切），整张铺满圆形即可；
      // 若回退到 raw/ 立绘（520×800），按上部方形区域裁切
      const iw = img.naturalWidth
      const ih = img.naturalHeight
      if (Math.abs(iw - ih) <= iw * 0.08) {
        ctx.drawImage(img, 0, 0, iw, ih, cx - R, cy - R, R * 2, R * 2)
      } else {
        const sh = Math.min(ih, iw * 1.05)
        ctx.drawImage(img, 0, ih * 0.045, iw, sh, cx - R, cy - R, R * 2, R * 2)
      }
    } else {
      ctx.fillStyle = '#e2e8f0'
      ctx.fillRect(cx - R, cy - R, R * 2, R * 2)
      ctx.fillStyle = '#94a3b8'
      ctx.font = '600 12px "Noto Sans SC", system-ui, sans-serif'
      ctx.textAlign = 'center'
      ctx.textBaseline = 'middle'
      ctx.fillText((w.name ?? '?').slice(0, 1), cx, cy + 1)
      ctx.textAlign = 'left'
      ctx.textBaseline = 'alphabetic'
    }
    ctx.restore()

    // 1px 白色描边（贴着圆片）
    ctx.beginPath()
    ctx.arc(cx, cy, R, 0, Math.PI * 2)
    ctx.lineWidth = 1
    ctx.strokeStyle = '#fff'
    ctx.stroke()

    // 状态色环
    ctx.beginPath()
    ctx.arc(cx, cy, R + 2.5, 0, Math.PI * 2)
    ctx.lineWidth = 2.2
    ctx.strokeStyle = ring
    ctx.stroke()

    if (isSel) {
      ctx.beginPath()
      ctx.arc(cx, cy, R + 7, 0, Math.PI * 2)
      ctx.strokeStyle = 'rgba(14,165,233,0.35)'
      ctx.lineWidth = 5
      ctx.stroke()
    }

    if (isHover && !isSel) {
      ctx.beginPath()
      ctx.arc(cx, cy, R + 4.5, 0, Math.PI * 2)
      ctx.lineWidth = 1.5
      ctx.strokeStyle = '#0ea5e9'
      ctx.stroke()
    }

    // 朝向小三角
    const f = ((w.facing ?? 0) * Math.PI) / 180
    const ax = cx + Math.cos(f) * (R + 8)
    const ay = cy + Math.sin(f) * (R + 8)
    ctx.beginPath()
    ctx.moveTo(ax + Math.cos(f) * 4, ay + Math.sin(f) * 4)
    ctx.lineTo(ax + Math.cos(f + 2.5) * 3.4, ay + Math.sin(f + 2.5) * 3.4)
    ctx.lineTo(ax + Math.cos(f - 2.5) * 3.4, ay + Math.sin(f - 2.5) * 3.4)
    ctx.closePath()
    ctx.fillStyle = ring
    ctx.fill()

    // 角色角标
    const badge = ROLE_BADGE[w.role]
    if (badge) {
      const bx = cx + R * 0.72
      const by = cy + R * 0.72
      ctx.beginPath()
      ctx.arc(bx, by, 7, 0, Math.PI * 2)
      ctx.fillStyle = badge.color
      ctx.fill()
      ctx.strokeStyle = '#fff'
      ctx.lineWidth = 1.5
      ctx.stroke()
      ctx.fillStyle = '#fff'
      ctx.font = '600 8.5px "Noto Sans SC", system-ui, sans-serif'
      ctx.textAlign = 'center'
      ctx.textBaseline = 'middle'
      ctx.fillText(badge.txt, bx, by + 0.5)
      ctx.textAlign = 'left'
      ctx.textBaseline = 'alphabetic'
    }

    // WP-4 视觉层 C：写事件失败举牌等看板 → 头像右上角红色叹号
    if (w.exec === 'waiting_label') {
      const bx = cx + R * 0.72
      const by = cy - R * 0.72
      ctx.beginPath()
      ctx.arc(bx, by, 7, 0, Math.PI * 2)
      ctx.fillStyle = '#dc2626'
      ctx.fill()
      ctx.strokeStyle = '#fff'
      ctx.lineWidth = 1.5
      ctx.stroke()
      ctx.fillStyle = '#fff'
      ctx.font = '700 10px "Noto Sans SC", system-ui, sans-serif'
      ctx.textAlign = 'center'
      ctx.textBaseline = 'middle'
      ctx.fillText('!', bx, by + 0.5)
      ctx.textAlign = 'left'
      ctx.textBaseline = 'alphabetic'
    }

    // WP-6：正在点检 → 左下角静态「检」角标（头顶气泡沿用原气泡层，不加动画帧）
    if (w.exec === 'inspecting') {
      const bx = cx - R * 0.72
      const by = cy + R * 0.72
      ctx.beginPath()
      ctx.arc(bx, by, 7, 0, Math.PI * 2)
      ctx.fillStyle = '#d97706'
      ctx.fill()
      ctx.strokeStyle = '#fff'
      ctx.lineWidth = 1.5
      ctx.stroke()
      ctx.fillStyle = '#fff'
      ctx.font = '700 8.5px "Noto Sans SC", system-ui, sans-serif'
      ctx.textAlign = 'center'
      ctx.textBaseline = 'middle'
      ctx.fillText('检', bx, by + 0.5)
      ctx.textAlign = 'left'
      ctx.textBaseline = 'alphabetic'
    }

    // ── 携带物：头像左下角外侧（图标=物料主色，×N=件数；缺字段/空手就什么都不画）──
    // 位置由头像同一套 sx/sy（快照里的世界格坐标 → 屏幕）派生，不另起一套坐标变换；
    // 尺寸按屏幕像素恒定（与 18px 头像 / 7px 角标同口径），避开头像圆和下方姓名标签。
    // 明确不做的事：carrying 缺省时绝不回退去解析 bubble 文案。
    {
      const raw = Array.isArray(w.carrying) ? w.carrying : []
      const items = raw.filter(
        (c) => !!c && typeof c.item === 'string' && c.item.length > 0 && Number.isFinite(c.qty) && c.qty > 0,
      )
      if (items.length > 0) {
        const S = 14
        const PITCH = S + 2
        const rowRight = cx - (R + 6)
        const rowTop = cy + R - S + 1
        const dest = carryDest(w, snap)
        const tail = dest ? ` → ${dest}` : ''
        const shown = items.slice(0, 2)
        const hidden = items.slice(2).reduce((s, c) => s + Math.round(c.qty), 0)

        shown.forEach((c, i) => {
          const x = rowRight - S - i * PITCH
          const y = rowTop
          rr(ctx, x, y, S, S, 3)
          ctx.fillStyle = itemColor(c.item)
          ctx.fill()
          ctx.strokeStyle = 'rgba(255,255,255,0.95)'
          ctx.lineWidth = 1.5
          ctx.stroke()
          // 件数角标：叠在右下角，白字 + 深色描边（浅色底和深色图标上都读得出来）
          const qty = Math.round(c.qty)
          const txt = `×${qty > 9 ? '9+' : qty}`
          ctx.font = '700 9px "Noto Sans SC", system-ui, sans-serif'
          ctx.textAlign = 'right'
          ctx.textBaseline = 'alphabetic'
          ctx.lineJoin = 'round'
          ctx.lineWidth = 2.2
          ctx.strokeStyle = 'rgba(15,23,42,0.92)'
          ctx.strokeText(txt, x + S + 1, y + S + 1)
          ctx.fillStyle = '#fff'
          ctx.fillText(txt, x + S + 1, y + S + 1)
          ctx.textAlign = 'left'
          carryRects.push({ x: x - 1, y: y - 1, w: S + 3, h: S + 3 })
          hits.push({
            id: w.id, // 归到人身上：悬停高亮头像，点击选中这个人
            x: x + S / 2,
            y: y + S / 2,
            r: S / 2 + 2,
            kind: 'carry',
            label: `正在运送 ${itemName(c.item)} ×${qty}${tail}`,
          })
        })

        // 第 2 个之后的（N = 剩余件数合计），并排在最左边
        if (hidden > 0) {
          const label = `+${hidden}`
          const lastLeft = rowRight - S - (shown.length - 1) * PITCH
          ctx.font = '700 9px "Noto Sans SC", system-ui, sans-serif'
          const cw = Math.max(16, Math.ceil(ctx.measureText(label).width) + 8)
          const x = lastLeft - cw - 2
          const y = rowTop
          rr(ctx, x, y, cw, S, 3)
          ctx.fillStyle = '#1e293b'
          ctx.fill()
          ctx.strokeStyle = 'rgba(255,255,255,0.95)'
          ctx.lineWidth = 1.5
          ctx.stroke()
          ctx.fillStyle = '#fff'
          ctx.textAlign = 'center'
          ctx.textBaseline = 'middle'
          ctx.fillText(label, x + cw / 2, y + S / 2 + 0.5)
          ctx.textAlign = 'left'
          ctx.textBaseline = 'alphabetic'
          carryRects.push({ x: x - 1, y: y - 1, w: cw + 2, h: S + 2 })
          hits.push({
            id: w.id,
            x: x + cw / 2,
            y: y + S / 2,
            r: S / 2 + 2,
            kind: 'carry',
            label: `正在运送 另有 ${hidden} 件${tail}`,
          })
        }
      }
    }

    // 领导心情表情：挂左上角（避开气泡）。骂人/查岗时换脸
    if (w.role === 'lead' || w.role === 'safety' || w.role === 'boss') {
      const b = w.bubble ?? ''
      const m = (w as { mood?: string | null }).mood ?? ''
      let face = '👀'
      let color = '#0891b2'
      if (m) { face = m }
      if (face === '🤬') color = '#dc2626'
      else if (face === '😤') color = '#ea580c'
      else if (face === '🔍') color = '#2563eb'
      else if (w.role === 'boss') face = '👔'
      else if (w.role === 'safety') face = '🦺'
      if (!m && (b.includes('揪'))) face = '🔍'
      if (!m && (b.includes('吼') || b.includes('骂') || b.includes('问'))) { face = '😤'; color = '#dc2626' }
      const fs = face === '🤬' ? 17 : 15
      ctx.font = `${fs}px "Segoe UI Emoji", "Noto Color Emoji", system-ui, sans-serif`
      const tw = ctx.measureText(face).width + 8
      const th = fs + 6
      const tx = cx - R - tw - 2
      const ty = cy - R - th - 2
      rr(ctx, tx, ty, tw, th, 5)
      ctx.fillStyle = color
      ctx.fill()
      ctx.strokeStyle = '#fff'
      ctx.lineWidth = 1.4
      ctx.stroke()
      ctx.fillStyle = '#fff'
      ctx.textAlign = 'center'
      ctx.textBaseline = 'middle'
      ctx.fillText(face, tx + tw / 2, ty + th / 2 + 0.5)
      ctx.textAlign = 'left'
      ctx.textBaseline = 'alphabetic'
    }
  }

  // ── 姓名标签：独立一遍画，就近贴住自己的圆并用引线指认；放不下就跳过 ──
  const labelRects: Rect[] = []
  const labelFont = '500 9.5px "Noto Sans SC", system-ui, sans-serif'
  const labelRank = (id: string) => (id === selectedId ? 2 : id === hoverId ? 1 : 0)
  const labelOrder = [...placed].sort((a, b) => labelRank(a.w.id) - labelRank(b.w.id))
  for (const pl of labelOrder) {
    const w = pl.w
    const cx = pl.cx
    const cy = pl.cy
    const nm = w.name.length > 6 ? w.name.slice(0, 5) + '…' : w.name
    ctx.font = labelFont
    const bw = Math.ceil(ctx.measureText(nm).width) + 12
    const bh = 14
    const dist = R + 12 + bh / 2
    // 优先沿「朝外」方向，再偏转找空位；都不行就跳过（避免乱挂到别人头上）
    const slots = [0, -0.8, 0.8, -1.5, 1.5, Math.PI, -Math.PI / 2, Math.PI / 2].map((d) => pl.dir + d)
    let picked: { a: number; rect: Rect } | null = null
    for (const a of slots) {
      const lx = cx + Math.cos(a) * dist
      const ly = cy + Math.sin(a) * dist
      const rect = { x: lx - bw / 2, y: ly - bh / 2, w: bw, h: bh }
      if (rect.x < 2 || rect.y < 2 || rect.x + rect.w > cssW - 2 || rect.y + rect.h > cssH - 2) continue
      if (labelRects.some((o) => hitRect(rect, o))) continue
      if (carryRects.some((o) => hitRect(rect, o))) continue
      if (placed.some((o) => o.w.id !== w.id && circleRectHit(o.cx, o.cy, R + 2, rect))) continue
      picked = { a, rect }
      break
    }
    const forced = !picked
    if (!picked) {
      if (labelRank(w.id) === 0) continue
      // 选中 / 悬停必须可见：强制放在正下方
      const lx = clamp(cx, bw / 2 + 2, cssW - bw / 2 - 2)
      const ly = Math.min(cssH - bh / 2 - 2, cy + R + 11 + bh / 2)
      picked = { a: Math.PI / 2, rect: { x: lx - bw / 2, y: ly - bh / 2, w: bw, h: bh } }
    }
    const { a, rect } = picked
    // 引线：圆边 → 标签（带起点小圆点，谁的标签一眼能对上）
    const ex = cx + Math.cos(a) * (R + 2)
    const ey = cy + Math.sin(a) * (R + 2)
    ctx.beginPath()
    ctx.moveTo(ex, ey)
    ctx.lineTo(rect.x + rect.w / 2, rect.y + rect.h / 2)
    ctx.strokeStyle = 'rgba(71,85,105,0.75)'
    ctx.lineWidth = 1.2
    ctx.stroke()
    ctx.beginPath()
    ctx.arc(ex, ey, 2, 0, Math.PI * 2)
    ctx.fillStyle = 'rgba(71,85,105,0.8)'
    ctx.fill()
    // 标签
    rr(ctx, rect.x, rect.y, rect.w, rect.h, 4)
    ctx.fillStyle = 'rgba(255,255,255,0.94)'
    ctx.fill()
    ctx.strokeStyle = forced ? '#0ea5e9' : 'rgba(100,116,139,0.7)'
    ctx.lineWidth = 1
    ctx.stroke()
    ctx.fillStyle = '#334155'
    ctx.textAlign = 'center'
    ctx.textBaseline = 'middle'
    ctx.fillText(nm, rect.x + rect.w / 2, rect.y + rect.h / 2 + 0.5)
    ctx.textAlign = 'left'
    ctx.textBaseline = 'alphabetic'
    labelRects.push(rect)
  }

  // ── 气泡（最上层，跟随散开后的位置） ─────────────────
  const byId = new Map(placed.map((pl) => [pl.w.id, pl]))
  for (const w of workers) {
    if (!w.bubble) continue
    const at = byId.get(w.id)
    const cx = at ? at.cx : sx(w.pos[0])
    const cy = at ? at.cy : sy(w.pos[1])
    ctx.font = '500 11px "Noto Sans SC", system-ui, sans-serif'
    const text = w.bubble
    const tw = Math.min(190, ctx.measureText(text).width + 16)
    const bh = 22
    let bx = cx - tw / 2
    let by = cy - R - 12 - bh
    bx = Math.max(4, Math.min(cssW - tw - 4, bx))
    by = Math.max(4, by)

    ctx.beginPath()
    ctx.moveTo(cx - 5, by + bh)
    ctx.lineTo(cx + 5, by + bh)
    ctx.lineTo(cx, by + bh + 7)
    ctx.closePath()
    ctx.fillStyle = '#ffffff'
    ctx.fill()

    rr(ctx, bx, by, tw, bh, 8)
    ctx.fillStyle = '#ffffff'
    ctx.fill()
    ctx.strokeStyle = '#cbd5e1'
    ctx.lineWidth = 1
    ctx.stroke()

    ctx.fillStyle = '#0f172a'
    ctx.save()
    rr(ctx, bx, by, tw, bh, 8)
    ctx.clip()
    ctx.fillText(text, bx + 8, by + 15)
    ctx.restore()
  }

  return hits
}

export function stationStateOf(snap: Snapshot | null, state: StationState): Station[] {
  if (!snap) return []
  return snap.stations.filter((s) => s.state === state)
}
