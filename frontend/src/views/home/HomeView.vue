<script setup lang="ts">
/**
 * 首页：一张用当前配色三个原色平涂的「海报」（问候 + 提问框），下面是数字、最近会话、我的报表和各模块入口。
 * 在这里提问会带着问题跳到智能问数并直接发出去。
 */
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  ArrowRight, ArrowUpRight, ClipboardCheck, Database, Gauge, LayoutDashboard, LineChart, MessagesSquare, PlugZap, Radio, ShieldCheck, Sparkles, Star, Table2,
} from 'lucide-vue-next'
import { chatApi, type ChatSession } from '@/api/chat'
import { favoriteApi } from '@/api/favorite'
import { reportApi, type Report } from '@/api/report'
import { http } from '@/api/http'
import { useAuth } from '@/stores/auth'
import { ago, thousands } from '@/utils/format'

const auth = useAuth()
const router = useRouter()

const q = ref('')
const suggestions = ref<string[]>([])
const sessions = ref<ChatSession[]>([])
const sessionTotal = ref<number | null>(null)
const reports = ref<Report[]>([])
const reportTotal = ref<number | null>(null)
const favTotal = ref<number | null>(null)
const setup = ref<{ servers: number; tables: number } | null>(null)

const canChat = computed(() => auth.can('chat:use'))
const canFav = computed(() => auth.can('favorite:use'))

const greeting = computed(() => {
  const h = new Date().getHours()
  if (h < 5) return '夜深了'
  if (h < 11) return '早上好'
  if (h < 13) return '中午好'
  if (h < 18) return '下午好'
  return '晚上好'
})
/** 海报角上的日期，写成 12/01 这种样子 */
const today = computed(() => {
  const d = new Date()
  const p = (n: number) => String(n).padStart(2, '0')
  return `${p(d.getMonth() + 1)}/${p(d.getDate())}`
})

function ask(text?: string) {
  const v = (text ?? q.value).trim()
  if (!v || !canChat.value) return
  router.push({ path: '/chat', query: { q: v } })
}

const stats = computed(() => [
  { key: 'chat', label: '我的会话', value: sessionTotal.value, to: '/chat', icon: MessagesSquare, show: canChat.value },
  { key: 'fav', label: '收藏', value: favTotal.value, to: '/favorites', icon: Star, show: canFav.value },
  { key: 'report', label: '报表', value: reportTotal.value, to: '/reports', icon: LayoutDashboard, show: canFav.value },
  { key: 'table', label: '已接入数据表', value: setup.value ? setup.value.tables : null, to: '/mcp', icon: Table2, show: auth.can('datasource:view') },
].filter((x) => x.show))

const ENTRIES = [
  { to: '/metrics', label: '指标管理', desc: '登记指标口径，或让 AI 读 SQL 自动登记', icon: Gauge, perm: 'metric:view' },
  { to: '/mcp', label: '数据源 · MCP', desc: '接入数据库和外部 MCP、命令行工具', icon: PlugZap, perm: 'datasource:view' },
  { to: '/memory', label: '记忆库', desc: '业务知识和用户偏好，问数时自动检索', icon: Database, perm: 'memory:view' },
  { to: '/skills', label: 'Skills', desc: '把固定的分析套路沉淀成技能', icon: Sparkles, perm: 'skill:view' },
  { to: '/harness', label: '数据过滤 Harness', desc: '行级权限、时间范围、敏感字段', icon: ShieldCheck, perm: 'harness:view' },
  { to: '/evals', label: '问数评测', desc: '用评测集衡量问数质量', icon: ClipboardCheck, perm: 'eval:view' },
  { to: '/channels', label: '消息通道', desc: '飞书等通道里直接问数、收推送', icon: Radio, perm: 'channel:view' },
  { to: '/usage', label: '用量', desc: '模型调用与花费', icon: LineChart, perm: 'usage:view' },
]
const entries = computed(() => ENTRIES.filter((e) => auth.can(e.perm)))

onMounted(() => {
  if (canChat.value) {
    chatApi.suggestions().then((s) => { suggestions.value = (s || []).slice(0, 4) }).catch(() => {})
    chatApi.sessions({ size: 6 }).then((p) => { sessions.value = p.records || []; sessionTotal.value = p.total ?? sessions.value.length }).catch(() => {})
  }
  if (canFav.value) {
    reportApi.list('mine').then((l) => { reportTotal.value = l.length; reports.value = l.slice(0, 5) }).catch(() => {})
    favoriteApi.list().then((l) => { favTotal.value = l.length }).catch(() => {})
  }
  if (auth.can('datasource:view')) {
    http.get<any[]>('/mcp/servers', undefined, { silent: true }).then((list) => {
      const on = (list || []).filter((x) => x.enabled !== false)
      setup.value = { servers: on.length, tables: on.reduce((n, x) => n + (x.tableCount || 0), 0) }
    }).catch(() => {})
  }
})
</script>

<template>
  <div class="page home">
    <section class="poster">
      <div class="poster-copy">
        <div class="kicker"><span>GET</span><span>智能问数</span><span class="mono">{{ today }}</span></div>
        <h1>{{ greeting }}，{{ auth.user?.displayName || '你好' }}<br />今天想看什么数据？</h1>
        <form class="ask" @submit.prevent="ask()">
          <input v-model="q" :disabled="!canChat" aria-label="提问" :placeholder="canChat ? '问指标、要明细、做分析，例如：最近 7 天的工单量是多少' : '当前角色没有提问权限'" />
          <button type="submit" :disabled="!q.trim() || !canChat">提问 <ArrowRight /></button>
        </form>
        <div v-if="suggestions.length" class="sugs">
          <button v-for="s in suggestions" :key="s" class="sug" @click="ask(s)">{{ s }}</button>
        </div>
      </div>
      <!-- 平涂色块拼的装饰：圆和柱子是主色的深浅两档，折线用搭配色 -->
      <svg class="poster-art" viewBox="0 0 360 300" preserveAspectRatio="xMaxYMax slice" aria-hidden="true">
        <circle cx="236" cy="128" r="112" fill="var(--poster-c)" />
        <g fill="var(--poster-b)">
          <rect x="34" y="196" width="44" height="104" /><rect x="100" y="118" width="44" height="182" /><rect x="166" y="160" width="44" height="140" />
          <rect x="232" y="72" width="44" height="228" /><rect x="298" y="134" width="44" height="166" />
        </g>
        <polyline points="56,170 122,92 188,134 254,46 320,108" fill="none" stroke="var(--poster-ink)" stroke-width="3" />
        <g fill="var(--poster-ink)">
          <rect x="51" y="165" width="10" height="10" /><rect x="117" y="87" width="10" height="10" /><rect x="183" y="129" width="10" height="10" />
          <rect x="249" y="41" width="10" height="10" /><rect x="315" y="103" width="10" height="10" />
        </g>
      </svg>
    </section>

    <div v-if="setup && !setup.servers" class="notice notice-warn">
      <PlugZap />
      <div>当前空间还没有可用的数据源。<RouterLink to="/mcp">去「数据源 · MCP」添加</RouterLink>后就可以提问了。</div>
    </div>

    <section v-if="stats.length" class="stats">
      <RouterLink v-for="(s, i) in stats" :key="s.key" :to="s.to" class="stat-tile" :class="'t' + i">
        <span class="stat-top"><component :is="s.icon" /> {{ s.label }}</span>
        <span class="stat-num">{{ s.value === null ? '—' : thousands(s.value) }}</span>
        <ArrowUpRight class="stat-go" />
      </RouterLink>
    </section>

    <section class="cols">
      <div v-if="canChat" class="card">
        <div class="card-head"><span>最近会话</span><RouterLink to="/chat" class="small">全部</RouterLink></div>
        <div v-if="sessions.length" class="list">
          <RouterLink v-for="s in sessions" :key="s.id" :to="'/chat/' + s.id" class="row-link">
            <span class="ellipsis row-title">{{ s.title || '未命名会话' }}</span>
            <span class="tiny faint nowrap">{{ s.turnCount || 0 }} 轮 · {{ ago(s.lastEventAt || s.updatedAt || s.createdAt) }}</span>
          </RouterLink>
        </div>
        <div v-else class="empty-box list-empty">还没有会话。在上面问一句，就会出现在这里。</div>
      </div>
      <div v-if="canFav" class="card">
        <div class="card-head"><span>我的报表</span><RouterLink to="/reports" class="small">全部</RouterLink></div>
        <div v-if="reports.length" class="list">
          <RouterLink v-for="r in reports" :key="r.id" :to="'/reports/' + r.id" class="row-link">
            <span class="ellipsis row-title">{{ r.title }}</span>
            <span class="tiny faint nowrap">{{ r.status === 'published' ? '已发布' : '草稿' }} · {{ ago(r.updatedAt || r.createdAt) }}</span>
          </RouterLink>
        </div>
        <div v-else class="empty-box list-empty">还没有报表。把问数结果加入收藏夹，再从收藏拼成报表。</div>
      </div>
    </section>

    <section v-if="entries.length" class="entries">
      <RouterLink v-for="(e, i) in entries" :key="e.to" :to="e.to" class="entry">
        <span class="entry-ico" :class="i % 2 ? 'b' : 'a'"><component :is="e.icon" /></span>
        <span class="entry-text">
          <span class="entry-name">{{ e.label }}</span>
          <span class="entry-desc clamp-2">{{ e.desc }}</span>
        </span>
      </RouterLink>
    </section>
  </div>
</template>

<style scoped>
.home { max-width: 1240px; margin: 0 auto; display: flex; flex-direction: column; gap: 16px; }
.home a { text-decoration: none; }

/* ---------- 海报：主色铺底，色块是主色的深浅两档，文字和折线用搭配色 ---------- */
.poster { position: relative; overflow: hidden; border-radius: var(--radius-lg); background: var(--poster-a); color: var(--on-poster-a); min-height: 300px; display: flex; }
.poster-copy { position: relative; z-index: 1; width: min(62%, 720px); padding: 30px 34px 30px; display: flex; flex-direction: column; }
.kicker { display: flex; gap: 14px; font-size: calc(var(--fs) - 1.5px); font-weight: 700; letter-spacing: .14em; text-transform: uppercase; }
.kicker span + span::before { content: "/"; margin-right: 14px; opacity: .55; }
.kicker .mono { letter-spacing: .06em; }
.poster h1 { margin-top: 22px; font-size: clamp(26px, 3.3vw, 42px); line-height: 1.18; font-weight: 800; letter-spacing: -0.02em; }
.ask { margin-top: 24px; display: flex; height: calc(48px * var(--scale)); border-radius: var(--radius); overflow: hidden; background: var(--poster-field); }
.ask input { flex: 1; min-width: 0; border: none; outline: none; background: transparent; color: var(--on-poster-field); padding: 0 16px; font-size: calc(var(--fs) + 1.5px); }
.ask input::placeholder { color: color-mix(in srgb, var(--on-poster-field) 58%, transparent); }
.ask:focus-within { box-shadow: 0 0 0 3px color-mix(in srgb, var(--on-poster-a) 45%, transparent); }
.ask button { border: none; cursor: pointer; padding: 0 20px; display: inline-flex; align-items: center; gap: 6px; background: var(--poster-btn); color: var(--on-poster-btn); font-weight: 700; font-size: calc(var(--fs) + 1px); }
.ask button svg { width: 16px; height: 16px; }
.ask button:disabled { cursor: not-allowed; opacity: .6; }
.ask button:not(:disabled):hover { filter: brightness(.95); }
.sugs { margin-top: 14px; display: flex; flex-wrap: wrap; gap: 8px; }
.sug { border: 1px solid color-mix(in srgb, var(--on-poster-a) 38%, transparent); background: transparent; color: var(--on-poster-a); border-radius: var(--radius-pill); padding: 5px 12px; font-size: calc(var(--fs) - 0.5px); cursor: pointer; text-align: left; transition: background .15s, color .15s, border-color .15s; }
.sug:hover, .sug:focus-visible { outline: none; background: var(--poster-field); color: var(--on-poster-field); border-color: var(--poster-field); }
.poster-art { position: absolute; right: 0; bottom: 0; height: 100%; width: 44%; }

/* ---------- 数字：第一块品牌色平涂，第二块是它的浅一档 ---------- */
.stats { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 12px; }
.stat-tile { position: relative; display: flex; flex-direction: column; gap: 6px; padding: 14px 16px 12px; border-radius: var(--radius-lg); border: 1px solid var(--border); background: var(--bg-elev); color: var(--text); transition: transform .15s, box-shadow .15s; }
.stat-tile:hover { transform: translateY(-1px); box-shadow: var(--shadow-md); }
.stat-tile:focus-visible { outline: none; box-shadow: var(--ring); }
.stat-top { display: flex; align-items: center; gap: 6px; font-size: calc(var(--fs) - 0.5px); font-weight: 600; opacity: .85; }
.stat-top svg { width: 14px; height: 14px; }
.stat-num { font-size: calc(var(--fs) + 17px); line-height: 1.1; font-weight: 800; letter-spacing: -0.02em; font-variant-numeric: tabular-nums; }
.stat-go { position: absolute; right: 12px; top: 12px; width: 15px; height: 15px; opacity: .55; }
.stat-tile.t0 { background: var(--primary); border-color: var(--primary); color: var(--on-primary); }
.stat-tile.t1 { background: var(--primary-soft-2); border-color: transparent; color: var(--primary-text); }

.cols { display: grid; grid-template-columns: repeat(auto-fit, minmax(320px, 1fr)); gap: 12px; }
.card-head a { font-weight: 500; color: var(--primary-text); }
.list { padding: 6px; }
.row-link { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 9px 10px; border-radius: var(--radius); color: var(--text); }
.row-link:hover { background: var(--bg-hover); }
.row-link:focus-visible { outline: none; box-shadow: var(--ring); }
.row-title { font-weight: 500; }
.list-empty { margin: 14px; }

.entries { display: grid; grid-template-columns: repeat(auto-fill, minmax(250px, 1fr)); gap: 12px; }
.entry { display: flex; align-items: flex-start; gap: 12px; padding: 14px; border-radius: var(--radius-lg); border: 1px solid var(--border); background: var(--bg-elev); color: var(--text); transition: border-color .15s, box-shadow .15s; }
.entry:hover { border-color: var(--border-strong); box-shadow: var(--shadow-md); }
.entry:focus-visible { outline: none; box-shadow: var(--ring); }
.entry-ico { width: 34px; height: 34px; border-radius: var(--radius); display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.entry-ico svg { width: 17px; height: 17px; }
.entry-ico.a { background: var(--primary); color: var(--on-primary); }
.entry-ico.b { background: var(--primary-soft-2); color: var(--primary-text); }
.entry-text { display: flex; flex-direction: column; gap: 2px; min-width: 0; }
.entry-name { font-weight: 650; }
.entry-desc { font-size: calc(var(--fs) - 1px); color: var(--text-3); line-height: 1.5; }

@media (max-width: 1000px) {
  .stats { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .poster-copy { width: 100%; }
  .poster-art { opacity: .28; width: 60%; }
}
@media (max-width: 760px) {
  .poster-copy { padding: 22px 18px; }
  .poster-art { display: none; }
  .poster { min-height: 0; }
}
</style>
