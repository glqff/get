<script setup lang="ts">
/**
 * 报表里的指标图表：按组件设置（指标、维度、时间范围、过滤器）现取数，画成柱状 / 折线 / 饼图、明细表或交叉表。
 * 取数以当前看报表的人的身份经过数据过滤 Harness（行权限、脱敏和问数一样），每次打开都是最新数据；
 * 搭建时改了设置 0.3 秒后自动重新取数。
 */
import { computed, onBeforeUnmount, ref, shallowRef, watch } from 'vue'
import { AlertTriangle, CalendarRange, Database, LoaderCircle, RefreshCw } from 'lucide-vue-next'
import ChartView from '@/components/chart/ChartView.vue'
import DataTable from '@/components/chart/DataTable.vue'
import PivotTable from './PivotTable.vue'
import {
  activeFilters, applyChartOptions, isMetricChartType, metricDims, metricServerFilters, metricsUsed, normQuery, pivotLevels, reportApi,
  type FilterCond, type MetricChartType, type MetricRange, type MetricResult, type ReportItem,
} from '@/api/report'
import { rangeText } from '@/api/favorite'
import { metricReload, metricRuns, reloadMetric } from './metricStore'
import { metricView, type MetricView } from './metricView'

const props = defineProps<{
  item: ReportItem
  editing?: boolean
  tabFilters?: FilterCond[]
  /** 绑定了这个组件的报表筛选器（维度上的放进查询，指标上的在结果上过滤） */
  reportConds?: FilterCond[]
  /** 报表筛选器定的时间范围：绑定了「数据时间」时替换组件自己的时间范围 */
  rangeOverride?: MetricRange | null
}>()

const ct = computed<MetricChartType>(() => (isMetricChartType(props.item.chartType) ? props.item.chartType : 'bar'))
const q = computed(() => normQuery(props.item.options?.query || {}))
const conds = computed(() => [...activeFilters(props.item, props.tabFilters), ...(props.reportConds || [])])

/** 请求体；还没放指标、固定日期没选全时为 null */
const body = computed(() => {
  const ms = metricsUsed(ct.value, q.value)
  if (!ms.length) return null
  const r = props.rangeOverride || q.value.range
  if (r.mode === 'fixed' && !(r.start && r.end)) return null
  const { rows, cols } = metricDims(ct.value, q.value)
  return {
    metrics: ms.map((m) => ({ id: m.id })),
    dims: [...rows, ...cols].map((d) => d.field),
    range: r,
    filters: metricServerFilters(ct.value, q.value, conds.value),
    ...(ct.value === 'pivot' ? { levels: pivotLevels(rows.length, cols.length, q.value.totals !== false) } : {}),
    maxRows: ct.value === 'detail' || ct.value === 'pivot' ? 2000 : 1000,
  }
})

const result = shallowRef<MetricResult | null>(null)
/** 这份结果是按什么设置取的（换了设置、新结果回来之前，还按旧设置画旧结果） */
const resultCtx = shallowRef<{ ct: MetricChartType; nRows: number; nCols: number; totals: boolean } | null>(null)
const error = ref('')
const loading = ref(false)
let seq = 0
let timer = 0

async function run() {
  const b = body.value
  const my = ++seq
  if (!b) {
    result.value = null
    resultCtx.value = null
    error.value = ''
    loading.value = false
    metricRuns.delete(props.item.id)
    return
  }
  const { rows, cols } = metricDims(ct.value, q.value)
  const ctx = { ct: ct.value, nRows: rows.length, nCols: cols.length, totals: q.value.totals !== false }
  loading.value = true
  try {
    const r = await reportApi.metricQuery(b)
    if (my !== seq) return
    result.value = r
    resultCtx.value = ctx
    error.value = ''
  } catch (e: any) {
    if (my !== seq) return
    result.value = null
    resultCtx.value = null
    error.value = e?.message || '取数失败'
  } finally {
    if (my === seq) {
      loading.value = false
      metricRuns.set(props.item.id, { result: result.value, error: error.value, at: Date.now() })
    }
  }
}

const reqKey = computed(() => JSON.stringify(body.value) + '|' + metricReload.all + '|' + (metricReload.ticks[props.item.id] || 0))
let first = true
watch(reqKey, () => {
  clearTimeout(timer)
  if (first) {
    first = false
    run()
    return
  }
  timer = window.setTimeout(run, 300)
}, { immediate: true })
onBeforeUnmount(() => {
  clearTimeout(timer)
  seq++
  metricRuns.delete(props.item.id)
})

/** 指标上的过滤条件（在结果上过滤）：按结果里的指标名对 */
const valueConds = computed(() => {
  const r = result.value
  if (!r) return []
  const dimNames = new Set([...(r.dims || []).flatMap((d) => [d.label || d.field, d.field]), ...[...(q.value.dims || []), ...(q.value.colDims || [])].flatMap((d) => [d.label || d.field, d.field])])
  return conds.value
    .filter((c) => !dimNames.has(c.field))
    .map((c) => ({ k: (r.metrics || []).findIndex((m) => m.name === c.field), c }))
    .filter((x) => x.k >= 0)
})

const view = computed<MetricView | null>(() => {
  const r = result.value
  const c = resultCtx.value
  if (!r || !c) return null
  return metricView(r, c.ct, c.nRows, c.nCols, c.totals, valueConds.value)
})
/** 图表再套上组件的展示设置（排序、前 N 项、数据标签、最大最小值、隐藏的系列）；过滤已经在取数和结果上做过了 */
const chart = computed(() => {
  const v = view.value
  if (!v || v.kind !== 'chart') return null
  const o = props.item.options
  return o ? applyChartOptions(v.chart, { ...o, filters: undefined }) : v.chart
})
const table = computed(() => {
  const v = view.value
  if (!v || v.kind !== 'table') return null
  const limit = props.item.options?.rows || 0
  return limit > 0 && v.rows.length > limit ? { ...v, rows: v.rows.slice(0, limit), cut: v.rows.length } : { ...v, cut: 0 }
})
const empty = computed(() => {
  const v = view.value
  if (!v) return false
  if (v.kind === 'empty') return true
  if (v.kind === 'chart') return !(v.chart.categories || []).length
  if (v.kind === 'table') return !v.rows.length
  return !v.pivot.rows.length
})

const notes = computed(() => {
  const out = [...(view.value?.notes || [])]
  ;(result.value?.errors || []).forEach((e) => out.push(`「${e.metric}」取数失败：${e.error}`))
  if (table.value?.cut) out.push(`只显示了前 ${table.value.rows.length} 行（共 ${table.value.cut} 行），在右侧「最多显示行数」里调整`)
  if ((result.value?.masked || []).length) out.push('部分字段按数据权限做了脱敏')
  return out
})
const rangeShown = computed(() => (result.value?.range?.start ? rangeText(result.value.range) : ''))
/** 内容区高度：底部留一行写时间范围和数据来源 */
const bodyH = computed(() => Math.max(60, props.item.height - 26))
const placeholder = computed(() => {
  if (!metricsUsed(ct.value, q.value).length) return props.editing ? '从右侧「指标库」把派生指标或复合指标拖到「数值」里，再拖维度进来' : '这个组件还没有放指标'
  return props.editing ? '在右侧选好开始和结束日期' : '这个组件的时间范围没有设置好'
})
</script>

<template>
  <div class="mw" :style="{ minHeight: item.height + 'px' }">
    <div v-if="!body" class="empty-box mw-center" :style="{ height: item.height + 'px' }">{{ placeholder }}</div>

    <div v-else-if="error" class="mw-err" :style="{ minHeight: item.height + 'px' }">
      <AlertTriangle />
      <div class="mw-err-text">{{ error }}</div>
      <button class="btn btn-sm no-print" @click.stop="reloadMetric(item.id)"><RefreshCw /> 重试</button>
    </div>

    <div v-else-if="!view" class="skeleton" :style="{ height: item.height + 'px' }" aria-label="取数中" />

    <template v-else>
      <div class="mw-body" :class="{ dim: loading }">
        <div v-if="empty" class="empty-box mw-center" :style="{ height: bodyH + 'px' }">{{ view.kind === 'empty' ? view.message : '这段时间没有数据' }}</div>
        <ChartView v-else-if="chart" :chart="chart" :type="resultCtx?.ct" :height="bodyH" />
        <DataTable v-else-if="table" :columns="table.columns" :rows="table.rows" :max-height="bodyH" :masked="result?.masked" />
        <PivotTable v-else-if="view.kind === 'pivot'" :model="view.pivot" :max-height="bodyH" />
        <LoaderCircle v-if="loading" class="spin mw-spin" aria-label="取数中" />
      </div>
      <div class="mw-foot">
        <span v-if="rangeShown" class="mw-meta tnum" title="这份数据的时间范围"><CalendarRange />{{ rangeShown }}</span>
        <span v-if="result?.dataLabel" class="mw-meta ellipsis" :title="'数据：' + result.dataLabel"><Database />{{ result.dataLabel }}</span>
        <span v-if="notes.length" class="mw-note ellipsis" :title="notes.join('\n')"><AlertTriangle />{{ notes[0] }}{{ notes.length > 1 ? `（另有 ${notes.length - 1} 条）` : '' }}</span>
      </div>
    </template>
  </div>
</template>

<style scoped>
.mw { min-width: 0; display: flex; flex-direction: column; }
.mw-center { display: flex; align-items: center; justify-content: center; line-height: 1.6; }
.mw-body { position: relative; min-width: 0; transition: opacity .15s; }
.mw-body.dim { opacity: .55; }
.mw-spin { position: absolute; top: 8px; right: 8px; width: 16px; height: 16px; color: var(--text-3); }
.mw-foot { display: flex; align-items: center; gap: 12px; height: 22px; margin-top: 4px; font-size: calc(var(--fs) - 1.5px); color: var(--text-4); min-width: 0; }
.mw-meta, .mw-note { display: inline-flex; align-items: center; gap: 4px; min-width: 0; }
.mw-meta { flex-shrink: 0; max-width: 45%; }
.mw-meta svg, .mw-note svg { width: 12px; height: 12px; flex-shrink: 0; }
.mw-note { color: var(--orange-text); flex: 1; }
.mw-err { display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 8px; padding: 16px; border: 1px dashed var(--border-strong); border-radius: var(--radius-md); background: var(--bg-muted); color: var(--text-3); text-align: center; }
.mw-err > svg { width: 20px; height: 20px; color: var(--orange-text); }
.mw-err-text { max-width: 560px; line-height: 1.6; font-size: calc(var(--fs) - 0.5px); overflow-wrap: anywhere; }
</style>
