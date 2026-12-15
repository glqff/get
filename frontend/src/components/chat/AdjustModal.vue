<script setup lang="ts">
/**
 * 用户干预：不改问题，只改时间范围 / 筛选条件 / 图表类型，然后重新查询。
 * 提交的 overrides 会随问题一起发给主 Agent，在「数据过滤」之前生效，再生成 SQL。
 */
import { reactive, watch } from 'vue'
import { Plus, Trash2 } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import type { ChatTurn, Overrides, TurnResult } from '@/api/chat'
import { toast } from '@/components/ui/toast'

const props = defineProps<{ open: boolean; turn: ChatTurn | null }>()
const emit = defineEmits<{ close: []; submit: [o: Overrides] }>()

const OPS = ['=', '!=', 'in', 'like', '>', '>=', '<', '<='].map((o) => ({ label: o, value: o }))
const CHARTS = [
  { label: '自动', value: '' }, { label: '折线图', value: 'line' }, { label: '柱状图', value: 'bar' },
  { label: '饼图', value: 'pie' }, { label: '帕累托图', value: 'pareto' },
]

const form = reactive({
  start: '', end: '',
  filters: [] as { column: string; op: string; value: string; label: string }[],
  chartType: '',
  filtersTouched: false,
})

function iso(d: Date) {
  const p = (n: number) => (n < 10 ? '0' + n : '' + n)
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
}
function preset(days: number) {
  const end = new Date()
  const start = new Date(end.getTime() - (days - 1) * 86400000)
  form.start = iso(start)
  form.end = iso(end)
}
function thisMonth() {
  const now = new Date()
  form.start = iso(new Date(now.getFullYear(), now.getMonth(), 1))
  form.end = iso(now)
}

watch(() => props.open, (v) => {
  if (!v || !props.turn) return
  const r = (props.turn.result || {}) as TurnResult
  form.start = r.time_range?.start || ''
  form.end = r.time_range?.end || ''
  form.filters = (r.filters || [])
    .filter((f) => f.column && f.source !== 'harness' && f.value !== null && f.value !== undefined)
    .map((f) => ({
      column: String(f.column), op: String(f.op || '=').toLowerCase(), label: f.label || '',
      value: Array.isArray(f.value) ? f.value.join(',') : String(f.value),
    }))
  form.chartType = ''
  form.filtersTouched = false
})

function add() {
  form.filters.push({ column: '', op: '=', value: '', label: '' })
  form.filtersTouched = true
}
function remove(i: number) {
  form.filters.splice(i, 1)
  form.filtersTouched = true
}

function submit() {
  const o: Overrides = {}
  if (form.start && form.end) {
    if (form.start > form.end) return toast.warning('开始日期不能晚于结束日期')
    o.timeRange = { start: form.start, end: form.end, label: `${form.start} ~ ${form.end}` }
  }
  if (form.filtersTouched) {
    const bad = form.filters.find((f) => !f.column.trim() || !f.value.trim())
    if (bad) return toast.warning('筛选条件的字段和取值都要填写')
    o.filters = form.filters.map((f) => ({
      column: f.column.trim(), op: f.op,
      value: f.op === 'in' ? f.value.split(/[,，]/).map((x) => x.trim()).filter(Boolean) : f.value.trim(),
    }))
  }
  if (form.chartType) o.chartType = form.chartType
  if (!o.timeRange && !o.filters && !o.chartType) return toast.warning('没有要调整的内容')
  emit('submit', o)
}
</script>

<template>
  <Modal :open="open" title="调整筛选后重新查询" :subtitle="turn?.question" width="620px" @close="emit('close')">
    <div class="field">
      <label>时间范围</label>
      <div class="row wrap">
        <input v-model="form.start" type="date" class="input" style="width: 160px" aria-label="开始日期" />
        <span class="muted">至</span>
        <input v-model="form.end" type="date" class="input" style="width: 160px" aria-label="结束日期" />
        <span class="spacer" />
        <button class="btn btn-sm" @click="preset(7)">最近 7 天</button>
        <button class="btn btn-sm" @click="preset(30)">最近 30 天</button>
        <button class="btn btn-sm" @click="thisMonth">本月</button>
      </div>
      <span class="hint">时间范围受数据过滤 Harness 的上限约束，超出时会自动收窄。</span>
    </div>

    <div class="field">
      <label>筛选条件</label>
      <div v-for="(f, i) in form.filters" :key="i" class="f-row">
        <input v-model="f.column" class="input mono" placeholder="字段名或业务词，如 priority_name" @input="form.filtersTouched = true" />
        <Select v-model="f.op" :options="OPS" size="md" style="width: 92px" @change="form.filtersTouched = true" />
        <input v-model="f.value" class="input" :placeholder="f.op === 'in' ? '多个值用逗号分隔' : '取值'" @input="form.filtersTouched = true" />
        <button class="icon-btn danger" title="删除这个条件" @click="remove(i)"><Trash2 /></button>
      </div>
      <div v-if="!form.filters.length" class="empty-box" style="padding: 12px">当前没有筛选条件</div>
      <div><button class="btn btn-sm" style="margin-top: 8px" @click="add"><Plus /> 添加条件</button></div>
      <span class="hint">这里只列出可以修改的条件；Harness 的行级过滤规则由管理员配置，始终生效。</span>
    </div>

    <div class="field" style="margin-bottom: 0">
      <label>图表类型</label>
      <div class="segmented" style="align-self: flex-start">
        <button v-for="c in CHARTS" :key="c.value" :class="{ active: form.chartType === c.value }" @click="form.chartType = c.value">{{ c.label }}</button>
      </div>
    </div>

    <template #footer>
      <button class="btn" @click="emit('close')">取消</button>
      <button class="btn btn-primary" @click="submit">重新查询</button>
    </template>
  </Modal>
</template>

<style scoped>
.f-row { display: grid; grid-template-columns: minmax(0, 1.1fr) 92px minmax(0, 1fr) auto; gap: 8px; align-items: center; margin-bottom: 8px; }
@media (max-width: 640px) { .f-row { grid-template-columns: 1fr 92px; } }
</style>
