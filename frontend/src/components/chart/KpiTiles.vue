<script setup lang="ts">
/** 关键数字（指标卡）：问数结果页与报表共用。数值用文字色，涨跌只用箭头表示方向，不用红绿表达好坏。 */
import { Minus, TrendingDown, TrendingUp } from 'lucide-vue-next'
import { thousands } from '@/utils/format'

export interface KpiItem { label: string; value: any; unit?: string; sub?: string | null; trend?: 'up' | 'down' | 'flat' | string }

withDefaults(defineProps<{ kpis: KpiItem[]; flat?: boolean }>(), { flat: false })

function show(v: any) {
  return typeof v === 'number' ? thousands(v) : String(v ?? '-')
}
</script>

<template>
  <div class="kpis" :class="{ flat }">
    <div v-for="(k, i) in kpis" :key="i" class="kpi">
      <div class="kpi-label ellipsis" :title="k.label">{{ k.label }}</div>
      <div class="kpi-value">
        <TrendingUp v-if="k.trend === 'up'" class="kpi-trend" aria-label="上升" />
        <TrendingDown v-else-if="k.trend === 'down'" class="kpi-trend" aria-label="下降" />
        <!-- 没有可比的上一周期时数值本身就是「—」，不再画一个持平的横线 -->
        <Minus v-else-if="k.trend === 'flat' && k.value !== '—'" class="kpi-trend" aria-label="持平" />
        <span>{{ show(k.value) }}</span><span v-if="k.unit" class="kpi-unit">{{ k.unit }}</span>
      </div>
      <div v-if="k.sub" class="kpi-sub ellipsis" :title="k.sub">{{ k.sub }}</div>
    </div>
  </div>
</template>

<style scoped>
.kpis { display: grid; grid-template-columns: repeat(auto-fit, minmax(168px, 1fr)); gap: 10px; }
.kpi { background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-lg); padding: 11px 14px; min-width: 0; }
/* flat：放在已有卡片里时不再套一层边框 */
.kpis.flat .kpi { border: none; background: var(--bg-muted); border-radius: var(--radius); }
.kpi-label { font-size: calc(var(--fs) - 1px); color: var(--text-3); }
.kpi-value { display: flex; align-items: baseline; gap: 4px; margin-top: 2px; font-size: calc(var(--fs) + 9px); font-weight: 650; letter-spacing: -0.02em; font-variant-numeric: tabular-nums; color: var(--text); }
.kpi-unit { font-size: calc(var(--fs) - 1px); font-weight: 500; color: var(--text-3); letter-spacing: 0; }
.kpi-trend { width: 16px; height: 16px; color: var(--text-3); align-self: center; flex-shrink: 0; }
.kpi-sub { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); margin-top: 1px; }
</style>
