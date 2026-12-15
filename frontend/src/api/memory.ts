import { http, type Page } from '@/api/http'

/** 记忆库：kind=user 用户记忆库（人工维护）/ kind=llm 大模型记忆库（记忆 Agent 维护） */
export interface MemoryStore {
  id: string
  name: string
  description?: string
  kind: 'user' | 'llm'
  isDefault?: boolean
  status?: string
  docCount?: number
  activeCount?: number
  candidateCount?: number
  createdAt?: string
  updatedAt?: string
}

export interface MemoryDoc {
  id: number
  storeId: string
  path: string
  /** 所在文件夹；0 = 根目录 */
  folderId?: number
  /** 详情接口才有：文件夹在库内的路径，如 /客服域/工单 */
  folderPath?: string
  title: string
  content?: string | null
  category: string
  tags?: string[] | null
  source: string
  originDocId?: number | null
  originVersion?: number | null
  scopeUserId?: number | null
  confidence?: number | null
  version: number
  status: string
  size?: number
  indexStatus?: string
  chunkCount?: number
  indexError?: string | null
  hitCount?: number
  lastHitAt?: string | null
  updatedBy?: string | null
  createdAt?: string
  updatedAt?: string
}

/** 用户记忆库的文件夹（平铺返回，前端拼成树） */
export interface MemoryFolder {
  id: number
  storeId: string
  /** 0 = 根目录 */
  parentId: number
  name: string
  /** 直接放在这个文件夹里的条目数（不含子文件夹） */
  docCount: number
  /** 库内路径，如 /客服域/工单 */
  path?: string
  createdAt?: string
}

export interface MemoryRevision {
  id: number
  docId: number
  version: number
  title?: string
  content?: string
  changeType: string
  reason?: string | null
  sourceRef?: string | null
  operator?: string | null
  createdAt?: string
}

export interface DocInput {
  title: string
  path?: string
  content: string
  category: string
  tags: string[]
  /** 0 / 不传 = 全员；用户 id = 仅该用户生效 */
  scopeUserId?: number
  /** 新建时放进哪个文件夹（0 = 根目录） */
  folderId?: number
}

export interface SearchBody {
  query: string
  kinds?: string[]
  storeIds?: string[]
  statuses?: string[]
  topK?: number
}

export interface SearchHit {
  kind: string
  owner: string
  storeId?: string
  storeName?: string
  refId?: string
  title?: string
  path?: string
  text?: string
  score: number
  status?: string
}

export interface SearchResult { model?: string; dim?: number; results: SearchHit[] }

export const CATEGORIES: { value: string; label: string; tag: string; hint: string }[] = [
  { value: 'term', label: '业务术语', tag: 'tag-blue', hint: '业务叫法与字段/取值的对应关系，例如「加急工单 = priority_name 为 加急」' },
  { value: 'caliber', label: '指标口径', tag: 'tag-purple', hint: '指标怎么算、包含与排除什么、金额单位等' },
  { value: 'sql_pattern', label: 'SQL 范式', tag: 'tag-cyan', hint: '某类问题的标准写法，可附示例 SQL' },
  { value: 'filter_rule', label: '筛选规则', tag: 'tag-orange', hint: '默认要带或要排除的筛选条件' },
  { value: 'preference', label: '用户偏好', tag: 'tag-green', hint: '默认时间范围、常看的维度、喜欢的图表等' },
  { value: 'correction', label: '纠错经验', tag: 'tag-red', hint: '曾经答错的问题与正确做法' },
  { value: 'schema_note', label: '表结构说明', tag: '', hint: '表的用途、分区字段、字段含义、表间关联键' },
  { value: 'note', label: '其他', tag: '', hint: '其他需要问数时参考的说明' },
]

export const DOC_STATUSES: { value: string; label: string; tag: string }[] = [
  { value: 'active', label: '生效', tag: 'tag-green' },
  { value: 'candidate', label: '候选', tag: 'tag-orange' },
  { value: 'rejected', label: '已否决', tag: 'tag-red' },
  { value: 'archived', label: '归档', tag: '' },
]

export const DOC_SOURCES: { value: string; label: string; tag: string }[] = [
  { value: 'manual', label: '人工录入', tag: 'tag-blue' },
  { value: 'upload', label: '上传', tag: 'tag-blue' },
  { value: 'annotation', label: '打标沉淀', tag: 'tag-cyan' },
  { value: 'copied', label: '拷贝', tag: '' },
  { value: 'agent', label: '反思', tag: 'tag-purple' },
  { value: 'rsi', label: 'RSI', tag: 'tag-orange' },
]

export const CHANGE_TYPES: Record<string, { label: string; tag: string }> = {
  create: { label: '新建', tag: 'tag-green' },
  update: { label: '更新', tag: 'tag-blue' },
  merge: { label: '合并', tag: 'tag-purple' },
  copy: { label: '拷贝', tag: '' },
  rollback: { label: '回滚', tag: 'tag-orange' },
  accept: { label: '采纳', tag: 'tag-green' },
  reject: { label: '否决', tag: 'tag-red' },
  delete: { label: '删除', tag: 'tag-red' },
}

function find<T extends { value: string }>(list: T[], v: any): T | undefined {
  return list.find((x) => x.value === v)
}
export const categoryOf = (v: any) => find(CATEGORIES, v) || { value: String(v || ''), label: String(v || '-'), tag: '', hint: '' }
export const docStatusOf = (v: any) => find(DOC_STATUSES, v) || { value: String(v || ''), label: String(v || '-'), tag: '' }
export const docSourceOf = (v: any) => find(DOC_SOURCES, v) || { value: String(v || ''), label: String(v || '-'), tag: '' }
export const changeTypeOf = (v: any) => CHANGE_TYPES[v] || { label: String(v || '-'), tag: '' }

export const memoryApi = {
  stores: () => http.get<MemoryStore[]>('/memory-stores'),
  storeOptions: () => http.get<MemoryStore[]>('/memory-stores/options'),
  createStore: (body: { name: string; description?: string; kind: string }) => http.post<MemoryStore>('/memory-stores', body),
  updateStore: (id: string, body: { name: string; description?: string }) => http.put<MemoryStore>(`/memory-stores/${id}`, body),
  deleteStore: (id: string) => http.del(`/memory-stores/${id}`),

  docs: (storeId: string, query: Record<string, any>) => http.get<Page<MemoryDoc>>(`/memory-stores/${storeId}/docs`, query),
  /** 详情（含 content）。兼容直接返回条目或 {doc: ...} 两种形态 */
  doc: async (id: number) => {
    const r = await http.get<any>(`/memory-docs/${id}`)
    return (r && r.doc ? r.doc : r) as MemoryDoc
  },
  createDoc: (storeId: string, body: DocInput) => http.post<MemoryDoc>(`/memory-stores/${storeId}/docs`, body),
  updateDoc: (id: number, body: DocInput) => http.put<MemoryDoc>(`/memory-docs/${id}`, body),
  deleteDoc: (id: number) => http.del(`/memory-docs/${id}`),
  upload: (storeId: string, files: File[], folderId = 0) => {
    const fd = new FormData()
    files.forEach((f) => fd.append('files', f))
    if (folderId > 0) fd.append('folderId', String(folderId))
    return http.upload<any>(`/memory-stores/${storeId}/upload`, fd)
  },
  folders: (storeId: string) => http.get<MemoryFolder[]>(`/memory-stores/${storeId}/folders`),
  createFolder: (storeId: string, body: { name: string; parentId: number }) => http.post<MemoryFolder>(`/memory-stores/${storeId}/folders`, body),
  /** 改名（name）或移到别的文件夹下（parentId，0 = 根目录） */
  updateFolder: (id: number, body: { name?: string; parentId?: number }) => http.put<MemoryFolder>(`/memory-folders/${id}`, body),
  /** 删除文件夹：里面的条目和子文件夹移到上一级 */
  deleteFolder: (id: number) => http.del<{ docs: number; folders: number }>(`/memory-folders/${id}`),
  moveDocs: (storeId: string, ids: number[], folderId: number) => http.post<{ moved: number }>(`/memory-stores/${storeId}/docs/move`, { ids, folderId }),
  revisions: (id: number) => http.get<MemoryRevision[]>(`/memory-docs/${id}/revisions`),
  rollback: (id: number, version: number) => http.post<MemoryDoc>(`/memory-docs/${id}/rollback`, { version }),
  reindex: (id: number) => http.post<any>(`/memory-docs/${id}/reindex`),
  /** 整库重建向量索引：换了向量模型、维度或向量库之后用。条目多时要等一会儿 */
  reindexStore: (storeId: string) =>
    http.post<{ count: number; indexed: number; skipped: number; failed: number }>(`/memory-stores/${storeId}/reindex`),
  setStatus: (id: number, status: string) => http.put<any>(`/memory-docs/${id}/status`, { status }),

  /** 触发记忆 Agent：把用户记忆库拷贝/合并到大模型记忆库 */
  sync: () => http.post<{ copied?: number; refreshed?: number; archived?: number; merged?: number }>('/memory/sync'),
  /** 手动触发记忆 Agent 对最近回合做反思 */
  reflect: (sessionId?: string) => http.post<{ turns?: number; ops?: number }>('/memory/reflect', sessionId ? { sessionId } : {}),
  agentRuns: (page: number, size: number) => http.get<Page<any>>('/memory/agent-runs', { page, size }),

  search: (body: SearchBody) => http.post<SearchResult>('/memory/search', body),
  /** 向量模型与 Milvus 状态（失败时静默） */
  embedding: () => http.get<any>('/models/embedding', undefined, { silent: true }),
}
