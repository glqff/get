import { http, type Page } from '@/api/http'
import type { ChartSpec } from '@/components/chart/chartOptions'

export interface ChatSession {
  id: string
  title: string
  source: string
  status: string
  turnCount: number
  createdAt?: string
  updatedAt?: string
  lastEventAt?: string
  running?: boolean
  creator?: { id: number; displayName: string; avatar?: string }
}

export interface TimeRange { label?: string; start: string; end: string; grain?: string; days?: number }
export interface Filter { table?: string; column?: string; op?: string; value?: any; label?: string; source?: string }
export interface MetricInfo {
  id?: number
  code?: string | null
  name: string
  unit?: string
  metric_type?: string
  period?: string
  domain?: string
  caliber?: string
  caliber_sql?: string
  dimensions?: string[]
  source_tables?: string[]
  security_level?: string
  source?: string
  is_new?: boolean
}
export interface Kpi { label: string; value: any; unit?: string; sub?: string; trend?: 'up' | 'down' | 'flat' }
export interface SqlStep {
  id: string
  purpose?: string
  title?: string
  server?: string
  database?: string
  sql: string
  explain?: string
  rows?: number
  duration_ms?: number
  applied?: string[]
  template?: string | null
  x?: string | null
  y?: string[]
  y_labels?: string[]
  x_label?: string
  unit?: string
  /** 用户二次编辑过（SQL、类目和系列都换成了编辑后的） */
  edited?: boolean
}
export interface ResultTable {
  title?: string
  columns: { name: string; label?: string; type?: string }[]
  rows: any[][]
  total: number
  shown: number
  truncated?: boolean
  masked?: string[]
  csv?: { file_id?: string; name?: string; rows?: number; capped?: boolean } | null
}
export interface Combine {
  left: string; right: string; on: string[][]; how?: string; title?: string; rows?: number; explain?: string
  purpose?: string; x?: string | null; y?: string[]; y_labels?: string[]; x_label?: string
}

/** 回合结果（docs/dev-contracts.md §3.3） */
export interface TurnResult {
  version?: number
  intent: 'metric' | 'detail' | 'analysis' | 'chat' | 'summary' | string
  question?: string
  rewritten?: string
  answer?: string
  time_range?: TimeRange | null
  filters?: Filter[]
  metrics?: MetricInfo[]
  kpis?: Kpi[]
  charts?: ChartSpec[]
  sql_steps?: SqlStep[]
  combine?: Combine | null
  kpi_meta?: { name?: string; unit?: string; additive?: boolean } | null
  table?: ResultTable | null
  insight?: { text?: string }
  guess?: string[]
  skills_used?: string[]
  memory_used?: { owner?: string; ref_id?: string; title?: string; score?: number }[]
  notes?: string[]
  usage?: Record<string, number>
  /** 二次编辑：按步骤 id 记录编辑后的查询条件和 AI 原来的版本（恢复用） */
  edits?: Record<string, TurnEdit>
}

export interface TurnEdit {
  spec: EditSpec
  edited_at?: string
  edited_by?: number
  count?: number
  notes?: string[]
  original?: any
}

// ---------------- 二次编辑（在 AI 给出的图表 / 表格上改查询条件后重新查询） ----------------

export type EditMode = 'table' | 'subquery' | 'result'
export interface EditField { name: string; type: string; kind: 'number' | 'date' | 'datetime' | 'string'; label: string; comment?: string }
export interface EditDim { field?: string; grain?: string | null; fill?: string; nullif?: boolean; expr?: string; alias: string; label: string }
export interface EditMeasure { field?: string; agg?: string; expr?: string; alias: string; label: string }
export interface EditFilter { field: string; op: string; values: string[] }
export interface EditHaving { measure: string; op: string; values: string[] }
export interface EditFixed { sql: string; kind: 'harness' | 'logic' | 'other'; label: string }
export interface EditSpec {
  mode: EditMode
  dims: EditDim[]
  measures: EditMeasure[]
  filters: EditFilter[]
  having: EditHaving[]
  orders: { by: string; dir: 'asc' | 'desc' }[]
  limit: number | null
  time: { field: string; start: string; end: string } | null
  fixed: EditFixed[]
  fixed_having: string[]
}
export interface EditInfo {
  editable: boolean
  reason?: string
  mode: EditMode
  source_label: string
  table: string
  fields: EditField[]
  spec: EditSpec
  time_column?: string | null
  limits: { preview_rows: number; max_days: number | null }
  aggs: Record<string, string>
  grains: Record<string, string>
  ops: Record<string, string>
  edited?: boolean
  editedAt?: string
  stepId: string
  tableSource: boolean
}

/** 「生成报表」：turnIds 不传 = 全部可用的回合；三个开关都默认 true */
export interface ChatReportBody { title: string; turnIds?: number[]; withTables?: boolean; withInsights?: boolean; withSummary?: boolean }
/** omitted：因为组件数超过上限（60）没放进来的问题数 */
export interface ChatReportResult { reportId: number; turns: number; favorites: number; widgets: number; omitted: number }

export interface ChatTurn {
  id: number
  sessionId: string
  runId?: number
  seq?: number
  question: string
  rewritten?: string | null
  intent?: string | null
  status: 'running' | 'success' | 'failed' | 'stopped' | string
  result?: TurnResult | null
  answer?: string | null
  error?: string | null
  overrides?: any
  rating?: number | null
  feedback?: string | null
  memoryStatus?: string | null
  durationMs?: number | null
  createdAt?: string
  finishedAt?: string
  userId?: number
}

// ---------------- 在回复上打标 ----------------

/** 片段标注的类型：good=正确，其余是指出问题或批注 */
export type MarkKind = 'good' | 'wrong' | 'number' | 'caliber' | 'baseless' | 'unclear' | 'note'
/** 片段标注的位置：answer=回答，insight=分析建议 */
export type MarkTarget = 'answer' | 'insight'
/** 回复内容上的一处划词标注：记下选中的原文、前后文和在纯文本里的位置，页面按原文重新定位高亮 */
export interface ReplyMark {
  id: string
  target: MarkTarget
  kind: MarkKind
  quote: string
  prefix?: string
  suffix?: string
  start: number
  end: number
  comment?: string | null
  correction?: string | null
  at?: string
}
export interface TurnAnnotationRow {
  id: number
  mode: string
  turnId: number
  sessionId?: string | null
  label?: string | null
  score?: number | null
  tags?: string[] | null
  comment?: string | null
  correctedReply?: string | null
  correctedSql?: string | null
  marks?: ReplyMark[] | null
  memoryDocId?: number | null
  annotatorId?: number
  annotator?: { id: number; displayName: string } | null
  createdAt?: string
  updatedAt?: string
}
/** 一个回合上的打标：mine=自己在问答页打的那条，others=别人（以及基于评测的复核） */
export interface TurnAnnotations { mine: TurnAnnotationRow | null; others: TurnAnnotationRow[] }
export interface AnnotateBody {
  label?: string | null
  tags?: string[]
  comment?: string
  correctedReply?: string
  correctedSql?: string
  marks?: ReplyMark[]
  toMemory?: boolean
  toCase?: boolean
}

export interface SessionEvent {
  id: number
  sessionId: string
  turnId?: number
  runId?: number
  seq?: number
  type: 'input' | 'step' | 'model' | 'tool' | 'agent' | 'status' | 'error' | string
  name?: string
  content?: string
  result?: string
  status?: string
  durationMs?: number
  inputTokens?: number
  outputTokens?: number
  startedAt?: string
  createdAt?: string
}

export interface Overrides {
  timeRange?: { start: string; end: string; label?: string }
  filters?: { column: string; op: string; value: any }[]
  chartType?: string
}

/** 主链路的 9 个步骤，顺序固定 */
export const PIPELINE: { key: string; label: string }[] = [
  { key: 'embedding', label: '向量化' },
  { key: 'retrieve', label: '检索知识' },
  { key: 'intent', label: '意图识别' },
  { key: 'metadata', label: '指标元数据' },
  { key: 'harness', label: '数据过滤' },
  { key: 'plan', label: '生成 SQL' },
  { key: 'query', label: '执行查询' },
  { key: 'render', label: '整理图表' },
  { key: 'insight', label: '分析建议' },
]

export const PURPOSE_LABEL: Record<string, string> = {
  trend: '趋势', breakdown: '分布', total: '合计', compare: '环比', detail: '明细', lookup: '关联', custom: '取数',
}

export const chatApi = {
  sessions: (q: { q?: string; page?: number; size?: number } = {}) =>
    http.get<Page<ChatSession>>('/sessions', { mine: 1, page: q.page || 1, size: q.size || 50, q: q.q }),
  create: (title?: string) => http.post<ChatSession>('/sessions', { title }),
  get: (id: string) => http.get<ChatSession>(`/sessions/${id}`, undefined, { silent: true }),
  rename: (id: string, title: string) => http.put<ChatSession>(`/sessions/${id}`, { title }),
  remove: (id: string) => http.del(`/sessions/${id}`),
  turns: (id: string) => http.get<ChatTurn[]>(`/sessions/${id}/turns`),
  send: (id: string, content: string, overrides?: Overrides | null) =>
    http.post<{ turnId: number; runId: number }>(`/sessions/${id}/messages`, { content, overrides: overrides || undefined }),
  stop: (id: string) => http.post(`/sessions/${id}/stop`),
  events: (id: string, turnId?: number) => http.get<SessionEvent[]>(`/sessions/${id}/events`, { turnId }, { silent: true }),
  summary: (id: string) => http.post<ChatTurn>(`/sessions/${id}/summary`),
  /** 把会话整理成一张报表（草稿），不调用模型 */
  toReport: (id: string, body: ChatReportBody) => http.post<ChatReportResult>(`/sessions/${id}/report`, body),
  feedback: (turnId: number, rating: number, feedback?: string) => http.post<ChatTurn>(`/turns/${turnId}/feedback`, { rating, feedback }),
  push: (turnId: number, channelId?: string) => http.post<any>(`/turns/${turnId}/push`, { channelId }),
  suggestions: () => http.get<string[]>('/chat/suggestions', undefined, { silent: true }),
  toCase: (turnId: number) => http.post<any>('/evals/cases/from-turn', { turnId }),
  editSpec: (turnId: number, stepId: string) => http.get<EditInfo>(`/turns/${turnId}/edit`, { stepId }),
  edit: (turnId: number, body: { stepId: string; chartId?: string; spec: EditSpec }) => http.post<ChatTurn>(`/turns/${turnId}/edit`, body),
  editReset: (turnId: number, stepId: string) => http.del<ChatTurn>(`/turns/${turnId}/edit`, { stepId }),
  editValues: (turnId: number, stepId: string, field: string, keyword?: string) =>
    http.get<{ values: { value: any; count: number }[]; error?: string }>(`/turns/${turnId}/edit/values`, { stepId, field, keyword }, { silent: true }),
  sessionAnnotations: (id: string) =>
    http.get<{ canAnnotate: boolean; items: Record<string, TurnAnnotations> }>(`/sessions/${id}/annotations`, undefined, { silent: true }),
  annotation: (turnId: number) => http.get<TurnAnnotations & { canAnnotate: boolean }>(`/turns/${turnId}/annotation`, undefined, { silent: true }),
  annotate: (turnId: number, body: AnnotateBody) => http.put<TurnAnnotationRow | null>(`/turns/${turnId}/annotation`, body),
  unannotate: (turnId: number) => http.del(`/turns/${turnId}/annotation`),
}
