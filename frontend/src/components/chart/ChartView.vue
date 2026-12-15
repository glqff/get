<script setup lang="ts">
/**
 * 图表视图：props.chart 为回合结果里的 chart 描述（见 docs/dev-contracts.md §3.3）。
 * switchable=true 时在右上角显示类型切换（alt_types + 表格）；每张图都有表格视图。
 * 报表里还能用指标趋势卡 / 漏斗图 / 排行榜（type = trend / funnel / rank），这几种用 HTML 画，不走 ECharts。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, shallowRef, watch } from 'vue'
import * as echarts from 'echarts/core'
import { BarChart, LineChart, PieChart } from 'echarts/charts'
import { AriaComponent, GridComponent, LegendComponent, MarkLineComponent, MarkPointComponent, TooltipComponent } from 'echarts/components'
import { CanvasRenderer } from 'echarts/renderers'
import { buildOption, HTML_TYPES, toTable, TYPE_LABEL, type ChartSpec, type Tokens } from './chartOptions'
import DataTable from './DataTable.vue'
import FunnelView from './FunnelView.vue'
import RankList from './RankList.vue'
import TrendCards from './TrendCards.vue'
import { cssVar, themeVersion } from '@/stores/ui'

echarts.use([BarChart, LineChart, PieChart, GridComponent, LegendComponent, TooltipComponent, MarkLineComponent, MarkPointComponent, AriaComponent, CanvasRenderer])

const props = withDefaults(defineProps<{
  chart: ChartSpec
  /** 覆盖图表类型：line / bar / pie / pareto / table；报表里还有 trend / funnel / rank */
  type?: string
  height?: number
  switchable?: boolean
  showTitle?: boolean
}>(), { height: 300, switchable: false, showTitle: false })
const emit = defineEmits<{ 'update:type': [t: string] }>()

const host = ref<HTMLElement | null>(null)
const inst = shallowRef<echarts.ECharts | null>(null)
const local = ref(props.type || props.chart?.type || 'line')
const current = computed(() => (tableOnly.value ? 'table' : props.type || local.value))
const types = computed(() => {
  const alts = props.chart?.alt_types?.length ? props.chart.alt_types : [props.chart?.type || 'line']
  // 报表里选了趋势卡 / 漏斗 / 排行榜时，切换里也要有它，才切得回来
  const special = props.type && HTML_TYPES.has(props.type) ? [props.type] : []
  return [...new Set([...special, ...alts, 'table'])]
})
// 只有表格的结果（二次编辑后分组超过 2 个）：categories 为空，但 raw 里有完整数据
const tableOnly = computed(() => !props.chart?.categories?.length && !!props.chart?.raw?.columns?.length)
const empty = computed(() => !tableOnly.value && (!props.chart?.categories?.length || !props.chart?.series?.length))
const table = computed(() => toTable(props.chart))

function tokens(): Tokens {
  const el = host.value || document.documentElement
  return {
    surface: cssVar('--bg-elev', el) || '#ffffff',
    text: cssVar('--text', el),
    text2: cssVar('--text-2', el),
    muted: cssVar('--viz-muted', el),
    grid: cssVar('--viz-grid', el),
    axis: cssVar('--viz-axis', el),
    // 图表文字始终用无衬线字体，即使界面选了衬线体
    font: cssVar('--font-sans', el) || 'system-ui, sans-serif',
    series: [1, 2, 3, 4, 5, 6, 7, 8].map((i) => cssVar('--viz-' + i, el)),
    // 报表美化样式会在报表容器上设 --viz-single（报表主色），其他地方没有这个变量
    single: cssVar('--viz-single', el) || undefined,
  }
}

function render() {
  if (empty.value || current.value === 'table' || HTML_TYPES.has(current.value)) {
    inst.value?.dispose()
    inst.value = null
    return
  }
  if (!host.value) return
  if (!inst.value) inst.value = echarts.init(host.value)
  inst.value.setOption(buildOption(props.chart, current.value, tokens()), true)
}

function pick(t: string) {
  local.value = t
  emit('update:type', t)
}

let ro: ResizeObserver | null = null
onMounted(() => {
  render()
  ro = new ResizeObserver(() => inst.value?.resize())
  if (host.value) ro.observe(host.value)
})
onBeforeUnmount(() => {
  ro?.disconnect()
  inst.value?.dispose()
})
watch(() => [props.chart, current.value, themeVersion.value], async () => {
  await nextTick()
  render()
  if (host.value && ro) ro.observe(host.value)
}, { deep: true })
watch(() => props.chart?.type, (t) => { if (!props.type && t) local.value = t })
</script>

<template>
  <div class="chart-view">
    <div v-if="showTitle || switchable" class="chart-head">
      <div class="chart-title ellipsis">{{ showTitle ? chart.title : '' }}</div>
      <div v-if="switchable && types.length > 1" class="segmented" role="tablist" aria-label="图表类型">
        <button v-for="t in types" :key="t" :class="{ active: current === t }" role="tab" :aria-selected="current === t" @click="pick(t)">{{ TYPE_LABEL[t] || t }}</button>
      </div>
    </div>
    <div v-if="empty" class="empty-box" :style="{ height: height + 'px', display: 'flex', alignItems: 'center', justifyContent: 'center' }">没有可绘制的数据</div>
    <DataTable v-else-if="current === 'table'" :columns="table.columns" :rows="table.rows" :max-height="height" />
    <TrendCards v-else-if="current === 'trend'" :chart="chart" :height="height" />
    <FunnelView v-else-if="current === 'funnel'" :chart="chart" :height="height" />
    <RankList v-else-if="current === 'rank'" :chart="chart" :height="height" />
    <div v-else ref="host" class="chart-host" :style="{ height: height + 'px' }" role="img" :aria-label="chart.title || '图表'" />
  </div>
</template>

<style scoped>
.chart-view { min-width: 0; }
.chart-head { display: flex; align-items: center; justify-content: space-between; gap: 10px; margin-bottom: 8px; min-height: 28px; }
.chart-title { font-weight: 600; color: var(--text-2); font-size: calc(var(--fs) - 0.5px); }
.chart-host { width: 100%; }
</style>
