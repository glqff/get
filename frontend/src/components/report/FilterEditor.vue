<script setup lang="ts">
/**
 * 过滤条件编辑：每条条件 = 字段 + 运算符 + 值（为空 / 不为空不用填值），多条之间是「并且」。
 * 字段来自组件的数据（图表的维度和系列、表格的列）；数值字段给大于 / 小于这些，文字字段给包含 / 属于这些。
 * 条件里的字段在当前数据里找不到时（比如换过收藏）保留并标出来，不悄悄删掉。
 */
import { computed } from 'vue'
import { Plus, X } from 'lucide-vue-next'
import Select from '@/components/ui/Select.vue'
import { FILTER_OPS, type DataField, type FilterCond, type FilterOp } from '@/api/report'

const props = withDefaults(defineProps<{ modelValue?: FilterCond[]; fields: DataField[]; max?: number }>(), { max: 10 })
const emit = defineEmits<{ 'update:modelValue': [v: FilterCond[]] }>()

const list = computed(() => props.modelValue || [])
const KIND_LABEL: Record<string, string> = { dim: '维度', measure: '数值', number: '数值', text: '文字' }
const numeric = (k?: string) => k === 'measure' || k === 'number'

function kindOf(field: string) {
  return props.fields.find((f) => f.name === field)?.kind
}
function fieldOptions(c: FilterCond) {
  const opts = props.fields.map((f) => ({ label: f.name, value: f.name, sub: KIND_LABEL[f.kind] }))
  if (c.field && !props.fields.some((f) => f.name === c.field)) opts.unshift({ label: c.field, value: c.field, sub: '当前数据里没有这个字段' })
  return opts
}
function opOptions(c: FilterCond) {
  const k = kindOf(c.field)
  const isNum = numeric(k)
  return FILTER_OPS.filter((o) => (k === undefined ? true : isNum ? o.forNumber : o.forText)).map((o) => ({ label: o.label, value: o.value }))
}
const needsValue = (op: FilterOp) => op !== 'null' && op !== 'notnull'
function defaultOp(field: string): FilterOp {
  return numeric(kindOf(field)) ? '>' : 'contains'
}

function update(i: number, patch: Partial<FilterCond>) {
  const next = list.value.map((c, k) => {
    if (k !== i) return c
    const n = { ...c, ...patch }
    // 换了字段：运算符不再适用时换成这个字段的默认运算符
    if (patch.field !== undefined && !opOptions(n).some((o) => o.value === n.op)) n.op = defaultOp(n.field)
    if (!needsValue(n.op)) delete n.value
    else if (n.value === undefined) n.value = ''
    return n
  })
  emit('update:modelValue', next)
}
function add() {
  if (list.value.length >= props.max) return
  const f = props.fields.find((x) => !list.value.some((c) => c.field === x.name)) || props.fields[0]
  if (!f) return
  emit('update:modelValue', [...list.value, { field: f.name, op: defaultOp(f.name), value: '' }])
}
function remove(i: number) {
  emit('update:modelValue', list.value.filter((_, k) => k !== i))
}
const missing = (c: FilterCond) => !!c.field && !props.fields.some((f) => f.name === c.field)
const placeholder = (c: FilterCond) => (c.op === 'in' ? '多个值用逗号分隔' : numeric(kindOf(c.field)) ? '数值' : '文字或日期，如 2026-11-01')
</script>

<template>
  <div class="fe">
    <div v-for="(c, i) in list" :key="i" class="fe-cond" :class="{ missing: missing(c) }">
      <div class="fe-line">
        <span class="fe-and">{{ i === 0 ? '当' : '并且' }}</span>
        <!-- Select 有两个根节点（按钮 + 弹层），class 落不到按钮上，所以外面包一层定宽 -->
        <div class="fe-field">
          <Select :model-value="c.field" :options="fieldOptions(c)" size="sm" label="过滤字段" searchable @update:model-value="(v: any) => update(i, { field: String(v) })" />
        </div>
        <button type="button" class="icon-btn sm" title="删除这条条件" aria-label="删除这条条件" @click="remove(i)"><X /></button>
      </div>
      <div class="fe-line">
        <div class="fe-op" :class="{ wide: !needsValue(c.op) }">
          <Select :model-value="c.op" :options="opOptions(c)" size="sm" label="运算符" @update:model-value="(v: any) => update(i, { op: v })" />
        </div>
        <input
          v-if="needsValue(c.op)" class="input input-sm fe-val" :value="c.value || ''" maxlength="200" :placeholder="placeholder(c)" aria-label="比较的值"
          @input="update(i, { value: ($event.target as HTMLInputElement).value })"
        />
      </div>
      <p v-if="missing(c)" class="fe-warn">当前数据里没有「{{ c.field }}」，这条条件不生效</p>
      <p v-else-if="needsValue(c.op) && !(c.value || '').trim()" class="fe-warn muted">填上值后生效</p>
    </div>
    <button v-if="list.length < max && fields.length" type="button" class="link-btn small" @click="add"><Plus /> 添加条件</button>
    <p v-if="!fields.length" class="fe-empty">这里没有可以过滤的字段。</p>
  </div>
</template>

<style scoped>
.fe { display: flex; flex-direction: column; gap: 8px; }
.fe-cond { display: flex; flex-direction: column; gap: 6px; padding: 8px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-elev); }
.fe-cond.missing { border-style: dashed; }
.fe-line { display: flex; align-items: center; gap: 6px; min-width: 0; }
.fe-and { flex-shrink: 0; width: 30px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.fe-field { flex: 1; min-width: 0; }
.fe-op { width: 112px; flex-shrink: 0; min-width: 0; }
.fe-op.wide { flex: 1; width: auto; }
.fe-val { flex: 1; min-width: 0; }
.fe-warn { margin: 0; font-size: calc(var(--fs) - 2px); color: var(--orange-text, var(--text-3)); }
.fe-warn.muted { color: var(--text-4); }
.fe-empty { margin: 0; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
</style>
