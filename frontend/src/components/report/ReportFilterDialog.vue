<script setup lang="ts">
/**
 * 创建 / 编辑筛选器：
 *   1. 类型：日期、数值（整数、小数）、文本；
 *   2. 字段：从报表里各组件的数据里挑，挑一个会把有这个字段的组件都勾上；
 *   3. 绑定的组件：可以多选，也可以只留几个；每个组件可以换成用它自己的另一个字段（例如一个叫「日期」、一个叫「统计日期」）；
 *   4. 默认值：打开报表时按它筛选；不设就是看全部。
 * 指标卡、文本、章节、SQL、分析建议不能绑定，列表里不出现。
 */
import { computed, reactive, ref, watch } from 'vue'
import { Trash2 } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import FilterValueEditor from './FilterValueEditor.vue'
import { toast } from '@/components/ui/toast'
import {
  DATE_DIM, RFILTER_BIND_MAX, RFILTER_TYPES, bindableFields, normFilterValue, rfilterTypeLabel, uid,
  type BindField, type ReportFilter, type ReportItem, type RFilterBinding, type RFilterType,
} from '@/api/report'
import { candidateValues } from './filterValues'

/** 能绑定的组件：kind 是类型标签（柱状图、表格…），tab 是所在 Tab 页的名字 */
export interface FilterWidget { item: ReportItem; title: string; kind: string; tab?: string }

const props = defineProps<{
  open: boolean
  /** 编辑的筛选器；新建时为 null */
  filter: ReportFilter | null
  widgets: FilterWidget[]
  /** 报表里的全部组件（找文本筛选器的候选值） */
  items: ReportItem[]
  /** 报表里已有几个筛选器（新建时起默认名） */
  count: number
}>()
const emit = defineEmits<{ close: []; save: [f: ReportFilter]; remove: [id: string] }>()

const form = reactive({ title: '', type: 'date' as RFilterType, bind: [] as RFilterBinding[], hasDef: false, def: null as any })
const quick = ref('')
let loading = false

watch(() => props.open, (v) => {
  if (!v) return
  loading = true
  const f = props.filter
  Object.assign(form, f
    ? { title: f.title, type: f.type, bind: f.bind.map((b) => ({ ...b })), hasDef: !!f.def, def: f.def ? JSON.parse(JSON.stringify(f.def)) : null }
    : { title: '', type: 'date', bind: [], hasDef: false, def: null })
  // 编辑时：绑定的组件都用同一个字段，就把它显示在「字段」里
  const shared = f ? [...new Set(f.bind.map((b) => b.field))] : []
  quick.value = shared.length === 1 ? shared[0] : ''
  // 等 type 的 watch 跑过再放开（打开时不清默认值）
  queueMicrotask(() => { loading = false })
})

const fieldsCache = computed(() => new Map(props.widgets.map((w) => [w.item.id, bindableFields(w.item, form.type)] as [string, BindField[]])))
const fieldsOf = (w: FilterWidget) => fieldsCache.value.get(w.item.id) || []
const usable = computed(() => props.widgets.filter((w) => fieldsOf(w).length))

// 换了类型：留下新类型下还能用的绑定，默认值清掉（值的写法不一样）
watch(() => form.type, () => {
  if (loading) return
  form.bind = form.bind.filter((b) => {
    const w = props.widgets.find((x) => x.item.id === b.w)
    return !!w && fieldsOf(w).some((f) => f.name === b.field)
  })
  form.hasDef = false
  form.def = null
  quick.value = ''
})

/** 各组件里同名字段的汇总：挑一个就把有它的组件都勾上 */
const fieldOptions = computed(() => {
  const m = new Map<string, { label: string; n: number }>()
  props.widgets.forEach((w) => fieldsOf(w).forEach((f) => {
    const x = m.get(f.name) || { label: f.label, n: 0 }
    x.n++
    m.set(f.name, x)
  }))
  return [...m.entries()]
    .sort((a, b) => b[1].n - a[1].n)
    .map(([name, x]) => ({ label: x.label, value: name, sub: `${x.n} 个组件有` + (name === DATE_DIM ? '（指标图表）' : '') }))
})
function pickField(name: string) {
  quick.value = name
  const hit = props.widgets.filter((w) => fieldsOf(w).some((f) => f.name === name))
  // 已经勾上的其他组件保留；有这个字段的组件统一改用它
  const rest = form.bind.filter((b) => !hit.some((w) => w.item.id === b.w))
  form.bind = [...rest, ...hit.map((w) => ({ w: w.item.id, field: name }))].slice(0, RFILTER_BIND_MAX)
  if (!form.title.trim()) form.title = name === DATE_DIM ? '日期' : fieldOptions.value.find((o) => o.value === name)?.label || name
}
const bindOf = (w: FilterWidget) => form.bind.find((b) => b.w === w.item.id)
function toggle(w: FilterWidget) {
  if (bindOf(w)) {
    form.bind = form.bind.filter((b) => b.w !== w.item.id)
    return
  }
  if (form.bind.length >= RFILTER_BIND_MAX) {
    toast.warning(`一个筛选器最多绑定 ${RFILTER_BIND_MAX} 个组件`)
    return
  }
  const fs = fieldsOf(w)
  // 优先用上面挑的字段、或者已绑定组件里最常用的字段
  const common = form.bind.map((b) => b.field)
  const f = fs.find((x) => x.name === quick.value) || fs.find((x) => common.includes(x.name)) || fs[0]
  if (f) form.bind = [...form.bind, { w: w.item.id, field: f.name }]
}
function setField(w: FilterWidget, field: string) {
  form.bind = form.bind.map((b) => (b.w === w.item.id ? { ...b, field } : b))
}
function bindAll() {
  const common = new Set(form.bind.map((b) => b.field))
  if (quick.value) common.add(quick.value)
  const next: RFilterBinding[] = []
  let skipped = 0
  for (const w of usable.value) {
    const cur = bindOf(w)
    if (cur) next.push(cur)
    else {
      const fs = fieldsOf(w)
      // 同名字段优先；日期换个名字也是同一回事，没有同名的就用它的第一个日期字段；
      // 数值、文本不猜（渠道筛选器不该绑到「状态」上），除非还没挑字段、也没勾任何组件
      const f = fs.find((x) => x.name === quick.value) || fs.find((x) => common.has(x.name)) || (form.type === 'date' || !common.size ? fs[0] : undefined)
      if (f) next.push({ w: w.item.id, field: f.name })
      else skipped++
    }
    if (next.length >= RFILTER_BIND_MAX) break
  }
  form.bind = next
  if (skipped) toast.info(`有 ${skipped} 个组件没有同名的字段，没自动绑上；需要的话手动勾选，再选用它的哪个字段`)
}

const typeHint = computed(() => RFILTER_TYPES.find((t) => t.value === form.type)?.hint || '')
const hasMetricDate = computed(() => form.type === 'date' && form.bind.some((b) => b.field === DATE_DIM))
const hasFavDate = computed(() => form.type === 'date' && form.bind.some((b) => b.field !== DATE_DIM))
const cands = computed(() => (form.type === 'text' && form.hasDef ? candidateValues(props.items, form.bind) : []))

function save() {
  if (!form.bind.length) {
    toast.warning('至少勾选一个要绑定的组件')
    return
  }
  const def = form.hasDef ? normFilterValue(form.type, form.def) : null
  if (form.hasDef && !def) {
    toast.warning('默认值还没填完整；不需要默认值就选「不设」')
    return
  }
  const title = form.title.trim() || (quick.value ? (quick.value === DATE_DIM ? '日期' : quick.value) : `筛选器 ${props.count + 1}`)
  emit('save', { id: props.filter?.id || 'f' + uid().slice(1), title: title.slice(0, 30), type: form.type, bind: form.bind.slice(0, RFILTER_BIND_MAX), ...(def ? { def } : {}) })
}
</script>

<template>
  <Modal
    :open="open" :title="filter ? '编辑筛选器' : '创建筛选器'" width="720px"
    subtitle="筛选器放在报表顶部：选一个字段，绑定报表里要跟着它筛的图表（可以多选，也可以只选几个），查看报表的人改值后这些图表一起变。"
    @close="emit('close')"
  >
    <div class="fd">
      <div class="fd-grid">
        <div class="field">
          <label for="fd-title">名称</label>
          <input id="fd-title" v-model="form.title" class="input" maxlength="30" placeholder="例如：日期、渠道、工单量（不填就用字段名）" />
        </div>
        <div class="field">
          <label>类型</label>
          <div class="segmented fd-types" role="radiogroup" aria-label="筛选器类型">
            <button
              v-for="t in RFILTER_TYPES" :key="t.value" type="button" role="radio" :aria-checked="form.type === t.value" :class="{ active: form.type === t.value }"
              @click="form.type = t.value"
            >{{ t.label }}</button>
          </div>
        </div>
      </div>
      <p class="hint">{{ typeHint }}</p>

      <div class="field">
        <label>字段</label>
        <div class="fd-quick">
          <div class="fd-quick-sel">
            <Select
              :model-value="quick" :options="fieldOptions" size="sm" searchable :placeholder="fieldOptions.length ? `选一个${rfilterTypeLabel(form.type)}字段，自动勾上有它的组件` : `报表里没有${rfilterTypeLabel(form.type)}字段`"
              label="按字段绑定组件" :disabled="!fieldOptions.length" @update:model-value="(v: any) => pickField(String(v))"
            />
          </div>
          <button type="button" class="btn btn-sm" :disabled="!usable.length" @click="bindAll">全部能用的都绑上</button>
        </div>
      </div>

      <div class="field">
        <label>绑定的组件 <span class="muted small">已选 {{ form.bind.length }} 个</span></label>
        <div class="fd-list" role="list">
          <div v-for="w in widgets" :key="w.item.id" class="fd-row" :class="{ on: !!bindOf(w), off: !fieldsOf(w).length }" role="listitem">
            <label class="fd-check">
              <input type="checkbox" :checked="!!bindOf(w)" :disabled="!fieldsOf(w).length" :aria-label="`绑定「${w.title}」`" @change="toggle(w)" />
              <span class="tag">{{ w.kind }}</span>
              <span class="fd-title ellipsis" :title="w.title">{{ w.title }}</span>
              <span v-if="w.tab" class="tiny faint nowrap">{{ w.tab }}</span>
            </label>
            <div v-if="bindOf(w)" class="fd-field">
              <Select
                :model-value="bindOf(w)!.field" :options="fieldsOf(w).map((f) => ({ label: f.label, value: f.name }))" size="sm"
                :label="`「${w.title}」用哪个字段筛`" @update:model-value="(v: any) => setField(w, String(v))"
              />
            </div>
            <span v-else-if="!fieldsOf(w).length" class="tiny faint nowrap">没有{{ rfilterTypeLabel(form.type) }}字段</span>
          </div>
          <p v-if="!widgets.length" class="fd-empty">报表里还没有能筛选的图表或表格。</p>
        </div>
        <span class="hint">能绑定的是收藏的图表（含趋势卡、漏斗图、排行榜）和表格、指标图表；指标卡、文本、SQL、分析建议不跟着筛。</span>
        <span v-if="hasMetricDate" class="hint">指标图表绑定「数据时间」：按筛选的日期重新取数（最长一年）。</span>
        <span v-if="hasFavDate" class="hint">收藏的图表和表格只能在已有的数据里筛；要换成别的时间段，用工具栏的「数据时间」重新取数。</span>
      </div>

      <div class="field">
        <label>默认值</label>
        <div class="segmented fd-def" role="radiogroup" aria-label="默认值">
          <button type="button" role="radio" :aria-checked="!form.hasDef" :class="{ active: !form.hasDef }" @click="form.hasDef = false">不设（看全部）</button>
          <button type="button" role="radio" :aria-checked="form.hasDef" :class="{ active: form.hasDef }" @click="form.hasDef = true">设置默认值</button>
        </div>
        <div v-if="form.hasDef" class="fd-defbox">
          <FilterValueEditor :key="`${filter?.id || 'new'}-${form.type}`" v-model="form.def" :type="form.type" :candidates="cands" />
        </div>
        <span class="hint">打开报表时按默认值筛选；看报表的人可以临时改成别的值，只影响自己，不保存。</span>
      </div>
    </div>

    <template #footer>
      <button v-if="filter" type="button" class="btn btn-danger-ghost" style="margin-right: auto" @click="emit('remove', filter.id)"><Trash2 /> 删除筛选器</button>
      <button type="button" class="btn" @click="emit('close')">取消</button>
      <button type="button" class="btn btn-primary" @click="save">{{ filter ? '保存' : '创建' }}</button>
    </template>
  </Modal>
</template>

<style scoped>
.fd { display: flex; flex-direction: column; gap: 4px; }
.fd-grid { display: grid; grid-template-columns: minmax(0, 1fr) auto; gap: 12px; align-items: end; }
.field { margin-bottom: 10px; }
.field > label { display: flex; align-items: baseline; gap: 8px; margin-bottom: 6px; font-size: calc(var(--fs) - 1px); font-weight: 500; }
.hint { display: block; margin: 0 0 6px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); line-height: 1.6; }
.field .hint { margin-top: 6px; margin-bottom: 0; }
.fd-types button, .fd-def button { min-width: 64px; }
.fd-quick { display: flex; align-items: center; gap: 8px; }
.fd-quick-sel { flex: 1; min-width: 0; }
.fd-list { display: flex; flex-direction: column; max-height: 300px; overflow: auto; border: 1px solid var(--border); border-radius: var(--radius-md); }
.fd-row { display: flex; align-items: center; gap: 10px; min-height: 40px; padding: 4px 10px; border-bottom: 1px solid var(--divider); }
.fd-row:last-child { border-bottom: none; }
.fd-row.on { background: var(--primary-soft); }
.fd-row.off { opacity: .55; }
.fd-check { display: flex; align-items: center; gap: 8px; flex: 1; min-width: 0; cursor: pointer; }
.fd-row.off .fd-check { cursor: default; }
.fd-check input { accent-color: var(--primary); flex-shrink: 0; margin: 0; }
.fd-title { min-width: 0; }
.fd-field { width: 200px; flex-shrink: 0; }
.fd-empty { margin: 0; padding: 14px; color: var(--text-3); font-size: calc(var(--fs) - 1px); }
.fd-defbox { margin-top: 8px; padding: 10px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--bg-elev); }
@media (max-width: 640px) {
  .fd-grid { grid-template-columns: 1fr; }
  .fd-row { flex-wrap: wrap; }
  .fd-field { width: 100%; }
}
</style>
