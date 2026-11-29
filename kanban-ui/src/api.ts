/**
 * 唯一数据源：看板后端 /api/v1。
 * 只允许 GET state / stream / items / health 与三个班长写端点。
 */
import type {
  ConfirmLostResp,
  HealthFrame,
  ItemDetail,
  QaFault,
  QaResolveResp,
  QaResult,
  Result,
  ReviveResp,
  SpotCheckResp,
  StateFrame,
  WorkersFrame,
} from './types'

export const API = '/api/v1'

const DEFAULT_TIMEOUT = 8000

function withTimeout(ms: number): { signal: AbortSignal; done: () => void } {
  const ctrl = new AbortController()
  const timer = window.setTimeout(() => ctrl.abort(), ms)
  return { signal: ctrl.signal, done: () => window.clearTimeout(timer) }
}

async function call<T>(
  method: 'GET' | 'POST',
  path: string,
  body?: unknown,
  timeout = DEFAULT_TIMEOUT,
): Promise<Result<T>> {
  const { signal, done } = withTimeout(timeout)
  try {
    const res = await fetch(path, {
      method,
      signal,
      headers: body === undefined ? undefined : { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body),
    })
    const text = await res.text()
    let json: any = null
    try {
      json = text ? JSON.parse(text) : null
    } catch {
      json = null
    }
    if (!res.ok || !json || json.ok === false) {
      const err = json && json.error ? json.error : null
      return {
        ok: false,
        http: res.status,
        error: {
          code: err?.code || (res.status === 0 ? 'NETWORK' : `HTTP_${res.status}`),
          message: err?.message || (text ? text.slice(0, 160) : `${method} ${path} 失败`),
          field: err?.field,
        },
      }
    }
    return { ok: true, data: json as T }
  } catch (e: any) {
    const aborted = e?.name === 'AbortError'
    return {
      ok: false,
      http: 0,
      error: {
        code: aborted ? 'TIMEOUT' : 'NETWORK',
        message: aborted
          ? `请求超时（${timeout}ms）：${path}`
          : `无法连接看板后端：${e?.message || path}`,
      },
    }
  } finally {
    done()
  }
}

export const fetchHealth = () => call<HealthFrame>('GET', `${API}/health`, undefined, 4000)
export const fetchWorkers = () => call<WorkersFrame>('GET', `${API}/workers`, undefined, 4000)
export const fetchState = () => call<StateFrame>('GET', `${API}/kanban/state`, undefined, 5000)
export const fetchItem = (serial: string) =>
  call<ItemDetail>('GET', `${API}/items/${encodeURIComponent(serial)}`, undefined, 6000)

export const postRevive = (serial_no: string, sim_unix: number) =>
  call<ReviveResp>('POST', `${API}/supervisor/revive`, {
    serial_no,
    mode: 'lost',
    sim_unix,
  })

export interface SpotCheckPayload {
  station_id: string
  item_type: string
  report: string
  sim_unix: number
  accountable_worker_id?: string
}

export const postSpotCheck = (p: SpotCheckPayload) =>
  call<SpotCheckResp>('POST', `${API}/supervisor/spot_check`, {
    station_id: p.station_id,
    item_type: p.item_type,
    delta: -1,
    report: p.report,
    sim_unix: p.sim_unix,
    ...(p.accountable_worker_id ? { accountable_worker_id: p.accountable_worker_id } : {}),
  })

export interface ConfirmLostPayload {
  serial_no: string
  /** 操办班长工号；留空由后端回落默认（班长 W01）。 */
  operator_id?: string
  sim_unix: number
  report: string
}

/** 班长复核丢失：仅 state=lost 可调用，成功后扣出库人工资，下游扫入自动冲正。 */
export const postConfirmLost = (p: ConfirmLostPayload) =>
  call<ConfirmLostResp>('POST', `${API}/supervisor/confirm_lost`, {
    serial_no: p.serial_no,
    sim_unix: p.sim_unix,
    report: p.report,
    ...(p.operator_id ? { operator_id: p.operator_id } : {}),
  })

export const postQaResolve = (
  serial_no: string,
  result: QaResult,
  sim_unix: number,
  fault_type?: QaFault,
) =>
  call<QaResolveResp>('POST', `${API}/qa/resolve`, {
    serial_no,
    result,
    sim_unix,
    ...(fault_type ? { fault_type } : {}),
  })

export const streamUrl = () => `${API}/kanban/stream`
