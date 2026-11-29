import { useEffect, useRef, useState } from 'react'
import { CELL, MAX_ZOOM, MIN_ZOOM, drawBoard, type Hit, type View } from '../draw'
import { GRID } from '../layout'
import type { Frame, Snapshot } from '../types'

interface Props {
  buffer: { prev: Frame | null; cur: Frame | null }
  frame: Frame | null
  selectedId: string | null
  onSelect: (id: string | null) => void
}

function clamp(v: number, lo: number, hi: number) {
  return Math.min(hi, Math.max(lo, v))
}

export default function Board({ buffer, frame, selectedId, onSelect }: Props) {
  const wrapRef = useRef<HTMLDivElement>(null)
  const canvasRef = useRef<HTMLCanvasElement>(null)
  const view = useRef<View>({ zoom: 1, panX: 0, panY: 0 })
  const fitted = useRef(false)
  const userTouched = useRef(false)
  const hits = useRef<Hit[]>([])
  const lastFit = useRef({ w: 0, h: 0 })
  const avatars = useRef(new Map<string, HTMLImageElement>())
  const [hudZoom, setHudZoom] = useState(1)
  const [dragging, setDragging] = useState(false)
  /** 灭火器悬停标签（id + name + 今日已检/未检）；工人不走这里，避免每帧 setState */
  const [tip, setTip] = useState<{ x: number; y: number; text: string } | null>(null)
  const tipRef = useRef<string | null>(null)
  const drag = useRef({ active: false, moved: 0, x: 0, y: 0, px: 0, py: 0 })
  const hover = useRef<string | null>(null)
  const selRef = useRef(selectedId)
  selRef.current = selectedId
  const bufRef = useRef(buffer)
  bufRef.current = buffer

  const size = useRef({ w: 800, h: 600 })

  const fitView = () => {
    const { w, h } = size.current
    const z = clamp(Math.min((w - 48) / (GRID.w * CELL), (h - 48) / (GRID.h * CELL)), MIN_ZOOM, MAX_ZOOM)
    view.current = {
      zoom: z,
      panX: (w - GRID.w * CELL * z) / 2,
      panY: (h - GRID.h * CELL * z) / 2,
    }
    setHudZoom(z)
  }

  const zoomAt = (factor: number, cx?: number, cy?: number) => {
    const v = view.current
    const { w, h } = size.current
    const px = cx ?? w / 2
    const py = cy ?? h / 2
    const z = clamp(v.zoom * factor, MIN_ZOOM, MAX_ZOOM)
    const k = z / v.zoom
    view.current = { zoom: z, panX: px - (px - v.panX) * k, panY: py - (py - v.panY) * k }
    setHudZoom(z)
  }

  // 1) 尺寸 & 初次铺满
  useEffect(() => {
    const wrap = wrapRef.current
    const canvas = canvasRef.current
    if (!wrap || !canvas) return
    const ro = new ResizeObserver(() => {
      const w = wrap.clientWidth
      const h = wrap.clientHeight
      size.current = { w, h }
      const dpr = Math.min(2, window.devicePixelRatio || 1)
      canvas.width = Math.round(w * dpr)
      canvas.height = Math.round(h * dpr)
      if (w > 0 && (!userTouched.current || !fitted.current)) {
        fitted.current = true
        fitView()
      }
    })
    ro.observe(wrap)
    return () => ro.disconnect()
  }, [])

  // 2) 立绘预加载
  useEffect(() => {
    const list = frame?.snap.workers ?? []
    for (const w of list) {
      if (!w.avatar || avatars.current.has(w.avatar)) continue
      const img = new Image()
      img.decoding = 'async'
      // 优先用 128×128 的头像缩略图（alpha bbox → 头部方裁），没有再退回整张立绘
      img.onerror = () => { if (img.src.includes('/thumb/')) img.src = `/raw/${w.avatar}` }
      img.src = `/thumb/${w.avatar}`
      avatars.current.set(w.avatar, img)
    }
  }, [frame])

  // 3) 渲染循环（插值在这里发生）
  useEffect(() => {
    let raf = 0
    const loop = () => {
      raf = requestAnimationFrame(loop)
      if (!userTouched.current) {
        const { w, h } = size.current
        if (w > 0 && (w !== lastFit.current.w || h !== lastFit.current.h)) {
          lastFit.current = { w, h }
          fitView()
        }
      }
      const canvas = canvasRef.current
      const ctx = canvas?.getContext('2d')
      if (!canvas || !ctx) return
      const dpr = Math.min(2, window.devicePixelRatio || 1)
      const { prev, cur } = bufRef.current
      let alpha = 1
      if (cur && prev) {
        const interval = clamp(cur.at - prev.at, 50, 400)
        alpha = clamp((performance.now() - cur.at) / interval, 0, 1)
      }
      hits.current = drawBoard({
        ctx,
        cssW: size.current.w,
        cssH: size.current.h,
        dpr,
        view: view.current,
        prev,
        cur,
        alpha,
        avatars: avatars.current,
        selectedId: selRef.current,
        hoverId: hover.current,
      })
    }
    raf = requestAnimationFrame(loop)
    return () => cancelAnimationFrame(raf)
  }, [])

  // 4) 滚轮缩放（指针为锚点）
  useEffect(() => {
    const wrap = wrapRef.current
    if (!wrap) return
    const onWheel = (e: WheelEvent) => {
      e.preventDefault()
      userTouched.current = true
      const rect = wrap.getBoundingClientRect()
      const factor = Math.exp(-e.deltaY * 0.0016)
      zoomAt(factor, e.clientX - rect.left, e.clientY - rect.top)
    }
    wrap.addEventListener('wheel', onWheel, { passive: false })
    return () => wrap.removeEventListener('wheel', onWheel)
  }, [])

  const hitAt = (x: number, y: number): Hit | null => {
    let best: Hit | null = null
    let bestD = Infinity
    for (const h of hits.current) {
      const d = Math.hypot(h.x - x, h.y - y)
      if (d <= h.r && d < bestD) {
        best = h
        bestD = d
      }
    }
    return best
  }

  const onPointerDown = (e: React.PointerEvent) => {
    if (e.button !== 0) return
    userTouched.current = true
    tipRef.current = null
    setTip(null)
    drag.current = { active: true, moved: 0, x: e.clientX, y: e.clientY, px: view.current.panX, py: view.current.panY }
    setDragging(true)
    ;(e.target as HTMLElement).setPointerCapture?.(e.pointerId)
  }

  const onPointerMove = (e: React.PointerEvent) => {
    const rect = wrapRef.current?.getBoundingClientRect()
    const lx = e.clientX - (rect?.left ?? 0)
    const ly = e.clientY - (rect?.top ?? 0)
    if (drag.current.active) {
      const dx = e.clientX - drag.current.x
      const dy = e.clientY - drag.current.y
      drag.current.moved = Math.max(drag.current.moved, Math.hypot(dx, dy))
      view.current = { ...view.current, panX: drag.current.px + dx, panY: drag.current.py + dy }
      return
    }
    const hit = hitAt(lx, ly)
    const id = hit?.id ?? null
    if (id !== hover.current) hover.current = id
    // 灭火器 / 携带物只给悬停提示文案，不进焦点卡选中流程（用 label 做 key，两个图标之间也能切）
    const tipText =
      hit?.label && (hit.kind === 'ext' || hit.kind === 'carry') ? hit.label : null
    if (tipText !== tipRef.current) {
      tipRef.current = tipText
      setTip(tipText ? { x: lx, y: ly, text: tipText } : null)
    }
  }

  const onPointerUp = (e: React.PointerEvent) => {
    if (!drag.current.active) return
    const wasDrag = drag.current.moved > 4
    drag.current.active = false
    setDragging(false)
    if (!wasDrag) {
      const rect = wrapRef.current?.getBoundingClientRect()
      const hit = hitAt(e.clientX - (rect?.left ?? 0), e.clientY - (rect?.top ?? 0))
      // 灭火器只做悬停提示，不占用「焦点卡」的选中位
      if (hit?.kind === 'ext') return
      onSelect(hit ? hit.id : null)
    }
  }

  const s = frame?.snap as Snapshot | undefined

  return (
    <div className="board-wrap" ref={wrapRef}>
      <canvas
        ref={canvasRef}
        className={dragging ? 'dragging' : ''}
        onPointerDown={onPointerDown}
        onPointerMove={onPointerMove}
        onPointerUp={onPointerUp}
        onPointerLeave={() => {
          drag.current.active = false
          setDragging(false)
          hover.current = null
          tipRef.current = null
          setTip(null)
        }}
      />

      <div className="zoom-hud">
        <button onClick={() => zoomAt(1 / 1.25)} title="缩小">−</button>
        <span style={{ minWidth: 40, textAlign: 'center', fontFamily: 'var(--mono)' }}>
          {hudZoom.toFixed(2)}×
        </span>
        <button onClick={() => zoomAt(1.25)} title="放大">+</button>
        <button
          onClick={() => {
            fitView()
          }}
          title="铺满"
          style={{ width: 'auto', padding: '0 6px' }}
        >
          铺满
        </button>
      </div>

      <div className="hint">滚轮缩放 0.5×–4× · 拖拽平移 · 点小人看立绘</div>

      <div className="legend">
        <span><i style={{ background: '#16a34a' }} />运行</span>
        <span><i style={{ background: '#ca8a04' }} />缺料</span>
        <span><i style={{ background: '#ea580c' }} />堵料</span>
        <span><i style={{ background: '#64748b' }} />无人</span>
        <span><i style={{ background: '#dc2626' }} />故障</span>
        <span><i style={{ background: '#8b5cf6' }} />离岗/摸鱼</span>
        <span><i style={{ background: '#60a5fa' }} />扫码光束</span>
        <span><i style={{ background: '#dc2626' }} />未扫码堆积</span>
        <span><i style={{ background: '#dc2626' }} />灭火器（绿=今日已检）</span>
        <span><i style={{ background: '#2563eb' }} />携带物（图标=物料，×N=件数）</span>
        <span>工站 {s?.stations.length ?? 0} · 在册 {s?.workers.length ?? 0} 人</span>
      </div>

      {tip ? (
        <div className="board-tip" style={{ left: tip.x + 14, top: tip.y + 14 }}>
          {tip.text}
        </div>
      ) : null}
    </div>
  )
}
