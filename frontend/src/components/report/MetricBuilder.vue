<script setup lang="ts">
/**
 * 指标图表的搭建：选展示形式 → 把「指标库」里的指标、维度拖进对应的格子 → 选时间范围。
 * 规范（拖的时候就校验：能放的格子标绿，放不了的标红并写明原因；后端取数时再校验一遍）：
 *   1. 只能放派生指标和复合指标（原子指标、草稿、口径不完整的都不行）；
 *   2. 同一个组件里的指标必须是同一份数据：同一个数据源、同一组来源表；
 *   3. 维度必须是放进来的指标都有的（「日期」按各指标的时间字段，都能用）。
 * 格子里的指标、维度也能拖：换格子（满了就互换）、调整顺序。点指标库里的「+」也能放，键盘可以操作。
 */
import { computed, onMounted, ref } from 'vue'
import {
  BarChart3, CalendarDays, ChevronRight, Grid3x3, Hash, LineChart, LoaderCircle, Lock, PieChart, Plus, RefreshCw, Sigma, Table2, X,
} from 'lucide-vue-next'
import SearchInput from '@/components/ui/SearchInput.vue'
import Switch from '@/components/ui/Switch.vue'
import { toast } from '@/components/ui/toast'
import {
  DATE_DIM, METRIC_CHART_TYPES, METRIC_LIMITS, isMetricChartType, metricTypeLabel, normQuery,
  type DimRef, type MetricChartType, type MetricField, type MetricFields, type MetricQuery, type MetricRange, type MetricRef, type ReportItem,
} from '@/api/report'
import { loadMetricFields, metricDrag } from './metricStore'

const props = defineProps<{ item: ReportItem }>()
const emit = defineEmits<{ change: [patch: Partial<ReportItem>] }>()

const TYPE_ICON: Record<MetricChartType, any> = { bar: BarChart3, line: LineChart, pie: PieChart, detail: Table2, pivot: Grid3x3 }
const TYPE_NAME: Record<string, string> = { derived: '派生', composite: '复合', atomic: '原子' }

const ct = computed<MetricChartType>(() => (isMetricChartType(props.item.chartType) ? props.item.chartType : 'bar'))
const q = computed<MetricQuery>(() => normQuery(props.item.options?.query || {}))
const lim = computed(() => METRIC_LIMITS[ct.value])
function setQuery(next: MetricQuery, extra?: Partial<ReportItem>) {
  emit('change', { ...(extra || {}), options: { ...(props.item.options || {}), query: next } })
}

// ---------------- 指标库 ----------------
const fields = ref<MetricFields | null>(null)
const loadingFields = ref(false)
const fieldsError = ref('')
async function loadFields(force = false) {
  loadingFields.value = true
  fieldsError.value = ''
  try {
    fields.value = await loadMetricFields(force)
  } catch (e: any) {
    fieldsError.value = e?.message || '指标库加载失败'
  } finally {
    loadingFields.value = false
  }
}
onMounted(() => loadFields())
const byId = computed(() => new Map((fields.value?.metrics || []).map((m) => [m.id, m] as [number, MetricField])))

/** 放进来的指标（带上指标库里的信息；被删了 / 停用了的查不到） */
const placed = computed(() => q.value.metrics.map((ref) => ({ ref, info: byId.value.get(ref.id) || null })))
/** 组件的数据：以第一个查得到的指标为准 */
const anchor = computed(() => placed.value.find((p) => p.info)?.info || null)
/** 放进来的指标都有的维度（不含日期） */
const commonDims = computed<DimRef[]>(() => {
  const infos = placed.value.map((p) => p.info).filter((x): x is MetricField => !!x)
  if (!infos.length) return []
  let list = infos[0].dims
  for (const m of infos.slice(1)) {
    const own = new Set(m.dims.map((d) => d.field))
    list = list.filter((d) => own.has(d.field))
  }
  return list
})
const dateDim = computed<DimRef>(() => fields.value?.dateDim || { field: DATE_DIM, label: '日期' })
const placedDims = computed(() => [...q.value.dims, ...(q.value.colDims || [])])
const dimName = (d: DimRef) => d.label || (d.field === DATE_DIM ? '日期' : d.field)

// ---------------- 格子 ----------------
type WellKey = 'dims' | 'colDims' | 'metrics'
type DimWell = 'dims' | 'colDims'
interface Well { key: WellKey; label: string; max: number; hint: string }
const wells = computed<Well[]>(() => {
  const t = ct.value
  if (t === 'pie') {
    return [
      { key: 'dims', label: '扇区', max: 1, hint: '放 1 个维度，每个值一块扇区' },
      { key: 'metrics', label: '数值', max: 1, hint: '放 1 个指标' },
    ]
  }
  if (t === 'detail') {
    return [
      { key: 'dims', label: '维度列', max: 3, hint: '最多 3 个维度，一行一个维度组合' },
      { key: 'metrics', label: '指标列', max: 6, hint: '最多 6 个指标' },
    ]
  }
  if (t === 'pivot') {
    return [
      { key: 'dims', label: '行', max: 2, hint: '最多 2 个维度；两个时按第一个分组并带小计' },
      { key: 'colDims', label: '列', max: 1, hint: '1 个维度，每个值一组列' },
      { key: 'metrics', label: '数值', max: 6, hint: '最多 6 个指标' },
    ]
  }
  return [
    { key: 'dims', label: '类别轴', max: 1, hint: t === 'line' ? '放「日期」看走势' : '放 1 个维度，例如「日期」或某个分类' },
    { key: 'metrics', label: '数值', max: 6, hint: '最多 6 个指标，每个一个系列' },
    { key: 'colDims', label: '图例拆分', max: 1, hint: '只放 1 个指标时，可以再按一个维度拆成多个系列' },
  ]
})
const wellOf = (k: WellKey) => wells.value.find((w) => w.key === k)
const metricWell = computed(() => wellOf('metrics') as Well)
const itemsOf = (k: WellKey): (MetricRef | DimRef)[] => (k === 'metrics' ? q.value.metrics : k === 'dims' ? q.value.dims : q.value.colDims || [])
const splitBySeries = computed(() => (ct.value === 'bar' || ct.value === 'line') && (q.value.colDims || []).length > 0)

/** 这个指标现在能不能放进来；能放返回空串 */
function metricBlock(m: MetricField): string {
  if (!m.usable) return `「${m.name}」${m.reason || '不能放进报表'}`
  if (q.value.metrics.some((x) => x.id === m.id)) return `「${m.name}」已经放进来了`
  const a = anchor.value
  if (a && m.data !== a.data) return `「${m.name}」和「${a.name}」不是同一份数据（${m.dataLabel} / ${a.dataLabel}）：同一个组件里只能放同一数据源、同一来源表的指标`
  const own = new Set(m.dims.map((d) => d.field))
  const miss = placedDims.value.find((d) => d.field !== DATE_DIM && !own.has(d.field))
  if (miss) return `「${m.name}」没有维度「${dimName(miss)}」：组件里放了的维度必须所有指标都有`
  if (q.value.metrics.length >= lim.value.metrics) return ct.value === 'pie' ? '饼图只能放 1 个指标，先把现在的移掉' : `最多放 ${lim.value.metrics} 个指标`
  if (splitBySeries.value && q.value.metrics.length >= 1) {
    return `已经按「${dimName((q.value.colDims || [])[0])}」拆成多个系列，只能放 1 个指标；要放多个指标，先把「图例拆分」里的维度移掉`
  }
  return ''
}
/** 这个维度能不能放进格子 k；from 是从哪个格子拖来的（换格子 / 调顺序） */
function dimBlock(d: DimRef, k: WellKey, from?: DimWell): string {
  const w = wellOf(k)
  if (!w || k === 'metrics') return '这里放指标，维度放到维度的格子里'
  if (from === k) return ''
  if (!q.value.metrics.length) return '先放指标：维度必须是放进来的指标都有的'
  if (d.field !== DATE_DIM && !commonDims.value.some((x) => x.field === d.field)) return `不是所有指标都有维度「${dimName(d)}」：同一个组件里的维度必须是所有指标都有的`
  if (!from && placedDims.value.some((x) => x.field === d.field)) return `「${dimName(d)}」已经放进来了`
  // 从别的格子拖来、目标格子只能放一个：两个互换
  if (itemsOf(k).length >= w.max && !(from && w.max === 1)) return `「${w.label}」最多放 ${w.max} 个维度`
  if (k === 'colDims' && (ct.value === 'bar' || ct.value === 'line') && q.value.metrics.length > 1) return '放了多个指标时不能再按维度拆系列（每个指标已经是一个系列）'
  return ''
}

// ---------------- 放进来 / 拿出去 ----------------
function toRef(m: MetricField): MetricRef {
  return { id: m.id, name: m.name, ...(m.code ? { code: m.code } : {}), ...(m.unit ? { unit: m.unit } : {}), ...(m.type ? { type: m.type } : {}) }
}
function putMetric(id: number, at?: number) {
  const list = [...q.value.metrics]
  const from = list.findIndex((x) => x.id === id)
  let ref: MetricRef
  let pos = at ?? list.length
  if (from >= 0) {
    ref = list.splice(from, 1)[0]
    if (pos > from) pos--
  } else {
    const m = byId.value.get(id)
    if (!m) return
    const r = metricBlock(m)
    if (r) {
      toast.warning(r)
      return
    }
    ref = toRef(m)
  }
  list.splice(Math.min(pos, list.length), 0, ref)
  setQuery({ ...q.value, metrics: list })
}
function putDim(d: DimRef, k: DimWell, from?: DimWell, at?: number) {
  const r = dimBlock(d, k, from)
  if (r) {
    toast.warning(r)
    return
  }
  const dims = [...q.value.dims]
  const cols = [...(q.value.colDims || [])]
  const target = k === 'dims' ? dims : cols
  let pos = at ?? target.length
  if (from) {
    const src = from === 'dims' ? dims : cols
    const i = src.findIndex((x) => x.field === d.field)
    if (i >= 0) {
      src.splice(i, 1)
      if (from === k && pos > i) pos--
    }
    const w = wellOf(k) as Well
    if (from !== k && target.length >= w.max) {
      // 互换：目标格子里原来的那个回到拖出来的格子
      const old = target.splice(0, 1)[0]
      src.splice(i >= 0 ? i : src.length, 0, old)
      pos = 0
    }
  }
  target.splice(Math.min(pos, target.length), 0, { field: d.field, label: dimName(d) })
  setQuery({ ...q.value, dims, colDims: cols })
}
function removeAt(k: WellKey, i: number) {
  if (k === 'metrics') setQuery({ ...q.value, metrics: q.value.metrics.filter((_, j) => j !== i) })
  else if (k === 'dims') setQuery({ ...q.value, dims: q.value.dims.filter((_, j) => j !== i) })
  else setQuery({ ...q.value, colDims: (q.value.colDims || []).filter((_, j) => j !== i) })
}
/** 点「+」放维度：放进第一个放得下的维度格子 */
function addDim(d: DimRef) {
  const ks = wells.value.filter((w) => w.key !== 'metrics').map((w) => w.key as DimWell)
  const k = ks.find((x) => !dimBlock(d, x))
  if (!k) {
    toast.warning(ks.length ? dimBlock(d, ks[0]) : '这种展示形式不用维度')
    return
  }
  putDim(d, k)
}

// ---------------- 拖拽 ----------------
const dragging = computed(() => !!metricDrag.value)
const over = ref<{ key: WellKey; reason: string } | null>(null)
const overAt = ref<{ key: WellKey; i: number } | null>(null)
/** 正在拖的东西能不能放进格子 k：'' 能放，字符串是原因，null 没在拖 */
function accepts(k: WellKey): string | null {
  const d = metricDrag.value
  if (!d) return null
  if (d.kind === 'metric') {
    if (k !== 'metrics') return `指标要放到「${metricWell.value.label}」里`
    if (d.from) return ''
    const m = byId.value.get(d.id)
    return m ? metricBlock(m) : '指标库里没有这个指标'
  }
  return dimBlock(d.dim, k, d.from)
}
const DRAG_TYPE = 'application/x-get-metric-field'
function startMetric(e: DragEvent, id: number, from?: 'metrics') {
  metricDrag.value = { kind: 'metric', id, ...(from ? { from } : {}) }
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = 'copyMove'
    // 用自定义类型：拖到输入框上松手时浏览器不会把这串字插进输入框（Firefox 也要有数据才开始拖）
    e.dataTransfer.setData(DRAG_TYPE, 'metric:' + id)
  }
}
function startDim(e: DragEvent, d: DimRef, from?: DimWell) {
  metricDrag.value = { kind: 'dim', dim: { field: d.field, label: dimName(d) }, ...(from ? { from } : {}) }
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = 'copyMove'
    e.dataTransfer.setData(DRAG_TYPE, 'dim:' + d.field)
  }
}
/** 拖完了：最后停在一个放不了的格子上松手，告诉用户为什么 */
function endDrag() {
  if (over.value?.reason) toast.warning(over.value.reason)
  metricDrag.value = null
  over.value = null
  overAt.value = null
}
function onOver(e: DragEvent, k: WellKey) {
  const r = accepts(k)
  if (r === null) return
  over.value = { key: k, reason: r }
  // 没停在某个已放的项上：放到最后
  if (!(e.target as HTMLElement | null)?.closest?.('.mb-chip')) overAt.value = null
  if (!r) {
    e.preventDefault()
    const d = metricDrag.value
    if (e.dataTransfer) e.dataTransfer.dropEffect = d && d.from ? 'move' : 'copy'
  }
}
function onLeave(e: DragEvent, k: WellKey) {
  const to = e.relatedTarget as Node | null
  if (to && (e.currentTarget as HTMLElement).contains(to)) return
  if (over.value?.key === k) over.value = null
  if (overAt.value?.key === k) overAt.value = null
}
function onDrop(e: DragEvent, k: WellKey) {
  e.preventDefault()
  const d = metricDrag.value
  const at = overAt.value?.key === k ? overAt.value.i : undefined
  metricDrag.value = null
  over.value = null
  overAt.value = null
  if (!d) return
  if (d.kind === 'metric') {
    if (k === 'metrics') putMetric(d.id, at)
  } else if (k !== 'metrics') putDim(d.dim, k, d.from, at)
}

// ---------------- 展示形式 ----------------
function switchType(t: MetricChartType) {
  if (t === ct.value) return
  const cur = q.value
  const pool = [...cur.dims, ...(cur.colDims || [])]
  let metrics = cur.metrics
  let dims: DimRef[]
  let cols: DimRef[] = []
  if (t === 'pie') {
    dims = pool.slice(0, 1)
    metrics = metrics.slice(0, 1)
  } else if (t === 'detail') {
    dims = pool.slice(0, 3)
  } else if (t === 'pivot') {
    if ((cur.colDims || []).length) {
      dims = cur.dims.slice(0, 2)
      cols = (cur.colDims || []).slice(0, 1)
    } else {
      dims = cur.dims.slice(0, 2)
      cols = cur.dims.slice(2, 3)
    }
  } else {
    dims = pool.slice(0, 1)
    cols = metrics.length <= 1 ? pool.slice(1, 2) : []
  }
  const keptDims = new Set([...dims, ...cols].map((d) => d.field))
  const dropped = [
    ...cur.metrics.filter((m) => !metrics.some((x) => x.id === m.id)).map((m) => m.name),
    ...pool.filter((d) => !keptDims.has(d.field)).map(dimName),
  ]
  // 表格类默认占整行
  const wide = (t === 'detail' || t === 'pivot') && props.item.span < 8 ? { span: 12 } : {}
  setQuery({ ...cur, metrics, dims, colDims: cols }, { chartType: t, ...wide })
  if (dropped.length) toast.warning(`${metricTypeLabel(t)}放不下「${dropped.join('、')}」，已经移掉（可以撤销）`)
}

// ---------------- 时间范围 ----------------
const RANGE_DAYS = [7, 14, 30, 90]
const range = computed<MetricRange>(() => q.value.range)
function setRange(r: MetricRange) {
  setQuery({ ...q.value, range: r })
}
function pickDays(days: number) {
  const d = Math.max(1, Math.min(366, Math.round(days) || 7))
  setRange({ mode: 'recent', days: d, end: range.value.mode === 'recent' ? range.value.end : 'yesterday' })
}
function isoDay(offset: number) {
  const d = new Date()
  d.setDate(d.getDate() + offset)
  const p2 = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())}`
}
function pickFixed() {
  if (range.value.mode === 'fixed') return
  const r = range.value
  const endOff = r.end === 'today' ? 0 : -1
  setRange({ mode: 'fixed', start: isoDay(endOff - (r.days - 1)), end: isoDay(endOff) })
}
function setEnd(end: 'yesterday' | 'today') {
  if (range.value.mode === 'recent') setRange({ ...range.value, end })
}
function setFixed(part: 'start' | 'end', v: string) {
  const r = range.value
  if (r.mode !== 'fixed') return
  setRange(part === 'start' ? { ...r, start: v } : { ...r, end: v })
}
const fixedProblem = computed(() => {
  const r = range.value
  if (r.mode !== 'fixed') return ''
  if (!r.start || !r.end) return '请选择开始和结束日期'
  if (r.start > r.end) return '开始日期不能晚于结束日期'
  if ((Date.parse(r.end) - Date.parse(r.start)) / 86400000 >= 366) return '时间范围最长一年'
  return ''
})

// ---------------- 指标库列表 ----------------
const libTab = ref<'metric' | 'dim'>('metric')
const kw = ref('')
const showUnusable = ref(false)
const lib = computed(() => {
  const k = kw.value.trim().toLowerCase()
  const all = (fields.value?.metrics || []).filter((m) => !k || `${m.name} ${m.code} ${m.domain || ''}`.toLowerCase().includes(k))
  const rows = all.map((m) => ({ m, block: metricBlock(m), placed: q.value.metrics.some((x) => x.id === m.id) }))
  const rank = (r: { block: string; placed: boolean }) => (!r.block ? 0 : r.placed ? 1 : 2)
  return {
    usable: rows.filter((r) => r.m.usable).sort((a, b) => rank(a) - rank(b)),
    unusable: rows.filter((r) => !r.m.usable),
    anyUsable: (fields.value?.metrics || []).some((m) => m.usable),
  }
})
const dimRows = computed(() => {
  if (!q.value.metrics.length) return []
  return [dateDim.value, ...commonDims.value].map((d) => {
    const w = [...wells.value].find((x) => x.key !== 'metrics' && itemsOf(x.key).some((y) => (y as DimRef).field === d.field))
    return { d, where: w ? w.label : '' }
  })
})
const metricInfo = (ref: MetricRef) => byId.value.get(ref.id) || null
/** 格子里的指标有问题（被删了、停用了、改成了草稿、和别的不是同一份数据） */
function chipProblem(ref: MetricRef): string {
  if (!fields.value) return ''
  const m = metricInfo(ref)
  if (!m) return `「${ref.name}」已被删除或停用，取不到数`
  if (!m.usable) return `「${m.name}」${m.reason || '不能放进报表'}`
  const a = anchor.value
  if (a && m.data !== a.data) return `「${m.name}」和「${a.name}」不是同一份数据`
  return ''
}
</script>

<template>
  <div class="mb">
    <!-- 展示形式 -->
    <div class="field">
      <label>展示形式</label>
      <div class="mb-types" role="radiogroup" aria-label="展示形式">
        <button
          v-for="t in METRIC_CHART_TYPES" :key="t.value" type="button" role="radio" :aria-checked="ct === t.value" :class="{ active: ct === t.value }"
          :title="t.hint" @click="switchType(t.value)"
        ><component :is="TYPE_ICON[t.value]" /><span>{{ t.label }}</span></button>
      </div>
    </div>

    <!-- 格子 -->
    <div class="mb-wells">
      <div
        v-for="w in wells" :key="w.key" class="mb-well"
        :class="{ ok: over?.key === w.key && !over.reason, bad: over?.key === w.key && !!over.reason, ready: dragging && accepts(w.key) === '' }"
        @dragover="onOver($event, w.key)" @dragleave="onLeave($event, w.key)" @drop="onDrop($event, w.key)"
      >
        <div class="mb-well-head">
          <span class="mb-well-label">{{ w.label }}</span>
          <span class="tiny faint">{{ itemsOf(w.key).length }} / {{ w.max }}</span>
        </div>
        <div class="mb-chips">
          <template v-if="w.key === 'metrics'">
            <span
              v-for="(m, i) in q.metrics" :key="m.id" class="mb-chip metric" :class="{ warn: !!chipProblem(m), 'drop-at': overAt?.key === w.key && overAt.i === i }"
              draggable="true" :title="chipProblem(m) || (metricInfo(m)?.caliber || m.name)"
              @dragstart="startMetric($event, m.id, 'metrics')" @dragend="endDrag" @dragover="overAt = { key: w.key, i }"
            >
              <Sigma /><span class="ellipsis">{{ m.name }}</span>
              <button type="button" class="mb-x" :aria-label="'移掉' + m.name" @click="removeAt('metrics', i)"><X /></button>
            </span>
          </template>
          <template v-else>
            <span
              v-for="(d, i) in (itemsOf(w.key) as DimRef[])" :key="d.field" class="mb-chip dim" :class="{ 'drop-at': overAt?.key === w.key && overAt.i === i }"
              draggable="true" :title="d.field === DATE_DIM ? '按各指标的时间字段按天汇总' : d.field"
              @dragstart="startDim($event, d, w.key as DimWell)" @dragend="endDrag" @dragover="overAt = { key: w.key, i }"
            >
              <CalendarDays v-if="d.field === DATE_DIM" /><Hash v-else /><span class="ellipsis">{{ dimName(d) }}</span>
              <button type="button" class="mb-x" :aria-label="'移掉' + dimName(d)" @click="removeAt(w.key, i)"><X /></button>
            </span>
          </template>
          <span v-if="!itemsOf(w.key).length && over?.key !== w.key" class="mb-empty">{{ w.hint }}</span>
        </div>
        <div v-if="over?.key === w.key && over.reason" class="mb-reason">{{ over.reason }}</div>
      </div>
    </div>
    <div v-if="ct === 'pivot'" class="cfg-row mb-row">
      <span>显示小计和总计</span>
      <Switch :model-value="q.totals !== false" label="显示小计和总计" @update:model-value="(v: boolean) => setQuery({ ...q, totals: v })" />
    </div>
    <p v-if="anchor" class="mb-data"><Lock /><span>数据：{{ anchor.dataLabel }}。这个组件只能再放同一份数据的指标。</span></p>

    <!-- 时间范围 -->
    <div class="field">
      <label>时间范围</label>
      <div class="chips">
        <button v-for="d in RANGE_DAYS" :key="d" type="button" :class="{ active: range.mode === 'recent' && range.days === d }" @click="pickDays(d)">近 {{ d }} 天</button>
        <button type="button" :class="{ active: range.mode === 'fixed' }" @click="pickFixed">固定日期</button>
      </div>
      <div v-if="range.mode === 'recent'" class="row mb-range">
        <span class="small muted">最近</span>
        <input class="input input-sm" type="number" min="1" max="366" :value="range.days" style="width: 70px" aria-label="最近几天" @change="pickDays(Number(($event.target as HTMLInputElement).value))" />
        <span class="small muted">天，截至</span>
        <div class="chips" style="margin: 0">
          <button type="button" :class="{ active: range.end === 'yesterday' }" @click="setEnd('yesterday')">昨天</button>
          <button type="button" :class="{ active: range.end === 'today' }" @click="setEnd('today')">今天</button>
        </div>
      </div>
      <template v-else>
        <div class="row mb-range">
          <input class="input input-sm" type="date" :value="range.start" aria-label="开始日期" @change="setFixed('start', ($event.target as HTMLInputElement).value)" />
          <span class="small muted">~</span>
          <input class="input input-sm" type="date" :value="range.end" aria-label="结束日期" @change="setFixed('end', ($event.target as HTMLInputElement).value)" />
        </div>
        <span v-if="fixedProblem" class="hint mb-bad">{{ fixedProblem }}</span>
      </template>
      <span class="hint">每次打开报表都按这个范围现取数；「最近 N 天」会随日期滚动。</span>
    </div>

    <!-- 指标库 -->
    <div class="field mb-lib">
      <div class="row" style="justify-content: space-between">
        <div class="segmented sm" role="tablist" aria-label="指标库">
          <button type="button" role="tab" :aria-selected="libTab === 'metric'" :class="{ active: libTab === 'metric' }" @click="libTab = 'metric'">指标</button>
          <button type="button" role="tab" :aria-selected="libTab === 'dim'" :class="{ active: libTab === 'dim' }" @click="libTab = 'dim'">维度</button>
        </div>
        <button class="icon-btn sm" title="重新加载指标库" :disabled="loadingFields" @click="loadFields(true)"><LoaderCircle v-if="loadingFields" class="spin" /><RefreshCw v-else /></button>
      </div>

      <template v-if="libTab === 'metric'">
        <SearchInput v-model="kw" placeholder="搜索指标名称、编码、业务域" width="100%" style="margin-top: 8px" />
        <div v-if="loadingFields && !fields" class="skeleton" style="height: 120px; margin-top: 8px" />
        <p v-else-if="fieldsError" class="hint mb-bad" style="margin-top: 8px">{{ fieldsError }}</p>
        <template v-else-if="fields">
          <div v-if="!lib.anyUsable" class="mb-none">
            指标管理里还没有能放进报表的指标。报表里只能用<b>派生指标</b>和<b>复合指标</b>：先在
            <RouterLink to="/metrics">指标管理</RouterLink> 里基于原子指标建派生指标（例如给「工单量」加上「优先级 = 加急」的限定），确认口径、改为生效后就会出现在这里。
          </div>
          <ul v-else class="mb-list" aria-label="能放进报表的指标">
            <li
              v-for="r in lib.usable" :key="r.m.id" :class="{ blocked: !!r.block && !r.placed, placed: r.placed }"
              :draggable="!r.block" :title="r.block || `拖到「${metricWell.label}」里（也可以点右边的 +）\n${r.m.caliber || ''}`"
              @dragstart="startMetric($event, r.m.id)" @dragend="endDrag"
            >
              <div class="mb-li-main">
                <div class="row" style="gap: 6px; min-width: 0">
                  <span class="mb-li-name ellipsis">{{ r.m.name }}</span>
                  <span class="tag tag-round mb-type">{{ TYPE_NAME[r.m.type] || r.m.type }}</span>
                </div>
                <div class="mb-li-sub ellipsis">{{ r.placed ? '已放进来' : r.block || r.m.dataLabel }}</div>
              </div>
              <button v-if="!r.placed" type="button" class="icon-btn sm" :disabled="!!r.block" :aria-label="'放进来：' + r.m.name" @click="putMetric(r.m.id)"><Plus /></button>
            </li>
            <li v-if="!lib.usable.length" class="mb-li-empty">没有匹配的派生 / 复合指标</li>
          </ul>
          <template v-if="lib.unusable.length">
            <button type="button" class="link-btn small mb-more" :aria-expanded="showUnusable" @click="showUnusable = !showUnusable">
              <ChevronRight class="chev" :class="{ open: showUnusable }" /> 不能放进报表的指标（{{ lib.unusable.length }}）
            </button>
            <ul v-if="showUnusable" class="mb-list" aria-label="不能放进报表的指标">
              <li v-for="r in lib.unusable" :key="r.m.id" class="blocked" :title="r.block">
                <div class="mb-li-main">
                  <div class="row" style="gap: 6px; min-width: 0">
                    <span class="mb-li-name ellipsis">{{ r.m.name }}</span>
                    <span class="tag tag-round mb-type">{{ TYPE_NAME[r.m.type] || r.m.type || '未知' }}</span>
                  </div>
                  <div class="mb-li-sub ellipsis">{{ r.m.reason }}</div>
                </div>
              </li>
            </ul>
          </template>
        </template>
      </template>

      <template v-else>
        <p v-if="!q.metrics.length" class="mb-none" style="margin-top: 8px">先放指标：这里会列出放进来的指标都有的维度。</p>
        <ul v-else class="mb-list" style="margin-top: 8px" aria-label="能用的维度">
          <li
            v-for="r in dimRows" :key="r.d.field" :class="{ placed: !!r.where }" :draggable="!r.where"
            :title="r.where ? `已放在「${r.where}」` : `拖到维度格子里（也可以点右边的 +）\n字段：${r.d.field === DATE_DIM ? '各指标的时间字段' : r.d.field}`"
            @dragstart="startDim($event, r.d)" @dragend="endDrag"
          >
            <div class="mb-li-main">
              <div class="row" style="gap: 6px; min-width: 0">
                <CalendarDays v-if="r.d.field === DATE_DIM" class="mb-ico" /><Hash v-else class="mb-ico" />
                <span class="mb-li-name ellipsis">{{ dimName(r.d) }}</span>
              </div>
              <div class="mb-li-sub ellipsis">{{ r.where ? `已放在「${r.where}」` : r.d.field === DATE_DIM ? '按天汇总' : r.d.field }}</div>
            </div>
            <button v-if="!r.where" type="button" class="icon-btn sm" :aria-label="'放进来：' + dimName(r.d)" @click="addDim(r.d)"><Plus /></button>
          </li>
          <li v-if="!commonDims.length" class="mb-li-empty">这些指标没有共同的维度，只能按日期看</li>
        </ul>
      </template>
      <p class="hint" style="margin-top: 8px">规范：只能放派生指标和复合指标；同一个组件里的指标必须是同一份数据（同一数据源、同一来源表）；维度必须是这些指标都有的。</p>
    </div>
  </div>
</template>

<style scoped>
.mb { display: flex; flex-direction: column; gap: 12px; }
.mb .field { margin: 0; }
.mb .field > label { font-size: calc(var(--fs) - 1px); font-weight: 500; }
.mb-types { display: grid; grid-template-columns: repeat(5, 1fr); gap: 4px; margin-top: 2px; }
.mb-types button { display: flex; flex-direction: column; align-items: center; gap: 2px; padding: 6px 0 4px; border: 1px solid var(--border); border-radius: var(--radius-sm); background: var(--bg-elev); color: var(--text-2); font-size: calc(var(--fs) - 2px); cursor: pointer; }
.mb-types button svg { width: 16px; height: 16px; }
.mb-types button:hover { border-color: var(--border-strong); color: var(--text); }
.mb-types button.active { background: var(--primary-soft); border-color: transparent; color: var(--primary-text); font-weight: 600; }
.mb-types button:focus-visible { outline: none; box-shadow: var(--ring); }
.mb-wells { display: flex; flex-direction: column; gap: 6px; }
.mb-well { border: 1px dashed var(--border-strong); border-radius: var(--radius); padding: 6px 8px; background: var(--bg-muted); transition: border-color .12s, background .12s; }
.mb-well.ready { border-color: var(--primary); }
.mb-well.ok { border-style: solid; border-color: var(--green-text); background: var(--green-soft); }
.mb-well.bad { border-style: solid; border-color: var(--red-text); background: var(--red-soft); }
.mb-well-head { display: flex; align-items: center; justify-content: space-between; margin-bottom: 4px; }
.mb-well-label { font-size: calc(var(--fs) - 1.5px); font-weight: 600; color: var(--text-2); }
.mb-chips { display: flex; flex-wrap: wrap; gap: 4px; min-height: 24px; align-items: center; }
.mb-chip { display: inline-flex; align-items: center; gap: 4px; max-width: 100%; height: 24px; padding: 0 2px 0 7px; border-radius: 999px; font-size: calc(var(--fs) - 1.5px); cursor: grab; border: 1px solid transparent; }
.mb-chip > svg { width: 12px; height: 12px; flex-shrink: 0; }
.mb-chip.metric { background: var(--primary-soft); color: var(--primary-text); }
.mb-chip.dim { background: var(--bg-elev); color: var(--text); border-color: var(--border); }
.mb-chip.warn { background: var(--red-soft); color: var(--red-text); }
.mb-chip.drop-at { box-shadow: -3px 0 0 var(--primary); }
.mb-x { display: inline-flex; align-items: center; justify-content: center; width: 18px; height: 18px; border: none; border-radius: 50%; background: transparent; color: inherit; cursor: pointer; opacity: .7; padding: 0; }
.mb-x:hover { opacity: 1; background: var(--bg-hover); }
.mb-x svg { width: 11px; height: 11px; }
.mb-empty { font-size: calc(var(--fs) - 1.5px); color: var(--text-4); }
.mb-reason { margin-top: 4px; font-size: calc(var(--fs) - 1.5px); color: var(--red-text); line-height: 1.5; }
.mb-row { margin: 0 !important; }
.mb-data { display: flex; gap: 6px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); line-height: 1.5; margin: 0; }
.mb-data svg { width: 12px; height: 12px; flex-shrink: 0; margin-top: 3px; }
.mb-range { gap: 6px; margin-top: 6px; flex-wrap: wrap; }
.mb-range input[type="date"] { width: 130px; }
.mb-bad { color: var(--red-text) !important; }
.mb-lib { border-top: 1px solid var(--divider); padding-top: 12px; }
.mb-list { list-style: none; margin: 8px 0 0; padding: 0; border: 1px solid var(--border); border-radius: var(--radius); max-height: 280px; overflow: auto; background: var(--bg-elev); }
.mb-list li { display: flex; align-items: center; gap: 6px; padding: 6px 6px 6px 10px; border-bottom: 1px solid var(--divider); cursor: grab; min-width: 0; }
.mb-list li:last-child { border-bottom: none; }
.mb-list li:hover { background: var(--bg-hover); }
.mb-list li.blocked { cursor: not-allowed; }
.mb-list li.blocked .mb-li-name { color: var(--text-4); }
.mb-list li.blocked .mb-li-sub { color: var(--orange-text); }
.mb-list li.placed { cursor: default; }
.mb-list li.placed .mb-li-sub { color: var(--green-text); }
.mb-li-main { flex: 1; min-width: 0; }
.mb-li-name { font-size: calc(var(--fs) - 0.5px); color: var(--text); }
.mb-li-sub { font-size: calc(var(--fs) - 2px); color: var(--text-4); margin-top: 1px; }
.mb-li-empty { justify-content: center; color: var(--text-4); font-size: calc(var(--fs) - 1px); cursor: default !important; padding: 14px !important; }
.mb-type { font-size: 11px; padding: 0 6px; height: 18px; flex-shrink: 0; }
.mb-ico { width: 13px; height: 13px; color: var(--text-3); flex-shrink: 0; }
.mb-none { font-size: calc(var(--fs) - 1px); color: var(--text-3); line-height: 1.7; margin: 8px 0 0; padding: 10px; border: 1px dashed var(--border-strong); border-radius: var(--radius); background: var(--bg-muted); }
.mb-more { margin-top: 8px; }
.chev { transition: transform .15s; }
.chev.open { transform: rotate(90deg); }
.chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 2px; }
.chips button { border: 1px solid var(--border); background: var(--bg-elev); color: var(--text-2); border-radius: var(--radius-sm); height: 24px; padding: 0 9px; font-size: calc(var(--fs) - 1.5px); cursor: pointer; }
.chips button:hover { border-color: var(--border-strong); color: var(--text); }
.chips button.active { background: var(--primary-soft); border-color: transparent; color: var(--primary-text); font-weight: 600; }
.cfg-row { display: flex; align-items: center; justify-content: space-between; font-size: calc(var(--fs) - 1px); color: var(--text-2); }
.hint { display: block; line-height: 1.6; margin-top: 4px; }
</style>
