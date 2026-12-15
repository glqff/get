import type { ChartSpec } from './chartOptions'

/**
 * 数据总结：从图表数据里直接算（不经过大模型），描述总和 / 平均值，以及每个分组里最大、最小的成员。
 * - 二次编辑后的图表带着完整结果（raw + measures_meta），能按每个分组分别总结；
 * - AI 原来的图表只有类目和系列，按 x 轴总结。
 * 平均值、最大值、最小值、去重计数这类不能直接相加的计算，不给总和。
 */

export interface SummaryLine { text: string; parts: { t: string; strong?: boolean }[] }

const ADDITIVE = new Set(['sum', 'count'])
const PCT = /率|占比|比例|比率|%|％|pct|percent|ratio|rate|平均|均值|avg/i

function num(v: any): number | null {
  if (v === null || v === undefined || v === '' || typeof v === 'boolean') return null
  const n = typeof v === 'number' ? v : Number(String(v).replace(/,/g, ''))
  return Number.isFinite(n) ? n : null
}

export function fmtNum(n: number): string {
  const r = Math.round(n * 100) / 100
  return r.toLocaleString('zh-CN', { minimumFractionDigits: Number.isInteger(r) ? 0 : 2, maximumFractionDigits: 2 })
}

function line(...parts: (string | [string])[]): SummaryLine {
  const ps = parts.map((p) => (Array.isArray(p) ? { t: p[0], strong: true } : { t: p }))
  return { text: ps.map((p) => p.t).join(''), parts: ps }
}

function extremes(members: Map<string, number>): { max: [string, number]; min: [string, number] } | null {
  let max: [string, number] | null = null
  let min: [string, number] | null = null
  for (const [k, v] of members) {
    if (max === null || v > max[1]) max = [k, v]
    if (min === null || v < min[1]) min = [k, v]
  }
  return max && min ? { max, min } : null
}

function memberLine(dim: string, measure: string, ex: { max: [string, number]; min: [string, number] }): SummaryLine {
  if (ex.max[0] === ex.min[0]) return line('从', [dim], '看，只有一个成员 ', [ex.max[0]], '，', [measure], ' 为 ', [fmtNum(ex.max[1])])
  return line('从', [dim], '看，成员值为 ', [ex.max[0]], ' 的 ', [measure], ' 最大，最大值为 ', [fmtNum(ex.max[1])],
    '；成员值为 ', [ex.min[0]], ' 的 ', [measure], ' 最小，最小值为 ', [fmtNum(ex.min[1])])
}

/** 带完整结果的图表（二次编辑后）：按每个分组分别总结 */
function fromRaw(c: ChartSpec): SummaryLine[] {
  const raw = c.raw!
  const metas = c.measures_meta || []
  const mN = metas.length
  const dimN = raw.columns.length - mN
  if (!mN || dimN < 0 || !raw.rows.length) return []
  const out: SummaryLine[] = []
  metas.slice(0, 3).forEach((m, k) => {
    const ci = dimN + k
    const vals = raw.rows.map((r) => num(r[ci])).filter((v): v is number => v !== null)
    if (!vals.length) return
    const additive = ADDITIVE.has(m.agg || '')
    const sum = vals.reduce((a, b) => a + b, 0)
    if (additive) out.push(line([m.label], ' 的总和为 ', [fmtNum(sum)], '，平均值为 ', [fmtNum(sum / vals.length)]))
    else out.push(line([m.label], ' 的平均值为 ', [fmtNum(sum / vals.length)], '（这个计算不能直接相加，不给总和）'))
    if (dimN > 1 && !additive) {
      // 多个分组、又不能相加（去重计数、平均值……）：不按单个分组汇总，指出最大、最小的那个组合
      let max: [string, number] | null = null
      let min: [string, number] | null = null
      for (const r of raw.rows) {
        const v = num(r[ci])
        if (v === null) continue
        const key = raw.columns.slice(0, dimN).map((c, i) => `${c} ${r[i] ?? '（空）'}`).join('、')
        if (max === null || v > max[1]) max = [key, v]
        if (min === null || v < min[1]) min = [key, v]
      }
      if (max && min && max[0] !== min[0]) {
        out.push(line([max[0]], ' 的 ', [m.label], ' 最大，为 ', [fmtNum(max[1])], '；', [min[0]], ' 最小，为 ', [fmtNum(min[1])]))
      }
    }
    for (let d = 0; d < Math.min(dimN, 3); d++) {
      // 只有一个分组时每个成员就是一行；多个分组时只有能相加的计算才能按成员汇总
      if (dimN > 1 && !additive) continue
      const members = new Map<string, number>()
      for (const r of raw.rows) {
        const v = num(r[ci])
        if (v === null) continue
        const key = r[d] === null || r[d] === undefined || r[d] === '' ? '（空）' : String(r[d])
        members.set(key, (members.get(key) || 0) + v)
      }
      const ex = extremes(members)
      if (ex && members.size > 1) out.push(memberLine(raw.columns[d], m.label, ex))
    }
  })
  return out
}

/** AI 原来的图表：按 x 轴的类目总结每个系列 */
function fromSeries(c: ChartSpec): SummaryLine[] {
  const out: SummaryLine[] = []
  const cats = (c.categories || []).map((x) => String(x))
  for (const s of (c.series || []).slice(0, 3)) {
    const vals = s.data.map(num)
    const ok = vals.filter((v): v is number => v !== null)
    if (!ok.length) continue
    const sum = ok.reduce((a, b) => a + b, 0)
    if (PCT.test(s.name)) out.push(line([s.name], ' 的平均值为 ', [fmtNum(sum / ok.length)]))
    else out.push(line([s.name], ' 的总和为 ', [fmtNum(sum)], '，平均值为 ', [fmtNum(sum / ok.length)]))
    const members = new Map<string, number>()
    vals.forEach((v, i) => { if (v !== null && cats[i] !== undefined) members.set(cats[i], v) })
    const ex = extremes(members)
    if (ex && members.size > 1) out.push(memberLine(c.x_label || '维度', s.name, ex))
  }
  return out
}

export function summarizeChart(c?: ChartSpec | null): SummaryLine[] {
  if (!c) return []
  if (c.raw?.columns?.length && c.measures_meta?.length) return fromRaw(c)
  return fromSeries(c)
}
