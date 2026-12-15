<script setup lang="ts">
/**
 * 排行榜：名次 + 名称 + 细条 + 数值。前三名带皇冠（金 / 银 / 铜只是装饰，名次本身写在数字里）。
 * 按传进来的顺序排名（报表里默认按数值从高到低排）；多个系列时用第一个显示的系列。
 */
import { computed } from 'vue'
import { Crown } from 'lucide-vue-next'
import { fmtValue, type ChartSpec } from './chartOptions'

const props = withDefaults(defineProps<{ chart: ChartSpec; height?: number }>(), { height: 300 })

const first = computed(() => props.chart?.series?.[0] || { name: '', data: [] as any[] })
const rows = computed(() => (props.chart?.categories || []).map((c, i) => ({ name: String(c ?? ''), value: first.value.data?.[i] })))
const max = computed(() => Math.max(0, ...rows.value.map((r) => Math.abs(Number(r.value)) || 0)))
function pct(v: any) {
  const n = Math.abs(Number(v))
  return max.value > 0 && isFinite(n) ? Math.max(1.5, (n / max.value) * 100) : 0
}
const dim = computed(() => props.chart?.x_label || '名称')
const medal = ['金', '银', '铜']
</script>

<template>
  <div class="rank" :style="{ maxHeight: height + 'px' }" role="table" :aria-label="chart.title || '排行榜'">
    <div class="rank-row rank-headrow" role="row">
      <span role="columnheader">排名</span>
      <span role="columnheader" class="ellipsis">{{ dim }}</span>
      <span role="columnheader" class="ellipsis num">{{ first.name }}{{ chart.unit ? `（${chart.unit}）` : '' }}</span>
    </div>
    <div v-for="(r, i) in rows" :key="i" class="rank-row" role="row" :title="`第 ${i + 1} 名：${r.name}，${fmtValue(r.value, chart.unit)}`">
      <span class="rank-no" role="cell" :class="i < 3 ? 'top top' + (i + 1) : ''">
        <Crown v-if="i < 3" class="crown" :aria-label="medal[i] + '冠'" />
        <b>{{ i + 1 }}</b>
      </span>
      <span class="rank-main" role="cell">
        <span class="rank-name ellipsis">{{ r.name }}</span>
        <span class="rank-bar" aria-hidden="true"><i :style="{ width: pct(r.value) + '%' }" /></span>
      </span>
      <span class="rank-val num" role="cell">{{ fmtValue(r.value, chart.unit) }}</span>
    </div>
    <div v-if="!rows.length" class="empty-box">没有可排名的数据</div>
  </div>
</template>

<style scoped>
.rank { overflow: auto; min-width: 0; }
.rank-row { display: grid; grid-template-columns: 52px minmax(0, 1fr) auto; align-items: center; gap: 12px; padding: 7px 6px; border-bottom: 1px solid var(--divider); }
.rank-row:last-child { border-bottom: none; }
.rank-row:not(.rank-headrow):hover { background: var(--bg-hover); }
.rank-headrow { position: sticky; top: 0; z-index: 1; padding-top: 4px; padding-bottom: 6px; background: var(--bg-elev); font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.num { text-align: right; font-variant-numeric: tabular-nums; }
.rank-no { display: inline-flex; align-items: center; gap: 3px; color: var(--text-3); font-variant-numeric: tabular-nums; }
.rank-no b { display: inline-flex; align-items: center; justify-content: center; min-width: 22px; height: 22px; padding: 0 5px; border-radius: 999px; background: var(--bg-muted); font-weight: 600; font-size: calc(var(--fs) - 1.5px); color: var(--text-2); }
.rank-no.top b { background: transparent; padding: 0; min-width: 0; font-size: var(--fs); color: var(--text); }
.crown { width: 17px; height: 17px; flex-shrink: 0; }
.top1 .crown { color: #e0a100; fill: #f6c945; }
.top2 .crown { color: #8b95a3; fill: #c9d0d9; }
.top3 .crown { color: #b46b37; fill: #dca079; }
.rank-main { display: flex; flex-direction: column; gap: 5px; min-width: 0; }
.rank-name { color: var(--text); }
.rank-bar { display: block; height: 6px; border-radius: 3px; background: var(--bg-muted); overflow: hidden; }
.rank-bar i { display: block; height: 100%; border-radius: 3px; background: var(--viz-single, var(--viz-1)); -webkit-print-color-adjust: exact; print-color-adjust: exact; }
.rank-val { color: var(--text); font-weight: 600; white-space: nowrap; }
</style>
