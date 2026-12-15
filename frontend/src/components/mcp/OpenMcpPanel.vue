<script setup lang="ts">
/**
 * 对外 MCP 服务：GET 自己作为一个 MCP Server，让别的 AI（Claude Code、Cursor、自建 Agent……）来调用。
 * 这里看地址、管理自己的访问令牌、复制接入配置、查看可用的工具。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { AlertTriangle, Copy, LoaderCircle, Plus, Trash2 } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, copyText, fmtTime } from '@/utils/format'
import { openApi, type AccessToken, type OpenMcpInfo } from '@/api/cli'

const loading = ref(true)
const info = ref<OpenMcpInfo | null>(null)
const tokens = ref<AccessToken[]>([])
/** 刚建好的令牌：明文只有这一次能看到 */
const fresh = ref<AccessToken | null>(null)

async function load() {
  try {
    const [i, t] = await Promise.all([openApi.info(), openApi.tokens()])
    info.value = i
    tokens.value = t || []
  } catch {
    /* 错误已提示 */
  } finally {
    loading.value = false
  }
}

const DAYS = [
  { value: 30, label: '30 天' },
  { value: 90, label: '90 天' },
  { value: 365, label: '1 年' },
  { value: 0, label: '长期有效' },
]
const form = reactive({ open: false, name: '', days: 90, saving: false })
function openCreate() {
  Object.assign(form, { open: true, name: '', days: 90, saving: false })
}
async function create() {
  if (form.saving) return
  if (!form.name.trim()) return toast.warning('给令牌起个名字，方便以后辨认是给谁用的')
  form.saving = true
  try {
    fresh.value = await openApi.createToken(form.name.trim(), form.days)
    form.open = false
    tokens.value = (await openApi.tokens()) || []
  } catch { /* 错误已提示 */ } finally { form.saving = false }
}
async function revoke(t: AccessToken) {
  const ok = await confirm({ title: '吊销访问令牌', message: `确定吊销「${t.name}」吗？用它接入的 AI 会立刻无法调用，且不能恢复。`, danger: true, okText: '吊销' })
  if (!ok) return
  try {
    await openApi.revokeToken(t.id)
    if (fresh.value?.id === t.id) fresh.value = null
    tokens.value = tokens.value.filter((x) => x.id !== t.id)
    toast.success('已吊销')
  } catch { /* 错误已提示 */ }
}

function copyFresh() {
  if (fresh.value?.token) copyText(fresh.value.token, '令牌已复制')
}

// ---------------- 接入方式 ----------------
const client = ref<'claude' | 'json' | 'curl'>('claude')
const url = computed(() => info.value?.url || '')
const tokenText = computed(() => fresh.value?.token || '<访问令牌>')
const snippet = computed(() => {
  if (client.value === 'claude') return `claude mcp add --transport http get ${url.value} \\\n  --header "Authorization: Bearer ${tokenText.value}"`
  if (client.value === 'json') {
    return JSON.stringify({ mcpServers: { get: { type: 'http', url: url.value, headers: { Authorization: `Bearer ${tokenText.value}` } } } }, null, 2)
  }
  return `curl -s ${url.value} \\\n  -H "Authorization: Bearer ${tokenText.value}" \\\n  -H "Content-Type: application/json" \\\n  -d '{"jsonrpc":"2.0","id":1,"method":"tools/list"}'`
})
const CLIENT_HINT: Record<string, string> = {
  claude: '在终端里运行一次即可。之后在 Claude Code 里直接说「用 get 查一下最近 7 天的工单量」。',
  json: '通用的 mcpServers 配置：放进项目的 .mcp.json，或 Cursor 等客户端的 MCP 配置里。',
  curl: '用来确认地址和令牌可用：能列出工具就说明通了。',
}
function paramsOf(t: OpenMcpInfo['tools'][number]): string {
  const p = t.inputSchema?.properties || {}
  const req = new Set(t.inputSchema?.required || [])
  return Object.keys(p).map((k) => (req.has(k) ? k : k + '?')).join(', ')
}

onMounted(load)
</script>

<template>
  <div v-if="loading" class="card card-pad"><div class="skeleton" style="height: 18px; width: 240px; margin-bottom: 12px" /><div class="skeleton" style="height: 14px; width: 60%" /></div>
  <div v-else class="open">
    <section class="card card-pad">
      <div class="section-title">GET 的 MCP 服务</div>
      <p class="lead">
        让别的 AI（Claude Code、Cursor、自建 Agent……）直接调用 GET：用自然语言问数、看数据表和指标口径、读报表、调用登记的 CLI 工具。
        调用时用的是访问令牌主人的身份和他在这个空间里的权限，问数走的是和页面上一样的完整链路，数据过滤规则照常生效。
      </p>
      <div class="kv"><span>地址</span><code class="mono">{{ url }}</code><button class="icon-btn sm" title="复制地址" @click="copyText(url, '地址已复制')"><Copy /></button></div>
      <div class="kv"><span>传输</span><b>Streamable HTTP（MCP {{ info?.protocolVersions?.[0] }} 及更早版本）</b></div>
      <div class="kv"><span>认证</span><b>请求头 <code class="code-inline">Authorization: Bearer 访问令牌</code></b></div>
      <p v-if="url.includes('localhost') || url.includes('127.0.0.1')" class="small muted" style="margin-top: 8px">
        现在的地址只有这台机器能访问。要让别的机器上的 AI 调用，需要把平台部署到它们能访问的地址，并把环境变量 GET_PUBLIC_URL 设成那个地址。
      </p>
    </section>

    <section class="card">
      <div class="card-head">
        <span>我的访问令牌 <span class="small muted" style="font-weight: 400">· 只在当前空间有效，权限等于我在这个空间里的权限</span></span>
        <button class="btn btn-sm btn-primary" @click="openCreate"><Plus /> 新建令牌</button>
      </div>
      <div v-if="fresh?.token" class="fresh">
        <div class="notice notice-warn" style="margin: 0 0 10px">
          <AlertTriangle /><div>令牌「{{ fresh.name }}」已建好。<b>明文只显示这一次</b>，现在就复制保存；离开这个页面后就看不到了。</div>
        </div>
        <div class="token-line"><code class="mono">{{ fresh.token }}</code><button class="btn btn-sm" @click="copyFresh"><Copy /> 复制</button></div>
      </div>
      <div v-if="tokens.length" class="table-wrap flat">
        <table class="table">
          <thead><tr><th>名称</th><th>令牌</th><th>到期</th><th>最近使用</th><th>创建</th><th /></tr></thead>
          <tbody>
            <tr v-for="t in tokens" :key="t.id">
              <td class="cell-main">{{ t.name }}</td>
              <td class="mono small">{{ t.prefix }}…</td>
              <td :title="fmtTime(t.expiresAt)">{{ t.expiresAt ? fmtTime(t.expiresAt).slice(0, 10) : '长期有效' }}</td>
              <td :title="fmtTime(t.lastUsedAt)">{{ t.lastUsedAt ? ago(t.lastUsedAt) : '还没用过' }}</td>
              <td :title="fmtTime(t.createdAt)">{{ ago(t.createdAt) }}</td>
              <td class="actions"><button class="icon-btn danger" title="吊销" @click="revoke(t)"><Trash2 /></button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-else-if="!fresh" class="empty-box" style="margin: 14px">还没有令牌。新建一个，把它配到你的 AI 客户端里。</div>
    </section>

    <section class="card">
      <div class="card-head">
        <span>接入方式</span>
        <div class="segmented" role="tablist" aria-label="接入方式">
          <button role="tab" :aria-selected="client === 'claude'" :class="{ active: client === 'claude' }" @click="client = 'claude'">Claude Code</button>
          <button role="tab" :aria-selected="client === 'json'" :class="{ active: client === 'json' }" @click="client = 'json'">JSON 配置</button>
          <button role="tab" :aria-selected="client === 'curl'" :class="{ active: client === 'curl' }" @click="client = 'curl'">curl 测试</button>
        </div>
      </div>
      <div class="card-body">
        <p class="small muted" style="margin-bottom: 8px">{{ CLIENT_HINT[client] }}<template v-if="!fresh?.token"> 把 &lt;访问令牌&gt; 换成你的令牌（新建令牌后这里会自动填好）。</template></p>
        <div class="snippet">
          <pre class="code-block">{{ snippet }}</pre>
          <button class="btn btn-sm snippet-copy" @click="copyText(snippet, '已复制')"><Copy /> 复制</button>
        </div>
      </div>
    </section>

    <section class="card">
      <div class="card-head"><span>工具 <span class="small muted" style="font-weight: 400">· 我的账号在这个空间里能用 {{ info?.tools.length || 0 }} 个</span></span></div>
      <div class="tools">
        <div v-for="t in info?.tools || []" :key="t.name" class="tool">
          <div class="tool-head">
            <code class="mono tool-name">{{ t.name }}</code>
            <span class="tool-title">{{ t.title }}</span>
            <span class="tag" :class="t.annotations?.readOnlyHint ? 'tag-green' : 'tag-orange'">{{ t.annotations?.readOnlyHint ? '只读' : '会执行' }}</span>
            <span v-if="paramsOf(t)" class="mono tiny faint">({{ paramsOf(t) }})</span>
          </div>
          <div class="small muted tool-desc">{{ t.description }}</div>
        </div>
      </div>
    </section>

    <Modal :open="form.open" title="新建访问令牌" subtitle="令牌代表你本人：拿到它的 AI 能做的事，和你在这个空间里能做的一样。" width="440px" @close="form.open = false">
      <div class="field"><label for="tk-name">名称 <span class="req">*</span></label><input id="tk-name" v-model="form.name" class="input" maxlength="64" placeholder="例如：我的 Claude Code" @keydown.enter="create" /></div>
      <div class="field">
        <label>有效期</label>
        <div class="segmented" role="radiogroup" aria-label="有效期">
          <button v-for="d in DAYS" :key="d.value" role="radio" :aria-checked="form.days === d.value" :class="{ active: form.days === d.value }" @click="form.days = d.value">{{ d.label }}</button>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="form.open = false">取消</button>
        <button class="btn btn-primary" :disabled="form.saving" @click="create"><LoaderCircle v-if="form.saving" class="spin" />创建</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.open { display: flex; flex-direction: column; gap: 14px; max-width: 1080px; }
.lead { margin: 6px 0 12px; color: var(--text-2); line-height: 1.7; }
.kv { display: flex; align-items: center; gap: 10px; padding: 4px 0; }
.kv > span { width: 44px; color: var(--text-3); flex-shrink: 0; }
.kv b { font-weight: 500; }
.kv code.mono { font-size: calc(var(--fs) + 0.5px); font-weight: 600; word-break: break-all; }
.fresh { padding: 14px 16px 4px; }
.token-line { display: flex; align-items: center; gap: 10px; padding: 10px 12px; border-radius: var(--radius); background: var(--bg-muted); border: 1px solid var(--border); }
.token-line code { flex: 1; min-width: 0; word-break: break-all; font-size: calc(var(--fs) - 0.5px); }
.table-wrap.flat { border: none; box-shadow: none; border-radius: 0 0 var(--radius-lg) var(--radius-lg); }
.snippet { position: relative; }
.snippet pre { margin: 0; white-space: pre-wrap; word-break: break-all; padding-right: 84px; }
.snippet-copy { position: absolute; top: 8px; right: 8px; }
.tools { padding: 4px 16px 10px; }
.tool { padding: 10px 0; border-bottom: 1px solid var(--divider); }
.tool:last-child { border-bottom: none; }
.tool-head { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; }
.tool-name { font-weight: 650; color: var(--text); }
.tool-title { color: var(--text-2); }
.tool-desc { margin-top: 4px; line-height: 1.6; }
</style>
