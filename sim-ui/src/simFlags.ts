import { STATION_RECTS } from './layout'
import type { Snapshot, Station } from './types'

/**
 * 未扫码堆积数：优先吃 WP-3 快照扩展字段 `unscanned_out`（驼峰兜底），
 * 模拟器旧版本没有该字段时返回 null —— 前端不猜、不拿输出缓冲冒充。
 */
export function unscannedOf(st: Station | undefined | null): number | null {
  if (!st) return null
  const raw = st.unscanned_out ?? st.unscannedOut
  return typeof raw === 'number' && Number.isFinite(raw) ? raw : null
}

/**
 * 离线待恢复判定（WP-2/WP-3 的降级信号），满足任一即算：
 * 1. 工站对外状态是 WAITING_LABEL（拿不到 SN 的窗口）；
 * 2. 有工人 exec=waiting_label（写事件失败，举牌等恢复）；
 * 3. 气泡/事件里出现 OFFLINE_ 本地发号或「连不上看板」。
 */
export function boardOffline(snap: Snapshot | null | undefined): boolean {
  if (!snap) return false
  if ((snap.stations ?? []).some((s) => s.state === 'WAITING_LABEL')) return true
  if ((snap.workers ?? []).some((w) => w.exec === 'waiting_label')) return true
  const hit = (t: string | null | undefined) => !!t && /OFFLINE_|连不上看板|打标机连不上/.test(t)
  if ((snap.workers ?? []).some((w) => hit(w.bubble))) return true
  return (snap.feed ?? []).some((f) => hit(f.text))
}

/** 离给定格坐标最近的工站 id（纯几何推断：班长正在走向哪个站） */
export function nearestStationId(pos: [number, number] | undefined | null): string | null {
  if (!pos) return null
  let best: string | null = null
  let bestD = Infinity
  for (const def of Object.values(STATION_RECTS)) {
    const [gx, gy, gw, gh] = def.rect
    const cx = gx + gw / 2
    const cy = gy + gh / 2
    const d = Math.hypot(pos[0] - cx, pos[1] - cy)
    if (d < bestD) {
      bestD = d
      best = def.id
    }
  }
  return best
}
