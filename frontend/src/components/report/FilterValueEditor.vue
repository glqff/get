<script setup lang="ts">
/**
 * 筛选器的值：
 *   - 日期：快捷区间（今天、昨天、最近 7 / 30 天、本月、上月），或者「最近 N 天」、起止日期；
 *   - 数值：介于（可以只填一头）、大于等于、大于、小于等于、小于、等于、不等于，整数小数都行；
 *   - 文本：属于 / 不属于（从绑定组件的数据里出现过的值里多选，也能直接输入），包含 / 不包含。
 * 只用按钮和原生输入框，不用下拉弹层：它放在筛选栏的弹层里，嵌套的弹层一点就会把外层关掉。
 * 输出的是原样的值，用之前过一遍 normFilterValue（没填完整就当「全部」）。
 */
import { computed, ref } from 'vue'
import { NUMBER_FILTER_OPS, TEXT_FILTER_OPS, dateFilterRange, normFilterValue, type DateFilterValue, type RFilterType } from '@/api/report'

const props = defineProps<{ type: RFilterType; modelValue: any; candidates?: string[] }>()
const emit = defineEmits<{ 'update:modelValue': [v: any] }>()
const v = computed<any>(() => props.modelValue || {})
const put = (x: any) => emit('update:modelValue', x)

// ---------------- 日期 ----------------
const PRESETS: { label: string; v: DateFilterValue }[] = [
  { label: '今天', v: { mode: 'recent', days: 1, end: 'today' } },
  { label: '昨天', v: { mode: 'recent', days: 1, end: 'yesterday' } },
  { label: '最近 7 天', v: { mode: 'recent', days: 7, end: 'yesterday' } },
  { label: '最近 30 天', v: { mode: 'recent', days: 30, end: 'yesterday' } },
  { label: '本月', v: { mode: 'month', offset: 0 } },
  { label: '上月', v: { mode: 'month', offset: -1 } },
]
/** 单选框分组名：页面上可能同时有两个编辑器（筛选栏的弹层和设置对话框），名字不能撞 */
const group = 'fvd-' + Math.random().toString(36).slice(2, 8)
const dateNow = computed(() => (props.type === 'date' ? (normFilterValue('date', props.modelValue) as DateFilterValue | null) : null))
/** 正在用「最近 N 天」这一行：输入 7 时不要跳成上面的「最近 7 天」快捷项 */
const custom = ref(false)
const presetOn = (p: { v: DateFilterValue }) => !custom.value && !!dateNow.value && JSON.stringify(dateNow.value) === JSON.stringify(p.v)
const onPreset = computed(() => PRESETS.some(presetOn))
const recentOn = computed(() => v.value.mode === 'recent' && (custom.value || !onPreset.value))
const fixedOn = computed(() => v.value.mode === 'fixed')
const resolved = computed(() => dateFilterRange(dateNow.value))
const tooLong = computed(() => {
  const r = resolved.value
  return !!r && (Date.parse(r.end) - Date.parse(r.start)) / 86400000 >= 366
})
function setPreset(p: { v: DateFilterValue }) {
  custom.value = false
  put({ ...p.v })
}
function setRecent(days: any, end?: string) {
  custom.value = true
  put({ mode: 'recent', days: days === '' ? '' : Number(days), end: end || (v.value.mode === 'recent' ? v.value.end : 'yesterday') || 'yesterday' })
}
function setFixed(p: { start?: string; end?: string }) {
  custom.value = false
  const cur = fixedOn.value ? v.value : { start: resolved.value?.start || '', end: resolved.value?.end || '' }
  put({ mode: 'fixed', start: cur.start || '', end: cur.end || '', ...p })
}

// ---------------- 数值 ----------------
const nOp = computed(() => (NUMBER_FILTER_OPS.some((o) => o.value === v.value.op) ? v.value.op : 'between'))
const isNum = (s: any) => !String(s ?? '').trim() || /^[-+]?(\d+\.?\d*|\.\d+)$/.test(String(s).trim().replace(/,/g, ''))
const numBad = computed(() => props.type === 'number' && (!isNum(v.value.a) || (nOp.value === 'between' && !isNum(v.value.b))))
function setNum(p: { op?: string; a?: string; b?: string }) {
  const op = p.op || nOp.value
  put({ op, a: p.a ?? v.value.a ?? '', b: op === 'between' ? p.b ?? v.value.b ?? '' : '' })
}

// ---------------- 文本 ----------------
const tOp = computed(() => (TEXT_FILTER_OPS.some((o) => o.value === v.value.op) ? v.value.op : 'in'))
const multi = computed(() => tOp.value === 'in' || tOp.value === 'notin')
const picked = computed<string[]>(() => (Array.isArray(v.value.values) ? v.value.values : []))
const pickedSet = computed(() => new Set(picked.value))
const q = ref('')
/** 打开时已经选中的值：排在列表最前面（之后勾选、取消都不挪位置，免得列表跳来跳去） */
const pinned: string[] = Array.isArray(props.modelValue?.values) ? props.modelValue.values.map(String) : []
/** 候选值：打开时选中的在前，再是新选的（可能是手动输入、不在数据里的），再是数据里出现过的；按输入过滤 */
const shown = computed(() => {
  const cands = props.candidates || []
  const candSet = new Set(cands)
  const seen = new Set<string>()
  const all: string[] = []
  for (const x of [...pinned.filter((y) => pickedSet.value.has(y) || candSet.has(y)), ...picked.value, ...cands]) {
    if (seen.has(x)) continue
    seen.add(x)
    all.push(x)
  }
  const k = q.value.trim().toLowerCase()
  return (k ? all.filter((x) => x.toLowerCase().includes(k)) : all).slice(0, 200)
})
function setText(p: { op?: string; values?: string[] }) {
  const op = p.op || tOp.value
  let values = p.values ?? picked.value
  if (op === 'contains' || op === 'notcontains') values = values.slice(0, 1)
  put({ op, values })
}
function toggle(x: string) {
  setText({ values: pickedSet.value.has(x) ? picked.value.filter((y) => y !== x) : [...picked.value, x] })
}
function addTyped(e: KeyboardEvent) {
  // 输入法选字时的回车不算
  if (e.isComposing || e.keyCode === 229) return
  e.preventDefault()
  const s = q.value.trim()
  if (!s) return
  if (!pickedSet.value.has(s)) setText({ values: [...picked.value, s] })
  q.value = ''
}
function pickShown() {
  setText({ values: [...new Set([...picked.value, ...shown.value])].slice(0, 200) })
}
</script>

<template>
  <!-- 日期 -->
  <div v-if="type === 'date'" class="fv">
    <div class="fv-chips" role="radiogroup" aria-label="快捷时间">
      <button
        v-for="p in PRESETS" :key="p.label" type="button" role="radio" :aria-checked="presetOn(p)" :class="{ active: presetOn(p) }"
        @click="setPreset(p)"
      >{{ p.label }}</button>
    </div>
    <div class="fv-row" :class="{ on: recentOn }">
      <input type="radio" :name="group" :checked="recentOn" aria-label="最近 N 天" @change="setRecent(14)" />
      <span>最近</span>
      <input
        class="input input-sm fv-days tnum" type="number" min="1" max="366" :value="recentOn ? v.days : ''" placeholder="N" aria-label="最近多少天"
        @input="setRecent(($event.target as HTMLInputElement).value)"
      />
      <span>天，截至</span>
      <select class="input input-sm fv-sel" :value="recentOn ? v.end : 'yesterday'" aria-label="截至哪天" @change="setRecent(recentOn ? v.days : 14, ($event.target as HTMLSelectElement).value)">
        <option value="yesterday">昨天</option>
        <option value="today">今天</option>
      </select>
    </div>
    <div class="fv-row" :class="{ on: fixedOn }">
      <input type="radio" :name="group" :checked="fixedOn" aria-label="固定起止日期" @change="setFixed({})" />
      <span>起止日期</span>
      <span class="fv-dates">
        <input class="input input-sm fv-date" type="date" :value="fixedOn ? v.start : ''" aria-label="开始日期" @input="setFixed({ start: ($event.target as HTMLInputElement).value })" />
        <span>~</span>
        <input class="input input-sm fv-date" type="date" :value="fixedOn ? v.end : ''" aria-label="结束日期" @input="setFixed({ end: ($event.target as HTMLInputElement).value })" />
      </span>
    </div>
    <p v-if="resolved" class="fv-tip tnum">{{ resolved.start === resolved.end ? resolved.start : resolved.start + ' ~ ' + resolved.end }}</p>
    <p v-else-if="fixedOn && v.start && v.end && v.start > v.end" class="fv-warn">开始日期不能晚于结束日期</p>
    <p v-if="tooLong" class="fv-warn">超过一年：绑定的指标图表取不了这么长的数，收藏的图表和表格照常筛选</p>
  </div>

  <!-- 数值 -->
  <div v-else-if="type === 'number'" class="fv">
    <div class="fv-chips" role="radiogroup" aria-label="比较方式">
      <button
        v-for="o in NUMBER_FILTER_OPS" :key="o.value" type="button" role="radio" :aria-checked="nOp === o.value" :class="{ active: nOp === o.value }"
        @click="setNum({ op: o.value })"
      >{{ o.label }}</button>
    </div>
    <div class="fv-line">
      <input
        class="input input-sm tnum" inputmode="decimal" maxlength="40" :value="v.a ?? ''" :placeholder="nOp === 'between' ? '最小值（可不填）' : '数值'"
        :aria-label="nOp === 'between' ? '最小值' : '数值'" @input="setNum({ a: ($event.target as HTMLInputElement).value })"
      />
      <template v-if="nOp === 'between'">
        <span class="faint">~</span>
        <input
          class="input input-sm tnum" inputmode="decimal" maxlength="40" :value="v.b ?? ''" placeholder="最大值（可不填）" aria-label="最大值"
          @input="setNum({ b: ($event.target as HTMLInputElement).value })"
        />
      </template>
    </div>
    <p v-if="numBad" class="fv-warn">请输入数字（整数或小数）</p>
    <p v-else-if="nOp === 'between'" class="fv-tip">含两头的值；只填一头就是「大于等于」或「小于等于」</p>
  </div>

  <!-- 文本 -->
  <div v-else class="fv">
    <div class="fv-chips" role="radiogroup" aria-label="匹配方式">
      <button
        v-for="o in TEXT_FILTER_OPS" :key="o.value" type="button" role="radio" :aria-checked="tOp === o.value" :class="{ active: tOp === o.value }"
        @click="setText({ op: o.value })"
      >{{ o.label }}</button>
    </div>
    <template v-if="multi">
      <input v-model="q" class="input input-sm" maxlength="200" placeholder="搜索，或输入不在列表里的值后回车添加" aria-label="搜索或添加值" @keydown.enter="addTyped" />
      <div class="fv-list" role="group" aria-label="可选的值">
        <label v-for="x in shown" :key="x" class="fv-opt">
          <input type="checkbox" :checked="pickedSet.has(x)" @change="toggle(x)" />
          <span class="ellipsis" :title="x">{{ x }}</span>
        </label>
        <p v-if="!shown.length" class="fv-empty">
          {{ q.trim() ? `没有匹配的值，回车把「${q.trim()}」加进去` : '绑定的组件里还没有取到值，可以直接输入后回车' }}
        </p>
      </div>
      <div class="fv-foot">
        <span class="tiny muted">已选 {{ picked.length }} 个</span>
        <button v-if="shown.length" type="button" class="link-btn small" @click="pickShown">全选{{ q.trim() ? '搜到的' : '' }}</button>
        <button v-if="picked.length" type="button" class="link-btn small" @click="setText({ values: [] })">清空</button>
      </div>
    </template>
    <input
      v-else class="input input-sm" maxlength="200" :value="picked[0] || ''" :placeholder="tOp === 'contains' ? '包含这段文字' : '不包含这段文字'" aria-label="文字"
      @input="setText({ values: [($event.target as HTMLInputElement).value] })"
    />
  </div>
</template>

<style scoped>
.fv { display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.fv-chips { display: flex; flex-wrap: wrap; gap: 6px; }
.fv-chips button { border: 1px solid var(--border); background: var(--bg-elev); color: var(--text-2); border-radius: var(--radius-sm); height: 26px; padding: 0 10px; font-size: calc(var(--fs) - 1.5px); cursor: pointer; }
.fv-chips button:hover { border-color: var(--border-strong); color: var(--text); }
.fv-chips button.active { background: var(--primary-soft); border-color: transparent; color: var(--primary-text); font-weight: 600; }
.fv-chips button:focus-visible { outline: none; box-shadow: var(--ring); }
.fv-row { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding: 6px 8px; border: 1px solid var(--border); border-radius: var(--radius); font-size: calc(var(--fs) - 1px); color: var(--text-2); }
.fv-row.on { border-color: var(--primary); background: var(--primary-soft); }
.fv-row input[type="radio"] { accent-color: var(--primary); margin: 0; }
.fv-days { width: 64px; }
.fv-sel { width: 76px; padding-right: 4px; }
/* 起止日期单独占一行，两个日期框平分宽度，窄的弹层里也不会挤成一高一低 */
.fv-dates { flex: 1 1 100%; display: grid; grid-template-columns: minmax(0, 1fr) auto minmax(0, 1fr); align-items: center; gap: 6px; }
.fv-date { width: 100%; min-width: 0; }
.fv-line { display: flex; align-items: center; gap: 6px; }
.fv-line .input { flex: 1; min-width: 0; }
.fv-tip { margin: 0; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.fv-warn { margin: 0; font-size: calc(var(--fs) - 1.5px); color: var(--orange-text, var(--text-3)); line-height: 1.5; }
.fv-list { display: flex; flex-direction: column; max-height: 220px; overflow: auto; padding: 4px; border: 1px solid var(--border); border-radius: var(--radius); }
.fv-opt { display: flex; align-items: center; gap: 8px; min-width: 0; padding: 5px 6px; border-radius: var(--radius-sm); cursor: pointer; font-size: calc(var(--fs) - 0.5px); }
.fv-opt:hover { background: var(--bg-hover); }
.fv-opt input { accent-color: var(--primary); flex-shrink: 0; margin: 0; }
.fv-empty { margin: 0; padding: 10px 6px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); line-height: 1.6; }
.fv-foot { display: flex; align-items: center; gap: 10px; }
.tnum { font-variant-numeric: tabular-nums; }
</style>
