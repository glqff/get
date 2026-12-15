import { http } from '@/api/http'

export interface HarnessRule {
  id?: number
  name: string
  description?: string | null
  /** row_filter / time_filter / column_mask / column_deny / row_limit / join_policy / memory_filter */
  ruleType: string
  /** space=全员 / role=指定角色 / user=指定用户 */
  scopeType: string
  /** 角色 code 或用户 id，逗号分隔 */
  scopeRef?: string | null
  /** db.table，支持 * 通配；空 = 全部表 */
  tablePattern?: string | null
  config: Record<string, any>
  priority: number
  enabled: boolean
  isSystem?: boolean
  createdAt?: string
  updatedAt?: string
}

export interface CheckResult {
  ok: boolean
  finalSql: string
  applied: any[]
  violations: any[]
  tables: any[]
  error?: string
}

export const RULE_TYPES: { value: string; label: string; tag: string; desc: string; usesTable: boolean }[] = [
  { value: 'row_filter', label: '行级过滤', tag: 'tag-blue', desc: '给命中的表强制加上一个 WHERE 条件（数据权限）', usesTable: true },
  { value: 'time_filter', label: '强制时间过滤', tag: 'tag-cyan', desc: '带时间/分区字段的表必须有时间条件，缺失时自动补上默认范围', usesTable: true },
  { value: 'column_mask', label: '敏感字段脱敏', tag: 'tag-orange', desc: '命中的字段在结果与 CSV 中打码', usesTable: true },
  { value: 'column_deny', label: '禁止字段', tag: 'tag-red', desc: '命中的字段不允许出现在查询里', usesTable: true },
  { value: 'row_limit', label: '行数上限', tag: '', desc: '明细预览行数与 CSV 导出行数上限', usesTable: false },
  { value: 'join_policy', label: '跨表策略', tag: 'tag-purple', desc: '跨表问题分段查询，还是允许 JOIN', usesTable: false },
  { value: 'memory_filter', label: '记忆过滤', tag: 'tag-green', desc: '记忆进入提示词之前的过滤：阈值、条数、长度、人工优先', usesTable: false },
]

export const ruleTypeOf = (v: any) => RULE_TYPES.find((x) => x.value === v) || { value: String(v || ''), label: String(v || '-'), tag: '', desc: '', usesTable: true }

/** 各类型的默认参数 */
export function defaultConfig(type: string): Record<string, any> {
  switch (type) {
    case 'row_filter': return { column: '', op: '=', value: '', onMissing: 'deny' }
    case 'time_filter': return { defaultDays: 30, maxDays: 366, exemptTables: ['dim_*'] }
    case 'column_mask': return { patterns: [], exemptPerm: 'data:sensitive' }
    case 'column_deny': return { patterns: [] }
    case 'row_limit': return { preview: 200, export: 100000 }
    case 'join_policy': return { mode: 'segmented' }
    case 'memory_filter': return { minScore: 0.45, topK: 8, maxChars: 6000, humanFirst: true }
    default: return {}
  }
}

/** 规则参数的一句话摘要 */
export function configSummary(r: HarnessRule): string {
  const c = r.config || {}
  switch (r.ruleType) {
    case 'row_filter': return `${c.column || '?'} ${c.op || '='} ${c.value ?? ''}${c.onMissing === 'skip' ? '（取不到值时跳过）' : '（取不到值时拒绝）'}`
    case 'time_filter': return `默认最近 ${c.defaultDays ?? '-'} 天 · 最长 ${c.maxDays ?? '-'} 天` + ((c.exemptTables || []).length ? ` · 维表豁免：${c.exemptTables.join('、')}` : '')
    case 'column_mask':
    case 'column_deny': return (c.patterns || []).join('、') || '未配置字段'
    case 'row_limit': return `预览 ${c.preview ?? '-'} 行 · 导出 ${c.export ?? '-'} 行`
    case 'join_policy': return c.mode === 'allow' ? '允许 JOIN' : '分段查询（先查 A 表再查 B 表）'
    case 'memory_filter': return `相似度 ≥ ${c.minScore ?? '-'} · Top ${c.topK ?? '-'} · ≤ ${c.maxChars ?? '-'} 字${c.humanFirst === false ? '' : ' · 人工优先'}`
    default: return JSON.stringify(c)
  }
}

export const harnessApi = {
  rules: () => http.get<HarnessRule[]>('/harness/rules'),
  create: (body: HarnessRule) => http.post<HarnessRule>('/harness/rules', body),
  update: (id: number, body: HarnessRule) => http.put<HarnessRule>(`/harness/rules/${id}`, body),
  remove: (id: number) => http.del(`/harness/rules/${id}`),
  /** SQL 预检；兼容后端返回驼峰或执行器原样的下划线字段 */
  check: async (sql: string, pluginId: number): Promise<CheckResult> => {
    const r = await http.post<any>('/harness/check', { sql, pluginId })
    return {
      ok: !!(r && r.ok),
      finalSql: (r && (r.finalSql ?? r.final_sql)) || '',
      applied: (r && r.applied) || [],
      violations: (r && r.violations) || [],
      tables: (r && r.tables) || [],
      error: r && r.error,
    }
  },
  datasources: () => http.get<{ id: number; name: string; dsType?: string; status?: string }[]>('/mcp/options', undefined, { silent: true }),
  roles: () => http.get<{ id: number; code: string; name: string; isSystem?: boolean }[]>('/space/roles', undefined, { silent: true }),
  members: () => http.get<{ id: number; userId: number; username: string; displayName: string; roleCode: string }[]>('/space/members', undefined, { silent: true }),
}
