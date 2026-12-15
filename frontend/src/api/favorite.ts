import { http } from '@/api/http'
import type { ChartSpec } from '@/components/chart/chartOptions'

export type FavoriteType = 'chart' | 'table' | 'sql' | 'insight' | 'summary'

export interface SqlStep {
  id: string
  purpose?: string
  title?: string
  server?: string
  database?: string
  sql: string
  explain?: string
  rows?: number
  /** 按键关联的步骤在绑定上一步结果之前的 SQL（带 {{s1.col}}），重新取数时重新代入 */
  template?: string | null
  x?: string | null
  y?: string[]
  y_labels?: string[]
  x_label?: string
  unit?: string
}

export interface FavoriteTable {
  title?: string
  columns: { name: string; label?: string; type?: string }[]
  rows: any[][]
  total?: number
  shown?: number
  csv?: { file_id?: string; name?: string; rows?: number; capped?: boolean }
  /** 报表里限制了显示行数时：快照里实际保存的行数 */
  snapshot_rows?: number
  /** 报表里过滤过：过滤前快照里的行数 */
  filtered_from?: number
}

/** 收藏快照：由问数页从回合结果里截取（见 docs/dev-contracts.md §3.3） */
export interface FavoritePayload {
  itemType: FavoriteType
  question: string
  rewritten?: string
  turn_intent?: string
  chart?: ChartSpec
  chart_type?: string
  table?: FavoriteTable
  /** 展示用：这条收藏自己的那一步（或几步）SQL */
  sql_steps?: SqlStep[]
  /** 重新取数用：产生它的那一轮问数的全部步骤（关键数字要靠合计 / 上一周期那几步重算） */
  run_steps?: SqlStep[]
  /** 跨表分段查询在内存里合并的方式 */
  combine?: any
  /** 关键数字的指标名、单位、数量是否可相加 */
  kpi_meta?: { name?: string; unit?: string; additive?: boolean } | null
  /** 最近一次重新取数的提示 */
  refresh_notes?: string[]
  /** insight / summary：Markdown */
  text?: string
  metrics?: any[]
  kpis?: any[]
  time_range?: any
  filters?: any[]
  server_key?: string
  refreshed_at?: string
}

export interface Favorite {
  id: number
  spaceId?: string
  userId?: number
  title: string
  itemType: FavoriteType
  folder?: string | null
  tags?: string[] | null
  sessionId?: string | null
  turnId?: number | null
  payload: FavoritePayload
  createdAt?: string
  updatedAt?: string
}

export const FAVORITE_TYPES: { value: FavoriteType; label: string; tag: string }[] = [
  { value: 'chart', label: '图表', tag: 'tag-blue' },
  { value: 'table', label: '表格', tag: 'tag-cyan' },
  { value: 'sql', label: 'SQL', tag: 'tag-purple' },
  { value: 'insight', label: '分析', tag: 'tag-orange' },
  { value: 'summary', label: '总结', tag: 'tag-green' },
]

/** 能不能「重新取数」：保存了 SQL 的图表 / 表格 / SQL 收藏 */
export function canRefresh(f?: Favorite | null): boolean {
  if (!f || f.itemType === 'insight' || f.itemType === 'summary') return false
  const p = f.payload || ({} as FavoritePayload)
  return (p.run_steps?.length || 0) > 0 || (p.sql_steps?.length || 0) > 0
}

/** 时间范围的简短写法：同一年只写 月-日 */
export function rangeText(tr?: { start?: string; end?: string } | null): string {
  if (!tr || !tr.start) return ''
  const y = String(new Date().getFullYear())
  const short = (d: string) => (d.startsWith(y + '-') ? d.slice(5, 10) : d.slice(0, 10))
  return !tr.end || tr.start === tr.end ? short(tr.start) : `${short(tr.start)} ~ ${short(tr.end)}`
}

export function favType(t?: string): { value: string; label: string; tag: string } {
  return FAVORITE_TYPES.find((x) => x.value === t) || { value: t || '', label: t || '其他', tag: '' }
}

/** 列表接口可能返回数组，也可能返回分页对象，这里统一成数组 */
export function asList<T = any>(r: any): T[] {
  if (Array.isArray(r)) return r
  if (r && Array.isArray(r.records)) return r.records
  return []
}

/** 分页接口可能返回数组，这里统一成分页对象 */
export function asPage<T = any>(r: any, page = 1, size = 20): { records: T[]; total: number; page: number; size: number } {
  if (Array.isArray(r)) return { records: r, total: r.length, page, size }
  return {
    records: Array.isArray(r?.records) ? r.records : [],
    total: Number(r?.total) || 0,
    page: Number(r?.page) || page,
    size: Number(r?.size) || size,
  }
}

export function normalizeFavorite(f: any): Favorite {
  const payload = f && f.payload && typeof f.payload === 'object' ? f.payload : { itemType: f?.itemType, question: '' }
  return {
    ...f,
    itemType: f?.itemType || payload.itemType,
    tags: Array.isArray(f?.tags) ? f.tags : [],
    payload,
  }
}

export const favoriteApi = {
  /** 我的全部收藏（数量不大，过滤与搜索在前端做） */
  async list(q: { type?: string; q?: string; folder?: string | null } = {}): Promise<Favorite[]> {
    const r = await http.get<any>('/favorites', { type: q.type, q: q.q, folder: q.folder, size: 500 })
    return asList(r).map(normalizeFavorite)
  },
  async folders(): Promise<string[]> {
    const r = await http.get<any>('/favorites/folders', undefined, { silent: true })
    return asList<any>(r)
      .map((x) => (typeof x === 'string' ? x : x?.folder || x?.name || ''))
      .filter((x) => !!x)
  },
  create: (body: { turnId?: number | null; itemType: FavoriteType; title: string; payload: FavoritePayload; folder?: string | null; tags?: string[] }) =>
    http.post<Favorite>('/favorites', body),
  update: (id: number, body: { title?: string; folder?: string | null; tags?: string[] }) => http.put<Favorite>(`/favorites/${id}`, body),
  remove: (id: number) => http.del(`/favorites/${id}`),
  /**
   * 用保存的 SQL 重新取数，返回更新后的收藏。
   * shiftDays：把时间范围整体平移这么多天；endDate：把时间范围的结束日期对齐到这一天（天数不变）。
   */
  refresh: (id: number, opts?: { shiftDays?: number; endDate?: string }) => http.post<any>(`/favorites/${id}/refresh`, opts || {}),
}
