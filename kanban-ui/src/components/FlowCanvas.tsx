import { useEffect, useRef } from 'react'
import type { MouseEvent as ReactMouseEvent } from 'react'
import { CANVAS_H, CANVAS_W, drawScene, hitTest } from '../canvas'
import type { StationLevel } from '../severity'
import type { StationFrame, WorkerRoster } from '../types'

interface Props {
  stations: StationFrame[] | null
  selected: string | null
  stationAlerts: Map<string, number>
  /** 工站 → 严重等级（App 用 severity.ts 统一算好，画布只上色） */
  stationLevels: Map<string, StationLevel>
  /** 花名册：画布署名大头照（缺 avatar 时画首字圆占位） */
  workers: WorkerRoster
  onSelect: (id: string) => void
}

export default function FlowCanvas({
  stations,
  selected,
  stationAlerts,
  stationLevels,
  workers,
  onSelect,
}: Props) {
  const wrapRef = useRef<HTMLDivElement | null>(null)
  const canvasRef = useRef<HTMLCanvasElement | null>(null)
  const hoverRef = useRef<string | null>(null)
  const viewRef = useRef({ stations, selected, stationAlerts, stationLevels, workers })
  viewRef.current = { stations, selected, stationAlerts, stationLevels, workers }

  useEffect(() => {
    let raf = 0
    const draw = (t: number) => {
      const cv = canvasRef.current
      const wrap = wrapRef.current
      if (cv && wrap) {
        const cssW = Math.max(320, wrap.clientWidth)
        const fit = cssW / CANVAS_W
        const dpr = Math.min(2, window.devicePixelRatio || 1)
        const pxW = Math.round(CANVAS_W * fit * dpr)
        const pxH = Math.round(CANVAS_H * fit * dpr)
        if (cv.width !== pxW || cv.height !== pxH) {
          cv.width = pxW
          cv.height = pxH
          cv.style.height = `${Math.round(CANVAS_H * fit)}px`
        }
        const ctx = cv.getContext('2d')
        if (ctx) {
          // 逻辑坐标 980×700 → 设备像素
          ctx.setTransform(pxW / CANVAS_W, 0, 0, pxH / CANVAS_H, 0, 0)
          const v = viewRef.current
          drawScene(
            ctx,
            {
              stations: v.stations,
              selected: v.selected,
              hover: hoverRef.current,
              stationAlerts: v.stationAlerts,
              stationLevels: v.stationLevels,
              workers: v.workers,
            },
            t,
          )
        }
      }
      raf = requestAnimationFrame(draw)
    }
    raf = requestAnimationFrame(draw)
    return () => cancelAnimationFrame(raf)
  }, [])

  const toLogical = (e: ReactMouseEvent<HTMLCanvasElement>) => {
    const cv = e.currentTarget
    const rect = cv.getBoundingClientRect()
    return {
      x: ((e.clientX - rect.left) / rect.width) * CANVAS_W,
      y: ((e.clientY - rect.top) / rect.height) * CANVAS_H,
    }
  }

  return (
    <div className="canvas-wrap" ref={wrapRef}>
      <canvas
        ref={canvasRef}
        className="flow-canvas"
        onMouseMove={(e) => {
          const p = toLogical(e)
          const hit = hitTest(p.x, p.y)
          hoverRef.current = hit
          e.currentTarget.style.cursor = hit ? 'pointer' : 'default'
        }}
        onMouseLeave={() => {
          hoverRef.current = null
        }}
        onClick={(e) => {
          const p = toLogical(e)
          const hit = hitTest(p.x, p.y)
          if (hit) onSelect(hit)
        }}
      />
    </div>
  )
}
