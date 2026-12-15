import { http } from '@/api/http'

/**
 * 指标物化加速：读 OLAP 表（Doris / StarRocks）的指标自动建异步物化视图，查询由引擎透明改写到视图上。
 * 非 OLAP 数据源（MySQL / Hive / JDBC / 自定义 MCP）不提供；ClickHouse 的物化视图不会自动改写查询，暂不自动建。
 */

export type MvStatus =
  | 'na' | 'nosource' | 'inactive' | 'unsupported' | 'none'
  | 'pending' | 'building' | 'ready' | 'stale' | 'failed' | 'skipped' | 'off'

export interface MvConfig {
  spaceId: string
  autoCreate: boolean
  /** hourly / daily@HH:mm / manual */
  refresh: string
  maxDims: number
  ndvLimit: number
  skipLowGain: boolean
}

/** 指标列表里每个指标的数据源与加速摘要 */
export interface MvSummary {
  metricId: number
  defaultSource: boolean
  pluginId?: number
  pluginName?: string
  engine?: string
  olap: boolean
  status: MvStatus
  message?: string | null
  mvName?: string | null
  mvDatabase?: string | null
  rowsCount?: number
  baseRows?: number
  lastRefreshAt?: string
  hit?: boolean
  allHit?: boolean
  mvMs?: number
  baseMs?: number
  same?: boolean
}

export interface MvDim { name: string; ndv?: number | null; comment?: string; picked?: boolean }

export interface MvVerifyQuery {
  label: string
  sql: string
  hit?: boolean
  mv_ms?: number
  base_ms?: number
  same?: boolean
  rows?: number
  error?: string
}

export interface MvVerify {
  hit: boolean
  all_hit: boolean
  same?: boolean | null
  mv_ms: number
  base_ms: number
  queries: MvVerifyQuery[]
}

export interface MvRecord {
  id?: number
  metricId: number
  pluginId?: number | null
  engine?: string | null
  mvName?: string | null
  mvDatabase?: string | null
  baseTable?: string | null
  timeColumn?: string | null
  timeKind?: string | null
  dims?: MvDim[] | null
  customDims?: string[] | null
  plan?: {
    candidates?: MvDim[]
    distinct?: string[]
    aggs?: string[]
    conds?: string[]
    notes?: string[]
    est_rows_30d?: number | null
    base_rows_30d?: number | null
    partitioned?: boolean
  } | null
  definition?: string | null
  ddl?: string | null
  refresh: string
  status: MvStatus
  message?: string | null
  rowsCount?: number | null
  baseRows?: number | null
  lastRefreshAt?: string | null
  verify?: MvVerify | null
  verifiedAt?: string | null
  checkedAt?: string | null
  updatedAt?: string | null
}

export interface MvDetail {
  metricId: number
  metricName: string
  defaultSource: boolean
  pluginId?: number
  pluginName?: string
  engine?: string
  olap: boolean
  canBuild: boolean
  gate?: string
  gateMessage?: string
  defaultRefresh: string
  mv: MvRecord
}

export interface MvPlan {
  supported: boolean
  reason?: string
  engine?: string
  mv_name?: string
  mv_database?: string
  base_table?: string
  dims?: MvDim[]
  candidates?: MvDim[]
  ddl?: string
  notes?: string[]
  est_rows_30d?: number | null
  base_rows_30d?: number | null
}

export const metricMvApi = {
  list: () => http.get<{ config: MvConfig; items: MvSummary[] }>('/metric-mv'),
  saveConfig: (c: Partial<MvConfig>) => http.put<MvConfig>('/metric-mv/config', c),
  detail: (metricId: number, live = true) => http.get<MvDetail>(`/metric-mv/${metricId}`, { live }),
  plan: (metricId: number, body: { dims?: string[]; refresh?: string }) => http.post<MvPlan>(`/metric-mv/${metricId}/plan`, body),
  build: (metricId: number, body: { dims?: string[]; refresh?: string } = {}) => http.post<MvDetail>(`/metric-mv/${metricId}/build`, body),
  refresh: (metricId: number, complete = false) => http.post<MvDetail>(`/metric-mv/${metricId}/refresh${complete ? '?complete=true' : ''}`),
  verify: (metricId: number) => http.post<MvDetail>(`/metric-mv/${metricId}/verify`),
  off: (metricId: number) => http.del<MvDetail>(`/metric-mv/${metricId}`),
  buildAll: () => http.post<{ queued: number }>('/metric-mv/build-all'),
}

export const ENGINE_LABEL: Record<string, string> = {
  doris: 'Doris', starrocks: 'StarRocks', clickhouse: 'ClickHouse', mysql: 'MySQL', hive: 'Hive', custom: '自定义 MCP',
}
export const OLAP_ENGINES = ['doris', 'starrocks', 'clickhouse']
export const isOlap = (engine?: string | null) => !!engine && OLAP_ENGINES.includes(engine.toLowerCase())
export const engineLabel = (engine?: string | null) => (engine ? ENGINE_LABEL[engine.toLowerCase()] || engine : '')

/** 加速状态的文字和颜色（tag 类名） */
export const MV_STATUS: Record<MvStatus, { label: string; tag: string }> = {
  na: { label: '不提供', tag: '' },
  nosource: { label: '没有数据源', tag: '' },
  inactive: { label: '指标未启用', tag: '' },
  unsupported: { label: '不支持', tag: 'tag-orange' },
  none: { label: '未建', tag: '' },
  pending: { label: '排队中', tag: 'tag-blue' },
  building: { label: '建视图中', tag: 'tag-blue' },
  ready: { label: '已加速', tag: 'tag-green' },
  stale: { label: '待刷新', tag: 'tag-orange' },
  failed: { label: '失败', tag: 'tag-red' },
  skipped: { label: '收益低未建', tag: '' },
  off: { label: '已关闭', tag: '' },
}

export const REFRESH_OPTIONS = [
  { value: 'hourly', label: '每小时增量刷新' },
  { value: 'daily', label: '每天定时刷新' },
  { value: 'manual', label: '只手动刷新' },
]

export function describeRefresh(r?: string | null) {
  if (!r || r === 'hourly') return '每小时增量刷新'
  if (r === 'manual') return '只手动刷新'
  if (r.startsWith('daily@')) return `每天 ${r.slice(6)} 刷新`
  return r
}
