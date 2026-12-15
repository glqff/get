<script setup lang="ts">
/**
 * 智能问数：左侧会话列表，右侧对话流 + 结果工作台。
 * 提问后订阅会话的 SSE：event（步骤 / 工具 / 模型）→ 进度；delta → 话术与建议的流式文本；turn → 最终结果。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  ArrowUp, BarChart3, ChevronDown, FileText, LayoutDashboard, Loader2, MessageSquarePlus, PanelLeftClose, PanelLeftOpen, Pencil, PlugZap, Search, Square,
  Table2, Trash2, TrendingUp,
} from 'lucide-vue-next'
import TurnBlock from '@/components/chat/TurnBlock.vue'
import BrandMark from '@/components/ui/BrandMark.vue'
import AdjustModal from '@/components/chat/AdjustModal.vue'
import FavoriteModal from '@/components/chat/FavoriteModal.vue'
import TraceDrawer from '@/components/chat/TraceDrawer.vue'
import ChatReportModal from '@/components/chat/ChatReportModal.vue'
import Popover from '@/components/ui/Popover.vue'
import type { FavoriteDraft } from '@/components/chat/ResultWorkbench.vue'
import { chatApi, type ChatSession, type ChatTurn, type Overrides, type SessionEvent, type TurnAnnotations } from '@/api/chat'
import { http, openStream } from '@/api/http'
import { useAuth } from '@/stores/auth'
import { confirm, toast } from '@/components/ui/toast'

const route = useRoute()
const router = useRouter()
const auth = useAuth()

// ---------------- 会话列表 ----------------
const sessions = ref<ChatSession[]>([])
const sessionQ = ref('')
const listOpen = ref(window.innerWidth > 1180)
const renaming = ref('')
const renameText = ref('')

async function loadSessions() {
  try {
    const p = await chatApi.sessions({ q: sessionQ.value.trim() || undefined, size: 80 })
    sessions.value = p.records || []
  } catch { /* 已提示 */ }
}
let qTimer = 0
watch(sessionQ, () => {
  clearTimeout(qTimer)
  qTimer = window.setTimeout(loadSessions, 250)
})

const grouped = computed(() => {
  const now = new Date()
  const day0 = new Date(now.getFullYear(), now.getMonth(), now.getDate()).getTime()
  const groups: { label: string; items: ChatSession[] }[] = [
    { label: '今天', items: [] }, { label: '昨天', items: [] }, { label: '近 7 天', items: [] }, { label: '更早', items: [] },
  ]
  for (const s of sessions.value) {
    const t = new Date(String(s.lastEventAt || s.updatedAt || s.createdAt || '').replace(' ', 'T')).getTime() || 0
    const i = t >= day0 ? 0 : t >= day0 - 86400000 ? 1 : t >= day0 - 6 * 86400000 ? 2 : 3
    groups[i].items.push(s)
  }
  return groups.filter((g) => g.items.length)
})

function startRename(s: ChatSession) {
  renaming.value = s.id
  renameText.value = s.title
}
async function commitRename(s: ChatSession) {
  const title = renameText.value.trim()
  renaming.value = ''
  if (!title || title === s.title) return
  await chatApi.rename(s.id, title)
  s.title = title
  if (session.value?.id === s.id) session.value.title = title
}
async function removeSession(s: ChatSession) {
  const ok = await confirm({ title: '删除会话', message: `「${s.title}」的问答记录和执行轨迹会一起删除，已经加入收藏夹的内容不受影响。`, danger: true, okText: '删除' })
  if (!ok) return
  await chatApi.remove(s.id)
  sessions.value = sessions.value.filter((x) => x.id !== s.id)
  if (currentId.value === s.id) router.replace('/chat')
  toast.success('已删除')
}

// ---------------- 当前会话 ----------------
const currentId = computed(() => String(route.params.id || ''))
const session = ref<ChatSession | null>(null)
const turns = ref<ChatTurn[]>([])
const events = reactive<Record<number, SessionEvent[]>>({})
const streams = reactive<Record<number, { answer: string; insight: string }>>({})
/** 各回合上的打标（自己的 + 别人的），打开会话时一次取回 */
const annotations = reactive<Record<number, TurnAnnotations>>({})
async function loadAnnotations(id: string) {
  try {
    const r = await chatApi.sessionAnnotations(id)
    if (currentId.value !== id) return
    Object.keys(annotations).forEach((k) => delete annotations[Number(k)])
    Object.entries(r?.items || {}).forEach(([k, v]) => { annotations[Number(k)] = v })
  } catch {
    /* 打标读不到不影响问数 */
  }
}
function onAnnotated(turnId: number, a: TurnAnnotations) {
  annotations[turnId] = a
}
const loading = ref(false)
const sending = ref(false)
const summarizing = ref(false)
const input = ref('')
const ta = ref<HTMLTextAreaElement | null>(null)
const scroller = ref<HTMLElement | null>(null)
const suggestions = ref<string[]>([])
const setup = ref<{ servers: number; tables: number } | null>(null)

const runningTurn = computed(() => turns.value.find((t) => t.status === 'running'))
const busy = computed(() => !!runningTurn.value || sending.value || summarizing.value)
const canSummarize = computed(() => turns.value.some((t) => t.status === 'success' && t.intent !== 'summary' && t.intent !== 'chat'))

let es: EventSource | null = null
let esId = ''
let readyCount = 0
let skipLoad = ''

function closeStream() {
  es?.close()
  es = null
  esId = ''
}

function upsertTurn(t: ChatTurn) {
  if (!t || t.sessionId !== currentId.value) return
  const i = turns.value.findIndex((x) => x.id === t.id)
  if (i >= 0) turns.value[i] = { ...turns.value[i], ...t }
  else turns.value.push(t)
  turns.value.sort((a, b) => (a.seq ?? 1e9) - (b.seq ?? 1e9) || a.id - b.id)
  if (t.status !== 'running') {
    delete streams[t.id]
    const s = sessions.value.find((x) => x.id === t.sessionId)
    if (s) s.running = false
  }
}
function upsertEvent(e: SessionEvent) {
  if (!e?.turnId) return
  const list = events[e.turnId] || (events[e.turnId] = [])
  const i = list.findIndex((x) => x.id === e.id)
  if (i >= 0) list[i] = e
  else list.push(e)
}

/** 订阅会话事件流；等到服务端的 ready 再返回，避免漏掉刚开始的步骤 */
function connect(id: string): Promise<void> {
  if (es && esId === id && es.readyState !== 2) return Promise.resolve()
  closeStream()
  esId = id
  readyCount = 0
  return new Promise((resolve) => {
    const timer = window.setTimeout(resolve, 2000)
    es = openStream(`/sessions/${id}/stream`, {}, {
      ready: () => {
        clearTimeout(timer)
        resolve()
        // 断线重连后补一次数据
        if (readyCount++ > 0 && currentId.value === id) refreshTurns()
      },
      turn: (t: ChatTurn) => {
        const stick = nearBottom()
        upsertTurn(t)
        if (stick) scrollBottom(true)
      },
      event: (e: SessionEvent) => upsertEvent(e),
      delta: (d: { turnId: number; block: 'answer' | 'insight'; text: string }) => {
        const s = streams[d.turnId] || (streams[d.turnId] = { answer: '', insight: '' })
        s[d.block === 'insight' ? 'insight' : 'answer'] += d.text
        if (nearBottom()) scrollBottom(false)
      },
      session: (s: ChatSession) => {
        if (session.value?.id === s.id) session.value = { ...session.value, ...s }
        const x = sessions.value.find((v) => v.id === s.id)
        if (x) Object.assign(x, { title: s.title, status: s.status, turnCount: s.turnCount, lastEventAt: s.lastEventAt })
      },
    })
  })
}

async function refreshTurns() {
  const id = currentId.value
  if (!id) return
  const list = await chatApi.turns(id)
  if (currentId.value !== id) return
  turns.value = list
  const run = list.find((t) => t.status === 'running')
  if (run) (await chatApi.events(id, run.id)).forEach(upsertEvent)
}

async function openSession(id: string) {
  closeStream()
  turns.value = []
  Object.keys(events).forEach((k) => delete events[Number(k)])
  Object.keys(streams).forEach((k) => delete streams[Number(k)])
  Object.keys(annotations).forEach((k) => delete annotations[Number(k)])
  session.value = null
  if (!id) return loadHero()
  loading.value = true
  try {
    session.value = await chatApi.get(id)
    await refreshTurns()
    loadAnnotations(id)
    await connect(id)
    await nextTick()
    scrollBottom(false)
  } catch {
    toast.error('会话不存在或没有访问权限')
    router.replace('/chat')
  } finally {
    loading.value = false
  }
}

async function loadHero() {
  chatApi.suggestions().then((s) => { suggestions.value = (s || []).slice(0, 6) }).catch(() => {})
  if (auth.can('datasource:view')) {
    try {
      const list = await http.get<any[]>('/mcp/servers', undefined, { silent: true })
      const on = (list || []).filter((x) => x.enabled !== false)
      setup.value = { servers: on.length, tables: on.reduce((n, x) => n + (x.tableCount || 0), 0) }
    } catch { setup.value = null }
  }
}

watch(currentId, (id) => {
  if (id && id === skipLoad) { skipLoad = ''; return }
  openSession(id)
}, { immediate: true })

// ---------------- 提问 ----------------
async function send(text: string, overrides?: Overrides | null) {
  const q = text.trim()
  if (!q || busy.value) return
  sending.value = true
  try {
    let id = currentId.value
    if (!id) {
      const s = await chatApi.create()
      id = s.id
      skipLoad = id
      session.value = { ...s, title: q.slice(0, 60) }
      turns.value = []
      sessions.value.unshift({ ...s, title: q.slice(0, 60), running: true })
      await router.replace('/chat/' + id)
    }
    await connect(id)
    const r = await chatApi.send(id, q, overrides)
    if (!turns.value.some((t) => t.id === r.turnId)) {
      turns.value.push({ id: r.turnId, sessionId: id, runId: r.runId, question: q, status: 'running', overrides: overrides || null, createdAt: new Date().toISOString() })
    }
    if (text === input.value) {
      input.value = ''
      nextTick(autosize)
    }
    await nextTick()
    scrollBottom(true)
  } finally {
    sending.value = false
  }
}
async function stop() {
  if (currentId.value) await chatApi.stop(currentId.value)
}
// 「总结对话」菜单：总结报告（模型写文字总结）/ 生成报表（把图表和表格拼成报表，不调用模型）
const sumOpen = ref(false)
const sumBtn = ref<HTMLElement | null>(null)
const reportOpen = ref(false)
/** 能放进报表的回合：问数成功、有图表或明细表 */
const canReport = computed(() => turns.value.some((t) => {
  const r: any = t.result
  return t.status === 'success' && t.intent !== 'summary' && t.intent !== 'chat' && !!r
    && ((Array.isArray(r.charts) && r.charts.length > 0) || (!!r.table && Array.isArray(r.table.columns) && r.table.columns.length > 0))
}))
function pickSummary() {
  sumOpen.value = false
  summarize()
}
function pickReport() {
  sumOpen.value = false
  if (!canReport.value || busy.value) return
  reportOpen.value = true
}
async function summarize() {
  if (!currentId.value || busy.value) return
  summarizing.value = true
  await nextTick()
  scrollBottom(true)
  try {
    const t = await chatApi.summary(currentId.value)
    upsertTurn(t)
    await nextTick()
    scrollBottom(true)
  } finally {
    summarizing.value = false
  }
}
function newChat() {
  if (currentId.value) router.push('/chat')
  nextTick(() => ta.value?.focus())
}
function go(id: string) {
  if (renaming.value) return
  if (id !== currentId.value) router.push('/chat/' + id)
  if (window.innerWidth <= 900) listOpen.value = false
}

// ---------------- 输入框 ----------------
function autosize() {
  const el = ta.value
  if (!el) return
  el.style.height = 'auto'
  el.style.height = Math.min(el.scrollHeight, 180) + 'px'
}
function onKey(e: KeyboardEvent) {
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault()
    send(input.value)
  }
}
function nearBottom() {
  const el = scroller.value
  return !el || el.scrollHeight - el.scrollTop - el.clientHeight < 160
}
function scrollBottom(smooth: boolean) {
  nextTick(() => {
    const el = scroller.value
    if (el) el.scrollTo({ top: el.scrollHeight, behavior: smooth ? 'smooth' : 'auto' })
  })
}

// ---------------- 弹层 ----------------
const adjust = reactive<{ open: boolean; turn: ChatTurn | null }>({ open: false, turn: null })
const fav = reactive<{ open: boolean; draft: FavoriteDraft | null; turnId: number | null }>({ open: false, draft: null, turnId: null })
const trace = reactive<{ open: boolean; turn: ChatTurn | null }>({ open: false, turn: null })

function onAdjust(o: Overrides) {
  const t = adjust.turn
  adjust.open = false
  if (t) send(t.question, o)
}
function onFavorite(f: FavoriteDraft, t: ChatTurn) {
  fav.draft = f
  fav.turnId = t.id
  fav.open = true
}

// SSE 断开期间的兜底：有回合在执行就定时拉一次
let poll = 0
onMounted(() => {
  loadSessions()
  const q = typeof route.query.q === 'string' ? route.query.q.trim() : ''
  if (q && !currentId.value) {
    // 先把地址里的问题去掉，免得刷新或后退时重复提问
    router.replace({ path: '/chat' }).then(() => send(q))
  }
  poll = window.setInterval(() => {
    if (runningTurn.value && (!es || es.readyState !== 1)) refreshTurns().catch(() => {})
  }, 6000)
})
onBeforeUnmount(() => {
  closeStream()
  clearInterval(poll)
  clearTimeout(qTimer)
})

const KINDS = [
  { icon: TrendingUp, name: '指标', eg: '最近7天的工单量是多少？', out: '趋势 / 分布图表、指标口径、分析建议' },
  { icon: Table2, name: '明细', eg: '列出最近3天加急且未完成的工单', out: '前 200 行表格、完整 CSV、SQL 翻译' },
  { icon: BarChart3, name: '分析', eg: '分析最近两周退款单量的变化原因', out: '多角度取数、归因与建议' },
]
</script>

<template>
  <div class="chat" :class="{ 'list-open': listOpen }">
    <!-- 会话列表 -->
    <aside class="sess" :aria-hidden="!listOpen">
      <div class="sess-top">
        <button class="btn btn-primary btn-block" @click="newChat"><MessageSquarePlus /> 新建问数</button>
        <div class="input-group"><Search /><input v-model="sessionQ" class="input input-sm" placeholder="搜索会话" aria-label="搜索会话" /></div>
      </div>
      <nav class="sess-list" aria-label="会话列表">
        <template v-for="g in grouped" :key="g.label">
          <div class="sess-group">{{ g.label }}</div>
          <div
            v-for="s in g.items" :key="s.id" class="sess-item" :class="{ active: s.id === currentId }" role="link" tabindex="0"
            @click="go(s.id)" @keydown.enter="go(s.id)"
          >
            <Loader2 v-if="s.running || (s.id === currentId && runningTurn)" class="spin sess-run" aria-label="执行中" />
            <input
              v-if="renaming === s.id" v-model="renameText" class="input input-sm" maxlength="120" aria-label="会话标题"
              @click.stop @keydown.enter.stop="commitRename(s)" @keydown.esc.stop="renaming = ''" @blur="commitRename(s)"
            />
            <span v-else class="ellipsis sess-title" :title="s.title">{{ s.title }}</span>
            <span v-if="s.source === 'mcp' && renaming !== s.id" class="tag sess-src" title="这次提问来自对外 MCP 服务（别的 AI 调用）">MCP</span>
            <span v-if="renaming !== s.id" class="sess-actions">
              <button class="icon-btn sm" title="重命名" @click.stop="startRename(s)"><Pencil /></button>
              <button class="icon-btn sm danger" title="删除" @click.stop="removeSession(s)"><Trash2 /></button>
            </span>
          </div>
        </template>
        <div v-if="!sessions.length" class="sess-empty">{{ sessionQ ? '没有匹配的会话' : '还没有会话，直接在右侧提问即可' }}</div>
      </nav>
    </aside>

    <section class="conv">
      <header class="conv-head">
        <button class="icon-btn" :title="listOpen ? '收起会话列表' : '展开会话列表'" :aria-expanded="listOpen" @click="listOpen = !listOpen">
          <PanelLeftClose v-if="listOpen" /><PanelLeftOpen v-else />
        </button>
        <h2 class="ellipsis">{{ session?.title || '新的问数' }}</h2>
        <span v-if="turns.length" class="tag">{{ turns.length }} 轮</span>
        <span class="spacer" />
        <button
          v-if="session" ref="sumBtn" class="btn btn-sm" :disabled="busy || !canSummarize" :aria-expanded="sumOpen" aria-haspopup="menu"
          title="把这次会话总结成一份文字报告，或者拼成一张报表" @click="sumOpen = !sumOpen"
        >
          <FileText /> 总结对话 <ChevronDown class="caret" />
        </button>
        <Popover :open="sumOpen" :anchor="sumBtn" :min-width="280" align="end" @close="sumOpen = false">
          <div class="sum-menu" role="menu">
            <button type="button" class="sum-item" role="menuitem" @click="pickSummary">
              <FileText />
              <span><span class="sum-t">总结报告</span><span class="sum-s">把这次会话的问答写成一份文字总结（调用模型）</span></span>
            </button>
            <button
              v-if="auth.can('favorite:use')" type="button" class="sum-item" role="menuitem" :disabled="!canReport"
              :title="canReport ? '' : '这次会话还没有带图表或明细表的问数结果'" @click="pickReport"
            >
              <LayoutDashboard />
              <span><span class="sum-t">生成报表</span><span class="sum-s">把会话里的图表、明细表和关键数字拼成一张报表（不调用模型）</span></span>
            </button>
          </div>
        </Popover>
        <button v-if="session" class="btn btn-sm" @click="newChat"><MessageSquarePlus /> 新建</button>
      </header>

      <div ref="scroller" class="conv-body">
        <div class="conv-inner">
          <div v-if="loading" class="skeleton" style="height: 160px; margin-top: 24px" />

          <!-- 空状态 -->
          <div v-else-if="!turns.length" class="hero">
            <BrandMark :size="64" class="hero-logo" />
            <h1>想看什么数据？</h1>
            <p class="hero-sub">用一句话提问。GET 会识别你要的是指标、明细还是分析，读取指标口径，经过数据过滤后生成 SQL 去查。</p>

            <div v-if="setup && !setup.servers" class="notice notice-warn hero-notice">
              <PlugZap />
              <div>当前空间还没有可用的数据源。<RouterLink to="/mcp">去「数据源 · MCP」添加</RouterLink>（支持 Doris、StarRocks、ClickHouse、MySQL、Hive，用 JDBC URL 连的 PostgreSQL、Oracle、SQL Server 等，或任意 MCP Server）。</div>
            </div>
            <div v-else-if="setup && !setup.tables" class="notice notice-info hero-notice">
              <PlugZap />
              <div>数据源已连接，但还没有同步表结构。<RouterLink to="/mcp">同步后</RouterLink>检索会更准；不同步也可以直接提问。</div>
            </div>

            <div class="kinds">
              <button v-for="k in KINDS" :key="k.name" class="kind" @click="send(k.eg)">
                <span class="kind-head"><component :is="k.icon" /> {{ k.name }}</span>
                <span class="kind-eg">{{ k.eg }}</span>
                <span class="kind-out">{{ k.out }}</span>
              </button>
            </div>
            <div v-if="suggestions.length" class="sugs">
              <span class="small muted">根据当前空间的指标和数据表：</span>
              <button v-for="s in suggestions" :key="s" class="sug" @click="send(s)">{{ s }}</button>
            </div>
          </div>

          <TurnBlock
            v-for="t in turns" :key="t.id" :turn="t" :events="events[t.id] || []" :stream="streams[t.id]" :busy="busy"
            @ask="(q) => send(q)" @adjust="(x) => { adjust.turn = x; adjust.open = true }" @favorite="onFavorite"
            @trace="(x) => { trace.turn = x; trace.open = true }" @stop="stop" @updated="upsertTurn"
            :annotation="annotations[t.id]" @annotated="onAnnotated"
          />

          <div v-if="summarizing" class="card summarizing">
            <Loader2 class="spin" /> 正在基于这次会话的 {{ turns.filter((t) => t.status === 'success').length }} 轮问答生成总结，大约需要半分钟…
          </div>
        </div>
      </div>

      <footer class="composer-wrap">
        <div class="composer" :class="{ disabled: busy }">
          <textarea
            ref="ta" v-model="input" rows="1" aria-label="输入问题"
            :placeholder="turns.length ? '继续追问，例如：按卖家拆开看 / 换成最近30天 / 导出明细' : '问指标、要明细、做分析，例如：最近7天的工单量是多少？'"
            @keydown="onKey" @input="autosize"
          />
          <button v-if="runningTurn" class="send stop" title="停止" @click="stop"><Square /></button>
          <button v-else class="send" title="发送" :disabled="!input.trim() || busy" @click="send(input)"><ArrowUp /></button>
        </div>
        <div class="composer-hint">Enter 发送 · Shift + Enter 换行 · 结果由大模型生成，重要数字请对照「指标口径」和「SQL 翻译」核对</div>
      </footer>
    </section>

    <AdjustModal :open="adjust.open" :turn="adjust.turn" @close="adjust.open = false" @submit="onAdjust" />
    <FavoriteModal :open="fav.open" :draft="fav.draft" :turn-id="fav.turnId" @close="fav.open = false" />
    <TraceDrawer :open="trace.open" :turn="trace.turn" :live="trace.turn ? events[trace.turn.id] : []" @close="trace.open = false" />
    <ChatReportModal v-if="session" :open="reportOpen" :session-id="session.id" :session-title="session.title || ''" :turns="turns" @close="reportOpen = false" />
  </div>
</template>

<style scoped>
.chat { display: flex; height: 100%; min-height: 0; position: relative; }
.sess { width: 248px; flex-shrink: 0; border-right: 1px solid var(--border); background: var(--bg-sidebar); display: flex; flex-direction: column; min-height: 0; margin-left: -248px; transition: margin-left .2s ease; visibility: hidden; }
.list-open .sess { margin-left: 0; visibility: visible; }
.sess-top { padding: 12px 10px 8px; display: flex; flex-direction: column; gap: 8px; }
.sess-list { flex: 1; overflow-y: auto; padding: 0 6px 12px; }
.sess-group { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); padding: 10px 8px 4px; }
.sess-item { display: flex; align-items: center; gap: 6px; height: calc(32px * var(--scale)); padding: 0 6px 0 9px; border-radius: var(--radius); cursor: pointer; color: var(--text-2); position: relative; }
.sess-item:hover { background: var(--bg-hover); color: var(--text); }
.sess-item:focus-visible { outline: none; box-shadow: var(--ring); }
.sess-item.active { background: var(--bg-active); color: var(--primary-text); font-weight: 600; }
.sess-title { flex: 1; }
.sess-run { width: 13px; height: 13px; flex-shrink: 0; color: var(--primary-text); }
.sess-actions { display: none; gap: 0; flex-shrink: 0; }
.sess-item:hover .sess-actions, .sess-item:focus-within .sess-actions { display: inline-flex; }
.sess-item .input { height: 24px; padding: 0 6px; }
.sess-src { height: 16px; padding: 0 5px; font-size: 10px; flex-shrink: 0; }
.sess-empty { padding: 24px 12px; color: var(--text-4); font-size: calc(var(--fs) - 1px); text-align: center; line-height: 1.7; }

.conv { flex: 1; min-width: 0; display: flex; flex-direction: column; min-height: 0; }
.conv-head { display: flex; align-items: center; gap: 8px; padding: 0 16px 0 10px; height: 44px; flex-shrink: 0; border-bottom: 1px solid var(--border); }
.conv-head h2 { font-size: calc(var(--fs) + 1px); font-weight: 600; }
.conv-body { flex: 1; min-height: 0; overflow-y: auto; scroll-padding-bottom: 24px; }
.conv-inner { max-width: 1240px; margin: 0 auto; padding: 20px 24px 8px; }

.hero { max-width: 820px; margin: 0 auto; padding: 6vh 0 24px; text-align: center; }
.hero-logo { margin: 0 auto 10px; }
.hero h1 { font-size: calc(var(--fs) + 13px); font-weight: 650; letter-spacing: -0.02em; }
.hero-sub { margin-top: 8px; color: var(--text-3); line-height: 1.7; }
.hero-notice { margin: 18px auto 0; text-align: left; max-width: 640px; }
.kinds { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 12px; margin-top: 26px; text-align: left; }
.kind { display: flex; flex-direction: column; gap: 6px; padding: 14px 16px; border-radius: var(--radius-lg); border: 1px solid var(--border); background: var(--bg-elev); cursor: pointer; text-align: left; transition: border-color .15s, box-shadow .15s; min-width: 0; }
.kind:hover { border-color: var(--primary); box-shadow: var(--shadow-md); }
.kind:focus-visible { outline: none; box-shadow: var(--ring); }
.kind-head { display: inline-flex; align-items: center; gap: 6px; font-weight: 650; color: var(--primary-text); }
.kind-head svg { width: 15px; height: 15px; }
.kind-eg { color: var(--text); line-height: 1.55; }
.kind-out { color: var(--text-4); font-size: calc(var(--fs) - 1.5px); line-height: 1.5; }
.sugs { margin-top: 20px; display: flex; flex-wrap: wrap; gap: 8px; align-items: center; justify-content: center; }
.sug { border: 1px solid var(--border); background: var(--bg-elev); border-radius: var(--radius-pill); padding: 5px 12px; cursor: pointer; color: var(--text-2); font-size: calc(var(--fs) - 0.5px); }
.sug:hover { background: var(--primary-soft); border-color: var(--primary-soft-2); color: var(--primary-text); }
.sug:focus-visible { outline: none; box-shadow: var(--ring); }

.summarizing { display: flex; align-items: center; gap: 10px; padding: 14px 16px; color: var(--text-2); margin-bottom: 24px; }
.caret { width: 13px; height: 13px; opacity: 0.7; margin-left: -2px; }
.sum-menu { display: flex; flex-direction: column; padding: 4px; }
.sum-item { display: flex; align-items: flex-start; gap: 10px; width: 100%; padding: 9px 10px; border: 0; border-radius: var(--radius); background: transparent; color: var(--text); font: inherit; text-align: left; cursor: pointer; }
.sum-item:hover:not(:disabled) { background: var(--bg-hover); }
.sum-item:disabled { cursor: not-allowed; opacity: 0.5; }
.sum-item > svg { width: 16px; height: 16px; margin-top: 2px; flex-shrink: 0; color: var(--primary-text); }
.sum-t { display: block; font-weight: 600; font-size: calc(var(--fs) - 0.5px); }
.sum-s { display: block; margin-top: 2px; font-size: calc(var(--fs) - 2px); color: var(--text-3); line-height: 1.5; }
.summarizing svg { width: 15px; height: 15px; color: var(--primary-text); flex-shrink: 0; }

.composer-wrap { flex-shrink: 0; padding: 8px 24px 12px; max-width: 1240px; width: 100%; margin: 0 auto; }
.composer { display: flex; align-items: flex-end; gap: 8px; background: var(--bg-elev); border: 1px solid var(--border-strong); border-radius: var(--radius-lg); padding: 8px 8px 8px 14px; box-shadow: var(--shadow); transition: border-color .15s, box-shadow .15s; }
.composer:focus-within { border-color: var(--primary); box-shadow: var(--ring); }
.composer textarea { flex: 1; border: none; outline: none; resize: none; background: transparent; font-size: calc(var(--fs) + 1px); line-height: 1.6; padding: 5px 0; max-height: 180px; min-width: 0; }
.composer textarea::placeholder { color: var(--text-4); }
.send { width: calc(34px * var(--scale)); height: calc(34px * var(--scale)); border-radius: var(--radius); border: none; background: var(--primary); color: var(--on-primary); display: inline-flex; align-items: center; justify-content: center; cursor: pointer; flex-shrink: 0; transition: background .15s, opacity .15s; }
.send svg { width: 17px; height: 17px; }
.send:hover { background: var(--primary-hover); }
.send:disabled { opacity: .35; cursor: not-allowed; }
.send:focus-visible { outline: none; box-shadow: var(--ring); }
.send.stop { background: var(--text); color: var(--bg-elev); }
.send.stop svg { width: 13px; height: 13px; }
.composer-hint { margin-top: 6px; text-align: center; font-size: calc(var(--fs) - 2px); color: var(--text-4); }

@media (max-width: 900px) {
  .sess { position: absolute; z-index: 20; height: 100%; box-shadow: var(--shadow-lg); }
  .kinds { grid-template-columns: 1fr; }
  .conv-inner { padding: 16px 14px 8px; }
  .composer-wrap { padding: 8px 14px 10px; }
  .composer-hint { display: none; }
}
</style>
