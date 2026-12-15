<script setup lang="ts">
/**
 * 指标管理：
 * - 指标列表：指标元数据的登记、编辑、试跑；支持 AI 读取 SQL 自动登记；
 * - 自动解析：按提问频次（T+1）自动解析问数时 AI 临时给出的指标，识别同口径、区分相似指标；
 * - 治理推送：每天把某个域的指标治理日报推到飞书 / 钉钉 / 企业微信；
 * - 定时任务：定时检查指标，超过阈值就推送卡片（表格 + 折线 / 柱状图）。
 * 指标列表里标出每个指标用的数据源（OLAP / 非 OLAP）和物化加速状态：读 OLAP 表的指标自动建物化视图，非 OLAP 不提供。
 * - 低频清理：长期没人用的指标标记待清理 → 宽限期 → 回收站 → 彻底删除，可以按指标域分开设置；白名单里的指标不清理。
 *   列表里标出待清理、白名单和最近使用时间。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { AlertTriangle, Archive, BellRing, Check, Copy, Gauge, LoaderCircle, Pencil, Play, Plus, RefreshCw, Sparkles, Trash2, TrendingUp, Workflow, X, Zap } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Pagination from '@/components/ui/Pagination.vue'
import Empty from '@/components/ui/Empty.vue'
import DataTable from '@/components/chart/DataTable.vue'
import MetricForm from '@/components/metric/MetricForm.vue'
import AiRegisterModal from '@/components/metric/AiRegisterModal.vue'
import AutoParsePanel from '@/components/metric/AutoParsePanel.vue'
import MetricTaskPanel from '@/components/metric/MetricTaskPanel.vue'
import MvDialog from '@/components/metric/MvDialog.vue'
import MvSettingsModal from '@/components/metric/MvSettingsModal.vue'
import CleanupPanel from '@/components/metric/CleanupPanel.vue'
import LineageDialog from '@/components/metric/LineageDialog.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, copyText, duration, fmtTime, thousands } from '@/utils/format'
import {
  METRIC_SOURCES, METRIC_STATUS, METRIC_TYPES, PERIODS, SECURITY_LEVELS, asList, labelOf, metricApi, statCount,
  type Metric, type VerifyResult,
} from '@/api/metric'
import { mcpApi, type McpOption } from '@/api/mcp'
import { MV_STATUS, engineLabel, isOlap, metricMvApi, type MvConfig, type MvSummary } from '@/api/metricMv'

const auth = useAuth()
const canEdit = computed(() => auth.can('metric:edit'))

// ---------------- 标签页（?tab= 让推送卡片里的「在 GET 中查看」能直接打开对应的页） ----------------
const route = useRoute()
const router = useRouter()
const TABS = [
  { key: 'list', label: '指标列表', icon: Gauge },
  { key: 'auto', label: '自动解析', icon: Sparkles },
  { key: 'governance', label: '治理推送', icon: BellRing },
  { key: 'alert', label: '定时任务', icon: TrendingUp },
  { key: 'cleanup', label: '低频清理', icon: Archive },
] as const
type TabKey = (typeof TABS)[number]['key']
const initial = String(route.query.tab || '')
const tab = ref<TabKey>(TABS.some((t) => t.key === initial) ? (initial as TabKey) : 'list')
function go(k: TabKey) {
  tab.value = k
  router.replace({ query: { ...route.query, tab: k === 'list' ? undefined : k } })
}

// ---------------- 列表 ----------------
const filters = reactive({
  q: '', domain: null as string | null, type: null as string | null, source: null as string | null, status: null as string | null,
  pluginId: null as number | null,
})
const page = ref(1)
const size = 20
const total = ref(0)
const rows = ref<Metric[]>([])
const loading = ref(true)
const failed = ref(false)

const stats = ref<any>(null)
const domains = ref<string[]>([])
const servers = ref<McpOption[]>([])

const domainOptions = computed(() => domains.value.map((d) => ({ label: d, value: d as string | null })))
const typeOptions = METRIC_TYPES.map((x) => ({ label: x.label, value: x.value as string | null }))
const sourceOptions = METRIC_SOURCES.map((x) => ({ label: x.label, value: x.value as string | null }))
const statusOptions = METRIC_STATUS.map((x) => ({ label: x.label, value: x.value as string | null }))
const serverOptions = computed(() => servers.value.map((s) => ({
  label: s.name, value: s.id as number | null, sub: `${engineLabel(s.dsType)} · ${isOlap(s.dsType) ? 'OLAP' : '非 OLAP'}`,
})))
const hasFilter = computed(() => !!(filters.q.trim() || filters.domain || filters.type || filters.source || filters.status || filters.pluginId))

const TYPE_TAG: Record<string, string> = { atomic: 'tag-blue', derived: 'tag-green', composite: 'tag-orange' }
const SOURCE_TAG: Record<string, string> = { manual: '', ai_generated: 'tag-purple', sql_import: 'tag-cyan', ai_auto: 'tag-blue' }
const LEVEL_TAG: Record<string, string> = { L1: '', L2: 'tag-cyan', L3: 'tag-orange', L4: 'tag-red' }

async function load() {
  loading.value = true
  failed.value = false
  try {
    const [r] = await Promise.all([
      metricApi.list({
        q: filters.q.trim(), domain: filters.domain || undefined, type: filters.type || undefined,
        source: filters.source || undefined, status: filters.status || undefined, pluginId: filters.pluginId || undefined, page: page.value, size,
      }),
      loadMv(),
    ])
    rows.value = (r?.records || []).map((m) => ({ ...m, dimensions: asList(m.dimensions), sourceTables: asList(m.sourceTables), synonyms: asList(m.synonyms) }))
    total.value = r?.total || 0
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

// ---------------- 数据源与物化加速 ----------------
const mvMap = ref<Record<number, MvSummary>>({})
const mvConfig = ref<MvConfig | null>(null)
const mvOpen = ref(false)
const mvMetric = ref<Metric | null>(null)
const mvSettingsOpen = ref(false)
let mvTimer = 0

async function loadMv() {
  try {
    const r = await metricMvApi.list()
    mvConfig.value = r.config
    const map: Record<number, MvSummary> = {}
    for (const it of r.items || []) map[it.metricId] = it
    mvMap.value = map
  } catch {
    /* 加速信息拿不到时列表照常显示 */
  }
  window.clearTimeout(mvTimer)
  // 有视图正在建 / 刷新时，10 秒后再查一次
  if (Object.values(mvMap.value).some((x) => x.status === 'building' || x.status === 'pending' || (x.status === 'none' && mvConfig.value?.autoCreate))) {
    mvTimer = window.setTimeout(() => tab.value === 'list' && loadMv(), 10000)
  }
}
onBeforeUnmount(() => window.clearTimeout(mvTimer))

/** 「3 天前用过」；超过一段时间显示日期时中间空一格：「2026-11-27 用过」 */
function usedText(t: string) {
  const a = ago(t)
  return /[前刚]/.test(a) ? a + '用过' : `${a} 用过`
}
const mvOf = (m: Metric) => (m.id ? mvMap.value[m.id] : undefined)
const olapCount = computed(() => Object.values(mvMap.value).filter((x) => x.olap).length)
const readyCount = computed(() => Object.values(mvMap.value).filter((x) => x.status === 'ready' || x.status === 'stale').length)
function onMvSaved(c: MvConfig) {
  mvConfig.value = c
  loadMv()
}
function openMv(m: Metric) {
  mvMetric.value = m
  mvOpen.value = true
}
/** 加速列下面那行小字 */
function mvNote(x: MvSummary): string {
  if (x.status === 'ready' || x.status === 'stale') {
    if (x.hit === undefined) return '待验证'
    if (!x.hit) return '查询没走视图'
    if (x.mvMs && x.baseMs && x.baseMs / x.mvMs >= 1.2) return `命中改写 · 快 ${(x.baseMs / x.mvMs).toFixed(x.baseMs / x.mvMs >= 10 ? 0 : 1)} 倍`
    return '命中改写'
  }
  if (x.status === 'na') return ''
  return x.message || ''
}
async function loadMeta() {
  const [s, d, o] = await Promise.all([
    metricApi.stats().catch(() => null),
    metricApi.domains().catch(() => [] as string[]),
    mcpApi.options().catch(() => [] as McpOption[]),
  ])
  stats.value = s
  domains.value = Array.isArray(d) ? d : []
  servers.value = Array.isArray(o) ? o : []
}
function search() {
  page.value = 1
  load()
}
function goPage(p: number) {
  page.value = p
  load()
}
function resetFilters() {
  filters.q = ''
  filters.domain = filters.type = filters.source = filters.status = null
  filters.pluginId = null
  search()
}
function refreshAll() {
  load()
  loadMeta()
}

// ---------------- 统计条 ----------------
const statItems = computed<{ label: string; value: number; strong?: boolean; divider?: boolean }[]>(() => {
  const s = stats.value || {}
  const byType = s.byType ?? s.byMetricType ?? s.metricType ?? s.types
  const bySource = s.bySource ?? s.source ?? s.sources
  return [
    { label: '指标总数', value: Number(s.total ?? s.count ?? 0) || 0, strong: true },
    { label: '原子', value: statCount(byType, 'atomic') },
    { label: '派生', value: statCount(byType, 'derived') },
    { label: '复合', value: statCount(byType, 'composite') },
    { label: '人工登记', value: statCount(bySource, 'manual'), divider: true },
    { label: 'AI 生成', value: statCount(bySource, 'ai_generated') },
    { label: 'SQL 导入', value: statCount(bySource, 'sql_import') },
    { label: '自动解析', value: statCount(bySource, 'ai_auto') },
  ]
})

// ---------------- 新建 / 编辑 / 删除 ----------------
const formOpen = ref(false)
const formMetric = ref<Metric | null>(null)
function openForm(m: Metric | null) {
  formMetric.value = m
  formOpen.value = true
}

// ---------------- 指标血缘 ----------------
const lineageOpen = ref(false)
const lineageId = ref<number | null>(null)
function openLineage(m: Metric) {
  if (!m.id) return
  lineageId.value = m.id
  lineageOpen.value = true
}
/** 在血缘图里点「编辑」：取最新的指标再打开编辑框 */
async function editFromLineage(id: number) {
  try {
    const m = await metricApi.get(id)
    lineageOpen.value = false
    openForm(m)
  } catch {
    /* 错误已提示 */
  }
}
const missingDeps = (m: Metric) => m.metricType === 'composite' && !(m.dependsOn && m.dependsOn.length)
async function remove(m: Metric) {
  if (!m.id) return
  const ok = await confirm({
    title: '删除指标',
    message: `确定删除指标「${m.name}」（${m.code}）吗？删除后问数将不再命中这条口径；历史会话里的结果不受影响。`,
    danger: true,
    okText: '删除',
  })
  if (!ok) return
  try {
    await metricApi.remove(m.id)
    toast.success('已删除')
    if (rows.value.length === 1 && page.value > 1) page.value--
    refreshAll()
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- AI 读取 SQL 登记 ----------------
const aiOpen = ref(false)

// ---------------- 重建索引 ----------------
const reindexing = ref(false)
async function reindex() {
  const ok = await confirm({ title: '重建向量索引', message: '把本空间全部指标重新向量化写入向量库，指标较多时需要一些时间。' })
  if (!ok) return
  reindexing.value = true
  try {
    const r = await metricApi.reindex()
    const n = typeof r === 'number' ? r : r?.count ?? r?.indexed ?? r?.total
    toast.success(n !== undefined ? `已重建 ${n} 个指标的索引` : '索引已重建')
    load()
  } catch {
    /* 错误已提示 */
  } finally {
    reindexing.value = false
  }
}

// ---------------- 试跑口径 SQL ----------------
const verifyOpen = ref(false)
const verifyMetric = ref<Metric | null>(null)
const verifying = ref(false)
const verifyResult = ref<VerifyResult | null>(null)

async function verify(m: Metric) {
  if (!m.id) return
  if (!m.caliberSql) return toast.warning('这个指标还没有口径 SQL，先编辑补充后再试跑')
  verifyMetric.value = m
  verifyResult.value = null
  verifyOpen.value = true
  verifying.value = true
  try {
    verifyResult.value = await metricApi.verify(m.id)
  } catch (e: any) {
    verifyResult.value = { ok: false, error: e?.message || '试跑失败' }
  } finally {
    verifying.value = false
  }
}
const verifySql = computed(() => verifyResult.value?.finalSql ?? verifyResult.value?.final_sql ?? '')
const verifyMs = computed(() => verifyResult.value?.durationMs ?? verifyResult.value?.duration_ms)
const verifyRowCount = computed(() => verifyResult.value?.rowCount ?? verifyResult.value?.row_count ?? verifyResult.value?.rows?.length ?? 0)
/** applied / violations 里的条目可能是字符串，也可能是对象 */
function lineOf(x: any): string {
  if (x === null || x === undefined) return ''
  if (typeof x === 'string') return x
  return x.message || x.description || x.detail || [x.rule || x.name || x.type, x.reason || x.note].filter(Boolean).join('：') || JSON.stringify(x)
}

onMounted(() => {
  load()
  loadMeta()
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <div class="page-title">指标管理</div>
        <div class="page-sub">
          指标元数据都可以编辑；问数时会优先命中这里登记的口径。指标库里没有的指标由 AI 在问数时临时给出口径，被问得够多的会在第二天自动解析登记（见「自动解析」）。
        </div>
      </div>
      <div v-if="tab === 'list'" class="page-actions">
        <button class="btn btn-ghost" title="读 OLAP 表的指标用物化视图加速" @click="mvSettingsOpen = true">
          <Zap /> 物化加速<span v-if="olapCount" class="tiny muted">{{ readyCount }}/{{ olapCount }}</span>
        </button>
        <button v-if="canEdit" class="btn btn-ghost" :disabled="reindexing" title="把全部指标重新向量化" @click="reindex">
          <RefreshCw :class="{ spin: reindexing }" /> 重建索引
        </button>
        <button v-if="canEdit" class="btn" @click="aiOpen = true"><Sparkles /> AI 读取 SQL 登记</button>
        <button v-if="canEdit" class="btn btn-primary" @click="openForm(null)"><Plus /> 新建指标</button>
      </div>
    </div>

    <div class="tabs" role="tablist" aria-label="指标管理">
      <button v-for="t in TABS" :key="t.key" role="tab" :aria-selected="tab === t.key" :class="{ active: tab === t.key }" @click="go(t.key)">
        <component :is="t.icon" />{{ t.label }}
      </button>
    </div>

    <AutoParsePanel v-if="tab === 'auto'" :can-edit="canEdit" @changed="refreshAll" />
    <MetricTaskPanel v-else-if="tab === 'governance'" key="governance" kind="governance" :can-edit="canEdit" />
    <MetricTaskPanel v-else-if="tab === 'alert'" key="alert" kind="alert" :can-edit="canEdit" />
    <CleanupPanel v-else-if="tab === 'cleanup'" :can-edit="canEdit" @changed="refreshAll" />

    <template v-if="tab === 'list'">
    <!-- 统计条 -->
    <div class="card stats">
      <div v-for="it in statItems" :key="it.label" class="stat-item" :class="{ sep: it.divider }">
        <div class="stat-label">{{ it.label }}</div>
        <div class="stat-value" :class="{ strong: it.strong }">{{ stats ? thousands(it.value) : '—' }}</div>
      </div>
    </div>

    <!-- 过滤 -->
    <div class="toolbar">
      <SearchInput v-model="filters.q" placeholder="搜索指标名称 / 编码 / 口径" width="260px" @search="search" />
      <div class="f"><Select v-model="filters.domain" :options="domainOptions" placeholder="所属域" clearable searchable size="md" @change="search" /></div>
      <div class="f sm"><Select v-model="filters.type" :options="typeOptions" placeholder="类型" clearable @change="search" /></div>
      <div class="f"><Select v-model="filters.source" :options="sourceOptions" placeholder="来源" clearable @change="search" /></div>
      <div class="f sm"><Select v-model="filters.status" :options="statusOptions" placeholder="状态" clearable @change="search" /></div>
      <div class="f"><Select v-model="filters.pluginId" :options="serverOptions" placeholder="数据源" clearable @change="search" /></div>
      <button v-if="hasFilter" class="link-btn small" @click="resetFilters"><X /> 清空筛选</button>
      <span class="spacer" />
      <button class="btn btn-sm btn-ghost" :disabled="loading" @click="refreshAll"><RefreshCw :class="{ spin: loading }" /> 刷新</button>
    </div>

    <!-- 列表 -->
    <div v-if="loading && !rows.length" class="card card-pad">
      <div v-for="i in 6" :key="i" class="skeleton" style="height: 30px; margin-bottom: 10px" />
    </div>
    <div v-else-if="failed" class="card">
      <div class="empty">
        <div class="empty-icon"><AlertTriangle /></div>
        <div class="empty-title">指标加载失败</div>
        <button class="btn btn-sm" style="margin-top: 8px" @click="load"><RefreshCw /> 重试</button>
      </div>
    </div>
    <div v-else-if="!rows.length" class="card">
      <Empty
        :icon="Gauge" :title="hasFilter ? '没有匹配的指标' : '指标库还是空的'"
        :description="hasFilter ? '换个关键词或清空筛选条件试试。' : '可以手动登记，也可以粘贴一段取数 SQL 让 AI 自动登记；不登记也能问数，AI 会在问数时临时给出口径，被问得够多的会自动解析登记到这里。'"
      >
        <div v-if="canEdit && !hasFilter" class="row" style="justify-content: center">
          <button class="btn btn-primary btn-sm" @click="openForm(null)"><Plus /> 新建指标</button>
          <button class="btn btn-sm" @click="aiOpen = true"><Sparkles /> AI 读取 SQL 登记</button>
        </div>
        <button v-else-if="hasFilter" class="btn btn-sm" @click="resetFilters">清空筛选</button>
      </Empty>
    </div>
    <template v-else>
      <div class="table-wrap" :style="{ opacity: loading ? 0.6 : 1 }">
        <table class="table">
          <thead>
            <tr>
              <th>指标名称</th><th>类型</th><th>单位</th><th>周期</th><th>所属域</th><th>安全等级</th><th>维度</th><th>数据源</th><th>来源表</th>
              <th>物化加速</th><th>来源</th><th class="num">使用次数</th><th>更新时间</th><th class="actions">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="m in rows" :key="m.id">
              <td style="min-width: 180px; max-width: 280px">
                <div class="row" style="gap: 6px">
                  <span class="cell-main ellipsis" :title="m.caliber || m.name">{{ m.name }}</span>
                  <span v-if="m.status === 'draft'" class="tag tag-orange">草稿</span>
                  <span v-else-if="m.status === 'disabled'" class="tag">停用</span>
                  <span v-if="m.cleanupAt" class="tag tag-orange" :title="'长期没人用，' + m.cleanupAt + ' 移进回收站；在「低频清理」里可以点「还要用」'">待清理</span>
                  <span v-if="m.keepForever" class="tag tag-blue" :title="'在指标白名单里，不参与低频清理和指标治理' + (m.whitelistReason ? '：' + m.whitelistReason : '')">白名单</span>
                </div>
                <div class="cell-sub">
                  {{ m.code }}<span v-if="m.indexStatus === 'failed'" class="danger-text" style="font-family: var(--font)"> · 索引失败</span>
                </div>
              </td>
              <td>
                <span class="tag" :class="TYPE_TAG[m.metricType] || ''">{{ labelOf(METRIC_TYPES, m.metricType) }}</span>
                <div v-if="missingDeps(m)" class="tiny nowrap" style="margin-top: 3px; color: var(--orange-text)" title="复合指标要关联参与计算的派生指标，编辑指标补上">缺依赖</div>
              </td>
              <td>{{ m.unit || '—' }}</td>
              <td>{{ labelOf(PERIODS, m.period) }}</td>
              <td>{{ m.domain || '—' }}</td>
              <td><span class="tag" :class="LEVEL_TAG[m.securityLevel] || ''">{{ labelOf(SECURITY_LEVELS, m.securityLevel) }}</span></td>
              <td>
                <div class="row wrap" style="gap: 4px; max-width: 220px">
                  <span v-for="d in m.dimensions.slice(0, 3)" :key="d" class="tag tag-mono">{{ d }}</span>
                  <span v-if="m.dimensions.length > 3" class="tiny muted" :title="m.dimensions.join('、')">+{{ m.dimensions.length - 3 }}</span>
                  <span v-if="!m.dimensions.length" class="faint">—</span>
                </div>
              </td>
              <td style="max-width: 200px">
                <template v-if="mvOf(m)?.pluginName">
                  <div class="ellipsis" :title="mvOf(m)?.pluginName + (mvOf(m)?.defaultSource ? '（空间默认数据源）' : '')">
                    {{ mvOf(m)?.pluginName }}<span v-if="mvOf(m)?.defaultSource" class="tiny faint">（默认）</span>
                  </div>
                  <div class="row" style="gap: 4px; margin-top: 2px">
                    <span class="tag tag-mono">{{ engineLabel(mvOf(m)?.engine) }}</span>
                    <span class="tag" :class="mvOf(m)?.olap ? 'tag-blue' : ''">{{ mvOf(m)?.olap ? 'OLAP' : '非 OLAP' }}</span>
                  </div>
                </template>
                <span v-else class="faint">—</span>
              </td>
              <td style="max-width: 220px">
                <div v-for="t in m.sourceTables.slice(0, 2)" :key="t" class="mono tiny ellipsis" :title="t">{{ t }}</div>
                <div v-if="m.sourceTables.length > 2" class="tiny muted" :title="m.sourceTables.join('\n')">+{{ m.sourceTables.length - 2 }} 张表</div>
                <span v-if="!m.sourceTables.length" class="faint">—</span>
              </td>
              <td style="min-width: 110px; max-width: 200px">
                <template v-if="mvOf(m)">
                  <button class="mv-cell" :title="mvOf(m)?.message || '查看物化加速详情'" @click="openMv(m)">
                    <span class="tag" :class="MV_STATUS[mvOf(m)!.status]?.tag">
                      <LoaderCircle v-if="mvOf(m)?.status === 'building' || mvOf(m)?.status === 'pending'" class="spin" />
                      <Zap v-else-if="mvOf(m)?.status === 'ready'" />{{ MV_STATUS[mvOf(m)!.status]?.label || mvOf(m)?.status }}
                    </span>
                  </button>
                  <div v-if="mvNote(mvOf(m)!)" class="tiny muted ellipsis" :title="mvNote(mvOf(m)!)">{{ mvNote(mvOf(m)!) }}</div>
                </template>
                <span v-else class="faint">—</span>
              </td>
              <td><span class="tag" :class="SOURCE_TAG[m.source || ''] || ''"><Sparkles v-if="m.source === 'ai_generated'" />{{ labelOf(METRIC_SOURCES, m.source) }}</span></td>
              <td class="num">
                {{ thousands(m.useCount ?? 0) }}
                <div class="tiny faint nowrap" :title="m.lastUsedAt ? '最近使用 ' + fmtTime(m.lastUsedAt) : '还没有人用过'">{{ m.lastUsedAt ? usedText(m.lastUsedAt) : '从未使用' }}</div>
              </td>
              <td class="muted nowrap" :title="fmtTime(m.updatedAt)">{{ ago(m.updatedAt) }}</td>
              <td class="actions">
                <button class="icon-btn" title="试跑口径 SQL" @click="verify(m)"><Play /></button>
                <button class="icon-btn" title="指标血缘" @click="openLineage(m)"><Workflow /></button>
                <button v-if="mvOf(m)?.olap" class="icon-btn" title="物化加速" @click="openMv(m)"><Zap /></button>
                <template v-if="canEdit">
                  <button class="icon-btn" title="编辑指标" @click="openForm(m)"><Pencil /></button>
                  <button class="icon-btn danger" title="删除指标" @click="remove(m)"><Trash2 /></button>
                </template>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <Pagination :page="page" :size="size" :total="total" @change="goPage" />
    </template>
    </template>

    <!-- 新建 / 编辑 -->
    <MetricForm :open="formOpen" :metric="formMetric" :servers="servers" :domains="domains" @close="formOpen = false" @saved="refreshAll" />

    <!-- 指标血缘 -->
    <LineageDialog :open="lineageOpen" :metric-id="lineageId" :can-edit="canEdit" @close="lineageOpen = false" @edit="editFromLineage" />

    <!-- 物化加速 -->
    <MvDialog :open="mvOpen" :metric-id="mvMetric?.id ?? null" :metric-name="mvMetric?.name" :can-edit="canEdit" @close="mvOpen = false; loadMv()" @changed="loadMv" />
    <MvSettingsModal
      :open="mvSettingsOpen" :config="mvConfig" :can-edit="canEdit" :olap-count="olapCount"
      @close="mvSettingsOpen = false" @saved="onMvSaved" @built="loadMv"
    />

    <!-- AI 读取 SQL 登记 -->
    <AiRegisterModal :open="aiOpen" :servers="servers" @close="aiOpen = false" @done="refreshAll" />

    <!-- 试跑 -->
    <Modal :open="verifyOpen" :title="'试跑口径 · ' + (verifyMetric?.name || '')" subtitle="用指标的口径 SQL 实际查一次（经过数据过滤 Harness，最多返回 50 行）。" width="860px" @close="verifyOpen = false">
      <div v-if="verifying" class="empty" style="padding: 48px 16px">
        <LoaderCircle class="spin" style="width: 22px; height: 22px" />
        <div>正在执行口径 SQL…</div>
      </div>
      <template v-else-if="verifyResult">
        <div class="row wrap" style="margin-bottom: 12px">
          <span class="tag" :class="verifyResult.ok ? 'tag-green' : 'tag-red'"><Check v-if="verifyResult.ok" /><X v-else />{{ verifyResult.ok ? '执行成功' : '执行失败' }}</span>
          <span v-if="verifyResult.ok" class="small muted">返回 {{ verifyRowCount }} 行<template v-if="verifyResult.truncated">（已截断）</template></span>
          <span v-if="verifyMs !== undefined" class="small muted">· 耗时 {{ duration(verifyMs) }}</span>
          <span v-if="verifyResult.masked?.length" class="small muted">· 已脱敏字段：{{ verifyResult.masked.join('、') }}</span>
        </div>
        <div v-if="!verifyResult.ok && verifyResult.error" class="notice notice-danger"><AlertTriangle /><span style="white-space: pre-wrap; word-break: break-word">{{ verifyResult.error }}</span></div>
        <div v-if="verifyResult.violations?.length" class="notice notice-warn">
          <AlertTriangle />
          <div>
            <div class="bold">被数据过滤 Harness 拦截</div>
            <div v-for="(v, i) in verifyResult.violations" :key="i">{{ lineOf(v) }}</div>
          </div>
        </div>
        <template v-if="verifySql">
          <div class="row" style="margin-bottom: 6px">
            <span class="label">实际执行的 SQL</span>
            <span class="spacer" />
            <button class="btn btn-sm btn-ghost" @click="copyText(verifySql)"><Copy /> 复制</button>
          </div>
          <pre class="code-block" style="margin: 0 0 12px; max-height: 220px">{{ verifySql }}</pre>
        </template>
        <div v-if="verifyResult.applied?.length" class="row wrap" style="gap: 6px; margin-bottom: 12px">
          <span class="small muted">Harness 改写：</span>
          <span v-for="(a, i) in verifyResult.applied" :key="i" class="tag tag-blue" :title="lineOf(a)">{{ lineOf(a).length > 48 ? lineOf(a).slice(0, 48) + '…' : lineOf(a) }}</span>
        </div>
        <DataTable v-if="verifyResult.ok && verifyResult.columns?.length" :columns="verifyResult.columns" :rows="verifyResult.rows || []" :max-height="320" />
        <div v-else-if="verifyResult.ok" class="empty-box">查询成功，但没有返回数据</div>
      </template>
      <template #footer>
        <button v-if="canEdit && verifyMetric && !verifying" class="btn" @click="verifyOpen = false; openForm(verifyMetric)"><Pencil /> 编辑指标</button>
        <button class="btn btn-primary" @click="verifyOpen = false">关闭</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.stats { display: grid; grid-template-columns: repeat(8, 1fr); padding: 6px 4px; margin-bottom: 14px; }
.stat-item { padding: 8px 16px; min-width: 0; }
.stat-item.sep { border-left: 1px solid var(--divider); }
.stat-label { font-size: calc(var(--fs) - 1px); color: var(--text-3); white-space: nowrap; }
.stat-value { font-size: calc(var(--fs) + 7px); font-weight: 600; letter-spacing: -0.01em; margin-top: 1px; }
.stat-value.strong { font-size: calc(var(--fs) + 11px); font-weight: 650; }
.f { width: 150px; }
.mv-cell { display: inline-flex; padding: 0; border: 0; background: none; cursor: pointer; border-radius: var(--radius-sm); }
.mv-cell:focus-visible { outline: 2px solid var(--primary); outline-offset: 2px; }
.f.sm { width: 120px; }
@media (max-width: 1100px) {
  .stats { grid-template-columns: repeat(4, 1fr); }
  .stat-item.sep { border-left: none; }
}
@media (max-width: 760px) {
  .stats { grid-template-columns: repeat(2, 1fr); }
}
</style>
