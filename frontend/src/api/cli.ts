import { http } from '@/api/http'

/**
 * CLI 工具（登记在空间里、可供 AI 调用的命令行程序）与对外的 MCP 服务（访问令牌、接入信息）。
 * 命令的风险级别由执行器判定：read 只读 / write 写 / high-risk-write 高危写；local、group 是不访问外部服务的本地命令和命令组。
 */
export type Risk = 'read' | 'write' | 'high-risk-write'
export const RISKS: { value: Risk; label: string; desc: string }[] = [
  { value: 'read', label: '只读', desc: '只能查：列出群、读消息、读文档和表格。' },
  { value: 'write', label: '写', desc: '还能发消息、建文档、改表格这类写操作。' },
  { value: 'high-risk-write', label: '高危写', desc: '还能删除、撤回；每次仍要使用者确认。' },
]
/** 自定义 CLI 的级别说明（命令由登记的清单决定级别，不像飞书 CLI 有固定含义） */
export const CUSTOM_RISK_DESC: Record<Risk, string> = {
  read: '只执行清单里标成「只读」的命令。',
  write: '标成「写」的命令也能执行。',
  'high-risk-write': '标成「高危写」的命令也能执行；每次仍要使用者确认。',
}
export const RISK_LABEL: Record<string, string> = { read: '只读', write: '写', 'high-risk-write': '高危写', local: '本地', group: '命令组' }
export const RISK_TAG: Record<string, string> = { read: 'tag-green', write: 'tag-orange', 'high-risk-write': 'tag-red', local: '', group: '' }

export interface CliRule { prefix: string; risk: Risk; note?: string }

/** 自定义 CLI 的程序来源 */
export type CliSource = 'system' | 'upload' | 'script'
export const SOURCES: { value: CliSource; label: string; desc: string }[] = [
  { value: 'script', label: '在线写脚本', desc: '直接在这里写 bash / Python / sh / Perl 脚本' },
  { value: 'upload', label: '上传程序文件', desc: 'Linux 可执行程序或脚本文件，最大 32 MB' },
  { value: 'system', label: '镜像里已有的程序', desc: '比如 curl、python3' },
]
export const SOURCE_LABEL: Record<string, string> = { system: '镜像里的程序', upload: '上传的程序', script: '在线脚本' }
/** 脚本解释器 */
export const RUNNERS: { value: string; label: string }[] = [
  { value: 'bash', label: 'bash' },
  { value: 'python3', label: 'Python 3' },
  { value: 'sh', label: 'sh' },
  { value: 'perl', label: 'Perl' },
]
export interface CliProgram { sha256: string; name: string; size: number }
export interface CliConfig {
  appId?: string
  brand?: 'feishu' | 'lark'
  /** 沿用哪个飞书消息通道的应用凭据 */
  channelId?: string
  baseArgs?: string[]
  env?: Record<string, string>
  rules?: CliRule[]
  timeout?: number
  /** 自定义 CLI：程序来源、解释器、脚本内容、上传的程序文件 */
  source?: CliSource
  runner?: string
  script?: string
  program?: CliProgram
  /** 清单以外的命令按哪一级执行；空 = 不执行 */
  defaultRisk?: Risk | ''
}
export interface CliTool {
  id: number
  toolKey: string
  name: string
  description?: string | null
  preset: 'lark' | 'custom'
  command: string
  maxRisk: Risk
  config: CliConfig
  enabled: boolean
  status?: string
  statusMessage?: string | null
  lastCheckedAt?: string | null
  secretInfo?: { appSecret?: boolean; env?: string[] }
  channelName?: string | null
  channelAppId?: string | null
}
export interface CliToolInput {
  toolKey?: string
  name?: string
  description?: string | null
  preset?: 'lark' | 'custom'
  command?: string
  maxRisk?: Risk
  enabled?: boolean
  config?: CliConfig
  secret?: { appSecret?: string; env?: Record<string, string | null> }
}
export interface CliPreset {
  key: string
  name: string
  command: string
  description: string
  homepage?: string
  installed: boolean
  version?: string | null
  examples?: { args: string[]; note: string }[]
}
export interface CliPresets {
  presets: CliPreset[]
  customAllowed: { command: string; installed: boolean ; version?: string | null }[]
  /** 自定义 CLI 的沙箱：开没开、连不连得上、CPU 架构、可用的解释器、部署方放行的程序清单 */
  custom?: { enabled: boolean; sandbox: boolean; arch?: string | null; runners?: Record<string, boolean>; allow?: string[] | null; error?: string | null }
  feishuChannels: { id: string; name: string; appId: string }[]
  error?: string
}
export interface CliRunResult {
  ok: boolean
  blocked: boolean
  risk?: string | null
  exit_code?: number | null
  command?: string
  stdout?: string
  stderr?: string
  data?: any
  timed_out?: boolean
  truncated?: boolean
  error?: string | null
  duration_ms?: number
}
export interface CliTestResult {
  ok: boolean
  installed?: boolean
  version?: string | null
  identity?: string | null
  detail?: { bot_name?: string; open_id?: string; sandbox?: boolean; arch?: string | null; kind?: string; runner?: string; size?: number; path?: string } | null
  error?: string | null
  duration_ms?: number
}

export const cliApi = {
  presets: () => http.get<CliPresets>('/cli/presets', undefined, { silent: true }),
  tools: () => http.get<CliTool[]>('/cli/tools'),
  create: (b: CliToolInput) => http.post<CliTool>('/cli/tools', b),
  update: (id: number, b: CliToolInput) => http.put<CliTool>(`/cli/tools/${id}`, b),
  remove: (id: number) => http.del(`/cli/tools/${id}`),
  test: (id: number) => http.post<{ result: CliTestResult; tool: CliTool }>(`/cli/tools/${id}/test`),
  run: (id: number, args: string[], confirm = false) => http.post<CliRunResult>(`/cli/tools/${id}/run`, { args, confirm }),
  help: (id: number, args: string[] = []) => http.post<{ ok: boolean; text: string; risk?: string | null; error?: string }>(`/cli/tools/${id}/help`, { args }),
  uploadProgram: (file: File) => {
    const fd = new FormData()
    fd.append('file', file)
    return http.upload<CliProgram>('/cli/programs', fd)
  },
}

/** 把一行命令拆成参数数组（认单引号、双引号），和在终端里敲的效果一致，但不经过 shell */
export function splitArgs(line: string): string[] {
  const out: string[] = []
  let cur = ''
  let quote: string | null = null
  let started = false
  for (let i = 0; i < line.length; i++) {
    const c = line[i]
    if (quote) {
      if (c === quote) quote = null
      else if (c === '\\' && quote === '"' && i + 1 < line.length && '"\\'.includes(line[i + 1])) cur += line[++i]
      else cur += c
    } else if (c === '"' || c === "'") {
      quote = c
      started = true
    } else if (/\s/.test(c)) {
      if (cur || started) out.push(cur)
      cur = ''
      started = false
    } else {
      cur += c
    }
  }
  if (cur || started) out.push(cur)
  return out
}

// ---------------- 对外的 MCP 服务 ----------------
export interface AccessToken {
  id: number
  name: string
  prefix: string
  expiresAt?: string | null
  lastUsedAt?: string | null
  createdAt?: string
  /** 明文，只在新建的那一次返回 */
  token?: string
}
export interface McpToolInfo {
  name: string
  title?: string
  description: string
  inputSchema: { properties?: Record<string, { type?: string; description?: string }>; required?: string[] }
  annotations?: { readOnlyHint?: boolean }
}
export interface OpenMcpInfo { url: string; protocolVersions: string[]; tools: McpToolInfo[] }

export const openApi = {
  tokens: () => http.get<AccessToken[]>('/access-tokens'),
  createToken: (name: string, days?: number) => http.post<AccessToken>('/access-tokens', { name, days }),
  revokeToken: (id: number) => http.del(`/access-tokens/${id}`),
  info: () => http.get<OpenMcpInfo>('/access-tokens/mcp', undefined, { silent: true }),
}
