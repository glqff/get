import { http } from '@/api/http'

/**
 * 低频指标自动清理：长期没人用的指标先标记「待清理」，宽限期满移进回收站，回收站保留期满彻底删除。
 * 「使用」= 真人问数命中（不含评测 / RSI）、试跑口径、定时任务取数；修改指标、点「还要用」也重新计时。
 * 按指标域区分治理：每个指标域可以单独设闲置天数、宽限期、回收站保留天数（留空跟默认），也可以整个域不参与清理。
 * 指标白名单（原「长期保留」）：白名单里的指标不参与低频清理，治理日报的待治理不列它，自动解析也不改它。
 * 指标域的键：没有指标域的指标归「未分域」，键是空串 ''；接口的 domain 参数不传 = 全部指标域。
 */

export interface CleanupConfig {
  spaceId: string
  enabled: boolean
  /** 连续多少天没人使用算低频（默认 360） */
  idleDays: number
  /** 标记待清理后再等多少天移进回收站（默认 30，0 = 直接移进回收站） */
  graceDays: number
  /** 回收站保留多少天（默认 30） */
  retentionDays: number
  /** HH:mm，每天几点检查 */
  runTime: string
  lastRunDate?: string | null
  lastRunAt?: string | null
  lastStats?: (CleanupStats & { trigger?: string; domain?: string }) | null
}

export interface CleanupStats {
  total: number
  idle: number
  exempt: number
  flagged: number
  unflagged: number
  recycled: number
  purged: number
}

/** 一个指标（或一个指标域）实际生效的规则：own = 这个指标域有单独设置 */
export interface CleanupPolicy {
  enabled: boolean
  idleDays: number
  graceDays: number
  retentionDays: number
  own: boolean
}

/** 指标域的单独设置：天数为 null 的项跟空间默认 */
export interface DomainRule {
  enabled: boolean
  idleDays: number | null
  graceDays: number | null
  retentionDays: number | null
  updatedAt?: string | null
}

/** 一个指标域的汇总（domain 为 '' 是未分域） */
export interface DomainSummary {
  domain: string
  label: string
  metrics: number
  idle: number
  flagged: number
  whitelisted: number
  exempt: number
  recycle: number
  policy: CleanupPolicy
  rule: DomainRule | null
}

export interface CleanupMetric {
  id: number
  code: string
  name: string
  domain?: string | null
  status: string
  useCount: number
  activeAt?: string | null
  lastUsedAt?: string | null
  lastMaintainedAt?: string | null
  createdAt?: string | null
  idleDays: number
  /** 在白名单里（keepForever 是旧字段名，同一个意思） */
  whitelisted: boolean
  keepForever: boolean
  whitelistReason?: string | null
  whitelistedBy?: number | null
  whitelistedByName?: string | null
  whitelistedAt?: string | null
  /** 按所在指标域的规则：闲置多少天算低频、宽限期、是否单独设置 */
  idleLimit: number
  graceDays: number
  ownRule: boolean
  cleanupAt?: string
  daysLeft?: number
  daysToFlag?: number
  /** 不参与清理的类型：whitelist 白名单 / domain 所在指标域不参与 / task 定时任务在监控 / lineage 被其他指标依赖 */
  exemptKind?: 'whitelist' | 'domain' | 'task' | 'lineage' | string
  exemptReason?: string
  reason?: string
}

export interface RecycleItem {
  id: number
  metricId: number
  code: string
  name: string
  domain?: string | null
  reason?: string | null
  idleDays?: number | null
  lastActiveAt?: string | null
  deletedBy?: number | null
  deletedByName?: string | null
  deletedAt?: string | null
  purgeAt?: string | null
  daysLeft: number
  caliber?: string | null
  caliberSql?: string | null
}

export interface CleanupLog {
  id: number
  metricId?: number | null
  code?: string | null
  name?: string | null
  action: 'flagged' | 'unflagged' | 'kept' | 'pinned' | 'unpinned' | 'recycled' | 'restored' | 'purged' | 'rule' | string
  detail?: string | null
  operatorId?: number | null
  operatorName?: string | null
  createdAt: string
}

export interface CleanupOverview {
  config: CleanupConfig
  /** 当前看的指标域：null = 全部，'' = 未分域 */
  scope: string | null
  /** 当前指标域实际生效的规则（看全部时为 null） */
  scopePolicy: CleanupPolicy | null
  nextRunAt?: string | null
  stats: { total: number; idle: number; flagged: number; pinned: number; whitelisted: number; exempt: number; neverUsed: number; recycle: number }
  /** 每个指标域的汇总和规则（不受当前指标域影响），未分域排最后 */
  domains: DomainSummary[]
  flagged: CleanupMetric[]
  idle: CleanupMetric[]
  whitelist: CleanupMetric[]
  recycle: RecycleItem[]
  logs: CleanupLog[]
}

export interface CleanupRun {
  dryRun: boolean
  scope: string | null
  stats: CleanupStats
  flag: CleanupMetric[]
  unflag: CleanupMetric[]
  recycle: CleanupMetric[]
  purge: { id: number; code: string; name: string; domain?: string | null; deletedAt?: string }[]
}

export interface DomainRuleBody {
  domain: string
  enabled: boolean
  idleDays: number | null
  graceDays: number | null
  retentionDays: number | null
}

/** 未分域的键是空串，查询参数要原样带上（http 的 query 会丢掉空串，这里手拼） */
const domainQs = (domain: string | null | undefined, lead: '?' | '&') => (domain === null || domain === undefined ? '' : `${lead}domain=${encodeURIComponent(domain)}`)

export const metricCleanupApi = {
  overview: (domain?: string | null) => http.get<CleanupOverview>(`/metric-cleanup${domainQs(domain, '?')}`),
  saveConfig: (c: Partial<CleanupConfig>) => http.put<CleanupConfig>('/metric-cleanup/config', c),
  run: (dryRun: boolean, domain?: string | null) => http.post<CleanupRun>(`/metric-cleanup/run?dryRun=${dryRun}${domainQs(domain, '&')}`),
  saveRule: (r: DomainRuleBody) => http.put('/metric-cleanup/domain-rules', r),
  removeRule: (domain: string) => http.del(`/metric-cleanup/domain-rules${domainQs(domain, '?')}`),
  keep: (metricId: number) => http.post(`/metric-cleanup/metrics/${metricId}/keep`),
  addWhitelist: (metricIds: number[], reason?: string) => http.post<{ added: number; skipped: number }>('/metric-cleanup/whitelist', { metricIds, reason: reason || null }),
  removeWhitelist: (metricId: number) => http.del(`/metric-cleanup/whitelist/${metricId}`),
  recycle: (metricId: number) => http.post(`/metric-cleanup/metrics/${metricId}/recycle`),
  restore: (recycleId: number) => http.post<{ id: number; code: string; name: string }>(`/metric-cleanup/recycle/${recycleId}/restore`),
  purge: (recycleId: number) => http.del(`/metric-cleanup/recycle/${recycleId}`),
}

export const domainLabel = (d?: string | null) => (d ? d : '未分域')

export const CLEANUP_ACTIONS: Record<string, { label: string; tag: string }> = {
  flagged: { label: '标记待清理', tag: 'tag-orange' },
  unflagged: { label: '取消标记', tag: 'tag-green' },
  kept: { label: '还要用', tag: 'tag-green' },
  pinned: { label: '加入白名单', tag: 'tag-blue' },
  unpinned: { label: '移出白名单', tag: '' },
  recycled: { label: '移进回收站', tag: 'tag-red' },
  restored: { label: '恢复', tag: 'tag-green' },
  purged: { label: '彻底删除', tag: 'tag-red' },
  rule: { label: '指标域设置', tag: 'tag-purple' },
}

/** 「不参与清理」的类型 → 标签 */
export const EXEMPT_KINDS: Record<string, { label: string; tag: string }> = {
  whitelist: { label: '白名单', tag: 'tag-blue' },
  domain: { label: '指标域不参与', tag: 'tag-purple' },
  task: { label: '定时任务在用', tag: '' },
  lineage: { label: '被其他指标依赖', tag: '' },
}
