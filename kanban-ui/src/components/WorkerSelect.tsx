import { useEffect, useMemo, useRef, useState } from 'react'
import WorkerChip from './WorkerChip'
import type { WorkerRoster } from '../types'

interface Props {
  value: string
  workers: WorkerRoster
  onChange: (id: string) => void
  disabled?: boolean
  emptyLabel?: string
}

/**
 * 带大头照的责任人下拉。原生 <select><option> 放不进头像，
 * 这里用自定义列表：每项 = 圆形头像 + 姓名 + 岗位 + 工号，仍支持留空=记班长。
 */
export default function WorkerSelect({
  value,
  workers,
  onChange,
  disabled = false,
  emptyLabel = '留空 = 记班长',
}: Props) {
  const [open, setOpen] = useState(false)
  const ref = useRef<HTMLDivElement | null>(null)

  useEffect(() => {
    if (!open) return
    const onDoc = (e: MouseEvent) => {
      if (ref.current && !ref.current.contains(e.target as Node)) setOpen(false)
    }
    const onKey = (e: KeyboardEvent) => {
      if (e.key === 'Escape') setOpen(false)
    }
    document.addEventListener('mousedown', onDoc)
    document.addEventListener('keydown', onKey)
    return () => {
      document.removeEventListener('mousedown', onDoc)
      document.removeEventListener('keydown', onKey)
    }
  }, [open])

  const list = useMemo(
    () => Object.values(workers).sort((a, b) => a.id.localeCompare(b.id)),
    [workers],
  )

  return (
    <div className="wselect" ref={ref}>
      <button
        type="button"
        className="wselect-btn"
        disabled={disabled}
        aria-haspopup="listbox"
        aria-expanded={open}
        title="扣款责任人：可按姓名选人；留空则记班长"
        onClick={() => setOpen((v) => !v)}
      >
        {value ? (
          <WorkerChip key={value} id={value} meta={workers} size={18} />
        ) : (
          <span className="wselect-empty">{emptyLabel}</span>
        )}
        <span className="wselect-caret">▾</span>
      </button>

      {open && (
        <div className="wmenu" role="listbox" aria-label="扣款责任人">
          <button
            type="button"
            className={`woption ${value === '' ? 'active' : ''}`}
            onClick={() => {
              onChange('')
              setOpen(false)
            }}
          >
            <span className="wselect-empty">{emptyLabel}</span>
          </button>
          {list.map((w) => (
            <button
              key={w.id}
              type="button"
              className={`woption ${value === w.id ? 'active' : ''}`}
              onClick={() => {
                onChange(w.id)
                setOpen(false)
              }}
              title={`${w.name} · ${w.job}（${w.id}）`}
            >
              <WorkerChip id={w.id} meta={workers} size={22} />
              <span className="woption-job">{w.job}</span>
              <span className="woption-id">{w.id}</span>
            </button>
          ))}
          {list.length === 0 && <div className="woption empty">花名册未加载，暂不能选人</div>}
        </div>
      )}
    </div>
  )
}
