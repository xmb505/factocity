/** 与 docs/AI/事件契约_v0.md 对齐的类型。字段缺失一律当可选处理，缺省不崩。 */

export type StationState =
  | 'RUNNING'
  | 'STARVED'
  | 'BLOCKED'
  | 'UNATTENDED'
  | 'FAULT'
  | 'IDLE'
  /** WP-2：拿不到 SN / 后端熔断期间，工站对外显示离线（只改展示） */
  | 'WAITING_LABEL'

export type Intent =
  | 'carry'
  | 'work'
  | 'slack'
  | 'toilet'
  | 'smoke'
  | 'meeting'
  | 'lunch'
  | 'off_shift'
  | 'absent'

export type Exec =
  | 'walking'
  | 'waiting'
  | 'busy'
  /** WP-3：正在本工站批量扫出库（画扫码光束） */
  | 'scanning'
  /** WP-3：搬运工在下游逐件扫入库（画扫码光束） */
  | 'scanning_in'
  /** WP-2：写事件失败，举牌等看板恢复（画离线叹号） */
  | 'waiting_label'
  /** WP-6：每日开工前「闭眼点检」（气泡照旧，另画静态「检」角标） */
  | 'inspecting'

export interface Fov {
  /** 朝向，度，0=+x，90=+y（屏幕下方） */
  dir: number
  /** 半径，单位：格 */
  range: number
  /** 半锥角，度 */
  cone: number
}

/** 携带物：模拟器快照 workers[] 扩展字段 `carrying` 的一项（空手时是空数组） */
export interface CarryingItem {
  /** 料号（模拟器口径，如 shell / adapter / box） */
  item: string
  /** 件数 */
  qty: number
}

export interface Worker {
  id: string
  name: string
  role: string
  job?: string
  /** 格子坐标 */
  pos: [number, number]
  facing?: number
  intent?: Intent
  exec?: Exec
  station?: string | null
  bubble?: string | null
  mood?: string | null
  avatar?: string
  tags?: string[]
  fov?: Fov | null
  /**
   * 手里搬的东西（结构化字段，最多 2 项；空手时 `[]`，旧快照缺省）。
   * 缺省就什么都不画 —— 不回退去解析 bubble 文案。
   */
  carrying?: CarryingItem[] | null
}

/** 转料任务：零件由搬运工搬着走（phase: waiting 等搬运工 / toSrc 去取 / toDst 送过去） */
export interface Part {
  sn: number
  type: string
  from: string
  to: string
  pos: [number, number]
  phase?: 'waiting' | 'toSrc' | 'toDst'
  carrier?: string | null
}

export interface Station {
  id: string
  name: string
  auto?: boolean
  kind?: string
  state: StationState
  /** 当前输入/输出缓存件数（快照里是实时缓冲，不是累计） */
  in?: number
  out?: number
  in_cap?: number
  out_cap?: number
  progress?: number
  operator?: string | null
  /** WP-3 快照扩展：未扫码堆积件数（模拟器本地概念，后端不记账）；旧快照没有该字段 */
  unscanned_out?: number
  /** 同上，驼峰兜底（不同模拟器版本拼写不一致） */
  unscannedOut?: number
  /** WP-3 快照扩展：废料框件数 */
  discarded?: number
  /** WP-6：当日开工点检是否已完成（旧快照没有该字段） */
  inspected_today?: boolean
}

/** WP-6：厂区灭火器（pos 为格子坐标） */
export interface Extinguisher {
  id: string
  name?: string
  pos: [number, number]
  owner_id?: string
  inspected_today?: boolean
}

export interface Stats {
  produced: number
  scrapped?: number
  onsite: number
  slacking: number
  caught: number
  conflicts?: number
  wip: number
}

export interface FeedItem {
  t: string
  who?: string
  text: string
}

export interface Snapshot {
  tick: number
  /** 新增：从 0 单调递增的模拟秒 */
  sim_unix?: number
  /** 新增：幻想乡纪年，如「幻想乡 1年1月2日 09:00:00」；旧快照缺失时前端回退 sim_time */
  sim_date?: string
  sim_time: string
  speed?: number
  paused?: boolean
  workers: Worker[]
  stations: Station[]
  parts?: Part[]
  extinguishers?: Extinguisher[]
  stats: Stats
  feed: FeedItem[]
}

/** 带到达时间戳的一帧，用于 100ms 线性插值 */
export interface Frame {
  snap: Snapshot
  at: number
}
