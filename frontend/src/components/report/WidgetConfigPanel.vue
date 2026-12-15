<script setup lang="ts">
/**
 * 报表搭建的右侧面板：对选中的组件做干预。
 * 基本（标题、说明、所在 Tab、宽高）→ 按类型的展示设置（图表类型含趋势卡 / 漏斗 / 排行榜、系列、排序、Top N；表格的列与行数；
 * 指标卡的取舍；文本内容；章节的层级）→ 数据展示（数据标签、最大最小值）→ 过滤器 → 数据来源（来源问题、SQL、重新取数）。
 * 所有改动只影响这张报表里的展示，点「完成」才保存。
 */
import { computed, ref, watch } from 'vue'
import { ArrowDown, ArrowUp, ChevronRight, Copy, CopyPlus, ExternalLink, LoaderCircle, RefreshCw, Trash2, X } from 'lucide-vue-next'
import Select from '@/components/ui/Select.vue'
import Switch from '@/components/ui/Switch.vue'
import { canRefresh as favCanRefresh, favType } from '@/api/favorite'
import {
  HEIGHTS, MAX_HEIGHT, MIN_HEIGHT, MIN_SPAN, SPANS, fieldsOf, fitsChartType, isMetricChartType, metricRangeLabel, metricTitle, normQuery,
  type FilterCond, type MetricChartType, type ReportItem, type ReportTab, type WidgetOptions,
} from '@/api/report'
import { HTML_TYPES, TYPE_LABEL } from '@/components/chart/chartOptions'
import FilterEditor from './FilterEditor.vue'
import MetricBuilder from './MetricBuilder.vue'
import { metricRuns, reloadMetric } from './metricStore'
import { ago, copyText, fmtTime } from '@/utils/format'

const props = defineProps<{
  item: ReportItem
  refreshing?: boolean
  tabs?: ReportTab[]
  /** 报表筛选器正在决定这个指标图表的时间范围时的说明 */
  rangeNote?: string
}>()
const emit = defineEmits<{
  change: [patch: Partial<ReportItem>]
  refresh: []
  duplicate: []
  remove: []
  close: []
}>()

const fav = computed(() => props.item.favorite)
const payload = computed<any>(() => fav.value?.payload || {})
const kind = computed(() => (props.item.type === 'favorite' ? fav.value?.itemType || '' : props.item.type))
const kindLabel = computed(() => {
  const t = props.item.type
  if (t === 'text') return '文本'
  if (t === 'kpi') return '指标卡'
  if (t === 'section') return '章节'
  if (t === 'metric') return '指标图表'
  return favType(fav.value?.itemType).label
})
const kindTag = computed(() => (props.item.type === 'favorite' ? favType(fav.value?.itemType).tag : props.item.type === 'metric' ? 'tag-blue' : 'tag-purple'))
const opts = computed<WidgetOptions>(() => props.item.options || {})

// ---------------- 指标图表 ----------------
const isMetric = computed(() => props.item.type === 'metric')
const mct = computed<MetricChartType>(() => (isMetricChartType(props.item.chartType) ? props.item.chartType : 'bar'))
const mq = computed(() => normQuery(opts.value.query || {}))
const mTitle = computed(() => metricTitle(mq.value))
/** 最近一次取数的结果（时间范围、SQL） */
const run = computed(() => metricRuns.get(props.item.id) || null)
const defaultTitle = computed(() => (isMetric.value ? mTitle.value : fav.value?.title || ''))

function set(patch: Partial<ReportItem>) {
  emit('change', patch)
}
function setOpt(patch: Partial<WidgetOptions>) {
  emit('change', { options: { ...opts.value, ...patch } })
}
function clamp(v: any, lo: number, hi: number, fallback: number) {
  const n = Math.round(Number(v))
  return isFinite(n) ? Math.max(lo, Math.min(hi, n)) : fallback
}

// ---------------- 图表 ----------------
const chart = computed(() => payload.value.chart)
const curType = computed(() => props.item.chartType || payload.value.chart_type || chart.value?.type || 'line')
const chartTypes = computed<string[]>(() => {
  const c = chart.value
  if (!c) return []
  const base = [...new Set([...(c.alt_types?.length ? c.alt_types : [c.type || 'line']), 'table'])]
  // 报表里才有的展示形式：数据合适才给（趋势卡要按时间、漏斗要至少两层、排行榜要按类别）
  const extra = ['trend', 'funnel', 'rank'].filter((t) => fitsChartType(c, t) || curType.value === t)
  return [...base, ...extra]
})
const TYPE_HINT: Record<string, string> = {
  trend: '每个系列一张卡：最近一期的值、环比 / 同比和迷你趋势线',
  funnel: '按顺序逐层画，右边是每一步的转化率',
  rank: '按数值排名，前三名带皇冠',
}
function pickType(t: string) {
  // 排行榜默认按数值从高到低
  if (t === 'rank' && !opts.value.sort) emit('change', { chartType: t, options: { ...opts.value, sort: 'desc' } })
  else emit('change', { chartType: t })
}
const special = computed(() => HTML_TYPES.has(curType.value))
/** 数据标签、最大最小值只对 ECharts 画的图有意义 */
const canLabel = computed(() => !special.value && curType.value !== 'table')
const canExtremes = computed(() => curType.value === 'line' || curType.value === 'bar')

// ---------------- 所在 Tab ----------------
const tabOptions = computed(() => (props.tabs || []).map((t) => ({ label: t.title || '未命名', value: t.id })))
const curTab = computed(() => {
  const ts = props.tabs || []
  return ts.some((t) => t.id === props.item.tab) ? props.item.tab : ts[0]?.id
})

// ---------------- 章节 ----------------
const level = computed(() => (opts.value.level === 2 ? 2 : 1))
function setLevel(l: 1 | 2) {
  emit('change', { options: { ...opts.value, level: l } })
}

// ---------------- 过滤器 ----------------
const fields = computed(() => fieldsOf(props.item))
function setFilters(list: FilterCond[]) {
  setOpt({ filters: list })
}
const seriesNames = computed<string[]>(() => (chart.value?.series || []).map((s: any) => s.name))
function seriesShown(name: string) {
  return !(opts.value.hiddenSeries || []).includes(name)
}
function toggleSeries(name: string) {
  const hidden = new Set(opts.value.hiddenSeries || [])
  if (hidden.has(name)) hidden.delete(name)
  else if (seriesNames.value.length - hidden.size > 1) hidden.add(name) // 至少留一个系列
  setOpt({ hiddenSeries: [...hidden] })
}
const SORTS = [
  { label: '查询返回的顺序', value: 'none' },
  { label: '数值从高到低', value: 'desc' },
  { label: '数值从低到高', value: 'asc' },
  { label: '按名称', value: 'name' },
]
const LABELS = [
  { label: '自动', value: 'auto' },
  { label: '显示', value: 'on' },
  { label: '隐藏', value: 'off' },
]

// ---------------- 表格 ----------------
const allCols = computed<{ name: string; label: string }[]>(() => (payload.value.table?.columns || []).map((c: any) => ({ name: c.name, label: c.label || c.name })))
/** 当前列顺序：选中的列在前（按用户排的顺序），没选的跟在后面 */
const colOrder = computed(() => {
  const picked = opts.value.columns && opts.value.columns.length ? opts.value.columns : allCols.value.map((c) => c.name)
  const byName = new Map(allCols.value.map((c) => [c.name, c] as [string, { name: string; label: string }]))
  const on = picked.filter((n) => byName.has(n)).map((n) => ({ ...(byName.get(n) as any), on: true }))
  const off = allCols.value.filter((c) => !picked.includes(c.name)).map((c) => ({ ...c, on: false }))
  return [...on, ...off] as { name: string; label: string; on: boolean }[]
})
function saveCols(list: { name: string; on: boolean }[]) {
  const picked = list.filter((c) => c.on).map((c) => c.name)
  if (!picked.length) return // 至少留一列
  const same = picked.length === allCols.value.length && picked.every((n, i) => n === allCols.value[i].name)
  setOpt({ columns: same ? [] : picked })
}
function toggleCol(name: string) {
  saveCols(colOrder.value.map((c) => (c.name === name ? { ...c, on: !c.on } : c)))
}
function moveCol(i: number, d: number) {
  const list = colOrder.value.filter((c) => c.on)
  const j = i + d
  if (j < 0 || j >= list.length) return
  const t = list[i]
  list[i] = list[j]
  list[j] = t
  saveCols(list)
}

// ---------------- 指标卡 ----------------
const allKpis = computed<any[]>(() => payload.value.kpis || [])
/** 每个关键数字的标识：有 key 用 key（刷新后顺序变了也不会错位），旧数据用下标 */
const kpiIds = computed<(string | number)[]>(() => allKpis.value.map((k, i) => (typeof k?.key === 'string' && k.key ? k.key : i)))
function kpiShown(i: number) {
  const pick = opts.value.kpis
  return !pick || !pick.length || pick.includes(kpiIds.value[i]) || pick.includes(i)
}
function toggleKpi(i: number) {
  const shown = allKpis.value.map((_, k) => kpiShown(k))
  if (shown[i] && shown.filter(Boolean).length <= 1) return // 至少留一个
  shown[i] = !shown[i]
  setOpt({ kpis: shown.every(Boolean) ? [] : kpiIds.value.filter((_, k) => shown[k]) })
}

// ---------------- 数据来源 ----------------
const steps = computed<any[]>(() => payload.value.sql_steps || [])
const canRefresh = computed(() => props.item.type !== 'text' && favCanRefresh(fav.value))
const sqlOpen = ref(false)
watch(() => props.item.id, () => { sqlOpen.value = false })
</script>

<template>
  <aside class="cfg" aria-label="组件设置">
    <header class="cfg-head">
      <span class="tag" :class="kindTag">{{ kindLabel }}</span>
      <span class="bold ellipsis" style="flex: 1">{{ item.title || defaultTitle || (item.type === 'text' ? '文本' : isMetric ? '指标图表' : '组件') }}</span>
      <button class="icon-btn sm" title="收起设置面板" @click="emit('close')"><X /></button>
    </header>

    <div class="cfg-body">
      <!-- 章节 -->
      <section v-if="item.type === 'section'">
        <h4>章节</h4>
        <div class="field">
          <label>层级</label>
          <div class="chips">
            <button :class="{ active: level === 1 }" @click="setLevel(1)">一级章节</button>
            <button :class="{ active: level === 2 }" @click="setLevel(2)">二级小节</button>
          </div>
        </div>
        <div class="field">
          <label>标题</label>
          <input class="input input-sm" :value="item.title || ''" maxlength="128" placeholder="例如：整体概况" @input="set({ title: ($event.target as HTMLInputElement).value })" />
        </div>
        <div class="field">
          <label>说明</label>
          <input class="input input-sm" :value="item.desc || ''" maxlength="200" placeholder="一句话说明这一章看什么（可选）" @input="set({ desc: ($event.target as HTMLInputElement).value })" />
        </div>
        <div v-if="tabOptions.length >= 2" class="field">
          <label>所在 Tab 页</label>
          <Select :model-value="curTab" :options="tabOptions" size="sm" label="所在 Tab 页" @update:model-value="(v: any) => set({ tab: String(v) })" />
        </div>
        <span class="hint">章节会出现在报表顶部的「报表层级目录」里，编号按顺序自动生成：一级章节 01、02…，二级小节 1.1、1.2…</span>
      </section>

      <!-- 基本 -->
      <section v-else>
        <h4>基本</h4>
        <div class="field">
          <label>标题</label>
          <input
            class="input input-sm" :value="item.title || ''" maxlength="128" :placeholder="defaultTitle || (isMetric ? '不填则显示指标名' : '不填则不显示')"
            @input="set({ title: ($event.target as HTMLInputElement).value })"
          />
        </div>
        <div class="field">
          <label>说明</label>
          <input class="input input-sm" :value="item.desc || ''" maxlength="200" placeholder="显示在标题下面的一行小字" @input="set({ desc: ($event.target as HTMLInputElement).value })" />
        </div>
        <div v-if="tabOptions.length >= 2" class="field">
          <label>所在 Tab 页</label>
          <Select :model-value="curTab" :options="tabOptions" size="sm" label="所在 Tab 页" @update:model-value="(v: any) => set({ tab: String(v) })" />
        </div>
        <div class="cfg-row">
          <span>显示标题栏</span>
          <Switch :model-value="!item.hideHeader" label="显示标题栏" @update:model-value="(v: boolean) => set({ hideHeader: !v })" />
        </div>
        <div class="field">
          <label>宽度 <span class="tiny faint">{{ item.span }} / 12 列</span></label>
          <div class="row">
            <input class="range" type="range" :min="MIN_SPAN" max="12" step="1" :value="item.span" aria-label="宽度（列）" @input="set({ span: clamp(($event.target as HTMLInputElement).value, MIN_SPAN, 12, 6) })" />
          </div>
          <div class="chips">
            <button v-for="s in SPANS" :key="s" :class="{ active: item.span === s }" @click="set({ span: s })">{{ s === 12 ? '整行' : s === 6 ? '半行' : s === 4 ? '1/3' : s === 3 ? '1/4' : '2/3' }}</button>
          </div>
        </div>
        <div class="field">
          <label>高度 <span class="tiny faint">px</span></label>
          <div class="row">
            <input class="input input-sm" type="number" :min="MIN_HEIGHT" :max="MAX_HEIGHT" step="10" :value="item.height" style="width: 92px" aria-label="高度（像素）" @change="set({ height: clamp(($event.target as HTMLInputElement).value, MIN_HEIGHT, MAX_HEIGHT, 300) })" />
            <div class="chips" style="margin: 0">
              <button v-for="h in HEIGHTS" :key="h.value" :class="{ active: item.height === h.value }" @click="set({ height: h.value })">{{ h.label }}</button>
            </div>
          </div>
        </div>
      </section>

      <!-- 指标图表：展示形式、拖指标和维度、时间范围 -->
      <section v-if="isMetric">
        <h4>指标和维度</h4>
        <MetricBuilder :item="item" @change="(p: Partial<ReportItem>) => emit('change', p)" />
      </section>

      <!-- 指标图表的展示设置 -->
      <section v-if="isMetric && mct !== 'pivot'">
        <h4>数据展示</h4>
        <template v-if="mct !== 'detail'">
          <div v-if="mct !== 'pie'" class="field">
            <label>排序</label>
            <Select :model-value="opts.sort || 'none'" :options="SORTS" size="sm" label="排序" @update:model-value="(v: any) => setOpt({ sort: v })" />
            <span class="hint">「查询返回的顺序」：类别轴是日期时按时间，其余按第一个指标从大到小。</span>
          </div>
          <div v-if="mct === 'bar'" class="field">
            <label>只看前 N 项 <span class="tiny faint">0 = 全部</span></label>
            <input class="input input-sm" type="number" min="0" max="200" :value="opts.topN || 0" style="width: 92px" aria-label="只看前 N 项" @change="setOpt({ topN: clamp(($event.target as HTMLInputElement).value, 0, 200, 0) })" />
          </div>
          <div class="field">
            <label>数据标签</label>
            <div class="chips">
              <button v-for="l in LABELS" :key="l.value" :class="{ active: (opts.labels || 'auto') === l.value }" @click="setOpt({ labels: l.value as any })">{{ l.label }}</button>
            </div>
          </div>
          <div v-if="mct !== 'pie'" class="cfg-row">
            <span>标出最大值和最小值</span>
            <Switch :model-value="!!opts.extremes" label="标出最大值和最小值" @update:model-value="(v: boolean) => setOpt({ extremes: v })" />
          </div>
        </template>
        <div v-else class="field">
          <label>最多显示行数 <span class="tiny faint">0 = 全部（最多 2000）</span></label>
          <input class="input input-sm" type="number" min="0" max="1000" :value="opts.rows || 0" style="width: 92px" aria-label="最多显示行数" @change="setOpt({ rows: clamp(($event.target as HTMLInputElement).value, 0, 1000, 0) })" />
        </div>
      </section>

      <!-- 图表 -->
      <section v-if="kind === 'chart' && chart">
        <h4>图表</h4>
        <div class="field">
          <label>类型</label>
          <div class="chips">
            <button v-for="t in chartTypes" :key="t" :class="{ active: curType === t, special: HTML_TYPES.has(t) }" :title="TYPE_HINT[t] || ''" @click="pickType(t)">{{ TYPE_LABEL[t] || t }}</button>
          </div>
          <span v-if="TYPE_HINT[curType]" class="hint">{{ TYPE_HINT[curType] }}。</span>
        </div>
        <div v-if="seriesNames.length > 1" class="field">
          <label>显示的系列</label>
          <label v-for="n in seriesNames" :key="n" class="check cfg-check">
            <input type="checkbox" :checked="seriesShown(n)" @change="toggleSeries(n)" /> <span class="ellipsis">{{ n }}</span>
          </label>
        </div>
        <div v-if="curType !== 'trend'" class="field">
          <label>排序</label>
          <Select :model-value="opts.sort || 'none'" :options="SORTS" size="sm" label="排序" @update:model-value="(v: any) => setOpt({ sort: v })" />
          <span class="hint">多个系列时按第一个显示的系列排序。</span>
        </div>
        <div v-if="curType !== 'trend'" class="field">
          <label>只看前 N 项 <span class="tiny faint">0 = 全部</span></label>
          <div class="row">
            <input class="input input-sm" type="number" min="0" max="200" :value="opts.topN || 0" style="width: 92px" aria-label="只看前 N 项" @change="setOpt({ topN: clamp(($event.target as HTMLInputElement).value, 0, 200, 0) })" />
            <label class="check small" :class="{ dim: !(opts.topN && opts.topN > 0) }" title="把前 N 以外的项加总成一项「其他」。只适合可以相加的数量（订单数、金额），比率、去重人数不要合并。">
              <input type="checkbox" aria-label="其余合并为「其他」" :checked="!!opts.foldOther" :disabled="!(opts.topN && opts.topN > 0)" @change="setOpt({ foldOther: ($event.target as HTMLInputElement).checked })" /> 其余合并为「其他」
            </label>
          </div>
        </div>
      </section>

      <!-- 数据展示 -->
      <section v-if="kind === 'chart' && chart && canLabel">
        <h4>数据展示</h4>
        <div class="field">
          <label>数据标签</label>
          <div class="chips">
            <button v-for="l in LABELS" :key="l.value" :class="{ active: (opts.labels || 'auto') === l.value }" @click="setOpt({ labels: l.value as any })">{{ l.label }}</button>
          </div>
          <span class="hint">显示：每个点 / 每根柱都标数值（太挤的会自动隐藏）；自动：只标关键的几个。</span>
        </div>
        <div v-if="canExtremes" class="cfg-row">
          <span>标出最大值和最小值</span>
          <Switch :model-value="!!opts.extremes" label="标出最大值和最小值" @update:model-value="(v: boolean) => setOpt({ extremes: v })" />
        </div>
      </section>

      <!-- 表格 -->
      <section v-else-if="kind === 'table' && allCols.length">
        <h4>表格</h4>
        <div class="field">
          <label>显示的列 <span class="tiny faint">勾选并用箭头调整顺序</span></label>
          <div class="col-list">
            <div v-for="(c, i) in colOrder" :key="c.name" class="col-row" :class="{ off: !c.on }">
              <label class="check" style="flex: 1; min-width: 0">
                <input type="checkbox" :checked="c.on" @change="toggleCol(c.name)" /> <span class="ellipsis" :title="c.name">{{ c.label }}</span>
              </label>
              <template v-if="c.on">
                <button class="icon-btn sm" title="上移" :disabled="i === 0" @click="moveCol(i, -1)"><ArrowUp /></button>
                <button class="icon-btn sm" title="下移" :disabled="i === colOrder.filter((x) => x.on).length - 1" @click="moveCol(i, 1)"><ArrowDown /></button>
              </template>
            </div>
          </div>
        </div>
        <div class="field">
          <label>最多显示行数 <span class="tiny faint">0 = 快照里的全部（最多 200）</span></label>
          <input class="input input-sm" type="number" min="0" max="1000" :value="opts.rows || 0" style="width: 92px" aria-label="最多显示行数" @change="setOpt({ rows: clamp(($event.target as HTMLInputElement).value, 0, 1000, 0) })" />
        </div>
      </section>

      <!-- 指标卡 -->
      <section v-else-if="item.type === 'kpi'">
        <h4>指标卡</h4>
        <div class="field">
          <label>显示哪些数字</label>
          <label v-for="(k, i) in allKpis" :key="i" class="check cfg-check">
            <input type="checkbox" :checked="kpiShown(i)" @change="toggleKpi(i)" />
            <span class="ellipsis">{{ k.label }}<span class="faint">　{{ k.value }}{{ k.unit || '' }}</span></span>
          </label>
          <span v-if="!allKpis.length" class="hint">这条收藏里没有关键数字。指标类问题的图表收藏会带上合计、环比、峰值、谷值。</span>
        </div>
      </section>

      <!-- 文本 -->
      <section v-else-if="item.type === 'text'">
        <h4>内容</h4>
        <div class="field">
          <textarea class="textarea" rows="10" :value="opts.text || ''" placeholder="支持 Markdown：## 标题、**加粗**、- 列表" aria-label="文本内容" @input="setOpt({ text: ($event.target as HTMLTextAreaElement).value })" />
          <span class="hint">用来写小标题、结论、口径备注。高度不够时会自动撑开。</span>
        </div>
      </section>

      <!-- 过滤器 -->
      <section v-if="item.type === 'favorite' && ((kind === 'chart' && chart) || (kind === 'table' && allCols.length))">
        <h4>过滤器</h4>
        <FilterEditor :model-value="opts.filters || []" :fields="fields" @update:model-value="setFilters" />
        <span class="hint" style="margin-top: 6px">只看满足所有条件的数据。作用在数据快照上，不改收藏和 SQL，重新取数后照样生效。</span>
      </section>
      <section v-else-if="isMetric && fields.length">
        <h4>过滤器</h4>
        <FilterEditor :model-value="opts.filters || []" :fields="fields" @update:model-value="setFilters" />
        <span class="hint" style="margin-top: 6px">只看满足所有条件的数据。维度上的条件直接放进查询（例如「优先级 等于 加急」）；指标上的条件在查询结果上过滤。</span>
      </section>

      <!-- 指标图表的数据来源 -->
      <section v-if="isMetric">
        <h4>数据来源</h4>
        <dl class="src">
          <div v-if="rangeNote"><dt>时间范围</dt><dd>{{ rangeNote }}<span class="faint">　组件自己设的是{{ metricRangeLabel(mq.range) }}，清除筛选后恢复</span></dd></div>
          <div v-else><dt>时间范围</dt><dd>{{ metricRangeLabel(mq.range) }}<span v-if="mq.range.mode === 'recent' && run?.result?.range?.start" class="faint tnum">　{{ run.result.range.start }} ~ {{ run.result.range.end }}</span></dd></div>
          <div v-if="run?.result?.dataLabel"><dt>数据</dt><dd>{{ run.result.dataLabel }}</dd></div>
          <div><dt>取数</dt><dd>每次打开报表时以查看人的身份现查，经过数据过滤 Harness（行权限、脱敏和问数一样）<span v-if="run" class="faint">　{{ ago(new Date(run.at).toISOString()) }}取过</span></dd></div>
        </dl>
        <div class="row wrap" style="margin-top: 8px">
          <button class="btn btn-sm" :disabled="!mq.metrics.length" title="按现在的设置重新查一次" @click="reloadMetric(item.id)"><RefreshCw /> 重新取数</button>
        </div>
        <p v-if="run?.error" class="hint" style="margin-top: 8px; color: var(--red-text)">{{ run.error }}</p>
        <template v-if="run?.result?.sqls?.length">
          <button class="link-btn small" style="margin-top: 10px" :aria-expanded="sqlOpen" @click="sqlOpen = !sqlOpen">
            <ChevronRight class="chev" :class="{ open: sqlOpen }" /> 查看 SQL（{{ run.result.sqls.length }} 条）
          </button>
          <template v-if="sqlOpen">
            <div v-for="(s, i) in run.result.sqls" :key="i" class="sql">
              <div class="row"><span class="small bold ellipsis" style="flex: 1">{{ run.result.sqls.length === run.result.metrics.length ? run.result.metrics[i].name : '第 ' + (i + 1) + ' 条' }}</span><button class="icon-btn sm" title="复制 SQL" @click="copyText(s, 'SQL 已复制')"><Copy /></button></div>
              <pre class="code-soft">{{ s }}</pre>
            </div>
          </template>
        </template>
      </section>

      <!-- 数据来源 -->
      <section v-if="item.type !== 'text' && item.type !== 'section' && fav">
        <h4>数据来源</h4>
        <dl class="src">
          <div v-if="payload.question"><dt>来源问题</dt><dd>{{ payload.question }}</dd></div>
          <div v-if="payload.time_range?.start"><dt>时间范围</dt><dd>{{ payload.time_range.start }} ~ {{ payload.time_range.end }}<span class="faint">　在顶部「数据时间」里统一调整</span></dd></div>
          <div><dt>数据快照</dt><dd :title="fmtTime(payload.refreshed_at || fav.updatedAt || fav.createdAt)">{{ ago(payload.refreshed_at || fav.updatedAt || fav.createdAt) }}{{ payload.refreshed_at ? '重新取数' : '收藏' }}</dd></div>
        </dl>
        <div class="row wrap" style="margin-top: 8px">
          <button v-if="canRefresh" class="btn btn-sm" :disabled="refreshing" title="用保存的 SQL 重新查询（仍然经过数据过滤 Harness），会同时更新收藏夹里的这条收藏" @click="emit('refresh')">
            <LoaderCircle v-if="refreshing" class="spin" /><RefreshCw v-else /> 重新取数
          </button>
          <RouterLink v-if="fav.sessionId" class="btn btn-sm" :to="'/chat/' + fav.sessionId" style="text-decoration: none"><ExternalLink /> 原会话</RouterLink>
        </div>
        <p v-if="!canRefresh && (kind === 'chart' || kind === 'table')" class="hint" style="margin-top: 8px">这条收藏没有保存可重跑的 SQL，要更新数据请回到原会话重新提问，再收藏一次。</p>
        <p v-for="n in (payload.refresh_notes || [])" :key="n" class="hint" style="margin-top: 8px">{{ n }}</p>
        <template v-if="steps.length">
          <button class="link-btn small" style="margin-top: 10px" :aria-expanded="sqlOpen" @click="sqlOpen = !sqlOpen">
            <ChevronRight class="chev" :class="{ open: sqlOpen }" /> 查看 SQL（{{ steps.length }} 步）
          </button>
          <template v-if="sqlOpen">
            <div v-for="s in steps" :key="s.id" class="sql">
              <div class="row"><span class="small bold ellipsis" style="flex: 1">{{ s.title || s.id }}</span><button class="icon-btn sm" title="复制 SQL" @click="copyText(s.sql, 'SQL 已复制')"><Copy /></button></div>
              <p v-if="s.explain" class="hint">{{ s.explain }}</p>
              <pre class="code-soft">{{ s.sql }}</pre>
            </div>
          </template>
        </template>
      </section>

      <section>
        <div class="row">
          <button class="btn btn-sm" @click="emit('duplicate')"><CopyPlus /> 复制一份</button>
          <span class="spacer" />
          <button class="btn btn-sm btn-danger-ghost" @click="emit('remove')"><Trash2 /> 从报表移除</button>
        </div>
      </section>
    </div>
  </aside>
</template>

<style scoped>
.cfg { width: 316px; flex-shrink: 0; background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-lg); display: flex; flex-direction: column; min-height: 0; max-height: 100%; overflow: hidden; }
.cfg-head { display: flex; align-items: center; gap: 8px; padding: 10px 12px; border-bottom: 1px solid var(--divider); min-width: 0; }
.cfg-body { overflow-y: auto; padding: 4px 14px 14px; min-height: 0; }
section { padding: 12px 0; border-bottom: 1px solid var(--divider); }
section:last-child { border-bottom: none; padding-bottom: 0; }
h4 { font-size: calc(var(--fs) - 1px); color: var(--text-3); font-weight: 600; margin-bottom: 10px; }
.field { margin-bottom: 12px; }
.field:last-child { margin-bottom: 0; }
.field > label { font-size: calc(var(--fs) - 1px); font-weight: 500; }
.cfg-row { display: flex; align-items: center; justify-content: space-between; margin-bottom: 12px; font-size: calc(var(--fs) - 1px); color: var(--text-2); }
.range { flex: 1; accent-color: var(--primary); min-width: 0; }
.chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 2px; }
.chips button { border: 1px solid var(--border); background: var(--bg-elev); color: var(--text-2); border-radius: var(--radius-sm); height: 24px; padding: 0 9px; font-size: calc(var(--fs) - 1.5px); cursor: pointer; }
.chips button:hover { border-color: var(--border-strong); color: var(--text); }
.chips button.active { background: var(--primary-soft); border-color: transparent; color: var(--primary-text); font-weight: 600; }
.chips button.special:not(.active) { border-style: dashed; }
section > .hint { display: block; line-height: 1.6; }
.chips button:focus-visible { outline: none; box-shadow: var(--ring); }
.cfg-check { display: flex; align-items: center; gap: 6px; padding: 3px 0; font-weight: 400 !important; font-size: calc(var(--fs) - 0.5px) !important; color: var(--text) !important; min-width: 0; }
.check.dim { opacity: .5; }
.col-list { border: 1px solid var(--border); border-radius: var(--radius); max-height: 260px; overflow: auto; }
.col-row { display: flex; align-items: center; gap: 2px; padding: 3px 6px 3px 8px; border-bottom: 1px solid var(--divider); font-size: calc(var(--fs) - 0.5px); min-width: 0; }
.col-row:last-child { border-bottom: none; }
.col-row.off { color: var(--text-4); }
.src { margin: 0; display: flex; flex-direction: column; gap: 6px; font-size: calc(var(--fs) - 1px); }
.src > div { display: flex; gap: 10px; }
.src dt { color: var(--text-4); flex-shrink: 0; width: 56px; }
.src dd { margin: 0; color: var(--text-2); min-width: 0; overflow-wrap: anywhere; }
.chev { transition: transform .15s; }
.chev.open { transform: rotate(90deg); }
.sql { margin-top: 8px; }
.sql .code-soft { margin: 4px 0 0; max-height: 200px; white-space: pre; word-break: normal; }
</style>
