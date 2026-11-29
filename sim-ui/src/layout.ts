/** 静态厂区布局（数据复制自 config/factory.json，只读快照；后端快照不含几何信息）。 */
export const GRID = { w: 40, h: 28 }

export interface ZoneDef { id: string; name: string; rect: [number, number, number, number]; outside?: boolean }
export interface StationDef { id: string; name: string; rect: [number, number, number, number] }

export const ZONES: ZoneDef[] = [
  { id: "Z_MEET", name: '早会区', rect: [12, 18, 10, 3] },
  { id: "Z_TOILET", name: '厕所', rect: [3, 18, 3, 3] },
  { id: "Z_WATER", name: '饮水机', rect: [24, 18, 1, 1] },
  { id: "Z_SMOKE", name: '吸烟室', rect: [31, 16, 5, 3] },
  { id: "Z_CANTEEN", name: '食堂（厂外）', rect: [4, 23, 10, 3], outside: true },
  { id: "Z_DORM", name: '宿舍（厂外）', rect: [18, 23, 12, 4], outside: true },
  { id: "Z_GATE", name: '门禁', rect: [18, 21, 4, 1] },
]

/** 主线流向：上一站出料 → 下一站入料；rework 为逆向返修流 */
export interface FlowDef {
  from: string
  to: string
  rework?: boolean
}
export const FLOWS: FlowDef[] = [
  { from: 'ST01', to: 'ST02' },
  { from: 'ST02', to: 'ST03' },
  { from: 'ST03', to: 'ST04' },
  { from: 'ST04', to: 'ST05' },
  { from: 'ST05', to: 'ST06' },
  { from: 'ST06', to: 'ST07' },
  { from: 'ST07', to: 'ST08' },
  { from: 'ST08', to: 'ST09' },
  { from: 'ST06', to: 'ST10', rework: true },
]

/** 班组长 / 安全员巡逻路线（waypoint 为格坐标） */
export interface PatrolDef {
  id: 'lead' | 'safety'
  label: string
  points: [number, number][]
}
export const PATROLS: PatrolDef[] = [
  {
    id: 'lead',
    label: '班长巡逻',
    points: [
      [12, 16], [22, 16], [33, 16], [33, 8], [22, 8], [12, 8],
    ],
  },
  {
    id: 'safety',
    label: '安全员巡逻',
    points: [
      [4, 16], [20, 21], [34, 15], [24, 7], [6, 7],
    ],
  },
]

export const STATION_RECTS: Record<string, StationDef> = {
  ST01: { id: "ST01", name: '香霖堂批发市场', rect: [2, 3, 6, 4] },
  ST02: { id: "ST02", name: '外壳注塑', rect: [10, 3, 4, 4] },
  ST03: { id: "ST03", name: '去毛刺/试装', rect: [16, 3, 3, 4] },
  ST04: { id: "ST04", name: '主板入壳+天线', rect: [22, 3, 6, 4] },
  ST05: { id: "ST05", name: '刷 OpenWRT', rect: [31, 3, 4, 4] },
  ST06: { id: "ST06", name: '功能测试', rect: [31, 10, 4, 4] },
  ST07: { id: "ST07", name: '装电源/配件', rect: [25, 10, 4, 4] },
  ST08: { id: "ST08", name: '包装装箱', rect: [19, 10, 4, 4] },
  ST09: { id: "ST09", name: '成品仓/OQC', rect: [12, 10, 4, 4] },
  ST10: { id: "ST10", name: '是非曲直厅', rect: [6, 10, 4, 4] },
}

/** 各站可点检的品类 = requires ∪ produces（与后端 config/factory.json、engine.Station.types 同口径） */
export const STATION_ITEMS: Record<string, string[]> = {
  ST01: ['pcb', 'shell_raw', 'adapter', 'box'],
  ST02: ['shell_raw', 'shell'],
  ST03: ['shell', 'shell_ok'],
  ST04: ['shell_ok', 'pcb', 'router_bare'],
  ST05: ['router_bare', 'router_fw'],
  ST06: ['router_fw', 'router_tested'],
  ST07: ['router_tested', 'adapter', 'router_kit'],
  ST08: ['router_kit', 'box', 'router_packed'],
  ST09: ['router_packed'],
  ST10: [],
}
