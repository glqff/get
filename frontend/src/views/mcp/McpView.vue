<script setup lang="ts">
/**
 * 数据源 · MCP：每个数据源就是一个 MCP Server（直连数据库——填主机端口或 JDBC URL，内部用 GET 自带的内置 SQL MCP Server；或通过外部 MCP Server 接入），以及同步下来的数据表元数据；
 * 另外两个页签：CLI 工具（可供 AI 调用的命令行程序）、对外 MCP 服务（GET 自己作为 MCP Server 给别的 AI 调用）。
 */
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import {
  AlertTriangle, Braces, Check, Copy, FileJson, LoaderCircle, Pencil, PlugZap, Plus, RefreshCw, Search, Share2, SquareTerminal, Table2, Trash2, Wrench, X, Zap,
} from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import Modal from '@/components/ui/Modal.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Switch from '@/components/ui/Switch.vue'
import Empty from '@/components/ui/Empty.vue'
import JsonEditor from '@/components/ui/JsonEditor.vue'
import ServerFormModal from '@/components/mcp/ServerFormModal.vue'
import ToolDebugModal from '@/components/mcp/ToolDebugModal.vue'
import TablesPanel from '@/components/mcp/TablesPanel.vue'
import CliPanel from '@/components/mcp/CliPanel.vue'
import OpenMcpPanel from '@/components/mcp/OpenMcpPanel.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, copyText, duration, fmtTime, matchWords } from '@/utils/format'
import {
  dsMeta, mcpApi, parsePresets, transportLabel,
  type DsPreset, type McpConfig, type McpServer, type McpServerInput, type McpTestResult, type ToolMapExample,
} from '@/api/mcp'

const auth = useAuth()
const canEdit = computed(() => auth.can('datasource:edit'))

const tab = ref<'servers' | 'tables' | 'cli' | 'open'>('servers')
const cliPanel = ref<InstanceType<typeof CliPanel> | null>(null)
const cliCount = ref(0)
async function addCli() {
  tab.value = 'cli'
  await nextTick()
  cliPanel.value?.openCreate()
}
const loading = ref(true)
const failed = ref(false)
const servers = ref<McpServer[]>([])
const presets = ref<{ types: DsPreset[]; examples: ToolMapExample[] }>({ types: [], examples: [] })

async function load(silent = false) {
  if (!silent) loading.value = true
  failed.value = false
  try {
    servers.value = (await mcpApi.servers()) || []
  } catch {
    if (!silent) failed.value = true
  } finally {
    loading.value = false
  }
}
async function loadPresets() {
  try { presets.value = parsePresets(await mcpApi.presets()) } catch { /* 用前端内置的默认端口与示例 */ }
}

function target(s: McpServer): string {
  const c = (s.config || {}) as McpConfig
  if (s.transport === 'streamable-http' || s.transport === 'sse') return s.endpoint || '未配置 Endpoint'
  if (s.dsType === 'jdbc') return `${c.url || '未配置 JDBC URL'}${c.database ? ' / ' + c.database : ''}`
  if (s.transport === 'builtin') return `${c.host || '?'}:${c.port || '?'}${c.database ? ' / ' + c.database : ''}`
  return [c.command, ...(Array.isArray(c.args) ? c.args : [])].filter(Boolean).join(' ') || '未配置启动命令'
}
const STATUS: Record<string, { label: string; cls: string }> = {
  ok: { label: '连接正常', cls: 'ok' },
  error: { label: '连接异常', cls: 'err' },
  unknown: { label: '未检测', cls: '' },
}
const statusOf = (s: McpServer) => STATUS[s.status || 'unknown'] || STATUS.unknown

// ---------------- 搜索：名称、键名、数据源类型、接入方式、连接地址、说明、连接状态 ----------------
const srvQ = ref('')
const srvText = (s: McpServer) => [s.name, s.pluginKey, dsMeta(s.dsType).label, s.dsType, transportLabel(s.transport), target(s), s.description || '', statusOf(s).label, s.enabled ? '已启用' : '已停用'].join('\n')
const shownServers = computed(() => (srvQ.value.trim() ? servers.value.filter((s) => matchWords(srvText(s), srvQ.value)) : servers.value))

/** 列表行 -> 更新接口需要的完整请求体（不带 secret = 不修改密钥） */
function toPayload(s: McpServer, over: Partial<McpServerInput> = {}): McpServerInput {
  const body: McpServerInput = {
    pluginKey: s.pluginKey, name: s.name, description: s.description ?? null, dsType: s.dsType, transport: s.transport,
    endpoint: s.endpoint ?? null, config: (s.config || {}) as McpConfig, enabled: !!s.enabled, ...over,
  }
  if (s.headers !== undefined) body.headers = s.headers
  return body
}

// ---------------- 启停 ----------------
const toggling = reactive<Record<number, boolean>>({})
async function toggleEnabled(s: McpServer, v: boolean) {
  toggling[s.id] = true
  try {
    await mcpApi.updateServer(s.id, toPayload(s, { enabled: v }))
    s.enabled = v
    toast.success(v ? `已启用「${s.name}」` : `已停用「${s.name}」，问数时不再使用它`)
  } catch {
    /* 错误已提示 */
  } finally {
    toggling[s.id] = false
  }
}

// ---------------- 新建 / 编辑 ----------------
const formOpen = ref(false)
const formServer = ref<McpServer | null>(null)
function openForm(s: McpServer | null) {
  formServer.value = s
  formOpen.value = true
}

// ---------------- 测试连接 ----------------
const testing = reactive<Record<number, boolean>>({})
const testOpen = ref(false)
const testServer = ref<McpServer | null>(null)
const testResult = ref<McpTestResult | null>(null)

async function test(s: McpServer) {
  testing[s.id] = true
  testServer.value = s
  try {
    testResult.value = await mcpApi.testServer(s.id)
  } catch (e: any) {
    testResult.value = { ok: false, error: e?.message || '测试失败' }
  } finally {
    testing[s.id] = false
  }
  testOpen.value = true
  load(true)
}
const testInfo = computed(() => {
  const r = testResult.value
  const info = r?.serverInfo ?? r?.server_info
  if (!info) return ''
  if (typeof info === 'string') return info
  return [info.name, info.version].filter(Boolean).join(' ') || JSON.stringify(info)
})
const testMs = computed(() => testResult.value?.durationMs ?? testResult.value?.duration_ms)
const probeText = computed(() => {
  const p = testResult.value?.probe
  if (!p) return ''
  if (p.ok === false) return p.error || '探测查询失败'
  if (Array.isArray(p.rows)) return `探测查询通过，返回 ${p.rows.length} 行`
  if (typeof p.rows === 'number') return `探测查询通过，返回 ${p.rows} 行`
  return '探测查询通过'
})

// ---------------- 同步表结构 ----------------
const syncing = reactive<Record<number, boolean>>({})
const syncOpen = ref(false)
const syncServer = ref<McpServer | null>(null)
const syncDb = ref('')
const tablesKey = ref(0)

function openSync(s: McpServer) {
  syncServer.value = s
  syncDb.value = (s.config as McpConfig | null)?.database || ''
  syncOpen.value = true
}
async function sync() {
  const s = syncServer.value
  if (!s) return
  syncOpen.value = false
  syncing[s.id] = true
  try {
    const r = await mcpApi.syncTables(s.id, syncDb.value.trim() || undefined)
    toast.success(`「${s.name}」同步完成：${r?.tables ?? 0} 张表，已向量化 ${r?.indexed ?? 0} 张`)
    tablesKey.value++
    await load(true)
  } catch {
    /* 错误已提示 */
  } finally {
    syncing[s.id] = false
  }
}

// ---------------- 工具 / MCP JSON / 导入 / 删除 ----------------
const toolsOpen = ref(false)
const toolsServer = ref<McpServer | null>(null)
function openTools(s: McpServer) {
  toolsServer.value = s
  toolsOpen.value = true
}

const jsonOpen = ref(false)
const jsonServer = ref<McpServer | null>(null)
const jsonText = computed(() => (jsonServer.value?.mcpJson ? JSON.stringify(jsonServer.value.mcpJson, null, 2) : ''))
function openJson(s: McpServer) {
  jsonServer.value = s
  jsonOpen.value = true
}

const importOpen = ref(false)
const importText = ref('')
const importing = ref(false)
const IMPORT_PH = '{\n  "mcpServers": {\n    "doris": {\n      "command": "uvx",\n      "args": ["doris-mcp-server", "--transport", "stdio"],\n      "env": { "DORIS_HOST": "127.0.0.1", "DORIS_PORT": "9030", "DORIS_USER": "root", "DORIS_PASSWORD": "" }\n    },\n    "remote": { "type": "streamable-http", "url": "http://host:3000/mcp", "headers": { "Authorization": "Bearer ..." } }\n  }\n}'

async function doImport() {
  let parsed: any
  try {
    parsed = JSON.parse(importText.value)
  } catch {
    return toast.warning('不是合法的 JSON')
  }
  if (!parsed || typeof parsed !== 'object' || !parsed.mcpServers || typeof parsed.mcpServers !== 'object') {
    return toast.warning('需要标准格式：{"mcpServers": { "名称": { ... } }}')
  }
  importing.value = true
  try {
    const r = await mcpApi.importServers(parsed)
    const n = Array.isArray(r) ? r.length : r?.imported ?? r?.count ?? (Array.isArray(r?.servers) ? r.servers.length : Object.keys(parsed.mcpServers).length)
    toast.success(`已导入 ${n} 个 MCP Server，请逐个「测试连接」并补全工具映射`)
    importOpen.value = false
    importText.value = ''
    await load(true)
  } catch {
    /* 错误已提示 */
  } finally {
    importing.value = false
  }
}

async function remove(s: McpServer) {
  const ok = await confirm({
    title: '删除数据源',
    message: `确定删除「${s.name}」吗？它同步下来的 ${s.tableCount ?? 0} 张数据表元数据和向量索引会一并删除，引用它的指标需要重新指定数据源。`,
    danger: true,
    okText: '删除',
  })
  if (!ok) return
  try {
    await mcpApi.deleteServer(s.id)
    toast.success('已删除')
    tablesKey.value++
    await load(true)
  } catch {
    /* 错误已提示 */
  }
}

onMounted(() => {
  load()
  loadPresets()
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <div class="page-title">数据源 · MCP</div>
        <div class="page-sub">
          数据源可以直连数据库：Doris / StarRocks / ClickHouse / MySQL / Hive 填主机和端口，PostgreSQL / Oracle / SQL Server / 达梦等其他数据库填 JDBC URL；也可以通过已经部署好的 MCP Server 接入，用工具映射适配。不管哪种，问数主 Agent 都通过 MCP 工具读数。
          命令行程序（飞书 CLI，或自己写的脚本、上传的程序）登记在「CLI 工具」；让别的 AI 调用 GET，看「对外 MCP 服务」。
        </div>
      </div>
      <div v-if="canEdit" class="page-actions">
        <button class="btn" @click="importOpen = true"><FileJson /> 导入 MCP JSON</button>
        <button class="btn" @click="addCli"><SquareTerminal /> 添加 CLI</button>
        <button class="btn btn-primary" @click="openForm(null)"><Plus /> 添加数据源</button>
      </div>
    </div>

    <div class="tabs" role="tablist" aria-label="数据源">
      <button role="tab" :aria-selected="tab === 'servers'" :class="{ active: tab === 'servers' }" @click="tab = 'servers'">
        <PlugZap /> MCP 服务 <span class="count">{{ servers.length }}</span>
      </button>
      <button role="tab" :aria-selected="tab === 'tables'" :class="{ active: tab === 'tables' }" @click="tab = 'tables'">
        <Table2 /> 数据表
      </button>
      <button role="tab" :aria-selected="tab === 'cli'" :class="{ active: tab === 'cli' }" @click="tab = 'cli'">
        <SquareTerminal /> CLI 工具 <span class="count">{{ cliCount }}</span>
      </button>
      <button role="tab" :aria-selected="tab === 'open'" :class="{ active: tab === 'open' }" @click="tab = 'open'">
        <Share2 /> 对外 MCP 服务
      </button>
    </div>

    <!-- MCP 服务 -->
    <template v-if="tab === 'servers'">
      <div v-if="!loading && !failed && servers.length" class="toolbar">
        <SearchInput v-model="srvQ" placeholder="搜索名称、键名、类型、地址或说明" width="300px" />
        <span v-if="srvQ.trim()" class="small muted" aria-live="polite">匹配 {{ shownServers.length }} / {{ servers.length }} 个</span>
      </div>
      <div v-if="loading" class="srv-grid">
        <div v-for="i in 2" :key="i" class="card card-pad">
          <div class="skeleton" style="height: 18px; width: 200px; margin-bottom: 12px" />
          <div class="skeleton" style="height: 14px; margin-bottom: 8px" />
          <div class="skeleton" style="height: 14px; width: 60%" />
        </div>
      </div>
      <div v-else-if="failed" class="card">
        <div class="empty">
          <div class="empty-icon"><AlertTriangle /></div>
          <div class="empty-title">数据源加载失败</div>
          <button class="btn btn-sm" style="margin-top: 8px" @click="load()"><RefreshCw /> 重试</button>
        </div>
      </div>
      <div v-else-if="!servers.length" class="card">
        <Empty :icon="PlugZap" title="还没有数据源" description="添加一个数据源后，先「测试连接」，再「同步表结构」，就可以去智能问数里提问了。">
          <div v-if="canEdit" class="row" style="justify-content: center">
            <button class="btn btn-primary btn-sm" @click="openForm(null)"><Plus /> 添加数据源</button>
            <button class="btn btn-sm" @click="importOpen = true"><FileJson /> 导入 MCP JSON</button>
          </div>
        </Empty>
      </div>
      <div v-else-if="!shownServers.length" class="card">
        <Empty :icon="Search" title="没有匹配的数据源" :description="`名称、键名、类型、地址和说明里都没有「${srvQ.trim()}」。`">
          <button class="btn btn-sm" @click="srvQ = ''">清空搜索</button>
        </Empty>
      </div>
      <div v-else class="srv-grid">
        <div v-for="s in shownServers" :key="s.id" class="card srv" :class="{ off: !s.enabled }">
          <div class="srv-head">
            <span class="ds-badge" :style="{ background: dsMeta(s.dsType).hue }" aria-hidden="true">{{ dsMeta(s.dsType).short }}</span>
            <div style="min-width: 0; flex: 1">
              <div class="row">
                <span class="bold ellipsis" style="font-size: calc(var(--fs) + 1px)">{{ s.name }}</span>
                <span class="status" :class="statusOf(s).cls"><span class="dot" />{{ statusOf(s).label }}</span>
              </div>
              <div class="row wrap" style="gap: 6px; margin-top: 4px">
                <span class="tag tag-mono" title="mcpServers 中的键名">{{ s.pluginKey }}</span>
                <span class="tag tag-blue">{{ dsMeta(s.dsType).label }}</span>
                <span class="tag">{{ transportLabel(s.transport) }}</span>
              </div>
            </div>
            <Switch :model-value="!!s.enabled" :disabled="!canEdit || toggling[s.id]" :label="'启用 ' + s.name" @change="toggleEnabled(s, $event)" />
          </div>

          <div class="srv-body">
            <div class="mono small ellipsis" :title="target(s)">{{ target(s) }}</div>
            <div v-if="s.description" class="small muted clamp-2" style="margin-top: 4px">{{ s.description }}</div>
            <div v-if="s.status === 'error' && s.statusMessage" class="notice notice-danger" style="margin: 8px 0 0">
              <AlertTriangle /><span style="word-break: break-word">{{ s.statusMessage }}</span>
            </div>
            <div class="srv-stats">
              <span><b>{{ s.toolCount ?? 0 }}</b> 个工具</span>
              <span><b>{{ s.tableCount ?? 0 }}</b> 张数据表</span>
              <span :title="fmtTime(s.lastCheckedAt)">最近检查：{{ s.lastCheckedAt ? ago(s.lastCheckedAt) : '从未' }}</span>
            </div>
          </div>

          <div class="srv-foot">
            <button class="btn btn-sm" :disabled="!canEdit || testing[s.id]" @click="test(s)">
              <LoaderCircle v-if="testing[s.id]" class="spin" /><Zap v-else /> 测试连接
            </button>
            <button class="btn btn-sm" :disabled="!canEdit || syncing[s.id]" @click="openSync(s)">
              <LoaderCircle v-if="syncing[s.id]" class="spin" /><RefreshCw v-else /> {{ syncing[s.id] ? '同步中…' : '同步表结构' }}
            </button>
            <button class="btn btn-sm btn-ghost" @click="openTools(s)"><Wrench /> 工具</button>
            <button class="btn btn-sm btn-ghost" @click="openJson(s)"><Braces /> MCP JSON</button>
            <span class="spacer" />
            <template v-if="canEdit">
              <button class="icon-btn" title="编辑数据源" @click="openForm(s)"><Pencil /></button>
              <button class="icon-btn danger" title="删除数据源" @click="remove(s)"><Trash2 /></button>
            </template>
          </div>
        </div>
      </div>
    </template>

    <!-- 数据表 -->
    <TablesPanel v-else-if="tab === 'tables'" :key="tablesKey" :servers="servers" :can-edit="canEdit" />

    <!-- CLI 工具：一直挂着（切页签只是显隐），页签上的数量和「添加 CLI」按钮都要用到它 -->
    <CliPanel v-show="tab === 'cli'" ref="cliPanel" :can-edit="canEdit" @count="cliCount = $event" />
    <OpenMcpPanel v-if="tab === 'open'" />

    <!-- 新建 / 编辑 -->
    <ServerFormModal :open="formOpen" :server="formServer" :presets="presets" @close="formOpen = false" @saved="load(true)" />

    <!-- 工具调试 -->
    <ToolDebugModal :open="toolsOpen" :server="toolsServer" :can-edit="canEdit" @close="toolsOpen = false" />

    <!-- 测试连接结果 -->
    <Modal :open="testOpen" :title="'测试连接 · ' + (testServer?.name || '')" width="640px" @close="testOpen = false">
      <template v-if="testResult">
        <div class="row" style="margin-bottom: 12px">
          <span class="tag" :class="testResult.ok ? 'tag-green' : 'tag-red'"><Check v-if="testResult.ok" /><X v-else />{{ testResult.ok ? '连接成功' : '连接失败' }}</span>
          <span v-if="testMs !== undefined" class="small muted">耗时 {{ duration(testMs) }}</span>
          <span v-if="testInfo" class="small muted">· MCP Server：<span class="mono">{{ testInfo }}</span></span>
          <span v-if="testResult.database?.product" class="small muted">· 数据库：<span class="mono">{{ testResult.database.product }} {{ testResult.database.version || '' }}</span></span>
        </div>
        <div v-if="!testResult.ok && testResult.error" class="notice notice-danger"><AlertTriangle /><span style="white-space: pre-wrap; word-break: break-word">{{ testResult.error }}</span></div>
        <div v-if="probeText" class="notice" :class="testResult.probe?.ok === false ? 'notice-warn' : 'notice-info'">
          <AlertTriangle v-if="testResult.probe?.ok === false" /><Check v-else />
          <span style="word-break: break-word">{{ probeText }}</span>
        </div>
        <div class="label" style="margin-bottom: 6px">工具清单 <span class="tag tag-round">{{ testResult.tools?.length || 0 }}</span></div>
        <div v-if="testResult.tools?.length" class="table-wrap" style="box-shadow: none; max-height: 300px">
          <table class="table">
            <thead><tr><th>工具</th><th>说明</th></tr></thead>
            <tbody>
              <tr v-for="t in testResult.tools" :key="t.name">
                <td class="mono nowrap">{{ t.name }}</td>
                <td class="muted"><div class="clamp-2">{{ t.description || '—' }}</div></td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-else class="empty-box">没有拿到工具清单</div>
      </template>
      <template #footer>
        <button v-if="testResult?.ok && testServer && canEdit" class="btn" @click="testOpen = false; openSync(testServer)"><RefreshCw /> 同步表结构</button>
        <button class="btn btn-primary" @click="testOpen = false">知道了</button>
      </template>
    </Modal>

    <!-- 同步表结构 -->
    <Modal :open="syncOpen" :title="'同步表结构 · ' + (syncServer?.name || '')" subtitle="读取表与字段信息，写入数据表元数据并向量化，问数时用来选表。表多时需要一些时间。" width="480px" @close="syncOpen = false">
      <div class="field" style="margin-bottom: 0">
        <label for="sync-db">数据库</label>
        <input id="sync-db" v-model="syncDb" class="input mono" placeholder="留空则同步数据源配置里的默认数据库" @keydown.enter="sync" />
        <span class="hint">已同步过的表会保留你手动改过的表注释、时间字段和启停状态。</span>
      </div>
      <template #footer>
        <button class="btn" @click="syncOpen = false">取消</button>
        <button class="btn btn-primary" @click="sync"><RefreshCw /> 开始同步</button>
      </template>
    </Modal>

    <!-- MCP JSON -->
    <Modal :open="jsonOpen" :title="'MCP JSON · ' + (jsonServer?.name || '')" subtitle="标准 mcpServers 配置，密钥已打码；可以复制到其他支持 MCP 的客户端后补上密钥使用。" width="640px" @close="jsonOpen = false">
      <pre v-if="jsonText" class="code-block mcp-json">{{ jsonText }}</pre>
      <div v-else class="empty-box">后端没有返回这个数据源的 MCP JSON</div>
      <template #footer>
        <button class="btn" :disabled="!jsonText" @click="copyText(jsonText)"><Copy /> 复制</button>
        <button class="btn btn-primary" @click="jsonOpen = false">关闭</button>
      </template>
    </Modal>

    <!-- 导入 MCP JSON -->
    <Modal :open="importOpen" title="导入 MCP JSON" subtitle="粘贴标准的 mcpServers 配置，批量创建数据源。env 与 headers 会作为密钥加密保存。" width="680px" @close="importOpen = false">
      <div class="field" style="margin-bottom: 0">
        <label>mcpServers 配置</label>
        <JsonEditor v-model="importText" :rows="14" :placeholder="IMPORT_PH" />
        <span class="hint">带 url 的条目按 streamable-http（type 为 sse 时按 sse）接入，其余按 stdio；数据源类型会根据名称与命令猜测，导入后可再编辑。</span>
      </div>
      <template #footer>
        <button class="btn" @click="importOpen = false">取消</button>
        <button class="btn btn-primary" :disabled="importing || !importText.trim()" @click="doImport"><LoaderCircle v-if="importing" class="spin" /> 导入</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.srv-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(440px, 1fr)); gap: 16px; align-items: start; }
.srv { display: flex; flex-direction: column; min-width: 0; }
.srv.off { opacity: .72; }
.srv-head { display: flex; align-items: flex-start; gap: 10px; padding: 14px 16px 10px; }
.ds-badge { min-width: 34px; height: 34px; padding: 0 6px; border-radius: var(--radius); color: #fff; font-size: 11.5px; font-weight: 700; display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
.status { display: inline-flex; align-items: center; gap: 5px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); white-space: nowrap; flex-shrink: 0; }
.status.ok { color: var(--green-text); }
.status.err { color: var(--red-text); }
.srv-body { padding: 0 16px 12px; min-width: 0; }
.srv-stats { display: flex; flex-wrap: wrap; gap: 4px 16px; margin-top: 10px; font-size: calc(var(--fs) - 1px); color: var(--text-3); }
.srv-stats b { color: var(--text); font-weight: 600; }
.srv-foot { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding: 10px 12px; border-top: 1px solid var(--divider); }
.mcp-json { margin: 0; max-height: 420px; white-space: pre; word-break: normal; }
@media (max-width: 760px) {
  .srv-grid { grid-template-columns: 1fr; }
}
</style>
