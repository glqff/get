import { http } from '@/api/http'
import { asList } from '@/api/favorite'
import type { AgentBrief } from '@/api/eval'

/** RSI：以 benchmark 评测得分为目标的大模型记忆库自迭代 */
export interface RsiRun {
  id: number
  name: string
  /** manual 手动 / schedule 每日定时 */
  triggerType?: string
  evalTaskId: number
  storeId?: string
  status: string
  maxRounds: number
  targetScore?: number | null
  baselineScore?: number | null
  bestScore?: number | null
  roundsDone: number
  acceptedCount: number
  summary?: string | null
  error?: string | null
  creatorId?: number
  startedAt?: string
  finishedAt?: string | null
  evalTaskName?: string | null
  /** 用到的 Agent：问数主 Agent、记忆 Agent，加上评测任务里参与过的 Agent */
  agents?: AgentBrief[] | null
}

export interface RsiProposal {
  docId?: number
  title?: string
  category?: string
  content?: string
  op?: string
  reason?: string
}

export interface RsiIteration {
  id: number
  rsiRunId: number
  roundNo: number
  evalRunId?: number | null
  scoreBefore?: number | null
  scoreAfter?: number | null
  /** 分数提升才采纳；null 表示本轮还没出结论 */
  accepted?: boolean | null
  proposals?: RsiProposal[] | null
  failures?: any
  note?: string | null
  inputTokens?: number
  outputTokens?: number
  durationMs?: number
  createdAt?: string
}

export const RSI_STATUS: Record<string, { label: string; tag: string }> = {
  running: { label: '迭代中', tag: 'tag-blue' },
  success: { label: '已完成', tag: 'tag-green' },
  failed: { label: '失败', tag: 'tag-red' },
  stopped: { label: '已停止', tag: '' },
}

export const MEMORY_CATEGORY: Record<string, string> = {
  term: '业务术语',
  caliber: '指标口径',
  sql_pattern: 'SQL 范式',
  filter_rule: '筛选规则',
  preference: '用户偏好',
  correction: '纠错经验',
  schema_note: '表结构说明',
  note: '其他',
}

/** 每日定时自迭代（每个空间一份） */
export interface RsiSchedule {
  enabled: boolean
  /** HH:mm */
  runTime: string
  evalTaskId?: number | null
  evalTaskName?: string | null
  maxRounds: number
  targetScore?: number | null
  nextRunAt?: string | null
  lastRunAt?: string | null
  lastMessage?: string | null
  lastRun?: { id: number; name: string; status: string; acceptedCount: number; baselineScore?: number | null; bestScore?: number | null; startedAt?: string | null } | null
  updatedByName?: string | null
}

export const rsiApi = {
  async schedule(silent = false): Promise<RsiSchedule> {
    const s = await http.get<any>('/rsi/schedule', undefined, { silent })
    return { ...s, enabled: !!s?.enabled, runTime: s?.runTime || '02:00', maxRounds: Number(s?.maxRounds) || 3 }
  },
  saveSchedule: (body: { enabled: boolean; runTime: string; evalTaskId: number | null; maxRounds: number; targetScore: number | null }) =>
    http.put<RsiSchedule>('/rsi/schedule', body),
  async runs(silent = false): Promise<RsiRun[]> {
    return asList<RsiRun>(await http.get<any>('/rsi/runs', { size: 100 }, { silent }))
  },
  create: (body: { name: string; evalTaskId: number; maxRounds: number; targetScore?: number | null }) => http.post<RsiRun>('/rsi/runs', body),
  /** {run, iterations} */
  async get(id: number, silent = false): Promise<{ run: RsiRun; iterations: RsiIteration[] }> {
    const r = await http.get<any>(`/rsi/runs/${id}`, undefined, { silent })
    const run = (r && r.run ? r.run : r) as RsiRun
    const iterations = asList<RsiIteration>(r?.iterations).slice().sort((a, b) => (a.roundNo || 0) - (b.roundNo || 0))
    return { run, iterations }
  },
  stop: (id: number) => http.post(`/rsi/runs/${id}/stop`),
}
