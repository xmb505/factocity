/** 与 docs/AI/事件契约_v0.md 对齐的类型。字段缺失一律当可选处理，缺省不崩。 */

export type StationState =
  | 'RUNNING'
  | 'STARVED'
  | 'BLOCKED'
  | 'UNATTENDED'
  | 'FAULT'
  | 'IDLE'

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

export type Exec = 'walking' | 'waiting' | 'busy'

export interface Fov {
  /** 朝向，度，0=+x，90=+y（屏幕下方） */
  dir: number
  /** 半径，单位：格 */
  range: number
  /** 半锥角，度 */
  cone: number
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
  state: StationState
  in?: number
  out?: number
  in_cap?: number
  out_cap?: number
  progress?: number
  operator?: string | null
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
  sim_time: string
  speed?: number
  paused?: boolean
  workers: Worker[]
  stations: Station[]
  parts?: Part[]
  stats: Stats
  feed: FeedItem[]
}

/** 带到达时间戳的一帧，用于 100ms 线性插值 */
export interface Frame {
  snap: Snapshot
  at: number
}
