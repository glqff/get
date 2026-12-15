<script setup lang="ts">
/**
 * 回合结果工作台。布局按意图固定：
 *   指标 / 分析：左上① 图表（趋势 / 柱状 / 饼图 / 折线 / 帕累托可切换）  右上① 分析建议
 *               左上② 指标口径                                      右上② 猜你想问
 *   明细：      左上① 本次查询 SQL 翻译                              右上① 建议
 *                                                                  右上② 猜你想问
 *               下方：Excel 式表格（前 200 行）+ 完整 CSV 下载
 */
import { computed, inject, reactive, ref, watch } from 'vue'
import {
  ArrowRight, BarChart3, ChevronRight, Code2, Copy, Download, Gauge, Lightbulb, MessageCircleQuestion, ShieldCheck, Star, Table2,
} from 'lucide-vue-next'
import ChartView from '@/components/chart/ChartView.vue'
import DataTable from '@/components/chart/DataTable.vue'
import KpiTiles from '@/components/chart/KpiTiles.vue'
import SqlSteps from './SqlSteps.vue'
import QueryEditor from './QueryEditor.vue'
import MarkableText from './MarkableText.vue'
import { ANNOTATE_KEY } from './annotate'
import { authedUrl } from '@/api/http'
import { useAuth } from '@/stores/auth'
import { copyText, downloadText, thousands, toCsv } from '@/utils/format'
import { toTable, type ChartSpec } from '@/components/chart/chartOptions'
import { summarizeChart } from '@/components/chart/summary'
import type { ChatTurn, MetricInfo, TurnResult } from '@/api/chat'
import type { FavoritePayload, FavoriteType } from '@/api/favorite'

export interface FavoriteDraft { itemType: FavoriteType; title: string; payload: FavoritePayload }

const props = defineProps<{ turn: ChatTurn }>()
const emit = defineEmits<{ ask: [q: string]; favorite: [f: FavoriteDraft]; updated: [t: ChatTurn] }>()
const auth = useAuth()

const r = computed<TurnResult>(() => (props.turn.result || { intent: 'chat' }) as TurnResult)
const isDetail = computed(() => r.value.intent === 'detail')
const charts = computed<ChartSpec[]>(() => r.value.charts || [])
const steps = computed(() => r.value.sql_steps || [])
const metrics = computed<MetricInfo[]>(() => r.value.metrics || [])
const kpis = computed(() => r.value.kpis || [])
const table = computed(() => r.value.table || null)
const insight = computed(() => r.value.insight?.text || '')
const guess = computed(() => (r.value.guess || []).slice(0, 3))

// ---------------- 图表 ----------------
const active = ref(0)
const types = reactive<Record<string, string>>({})
const chart = computed<ChartSpec | undefined>(() => charts.value[Math.min(active.value, Math.max(0, charts.value.length - 1))])
const chartKey = computed(() => chart.value?.id || 'c' + active.value)
watch(() => props.turn.id, () => { active.value = 0 })
function chartType(c?: ChartSpec) {
  return c ? types[c.id || ''] || c.type : 'line'
}
function downloadChart() {
  const c = chart.value
  if (!c) return
  const t = toTable(c)
  downloadText((c.title || '图表数据') + '.csv', toCsv(t.columns, t.rows), 'text/csv;charset=utf-8')
}

// ---------------- 二次编辑 ----------------
/** 能编辑的步骤：图表来自单独的一步查询（两步合并出来的图没有单条 SQL） */
const chartStep = computed(() => {
  const sid = chart.value?.source_step
  return sid && sid !== 'combined' && steps.value.some((s) => s.id === sid) ? sid : ''
})
/** 明细表来自哪一步：明细步骤，或者只有一步时就是它 */
const tableStep = computed(() => {
  if (!table.value || r.value.combine) return ''
  const d = steps.value.find((s) => s.purpose === 'detail') || (steps.value.length === 1 ? steps.value[0] : null)
  return d?.id || ''
})
const edited = computed(() => !!r.value.edits && Object.keys(r.value.edits).length > 0)

// ---------------- 审核 Agent 的结论（空间里添加了 SQL 审核 / 回答审核时才有） ----------------
interface ReviewRec { agent_id: string; name: string; role: string; verdict: string; rejected?: number; summary?: string; issues?: { step?: string; problem: string; suggestion?: string }[]; action?: string; error?: string | null }
const reviews = computed(() => (((r.value as any).reviews || []) as ReviewRec[]).map((v) => {
  const sql = v.role === 'sql_review'
  let text = '通过'
  let tag = 'tag-green'
  if (v.verdict === 'error') { text = '没有完成审核'; tag = 'tag-orange' }
  else if (v.verdict !== 'pass') { text = v.action === 'stopped' ? '没有通过，文字解读已隐藏' : '没有通过，' + (sql ? '结果' : '文字解读') + '仅供参考'; tag = 'tag-orange' }
  else if (v.rejected) { text = `打回 ${v.rejected} 次，重写后通过`; tag = 'tag-blue' }
  const lines = [v.summary || '', ...(v.issues || []).map((i) => `· ${i.step ? i.step + '：' : ''}${i.problem}${i.suggestion ? '（建议：' + i.suggestion + '）' : ''}`)]
  if (v.error) lines.push(v.error)
  return { key: v.agent_id, name: v.name, text, tag, title: lines.filter(Boolean).join('\n') }
}))
const chartHeight = computed(() => (charts.value.length > 1 ? 246 : 284) - (chartStep.value ? 34 : 0) - (chart.value?.note ? 18 : 0))
function onUpdated(t: ChatTurn) {
  rTab.value = 'summary'
  emit('updated', t)
}

// ---------------- 数据总结（直接从图表数据算，不经过大模型） ----------------
const rTab = ref<'insight' | 'summary'>(r.value.edits && Object.keys(r.value.edits).length ? 'summary' : 'insight')
// 从打标面板定位到分析建议里的标注时，切回「指标分析建议」页签
const annCtx = inject(ANNOTATE_KEY, null)
if (annCtx) watch(() => annCtx.focusing.value, (f) => { if (f?.target === 'insight' && rTab.value !== 'insight') rTab.value = 'insight' })
const summary = computed(() => summarizeChart(chart.value))

// ---------------- 指标口径 ----------------
const TYPE_CN: Record<string, string> = { atomic: '原子', derived: '派生', composite: '复合' }
const PERIOD_CN: Record<string, string> = { day: '日', week: '周', month: '月', quarter: '季', year: '年' }
const sqlOpen = reactive<Record<string, boolean>>({})
const stepsOpen = ref(false)
function metricKey(m: MetricInfo, i: number) {
  return m.code || m.name || String(i)
}

// ---------------- 明细表 ----------------
const csvUrl = computed(() => {
  const id = table.value?.csv?.file_id
  return id ? authedUrl('/files/' + id + '/download') : ''
})
const maskedLabels = computed(() => {
  const t = table.value
  if (!t?.masked?.length) return []
  const set = new Set(t.masked.map((x) => String(x).toLowerCase()))
  return t.columns.filter((c) => set.has(c.name.toLowerCase())).map((c) => c.label || c.name)
})
function downloadShown() {
  const t = table.value
  if (!t) return
  downloadText((t.title || '明细') + '.csv', toCsv(t.columns.map((c) => c.label || c.name), t.rows), 'text/csv;charset=utf-8')
}

// ---------------- 收藏 ----------------
function base(itemType: FavoriteType): FavoritePayload {
  const v = r.value
  return {
    itemType, question: props.turn.question, rewritten: v.rewritten, turn_intent: v.intent,
    metrics: v.metrics, kpis: v.kpis, time_range: v.time_range || undefined, filters: v.filters,
    server_key: steps.value[0]?.server,
    // 重新取数要重跑整轮的步骤：关键数字靠合计 / 上一周期那几步，跨表的结果靠两步合并
    run_steps: steps.value, combine: v.combine || undefined, kpi_meta: v.kpi_meta || undefined,
  }
}
/** 合并出来的图表 / 表格没有自己的一条 SQL：展示参与合并的那两步 */
function combinedSteps() {
  const cb = r.value.combine
  return cb ? steps.value.filter((s) => s.id === cb.left || s.id === cb.right) : []
}
function favChart() {
  const c = chart.value
  if (!c) return
  const mine = steps.value.filter((s) => s.id === c.source_step)
  const own = mine.length ? mine : c.source_step === 'combined' ? combinedSteps() : []
  emit('favorite', { itemType: 'chart', title: c.title || props.turn.question, payload: { ...base('chart'), chart: c, chart_type: chartType(c), sql_steps: own } })
}
function favTable() {
  const t = table.value
  if (!t) return
  const detail = steps.value.filter((s) => s.purpose === 'detail')
  const own = r.value.combine ? combinedSteps() : detail.length ? detail.slice(0, 1) : steps.value.slice(-1)
  emit('favorite', {
    itemType: 'table', title: t.title || props.turn.question,
    payload: { ...base('table'), table: { title: t.title, columns: t.columns, rows: t.rows, total: t.total, shown: t.shown, csv: t.csv || undefined }, sql_steps: own },
  })
}
function favSql() {
  emit('favorite', { itemType: 'sql', title: 'SQL · ' + props.turn.question, payload: { ...base('sql'), sql_steps: steps.value } })
}
function favInsight() {
  emit('favorite', { itemType: 'insight', title: '分析建议 · ' + props.turn.question, payload: { ...base('insight'), text: insight.value } })
}

</script>

<template>
  <div class="wb">
    <!-- 关键数字 -->
    <KpiTiles v-if="kpis.length" :kpis="kpis" style="margin-bottom: 12px" />
    <div v-if="edited" class="edited-note">
      <span class="tag tag-blue">已二次编辑</span>
      图表 / 表格已按你改的条件重新查询；关键数字、回答和分析建议仍是 AI 按原问题给出的，右侧「数据总结」是按新结果算的。
    </div>

    <div v-if="reviews.length" class="reviews">
      <ShieldCheck class="reviews-ico" />
      <span v-for="v in reviews" :key="v.key" class="tag" :class="v.tag" :title="v.title">{{ v.name }} · {{ v.text }}</span>
    </div>

    <div class="grid" :class="isDetail ? 'detail' : 'metric'">
      <!-- 左上①：图表 / SQL 翻译 -->
      <section class="blk l1">
        <template v-if="isDetail">
          <header class="blk-head">
            <Code2 class="blk-ico" /><span>本次查询 SQL 翻译</span>
            <span class="blk-sub">{{ steps.length }} 步{{ r.combine ? ' · 跨表分段' : '' }}</span>
            <span class="spacer" />
            <button v-if="steps.length && auth.can('favorite:use')" class="icon-btn sm" title="收藏 SQL" @click="favSql"><Star /></button>
          </header>
          <div class="blk-body"><SqlSteps :steps="steps" :combine="r.combine" :open-sql="steps.length === 1" /></div>
        </template>
        <template v-else>
          <header class="blk-head">
            <BarChart3 class="blk-ico" /><span>图表</span>
            <span v-if="r.time_range?.start" class="blk-sub">{{ r.time_range.start }} ~ {{ r.time_range.end }}</span>
            <span class="spacer" />
            <template v-if="chart">
              <button class="icon-btn sm" title="下载图表数据（CSV）" @click="downloadChart"><Download /></button>
              <button v-if="auth.can('favorite:use')" class="icon-btn sm" title="收藏这张图" @click="favChart"><Star /></button>
            </template>
          </header>
          <div class="blk-body chart-body">
            <div v-if="charts.length > 1" class="pills" role="tablist" aria-label="选择图表">
              <button v-for="(c, i) in charts" :key="c.id || i" role="tab" :aria-selected="i === active" :class="{ active: i === active }" :title="c.title" @click="active = i">
                {{ c.title || '图表 ' + (i + 1) }}
              </button>
            </div>
            <QueryEditor v-if="chart && chartStep" :key="turn.id + ':' + chartStep" :turn="turn" :step-id="chartStep" :chart-id="chart.id" @updated="onUpdated" />
            <ChartView
              v-if="chart" :key="chartKey" :chart="chart" :type="chartType(chart)" :height="chartHeight"
              switchable :show-title="charts.length === 1" @update:type="(t: string) => (types[chart!.id || ''] = t)"
            />
            <div v-else class="no-chart">
              <template v-if="kpis.length">这个问题的答案是一个数字，见上方的关键数字。时间范围超过 1 天时会给出按天的趋势图。</template>
              <template v-else>这一轮没有可以画成图的结果</template>
            </div>
            <div v-if="chart?.note" class="chart-note">{{ chart.note }}</div>
          </div>
        </template>
      </section>

      <!-- 右上①：分析建议 -->
      <section class="blk r1">
        <header class="blk-head">
          <Lightbulb class="blk-ico" />
          <div v-if="!isDetail" class="r-tabs" role="tablist" aria-label="分析建议或数据总结">
            <button role="tab" :aria-selected="rTab === 'insight'" :class="{ active: rTab === 'insight' }" @click="rTab = 'insight'">指标分析建议</button>
            <button role="tab" :aria-selected="rTab === 'summary'" :class="{ active: rTab === 'summary' }" @click="rTab = 'summary'">数据总结</button>
          </div>
          <span v-else>建议</span>
          <span class="blk-sub">{{ rTab === 'summary' && !isDetail ? '按当前图表的数据计算' : '结合上下文' }}</span>
          <span class="spacer" />
          <template v-if="insight && (isDetail || rTab === 'insight')">
            <button class="icon-btn sm" title="复制" @click="copyText(insight)"><Copy /></button>
            <button v-if="auth.can('favorite:use')" class="icon-btn sm" title="收藏分析建议" @click="favInsight"><Star /></button>
          </template>
          <button v-else-if="rTab === 'summary' && summary.length" class="icon-btn sm" title="复制" @click="copyText(summary.map((x) => x.text).join('\n'))"><Copy /></button>
        </header>
        <div class="blk-body">
          <template v-if="!isDetail && rTab === 'summary'">
            <p v-for="(s, i) in summary" :key="i" class="sum-line">
              <template v-for="(p, j) in s.parts" :key="j"><b v-if="p.strong">{{ p.t }}</b><template v-else>{{ p.t }}</template></template>
            </p>
            <div v-if="!summary.length" class="muted small">当前图表没有可以总结的数据</div>
          </template>
          <template v-else>
            <MarkableText v-if="insight" :source="insight" target="insight" compact />
            <div v-else class="muted small">这一轮没有生成分析建议</div>
          </template>
        </div>
      </section>

      <!-- 左上②：指标口径 -->
      <section v-if="!isDetail" class="blk l2">
        <header class="blk-head">
          <Gauge class="blk-ico" /><span>指标口径</span>
          <span class="blk-sub">{{ metrics.length ? metrics.length + ' 个指标' : '' }}</span>
          <span class="spacer" />
          <RouterLink v-if="metrics.length && auth.can('metric:view')" class="link-btn small" to="/metrics">指标管理 <ArrowRight /></RouterLink>
        </header>
        <div class="blk-body">
          <div v-for="(m, i) in metrics" :key="metricKey(m, i)" class="metric">
            <div class="metric-head">
              <span class="metric-name">{{ m.name }}</span>
              <span v-if="m.code" class="tag tag-mono">{{ m.code }}</span>
              <span v-if="m.is_new || m.source === 'ai_generated'" class="tag tag-orange" title="指标库里没有这个指标，口径由 AI 根据表结构临时生成。被问得够多时会在第二天自动解析登记到指标管理（关闭自动解析时当场登记）">AI 生成</span>
              <span v-else class="tag tag-green">指标库</span>
              <span v-if="m.metric_type" class="tag">{{ TYPE_CN[m.metric_type] || m.metric_type }}</span>
            </div>
            <p class="caliber">{{ m.caliber || '没有填写业务口径' }}</p>
            <dl class="facts">
              <div v-if="m.unit"><dt>单位</dt><dd>{{ m.unit }}</dd></div>
              <div v-if="m.period"><dt>周期</dt><dd>{{ PERIOD_CN[m.period] || m.period }}</dd></div>
              <div v-if="m.domain"><dt>所属域</dt><dd>{{ m.domain }}</dd></div>
              <div v-if="m.source_tables?.length"><dt>来源表</dt><dd class="mono">{{ m.source_tables.join('、') }}</dd></div>
              <div v-if="m.dimensions?.length"><dt>维度</dt><dd>{{ m.dimensions.slice(0, 8).join('、') }}{{ m.dimensions.length > 8 ? ' 等 ' + m.dimensions.length + ' 个' : '' }}</dd></div>
            </dl>
            <template v-if="m.caliber_sql">
              <button class="link-btn small" :aria-expanded="!!sqlOpen[metricKey(m, i)]" @click="sqlOpen[metricKey(m, i)] = !sqlOpen[metricKey(m, i)]">
                <ChevronRight class="chev" :class="{ open: sqlOpen[metricKey(m, i)] }" /> 口径 SQL
              </button>
              <pre v-if="sqlOpen[metricKey(m, i)]" class="code-block cal-sql">{{ m.caliber_sql }}</pre>
            </template>
          </div>
          <div v-if="!metrics.length" class="muted small" style="margin-bottom: 10px">这一轮没有用到指标定义。</div>
          <div class="steps-fold">
            <button class="link-btn small" :aria-expanded="stepsOpen" @click="stepsOpen = !stepsOpen">
              <ChevronRight class="chev" :class="{ open: stepsOpen }" /> 本次查询的 SQL 翻译（{{ steps.length }} 步）
            </button>
            <button v-if="stepsOpen && steps.length && auth.can('favorite:use')" class="link-btn small" style="margin-left: 12px" @click="favSql"><Star /> 收藏 SQL</button>
            <SqlSteps v-if="stepsOpen" :steps="steps" :combine="r.combine" style="margin-top: 10px" />
          </div>
        </div>
      </section>

      <!-- 右上②：猜你想问 -->
      <section class="blk r2">
        <header class="blk-head"><MessageCircleQuestion class="blk-ico" /><span>猜你想问</span></header>
        <div class="blk-body guess">
          <button v-for="g in guess" :key="g" class="guess-item" @click="emit('ask', g)">
            <span>{{ g }}</span><ArrowRight />
          </button>
          <div v-if="!guess.length" class="muted small">暂时没有推荐的问题</div>
        </div>
      </section>
    </div>

    <!-- 明细表 -->
    <section v-if="table" class="blk tb">
      <header class="blk-head">
        <Table2 class="blk-ico" /><span>{{ table.title || '明细数据' }}</span>
        <span class="blk-sub">
          <template v-if="table.total > table.shown">展示前 {{ thousands(table.shown) }} 行，共 {{ thousands(table.total) }} 行</template>
          <template v-else>共 {{ thousands(table.total) }} 行</template>
        </span>
        <span v-if="maskedLabels.length" class="tag tag-green" :title="'按数据过滤 Harness 的规则脱敏：' + maskedLabels.join('、')"><ShieldCheck /> 已脱敏 {{ maskedLabels.length }} 列</span>
        <span class="spacer" />
        <a v-if="csvUrl" class="btn btn-sm btn-primary" :href="csvUrl" :download="table.csv?.name || ''">
          <Download /> 下载完整 CSV<template v-if="table.csv?.rows">（{{ thousands(table.csv.rows) }} 行）</template>
        </a>
        <button v-else-if="table.rows.length" class="btn btn-sm" @click="downloadShown"><Download /> 下载当前 {{ table.rows.length }} 行</button>
        <button v-if="auth.can('favorite:use')" class="btn btn-sm" @click="favTable"><Star /> 收藏</button>
      </header>
      <div class="tb-body">
        <QueryEditor v-if="tableStep" :key="turn.id + ':' + tableStep" :turn="turn" :step-id="tableStep" style="margin-bottom: 10px" @updated="onUpdated" />
        <DataTable :columns="table.columns" :rows="table.rows" :max-height="440" />
        <p v-if="table.csv?.capped" class="small muted" style="margin-top: 6px">CSV 已达到导出行数上限，如需更多数据请缩小时间范围或联系管理员调整 Harness 的导出上限。</p>
      </div>
    </section>
  </div>
</template>

<style scoped>
.wb { container-type: inline-size; min-width: 0; }
.reviews { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin-bottom: 10px; }
.reviews-ico { width: 14px; height: 14px; color: var(--text-3); flex-shrink: 0; }
.reviews .tag { cursor: help; }

.grid { display: grid; grid-template-columns: minmax(0, 1.28fr) minmax(0, 1fr); gap: 12px; }
.grid.metric { grid-template-areas: "l1 r1" "l2 r2"; grid-template-rows: 404px auto; }
.grid.detail { grid-template-areas: "l1 r1" "l1 r2"; grid-template-rows: minmax(0, 1fr) auto; height: 430px; }
.l1 { grid-area: l1; } .l2 { grid-area: l2; } .r1 { grid-area: r1; } .r2 { grid-area: r2; }
.grid.metric .l2, .grid.metric .r2 { max-height: 360px; }

.blk { background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-lg); display: flex; flex-direction: column; min-width: 0; min-height: 0; overflow: hidden; }
.blk-head { display: flex; align-items: center; gap: 8px; padding: 9px 14px; border-bottom: 1px solid var(--divider); font-weight: 600; min-height: 42px; flex-shrink: 0; flex-wrap: wrap; }
.blk-ico { width: 15px; height: 15px; color: var(--primary-text); flex-shrink: 0; }
.blk-sub { font-size: calc(var(--fs) - 1.5px); color: var(--text-4); font-weight: 400; }
.blk-body { padding: 12px 14px; overflow: auto; flex: 1; min-height: 0; }
.chart-body { overflow: hidden; display: flex; flex-direction: column; gap: 8px; }
/* 二次编辑面板打开时浮出图表区块（像下拉面板一样盖在下面的区块上） */
.blk.l1:has(.qe.open), .chart-body:has(.qe.open) { overflow: visible; }
.pills { display: flex; gap: 6px; overflow-x: auto; flex-shrink: 0; padding-bottom: 2px; scrollbar-width: thin; }
.pills button { border: 1px solid var(--border); background: var(--bg-elev); color: var(--text-3); border-radius: var(--radius-pill); height: 26px; padding: 0 11px; font-size: calc(var(--fs) - 1px); cursor: pointer; white-space: nowrap; max-width: 220px; overflow: hidden; text-overflow: ellipsis; flex-shrink: 0; }
.pills button:hover { color: var(--text); border-color: var(--border-strong); }
.pills button.active { background: var(--primary-soft); border-color: transparent; color: var(--primary-text); font-weight: 600; }
.no-chart { flex: 1; display: flex; align-items: center; justify-content: center; text-align: center; color: var(--text-3); font-size: calc(var(--fs) - 0.5px); padding: 0 24px; line-height: 1.7; }

.metric + .metric { margin-top: 14px; padding-top: 14px; border-top: 1px solid var(--divider); }
.metric-head { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.metric-name { font-weight: 650; font-size: calc(var(--fs) + 1px); margin-right: 2px; }
.caliber { margin: 6px 0 8px; line-height: 1.7; color: var(--text-2); }
.facts { margin: 0 0 6px; display: grid; grid-template-columns: repeat(auto-fit, minmax(150px, 1fr)); gap: 4px 16px; font-size: calc(var(--fs) - 1px); }
.facts > div { display: flex; gap: 8px; min-width: 0; }
.facts dt { color: var(--text-4); flex-shrink: 0; }
.facts dd { margin: 0; color: var(--text-2); min-width: 0; overflow-wrap: anywhere; }
.facts dd.mono { font-size: calc(var(--fs) - 2px); }
.cal-sql { margin: 6px 0 0; max-height: 200px; white-space: pre-wrap; }
.chev { transition: transform .15s; }
.chev.open { transform: rotate(90deg); }
.steps-fold { margin-top: 12px; padding-top: 10px; border-top: 1px dashed var(--border); }

.guess { display: flex; flex-direction: column; gap: 8px; }
.guess-item { display: flex; align-items: center; justify-content: space-between; gap: 10px; text-align: left; width: 100%; border: 1px solid var(--border); background: var(--bg-elev); border-radius: var(--radius); padding: 9px 12px; cursor: pointer; color: var(--text); line-height: 1.5; transition: background .15s, border-color .15s; }
.guess-item:hover { background: var(--primary-soft); border-color: var(--primary-soft-2); }
.guess-item:focus-visible { outline: none; box-shadow: var(--ring); }
.guess-item svg { width: 14px; height: 14px; color: var(--text-4); flex-shrink: 0; }
.guess-item:hover svg { color: var(--primary-text); }

.tb { margin-top: 12px; }
.tb-body { padding: 12px 14px 14px; min-width: 0; }
.tb { overflow: visible; }

.edited-note { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 12px; padding: 8px 12px; border-radius: var(--radius-md); background: var(--primary-soft); color: var(--primary-text); font-size: calc(var(--fs) - 1px); line-height: 1.6; }
.chart-note { font-size: calc(var(--fs) - 2px); color: var(--text-4); line-height: 1.4; flex-shrink: 0; }
.r-tabs { display: inline-flex; gap: 2px; padding: 2px; border-radius: var(--radius-md); background: var(--bg-muted); }
.r-tabs button { border: none; background: none; padding: 3px 9px; border-radius: var(--radius-sm); font-size: calc(var(--fs) - 1px); font-weight: 600; color: var(--text-3); cursor: pointer; }
.r-tabs button.active { background: var(--bg-elev); color: var(--text); box-shadow: var(--shadow-sm); }
.sum-line { margin: 0 0 10px; padding: 8px 10px; border-radius: var(--radius-md); background: var(--bg-muted); line-height: 1.75; color: var(--text-2); font-size: calc(var(--fs) - 0.5px); }
.sum-line b { color: var(--text); font-weight: 650; }

@container (max-width: 860px) {
  .grid, .grid.metric, .grid.detail { grid-template-columns: minmax(0, 1fr); grid-template-rows: none; height: auto; }
  .grid.metric { grid-template-areas: "l1" "l2" "r1" "r2"; }
  .grid.detail { grid-template-areas: "l1" "r1" "r2"; }
  .blk { max-height: 460px; }
  .blk.l1 { max-height: none; }
  .grid.detail .blk.l1 { max-height: 460px; }
  .tb { max-height: none; }
}
</style>
