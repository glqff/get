<script setup lang="ts">
/**
 * 交叉表：行维度 × 列维度，每个列值下面是各个指标。两个行维度时按第一个分组（合并单元格），组尾是小计；最后一列是合计，最后一行是总计。
 * 小计、合计、总计都是单独按那一层查出来的（去重数、比率不能把明细加起来）。
 */
import { computed } from 'vue'
import { fmtCell, type PivotModel } from './metricView'

const props = withDefaults(defineProps<{ model: PivotModel; maxHeight?: number }>(), { maxHeight: 420 })

const n = computed(() => props.model.metrics.length)
const hasCol = computed(() => !!props.model.colHead)
/** 有列维度、又有多个指标时，表头分两行：列值 / 指标名 */
const twoRows = computed(() => hasCol.value && n.value > 1)
const unitOf = (u: string) => (u ? `（${u}）` : '')
/** 第几个数值格属于合计列 */
const totalFrom = computed(() => {
  const g = props.model.groups.findIndex((x) => x.total)
  return g < 0 ? Infinity : g * n.value
})
const caption = computed(() => {
  const parts: string[] = []
  const rows = props.model.rowHeads.filter(Boolean)
  if (rows.length) parts.push('行：' + rows.join('、'))
  if (hasCol.value) parts.push('列：' + props.model.colHead)
  parts.push('数值：' + props.model.metrics.map((m) => m.name + unitOf(m.unit)).join('、'))
  return parts.join('　')
})
</script>

<template>
  <div class="pv">
    <div class="pv-cap ellipsis" :title="caption">{{ caption }}</div>
    <div class="pv-wrap" :style="{ maxHeight: maxHeight - 22 + 'px' }">
      <table class="pv-t">
        <thead>
          <tr>
            <th v-for="(h, i) in model.rowHeads" :key="'h' + i" class="rh" :rowspan="twoRows ? 2 : 1" scope="col">{{ h }}</th>
            <template v-if="hasCol">
              <th
                v-for="(g, gi) in model.groups" :key="'g' + gi" class="gh" :class="{ tot: g.total, num: !twoRows }" :colspan="n" scope="colgroup"
                :title="g.label"
              >{{ g.label }}</th>
            </template>
            <template v-else>
              <th v-for="m in model.metrics" :key="m.key" class="num" scope="col">{{ m.name }}{{ unitOf(m.unit) }}</th>
            </template>
          </tr>
          <tr v-if="twoRows" class="sub-head">
            <template v-for="(g, gi) in model.groups" :key="'s' + gi">
              <th v-for="m in model.metrics" :key="m.key" class="num" :class="{ tot: g.total }" scope="col">{{ m.name }}{{ unitOf(m.unit) }}</th>
            </template>
          </tr>
        </thead>
        <tbody>
          <tr v-for="(r, ri) in model.rows" :key="ri" :class="r.kind">
            <th v-for="(c, ci) in r.cells" :key="ci" class="rc" scope="row" :rowspan="c.rowspan" :colspan="c.colspan" :title="c.text">{{ c.text }}</th>
            <td v-for="(v, vi) in r.values" :key="vi" class="num" :class="{ tot: vi >= totalFrom, nil: v === null }">{{ fmtCell(v) }}</td>
          </tr>
          <tr v-if="!model.rows.length">
            <td :colspan="model.rowHeads.length + model.groups.length * n" class="none">没有数据</td>
          </tr>
        </tbody>
      </table>
    </div>
  </div>
</template>

<style scoped>
.pv { min-width: 0; }
.pv-cap { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); height: 18px; line-height: 18px; margin-bottom: 4px; }
.pv-wrap { overflow: auto; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-elev); }
.pv-t { border-collapse: separate; border-spacing: 0; width: max-content; min-width: 100%; font-size: calc(var(--fs) - 0.5px); }
.pv-t th, .pv-t td { border-right: 1px solid var(--divider); border-bottom: 1px solid var(--divider); padding: 5px 10px; max-width: 220px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.pv-t thead { position: sticky; top: 0; z-index: 2; }
.pv-t thead th { background: var(--bg-muted); color: var(--text-2); font-weight: 600; text-align: left; }
.pv-t thead tr:last-child th { border-bottom: 1px solid var(--border); }
.pv-t thead .gh { text-align: center; }
.pv-t thead .gh.num { text-align: right; }
.pv-t .num { text-align: right; font-variant-numeric: tabular-nums; }
.pv-t .rc { text-align: left; font-weight: 500; color: var(--text); background: var(--bg-elev); vertical-align: top; }
.pv-t td.tot, .pv-t th.tot { background: var(--bg-muted); }
.pv-t td.nil { color: var(--text-4); }
.pv-t tbody tr.leaf:hover td { background: var(--bg-hover); }
.pv-t tr.sub th, .pv-t tr.sub td { background: var(--bg-muted); font-weight: 600; color: var(--text-2); }
.pv-t tr.total th, .pv-t tr.total td { background: var(--bg-muted); font-weight: 700; color: var(--text); border-top: 1px solid var(--border-strong); }
.pv-t td.none { text-align: center; color: var(--text-4); padding: 24px; }
</style>
