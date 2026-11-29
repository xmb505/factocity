import { useState } from 'react'
import { PREV_SHIFT_ID } from '../flow'
import type { WorkerRoster } from '../types'

interface Props {
  id: string
  /** 花名册（id → 姓名/岗位/头像），来自 /api/v1/workers 或 state.workers_meta */
  meta?: WorkerRoster | null
  /** 头像直径，默认 20px */
  size?: number
  /** 紧凑模式：只显示头像，姓名放进 title（窄栏用） */
  compact?: boolean
  className?: string
}

/**
 * 花名册大头照署名。绝不编造姓名：
 *  - 花名册里没有的工号 → 灰字原样显示 id；
 *  - 缺 avatar / 图片 404 → 首字圆形占位（灰底），不出现破图标；
 *  - __PREV_SHIFT__ → 柔和徽章「上班次遗留」（无头像）。
 */
export default function WorkerChip({ id, meta, size = 20, compact = false, className = '' }: Props) {
  const [broken, setBroken] = useState(false)

  if (id === PREV_SHIFT_ID) {
    return (
      <span className={`wchip prev ${className}`} title="上班次遗留（非本班在册人员，无头像）">
        上班次遗留
      </span>
    )
  }

  const w = meta?.[id]
  if (!w) {
    return (
      <span className={`wchip unknown ${className}`} title={`花名册里没有工号 ${id}（原样显示，不编造姓名）`}>
        {id}
      </span>
    )
  }

  const name = (w.name || '').trim()
  const initial = name.slice(0, 1) || id.slice(-2)
  const title = `${name || id} · ${w.job || '岗位未登记'}（${w.id}）`

  return (
    <span className={`wchip ${compact ? 'compact' : ''} ${className}`} title={title}>
      {w.avatar && !broken ? (
        <img
          className="wavatar"
          style={{ width: size, height: size }}
          src={`/raw/${w.avatar}`}
          alt=""
          loading="lazy"
          draggable={false}
          onError={() => setBroken(true)}
        />
      ) : (
        <span
          className="wavatar ph"
          style={{ width: size, height: size, fontSize: Math.max(9, Math.round(size * 0.44)) }}
          title={`${name || id}（头像缺失，首字占位）`}
        >
          {initial}
        </span>
      )}
      {!compact && <span className="wname">{name || id}</span>}
    </span>
  )
}
