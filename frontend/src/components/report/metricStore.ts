/**
 * 指标图表在组件之间共享的状态：
 *   - 各组件最近一次取数的结果（右侧面板显示实际时间范围、SQL）；
 *   - 重新取数的信号（整张报表 / 单个组件）；
 *   - 指标库（一分钟内复用，换了空间重新拉）；
 *   - 正在拖的指标 / 维度（拖拽经过时 dataTransfer 读不到内容，靠这里判断能不能放）。
 */
import { reactive, ref } from 'vue'
import { session } from '@/api/http'
import { reportApi, type DimRef, type MetricFields, type MetricResult } from '@/api/report'

export interface MetricRun { result: MetricResult | null; error: string; at: number }
export const metricRuns = reactive(new Map<string, MetricRun>())

export const metricReload = reactive({ all: 0, ticks: {} as Record<string, number> })
/** 重新取数：传组件 id 只刷这一个，不传刷整张报表的指标图表 */
export function reloadMetric(id?: string) {
  if (id) metricReload.ticks[id] = (metricReload.ticks[id] || 0) + 1
  else metricReload.all++
}

let cache: { key: string; at: number; p: Promise<MetricFields> } | null = null
export function loadMetricFields(force = false): Promise<MetricFields> {
  const key = String(session.spaceId || '')
  if (!force && cache && cache.key === key && Date.now() - cache.at < 60_000) return cache.p
  const p = reportApi.metricFields()
  const mine = { key, at: Date.now(), p }
  cache = mine
  p.catch(() => {
    if (cache === mine) cache = null
  })
  return p
}

/** 拖动中的东西：指标（id）或维度（从指标库拖来，或者从某个格子里拖出来） */
export type MetricDrag = { kind: 'metric'; id: number; from?: 'metrics' } | { kind: 'dim'; dim: DimRef; from?: 'dims' | 'colDims' } | null
export const metricDrag = ref<MetricDrag>(null)
