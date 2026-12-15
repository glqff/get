import { http } from '@/api/http'

/** 指标治理：按提问频次自动解析、治理推送、阈值定时任务 */

export interface AutoConfig {
  spaceId: string
  enabled: boolean
  /** HH:mm：每天几点解析前一天（T）的问数记录 */
  runTime: string
  windowDays: number
  /** 多人条件：提问人数 > uvGt 且提问次数 > countGt */
  uvGt: number
  countGt: number
  /** 单人条件：同一个人提问次数 > singleGt */
  singleGt: number
  publishStatus: 'active' | 'draft'
  lastBizDate?: string | null
  running?: boolean
  nextRunAt?: string | null
}

export interface ParseStats {
  turns?: number
  occurrences?: number
  noSql?: number
  candidates?: number
  qualified?: number
  created?: number
  sameExists?: number
  distinguished?: number
  failed?: number
}

export interface ParseRun {
  id: number
  bizDate: string
  triggerType: 'schedule' | 'manual'
  status: 'running' | 'success' | 'failed'
  stats?: ParseStats | null
  error?: string | null
  inputTokens: number
  outputTokens: number
  startedAt: string
  finishedAt?: string | null
}

export interface Candidate {
  id: number
  name: string
  nameVariants: string[]
  uv: number
  askCount: number
  maxUserCount: number
  qualified: boolean
  /** created=新登记 / same_exists=已有同口径 / below=未达条件 / failed=解析失败 */
  decision: 'created' | 'same_exists' | 'below' | 'failed'
  metricId?: number | null
  domain?: string | null
  finalName?: string | null
  similar: { code: string; name: string; diff: string }[]
  reason?: string | null
  definition?: { caliber?: string; caliber_sql?: string; unit?: string } | null
  samples: { turnId: number; question: string }[]
  metric?: { id: number; code: string; name: string; status: string }
}

export type TaskKind = 'governance' | 'alert'

export interface AlertConfig {
  dimension: string
  topN: number
  windowDays: number
  /** value=最新值与阈值比较 / dod_pct=较前一天的变化率（%）与阈值比较 */
  mode: 'value' | 'dod_pct'
  op: 'gt' | 'gte' | 'lt' | 'lte'
  threshold: number | null
  /** latest=数据里最近的一天 / yesterday=昨天 */
  evalDay: 'latest' | 'yesterday'
  chartType: 'line' | 'bar'
  /** triggered=只在触发时推送 / always=每次都推送 */
  pushWhen: 'triggered' | 'always'
  customSql: string
}

export interface MetricTask {
  id?: number
  kind: TaskKind
  name: string
  domain?: string | null
  metricId?: number | null
  config: any
  /** 5 段 cron：分 时 日 月 周 */
  cron: string
  channelId: string
  chatId?: string | null
  enabled: boolean
  nextRunAt?: string | null
  lastRunAt?: string | null
  lastStatus?: 'sent' | 'quiet' | 'failed' | null
  lastMessage?: string | null
  ownerId?: number
  ownerName?: string
  canEdit?: boolean
  channel?: { id: string; name: string; type: string; status: string }
  metric?: { id: number; code: string; name: string; unit: string; dimensions: string[] }
}

export interface CardColumn { key: string; label: string; type: 'text' | 'number' | 'tag'; precision?: number; unit?: string }
export interface CardTable { title?: string; columns: CardColumn[]; rows: Record<string, any>[] }
export interface CardChart {
  type: 'line' | 'bar'
  title?: string
  unit?: string
  categories: string[]
  series: { name: string; data: (number | null)[] }[]
  threshold?: number | null
  threshold_label?: string
}
export interface Card {
  title: string
  level: 'alert' | 'warn' | 'ok' | 'info'
  summary?: string
  tables?: CardTable[]
  chart?: CardChart | null
  link?: string
  footer?: string
}

export interface TaskRun {
  id: number
  triggerType: 'schedule' | 'manual'
  status: 'sent' | 'quiet' | 'failed'
  triggered: boolean
  summary?: string | null
  card?: Card | null
  error?: string | null
  durationMs: number
  startedAt: string
}

export interface Preview {
  card: Card
  triggered: boolean
  push: boolean
  summary: string
  channelType: string
  channelName: string
  render?: { type: string; payload: any; image?: string; image_note?: string }
  renderError?: string
}

export const metricOpsApi = {
  config: () => http.get<AutoConfig>('/metric-auto/config'),
  saveConfig: (c: Partial<AutoConfig>) => http.put<AutoConfig>('/metric-auto/config', c),
  run: (bizDate: string) => http.post<{ runId: number; bizDate: string }>('/metric-auto/run', { bizDate }),
  runs: () => http.get<ParseRun[]>('/metric-auto/runs'),
  runDetail: (id: number) => http.get<{ run: ParseRun; candidates: Candidate[] }>(`/metric-auto/runs/${id}`),

  tasks: (kind: TaskKind) => http.get<MetricTask[]>('/metric-tasks', { kind }),
  create: (t: MetricTask) => http.post<MetricTask>('/metric-tasks', t),
  update: (id: number, t: Partial<MetricTask>) => http.put<MetricTask>(`/metric-tasks/${id}`, t),
  remove: (id: number) => http.del(`/metric-tasks/${id}`),
  preview: (t: Partial<MetricTask>) => http.post<Preview>('/metric-tasks/preview', t),
  runNow: (id: number) => http.post<TaskRun>(`/metric-tasks/${id}/run`),
  taskRuns: (id: number) => http.get<TaskRun[]>(`/metric-tasks/${id}/runs`),
  /** 推送时选择通道的下拉选项 */
  channelOptions: () => http.get<ChannelOption[]>('/channels/options'),
}

export interface ChannelOption { id: string; name: string; type: string; status: string; isDefault: boolean; defaultChatId: string }

export const DECISIONS: Record<Candidate['decision'], { label: string; tag: string }> = {
  created: { label: '新登记', tag: 'tag-green' },
  same_exists: { label: '已有同口径', tag: 'tag-blue' },
  below: { label: '未达条件', tag: '' },
  failed: { label: '解析失败', tag: 'tag-red' },
}

export const OPS: { value: AlertConfig['op']; label: string }[] = [
  { value: 'gt', label: '>' },
  { value: 'gte', label: '≥' },
  { value: 'lt', label: '<' },
  { value: 'lte', label: '≤' },
]

export const GOV_SECTIONS: { value: string; label: string; hint: string }[] = [
  { value: 'overview', label: '指标概况', hint: '本域指标数、昨天新增 / 修改' },
  { value: 'autoParse', label: '自动解析结果', hint: '新登记、同口径跳过、区分命名、观察中的高频指标' },
  { value: 'usage', label: '被问情况', hint: '昨天被问次数和最常问的指标' },
  { value: 'issues', label: '待治理问题', hint: '缺口径 SQL / 时间字段 / 单位、索引失败、草稿、没人问、疑似重名' },
  { value: 'reports', label: '低频报表', hint: '超过一定天数没人打开的报表（看报表页、对外 AI 读取、推送都算打开），确认不用了可以删除' },
  { value: 'chart', label: '近 7 天走势图', hint: '本域指标每天被问次数' },
]

export const CHANNEL_LABEL: Record<string, string> = { feishu: '飞书', wecom: '企业微信', dingtalk: '钉钉', webhook: 'Webhook' }

export const defaultAlertConfig = (): AlertConfig => ({
  dimension: '', topN: 10, windowDays: 14, mode: 'value', op: 'gt', threshold: null,
  evalDay: 'latest', chartType: 'line', pushWhen: 'triggered', customSql: '',
})

// ---------------------------------------------------------------- 推送时间：常用写法 ↔ cron

export interface Schedule {
  freq: 'daily' | 'weekdays' | 'weekly' | 'hourly' | 'custom'
  /** HH:mm */
  time: string
  /** 1-7，周一到周日 */
  weekday: number
  /** 每小时的第几分钟 */
  minute: number
  cron: string
}

export const WEEKDAYS = ['周一', '周二', '周三', '周四', '周五', '周六', '周日']

const pad = (n: number) => String(n).padStart(2, '0')

export function cronOf(s: Schedule): string {
  const [h, m] = (s.time || '09:00').split(':').map((x) => Number(x) || 0)
  switch (s.freq) {
    case 'daily': return `${m} ${h} * * *`
    case 'weekdays': return `${m} ${h} * * 1-5`
    case 'weekly': return `${m} ${h} * * ${s.weekday % 7}`
    case 'hourly': return `${Math.max(0, Math.min(59, s.minute || 0))} * * * *`
    default: return (s.cron || '').trim()
  }
}

export function parseCron(cron: string): Schedule {
  const base: Schedule = { freq: 'daily', time: '09:00', weekday: 1, minute: 0, cron: cron || '0 9 * * *' }
  const p = (cron || '').trim().split(/\s+/)
  if (p.length !== 5) return { ...base, freq: 'custom' }
  const [mi, h, dom, mon, dow] = p
  const num = (x: string) => /^\d+$/.test(x)
  if (num(mi) && h === '*' && dom === '*' && mon === '*' && dow === '*') return { ...base, freq: 'hourly', minute: Number(mi) }
  if (num(mi) && num(h) && dom === '*' && mon === '*') {
    const time = `${pad(Number(h))}:${pad(Number(mi))}`
    if (dow === '*') return { ...base, freq: 'daily', time }
    if (dow === '1-5') return { ...base, freq: 'weekdays', time }
    if (num(dow)) return { ...base, freq: 'weekly', time, weekday: Number(dow) === 0 ? 7 : Number(dow) }
  }
  return { ...base, freq: 'custom' }
}

export function describeCron(cron: string): string {
  const s = parseCron(cron)
  switch (s.freq) {
    case 'daily': return `每天 ${s.time}`
    case 'weekdays': return `工作日 ${s.time}`
    case 'weekly': return `每${WEEKDAYS[(s.weekday + 6) % 7]} ${s.time}`
    case 'hourly': return `每小时第 ${s.minute} 分`
    default: return `cron：${cron}`
  }
}
