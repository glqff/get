/**
 * 文本筛选器的候选值：绑定的各组件里这个字段出现过的值。
 * 收藏类组件取快照里的值；指标图表取最近一次取数结果里的值——结果可能已经被筛过，
 * 所以把这次打开报表以来见过的值都记下来，换了筛选值之后候选也不会变少。
 */
import { metricRuns } from './metricStore'
import { favFieldValues, type ReportItem, type RFilterBinding } from '@/api/report'

const seen = new Map<string, Set<string>>()

function metricValues(it: ReportItem, field: string): string[] {
  const key = it.id + '\u0000' + field
  const bag = seen.get(key) || new Set<string>()
  const r = metricRuns.get(it.id)?.result
  if (r) {
    const k = (r.dims || []).findIndex((d) => (d.label || d.field) === field || d.field === field)
    if (k >= 0) {
      for (const lv of r.levels || []) {
        // 只看这一维在本层里的值（小计 / 合计层里没有这个维度时跳过）
        const pos = (lv.dims || []).indexOf(k)
        if (pos < 0) continue
        for (const row of lv.rows || []) {
          const v = row[pos]
          if (v !== null && v !== undefined && String(v).trim() !== '') bag.add(String(v).trim())
          if (bag.size >= 500) break
        }
      }
    }
  }
  seen.set(key, bag)
  return [...bag]
}

export function candidateValues(items: ReportItem[], bind: RFilterBinding[], max = 300): string[] {
  const out = new Set<string>()
  for (const b of bind) {
    const it = items.find((x) => x.id === b.w)
    if (!it) continue
    const vals = it.type === 'metric' ? metricValues(it, b.field) : favFieldValues(it, b.field, max)
    for (const v of vals) {
      out.add(v)
      if (out.size >= max) break
    }
    if (out.size >= max) break
  }
  return [...out].sort((a, b) => a.localeCompare(b, 'zh-CN', { numeric: true }))
}
