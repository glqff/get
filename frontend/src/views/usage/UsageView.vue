<script setup lang="ts">
/**
 * 用量：所有模型调用都记在 agent_run 里（问数主 Agent、记忆 Agent、评测、RSI、指标登记、总结）。
 * 时间范围和 用户 / Agent / 模型 / 来源 四个过滤器在页面顶部一行，统一作用于下方所有统计和执行记录；
 * 两张趋势图各用一条轴，不做双 Y 轴。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { RefreshCw, X } from 'lucide-vue-next'
import {
  AGENT_KIND_LABEL, PURPOSE_LABEL, TRIGGER_LABEL, usageApi, type RunRow, type UsageFacet, type UsageFilters, type UsageRow, type UsageSummary,
} from '@/api/usage'
import ChartView from '@/components/chart/ChartView.vue'
import Select from '@/components/ui/Select.vue'
import Pagination from '@/components/ui/Pagination.vue'
import Empty from '@/components/ui/Empty.vue'
import { INTENT_LABEL, INTENT_TAG, duration, fmtTime, kfmt, thousands } from '@/utils/format'

const RANGES = [7, 30, 90]
const days = ref(30)
const summary = ref<UsageSummary | null>(null)
const loading = ref(true)
const failed = ref(false)
const agents = ref<{ id: string; name: string; kind: string }[]>([])

// ---------------- 过滤器：用户 / Agent / 模型 / 来源 ----------------
const filters = reactive<{ userId: string | null; agentId: string | null; modelRef: string | null; trigger: string | null }>({
  userId: null, agentId: null, modelRef: null, trigger: null,
})
const anyFilter = computed(() => !!(filters.userId || filters.agentId || filters.modelRef || filters.trigger))
function filterQuery(): UsageFilters {
  return {
    userId: filters.userId || undefined, agentId: filters.agentId || undefined,
    modelRef: filters.modelRef || undefined, trigger: filters.trigger || undefined,
  }
}
/** 选过的选项名称记下来：换了时间范围、这一项没有数据了，下拉里也还认得它 */
const seenLabels: Record<string, string> = {}
function facetOpts(list: UsageFacet[] | undefined, key: 'userId' | 'agentId' | 'modelRef' | 'trigger', label: (f: UsageFacet) => string, sub: (f: UsageFacet) => string) {
  const opts = (list || []).map((f) => {
    const l = label(f)
    seenLabels[key + ':' + f.value] = l
    return { label: l, value: f.value, sub: sub(f) }
  })
  const cur = filters[key]
  if (cur && !opts.some((o) => o.value === cur)) opts.unshift({ label: seenLabels[key + ':' + cur] || cur, value: cur, sub: '这段时间没有记录' })
  return opts
}
const runsText = (f: UsageFacet) => thousands(f.runs) + ' 次'
const userOpts = computed(() => facetOpts(summary.value?.facets.users, 'userId', (f) => f.label, (f) => (f.sub ? f.sub + ' · ' : '') + runsText(f)))
const agentFilterOpts = computed(() => facetOpts(summary.value?.facets.agents, 'agentId', (f) => f.label,
  (f) => [AGENT_KIND_LABEL[f.kind || ''] || '', runsText(f)].filter(Boolean).join(' · ')))
const modelOpts = computed(() => facetOpts(summary.value?.facets.models, 'modelRef', (f) => f.label, runsText))
const triggerOpts = computed(() => facetOpts(summary.value?.facets.triggers, 'trigger', (f) => TRIGGER_LABEL[f.value] || f.value, runsText))
/** 当前过滤条件的文字说明 */
const filterText = computed(() => {
  const parts: string[] = []
  const name = (key: 'userId' | 'agentId' | 'modelRef' | 'trigger', title: string) => {
    const v = filters[key]
    if (v) parts.push(`${title}「${seenLabels[key + ':' + v] || v}」`)
  }
  name('userId', '用户')
  name('agentId', 'Agent')
  name('modelRef', '模型')
  name('trigger', '来源')
  return parts.join('、')
})
function onFilter() {
  load()
  loadRuns(1)
}
function clearFilters() {
  Object.assign(filters, { userId: null, agentId: null, modelRef: null, trigger: null })
  onFilter()
}

async function load() {
  loading.value = true
  failed.value = false
  try {
    summary.value = await usageApi.summary(days.value, filterQuery())
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
function setDays(d: number) {
  if (days.value === d) return
  days.value = d
  load()
  loadRuns(1)
}

const totals = computed(() => summary.value?.totals)
const hasData = computed(() => (totals.value?.runs || 0) > 0)

function money(v: number | null | undefined): string {
  if (v === null || v === undefined) return '—'
  if (v === 0) return '¥0'
  return '¥' + (Math.abs(v) < 1 ? v.toFixed(4) : v.toLocaleString('zh-CN', { maximumFractionDigits: 2 }))
}
const cacheRate = computed(() => {
  const t = totals.value
  if (!t || !t.inputTokens) return ''
  return `占输入的 ${Math.round((t.cacheRead / t.inputTokens) * 100)}%`
})

// ---------------- 趋势图：两张图各一条轴 ----------------
const byDay = computed(() => [...(summary.value?.byDay || [])].sort((a, b) => a.name.localeCompare(b.name)))
const dayLabels = computed(() => byDay.value.map((d) => (/^\d{4}-\d{2}-\d{2}/.test(d.name) ? d.name.slice(5, 10) : d.name)))
const runsChart = computed(() => ({
  id: 'usage-runs', type: 'line', alt_types: ['line', 'bar'], title: '每日执行次数', x_label: '日期', unit: '次',
  categories: dayLabels.value, series: [{ name: '执行次数', data: byDay.value.map((d) => d.runs) }],
}))
const tokenChart = computed(() => ({
  id: 'usage-tokens', type: 'line', alt_types: ['line', 'bar'], title: '每日 Token 用量', x_label: '日期', unit: 'tokens',
  categories: dayLabels.value,
  series: [
    { name: '输入', data: byDay.value.map((d) => d.inputTokens) },
    { name: '输出', data: byDay.value.map((d) => d.outputTokens) },
  ],
}))

// ---------------- 分布 ----------------
interface Breakdown { key: string; title: string; sub: string; rows: UsageRow[]; label: (r: UsageRow) => string; tag?: (r: UsageRow) => string }
const breakdowns = computed<Breakdown[]>(() => {
  const s = summary.value
  if (!s) return []
  const byRuns = (rows: UsageRow[]) => [...rows].sort((a, b) => b.runs - a.runs)
  return [
    {
      key: 'agent', title: '按 Agent', sub: '问数主 Agent、记忆 Agent 和扩展 Agent 分开记账', rows: byRuns(s.byAgent),
      label: (r) => r.name, tag: (r) => AGENT_KIND_LABEL[r.kind || ''] || '',
    },
    { key: 'model', title: '按模型', sub: '费用按模型管理里配置的单价计算', rows: byRuns(s.byModel), label: (r) => r.name },
    { key: 'trigger', title: '按触发来源', sub: '页面、消息通道、评测、RSI、记忆 Agent 等', rows: byRuns(s.byTrigger), label: (r) => TRIGGER_LABEL[r.name] || r.name },
    { key: 'intent', title: '按意图', sub: '问数回合的意图分布', rows: byRuns(s.byIntent), label: (r) => INTENT_LABEL[r.name] || (r.name === '-' ? '非问数调用' : r.name) },
    { key: 'user', title: '按用户', sub: '谁在用', rows: byRuns(s.byUser), label: (r) => (r.name === '-' ? '系统 / 消息通道' : r.name) },
  ]
})
function share(rows: UsageRow[], r: UsageRow): string {
  const max = Math.max(1, ...rows.map((x) => x.runs))
  return Math.round((r.runs / max) * 100) + '%'
}

// ---------------- 最近执行记录 ----------------
const runs = reactive({ records: [] as RunRow[], total: 0, page: 1, size: 15, loading: false, status: null as string | null })
const RUN_STATUS: Record<string, { label: string; tag: string }> = {
  success: { label: '成功', tag: 'tag-green' },
  failed: { label: '失败', tag: 'tag-red' },
  running: { label: '执行中', tag: 'tag-blue' },
  stopped: { label: '已停止', tag: '' },
}
const statusOptions = Object.entries(RUN_STATUS).map(([value, v]) => ({ label: v.label, value }))
const runStatusOf = (v?: string) => RUN_STATUS[v || ''] || { label: v || '-', tag: '' }
function agentName(id?: string): string {
  if (!id) return '-'
  return agents.value.find((a) => a.id === id)?.name || summary.value?.byAgent.find((r) => r.key === id)?.name || id.slice(0, 8)
}

async function loadRuns(page = runs.page) {
  runs.loading = true
  try {
    const r = await usageApi.runs({ ...filterQuery(), days: days.value, status: runs.status || undefined, page, size: runs.size })
    runs.records = r.records
    runs.total = r.total
    runs.page = page
  } catch {
    /* 错误已提示 */
  } finally {
    runs.loading = false
  }
}

function refresh() {
  load()
  loadRuns()
}

onMounted(async () => {
  load()
  loadRuns(1)
  agents.value = await usageApi.agents()
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">用量</h1>
        <p class="page-sub">所有模型调用都会记账：问数主 Agent、记忆 Agent、评测打分、RSI、指标登记与上下文总结。</p>
      </div>
    </div>

    <!-- 时间范围和四个过滤器：一行，作用于下方所有统计和执行记录 -->
    <div class="toolbar">
      <div class="segmented" role="tablist" aria-label="时间范围">
        <button v-for="d in RANGES" :key="d" :class="{ active: days === d }" role="tab" :aria-selected="days === d" @click="setDays(d)">最近 {{ d }} 天</button>
      </div>
      <div class="flt"><Select v-model="filters.userId" :options="userOpts" placeholder="全部用户" label="用户" clearable searchable size="sm" @change="onFilter" /></div>
      <div class="flt"><Select v-model="filters.agentId" :options="agentFilterOpts" placeholder="全部 Agent" label="Agent" clearable searchable size="sm" @change="onFilter" /></div>
      <div class="flt flt-wide"><Select v-model="filters.modelRef" :options="modelOpts" placeholder="全部模型" label="模型" clearable searchable size="sm" @change="onFilter" /></div>
      <div class="flt"><Select v-model="filters.trigger" :options="triggerOpts" placeholder="全部来源" label="来源" clearable searchable size="sm" @change="onFilter" /></div>
      <button v-if="anyFilter" class="btn btn-sm btn-ghost" @click="clearFilters"><X /> 清空筛选</button>
      <span class="spacer" />
      <button class="btn btn-sm" :disabled="loading" @click="refresh"><RefreshCw :class="{ spin: loading }" /> 刷新</button>
    </div>
    <p v-if="anyFilter" class="small muted filter-note">只统计 {{ filterText }} 的调用；下面的汇总、趋势、分布和执行记录都按这个条件算。</p>

    <div v-if="loading && !summary" class="kpis">
      <div v-for="i in 6" :key="i" class="card stat"><div class="skeleton" style="height: 58px" /></div>
    </div>
    <Empty v-else-if="failed && !summary" title="用量数据加载失败"><button class="btn" @click="load"><RefreshCw /> 重试</button></Empty>

    <!-- 重新取数时保留上一帧并降低不透明度，不闪骨架屏 -->
    <div v-else-if="summary && totals" :class="{ dim: loading }">
      <div class="kpis">
        <div class="card stat">
          <div class="stat-label">执行次数</div>
          <div class="stat-value">{{ thousands(totals.runs) }}</div>
          <div class="stat-sub">{{ totals.sessions ? totals.sessions + ' 个会话' : '含评测与记忆 Agent' }}</div>
        </div>
        <div class="card stat">
          <div class="stat-label">输入 tokens</div>
          <div class="stat-value">{{ kfmt(totals.inputTokens) }}</div>
          <div class="stat-sub">{{ thousands(totals.inputTokens) }}</div>
        </div>
        <div class="card stat">
          <div class="stat-label">输出 tokens</div>
          <div class="stat-value">{{ kfmt(totals.outputTokens) }}</div>
          <div class="stat-sub">{{ thousands(totals.outputTokens) }}</div>
        </div>
        <div class="card stat">
          <div class="stat-label">缓存命中</div>
          <div class="stat-value">{{ kfmt(totals.cacheRead) }}</div>
          <div class="stat-sub">{{ cacheRate || '提示词缓存读取的 tokens' }}</div>
        </div>
        <div class="card stat">
          <div class="stat-label">费用</div>
          <div class="stat-value">{{ money(totals.cost) }}</div>
          <div class="stat-sub">{{ totals.cost === null ? '模型未配置价格' : '按模型单价估算' }}</div>
        </div>
        <div class="card stat">
          <div class="stat-label">活跃用户</div>
          <div class="stat-value">{{ thousands(totals.users) }}</div>
          <div class="stat-sub">最近 {{ days }} 天提过问的人</div>
        </div>
      </div>

      <Empty v-if="!hasData && anyFilter" title="这些条件下没有模型调用" description="换个时间范围或筛选条件试试。">
        <button class="btn" @click="clearFilters">清空筛选</button>
      </Empty>
      <Empty v-else-if="!hasData" title="这段时间还没有模型调用" description="去「智能问数」提一个问题，用量会出现在这里。" />

      <template v-else>
        <div class="grid-2" style="margin-bottom: 16px">
          <section class="card">
            <header class="card-head"><span>每日执行次数</span></header>
            <div class="card-body"><ChartView :chart="runsChart" :height="250" switchable /></div>
          </section>
          <section class="card">
            <header class="card-head"><span>每日 Token 用量</span></header>
            <div class="card-body"><ChartView :chart="tokenChart" :height="250" switchable /></div>
          </section>
        </div>

        <div class="grid-2" style="margin-bottom: 16px">
          <section v-for="b in breakdowns" :key="b.key" class="card">
            <header class="card-head">
              <div>
                <div>{{ b.title }}</div>
                <div class="section-sub" style="font-weight: 400">{{ b.sub }}</div>
              </div>
            </header>
            <div v-if="b.rows.length" class="bd-wrap">
              <table class="table">
                <thead>
                  <tr><th>名称</th><th class="num">次数</th><th class="num">输入</th><th class="num">输出</th><th class="num">费用</th></tr>
                </thead>
                <tbody>
                  <tr v-for="r in b.rows" :key="b.key + ':' + r.key">
                    <td style="max-width: 260px">
                      <div class="row" style="min-width: 0">
                        <span class="ellipsis" :title="b.label(r)">{{ b.label(r) }}</span>
                        <span v-if="b.tag && b.tag(r)" class="tag" :class="r.kind === 'memory' ? 'tag-purple' : 'tag-blue'">{{ b.tag(r) }}</span>
                      </div>
                      <div class="meter" aria-hidden="true"><div class="meter-fill" :style="{ width: share(b.rows, r) }" /></div>
                    </td>
                    <td class="num">{{ thousands(r.runs) }}</td>
                    <td class="num" :title="thousands(r.inputTokens)">{{ kfmt(r.inputTokens) }}</td>
                    <td class="num" :title="thousands(r.outputTokens)">{{ kfmt(r.outputTokens) }}</td>
                    <td class="num">{{ money(r.cost) }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div v-else class="card-body"><div class="empty-box">没有数据</div></div>
          </section>
        </div>
      </template>
    </div>

    <!-- 最近执行记录 -->
    <section style="margin-top: 6px">
      <div class="toolbar">
        <span class="section-title">最近执行记录</span>
        <span class="small muted">最近 {{ days }} 天{{ anyFilter ? '，' + filterText : '' }}</span>
        <span class="spacer" />
        <div style="width: 120px"><Select v-model="runs.status" :options="statusOptions" placeholder="全部状态" clearable size="sm" @change="loadRuns(1)" /></div>
      </div>
      <div class="table-wrap" :class="{ dim: runs.loading && runs.records.length }">
        <table class="table">
          <thead>
            <tr>
              <th>时间</th>
              <th>Agent</th>
              <th>触发</th>
              <th>用途</th>
              <th>意图</th>
              <th>模型</th>
              <th>状态</th>
              <th class="num" title="模型调用次数 / MCP 工具调用次数">调用</th>
              <th class="num">输入</th>
              <th class="num">输出</th>
              <th class="num">费用</th>
              <th class="num">耗时</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in runs.records" :key="r.id">
              <td class="nowrap small">{{ fmtTime(r.startedAt) }}</td>
              <td class="small">{{ agentName(r.agentId) }}</td>
              <td class="small">{{ TRIGGER_LABEL[r.triggerType || ''] || r.triggerType || '-' }}</td>
              <td class="small">{{ PURPOSE_LABEL[r.purpose || ''] || r.purpose || '-' }}</td>
              <td>
                <span v-if="r.intent" class="tag" :class="INTENT_TAG[r.intent] || ''">{{ INTENT_LABEL[r.intent] || r.intent }}</span>
                <span v-else class="faint">—</span>
              </td>
              <td class="small"><span class="ellipsis" style="display: inline-block; max-width: 180px; vertical-align: bottom" :title="r.modelRef || ''">{{ r.modelRef || '-' }}</span></td>
              <td><span class="tag" :class="runStatusOf(r.status).tag" :title="r.error || ''">{{ runStatusOf(r.status).label }}</span></td>
              <td class="num small">{{ r.turns }} / {{ r.toolCalls }}</td>
              <td class="num" :title="thousands(r.inputTokens)">{{ kfmt(r.inputTokens) }}</td>
              <td class="num" :title="thousands(r.outputTokens)">{{ kfmt(r.outputTokens) }}</td>
              <td class="num">{{ money(r.cost) }}</td>
              <td class="num">{{ duration(r.durationMs) }}</td>
            </tr>
            <tr v-if="!runs.records.length">
              <td colspan="12">
                <div v-if="runs.loading" class="skeleton" style="height: 18px; margin: 12px 0" />
                <Empty v-else title="没有执行记录" :description="anyFilter || runs.status ? '换个筛选条件试试。' : '这段时间还没有模型调用。'" />
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <Pagination v-if="runs.total > 0" :page="runs.page" :size="runs.size" :total="runs.total" @change="loadRuns" />
    </section>
  </div>
</template>

<style scoped>
.dim { opacity: .55; transition: opacity .15s; }
.flt { width: 150px; }
.flt-wide { width: 190px; }
.filter-note { margin: -4px 0 12px; }
.kpis { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 12px; margin-bottom: 16px; }
.bd-wrap { overflow: auto; max-height: 340px; }
.bd-wrap .table th { position: sticky; top: 0; }
.meter { height: 4px; border-radius: 999px; background: var(--primary-soft-2); margin-top: 6px; overflow: hidden; max-width: 220px; }
.meter-fill { height: 100%; border-radius: 999px; background: var(--primary); }
@media (max-width: 1280px) {
  .kpis { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (max-width: 760px) {
  .kpis { grid-template-columns: repeat(2, minmax(0, 1fr)); }
}
</style>
