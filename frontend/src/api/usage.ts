import { http, type Page } from '@/api/http'

/**
 * 用量统计。后端用 SQL 聚合 agent_run，返回的字段可能是驼峰也可能是下划线，
 * 这里统一成固定结构，页面只认这一份。
 */
export interface UsageRow {
  key: string
  name: string
  kind?: string
  runs: number
  inputTokens: number
  outputTokens: number
  cacheRead: number
  cost: number | null
  durationMs: number
}

/** 过滤器下拉的一个选项（只按时间范围统计，不受过滤条件影响） */
export interface UsageFacet { value: string; label: string; sub?: string | null; kind?: string | null; runs: number }

/** 用量的四个过滤器：用户 / Agent / 模型 / 来源。值 none = 系统 / 消息通道（用户）或未记录模型（模型） */
export interface UsageFilters { userId?: string | null; agentId?: string | null; modelRef?: string | null; trigger?: string | null }

export interface UsageSummary {
  totals: UsageRow & { users: number; sessions: number }
  byDay: UsageRow[]
  byAgent: UsageRow[]
  byModel: UsageRow[]
  byUser: UsageRow[]
  byTrigger: UsageRow[]
  byIntent: UsageRow[]
  facets: { users: UsageFacet[]; agents: UsageFacet[]; models: UsageFacet[]; triggers: UsageFacet[] }
}

export interface RunRow {
  id: number
  agentId?: string
  sessionId?: string | null
  turnId?: number | null
  userId?: number | null
  triggerType?: string
  purpose?: string | null
  modelRef?: string | null
  status?: string
  inputTokens: number
  outputTokens: number
  cacheRead: number
  cost: number | null
  turns: number
  toolCalls: number
  intent?: string | null
  durationMs: number
  error?: string | null
  startedAt?: string
  finishedAt?: string | null
}

export const TRIGGER_LABEL: Record<string, string> = {
  web: '页面', feishu: '飞书', wecom: '企业微信', dingtalk: '钉钉', webhook: 'Webhook',
  eval: '评测', rsi: 'RSI', memory: '记忆 Agent', api: '接口', mcp: 'MCP',
}
export const PURPOSE_LABEL: Record<string, string> = {
  chat: '问数', summary: '总结', reflect: '反思', sync: '同步', propose: 'RSI 提案', judge: '评测打分', metric_register: '指标登记',
  sql_review: 'SQL 审核', answer_review: '回答审核', metric_auto_parse: '指标自动解析',
}
export const AGENT_KIND_LABEL: Record<string, string> = { chatbi: '问数主 Agent', memory: '记忆 Agent', custom: '扩展 Agent' }

const norm = (k: string) => k.toLowerCase().replace(/_/g, '')

/** 不区分驼峰/下划线/大小写地取值，可给多个候选键 */
export function pick(row: any, ...keys: string[]): any {
  if (!row || typeof row !== 'object') return undefined
  const map: Record<string, any> = {}
  Object.keys(row).forEach((k) => { map[norm(k)] = row[k] })
  for (const k of keys) {
    const v = map[norm(k)]
    if (v !== undefined && v !== null) return v
  }
  return undefined
}

const n = (v: any) => {
  const x = Number(v)
  return isFinite(x) ? x : 0
}

function toRow(raw: any, nameKeys: string[], keyKeys: string[] = nameKeys): UsageRow {
  const cost = pick(raw, 'cost', 'totalCost')
  // 先按各分组约定的字段取名称，取不到再退回通用的 name / label / key
  const name = pick(raw, ...nameKeys, 'name', 'label', 'key')
  return {
    key: String(pick(raw, ...keyKeys) ?? name ?? ''),
    name: name === undefined || name === null || name === '' ? '-' : String(name),
    kind: pick(raw, 'kind', 'agentKind'),
    runs: n(pick(raw, 'runs', 'runCount', 'count', 'cnt', 'total')),
    inputTokens: n(pick(raw, 'inputTokens', 'input')),
    outputTokens: n(pick(raw, 'outputTokens', 'output')),
    cacheRead: n(pick(raw, 'cacheRead', 'cacheReadTokens')),
    cost: cost === undefined || cost === null ? null : n(cost),
    durationMs: n(pick(raw, 'durationMs', 'duration')),
  }
}

function toRun(raw: any): RunRow {
  const cost = pick(raw, 'cost')
  return {
    id: n(pick(raw, 'id')),
    agentId: pick(raw, 'agentId'),
    sessionId: pick(raw, 'sessionId'),
    turnId: pick(raw, 'turnId'),
    userId: pick(raw, 'userId'),
    triggerType: pick(raw, 'triggerType', 'trigger'),
    purpose: pick(raw, 'purpose'),
    modelRef: pick(raw, 'modelRef', 'model'),
    status: pick(raw, 'status'),
    inputTokens: n(pick(raw, 'inputTokens')),
    outputTokens: n(pick(raw, 'outputTokens')),
    cacheRead: n(pick(raw, 'cacheRead')),
    cost: cost === undefined || cost === null ? null : n(cost),
    turns: n(pick(raw, 'turns')),
    toolCalls: n(pick(raw, 'toolCalls')),
    intent: pick(raw, 'intent'),
    durationMs: n(pick(raw, 'durationMs')),
    error: pick(raw, 'error'),
    startedAt: pick(raw, 'startedAt'),
    finishedAt: pick(raw, 'finishedAt'),
  }
}

function toFacets(raw: any): UsageFacet[] {
  return (Array.isArray(raw) ? raw : []).map((x: any) => ({
    value: String(x?.value ?? ''), label: String(x?.label ?? x?.value ?? ''), sub: x?.sub ?? null, kind: x?.kind ?? null, runs: n(x?.runs),
  })).filter((x: UsageFacet) => x.value)
}

export const usageApi = {
  summary: async (days: number, filters: UsageFilters = {}): Promise<UsageSummary> => {
    const r = await http.get<any>('/usage/summary', { days, ...filters })
    const list = (k: string) => (Array.isArray(r?.[k]) ? r[k] : [])
    const f = r?.facets || {}
    const t = r?.totals || {}
    return {
      totals: {
        ...toRow(t, ['name']),
        users: n(pick(t, 'users', 'activeUsers', 'userCount')),
        sessions: n(pick(t, 'sessions', 'sessionCount')),
      },
      byDay: list('byDay').map((x: any) => toRow(x, ['date', 'day', 'dt'])),
      byAgent: list('byAgent').map((x: any) => toRow(x, ['agentName', 'name', 'agentId'], ['agentId', 'id', 'agentName', 'name'])),
      byModel: list('byModel').map((x: any) => toRow(x, ['modelRef', 'model', 'name'])),
      byUser: list('byUser').map((x: any) => toRow(x, ['displayName', 'username', 'name', 'userId'], ['userId', 'id', 'username', 'name'])),
      byTrigger: list('byTrigger').map((x: any) => toRow(x, ['triggerType', 'trigger', 'name'])),
      byIntent: list('byIntent').map((x: any) => toRow(x, ['intent', 'name'])),
      facets: { users: toFacets(f.users), agents: toFacets(f.agents), models: toFacets(f.models), triggers: toFacets(f.triggers) },
    }
  },
  runs: async (query: UsageFilters & { status?: string; days?: number; page: number; size: number }): Promise<Page<RunRow>> => {
    const r = await http.get<any>('/usage/runs', query)
    return {
      records: (r?.records || []).map(toRun),
      total: n(r?.total),
      page: n(r?.page) || query.page,
      size: n(r?.size) || query.size,
    }
  },
  /** 两类 Agent（用于把 agentId 显示成名称）；失败时静默 */
  agents: async (): Promise<{ id: string; name: string; kind: string }[]> => {
    try {
      const r = await http.get<any[]>('/agents', undefined, { silent: true })
      return Array.isArray(r) ? r : []
    } catch {
      return []
    }
  },
}
