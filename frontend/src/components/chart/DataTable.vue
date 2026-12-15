<script setup lang="ts">
/**
 * Excel 式数据表：行号列、网格线、表头吸顶、数值右对齐、点击表头排序、单元格选中。
 * columns 可以是字符串数组，也可以是 [{name, label, type}]；rows 为二维数组。
 */
import { computed, ref } from 'vue'
import { ArrowDown, ArrowUp } from 'lucide-vue-next'

type Col = string | { name: string; label?: string; type?: string }
const props = withDefaults(defineProps<{ columns: Col[]; rows: any[][]; maxHeight?: number; showIndex?: boolean; masked?: string[] }>(), { maxHeight: 420, showIndex: true })

const cols = computed(() => (props.columns || []).map((c) => (typeof c === 'string' ? { name: c, label: c, type: '' } : { name: c.name, label: c.label || c.name, type: c.type || '' })))
const sortBy = ref<{ name: string; dir: 1 | -1 } | null>(null)
const sort = computed<{ i: number; dir: 1 | -1 } | null>(() => {
  const s = sortBy.value
  if (!s) return null
  const i = cols.value.findIndex((c) => c.name === s.name)
  return i >= 0 ? { i, dir: s.dir } : null
})
const sel = ref<string>('')

const numeric = computed(() => cols.value.map((c, i) => {
  if (/int|decimal|double|float|number|bigint/i.test(c.type)) return true
  const sample = (props.rows || []).slice(0, 20).map((r) => r[i]).filter((v) => v !== null && v !== undefined && v !== '')
  return sample.length > 0 && sample.every((v) => typeof v === 'number')
}))

const view = computed(() => {
  const rows = (props.rows || []).map((r, i) => ({ r, i }))
  const s = sort.value
  if (!s) return rows
  return [...rows].sort((a, b) => {
    const x = a.r[s.i], y = b.r[s.i]
    if (x === y) return 0
    if (x === null || x === undefined) return 1
    if (y === null || y === undefined) return -1
    if (typeof x === 'number' && typeof y === 'number') return (x - y) * s.dir
    return String(x).localeCompare(String(y), 'zh-CN', { numeric: true }) * s.dir
  })
})

function toggleSort(i: number) {
  const name = cols.value[i]?.name
  if (!name) return
  if (!sort.value || sort.value.i !== i) sortBy.value = { name, dir: 1 }
  else if (sort.value.dir === 1) sortBy.value = { name, dir: -1 }
  else sortBy.value = null
}
function show(v: any) {
  if (v === null || v === undefined) return ''
  if (typeof v === 'number') return v.toLocaleString('zh-CN', { maximumFractionDigits: 6 })
  if (typeof v === 'object') return JSON.stringify(v)
  return String(v)
}
</script>

<template>
  <div class="dt-wrap" :style="{ maxHeight: maxHeight + 'px' }">
    <table class="dt">
      <thead>
        <tr>
          <th v-if="showIndex" class="idx" />
          <th v-for="(c, i) in cols" :key="i" :class="{ num: numeric[i] }" :title="c.name" @click="toggleSort(i)">
            <span class="th-in">
              <span class="ellipsis">{{ c.label }}</span>
              <ArrowUp v-if="sort && sort.i === i && sort.dir === 1" />
              <ArrowDown v-else-if="sort && sort.i === i && sort.dir === -1" />
            </span>
          </th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="(row, ri) in view" :key="row.i">
          <td v-if="showIndex" class="idx">{{ ri + 1 }}</td>
          <td
            v-for="(c, ci) in cols" :key="ci"
            :class="{ num: numeric[ci], sel: sel === row.i + ':' + ci, nil: row.r[ci] === null || row.r[ci] === undefined }"
            :title="show(row.r[ci])" @click="sel = row.i + ':' + ci"
          >{{ row.r[ci] === null || row.r[ci] === undefined ? 'NULL' : show(row.r[ci]) }}</td>
        </tr>
        <tr v-if="!view.length"><td :colspan="cols.length + (showIndex ? 1 : 0)" class="none">没有数据</td></tr>
      </tbody>
    </table>
  </div>
</template>

<style scoped>
.dt-wrap { overflow: auto; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-elev); }
.dt { border-collapse: separate; border-spacing: 0; width: max-content; min-width: 100%; font-size: calc(var(--fs) - 0.5px); }
.dt th, .dt td { border-right: 1px solid var(--divider); border-bottom: 1px solid var(--divider); padding: 5px 10px; max-width: 280px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.dt th { position: sticky; top: 0; z-index: 2; background: var(--bg-muted); color: var(--text-2); font-weight: 600; text-align: left; cursor: pointer; user-select: none; border-bottom: 1px solid var(--border); }
.dt th:hover { background: var(--bg-hover); }
.th-in { display: inline-flex; align-items: center; gap: 4px; max-width: 100%; }
.th-in svg { width: 12px; height: 12px; flex-shrink: 0; color: var(--primary-text); }
.dt .idx { position: sticky; left: 0; z-index: 1; width: 44px; min-width: 44px; text-align: center; background: var(--bg-muted); color: var(--text-4); font-variant-numeric: tabular-nums; cursor: default; border-right: 1px solid var(--border); }
.dt thead .idx { z-index: 3; }
.dt td.num, .dt th.num { text-align: right; font-variant-numeric: tabular-nums; }
.dt th.num .th-in { flex-direction: row-reverse; }
.dt tbody tr:hover td:not(.idx) { background: var(--bg-hover); }
.dt td.sel { outline: 2px solid var(--primary); outline-offset: -2px; background: var(--primary-soft) !important; }
.dt td.nil { color: var(--text-4); font-style: italic; }
.dt td.none { text-align: center; color: var(--text-4); padding: 24px; }
</style>
