import { authedUrl, http } from '@/api/http'
import { asList, asPage } from '@/api/favorite'
import type { ReplyMark } from '@/api/chat'
import { AGENT_KIND_LABEL } from '@/api/usage'
import { matchWords } from '@/utils/format'

export interface EvalTask {
  id: number
  name: string
  description?: string | null
  /** session=评测已有问数回合 / benchmark=用评测集重放后评测 */
  mode: 'session' | 'benchmark' | string
  judgeModelRef: string
  filters?: any
  criteria?: string | null
  passScore: number
  skipEvaluated?: boolean
  triggerMode: 'manual' | 'schedule' | string
  cron?: string | null
  nextFireAt?: string | null
  enabled?: boolean
  lastStatus?: string | null
  lastRunAt?: string | null
  creatorId?: number
  createdAt?: string
  updatedAt?: string
  /** 参与的 Agent（问数主 Agent，加上跑评测时审核过的扩展 Agent） */
  agents?: AgentBrief[] | null
}

export interface EvalRun {
  id: number
  taskId: number
  triggerType: string
  status: string
  total: number
  done: number
  failed: number
  avgScore?: number | null
  passCount?: number
  error?: string | null
  startedAt?: string
  finishedAt?: string | null
}

export interface EvalResult {
  id: number
  taskId: number
  runId: number
  turnId?: number | null
  caseId?: number | null
  sessionId?: string | null
  question?: string
  intent?: string
  judgeModelRef?: string
  status: string
  score?: number | null
  passed?: boolean | null
  resultMatch?: string | null
  dimensions?: { key?: string; name?: string; score?: number; comment?: string }[] | null
  summary?: string | null
  issues?: { severity?: string; step?: string; description?: string }[] | null
  suggestions?: string[] | null
  improvedReply?: string | null
  judgeInputTokens?: number
  judgeOutputTokens?: number
  durationMs?: number
  error?: string | null
  createdAt?: string
  finishedAt?: string | null
}

export interface EvalCase {
  id: number
  question: string
  expectedIntent?: string | null
  expectedSql?: string | null
  expectedNotes?: string | null
  pluginId?: number | null
  tags?: string[] | null
  source?: string
  sourceRef?: string | null
  enabled?: boolean
  createdAt?: string
  updatedAt?: string
}

export interface Annotation {
  id: number
  mode: 'eval' | 'turn' | string
  evalResultId?: number | null
  turnId: number
  sessionId?: string | null
  score?: number | null
  label?: string | null
  tags?: string[] | null
  agreeWithModel?: boolean | null
  comment?: string | null
  correctedReply?: string | null
  correctedSql?: string | null
  /** 回复内容上的片段标注（问答页上划词打标） */
  marks?: ReplyMark[] | null
  memoryDocId?: number | null
  annotatorId?: number
  createdAt?: string
  updatedAt?: string
  [k: string]: any
}

export interface AnnotationBody {
  mode: string
  evalResultId?: number | null
  turnId: number
  score: number | null
  label: string | null
  tags: string[]
  agreeWithModel: boolean | null
  comment: string
  correctedReply: string
  correctedSql: string
  toMemory: boolean
  toCase: boolean
}

export interface Opt { label: string; value: any; sub?: string }

/** 参与过某条记录的 Agent */
export interface AgentBrief { id: string; name: string; kind: string; identifier?: string }

/** 人工打标的抽样批次 */
export interface AnnotationSample {
  id: number
  name: string
  /** turn=问数回合 / eval=模型评测结果 */
  source: 'turn' | 'eval' | string
  agentId?: string | null
  agentName?: string | null
  /** 最近几天；0 = 不限 */
  days: number
  percent: number
  /** 抽样时符合条件、还没有标注的记录数 */
  poolSize: number
  /** 抽中几条 */
  total: number
  /** 其中已经标注了几条 */
  done: number
  createdAt?: string
  creator?: { displayName?: string } | null
}

export interface SampleBody { source: string; agentId?: string; days: number; percent: number; limit: number; name?: string }

/** Agent 模糊搜索：有一个 Agent 的名称、标识或类型里包含所有关键词就算命中；没有关键词都算命中 */
export function agentsMatch(list: AgentBrief[] | null | undefined, q: string): boolean {
  if (!String(q || '').trim()) return true
  return (list || []).some((a) => matchWords(`${a.name} ${a.identifier || ''} ${AGENT_KIND_LABEL[a.kind] || ''}`, q))
}

/** 按比例会抽几条（和后端算法一致）：四舍五入，有记录时至少 1 条，不超过上限 */
export function samplePick(pool: number, percent: number, limit: number): number {
  if (!pool || pool <= 0 || !percent || percent <= 0 || !limit || limit <= 0) return 0
  return Math.max(1, Math.min(Math.round((pool * percent) / 100), pool, limit))
}

export const MODE_META: Record<string, { label: string; tag: string; desc: string }> = {
  session: { label: '回合评测', tag: 'tag-blue', desc: '评测已有的问数回合' },
  benchmark: { label: '评测集重放', tag: 'tag-purple', desc: '用评测集重放后评测' },
}

export const RUN_STATUS: Record<string, { label: string; tag: string }> = {
  pending: { label: '排队中', tag: '' },
  running: { label: '运行中', tag: 'tag-blue' },
  success: { label: '成功', tag: 'tag-green' },
  partial: { label: '部分失败', tag: 'tag-orange' },
  failed: { label: '失败', tag: 'tag-red' },
  stopped: { label: '已停止', tag: '' },
}

export const INTENTS: Opt[] = [
  { value: 'metric', label: '指标' },
  { value: 'detail', label: '明细' },
  { value: 'analysis', label: '分析' },
]

export const LABELS: { value: string; label: string; tag: string }[] = [
  { value: 'good', label: '好', tag: 'tag-green' },
  { value: 'acceptable', label: '可接受', tag: 'tag-orange' },
  { value: 'bad', label: '差', tag: 'tag-red' },
]

export const MATCH_META: Record<string, { label: string; tag: string }> = {
  match: { label: '结果一致', tag: 'tag-green' },
  mismatch: { label: '结果不一致', tag: 'tag-red' },
  unknown: { label: '未比对', tag: '' },
}

export const CASE_SOURCE: Record<string, string> = { manual: '手动录入', turn: '来自回合', annotation: '人工打标' }

export function labelMeta(v?: string | null) {
  return LABELS.find((x) => x.value === v) || { value: v || '', label: v || '-', tag: '' }
}

/** 得分显示：整数不带小数，其余保留 1 位 */
export function fmtScore(v: any): string {
  if (v === null || v === undefined || v === '') return '-'
  const n = Number(v)
  if (isNaN(n)) return String(v)
  return Number.isInteger(n) ? String(n) : n.toFixed(1)
}

/** 评测模型下拉：把 /models/options 的分组结构拍平 */
export async function modelOptions(): Promise<Opt[]> {
  const groups = asList<any>(await http.get<any>('/models/options', undefined, { silent: true }))
  const out: Opt[] = []
  groups.forEach((g) => (g.models || []).forEach((m: any) => {
    out.push({ label: m.displayName || m.modelId, value: m.ref || `${g.providerKey}/${m.modelId}`, sub: `${g.providerName || g.providerKey}${m.isDefault ? ' · 默认' : ''}` })
  }))
  return out
}

/** 数据源下拉（评测集的标准 SQL 在哪个数据源执行） */
export async function datasourceOptions(): Promise<Opt[]> {
  const list = asList<any>(await http.get<any>('/mcp/options', undefined, { silent: true }))
  return list.map((d) => ({ label: d.name, value: d.id, sub: d.dsType }))
}

/** 取单个问数回合：优先 GET /turns/{id}；没有该接口或无权限时退回到会话的回合列表里找 */
export async function fetchTurn(turnId?: number | null, sessionId?: string | null): Promise<any | null> {
  if (!turnId) return null
  try {
    const t = await http.get<any>(`/turns/${turnId}`, undefined, { silent: true })
    if (t && t.id) return t
  } catch {
    /* 走兜底 */
  }
  if (sessionId) {
    try {
      const list = asList<any>(await http.get<any>(`/sessions/${sessionId}/turns`, undefined, { silent: true }))
      return list.find((t) => t.id === turnId) || null
    } catch {
      /* ignore */
    }
  }
  return null
}

export const evalApi = {
  async tasks(): Promise<EvalTask[]> {
    return asList<EvalTask>(await http.get<any>('/evals/tasks', { size: 200 }))
  },
  /** 详情接口可能返回任务本身，也可能返回 {task, runs} */
  async task(id: number): Promise<EvalTask> {
    const r = await http.get<any>(`/evals/tasks/${id}`)
    return (r && r.task ? r.task : r) as EvalTask
  },
  createTask: (body: any) => http.post<EvalTask>('/evals/tasks', body),
  updateTask: (id: number, body: any) => http.put<EvalTask>(`/evals/tasks/${id}`, body),
  removeTask: (id: number) => http.del(`/evals/tasks/${id}`),
  runTask: (id: number) => http.post<{ runId: number }>(`/evals/tasks/${id}/run`),
  stopRun: (runId: number) => http.post(`/evals/runs/${runId}/stop`),
  async runs(taskId: number, silent = false): Promise<EvalRun[]> {
    return asList<EvalRun>(await http.get<any>(`/evals/tasks/${taskId}/runs`, { size: 100 }, { silent }))
  },
  async results(runId: number, q: { passed?: string; page: number; size: number }, silent = false) {
    return asPage<EvalResult>(await http.get<any>(`/evals/runs/${runId}/results`, q, { silent }), q.page, q.size)
  },
  /** {result, turn} */
  result: (id: number) => http.get<{ result: EvalResult; turn: any }>(`/evals/results/${id}`),
  async cases(q: { q?: string; tag?: string; page: number; size: number }) {
    return asPage<EvalCase>(await http.get<any>('/evals/cases', q), q.page, q.size)
  },
  createCase: (body: any) => http.post<EvalCase>('/evals/cases', body),
  updateCase: (id: number, body: any) => http.put<EvalCase>(`/evals/cases/${id}`, body),
  removeCase: (id: number) => http.del(`/evals/cases/${id}`),
  caseFromTurn: (turnId: number) => http.post<EvalCase>('/evals/cases/from-turn', { turnId }),
  stats: () => http.get<any>('/evals/stats', undefined, { silent: true }),
}

export const annotationApi = {
  /** q：问题模糊搜索；agent：Agent 模糊搜索（名称、标识或类型） */
  async list(q: { mode?: string; label?: string; q?: string; agent?: string; page: number; size: number }) {
    return asPage<Annotation>(await http.get<any>('/annotations', q), q.page, q.size)
  },
  /** source=eval：还没人工标注的模型评测结果；source=turn：还没标注的成功回合。sampleId：只看某个抽样批次 */
  async candidates(q: { source: string; q?: string; agent?: string; sampleId?: number | null; page: number; size: number }) {
    return asPage<any>(await http.get<any>('/annotations/candidates', q), q.page, q.size)
  },
  /** 空间里的 Agent（抽样时选） */
  async agents(): Promise<AgentBrief[]> {
    return asList<AgentBrief>(await http.get<any>('/annotations/agents', undefined, { silent: true }))
  },
  /** 最近的抽样批次（带标注进度） */
  async samples(): Promise<AnnotationSample[]> {
    return asList<AnnotationSample>(await http.get<any>('/annotations/samples', undefined, { silent: true }))
  },
  /** 符合条件、还没有人工标注的记录数 */
  samplePreview: (q: { source: string; agentId?: string; days: number }) =>
    http.get<{ pool: number; capped: boolean }>('/annotations/samples/preview', q, { silent: true }),
  createSample: (body: SampleBody) => http.post<AnnotationSample>('/annotations/samples', body),
  removeSample: (id: number) => http.del(`/annotations/samples/${id}`),
  create: (body: AnnotationBody) => http.post<Annotation>('/annotations', body),
  update: (id: number, body: AnnotationBody) => http.put<Annotation>(`/annotations/${id}`, body),
  remove: (id: number) => http.del(`/annotations/${id}`),
  stats: () => http.get<any>('/annotations/stats', undefined, { silent: true }),
  exportUrl: () => authedUrl('/annotations/export'),
}
