import { http, type Page } from '@/api/http'

export type DsType = 'doris' | 'starrocks' | 'clickhouse' | 'mysql' | 'hive' | 'jdbc' | 'custom'
export type Transport = 'builtin' | 'stdio' | 'streamable-http' | 'sse'

export interface McpConfig {
  host?: string
  port?: number | string
  user?: string
  database?: string
  params?: Record<string, any>
  command?: string
  args?: string[]
  env?: Record<string, string>
  toolMap?: Record<string, any>
  timeout?: number
  /** JDBC：连接串、SQL 方言、指定的驱动（空 = 自动） */
  url?: string
  sqlDialect?: string
  driverId?: number
}
export interface McpSecret { password?: string; token?: string; env?: Record<string, string>; headers?: Record<string, string> }

export interface McpServer {
  id: number
  pluginKey: string
  name: string
  description?: string | null
  dsType: DsType | string
  transport: Transport | string
  endpoint?: string | null
  headers?: Record<string, string> | null
  config?: McpConfig | null
  hasSecret?: boolean
  enabled: boolean
  /** unknown / ok / error */
  status?: string
  statusMessage?: string | null
  lastCheckedAt?: string | null
  toolCount?: number
  tableCount?: number
  /** 标准 {"mcpServers": {...}}，密钥已打码 */
  mcpJson?: any
}

export interface McpServerInput {
  pluginKey: string
  name: string
  description?: string | null
  dsType: string
  transport: string
  endpoint?: string | null
  headers?: Record<string, string> | null
  config: McpConfig
  /** 留空/不传 = 不修改 */
  secret?: McpSecret
  enabled: boolean
}

export interface ToolItem {
  id?: number
  pluginId?: number
  name: string
  description?: string | null
  riskLevel?: string
  inputSchema?: any
  input_schema?: any
  enabled?: boolean
}

export interface McpTestResult {
  ok: boolean
  serverInfo?: any
  server_info?: any
  tools?: ToolItem[]
  probe?: { ok?: boolean; rows?: any; error?: string } | null
  /** JDBC：后端直连数据库拿到的产品和版本 */
  database?: { product?: string; version?: string; driver?: string } | null
  error?: string | null
  durationMs?: number
  duration_ms?: number
}

export interface ToolInvokeResult { ok: boolean; result?: any; data?: any; durationMs?: number; duration_ms?: number; error?: string }

export interface ColumnMeta { name: string; type?: string; comment?: string; key?: string }
export interface TableMeta {
  id: number
  pluginId: number
  dbName: string
  tableName: string
  tableComment?: string | null
  columnsJson?: ColumnMeta[] | null
  timeColumn?: string | null
  rowCount?: number | null
  enabled: boolean
  /** pending / indexed / failed / skipped */
  indexStatus?: string
  syncedAt?: string | null
  updatedAt?: string
}

export interface McpOption { id: number; name: string; dsType: string; status?: string }

/** /mcp/presets 的原始返回，结构由后端决定，前端做宽松解析（见 parsePresets） */
export interface DsPreset { dsType: string; label: string; defaultPort?: number; transportHint?: string; builtin?: boolean }
export interface ToolMapExample { name: string; description?: string; transport?: string; endpoint?: string; toolMap?: Record<string, any> }

export const mcpApi = {
  servers: () => http.get<McpServer[]>('/mcp/servers'),
  createServer: (d: McpServerInput) => http.post<McpServer>('/mcp/servers', d),
  updateServer: (id: number, d: McpServerInput) => http.put<McpServer>(`/mcp/servers/${id}`, d),
  deleteServer: (id: number) => http.del(`/mcp/servers/${id}`),
  importServers: (mcpJson: any) => http.post<any>('/mcp/servers/import', { mcpJson }),
  testServer: (id: number) => http.post<McpTestResult>(`/mcp/servers/${id}/test`, {}, { silent: true }),
  tools: (id: number) => http.get<ToolItem[]>(`/mcp/servers/${id}/tools`),
  invokeTool: (id: number, tool: string, args: any) => http.post<ToolInvokeResult>(`/mcp/servers/${id}/tools/invoke`, { tool, args }, { silent: true }),
  syncTables: (id: number, database?: string) => http.post<{ tables: number; indexed: number }>(`/mcp/servers/${id}/sync-tables`, database ? { database } : {}),
  tables: (q: { serverId?: number | null; q?: string; page?: number; size?: number }) => http.get<Page<TableMeta>>('/mcp/tables', q),
  table: (id: number) => http.get<TableMeta>(`/mcp/tables/${id}`),
  updateTable: (id: number, d: { tableComment?: string | null; timeColumn?: string | null; enabled?: boolean; columnsJson?: ColumnMeta[] }) =>
    http.put<TableMeta>(`/mcp/tables/${id}`, d),
  presets: () => http.get<any>('/mcp/presets', undefined, { silent: true }),
  options: () => http.get<McpOption[]>('/mcp/options'),
}

export const DS_TYPES: { value: DsType; label: string; defaultPort: number; short: string; hue: string }[] = [
  { value: 'doris', label: 'Apache Doris', defaultPort: 9030, short: 'Do', hue: 'var(--viz-1)' },
  { value: 'starrocks', label: 'StarRocks', defaultPort: 9030, short: 'SR', hue: 'var(--viz-4)' },
  { value: 'clickhouse', label: 'ClickHouse', defaultPort: 8123, short: 'CH', hue: 'var(--viz-2)' },
  { value: 'mysql', label: 'MySQL', defaultPort: 3306, short: 'My', hue: 'var(--viz-3)' },
  { value: 'hive', label: 'Hive', defaultPort: 10000, short: 'Hv', hue: 'var(--viz-7)' },
  { value: 'jdbc', label: 'JDBC 连接', defaultPort: 0, short: 'JDBC', hue: 'var(--viz-5)' },
  { value: 'custom', label: '自定义 MCP', defaultPort: 0, short: 'MCP', hue: 'var(--viz-muted)' },
]

/**
 * 接入方式，界面上分两级：
 * - 直连数据库（transport=builtin）：填主机端口或 JDBC URL，GET 自己连库。内部由 GET 自带的内置 SQL MCP Server 读数，不用另外部署；
 * - 通过 MCP Server 接入：连接已经部署好的外部 MCP Server，再选传输方式 stdio / streamable-http / sse。
 * label 用在数据源卡片的标签和搜索里，short 是第二级按钮上的文字。
 */
export const TRANSPORTS: { value: Transport; label: string; short: string; desc: string }[] = [
  { value: 'builtin', label: '直连', short: '直连', desc: '填连接信息，GET 自己连库（内部用自带的内置 SQL MCP Server），不用另外部署' },
  { value: 'stdio', label: 'MCP · stdio', short: 'stdio', desc: '执行器在本机启动命令行 MCP Server，通过标准输入输出通信' },
  { value: 'streamable-http', label: 'MCP · streamable-http', short: 'streamable-http', desc: '通过 HTTP 连接已经部署好的 MCP Server' },
  { value: 'sse', label: 'MCP · sse', short: 'sse', desc: '旧版 SSE 传输的 MCP Server' },
]
/** 「通过 MCP Server 接入」下面的三种传输方式 */
export const MCP_TRANSPORTS = TRANSPORTS.filter((t) => t.value !== 'builtin')

export function dsMeta(t: string) {
  return DS_TYPES.find((d) => d.value === t) || DS_TYPES[DS_TYPES.length - 1]
}

export function transportLabel(t: string) {
  return TRANSPORTS.find((x) => x.value === t)?.label || t
}

/** 宽松解析 /mcp/presets：既支持 {types:[], examples:[]}，也支持扁平数组 */
export function parsePresets(raw: any): { types: DsPreset[]; examples: ToolMapExample[] } {
  const out = { types: [] as DsPreset[], examples: [] as ToolMapExample[] }
  if (!raw) return out
  const pushAny = (x: any) => {
    if (!x || typeof x !== 'object') return
    const toolMap = x.toolMap || x.tool_map
    if (toolMap && typeof toolMap === 'object') {
      out.examples.push({ name: x.name || x.label || x.title || '示例', description: x.description || x.desc, transport: x.transport, endpoint: x.endpoint || x.url, toolMap })
    } else if (x.dsType || x.ds_type) {
      out.types.push({ dsType: x.dsType || x.ds_type, label: x.label || x.name || x.dsType, defaultPort: x.defaultPort ?? x.default_port, transportHint: x.transportHint, builtin: x.builtin })
    }
  }
  if (Array.isArray(raw)) raw.forEach(pushAny)
  else if (typeof raw === 'object') {
    Object.values(raw).forEach((v: any) => {
      if (Array.isArray(v)) v.forEach(pushAny)
      else pushAny(v)
    })
  }
  return out
}

// ---------------- JDBC ----------------

/** 常见数据库：URL 前缀和模板、默认 SQL 方言、驱动是否内置 */
export interface JdbcKind { key: string; label: string; prefix: string; template: string; dialect: string; bundled: boolean }
export interface JdbcDriver {
  id: number; name: string; fileName: string; sha256: string; size: number; driverClasses?: string; version?: string | null
  createdBy?: number; createdAt?: string
}
export interface JdbcDrivers { kinds: JdbcKind[]; bundled: { className: string; version: string }[]; uploaded: JdbcDriver[] }

/** 决定 AI 写 SQL 的语法、Harness 解析改写 SQL 的方式；空 = 按 JDBC URL 自动判断 */
export const SQL_DIALECTS: { value: string; label: string }[] = [
  { value: '', label: '按 JDBC URL 自动判断' },
  { value: 'postgres', label: 'PostgreSQL（人大金仓等兼容库也选它）' },
  { value: 'oracle', label: 'Oracle（达梦等兼容库也选它）' },
  { value: 'tsql', label: 'SQL Server（T-SQL）' },
  { value: 'mysql', label: 'MySQL（TiDB、OceanBase MySQL 模式等）' },
  { value: 'trino', label: 'Trino' },
  { value: 'presto', label: 'Presto' },
  { value: 'snowflake', label: 'Snowflake' },
  { value: 'redshift', label: 'Amazon Redshift' },
  { value: 'hive', label: 'Hive' },
  { value: 'spark', label: 'Spark SQL' },
  { value: 'clickhouse', label: 'ClickHouse' },
  { value: 'doris', label: 'Apache Doris' },
  { value: 'starrocks', label: 'StarRocks' },
  { value: 'duckdb', label: 'DuckDB' },
  { value: 'sqlite', label: 'SQLite' },
]

export const jdbcApi = {
  drivers: () => http.get<JdbcDrivers>('/jdbc/drivers', undefined, { silent: true }),
  uploadDriver: (file: File, name?: string) => {
    const fd = new FormData()
    fd.append('file', file)
    if (name) fd.append('name', name)
    return http.upload<JdbcDriver>('/jdbc/drivers', fd)
  },
  deleteDriver: (id: number) => http.del(`/jdbc/drivers/${id}`),
}

/** 按 URL 前缀认出是哪种数据库（认不出来 = 其他） */
export function jdbcKindOf(url: string, kinds: JdbcKind[]): JdbcKind | undefined {
  const u = (url || '').trim().toLowerCase()
  return kinds.find((k) => k.key !== 'other' && u.startsWith(k.prefix)) || kinds.find((k) => k.key === 'other')
}
