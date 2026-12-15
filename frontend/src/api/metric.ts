import { http, type Page } from '@/api/http'

export interface Metric {
  id?: number
  code?: string
  name: string
  /** atomic=原子 / derived=派生 / composite=复合 */
  metricType: string
  unit?: string | null
  /** day/week/month/quarter/year/realtime */
  period: string
  domain?: string | null
  /** L1 公开 / L2 内部 / L3 敏感 / L4 机密 */
  securityLevel: string
  dimensions: string[]
  sourceTables: string[]
  /** 血缘：派生指标→所基于的原子指标（0~1 个）；复合指标→参与计算的派生指标（至少 1 个）；原子指标为空 */
  dependsOn?: number[] | null
  /** 只在批量登记时用：依赖同一批里的其他指标（它们在请求里的下标），后端先登记被依赖的再填进去 */
  dependsOnBatch?: number[]
  caliber?: string | null
  caliberSql?: string | null
  pluginId?: number | null
  timeColumn?: string | null
  synonyms: string[]
  /** active/draft/disabled */
  status: string
  /** manual/ai_generated/sql_import/ai_auto（按提问频次自动解析） */
  source?: string
  indexStatus?: string
  useCount?: number
  /** 最近一次被使用：真人问数命中（不含评测 / RSI）、试跑口径、定时任务取数 */
  lastUsedAt?: string | null
  /** 最近一次有人维护：修改指标，或在低频清理里点「还要用」 */
  lastMaintainedAt?: string | null
  /** 在指标白名单里（原「长期保留」）：不参与低频清理和指标治理 */
  keepForever?: boolean
  whitelistReason?: string | null
  whitelistedAt?: string | null
  /** 低频清理：被标记为待清理后，到这一天移进回收站 */
  cleanupAt?: string | null
  createdAt?: string
  updatedAt?: string
}

export interface MetricQuery { q?: string; domain?: string; type?: string; status?: string; source?: string; pluginId?: number; page?: number; size?: number }

export interface VerifyResult {
  ok: boolean
  columns?: { name: string; type?: string }[] | string[]
  rows?: any[][]
  row_count?: number
  rowCount?: number
  truncated?: boolean
  finalSql?: string
  final_sql?: string
  applied?: any[]
  violations?: any[]
  masked?: string[]
  error?: string | null
  duration_ms?: number
  durationMs?: number
}

/** 批量登记结果；batchIndex 是这条在请求里的下标 */
export interface BatchResult {
  saved: (Metric & { batchIndex?: number })[]
  failed: { name: string; error: string; batchIndex?: number }[]
}

/** 血缘图的一个节点：数据表或指标 */
export interface LineageNode {
  key: string
  kind: 'table' | 'metric'
  name: string
  id?: number
  code?: string
  metricType?: string
  status?: string
  unit?: string | null
  domain?: string | null
  caliber?: string | null
  /** 当前查看的指标 */
  focus?: boolean
}
export interface MetricLineage {
  focusId: number
  nodes: LineageNode[]
  edges: { from: string; to: string }[]
  /** 上游指标个数、下游指标个数（不含数据表和自己） */
  upstream: number
  downstream: number
  /** 上下游太多，只取了前 60 个指标 */
  truncated?: boolean
}

/** 选依赖用的轻量指标信息 */
export interface MetricOption { id: number; code: string; name: string; metricType: string; domain?: string | null; status?: string }

export const metricApi = {
  lineage: (id: number) => http.get<MetricLineage>(`/metrics/${id}/lineage`),
  options: (type?: string) => http.get<MetricOption[]>('/metrics/options', type ? { type } : undefined),
  list: (q: MetricQuery) => http.get<Page<Metric>>('/metrics', q),
  get: (id: number) => http.get<Metric>(`/metrics/${id}`),
  create: (d: Metric) => http.post<Metric>('/metrics', d),
  update: (id: number, d: Metric) => http.put<Metric>(`/metrics/${id}`, d),
  remove: (id: number) => http.del(`/metrics/${id}`),
  aiRegister: (d: { sql: string; pluginId?: number | null; hint?: string }) => http.post<{ metrics: any[]; usage?: any }>('/metrics/ai-register', d),
  batch: (metrics: Metric[], source = 'sql_import') => http.post<BatchResult>('/metrics/batch', { metrics, source }),
  verify: (id: number) => http.post<VerifyResult>(`/metrics/${id}/verify`, {}, { silent: true }),
  domains: () => http.get<string[]>('/metrics/domains'),
  stats: () => http.get<any>('/metrics/stats', undefined, { silent: true }),
  reindex: () => http.post<any>('/metrics/reindex'),
}

export const METRIC_TYPES = [
  { value: 'atomic', label: '原子' },
  { value: 'derived', label: '派生' },
  { value: 'composite', label: '复合' },
]
export const PERIODS = [
  { value: 'day', label: '日' },
  { value: 'week', label: '周' },
  { value: 'month', label: '月' },
  { value: 'quarter', label: '季' },
  { value: 'year', label: '年' },
  { value: 'realtime', label: '实时' },
]
export const SECURITY_LEVELS = [
  { value: 'L1', label: 'L1 公开' },
  { value: 'L2', label: 'L2 内部' },
  { value: 'L3', label: 'L3 敏感' },
  { value: 'L4', label: 'L4 机密' },
]
export const METRIC_STATUS = [
  { value: 'active', label: '生效' },
  { value: 'draft', label: '草稿' },
  { value: 'disabled', label: '停用' },
]
export const METRIC_SOURCES = [
  { value: 'manual', label: '人工登记' },
  { value: 'ai_generated', label: 'AI 生成' },
  { value: 'sql_import', label: 'SQL 导入' },
  { value: 'ai_auto', label: '自动解析' },
]

export const labelOf = (list: { value: string; label: string }[], v?: string | null) => list.find((x) => x.value === v)?.label || v || '-'

/** 逗号/顿号/换行分隔的文本 -> 去重数组 */
export function splitList(text: string | null | undefined): string[] {
  const out: string[] = []
  String(text || '').split(/[,，、;；\n]/).map((s) => s.trim()).filter(Boolean).forEach((s) => { if (!out.includes(s)) out.push(s) })
  return out
}

/** 后端可能返回数组，也可能是逗号分隔字符串 */
export function asList(v: any): string[] {
  if (Array.isArray(v)) return v.map((x) => String(x)).filter((s) => s.trim() !== '')
  if (typeof v === 'string') return splitList(v)
  return []
}

/** 统计接口的宽松读取：group 可以是 {key: n} 也可以是 [{key|name|..., count}] */
export function statCount(group: any, key: string): number {
  if (!group) return 0
  if (Array.isArray(group)) {
    const hit = group.find((x) => x && [x.key, x.name, x.type, x.metricType, x.source, x.status, x.domain, x.label].includes(key))
    if (!hit) return 0
    return Number(hit.count ?? hit.cnt ?? hit.total ?? hit.num ?? hit.value ?? 0) || 0
  }
  if (typeof group === 'object') return Number(group[key] ?? 0) || 0
  return 0
}
