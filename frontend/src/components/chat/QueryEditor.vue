<script setup lang="ts">
/**
 * 二次编辑：在 AI 给出的图表 / 表格上改查询条件（时间、分组、计算、过滤、计算字段筛选、排序、TopN）后重新查询。
 * 上面一行是当前的查询条件，点任意一项或「+」打开编辑面板（浮在图表上方）；确定后不经过大模型，
 * 直接按新条件生成 SQL、经数据过滤 Harness 校验后查询，图表就地刷新。可以一键恢复 AI 原来的结果。
 */
import { computed, nextTick, reactive, ref } from 'vue'
import { Check, Database, Filter, Lock, LoaderCircle, Pencil, Plus, RotateCcw, Trash2, X } from 'lucide-vue-next'
import Select from '@/components/ui/Select.vue'
import { confirm, toast } from '@/components/ui/toast'
import { useAuth } from '@/stores/auth'
import { chatApi, type ChatTurn, type EditDim, type EditField, type EditFilter, type EditInfo, type EditMeasure, type EditSpec } from '@/api/chat'

const props = defineProps<{ turn: ChatTurn; stepId: string; chartId?: string }>()
const emit = defineEmits<{ updated: [t: ChatTurn] }>()
const auth = useAuth()

const info = ref<EditInfo | null>(null)
const draft = ref<EditSpec | null>(null)
const open = ref(false)
const loading = ref(false)
const running = ref(false)
const panel = ref<HTMLElement | null>(null)

function clone<T>(x: T): T {
  return JSON.parse(JSON.stringify(x))
}

const step = computed(() => (props.turn.result?.sql_steps || []).find((s) => s.id === props.stepId))
const saved = computed(() => props.turn.result?.edits?.[props.stepId])
const mine = computed(() => !props.turn.userId || props.turn.userId === auth.user?.id)
const shown = computed<EditSpec | null>(() => draft.value || (saved.value?.spec as EditSpec | undefined) || null)
const dirty = computed(() => !!info.value && !!draft.value && JSON.stringify(draft.value) !== JSON.stringify(info.value.spec))
const aggregated = computed(() => !!draft.value && draft.value.mode !== 'result' && draft.value.measures.length > 0)

// ---------------- 字段 ----------------
const fmap = computed(() => new Map((info.value?.fields || []).map((f) => [f.name.toLowerCase(), f])))
const fieldOf = (name?: string | null): EditField | undefined => (name ? fmap.value.get(name.toLowerCase()) : undefined)
const fieldLabel = (f: EditField) => (f.label && f.label !== f.name ? `${f.label}（${f.name}）` : f.name)
const fieldOptions = computed(() => (info.value?.fields || []).map((f) => ({ label: fieldLabel(f), value: f.name, sub: KIND_CN[f.kind] })))
const KIND_CN: Record<string, string> = { number: '数值', date: '日期', datetime: '时间', string: '文本' }

const OPS_BY_KIND: Record<string, string[]> = {
  string: ['in', 'not_in', 'contains', 'not_contains', 'eq', 'ne', 'is_null', 'not_null'],
  number: ['eq', 'ne', 'gt', 'gte', 'lt', 'lte', 'between', 'in', 'not_in', 'is_null', 'not_null'],
  date: ['eq', 'gt', 'gte', 'lt', 'lte', 'between', 'is_null', 'not_null'],
  datetime: ['gt', 'gte', 'lt', 'lte', 'between', 'is_null', 'not_null'],
}
const HAVING_OPS = ['gt', 'gte', 'lt', 'lte', 'eq', 'ne', 'between']
function opOptions(field?: string) {
  const k = fieldOf(field)?.kind || 'string'
  return (OPS_BY_KIND[k] || OPS_BY_KIND.string).map((o) => ({ label: info.value?.ops[o] || o, value: o }))
}
const havingOps = computed(() => HAVING_OPS.map((o) => ({ label: info.value?.ops[o] || o, value: o })))
function aggOptions(field?: string) {
  const k = field === '*' ? 'star' : fieldOf(field)?.kind || 'string'
  const list = k === 'star' ? ['count'] : k === 'number' ? ['sum', 'avg', 'max', 'min', 'count', 'count_distinct'] : ['count_distinct', 'count', 'max', 'min']
  return list.map((a) => ({ label: info.value?.aggs[a] || a, value: a }))
}
function grainOptions(field?: string) {
  const k = fieldOf(field)?.kind
  if (k !== 'date' && k !== 'datetime') return []
  const list = ['', 'year', 'quarter', 'month', 'week', 'day', ...(k === 'datetime' ? ['hour'] : [])]
  return list.map((g) => ({ label: g ? info.value?.grains[g] || g : '原值', value: g }))
}
function dimLabel(d: EditDim) {
  if (d.expr) return d.label || d.alias
  const f = fieldOf(d.field)
  const base = f ? f.label : d.field || ''
  return d.grain ? `${info.value?.grains[d.grain] || d.grain}(${base})` : base
}
function measureLabel(m: EditMeasure) {
  if (m.expr) return m.label || m.alias
  if (m.field === '*') return '记录数'
  const f = fieldOf(m.field)
  return (f ? f.label : m.field || '') + (info.value?.aggs[m.agg || ''] || '')
}

// ---------------- 顶部一行：当前的查询条件 ----------------
interface Chip { key: string; label: string; tone?: 'order' | 'filter' | 'lock'; sec: string }
const chips = computed<Chip[]>(() => {
  const s = shown.value
  const out: Chip[] = []
  if (!s) {
    const st = step.value
    const tr = props.turn.result?.time_range
    if (tr?.start) out.push({ key: 't', label: `时间：${tr.start} ~ ${tr.end}`, sec: 'time' })
    if (st?.x_label) out.push({ key: 'g', label: '分组：' + st.x_label, sec: 'dims' })
    if (st?.y_labels?.length) out.push({ key: 'm', label: '计算：' + st.y_labels.join('、'), sec: 'measures' })
    return out
  }
  if (s.time) out.push({ key: 't', label: `时间：${s.time.start} ~ ${s.time.end}`, sec: 'time' })
  if (s.mode !== 'result' && s.measures.length) {
    if (s.dims.length) out.push({ key: 'g', label: '分组：' + s.dims.map((d) => d.label || dimLabel(d)).join('、'), sec: 'dims' })
    out.push({ key: 'm', label: '计算：' + s.measures.map((m) => m.label || measureLabel(m)).join('、'), sec: 'measures' })
  } else if (s.dims.length) {
    const names = s.dims.map((d) => d.label || dimLabel(d))
    out.push({ key: 'c', label: `列：${names.slice(0, 4).join('、')}${names.length > 4 ? ` 等 ${names.length} 列` : ''}`, sec: 'dims' })
  }
  const lab = new Map([...s.dims, ...s.measures].map((x: EditDim | EditMeasure): [string, string] => [x.alias, x.label || x.alias]))
  for (const o of s.orders) out.push({ key: 'o' + o.by, label: `${lab.get(o.by) || o.by}${o.dir === 'desc' ? '降序' : '升序'}`, tone: 'order', sec: 'orders' })
  if (s.limit) out.push({ key: 'l', label: `前 ${s.limit} 条`, tone: 'order', sec: 'orders' })
  const nf = s.filters.length + s.fixed.filter((x) => x.kind === 'other').length
  if (nf) out.push({ key: 'f', label: `过滤 ${nf} 项`, tone: 'filter', sec: 'filters' })
  if (s.having.length) out.push({ key: 'h', label: `计算字段筛选 ${s.having.length} 项`, tone: 'filter', sec: 'having' })
  const locked = s.fixed.filter((x) => x.kind !== 'other').length
  if (locked) out.push({ key: 'k', label: `固定条件 ${locked} 项`, tone: 'lock', sec: 'filters' })
  return out
})

// ---------------- 打开 / 取消 / 确定 / 恢复 ----------------
async function ensure(): Promise<boolean> {
  if (info.value) return info.value.editable
  loading.value = true
  try {
    const i = await chatApi.editSpec(props.turn.id, props.stepId)
    info.value = i
    if (!i.editable) {
      toast.warning(i.reason || '这一步不能二次编辑')
      return false
    }
    draft.value = clone(i.spec)
    return true
  } catch {
    return false
  } finally {
    loading.value = false
  }
}
async function openPanel(sec?: string) {
  if (!mine.value) return toast.warning('只能编辑自己的问数结果')
  if (!(await ensure())) return
  open.value = true
  await nextTick()
  if (sec) panel.value?.querySelector(`[data-sec="${sec}"]`)?.scrollIntoView({ block: 'nearest' })
}
function cancel() {
  if (info.value) draft.value = clone(info.value.spec)
  open.value = false
  adding.value = ''
}
async function submit() {
  const s = draft.value
  if (!s) return
  if (!s.dims.length && !s.measures.length) return toast.warning('至少要保留一列')
  for (const f of s.filters) {
    if (!f.field) return toast.warning('过滤条件还没选字段')
    if (!NO_VALUE.includes(f.op) && !f.values.length) return toast.warning(`「${fieldOf(f.field)?.label || f.field}」的过滤条件还没填取值`)
  }
  for (const h of s.having) if (!h.values.length) return toast.warning('计算字段筛选还没填数值')
  if (s.time && s.time.start > s.time.end) return toast.warning('开始日期不能晚于结束日期')
  running.value = true
  try {
    const t = await chatApi.edit(props.turn.id, { stepId: props.stepId, chartId: props.chartId, spec: s })
    const e = t.result?.edits?.[props.stepId]
    if (info.value && e?.spec) {
      info.value = { ...info.value, spec: clone(e.spec), edited: true }
      draft.value = clone(e.spec)
    }
    open.value = false
    adding.value = ''
    emit('updated', t)
    const notes = e?.notes || []
    toast.success(notes.length ? '已按新的条件重新查询。' + notes.join('；') : '已按新的条件重新查询')
  } catch {
    /* 错误已提示 */
  } finally {
    running.value = false
  }
}
async function reset() {
  const ok = await confirm({ title: '恢复 AI 结果', message: '撤销这一步的二次编辑，图表 / 表格恢复成 AI 原来查询的结果。', okText: '恢复' })
  if (!ok) return
  running.value = true
  try {
    const t = await chatApi.editReset(props.turn.id, props.stepId)
    info.value = null
    draft.value = null
    open.value = false
    emit('updated', t)
    toast.success('已恢复 AI 原来的结果')
  } catch {
    /* 错误已提示 */
  } finally {
    running.value = false
  }
}

// ---------------- 面板里的操作 ----------------
const NO_VALUE = ['is_null', 'not_null']
const texts = reactive(new WeakMap<EditFilter | object, string>())
function valuesText(f: EditFilter | { values: string[] }) {
  return texts.get(f) ?? f.values.join(',')
}
function onValues(f: EditFilter | { values: string[] }, e: Event) {
  const v = (e.target as HTMLInputElement).value
  texts.set(f, v)
  f.values = v.split(/[,，]/).map((x) => x.trim()).filter(Boolean)
}
function onFilterField(f: EditFilter) {
  const ops = OPS_BY_KIND[fieldOf(f.field)?.kind || 'string'] || []
  if (!ops.includes(f.op)) f.op = ops[0]
  f.values = []
  texts.delete(f)
}
function addFilter() {
  draft.value?.filters.push({ field: '', op: 'in', values: [] })
  nextTick(() => panel.value?.querySelector('[data-sec="filters"]')?.scrollIntoView({ block: 'nearest' }))
}
function removeFixed(sql: string) {
  if (draft.value) draft.value.fixed = draft.value.fixed.filter((x) => x.sql !== sql)
}

const adding = ref<'' | 'dim' | 'measure' | 'col'>('')
const pick = ref<string | null>(null)
function addField(name: string | null, as: 'dim' | 'measure' | 'col') {
  const s = draft.value
  const f = fieldOf(name || '')
  if (!s || !name || (!f && name !== '*')) return
  const asMeasure = as === 'measure' || (as === 'col' && aggregated.value && f?.kind === 'number')
  if (asMeasure) {
    const agg = name === '*' ? 'count' : f?.kind === 'number' ? 'sum' : 'count_distinct'
    const m: EditMeasure = { field: name, agg, alias: '', label: '' }
    m.label = measureLabel(m)
    s.measures.push(m)
  } else {
    const grain = f && (f.kind === 'date' || f.kind === 'datetime') && s.mode !== 'result' && aggregated.value ? 'day' : null
    const d: EditDim = { field: name, grain, alias: '', label: '' }
    d.label = dimLabel(d)
    s.dims.push(d)
  }
  adding.value = ''
  pick.value = null
}
function onGrain(d: EditDim, g: string) {
  d.grain = g || null
  d.label = dimLabel(d)
}
function onAgg(m: EditMeasure, a: string) {
  m.agg = a
  m.label = measureLabel(m)
}
function removeDim(i: number) {
  const s = draft.value
  if (!s) return
  const [d] = s.dims.splice(i, 1)
  s.orders = s.orders.filter((o) => o.by !== d.alias)
}
function removeMeasure(i: number) {
  const s = draft.value
  if (!s) return
  const [m] = s.measures.splice(i, 1)
  s.orders = s.orders.filter((o) => o.by !== m.alias)
  s.having = s.having.filter((h) => h.measure !== m.alias)
}
const sortOptions = computed(() => [...(draft.value?.dims || []), ...(draft.value?.measures || [])]
  .filter((x: EditDim | EditMeasure) => x.alias)
  .map((x: EditDim | EditMeasure) => ({ label: x.label || x.alias, value: x.alias })))
const measureOptions = computed(() => (draft.value?.measures || []).filter((m) => m.alias).map((m) => ({ label: m.label || m.alias, value: m.alias })))
const DIRS = [{ label: '降序', value: 'desc' }, { label: '升序', value: 'asc' }]
function addOrder() {
  const s = draft.value
  if (!s) return
  const by = s.measures.find((m) => m.alias)?.alias || s.dims.find((d) => d.alias)?.alias
  if (!by) return toast.warning('新加的列要先「确定」查询一次，才能用来排序')
  s.orders.push({ by, dir: 'desc' })
}
function addTopN() {
  const s = draft.value
  if (!s) return
  if (!s.orders.length) addOrder()
  if (!s.limit) s.limit = 10
  nextTick(() => panel.value?.querySelector('[data-sec="orders"]')?.scrollIntoView({ block: 'nearest' }))
}
function addHaving() {
  const s = draft.value
  const m = s?.measures.find((x) => x.alias)
  if (!s || !m) return
  s.having.push({ measure: m.alias, op: 'gt', values: [] })
  nextTick(() => panel.value?.querySelector('[data-sec="having"]')?.scrollIntoView({ block: 'nearest' }))
}
function clearAll() {
  const s = draft.value
  if (!s) return
  s.filters = []
  s.having = []
  s.orders = []
  s.limit = null
  s.fixed = s.fixed.filter((x) => x.kind !== 'other')
  s.fixed_having = []
}
function onLimit(e: Event) {
  if (!draft.value) return
  const v = parseInt((e.target as HTMLInputElement).value, 10)
  draft.value.limit = Number.isFinite(v) && v > 0 ? v : null
}

// ---------------- 过滤取值的候选 ----------------
const sug = reactive<{ row: EditFilter | null; items: { value: any; count: number }[]; loading: boolean }>({ row: null, items: [], loading: false })
const cache = new Map<string, { value: any; count: number }[]>()
async function suggest(f: EditFilter) {
  const fl = fieldOf(f.field)
  if (!fl || fl.kind !== 'string' || NO_VALUE.includes(f.op)) return
  sug.row = f
  const key = fl.name
  if (cache.has(key)) {
    sug.items = cache.get(key) || []
    return
  }
  sug.loading = true
  sug.items = []
  try {
    const r = await chatApi.editValues(props.turn.id, props.stepId, fl.name)
    cache.set(key, r.values || [])
    if (sug.row === f) sug.items = r.values || []
  } catch {
    /* 拿不到候选不影响手动输入 */
  } finally {
    sug.loading = false
  }
}
function hideSug() {
  window.setTimeout(() => { sug.row = null }, 120)
}
function toggleSug(f: EditFilter, v: any) {
  const s = String(v)
  f.values = f.values.includes(s) ? f.values.filter((x) => x !== s) : [...f.values, s]
  texts.set(f, f.values.join(','))
}

const availableDims = computed(() => fieldOptions.value)
const measureFieldOptions = computed(() => [{ label: '记录数（行数）', value: '*', sub: '' }, ...fieldOptions.value])
</script>

<template>
  <div class="qe" :class="{ open }">
    <div class="qe-bar">
      <span v-if="info?.source_label" class="qe-src" :title="info.table || info.source_label"><Database /> 查询数据表：{{ info.source_label }}</span>
      <button v-for="c in chips" :key="c.key" class="qe-chip" :class="c.tone" :disabled="loading || running" @click="openPanel(c.sec)">
        <Lock v-if="c.tone === 'lock'" /><Filter v-else-if="c.tone === 'filter'" />{{ c.label }}
      </button>
      <button class="qe-plus" :disabled="loading || running" title="编辑查询条件：过滤、加列、TopN、计算字段筛选" @click="openPanel('filters')">
        <LoaderCircle v-if="loading" class="spin" /><Plus v-else />
      </button>
      <span class="spacer" />
      <template v-if="dirty">
        <button class="link-btn small strong" :disabled="running" @click="submit"><LoaderCircle v-if="running" class="spin" /><Check v-else /> 确定</button>
        <span class="qe-sep" />
        <button class="link-btn small" :disabled="running" @click="cancel">取消</button>
      </template>
      <template v-else-if="saved">
        <span class="tag tag-blue" :title="saved.edited_at ? '编辑于 ' + saved.edited_at : ''"><Pencil /> 已二次编辑</span>
        <button v-if="mine" class="link-btn small" :disabled="running" @click="reset"><RotateCcw /> 恢复 AI 结果</button>
      </template>
      <button v-else-if="!open && mine" class="link-btn small" :disabled="loading" @click="openPanel()"><Pencil /> 二次编辑</button>
    </div>

    <div v-if="open && draft && info" ref="panel" class="qe-panel" role="dialog" aria-label="编辑查询条件">
      <!-- 时间 -->
      <section v-if="draft.time" class="qe-sec" data-sec="time">
        <div class="qe-k">时间</div>
        <div class="qe-v">
          <div class="row wrap qe-time">
          <input v-model="draft.time.start" type="date" class="input input-sm qe-date" aria-label="开始日期" />
          <span class="muted">至</span>
          <input v-model="draft.time.end" type="date" class="input input-sm qe-date" aria-label="结束日期" />
          <span v-if="info.limits.max_days" class="tiny faint">最长 {{ info.limits.max_days }} 天</span>
          </div>
        </div>
      </section>

      <!-- 分组 / 列 -->
      <section class="qe-sec" data-sec="dims">
        <div class="qe-k">{{ aggregated ? '分组' : '列' }}</div>
        <div class="qe-v">
          <div class="qe-items">
            <span v-for="(d, i) in draft.dims" :key="i + d.alias + (d.field || '')" class="qe-item">
              <span class="qe-item-l">{{ d.label || dimLabel(d) }}</span>
              <Select v-if="grainOptions(d.field).length && aggregated" :model-value="d.grain || ''" :options="grainOptions(d.field)" size="sm" class="qe-mini" label="日期粒度" @update:model-value="(g) => onGrain(d, g)" />
              <button class="qe-x" title="去掉" @click="removeDim(i)"><X /></button>
            </span>
            <div v-if="adding === 'dim'" class="qe-pick">
              <Select v-model="pick" :options="availableDims" searchable placeholder="选字段" size="sm" @change="(v) => addField(v, 'dim')" />
            </div>
            <button v-else class="link-btn small" @click="adding = 'dim'"><Plus /> {{ aggregated ? '添加分组' : '添加列' }}</button>
          </div>
        </div>
      </section>

      <!-- 计算 -->
      <section v-if="draft.mode !== 'result'" class="qe-sec" data-sec="measures">
        <div class="qe-k">计算</div>
        <div class="qe-v">
          <div class="qe-items">
            <span v-for="(m, i) in draft.measures" :key="i + m.alias + (m.field || '')" class="qe-item">
              <span class="qe-item-l" :title="m.expr || ''">{{ m.expr ? m.label || m.alias : (m.field === '*' ? '记录数' : fieldOf(m.field)?.label || m.field) }}</span>
              <Select v-if="!m.expr" :model-value="m.agg" :options="aggOptions(m.field)" size="sm" class="qe-mini" label="计算方式" @update:model-value="(a) => onAgg(m, a)" />
              <span v-else class="tag" title="AI 写的复杂计算，只能保留或去掉">复杂计算</span>
              <button class="qe-x" title="去掉" @click="removeMeasure(i)"><X /></button>
            </span>
            <div v-if="adding === 'measure'" class="qe-pick">
              <Select v-model="pick" :options="measureFieldOptions" searchable placeholder="选字段" size="sm" @change="(v) => addField(v, 'measure')" />
            </div>
            <button v-else class="link-btn small" @click="adding = 'measure'"><Plus /> 添加计算</button>
          </div>
          <div v-if="!draft.measures.length" class="tiny faint">没有计算时就是明细，列出每一行</div>
        </div>
      </section>

      <!-- 过滤 -->
      <section class="qe-sec" data-sec="filters">
        <div class="qe-k">过滤</div>
        <div class="qe-v">
          <div v-for="x in draft.fixed" :key="x.sql" class="qe-fixed" :class="x.kind">
            <Lock v-if="x.kind !== 'other'" />
            <span class="mono ellipsis" :title="x.sql">{{ x.kind === 'harness' ? '数据权限：' : x.kind === 'logic' ? '去重条件：' : 'AI 写的条件：' }}{{ x.sql }}</span>
            <button v-if="x.kind === 'other'" class="qe-x" title="去掉这个条件" @click="removeFixed(x.sql)"><X /></button>
            <span v-else class="tiny faint">不能去掉</span>
          </div>
          <div v-for="(f, i) in draft.filters" :key="i" class="qe-row">
            <span class="qe-idx">{{ i + 1 }}</span>
            <Filter class="qe-ico" />
            <Select v-model="f.field" :options="fieldOptions" searchable placeholder="请选择" size="sm" label="过滤字段" @change="() => onFilterField(f)" />
            <Select v-model="f.op" :options="opOptions(f.field)" size="sm" placeholder="请选择" label="条件" />
            <div v-if="!NO_VALUE.includes(f.op)" class="qe-val">
              <input
                class="input input-sm" :value="valuesText(f)"
                :placeholder="f.op === 'between' ? '两个值，用英文逗号隔开' : '请输入关键词，多个用英文逗号隔开'"
                @input="(e) => onValues(f, e)" @focus="suggest(f)" @blur="hideSug"
              />
              <div v-if="sug.row === f && (sug.items.length || sug.loading)" class="qe-sug">
                <div v-if="sug.loading" class="tiny faint qe-sug-i">正在读取取值…</div>
                <button v-for="it in sug.items" :key="String(it.value)" class="qe-sug-i" :class="{ on: f.values.includes(String(it.value)) }" @mousedown.prevent="toggleSug(f, it.value)">
                  <Check v-if="f.values.includes(String(it.value))" /><span class="ellipsis">{{ it.value }}</span><span class="tiny faint">{{ it.count }}</span>
                </button>
              </div>
            </div>
            <span v-else class="qe-val tiny faint">不用填取值</span>
            <button class="icon-btn danger" title="删除这个条件" @click="draft.filters.splice(i, 1)"><Trash2 /></button>
          </div>
          <div v-if="!draft.filters.length && !draft.fixed.length" class="tiny faint">没有过滤条件</div>
        </div>
      </section>

      <!-- 计算字段筛选 -->
      <section v-if="draft.having.length" class="qe-sec" data-sec="having">
        <div class="qe-k">计算字段筛选</div>
        <div class="qe-v">
          <div v-for="(h, i) in draft.having" :key="i" class="qe-row">
            <span class="qe-idx">{{ i + 1 }}</span>
            <Select v-model="h.measure" :options="measureOptions" size="sm" label="计算" />
            <Select v-model="h.op" :options="havingOps" size="sm" label="条件" />
            <div class="qe-val"><input class="input input-sm" :value="valuesText(h)" :placeholder="h.op === 'between' ? '两个数，用英文逗号隔开' : '数值'" @input="(e) => onValues(h, e)" /></div>
            <button class="icon-btn danger" title="删除" @click="draft.having.splice(i, 1)"><Trash2 /></button>
          </div>
        </div>
      </section>

      <!-- 排序与 TopN -->
      <section v-if="draft.orders.length || draft.limit" class="qe-sec" data-sec="orders">
        <div class="qe-k">排序</div>
        <div class="qe-v">
          <div v-for="(o, i) in draft.orders" :key="i" class="qe-row qe-row-s">
            <Select v-model="o.by" :options="sortOptions" size="sm" label="排序字段" />
            <Select v-model="o.dir" :options="DIRS" size="sm" label="方向" />
            <button class="icon-btn danger" title="删除" @click="draft.orders.splice(i, 1)"><Trash2 /></button>
          </div>
          <div class="row" style="gap: 8px">
            <button class="link-btn small" @click="addOrder"><Plus /> 添加排序</button>
            <span class="spacer" />
            <label class="small muted" for="qe-topn">取前</label>
            <input id="qe-topn" class="input input-sm qe-num" type="number" min="1" :max="aggregated ? 2000 : info.limits.preview_rows" :value="draft.limit ?? ''" placeholder="不限" @input="onLimit" />
            <span class="small muted">条</span>
          </div>
        </div>
      </section>

      <div class="qe-foot">
        <button class="link-btn small" @click="addFilter"><Plus /> 添加过滤</button>
        <template v-if="adding === 'col'">
          <div class="qe-pick"><Select v-model="pick" :options="fieldOptions" searchable placeholder="选要加的列" size="sm" @change="(v) => addField(v, 'col')" /></div>
        </template>
        <button v-else class="link-btn small" @click="adding = 'col'"><Plus /> 添加列</button>
        <button class="link-btn small" @click="addTopN"><Plus /> TopN</button>
        <button class="link-btn small" :disabled="!aggregated" :title="aggregated ? '对计算结果过滤，比如 销售额求和 > 1000' : '先添加计算，才能按计算结果筛选'" @click="addHaving"><Plus /> 添加计算字段筛选</button>
        <button class="link-btn small" @click="clearAll"><Trash2 /> 一键清空</button>
        <span class="spacer" />
        <span v-if="info.mode === 'result'" class="tiny faint" title="AI 的这条查询关联了多张表或用了 WITH，只能在它的结果上继续筛选">在查询结果上编辑</span>
        <button class="btn btn-sm" :disabled="running" @click="cancel">取消</button>
        <button class="btn btn-sm btn-primary" :disabled="running || !dirty" @click="submit"><LoaderCircle v-if="running" class="spin" /> 确定</button>
      </div>
    </div>
  </div>
</template>

<style scoped>
.qe { position: relative; flex-shrink: 0; }
.qe-bar { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; min-height: 30px; font-size: calc(var(--fs) - 1px); }
.qe-src { display: inline-flex; align-items: center; gap: 4px; color: var(--text-3); margin-right: 2px; max-width: 280px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.qe-src svg { width: 13px; height: 13px; flex-shrink: 0; }
.qe-chip { display: inline-flex; align-items: center; gap: 4px; height: 24px; padding: 0 9px; border-radius: var(--radius-sm); border: 1px solid transparent; background: var(--primary-soft); color: var(--primary-text); cursor: pointer; font-size: calc(var(--fs) - 1.5px); max-width: 320px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.qe-chip:hover { border-color: var(--primary-soft-2); }
.qe-chip svg { width: 12px; height: 12px; flex-shrink: 0; }
.qe-chip.order { background: var(--red-soft); color: var(--red-text); }
.qe-chip.filter { background: var(--yellow-soft); color: var(--orange-text); }
.qe-chip.lock { background: var(--bg-muted); color: var(--text-3); }
.qe-plus { display: inline-flex; align-items: center; justify-content: center; width: 24px; height: 24px; border-radius: var(--radius-sm); border: 1px solid var(--primary-soft-2); background: var(--primary-soft); color: var(--primary-text); cursor: pointer; }
.qe-plus svg { width: 14px; height: 14px; }
.qe-sep { width: 1px; height: 12px; background: var(--border); }
.link-btn.strong { font-weight: 650; }

.qe-panel { position: absolute; z-index: 6; top: calc(100% + 6px); left: 0; right: 0; max-height: 340px; overflow: auto; background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-md); box-shadow: var(--shadow-lg); padding: 10px 12px 0; }
.qe-sec { display: grid; grid-template-columns: 84px minmax(0, 1fr); gap: 10px; padding: 8px 0; border-bottom: 1px dashed var(--divider); }
.qe-k { color: var(--text-3); font-size: calc(var(--fs) - 1px); padding-top: 4px; }
.qe-v { min-width: 0; display: flex; flex-direction: column; gap: 6px; }
.qe-items { display: flex; flex-wrap: wrap; gap: 6px; align-items: center; }
.qe-item { display: inline-flex; align-items: center; gap: 4px; padding: 2px 4px 2px 8px; border: 1px solid var(--border); border-radius: var(--radius-sm); background: var(--bg-muted); max-width: 100%; }
.qe-item-l { font-size: calc(var(--fs) - 1px); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; max-width: 180px; flex-shrink: 0; }
.qe-time { gap: 8px; align-items: center; }
.qe-mini { width: 104px; }
.qe-x { display: inline-flex; align-items: center; justify-content: center; width: 20px; height: 20px; border: none; background: none; color: var(--text-4); cursor: pointer; border-radius: var(--radius-sm); }
.qe-x:hover { color: var(--red-text); background: var(--red-soft); }
.qe-x svg { width: 12px; height: 12px; }
.qe-pick { width: 220px; }
.qe-row { display: grid; grid-template-columns: 16px 14px minmax(0, 1.2fr) minmax(0, 0.9fr) minmax(0, 1.6fr) auto; gap: 6px; align-items: center; }
.qe-sec[data-sec="having"] .qe-row { grid-template-columns: 16px minmax(0, 1.2fr) minmax(0, 0.9fr) minmax(0, 1.6fr) auto; }
.qe-row-s { grid-template-columns: minmax(0, 1.4fr) minmax(0, 0.8fr) auto; }
.qe-idx { color: var(--text-4); font-size: calc(var(--fs) - 1.5px); text-align: right; }
.qe-ico { width: 13px; height: 13px; color: var(--text-4); }
.qe-val { position: relative; min-width: 0; }
.qe-val .input { width: 100%; }
.qe-sug { position: absolute; z-index: 7; top: calc(100% + 2px); left: 0; right: 0; max-height: 180px; overflow: auto; background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-sm); box-shadow: var(--shadow-md); padding: 2px; }
.qe-sug-i { display: flex; align-items: center; gap: 6px; width: 100%; padding: 5px 8px; border: none; background: none; cursor: pointer; text-align: left; border-radius: var(--radius-sm); font-size: calc(var(--fs) - 1px); color: var(--text); }
.qe-sug-i:hover { background: var(--bg-hover); }
.qe-sug-i.on { color: var(--primary-text); }
.qe-sug-i svg { width: 12px; height: 12px; flex-shrink: 0; }
.qe-sug-i .ellipsis { flex: 1; min-width: 0; }
.qe-fixed { display: flex; align-items: center; gap: 6px; padding: 4px 8px; border-radius: var(--radius-sm); background: var(--bg-muted); font-size: calc(var(--fs) - 1.5px); color: var(--text-2); min-width: 0; }
.qe-fixed svg { width: 12px; height: 12px; flex-shrink: 0; color: var(--text-4); }
.qe-fixed .mono { flex: 1; min-width: 0; }
.qe-date { width: 150px; }
.qe-num { width: 80px; }
.qe-foot { position: sticky; bottom: 0; display: flex; align-items: center; flex-wrap: wrap; gap: 4px 14px; padding: 10px 0; background: var(--bg-elev); }
</style>
