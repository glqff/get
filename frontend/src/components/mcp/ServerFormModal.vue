<script setup lang="ts">
/**
 * 新建 / 编辑数据源。每个数据源就是一个 MCP Server，「接入方式」分两级：
 * - 直连数据库（transport=builtin）：填主机端口，由执行器以 stdio 拉起 GET 自带的内置 SQL MCP Server 直接连库；
 *   JDBC 连接也只能直连：填 JDBC URL，由 GET 后端用 JDBC 驱动连库（内置 SQL MCP Server 的 jdbc 模式把查数转给后端）；
 * - 通过 MCP Server 接入：再选 stdio / streamable-http / sse，连外部 MCP Server，用 toolMap 适配工具名与参数名。
 * 表单下方实时预览标准 mcpServers JSON（密钥打码）。
 */
import { computed, reactive, ref, watch } from 'vue'
import { AlertTriangle, Check, Copy, LoaderCircle, Trash2, Upload } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Switch from '@/components/ui/Switch.vue'
import JsonEditor from '@/components/ui/JsonEditor.vue'
import Select from '@/components/ui/Select.vue'
import { confirm, toast } from '@/components/ui/toast'
import { bytes, copyText } from '@/utils/format'
import { useAuth } from '@/stores/auth'
import {
  DS_TYPES, MCP_TRANSPORTS, SQL_DIALECTS, jdbcApi, jdbcKindOf, mcpApi,
  type DsPreset, type JdbcDriver, type JdbcDrivers, type JdbcKind, type McpConfig, type McpSecret, type McpServer, type McpServerInput, type ToolMapExample,
} from '@/api/mcp'

const props = defineProps<{
  open: boolean
  server: McpServer | null
  presets: { types: DsPreset[]; examples: ToolMapExample[] }
}>()
const emit = defineEmits<{ close: []; saved: [] }>()

const KEY_RE = /^[a-zA-Z][a-zA-Z0-9_-]{1,62}$/
const KNOWN_KEYS = ['host', 'port', 'user', 'database', 'params', 'command', 'args', 'env', 'toolMap', 'timeout', 'url', 'sqlDialect', 'driverId']
const BUILTIN_MODULE = 'app.mcp_servers.sql_server'

/** 后端 presets 没给示例时的兜底模板 */
const FALLBACK_EXAMPLES: ToolMapExample[] = [
  {
    name: 'Apache Doris 官方 doris-mcp-server',
    toolMap: {
      query: { tool: 'exec_query', sql_arg: 'sql', args: { db_name: '' } },
      list_tables: { tool: 'get_db_table_list', db_arg: 'db_name' },
      describe_table: { tool: 'get_table_schema', db_arg: 'db_name', table_arg: 'table_name' },
    },
  },
  {
    name: '与内置 SQL MCP Server 同名的工具',
    toolMap: {
      query: { tool: 'run_query', sql_arg: 'sql', max_rows_arg: 'max_rows', args: {} },
      list_tables: { tool: 'list_tables', db_arg: 'database' },
      describe_table: { tool: 'describe_table', db_arg: 'database', table_arg: 'table' },
      export_csv: { tool: 'export_csv' },
    },
  },
]

const form = reactive({
  name: '', pluginKey: '', description: '', dsType: 'doris', transport: 'builtin', enabled: true,
  host: '', port: '' as string | number, user: '', password: '', database: '', paramsText: '',
  command: '', argsText: '', envText: '', secretEnvText: '',
  endpoint: '', headersText: '', token: '', secretHeadersText: '',
  toolMapText: '', timeout: 120 as number | string,
  url: '', sqlDialect: '', driverId: '' as number | '', kindKey: '',
})
const keyTouched = ref(false)
const saving = ref(false)

const editing = computed(() => !!props.server)
const isHttp = computed(() => form.transport === 'streamable-http' || form.transport === 'sse')
const isDirect = computed(() => form.transport === 'builtin')
const transportDesc = computed(() => MCP_TRANSPORTS.find((t) => t.value === form.transport)?.desc || '')
/** 「通过 MCP Server 接入」上次选的传输方式：切到直连再切回来时沿用 */
const lastExternal = ref('streamable-http')
const examples = computed(() => (props.presets.examples.length ? props.presets.examples : FALLBACK_EXAMPLES).filter((e) => e.toolMap))

// ---------------- JDBC ----------------
const auth = useAuth()
const isJdbc = computed(() => form.dsType === 'jdbc')
const isAdmin = computed(() => !!(auth.user?.isAdmin || auth.isSystemAdmin))
const drivers = ref<JdbcDrivers | null>(null)
const kinds = computed<JdbcKind[]>(() => drivers.value?.kinds || [])
const currentKind = computed(() => kinds.value.find((k) => k.key === form.kindKey))
const driverOptions = computed(() => [
  { value: '', label: '自动（内置驱动，或按 URL 匹配上传的驱动）' },
  ...(drivers.value?.uploaded || []).map((d) => ({ value: d.id, label: d.name + (d.version ? ' · ' + d.version : ''), sub: d.driverClasses || '' })),
])
const autoDialect = computed(() => {
  if (form.sqlDialect) return ''
  const k = jdbcKindOf(form.url, kinds.value)
  const d = SQL_DIALECTS.find((x) => x.value && x.value === k?.dialect)
  return d ? `，现在按 URL 认作 ${d.label.replace(/（.*$/, '')}` : '，认不出来时按通用 SQL'
})
/** 上传的驱动里有没有这类数据库的（按驱动类名粗略判断） */
const KIND_CLASS: Record<string, string> = { dm: 'dm.jdbc', kingbase: 'kingbase', db2: 'db2', trino: 'trino' }
function hasDriverFor(k: JdbcKind) {
  if (k.bundled) return true
  const up = drivers.value?.uploaded || []
  const hint = KIND_CLASS[k.key]
  return hint ? up.some((d) => (d.driverClasses || '').toLowerCase().includes(hint)) : up.length > 0
}
async function loadDrivers() {
  try {
    drivers.value = await jdbcApi.drivers()
  } catch {
    drivers.value = null
  }
  if (isJdbc.value && !form.kindKey) form.kindKey = jdbcKindOf(form.url, kinds.value)?.key || ''
}
function pickKind(k: JdbcKind) {
  const prev = currentKind.value
  form.kindKey = k.key
  // URL 还是空的或还是上一个模板：换成这个数据库的模板；方言没手动改过：跟着换
  if (!form.url.trim() || (prev && form.url.trim() === prev.template)) form.url = k.template
  if (!form.sqlDialect || (prev && form.sqlDialect === prev.dialect)) form.sqlDialect = k.dialect
}
function onUrl() {
  const k = jdbcKindOf(form.url, kinds.value)
  if (k && form.url.trim().length > 6) form.kindKey = k.key
}

const driverInput = ref<HTMLInputElement | null>(null)
const uploading = ref(false)
async function onDriverFile(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  uploading.value = true
  try {
    const d = await jdbcApi.uploadDriver(file, file.name.replace(/\.jar$/i, ''))
    toast.success(`驱动「${d.name}」已上传`)
    await loadDrivers()
  } catch {
    /* 错误已提示 */
  } finally {
    uploading.value = false
  }
}
async function removeDriver(d: JdbcDriver) {
  const ok = await confirm({ title: '删除 JDBC 驱动', message: `删除「${d.name}」后，靠它连接的数据源会连不上（指定了它的数据源要先换掉驱动）。确定删除？`, danger: true })
  if (!ok) return
  try {
    await jdbcApi.deleteDriver(d.id)
    if (form.driverId === d.id) form.driverId = ''
    toast.success('驱动已删除')
    await loadDrivers()
  } catch {
    /* 错误已提示 */
  }
}

function defaultPort(ds: string): number {
  const p = props.presets.types.find((t) => t.dsType === ds)?.defaultPort
  return p || DS_TYPES.find((t) => t.value === ds)?.defaultPort || 0
}
const pretty = (o: any) => (o && typeof o === 'object' && Object.keys(o).length ? JSON.stringify(o, null, 2) : '')

function reset() {
  const s = props.server
  const c = (s?.config || {}) as McpConfig
  form.name = s?.name || ''
  form.pluginKey = s?.pluginKey || ''
  form.description = s?.description || ''
  form.dsType = s?.dsType || 'doris'
  form.transport = s?.transport || 'builtin'
  lastExternal.value = s && s.transport !== 'builtin' ? s.transport : 'streamable-http'
  form.enabled = s ? !!s.enabled : true
  form.host = c.host || ''
  form.port = c.port ?? (s ? '' : defaultPort('doris'))
  form.user = c.user || (s ? '' : 'root')
  form.password = ''
  form.database = c.database || ''
  form.paramsText = pretty(c.params)
  form.command = c.command || ''
  form.argsText = Array.isArray(c.args) ? c.args.join('\n') : ''
  form.envText = pretty(c.env)
  form.secretEnvText = ''
  form.endpoint = s?.endpoint || ''
  form.headersText = pretty(s?.headers)
  form.token = ''
  form.secretHeadersText = ''
  form.toolMapText = pretty(c.toolMap)
  form.timeout = c.timeout ?? 120
  form.url = c.url || ''
  form.sqlDialect = c.sqlDialect || ''
  form.driverId = c.driverId || ''
  form.kindKey = ''
  if (form.dsType === 'jdbc' && !s) form.user = ''
  keyTouched.value = !!s
}
watch(() => props.open, (v) => {
  if (!v) return
  reset()
  loadDrivers()
}, { immediate: true })

function pickDsType(t: string) {
  const prevDefault = defaultPort(form.dsType)
  form.dsType = t
  if (t === 'custom' && form.transport === 'builtin') form.transport = lastExternal.value
  if (t === 'jdbc') {
    form.transport = 'builtin'
    if (!editing.value && form.user === 'root') form.user = ''
    if (!form.kindKey) form.kindKey = jdbcKindOf(form.url, kinds.value)?.key || ''
    return
  }
  // 端口还是上一个类型的默认值（或没填）时，跟着类型换默认端口
  if (form.transport === 'builtin' && (!form.port || Number(form.port) === prevDefault)) form.port = defaultPort(t) || ''
}
function pickTransport(t: string) {
  if (t === 'builtin' && form.dsType === 'custom') return
  if (t !== 'builtin' && form.dsType === 'jdbc') return
  form.transport = t
  if (t !== 'builtin') lastExternal.value = t
  if (t === 'builtin' && !form.port) form.port = defaultPort(form.dsType) || ''
}
/** 接入方式第一级：直连数据库（builtin），或通过 MCP Server 接入（回到上次选的传输方式） */
function pickMode(direct: boolean) {
  pickTransport(direct ? 'builtin' : lastExternal.value)
}

// 新建时根据类型和库名自动生成 mcpServers 的键名，用户手动改过就不再覆盖
watch(() => [form.dsType, form.database, form.kindKey, props.open], () => {
  if (!props.open || editing.value || keyTouched.value) return
  const db = form.database.trim().replace(/[^a-zA-Z0-9_-]/g, '-').replace(/^-+|-+$/g, '')
  const prefix = form.dsType === 'jdbc' ? (form.kindKey && form.kindKey !== 'other' ? form.kindKey : 'jdbc') : form.dsType
  form.pluginKey = `${prefix}-${db || 'default'}`.slice(0, 62)
})

function parseObj(text: string, label: string): Record<string, any> | undefined {
  const t = text.trim()
  if (!t) return undefined
  let v: any
  try {
    v = JSON.parse(t)
  } catch {
    throw new Error(`${label}不是合法的 JSON`)
  }
  if (!v || typeof v !== 'object' || Array.isArray(v)) throw new Error(`${label}必须是一个 JSON 对象`)
  return v
}
function tryObj(text: string): Record<string, any> {
  try { return parseObj(text, '') || {} } catch { return {} }
}
const lines = (text: string) => text.split('\n').map((s) => s.trim()).filter(Boolean)
const strMap = (o: Record<string, any>) => Object.fromEntries(Object.entries(o).map(([k, v]) => [k, typeof v === 'string' ? v : JSON.stringify(v)]))
const maskMap = (o: Record<string, any>) => Object.fromEntries(Object.keys(o).map((k) => [k, '******']))

function buildPayload(): McpServerInput {
  const name = form.name.trim()
  if (!name) throw new Error('请填写名称')
  const key = form.pluginKey.trim()
  if (!KEY_RE.test(key)) throw new Error('键名须以字母开头，只能包含字母、数字、下划线和短横线（2~63 位）')

  // 保留界面上没有暴露的 config 键
  const orig = (props.server?.config || {}) as Record<string, any>
  const config: McpConfig & Record<string, any> = {}
  Object.keys(orig).forEach((k) => { if (!KNOWN_KEYS.includes(k)) config[k] = orig[k] })
  config.timeout = Math.max(5, Number(form.timeout) || 120)
  if (form.database.trim()) config.database = form.database.trim()

  const secret: McpSecret = {}
  let endpoint: string | null = null
  let headers: Record<string, string> | null = null

  if (form.transport === 'builtin') {
    if (form.dsType === 'custom') throw new Error('自定义 MCP 不能直连，请选择「通过 MCP Server 接入」')
    if (form.dsType === 'jdbc') {
      const url = form.url.trim()
      if (!/^jdbc:/i.test(url)) throw new Error('请填写以 jdbc: 开头的 JDBC URL')
      config.url = url
      config.user = form.user.trim()
      config.sqlDialect = form.sqlDialect
      if (form.driverId) config.driverId = Number(form.driverId)
      const params = parseObj(form.paramsText, '连接属性')
      if (params) config.params = params
      if (form.password) secret.password = form.password
    } else {
    if (!form.host.trim()) throw new Error('请填写主机地址')
    const port = Number(form.port)
    if (!port || port < 1 || port > 65535) throw new Error('请填写正确的端口')
    config.host = form.host.trim()
    config.port = port
    config.user = form.user.trim()
    const params = parseObj(form.paramsText, '连接参数')
    if (params) config.params = params
    if (form.password) secret.password = form.password
    }
  } else if (form.transport === 'stdio') {
    if (!form.command.trim()) throw new Error('请填写启动命令')
    config.command = form.command.trim()
    config.args = lines(form.argsText)
    const env = parseObj(form.envText, '环境变量')
    if (env) config.env = strMap(env)
    const senv = parseObj(form.secretEnvText, '密钥环境变量')
    if (senv) secret.env = strMap(senv)
  } else {
    endpoint = form.endpoint.trim()
    if (!/^https?:\/\//.test(endpoint)) throw new Error('Endpoint 须以 http:// 或 https:// 开头')
    headers = strMap(parseObj(form.headersText, '请求头') || {})
    if (form.token.trim()) secret.token = form.token.trim()
    const sh = parseObj(form.secretHeadersText, '密钥请求头')
    if (sh) secret.headers = strMap(sh)
  }
  if (form.transport !== 'builtin') {
    const tm = parseObj(form.toolMapText, '工具映射')
    if (tm) config.toolMap = tm
  }

  const body: McpServerInput = {
    pluginKey: key, name, description: form.description.trim() || null, dsType: form.dsType, transport: form.transport,
    endpoint, headers, config, enabled: form.enabled,
  }
  if (Object.keys(secret).length) body.secret = secret
  return body
}

const PH_SECRET_ENV = '{"DORIS_PASSWORD": "..."}'
const PH_SECRET_HEADERS = '{"X-Api-Key": "..."}'
const PH_KEEP_SECRET = '留空表示不修改已保存的密钥'

/** 编辑时：后端返回的 mcpJson 里已打码的密钥项（值里带 ****），预览时原样保留 */
const savedMasked = computed(() => {
  const pick = (o: any): Record<string, string> =>
    Object.fromEntries(Object.entries(o && typeof o === 'object' ? o : {}).filter(([, v]) => typeof v === 'string' && v.includes('****'))) as Record<string, string>
  const all = props.server?.mcpJson?.mcpServers
  const saved = all && typeof all === 'object' ? all[props.server!.pluginKey] || Object.values(all)[0] || {} : {}
  return { env: pick((saved as any).env), headers: pick((saved as any).headers) }
})

/** 按当前表单拼出标准 mcpServers JSON（与后端保存后的展示一致，密钥打码） */
const preview = computed(() => {
  let server: Record<string, any>
  const hasSaved = !!props.server?.hasSecret
  if (isHttp.value) {
    const headers: Record<string, string> = { ...strMap(tryObj(form.headersText)), ...savedMasked.value.headers, ...maskMap(tryObj(form.secretHeadersText)) }
    if (form.token.trim()) headers.Authorization = 'Bearer ******'
    server = { type: form.transport, url: form.endpoint.trim() }
    if (Object.keys(headers).length) server.headers = headers
  } else if (form.transport === 'builtin' && isJdbc.value) {
    // 和后端保存后展示的一致：连接串和密码不出后端，内置 Server 只拿到数据源 id 和方言
    const k = currentKind.value || jdbcKindOf(form.url, kinds.value)
    const env: Record<string, string> = {
      GET_DS_DIALECT: 'jdbc',
      GET_DS_JDBC_ID: props.server ? String(props.server.id) : '（保存后生成）',
      GET_DS_SQL_DIALECT: form.sqlDialect || k?.dialect || 'jdbc',
      GET_DS_JDBC_KIND: k?.label || '',
      GET_DS_DATABASE: form.database.trim(),
      GET_DS_TIMEOUT: String(form.timeout || 120),
    }
    server = { command: 'python', args: ['-m', BUILTIN_MODULE], env }
  } else if (form.transport === 'builtin') {
    const env: Record<string, string> = {
      GET_DS_DIALECT: form.dsType,
      GET_DS_HOST: form.host.trim(),
      GET_DS_PORT: String(form.port || ''),
      GET_DS_USER: form.user.trim(),
      GET_DS_PASSWORD: form.password || hasSaved ? '******' : '',
      GET_DS_DATABASE: form.database.trim(),
    }
    const params = tryObj(form.paramsText)
    if (Object.keys(params).length) env.GET_DS_PARAMS = JSON.stringify(params)
    server = { command: 'python', args: ['-m', BUILTIN_MODULE], env }
  } else {
    server = { command: form.command.trim(), args: lines(form.argsText), env: { ...strMap(tryObj(form.envText)), ...savedMasked.value.env, ...maskMap(tryObj(form.secretEnvText)) } }
  }
  return JSON.stringify({ mcpServers: { [form.pluginKey.trim() || 'my-datasource']: server } }, null, 2)
})

function fillToolMap(e: ToolMapExample) {
  form.toolMapText = JSON.stringify(e.toolMap, null, 2)
  if (!form.endpoint && e.endpoint && isHttp.value) form.endpoint = e.endpoint
}


async function submit() {
  let body: McpServerInput
  try {
    body = buildPayload()
  } catch (e: any) {
    return toast.warning(e.message)
  }
  saving.value = true
  try {
    if (props.server) await mcpApi.updateServer(props.server.id, body)
    else await mcpApi.createServer(body)
    toast.success(props.server ? '数据源已保存' : '数据源已添加，建议先「测试连接」再「同步表结构」')
    emit('saved')
    emit('close')
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal
    :open="open" :title="editing ? '编辑数据源 · ' + (server?.name || '') : '添加数据源'"
    subtitle="可以直连数据库（填主机端口，或任意 JDBC URL），也可以通过已经部署好的 MCP Server 接入；问数主 Agent 统一通过 MCP 工具读数。" width="720px" :mask-closable="false" @close="emit('close')"
  >
    <!-- 1. 数据源类型 -->
    <div class="field">
      <label>数据源类型</label>
      <div class="ds-grid" role="radiogroup" aria-label="数据源类型">
        <button
          v-for="d in DS_TYPES" :key="d.value" type="button" class="pick" :class="{ on: form.dsType === d.value }"
          role="radio" :aria-checked="form.dsType === d.value" @click="pickDsType(d.value)"
        >
          <span class="ds-badge" :style="{ background: d.hue }">{{ d.short }}</span>
          <span class="ellipsis">{{ d.label }}</span>
          <Check v-if="form.dsType === d.value" class="pick-check" />
        </button>
      </div>
    </div>

    <!-- 2. 接入方式：直连数据库，或通过 MCP Server 接入（再选传输方式） -->
    <div class="field">
      <label>接入方式</label>
      <div class="tp-grid" role="radiogroup" aria-label="接入方式">
        <button
          type="button" class="pick tp" :class="{ on: isDirect }" role="radio" :aria-checked="isDirect" :disabled="form.dsType === 'custom'"
          :title="form.dsType === 'custom' ? '自定义 MCP 没有可以直连的数据库，只能通过 MCP Server 接入' : ''" @click="pickMode(true)"
        >
          <span class="bold">直连数据库</span>
          <span class="tiny muted">{{ isJdbc ? '填 JDBC URL 和账号，GET 用 JDBC 驱动直接连库，不用另外部署 MCP Server' : '填主机、端口和账号，GET 直接连库读数，不用另外部署 MCP Server' }}</span>
        </button>
        <button
          type="button" class="pick tp" :class="{ on: !isDirect }" role="radio" :aria-checked="!isDirect" :disabled="form.dsType === 'jdbc'"
          :title="form.dsType === 'jdbc' ? 'JDBC 连接由 GET 直接连库，只能选直连' : ''" @click="pickMode(false)"
        >
          <span class="bold">通过 MCP Server 接入</span>
          <span class="tiny muted">连接已经部署好的 MCP Server（官方的或自己写的），用工具映射适配工具名</span>
        </button>
      </div>
      <div v-if="!isDirect" class="tp-sub">
        <span class="tiny muted">传输方式</span>
        <div class="segmented" role="radiogroup" aria-label="MCP 传输方式">
          <button
            v-for="t in MCP_TRANSPORTS" :key="t.value" type="button" :class="{ active: form.transport === t.value }"
            role="radio" :aria-checked="form.transport === t.value" :title="t.desc" @click="pickTransport(t.value)"
          >{{ t.short }}</button>
        </div>
        <span class="tiny muted">{{ transportDesc }}</span>
      </div>
    </div>

    <!-- 3. 基本信息 -->
    <div class="form-row">
      <div class="field">
        <label for="mcp-name">名称 <span class="req">*</span></label>
        <input id="mcp-name" v-model="form.name" class="input" placeholder="例如：Doris 商家数仓" maxlength="128" />
      </div>
      <div class="field">
        <label for="mcp-key">键名（mcpServers 中的 key）<span class="req">*</span></label>
        <input id="mcp-key" v-model="form.pluginKey" class="input mono" placeholder="例如：doris-ecom" :disabled="editing" @input="keyTouched = true" />
      </div>
    </div>
    <div class="field">
      <label for="mcp-desc">描述</label>
      <input id="mcp-desc" v-model="form.description" class="input" placeholder="这个数据源里有什么数据（可选）" maxlength="1024" />
    </div>

    <!-- 4. 连接信息 -->
    <template v-if="form.transport === 'builtin' && isJdbc">
      <div class="field">
        <label>数据库</label>
        <div class="kind-grid" role="radiogroup" aria-label="数据库">
          <button
            v-for="k in kinds" :key="k.key" type="button" class="pick kind" :class="{ on: form.kindKey === k.key }"
            role="radio" :aria-checked="form.kindKey === k.key" @click="pickKind(k)"
          >
            <span class="bold kind-name" :title="k.label">{{ k.label }}</span>
            <span class="tiny" :class="hasDriverFor(k) ? 'muted' : 'need'">{{ k.bundled ? '驱动已内置' : hasDriverFor(k) ? '已上传驱动' : '要先上传驱动' }}</span>
          </button>
        </div>
      </div>
      <div class="field">
        <label for="mcp-jdbc-url">JDBC URL <span class="req">*</span></label>
        <input id="mcp-jdbc-url" v-model="form.url" class="input mono" :placeholder="currentKind?.template || 'jdbc:postgresql://主机:5432/库名'" @input="onUrl" />
        <span class="hint">GET 后端直接用 JDBC 驱动连库，在只读事务里执行。密码填在下面，不要写进 URL；能加载类、读写本地文件的连接参数一律不支持。建议给 GET 一个只读账号。</span>
      </div>
      <div class="form-row-3">
        <div class="field">
          <label for="mcp-jdbc-user">用户名</label>
          <input id="mcp-jdbc-user" v-model="form.user" class="input mono" autocomplete="off" />
        </div>
        <div class="field">
          <label for="mcp-jdbc-pwd">密码</label>
          <input id="mcp-jdbc-pwd" v-model="form.password" class="input mono" type="password" autocomplete="new-password" :placeholder="editing ? '留空表示不修改' : '没有密码可留空'" />
        </div>
        <div class="field">
          <label for="mcp-jdbc-db">默认 schema / 库</label>
          <input id="mcp-jdbc-db" v-model="form.database" class="input mono" placeholder="例如：public、dbo、SALES" />
        </div>
      </div>
      <div class="form-row">
        <div class="field">
          <label>SQL 方言</label>
          <Select v-model="form.sqlDialect" :options="SQL_DIALECTS" />
          <span class="hint">AI 按这个语法写 SQL{{ autoDialect }}</span>
        </div>
        <div class="field">
          <label>驱动</label>
          <Select v-model="form.driverId" :options="driverOptions" />
          <span class="hint">PostgreSQL / Oracle / SQL Server / MySQL 已内置；同一种库有多个版本的驱动时可以指定一个。</span>
        </div>
      </div>
      <div class="field">
        <label>连接属性（可选，JSON）</label>
        <JsonEditor v-model="form.paramsText" :rows="3" placeholder='例如：{"sslmode": "require"}（PostgreSQL）、{"encrypt": "false"}（SQL Server）' />
      </div>
      <div v-if="isAdmin" class="drivers">
        <div class="drivers-head">
          <span class="bold">上传的驱动</span>
          <span class="tiny muted">只有平台管理员能上传和删除，所有空间共用；驱动会在 GET 后端里运行，只传数据库厂商官方发布的 jar</span>
          <span class="spacer" />
          <input ref="driverInput" type="file" accept=".jar" hidden @change="onDriverFile" />
          <button type="button" class="btn btn-sm" :disabled="uploading" @click="driverInput?.click()">
            <LoaderCircle v-if="uploading" class="spin" /><Upload v-else /> 上传驱动 jar
          </button>
        </div>
        <div v-if="drivers?.uploaded?.length" class="driver-list">
          <div v-for="d in drivers.uploaded" :key="d.id" class="driver-row">
            <span class="ellipsis bold">{{ d.name }}</span>
            <span class="tiny muted mono ellipsis">{{ d.driverClasses }}</span>
            <span class="tiny muted nowrap">{{ d.version ? d.version + ' · ' : '' }}{{ bytes(d.size) }}</span>
            <button type="button" class="icon-btn danger" title="删除驱动" @click="removeDriver(d)"><Trash2 /></button>
          </div>
        </div>
        <div v-else class="tiny muted">还没有上传过驱动。达梦、人大金仓、Db2、Trino 等数据库要先上传厂商的 JDBC 驱动 jar。</div>
      </div>
      <div v-else-if="currentKind && !hasDriverFor(currentKind)" class="notice notice-warn">
        <AlertTriangle /><span>{{ currentKind.label }} 的驱动没有内置，要请平台管理员先在「添加数据源 → JDBC 连接」里上传驱动 jar。</span>
      </div>
    </template>

    <template v-else-if="form.transport === 'builtin'">
      <div class="conn-row">
        <div class="field">
          <label for="mcp-host">主机 <span class="req">*</span></label>
          <input id="mcp-host" v-model="form.host" class="input mono" placeholder="例如：127.0.0.1 或 host.docker.internal" />
        </div>
        <div class="field">
          <label for="mcp-port">端口 <span class="req">*</span></label>
          <input id="mcp-port" v-model="form.port" class="input mono" type="number" min="1" max="65535" />
        </div>
      </div>
      <div class="form-row-3">
        <div class="field">
          <label for="mcp-user">用户名</label>
          <input id="mcp-user" v-model="form.user" class="input mono" autocomplete="off" />
        </div>
        <div class="field">
          <label for="mcp-pwd">密码</label>
          <input id="mcp-pwd" v-model="form.password" class="input mono" type="password" autocomplete="new-password" :placeholder="editing ? '留空表示不修改' : '没有密码可留空'" />
        </div>
        <div class="field">
          <label for="mcp-db">默认数据库</label>
          <input id="mcp-db" v-model="form.database" class="input mono" placeholder="例如：ecom_dw" />
        </div>
      </div>
      <div class="field">
        <label>连接参数（可选，JSON）</label>
        <JsonEditor v-model="form.paramsText" :rows="3" placeholder='例如：{"charset": "utf8mb4", "connect_timeout": 10}' />
      </div>
    </template>

    <template v-else-if="form.transport === 'stdio'">
      <div class="field">
        <label for="mcp-cmd">启动命令 <span class="req">*</span></label>
        <input id="mcp-cmd" v-model="form.command" class="input mono" placeholder="例如：uvx 或 python" />
        <span class="hint">命令在执行器所在的机器 / 容器内运行，需要事先安装好。</span>
      </div>
      <div class="field">
        <label for="mcp-args">参数（每行一个）</label>
        <textarea id="mcp-args" v-model="form.argsText" class="textarea mono" rows="3" placeholder="doris-mcp-server&#10;--transport&#10;stdio" />
      </div>
      <div class="form-row">
        <div class="field">
          <label>环境变量（非密钥，JSON）</label>
          <JsonEditor v-model="form.envText" :rows="4" placeholder='{"DORIS_HOST": "127.0.0.1", "DORIS_PORT": "9030"}' />
        </div>
        <div class="field">
          <label>密钥环境变量（JSON，加密保存）</label>
          <JsonEditor v-model="form.secretEnvText" :rows="4" :placeholder="editing ? PH_KEEP_SECRET : PH_SECRET_ENV" />
        </div>
      </div>
      <div class="field">
        <label for="mcp-db2">默认数据库</label>
        <input id="mcp-db2" v-model="form.database" class="input mono" placeholder="同步表结构、探测查询时使用（可选）" />
      </div>
    </template>

    <template v-else>
      <div class="field">
        <label for="mcp-url">Endpoint URL <span class="req">*</span></label>
        <input id="mcp-url" v-model="form.endpoint" class="input mono" :placeholder="form.transport === 'sse' ? 'http://host:port/sse' : 'http://host:port/mcp'" />
      </div>
      <div class="form-row">
        <div class="field">
          <label>请求头（非密钥，JSON）</label>
          <JsonEditor v-model="form.headersText" :rows="4" placeholder='{"X-Tenant": "demo"}' />
        </div>
        <div class="field">
          <label>密钥请求头（JSON，加密保存）</label>
          <JsonEditor v-model="form.secretHeadersText" :rows="4" :placeholder="editing ? PH_KEEP_SECRET : PH_SECRET_HEADERS" />
        </div>
      </div>
      <div class="form-row">
        <div class="field">
          <label for="mcp-token">Bearer Token</label>
          <input id="mcp-token" v-model="form.token" class="input mono" type="password" autocomplete="new-password" :placeholder="editing ? '留空表示不修改' : '可选，会以 Authorization: Bearer 发送'" />
        </div>
        <div class="field">
          <label for="mcp-db3">默认数据库</label>
          <input id="mcp-db3" v-model="form.database" class="input mono" placeholder="同步表结构、探测查询时使用（可选）" />
        </div>
      </div>
    </template>

    <!-- 5. 工具映射（外部 MCP Server） -->
    <div v-if="form.transport !== 'builtin'" class="field">
      <label>工具映射 toolMap（JSON）</label>
      <div class="row wrap" style="margin-bottom: 2px">
        <span class="tiny muted">一键填入示例：</span>
        <button v-for="e in examples" :key="e.name" type="button" class="btn btn-sm" :title="e.description || ''" @click="fillToolMap(e)">{{ e.name }}</button>
      </div>
      <JsonEditor v-model="form.toolMapText" :rows="8" placeholder='{"query": {"tool": "exec_query", "sql_arg": "sql"}, "list_tables": {...}, "describe_table": {...}}' />
      <span class="hint">把外部 MCP Server 的工具名、参数名映射到 GET 需要的四个动作：query（执行 SQL）、list_tables、describe_table、export_csv（可选）。留空表示工具名和直连时用的内置 SQL MCP Server 相同。</span>
    </div>

    <!-- 6. 其他 -->
    <div class="misc">
      <div class="field" style="margin-bottom: 0; width: 180px">
        <label for="mcp-timeout">超时（秒）</label>
        <input id="mcp-timeout" v-model="form.timeout" class="input" type="number" min="5" max="1800" />
      </div>
      <div class="row" style="padding-bottom: 6px">
        <Switch v-model="form.enabled" label="启用数据源" />
        <span>启用（问数时可用）</span>
      </div>
    </div>

    <!-- 7. MCP JSON 预览 -->
    <div class="preview">
      <div class="preview-head">
        <span class="bold">MCP 配置预览</span>
        <span class="tiny muted">标准 mcpServers 格式，密钥已打码</span>
        <span class="spacer" />
        <button type="button" class="btn btn-sm btn-ghost" @click="copyText(preview)"><Copy /> 复制</button>
      </div>
      <pre class="code-block">{{ preview }}</pre>
      <div v-if="isDirect" class="tiny muted" style="margin-top: 4px">直连时 GET 用自带的内置 SQL MCP Server 连库读数，上面就是它的配置。</div>
      <div v-if="editing && server?.hasSecret" class="tiny muted" style="margin-top: 4px">已保存的密钥不会回显；密钥输入框留空表示沿用原值。</div>
    </div>

    <template #footer>
      <button class="btn" @click="emit('close')">取消</button>
      <button class="btn btn-primary" :disabled="saving" @click="submit"><LoaderCircle v-if="saving" class="spin" /> {{ editing ? '保存' : '添加' }}</button>
    </template>
  </Modal>
</template>

<style scoped>
.ds-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; }
.tp-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; }
.tp-sub { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-top: 8px; }
.pick {
  position: relative; display: flex; align-items: center; gap: 8px; padding: 8px 10px; border: 1px solid var(--border); border-radius: var(--radius-md);
  background: var(--bg-elev); cursor: pointer; text-align: left; min-width: 0; transition: border-color .15s, box-shadow .15s;
}
.pick:hover:not(:disabled) { border-color: var(--border-strong); }
.pick.on { border-color: var(--primary); box-shadow: var(--ring); }
.pick:focus-visible { outline: none; box-shadow: var(--ring); }
.pick:disabled { opacity: .5; cursor: not-allowed; }
.pick.tp { flex-direction: column; align-items: flex-start; gap: 2px; }
.pick-check { width: 14px; height: 14px; color: var(--primary-text); margin-left: auto; flex-shrink: 0; }
.ds-badge { min-width: 28px; height: 22px; padding: 0 5px; border-radius: var(--radius-sm); color: #fff; font-size: 10.5px; font-weight: 700; display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
.conn-row { display: grid; grid-template-columns: 1fr 160px; gap: 14px; }
.kind-grid { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; }
.kind-name { line-height: 1.35; overflow-wrap: anywhere; }
.pick.kind { flex-direction: column; align-items: flex-start; gap: 2px; }
.need { color: var(--warning-text, var(--warning)); }
.drivers { border: 1px solid var(--border); border-radius: var(--radius-md); padding: 10px 12px; margin-bottom: 16px; }
.drivers-head { display: flex; align-items: center; gap: 8px; margin-bottom: 8px; flex-wrap: wrap; }
.drivers-head .tiny { flex: 1 1 260px; min-width: 0; }
.driver-list { display: flex; flex-direction: column; gap: 4px; }
.driver-row { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1.4fr) auto 28px; gap: 10px; align-items: center; padding: 4px 0; border-top: 1px solid var(--divider); }
.driver-row:first-child { border-top: none; }
.misc { display: flex; align-items: flex-end; gap: 24px; margin-bottom: 16px; }
.preview { border-top: 1px solid var(--divider); padding-top: 12px; }
.preview-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.preview pre { margin: 0; max-height: 240px; white-space: pre; word-break: normal; }
@media (max-width: 760px) {
  .ds-grid, .tp-grid, .conn-row, .kind-grid { grid-template-columns: 1fr; }
}
</style>
