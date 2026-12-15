<script setup lang="ts">
/**
 * 报表里的一个组件的内容区。
 * 指标图表（type = metric）按设置现取数，见 MetricWidget。
 * 收藏类组件先把报表里的设置（过滤、系列显隐、排序、Top N、列选择等）和所在 Tab 页的筛选应用到快照上再渲染——只影响这张报表，不改收藏本身。
 */
import { computed } from 'vue'
import { X } from 'lucide-vue-next'
import FavoriteContent from '@/components/favorite/FavoriteContent.vue'
import KpiTiles from '@/components/chart/KpiTiles.vue'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import ReportSection from './ReportSection.vue'
import MetricWidget from './MetricWidget.vue'
import { applyChartOptions, applyTableOptions, pickKpis, type FilterCond, type MetricRange, type ReportItem, type WidgetOptions } from '@/api/report'
import type { Favorite } from '@/api/favorite'

const props = defineProps<{
  item: ReportItem
  editing?: boolean
  /** 所在 Tab 页的筛选（对含有这个字段的组件生效） */
  tabFilters?: FilterCond[]
  /** 绑定了这个组件的报表筛选器：已经换成这个组件里的字段 */
  reportConds?: FilterCond[]
  /** 报表筛选器给指标图表定的时间范围（绑定了「数据时间」时） */
  rangeOverride?: MetricRange | null
  /** 章节编号：01、1.1… */
  sectionNo?: string
}>()
const emit = defineEmits<{ 'update:chartType': [t: string]; remove: [] }>()

const fav = computed(() => props.item.favorite)

/** 展示形式对数据的要求：趋势卡按时间顺序，不排序、不截断；排行榜没设排序时按数值从高到低 */
function chartOpts(o: WidgetOptions | undefined): WidgetOptions | undefined {
  const ct = props.item.chartType
  if (ct === 'trend') return o ? { ...o, sort: undefined, topN: undefined, foldOther: undefined } : o
  if (ct === 'rank' && !o?.sort) return { ...(o || {}), sort: 'desc' }
  return o
}

/** Tab 页的筛选 + 报表筛选器：只对数据里有这个字段的组件起作用 */
const extra = computed(() => [...(props.tabFilters || []), ...(props.reportConds || [])])
const derived = computed<Favorite | null>(() => {
  const f = fav.value
  if (!f) return null
  const p = f.payload || ({} as any)
  const o = props.item.options
  if (f.itemType === 'chart' && p.chart) return { ...f, payload: { ...p, chart: applyChartOptions(p.chart, chartOpts(o), extra.value) } }
  if (f.itemType === 'table' && p.table) return { ...f, payload: { ...p, table: applyTableOptions(p.table, o, extra.value) } }
  return f
})

const allKpis = computed<any[]>(() => fav.value?.payload?.kpis || [])
const kpis = computed(() => pickKpis(allKpis.value, props.item.options?.kpis))
</script>

<template>
  <!-- 章节（报表层级目录的节点） -->
  <ReportSection v-if="item.type === 'section'" :item="item" :no="sectionNo || ''" :editing="editing" />

  <!-- 文本 -->
  <div v-else-if="item.type === 'text'" class="w-text" :style="{ minHeight: item.height + 'px' }">
    <MarkdownView v-if="(item.options?.text || '').trim()" :source="item.options?.text" />
    <div v-else class="empty-box">空的文本组件{{ editing ? '：在右侧面板里填写内容' : '' }}</div>
  </div>

  <!-- 指标图表：拖指标管理里的指标和维度搭的，现取数 -->
  <MetricWidget
    v-else-if="item.type === 'metric'" :item="item" :editing="editing" :tab-filters="tabFilters" :report-conds="reportConds" :range-override="rangeOverride"
  />

  <!-- 引用的收藏已被删除 -->
  <div v-else-if="!fav" class="empty-box">
    <div>这个组件引用的收藏已被删除，无法显示。</div>
    <button class="btn btn-sm no-print" style="margin-top: 10px" @click="emit('remove')"><X /> 从报表移除</button>
  </div>

  <!-- 指标卡 -->
  <div v-else-if="item.type === 'kpi'" :style="{ minHeight: item.height + 'px' }">
    <KpiTiles v-if="kpis.length" :kpis="kpis" flat />
    <div v-else-if="allKpis.length" class="empty-box">选中的关键数字在当前数据里没有{{ editing ? '，可以在右侧重新勾选' : '' }}</div>
    <div v-else class="empty-box">这条收藏里没有关键数字{{ editing ? '，可以换一条指标类的收藏' : '' }}</div>
  </div>

  <!-- 图表 / 表格 / SQL / 分析 / 总结 -->
  <FavoriteContent
    v-else-if="derived" :favorite="derived" :height="item.height" :chart-type="item.chartType"
    @update:chartType="(t: string) => emit('update:chartType', t)"
  />
</template>

<style scoped>
.w-text { min-width: 0; overflow-wrap: anywhere; }
</style>
