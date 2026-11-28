import type { FeedItem } from '../types'

/** 事件分级：hot=突发（红）、warn=需注意（黄）、info=日常 */
const HOT = /揪回|被抓|被骂|被问话|吼：|堵了|故障|断料|停线|缺勤|调去|赶紧|饿死/
const WARN = /摸鱼|装忙|抽烟|上厕所|去厕所|蹭烟|调岗|催/

function levelOf(text: string): 'hot' | 'warn' | 'info' {
  if (HOT.test(text)) return 'hot'
  if (WARN.test(text)) return 'warn'
  return 'info'
}

interface Props {
  items: FeedItem[]
  total: number
}

export default function Feed({ items, total }: Props) {
  return (
    <div className="feed-wrap">
      <div className="side-head">
        <b>事件播报</b>
        <span>最新 {Math.min(30, items.length)} / 共 {total} 条</span>
      </div>
      <div className="feed">
        {items.length === 0 && (
          <div className="feed-item">
            <time>--:--</time>
            <span className="txt">等待事件…</span>
          </div>
        )}
        {items.map((it, i) => {
          const lv = levelOf(it.text)
          return (
            <div
              className={`feed-item lv-${lv}${i === 0 ? ' fresh' : ''}`}
              key={`${it.t}-${i}-${it.text.slice(0, 6)}`}
            >
              <time>{it.t}</time>
              <span className="txt">
                {it.who ? <span className="who">{it.who}</span> : null}
                {lv === 'hot' ? <b className="tag-hot">突发</b> : null}
                {it.text}
              </span>
            </div>
          )
        })}
      </div>
      <div className="status-line">快照 20Hz · 渲染按帧间隔线性插值</div>
    </div>
  )
}
