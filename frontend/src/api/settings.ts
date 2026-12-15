import { http } from '@/api/http'

// ---------------- 空间 / 成员 / 角色 ----------------
export interface SpaceInfo { id: string; name: string; description?: string | null; type: string; ownerId?: number; createdAt?: string; updatedAt?: string }
export interface SpaceDetail { space: SpaceInfo; perms: string[]; roleCode: string; isSystemAdmin: boolean }
export interface Member {
  id: number
  userId: number
  username: string
  displayName: string
  email: string
  avatar?: string | null
  roleCode: string
  attrs?: Record<string, any> | null
  joinedAt?: string
}
/** 角色：isSystem 系统内置（owner / admin / member / guest）；customized 系统角色在当前空间里改过（可恢复默认） */
export interface Role { id: number; code: string; name: string; description?: string | null; permissions: string[]; isSystem?: boolean; customized?: boolean; memberCount?: number }
/** 在当前空间里删掉的系统角色（可以恢复） */
export interface HiddenRole { code: string; name: string; description?: string }
export interface PermPoint { key: string; group: string; label: string }
export interface UserBrief { id: number; username: string; displayName: string; email: string; avatar?: string | null }

// ---------------- 模型 ----------------
export interface ModelDef {
  id: number
  providerId: number
  modelId: string
  displayName?: string | null
  level: string
  contextWindow: number
  maxTokens: number
  inputPrice?: number | null
  outputPrice?: number | null
  cachePrice?: number | null
  isDefault?: boolean
  extra?: Record<string, any> | null
  createdAt?: string
}
export interface Provider {
  id: number
  providerKey: string
  name: string
  baseUrl: string
  apiType: string
  apiKeyMasked?: string
  status?: string
  models: ModelDef[]
}
export interface ProviderInput { providerKey: string; name: string; baseUrl: string; apiType: string; apiKey?: string }
export interface ModelInput {
  modelId: string
  displayName?: string | null
  level: string
  contextWindow: number
  maxTokens: number
  inputPrice?: number | null
  outputPrice?: number | null
  cachePrice?: number | null
  isDefault?: boolean
  extra?: Record<string, any> | null
}
export interface ProviderTestResult { ok: boolean; text?: string; durationMs?: number; duration_ms?: number; error?: string }
export interface ModelOption { modelId: string; ref: string; displayName?: string | null; level?: string; isDefault?: boolean }
export interface ModelOptionGroup { providerKey: string; providerName: string; models: ModelOption[] }
export interface EmbeddingStatus {
  ok?: boolean
  embedding?: { provider?: string; model?: string; dim?: number; loaded?: boolean }
  milvus?: { ok?: boolean; uri?: string; collection?: string; rows?: number; error?: string }
}

// ---------------- Agent ----------------
export interface AgentInfo {
  id: string
  name: string
  identifier: string
  /** chatbi=问数主 Agent / memory=记忆 Agent / custom=自己添加的扩展 Agent */
  kind: string
  description?: string | null
  status?: string
  version?: number
  modelRef?: string | null
  config: Record<string, any> | null
  updatedAt?: string
  /** 内置的两个（问数主 Agent、记忆 Agent）不能删除 */
  builtin?: boolean
  /** 扩展 Agent 挂在哪个环节 */
  role?: AgentRole | string
  /** 扩展 Agent 近几天的审核情况：审核了多少轮、打回过多少轮、最后仍没通过多少轮 */
  stats?: { days: number; runs: number; rejected: number; failed: number } | null
}

/** 扩展 Agent 的挂载环节 */
export type AgentRole = 'sql_review' | 'answer_review'

export interface AgentRoleMeta {
  key: AgentRole
  label: string
  /** 挂在链路的哪里 */
  where: string
  /** 做什么 */
  what: string
  /** 打回次数用完仍不通过时的两种处理 */
  onFail: { value: 'continue' | 'stop'; label: string; sub: string }[]
}

export const AGENT_ROLES: AgentRoleMeta[] = [
  {
    key: 'sql_review', label: 'SQL 审核', where: '生成 SQL 之后、执行查询之前',
    what: '核对 SQL 的口径、时间范围、筛选条件和用到的表字段是不是用户要的；不准确就打回，让问数主 Agent 按意见重写。',
    onFail: [
      { value: 'continue', label: '继续执行，在回答里提示', sub: '照常查数，回答里注明 SQL 没有通过审核、结果仅供参考' },
      { value: 'stop', label: '终止本轮', sub: '不执行查询，这一轮直接报错并说明原因' },
    ],
  },
  {
    key: 'answer_review', label: '回答审核', where: '写完回答和分析建议之后、展示给用户之前',
    what: '核对文字里的数字、范围和结论是否和查出来的数据一致；不一致就打回，让问数主 Agent 按意见重写。',
    onFail: [
      { value: 'continue', label: '保留回答，在回答里提示', sub: '照常展示，注明文字解读没有通过审核、仅供参考' },
      { value: 'stop', label: '不展示文字解读', sub: '只给图表和数据，回答和分析建议不展示' },
    ],
  },
]
export const AGENT_ROLE_META: Record<string, AgentRoleMeta> = Object.fromEntries(AGENT_ROLES.map((r) => [r.key, r]))

/** 添加扩展 Agent 时可以直接套用的模板 */
export interface AgentTemplate { key: string; role: AgentRole; name: string; identifier: string; description: string; prompt: string }
export const AGENT_TEMPLATES: AgentTemplate[] = [
  {
    key: 'sql', role: 'sql_review', name: 'SQL 准确性审核', identifier: 'sql-reviewer',
    description: '在执行之前核对 SQL：口径、时间范围、筛选条件、表和字段。不准确就打回给问数主 Agent 重写。',
    prompt: '重点看这几件事：\n1. 计数类指标有没有按业务主键去重（比如订单量按订单号去重）。\n2. 问题里说的时间范围、筛选条件有没有漏掉或加错。\n3. 比率类指标的分子、分母是否来自同一个时间范围和同一批数据。',
  },
  {
    key: 'answer', role: 'answer_review', name: '回答一致性审核', identifier: 'answer-reviewer',
    description: '在展示之前核对回答和分析建议：数字、范围、结论是否和查出来的数据一致。不一致就打回重写。',
    prompt: '重点看这几件事：\n1. 文字里的每个数字都能在查询结果里找到。\n2. 环比、同比的方向和幅度没有说反、没有算错。\n3. 不要出现数据里没有依据的原因分析。',
  },
]

export interface AgentCreateBody {
  name: string
  identifier: string
  role: AgentRole
  description?: string
  modelRef?: string
  config?: Record<string, any>
}

export const settingsApi = {
  // 空间
  space: () => http.get<SpaceDetail>('/space'),
  updateSpace: (d: { name: string; description?: string | null }) => http.put<SpaceInfo>('/space', d),
  deleteSpace: () => http.del('/space'),

  // 成员
  members: () => http.get<Member[]>('/space/members'),
  addMember: (d: { userId: number; roleCode: string }) => http.post<Member>('/space/members', d),
  updateMember: (id: number, d: { roleCode?: string; attrs?: Record<string, any> | null }) => http.put<Member>(`/space/members/${id}`, d),
  removeMember: (id: number) => http.del(`/space/members/${id}`),
  searchUsers: (q: string) => http.get<UserBrief[]>('/auth/users', { q }),

  // 角色
  roles: () => http.get<Role[]>('/space/roles'),
  createRole: (d: { code: string; name: string; description?: string; permissions: string[] }) => http.post<Role>('/space/roles', d),
  updateRole: (id: number, d: { code?: string; name: string; description?: string; permissions: string[] }) => http.put<Role>(`/space/roles/${id}`, d),
  deleteRole: (id: number) => http.del(`/space/roles/${id}`),
  /** 在当前空间里删掉的系统角色 */
  hiddenRoles: () => http.get<HiddenRole[]>('/space/roles/hidden'),
  /** 系统角色恢复默认（改过的回到系统默认，删掉的重新出现） */
  resetRole: (code: string) => http.post('/space/roles/reset', { code }),
  perms: () => http.get<PermPoint[]>('/space/perms'),

  // 模型
  providers: () => http.get<Provider[]>('/models/providers'),
  createProvider: (d: ProviderInput) => http.post<Provider>('/models/providers', d),
  updateProvider: (id: number, d: ProviderInput) => http.put<Provider>(`/models/providers/${id}`, d),
  deleteProvider: (id: number) => http.del(`/models/providers/${id}`),
  testProvider: (id: number, modelId?: string) => http.post<ProviderTestResult>(`/models/providers/${id}/test`, { modelId }, { silent: true }),
  createModel: (providerId: number, d: ModelInput) => http.post<ModelDef>(`/models/providers/${providerId}/models`, d),
  updateModel: (id: number, d: ModelInput) => http.put<ModelDef>(`/models/defs/${id}`, d),
  deleteModel: (id: number) => http.del(`/models/defs/${id}`),
  modelOptions: () => http.get<ModelOptionGroup[]>('/models/options'),
  embedding: () => http.get<EmbeddingStatus>('/models/embedding', undefined, { silent: true }),

  // Agent
  agents: () => http.get<AgentInfo[]>('/agents'),
  updateAgent: (id: string, d: { modelRef?: string; config?: Record<string, any>; name?: string; description?: string }) =>
    http.put<AgentInfo>(`/agents/${id}`, d),
  /** 添加扩展 Agent（审核 Agent） */
  createAgent: (d: AgentCreateBody) => http.post<AgentInfo>('/agents', d),
  /** 删除扩展 Agent；内置的两个后端会拒绝 */
  deleteAgent: (id: string) => http.del(`/agents/${id}`),
}
