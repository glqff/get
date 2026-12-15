/**
 * 指标图表：把取数结果（各层的「维度值… + 各指标的值…」）变成要画的东西。
 *   - 柱状 / 折线 / 饼图 → ChartSpec（和收藏的图表同一种描述，交给 ChartView 画）；
 *   - 明细表 → 表格（维度列 + 指标列，一行一个维度组合，原样列出）；
 *   - 交叉表 → PivotModel（行维度 × 列维度，带小计、每列合计和总计；小计 / 总计是单独查出来的，不是把明细加起来）。
 * 纯函数，不碰界面。
 */
import type { ChartSpec } from '@/components/chart/chartOptions'
import { DATE_DIM, testCond, type DimRef, type FilterCond, type MetricChartType, type MetricResult } from '@/api/report'

export interface MetricMeta { key: string; name: string; unit: string }

export interface PivotCell { text: string; rowspan: number; colspan: number }
export interface PivotRow {
  kind: 'leaf' | 'sub' | 'total'
  /** 行维度那几格；被上面的格子合并掉的不放 */
  cells: PivotCell[]
  /** 按「列分组 × 指标」平铺：values[g * 指标数 + k] */
  values: (number | null)[]
}
export interface PivotModel {
  rowHeads: string[]
  colHead: string
  /** 列分组：有列维度时是各个列值（最后可能是「合计」）；没有列维度时只有一组 */
  groups: { label: string; total?: boolean }[]
  metrics: MetricMeta[]
  rows: PivotRow[]
}

export type MetricView =
  | { kind: 'chart'; chart: ChartSpec; notes: string[] }
  | { kind: 'table'; columns: { name: string; label: string; type: string }[]; rows: any[][]; notes: string[] }
  | { kind: 'pivot'; pivot: PivotModel; notes: string[] }
  | { kind: 'empty'; message: string; notes: string[] }

const MAX_SERIES = 8
const MAX_PIVOT_COLS = 24
const MAX_PIVOT_ROWS = 300

const isNil = (v: any) => v === null || v === undefined
/** 维度值的显示：空值写「（空）」 */
export const dimText = (v: any) => (isNil(v) || v === '' ? '（空）' : String(v))
const num = (v: any) => (typeof v === 'number' && isFinite(v) ? v : 0)
const keyOf = (vals: any[]) => JSON.stringify(vals.map((v) => (isNil(v) ? null : String(v))))
const sameSet = (a: number[], b: number[]) => a.length === b.length && [...a].sort().join(',') === [...b].sort().join(',')

export function metricMetas(res: MetricResult): MetricMeta[] {
  return (res.metrics || []).map((m) => ({ key: m.key, name: m.name, unit: m.unit || '' }))
}
/** 各指标单位一样时用这个单位；不一样时为空（并提示共用一条坐标轴） */
function commonUnit(ms: MetricMeta[]): { unit: string; mixed: string[] } {
  const units = [...new Set(ms.map((m) => m.unit || ''))]
  return units.length === 1 ? { unit: units[0], mixed: [] } : { unit: '', mixed: units.map((u) => u || '无单位') }
}
const isDate = (d?: DimRef) => d?.field === DATE_DIM

/** 第一层（明细）的行，按指标上的过滤条件筛过 */
function leafRows(res: MetricResult, nd: number, valueConds: { k: number; c: FilterCond }[]): any[][] {
  const rows = res.levels?.[0]?.rows || []
  if (!valueConds.length) return rows
  return rows.filter((r) => valueConds.every((x) => testCond(r[nd + x.k], x.c)))
}

function baseNotes(res: MetricResult, valueConds: { k: number; c: FilterCond }[], kind: MetricChartType): string[] {
  const out: string[] = []
  if (res.levels?.[0]?.truncated) out.push(`结果太多，只取到了前 ${(res.levels[0].rows || []).length} 行`)
  if (valueConds.length && kind === 'pivot') out.push('指标上的过滤条件只作用在明细行上，小计、合计按全部数据计算')
  ;(res.notes || []).forEach((n) => out.push(n))
  return out
}

/**
 * 柱状 / 折线 / 饼图：
 *   - 没放维度：一个类目「合计」，每个指标一个系列；
 *   - 1 个维度：维度值做类目，每个指标一个系列；
 *   - 2 个维度（只有 1 个指标时）：第一个做类目，第二个拆成系列（最多画 8 个，按数值大小取）。
 */
function toChart(res: MetricResult, ct: 'bar' | 'line' | 'pie', valueConds: { k: number; c: FilterCond }[]): MetricView {
  const ms = metricMetas(res)
  const dims = res.dims || []
  const nd = dims.length
  const notes = baseNotes(res, valueConds, ct)
  const rows = leafRows(res, nd, valueConds)
  const { unit, mixed } = commonUnit(ms)
  if (mixed.length && ct !== 'pie') notes.push(`各指标的单位不同（${mixed.join('、')}），画在同一条坐标轴上不好比较，可以分成两个组件`)
  const base = { type: ct, alt_types: [ct], unit, title: ms.map((m) => m.name).join('、') }

  if (nd === 0) {
    const r = rows[0] || []
    return { kind: 'chart', notes, chart: { ...base, x_label: '时间范围', categories: ['合计'], series: ms.map((m, k) => ({ name: m.name, data: [r[k] ?? null] })) } }
  }
  if (nd === 1 || ms.length > 1) {
    // 2 个维度却有多个指标（存的设置超出了）：按第一个维度画
    const cats: any[] = []
    const byCat = new Map<string, (number | null)[]>()
    rows.forEach((r) => {
      const k = keyOf([r[0]])
      if (byCat.has(k)) return
      cats.push(r[0])
      byCat.set(k, ms.map((_, i) => r[nd + i] ?? null))
    })
    return {
      kind: 'chart', notes,
      chart: {
        ...base,
        x_label: dims[0].label || dims[0].field,
        categories: cats.map(dimText),
        series: ms.map((m, i) => ({ name: m.name, data: cats.map((c) => byCat.get(keyOf([c]))?.[i] ?? null) })),
      },
    }
  }
  // 1 个指标 × 2 个维度：类目 × 系列
  const xs: any[] = []
  const xTotal = new Map<string, number>()
  const ss: any[] = []
  const sTotal = new Map<string, number>()
  const cell = new Map<string, number | null>()
  rows.forEach((r) => {
    const kx = keyOf([r[0]])
    const ks = keyOf([r[1]])
    if (!xTotal.has(kx)) { xs.push(r[0]); xTotal.set(kx, 0) }
    if (!sTotal.has(ks)) { ss.push(r[1]); sTotal.set(ks, 0) }
    xTotal.set(kx, (xTotal.get(kx) || 0) + num(r[2]))
    sTotal.set(ks, (sTotal.get(ks) || 0) + num(r[2]))
    cell.set(kx + '|' + ks, r[2] ?? null)
  })
  // 类目：日期按时间顺序，其余按数值从大到小（只用来排顺序）
  if (isDate(dims[0])) xs.sort((a, b) => String(a).localeCompare(String(b)))
  else xs.sort((a, b) => (xTotal.get(keyOf([b])) || 0) - (xTotal.get(keyOf([a])) || 0))
  if (isDate(dims[1])) ss.sort((a, b) => String(a).localeCompare(String(b)))
  else ss.sort((a, b) => (sTotal.get(keyOf([b])) || 0) - (sTotal.get(keyOf([a])) || 0))
  const shown = ss.slice(0, MAX_SERIES)
  if (ss.length > MAX_SERIES) notes.push(`「${dims[1].label || dims[1].field}」有 ${ss.length} 个值，图上只画了${isDate(dims[1]) ? '前' : '数值最大的'} ${MAX_SERIES} 个，明细可以换成交叉表看`)
  return {
    kind: 'chart', notes,
    chart: {
      ...base,
      x_label: dims[0].label || dims[0].field,
      categories: xs.map(dimText),
      series: shown.map((s) => ({ name: dimText(s), data: xs.map((x) => cell.get(keyOf([x]) + '|' + keyOf([s])) ?? null) })),
    },
  }
}

/** 明细表：维度列 + 指标列，一行一个维度组合 */
function toTable(res: MetricResult, valueConds: { k: number; c: FilterCond }[]): MetricView {
  const ms = metricMetas(res)
  const dims = res.dims || []
  const rows = leafRows(res, dims.length, valueConds)
  return {
    kind: 'table',
    notes: baseNotes(res, valueConds, 'detail'),
    columns: [
      ...dims.map((d) => ({ name: d.field, label: d.label || d.field, type: isDate(d) ? 'date' : 'varchar' })),
      ...ms.map((m) => ({ name: m.key, label: m.name + (m.unit ? `（${m.unit}）` : ''), type: 'decimal' })),
    ],
    rows,
  }
}

/** 交叉表 */
export function buildPivot(res: MetricResult, nRows: number, nCols: number, totals: boolean, valueConds: { k: number; c: FilterCond }[]): { pivot: PivotModel; notes: string[] } {
  const ms = metricMetas(res)
  const n = ms.length
  const dims = res.dims || []
  const notes = baseNotes(res, valueConds, 'pivot')
  const rowDims = dims.slice(0, nRows)
  const colDim = nCols ? dims[nRows] : undefined
  // 各层：按维度下标集合找；key = 这一层的维度值（按下标从小到大）
  const maps = new Map<string, Map<string, (number | null)[]>>()
  const levelMap = (idx: number[]) => {
    const id = [...idx].sort((a, b) => a - b).join(',')
    if (maps.has(id)) return maps.get(id) || null
    const lv = (res.levels || []).find((l) => sameSet(l.dims || [], idx))
    if (!lv) {
      maps.set(id, new Map())
      return null
    }
    const order = lv.dims || []
    const m = new Map<string, (number | null)[]>()
    const k = order.length
    const rows = id === Array.from({ length: nRows + nCols }, (_, i) => i).join(',') && valueConds.length
      ? (lv.rows || []).filter((r) => valueConds.every((x) => testCond(r[k + x.k], x.c)))
      : lv.rows || []
    rows.forEach((r) => {
      // 按下标从小到大排维度值，查的时候也这样拼 key
      const vals = order.map((d, i) => ({ d, v: r[i] })).sort((a, b) => a.d - b.d).map((x) => x.v)
      m.set(keyOf(vals), r.slice(k, k + n).map((v) => (typeof v === 'number' ? v : null)))
    })
    maps.set(id, m)
    return m
  }
  const rowIdx = Array.from({ length: nRows }, (_, i) => i)
  const all = [...rowIdx, ...(nCols ? [nRows] : [])]
  const leaf = levelMap(all) || new Map()
  const get = (idx: number[], vals: any[]) => levelMap(idx)?.get(keyOf(vals)) || null

  // 列值
  let colVals: any[] = []
  if (colDim) {
    const seen = new Map<string, any>()
    const sum = new Map<string, number>()
    leaf.forEach((v, k) => {
      const vals = JSON.parse(k) as any[]
      const c = vals[nRows]
      const ck = keyOf([c])
      if (!seen.has(ck)) seen.set(ck, c)
      sum.set(ck, (sum.get(ck) || 0) + num(v[0]))
    })
    colVals = [...seen.values()]
    if (isDate(colDim)) colVals.sort((a, b) => String(a).localeCompare(String(b)))
    else {
      const tot = (c: any) => {
        const t = get([nRows], [c])
        return t ? num(t[0]) : sum.get(keyOf([c])) || 0
      }
      colVals.sort((a, b) => tot(b) - tot(a))
    }
    if (colVals.length > MAX_PIVOT_COLS) {
      notes.push(`「${colDim.label || colDim.field}」有 ${colVals.length} 个值，只显示了${isDate(colDim) ? '前' : '数值最大的'} ${MAX_PIVOT_COLS} 列`)
      colVals = colVals.slice(0, MAX_PIVOT_COLS)
    }
  }
  const groups: PivotModel['groups'] = colDim ? colVals.map((c) => ({ label: dimText(c) })) : [{ label: '' }]
  const withTotalCol = !!colDim && totals
  if (withTotalCol) groups.push({ label: '合计', total: true })

  /** 一行的数值：rowVals 是这一行在 idxRows 这几个行维度上的值 */
  const lineValues = (idxRows: number[], rowVals: any[]): (number | null)[] => {
    const out: (number | null)[] = []
    if (colDim) {
      colVals.forEach((c) => {
        const v = get([...idxRows, nRows], [...rowVals, c])
        for (let k = 0; k < n; k++) out.push(v ? v[k] : null)
      })
      if (withTotalCol) {
        const v = get(idxRows, rowVals)
        for (let k = 0; k < n; k++) out.push(v ? v[k] : null)
      }
    } else {
      const v = get(idxRows, rowVals)
      for (let k = 0; k < n; k++) out.push(v ? v[k] : null)
    }
    return out
  }
  /** 排序用的数：行合计（第一个指标），没有就把各列加起来 */
  const rowScore = (idxRows: number[], rowVals: any[]) => {
    const t = colDim ? get(idxRows, rowVals) : null
    if (t && typeof t[0] === 'number') return t[0]
    const vals = lineValues(idxRows, rowVals)
    let s = 0
    for (let g = 0; g < (colDim ? colVals.length : 1); g++) s += num(vals[g * n])
    return s
  }
  const order = (list: any[][], d: DimRef | undefined, idxRows: number[]) => {
    if (isDate(d)) return list.sort((a, b) => String(a[a.length - 1]).localeCompare(String(b[b.length - 1])))
    const score = new Map(list.map((t) => [keyOf(t), rowScore(idxRows, t)] as [string, number]))
    return list.sort((a, b) => (score.get(keyOf(b)) || 0) - (score.get(keyOf(a)) || 0))
  }

  const rows: PivotRow[] = []
  if (nRows === 0) {
    rows.push({ kind: colDim ? 'leaf' : 'total', cells: [{ text: '合计', rowspan: 1, colspan: 1 }], values: lineValues([], []) })
    return { pivot: { rowHeads: [''], colHead: colDim ? colDim.label || colDim.field : '', groups, metrics: ms, rows }, notes }
  }
  // 明细行的行维度组合
  const tuples = new Map<string, any[]>()
  leaf.forEach((_, k) => {
    const t = (JSON.parse(k) as any[]).slice(0, nRows)
    tuples.set(keyOf(t), t)
  })
  let leafCount = 0
  if (nRows === 1) {
    const list = order([...tuples.values()], rowDims[0], rowIdx)
    for (const t of list) {
      if (leafCount >= MAX_PIVOT_ROWS) break
      leafCount++
      rows.push({ kind: 'leaf', cells: [{ text: dimText(t[0]), rowspan: 1, colspan: 1 }], values: lineValues(rowIdx, t) })
    }
  } else {
    // 两个行维度：按第一个分组，组内是明细，组尾是小计
    const groupsOf = new Map<string, any[][]>()
    tuples.forEach((t) => {
      const g = keyOf([t[0]])
      if (!groupsOf.has(g)) groupsOf.set(g, [])
      groupsOf.get(g)!.push(t)
    })
    // 组的顺序：日期按时间；其余按小计从大到小，没算小计时把组里各行加起来
    const heads = [...groupsOf.values()].map((ts) => [ts[0][0]])
    if (isDate(rowDims[0])) heads.sort((a, b) => String(a[0]).localeCompare(String(b[0])))
    else {
      const score = new Map(heads.map((h) => {
        const sub = get([0], [h[0]])
        const s = sub && typeof sub[0] === 'number' ? sub[0] : (groupsOf.get(keyOf([h[0]])) || []).reduce((a, t) => a + rowScore(rowIdx, t), 0)
        return [keyOf(h), s] as [string, number]
      }))
      heads.sort((a, b) => (score.get(keyOf(b)) || 0) - (score.get(keyOf(a)) || 0))
    }
    for (const h of heads) {
      if (leafCount >= MAX_PIVOT_ROWS) break
      const ts = order(groupsOf.get(keyOf([h[0]])) || [], rowDims[1], rowIdx).slice(0, MAX_PIVOT_ROWS - leafCount)
      leafCount += ts.length
      const span = ts.length + (totals ? 1 : 0)
      ts.forEach((t, i) => {
        const cells: PivotCell[] = i === 0 ? [{ text: dimText(t[0]), rowspan: span, colspan: 1 }] : []
        cells.push({ text: dimText(t[1]), rowspan: 1, colspan: 1 })
        rows.push({ kind: 'leaf', cells, values: lineValues(rowIdx, t) })
      })
      if (totals) rows.push({ kind: 'sub', cells: [{ text: '小计', rowspan: 1, colspan: 1 }], values: lineValues([0], [h[0]]) })
    }
  }
  if (tuples.size > leafCount) notes.push(`行太多，只显示了前 ${leafCount} 行（共 ${tuples.size} 行）`)
  if (totals && tuples.size) rows.push({ kind: 'total', cells: [{ text: '总计', rowspan: 1, colspan: nRows }], values: lineValues([], []) })
  return {
    pivot: { rowHeads: rowDims.map((d) => d.label || d.field), colHead: colDim ? colDim.label || colDim.field : '', groups, metrics: ms, rows },
    notes,
  }
}

/** 取数结果 → 要画的东西。nRows / nCols 是交叉表的行、列维度个数（和请求时的维度顺序一致：先行后列） */
export function metricView(
  res: MetricResult, ct: MetricChartType, nRows: number, nCols: number, totals: boolean, valueConds: { k: number; c: FilterCond }[],
): MetricView {
  if (!res || !(res.metrics || []).length) return { kind: 'empty', message: '没有取到数据', notes: [] }
  if (ct === 'detail') return toTable(res, valueConds)
  if (ct === 'pivot') {
    const { pivot, notes } = buildPivot(res, nRows, nCols, totals, valueConds)
    return { kind: 'pivot', pivot, notes }
  }
  if (ct === 'pie' && (res.dims || []).length !== 1) return { kind: 'empty', message: '饼图要放 1 个维度（扇区）和 1 个指标', notes: [] }
  return toChart(res, ct, valueConds)
}

/** 表格里的数字：小于 1 的保留 4 位小数，其余 2 位 */
export function fmtCell(v: any): string {
  if (isNil(v) || v === '') return '-'
  if (typeof v !== 'number') return String(v)
  return v.toLocaleString('zh-CN', { maximumFractionDigits: Math.abs(v) < 1 ? 4 : 2 })
}
