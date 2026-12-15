/**
 * 把回合结果里的 chart 描述转成 ECharts option。
 * 设计约束（见 dataviz 规范）：
 * - 单一坐标轴：帕累托图用「占比 + 累计占比」共用一条 0~100% 的轴，不做双轴；
 * - 细柱（≤24px）、数据端 4px 圆角、相邻图形之间 2px 表面色间隙、2px 折线、8px 圆点带 2px 表面色描边；
 * - 网格与坐标轴是实线细线并弱化；文字一律用文字色，不用系列色；
 * - 分类色按固定顺序取用，不循环；单系列的名义分类柱全部用第 1 个色；
 * - ≥2 个系列才显示图例；悬浮提示里数值在前、名称在后，名称一律按纯文本写入（不可信数据）。
 */
import type { EChartsOption } from 'echarts'

export interface ChartSpec {
  id?: string
  type: string
  alt_types?: string[]
  title?: string
  x_label?: string
  unit?: string
  categories: any[]
  series: { name: string; data: any[] }[]
  /** 不画在图上、只在表格视图里出现的系列（不同量纲的百分比、全为 0 或重复的列） */
  extra_series?: { name: string; data: any[] }[]
  /** 数据标签：不设 = 图表自己决定；true / false = 用户在报表里强制开 / 关 */
  show_labels?: boolean
  source_step?: string
  /** 阈值参考线（指标定时任务的卡片预览）：折线 / 柱状图上画一条红色虚线 */
  threshold?: number | null
  threshold_label?: string
  /** 二次编辑后的完整结果（表格视图、数据总结用）：列名是中文表头，按「分组列…计算列」排列 */
  raw?: { columns: string[]; rows: any[][] }
  /** 两个分组时：x 轴是哪个分组、系列按哪个分组拆、画的是哪个计算 */
  pivot?: { x: string; by: string; measure: string; agg?: string }
  /** 计算列的名称和汇总方式（数据总结判断能不能相加） */
  measures_meta?: { label: string; agg?: string }[]
  /** 画图时的说明（比如只画了前 8 个系列） */
  note?: string
  /** 数据展示：标出最大值和最小值（报表里的设置，折线 / 柱状图） */
  show_extremes?: boolean
}

export interface Tokens {
  surface: string
  text: string
  text2: string
  muted: string
  grid: string
  axis: string
  font: string
  series: string[]
  /** 单系列折线 / 柱状图用的颜色（报表美化样式里设成报表主色）；不设就用第 1 个分类色。多系列、饼图、帕累托不受影响 */
  single?: string
}

export const TYPE_LABEL: Record<string, string> = {
  line: '折线', bar: '柱状', pie: '饼图', pareto: '帕累托', table: '表格',
  // 报表里才有的展示形式（不是 ECharts 画的）
  trend: '趋势卡', funnel: '漏斗', rank: '排行榜',
}
/** 报表里用 HTML 画的展示形式 */
export const HTML_TYPES = new Set(['trend', 'funnel', 'rank'])

const TIME_PATTERNS = [
  /^\d{4}[-/.年]\d{1,2}([-/.月]\d{1,2}日?)?/, // 2026-11-30、2026年11月
  /^\d{1,2}[-/月]\d{1,2}日?$/, // 11-30、11月30日
  /^\d{8}$/, // 20261130
  /^\d{4}\s*年$/,
  /^\d{4}-?W\d{1,2}$/i, // 2026-W48
  /^第?\d{1,2}周$/,
  /^\d{1,2}:\d{2}$/, // 小时
  /^(周|星期)[一二三四五六日天]$/,
  /^\d{1,2}月$/,
]

/** 类目看起来是时间：八成以上符合日期 / 周 / 月 / 小时写法 */
export function timeLike(categories: any[]): boolean {
  const xs = (categories || []).slice(0, 12).map((c) => String(c ?? '').trim()).filter(Boolean)
  if (xs.length < 2) return false
  return xs.filter((c) => TIME_PATTERNS.some((re) => re.test(c))).length >= Math.ceil(xs.length * 0.8)
}

/** 漏斗的各层：类目 × 第一个系列；只有一个类目、却有多个系列时（一行里多列的转化数据）按系列展开 */
export function funnelLayers(chart: ChartSpec): { name: string; value: number }[] {
  const cats = chart?.categories || []
  const series = chart?.series || []
  if (cats.length === 1 && series.length >= 2) return series.map((x) => ({ name: String(x.name), value: num(x.data?.[0]) }))
  const first = series[0]
  if (!first) return []
  return cats.map((c, i) => ({ name: String(c ?? ''), value: num(first.data?.[i]) }))
}

const num = (v: any) => {
  const n = typeof v === 'number' ? v : Number(v)
  return isFinite(n) ? n : 0
}

/** 坐标轴刻度：最大值到 1 万才用紧凑写法，同一条轴只用一种写法 */
function axisFormatter(max: number) {
  return (v: number) => {
    if (max < 10000) return v.toLocaleString('zh-CN', { maximumFractionDigits: 2 })
    if (Math.abs(v) >= 1e8) return (v / 1e8).toFixed(1).replace(/\.0$/, '') + '亿'
    if (Math.abs(v) >= 1e4) return (v / 1e4).toFixed(1).replace(/\.0$/, '') + '万'
    return String(v)
  }
}

export function fmtValue(v: any, unit?: string): string {
  if (v === null || v === undefined || v === '') return '-'
  const n = Number(v)
  const s = isFinite(n) ? n.toLocaleString('zh-CN', { maximumFractionDigits: 4 }) : String(v)
  return unit && unit !== '%' ? `${s} ${unit}` : unit === '%' ? `${s}%` : s
}

/** 悬浮提示：用 DOM + textContent 拼，名称来自查询结果，不能当 HTML 插入 */
function tooltipDom(t: Tokens, title: string, rows: { color?: string; name: string; value: string }[]): HTMLElement {
  const root = document.createElement('div')
  root.style.cssText = `font-family:${t.font};font-size:12px;line-height:1.5;color:${t.text};min-width:120px`
  const head = document.createElement('div')
  head.textContent = title
  head.style.cssText = `color:${t.muted};margin-bottom:4px`
  root.appendChild(head)
  rows.forEach((r) => {
    const row = document.createElement('div')
    row.style.cssText = 'display:flex;align-items:center;gap:8px;white-space:nowrap'
    if (r.color) {
      const key = document.createElement('span')
      key.style.cssText = `display:inline-block;width:10px;height:2px;border-radius:1px;background:${r.color};flex-shrink:0`
      row.appendChild(key)
    }
    const val = document.createElement('strong')
    val.textContent = r.value
    val.style.fontWeight = '600'
    const name = document.createElement('span')
    name.textContent = r.name
    name.style.color = t.muted
    row.appendChild(val)
    row.appendChild(name)
    root.appendChild(row)
  })
  return root
}

function baseTooltip(t: Tokens) {
  return {
    backgroundColor: t.surface,
    borderColor: t.grid,
    borderWidth: 1,
    padding: [8, 10],
    textStyle: { color: t.text, fontFamily: t.font, fontSize: 12 },
    extraCssText: 'box-shadow: 0 6px 16px rgba(16,24,40,.12); border-radius: 8px;',
    confine: true,
  }
}

function legend(t: Tokens, show: boolean) {
  return {
    show,
    top: 0,
    left: 0,
    itemWidth: 12,
    itemHeight: 8,
    itemGap: 14,
    icon: 'roundRect',
    textStyle: { color: t.text2, fontFamily: t.font, fontSize: 12 },
  }
}

function catAxis(t: Tokens, data: any[], boundaryGap: boolean) {
  return {
    type: 'category' as const,
    data,
    boundaryGap,
    axisLine: { lineStyle: { color: t.axis, width: 1 } },
    axisTick: { show: false },
    axisLabel: { color: t.muted, fontFamily: t.font, fontSize: 11, hideOverlap: true, margin: 10 },
  }
}

function valAxis(t: Tokens, max: number, percent = false) {
  return {
    type: 'value' as const,
    ...(percent ? { min: 0, max: 100 } : {}),
    axisLine: { show: false },
    axisTick: { show: false },
    splitLine: { lineStyle: { color: t.grid, width: 1, type: 'solid' as const } },
    axisLabel: { color: t.muted, fontFamily: t.font, fontSize: 11, formatter: percent ? '{value}%' : axisFormatter(max) },
  }
}

function looksLikeTime(categories: any[]): boolean {
  if (!categories.length) return false
  return categories.slice(0, 5).every((c) => /^\d{2,4}[-/.年]\d{1,2}([-/.月]\d{1,2})?/.test(String(c)) || /^\d{1,2}[-/]\d{1,2}$/.test(String(c)))
}

/** 把长尾折叠成「其他」，保证饼图 ≤6 块、帕累托 ≤ limit 根柱 */
function foldTail(categories: any[], data: number[], limit: number) {
  if (categories.length <= limit) return { categories: categories.map(String), data, folded: 0 }
  const head = limit - 1
  const rest = data.slice(head).reduce((a, b) => a + b, 0)
  return { categories: [...categories.slice(0, head).map(String), '其他'], data: [...data.slice(0, head), rest], folded: categories.length - head }
}

/** 一个系列里最大值、最小值的位置（两个一样时不标） */
function extremeIdx(data: any[]): { max: number; min: number } | null {
  let max = -1
  let min = -1
  data.forEach((v, k) => {
    if (v === null || v === undefined || v === '' || !isFinite(Number(v))) return
    const n = Number(v)
    if (max < 0 || n > Number(data[max])) max = k
    if (min < 0 || n < Number(data[min])) min = k
  })
  return max < 0 || min < 0 || Number(data[max]) === Number(data[min]) ? null : { max, min }
}
/** 最大值 / 最小值的标签：文字色 + 表面色底的小框，不用系列色写字 */
function extremeLabel(t: Tokens, tag: string, position: string) {
  return {
    show: true, position, distance: 6,
    color: t.text, fontFamily: t.font, fontSize: 11, fontWeight: 600 as const,
    backgroundColor: t.surface, borderColor: t.axis, borderWidth: 1, borderRadius: 4, padding: [2, 6],
    formatter: (p: any) => `${tag} ${fmtValue(p.value)}`,
  }
}

function buildBase(chart: ChartSpec, type: string, t: Tokens): EChartsOption {
  const categories = chart.categories || []
  const series = (chart.series || []).slice(0, 8)
  const unit = chart.unit || ''
  const multi = series.length > 1
  const all = series.flatMap((s) => s.data.map(num))
  const max = all.length ? Math.max(...all.map(Math.abs)) : 0
  const ring = { borderColor: t.surface, borderWidth: 2 }

  if (type === 'pie') {
    const first = series[0] || { name: '', data: [] }
    const pairs = categories.map((c, i) => ({ c, v: Math.max(0, num(first.data[i])) })).sort((a, b) => b.v - a.v)
    const f = foldTail(pairs.map((p) => p.c), pairs.map((p) => p.v), 6)
    const total = f.data.reduce((a, b) => a + b, 0) || 1
    return {
      color: t.series,
      aria: { enabled: true },
      tooltip: {
        ...baseTooltip(t),
        trigger: 'item',
        formatter: (p: any) => tooltipDom(t, first.name || chart.title || '', [
          { color: p.color, name: String(p.name), value: `${fmtValue(p.value, unit)}（${((p.value / total) * 100).toFixed(1)}%）` },
        ]),
      },
      legend: {
        ...legend(t, true),
        orient: 'vertical',
        top: 'middle',
        left: '62%',
        formatter: (name: string) => {
          const i = f.categories.indexOf(name)
          const short = name.length > 12 ? name.slice(0, 12) + '…' : name
          return i < 0 ? short : `${short}  ${((f.data[i] / total) * 100).toFixed(1)}%`
        },
      },
      series: [{
        type: 'pie',
        name: first.name,
        radius: ['0%', '70%'],
        center: ['31%', '52%'],
        // 2px 表面色间隙分隔相邻扇区，不画描边
        itemStyle: { ...ring, borderRadius: 2 },
        label: { show: chart.show_labels !== false, position: 'inside', color: '#ffffff', fontFamily: t.font, fontSize: 11, formatter: (p: any) => (p.percent >= 7 ? `${Math.round(p.percent)}%` : '') },
        labelLine: { show: false },
        emphasis: { scale: true, scaleSize: 4 },
        data: f.categories.map((c, i) => ({
          name: c,
          value: f.data[i],
          ...(c === '其他' && f.folded ? { itemStyle: { color: t.muted } } : {}),
          // 黄色扇区上用近黑色文字，其余用白色
          ...(i === 3 && !(c === '其他' && f.folded) ? { label: { color: '#0b0b0b' } } : {}),
        })),
      }],
    } as EChartsOption
  }

  if (type === 'pareto') {
    const first = series[0] || { name: '', data: [] }
    const pairs = categories.map((c, i) => ({ c, v: Math.max(0, num(first.data[i])) })).sort((a, b) => b.v - a.v)
    const f = foldTail(pairs.map((p) => p.c), pairs.map((p) => p.v), 16)
    const total = f.data.reduce((a, b) => a + b, 0) || 1
    const share = f.data.map((v) => +((v / total) * 100).toFixed(2))
    let acc = 0
    const cum = f.data.map((v) => { acc += v; return +((acc / total) * 100).toFixed(2) })
    return {
      color: t.series,
      aria: { enabled: true },
      grid: { left: 8, right: 16, top: 34, bottom: 6, containLabel: true },
      legend: legend(t, true),
      tooltip: {
        ...baseTooltip(t),
        trigger: 'axis',
        axisPointer: { type: 'shadow', shadowStyle: { color: t.grid, opacity: 0.45 } },
        formatter: (ps: any) => {
          const i = ps[0].dataIndex
          return tooltipDom(t, String(f.categories[i]), [
            { name: first.name || '数值', value: fmtValue(f.data[i], unit) },
            { color: t.series[0], name: '占比', value: share[i].toFixed(1) + '%' },
            { color: t.series[1], name: '累计占比', value: cum[i].toFixed(1) + '%' },
          ])
        },
      },
      xAxis: { ...catAxis(t, f.categories, true), axisLabel: { ...catAxis(t, f.categories, true).axisLabel, interval: 0, width: 64, overflow: 'truncate', rotate: f.categories.length > 8 ? 30 : 0 } },
      // 同一条 0~100% 的轴：柱 = 各项占比，线 = 累计占比
      yAxis: valAxis(t, 100, true),
      series: [
        { type: 'bar', name: '占比', data: share, barMaxWidth: 24, itemStyle: { color: t.series[0], borderRadius: [4, 4, 0, 0] }, emphasis: { itemStyle: { opacity: 0.82 } } },
        {
          type: 'line', name: '累计占比', data: cum, symbol: 'circle', symbolSize: 8, lineStyle: { width: 2, color: t.series[1] },
          itemStyle: { color: t.series[1], ...ring },
          markLine: {
            silent: true, symbol: 'none',
            lineStyle: { color: t.axis, type: 'dashed', width: 1 },
            label: { formatter: '80%', color: t.muted, fontFamily: t.font, fontSize: 11, position: 'insideEndTop' },
            data: [{ yAxis: 80 }],
          },
        },
      ],
    } as EChartsOption
  }

  if (type === 'bar') {
    const time = looksLikeTime(categories)
    const longLabel = categories.some((c) => String(c).length > 6)
    const horizontal = !time && !multi && (categories.length > 6 || longLabel)
    const cats = categories.map(String)
    const showValue = chart.show_labels ?? (!multi && cats.length <= 12)
    const mk = (s: { name: string; data: any[] }, i: number) => {
      const ext = chart.show_extremes ? extremeIdx(s.data) : null
      const pos = horizontal ? 'right' : 'top'
      return {
      type: 'bar' as const,
      name: s.name,
      // 标出最大值和最小值：只给这两根柱单独加标签，其余照旧
      data: s.data.map((v, k) => (ext && (k === ext.max || k === ext.min)
        ? { value: num(v), label: extremeLabel(t, k === ext.max ? '最高' : '最低', pos) }
        : num(v))),
      barMaxWidth: 24,
      // 单系列的名义分类：所有柱用同一个色；多系列才按固定顺序取色
      itemStyle: { color: multi ? t.series[i] : t.single || t.series[0], borderRadius: horizontal ? [0, 4, 4, 0] : [4, 4, 0, 0], ...(multi ? { borderColor: t.surface, borderWidth: 1 } : {}) },
      emphasis: { itemStyle: { opacity: 0.82 } },
      label: showValue
        ? { show: true, position: horizontal ? ('right' as const) : ('top' as const), color: t.text2, fontFamily: t.font, fontSize: 11, formatter: (p: any) => fmtValue(p.value) }
        : { show: false },
      }
    }
    const cat = catAxis(t, cats, true)
    return {
      color: t.series,
      aria: { enabled: true },
      grid: { left: 8, right: horizontal ? (chart.show_extremes ? 96 : 56) : 16, top: multi ? 34 : chart.show_extremes && !horizontal ? 30 : 14, bottom: 6, containLabel: true },
      legend: legend(t, multi),
      tooltip: {
        ...baseTooltip(t),
        trigger: 'axis',
        axisPointer: { type: 'shadow', shadowStyle: { color: t.grid, opacity: 0.45 } },
        formatter: (ps: any) => tooltipDom(t, String(ps[0].axisValueLabel ?? ps[0].name),
          ps.map((p: any) => ({ color: multi ? p.color : undefined, name: p.seriesName, value: fmtValue(p.value, unit) }))),
      },
      ...(horizontal
        ? { yAxis: { ...cat, inverse: true, axisLabel: { ...cat.axisLabel, width: 116, overflow: 'truncate', hideOverlap: false } }, xAxis: valAxis(t, max) }
        // 名义分类的竖向柱：每个类目都要有标签，放不下就截断并倾斜，不能靠自动隔一个显示一个
        : { xAxis: time ? cat : { ...cat, axisLabel: { ...cat.axisLabel, hideOverlap: false, interval: 0, width: 72, overflow: 'truncate', rotate: cats.length > 6 || longLabel ? 30 : 0 } }, yAxis: valAxis(t, max) }),
      series: series.map(mk),
    } as EChartsOption
  }

  // line（默认）：趋势
  const cats = categories.map(String)
  const dense = cats.length > 40
  return {
    color: t.series,
    aria: { enabled: true },
    grid: { left: 8, right: multi ? 20 : 48, top: multi ? 34 : chart.show_extremes ? 30 : 14, bottom: chart.show_extremes ? 16 : 6, containLabel: true },
    legend: legend(t, multi),
    tooltip: {
      ...baseTooltip(t),
      trigger: 'axis',
      // 十字线帮读者对准日期，而不是去瞄准 2px 的线
      axisPointer: { type: 'line', lineStyle: { color: t.axis, width: 1, type: 'solid' } },
      formatter: (ps: any) => tooltipDom(t, String(ps[0].axisValueLabel ?? ps[0].name),
        ps.map((p: any) => ({ color: p.color, name: p.seriesName, value: fmtValue(p.value, unit) }))),
    },
    xAxis: catAxis(t, cats, false),
    yAxis: valAxis(t, max),
    series: series.map((s, i) => ({
      type: 'line',
      name: s.name,
      data: s.data.map((v) => (v === null || v === undefined || v === '' ? null : num(v))),
      symbol: 'circle',
      symbolSize: 8,
      showSymbol: !dense,
      lineStyle: { width: 2, color: multi ? t.series[i] : t.single || t.series[i], join: 'round', cap: 'round' },
      itemStyle: { color: multi ? t.series[i] : t.single || t.series[i], ...ring },
      // 单系列加 10% 的面积淡色；多系列不加，避免互相遮挡
      ...(multi ? {} : { areaStyle: { color: t.single || t.series[i], opacity: 0.1 } }),
      // 默认只在线尾直接标注数值，不给每个点都标数字；用户在报表里打开「数据标签」时才逐点标注
      label: { show: chart.show_labels === true && cats.length <= 31, position: 'top', color: t.text2, fontFamily: t.font, fontSize: 11, formatter: (p: any) => fmtValue(p.value) },
      // 逐点标注时互相压住的标签自动隐藏
      labelLayout: { hideOverlap: true },
      endLabel: multi || chart.show_labels !== undefined || chart.show_extremes ? { show: false } : { show: true, color: t.text2, fontFamily: t.font, fontSize: 11, formatter: (p: any) => fmtValue(p.value), distance: 6 },
      // 标出最大值和最小值：点用系列色 + 2px 表面色描边，标签用文字色
      ...(chart.show_extremes && extremeIdx(s.data) ? {
        markPoint: {
          symbol: 'circle', symbolSize: 9,
          itemStyle: { color: multi ? t.series[i] : t.single || t.series[i], borderColor: t.surface, borderWidth: 2 },
          data: [
            { type: 'max' as const, name: '最高', label: extremeLabel(t, '最高', 'top') },
            { type: 'min' as const, name: '最低', label: extremeLabel(t, '最低', 'bottom') },
          ],
        },
      } : {}),
      emphasis: { focus: 'series' },
      connectNulls: false,
    })),
  } as EChartsOption
}

/** 图表的表格视图（每张图都有一个等价的表格） */
export function toTable(chart: ChartSpec): { columns: string[]; rows: any[][] } {
  // 二次编辑后的结果带着完整的查询结果：表格视图展示全部分组列
  if (chart.raw?.columns?.length) return { columns: chart.raw.columns, rows: chart.raw.rows || [] }
  const extra = chart.extra_series || []
  const columns = [chart.x_label || '维度', ...(chart.series || []).map((s) => s.name + (chart.unit ? `（${chart.unit}）` : '')), ...extra.map((s) => s.name)]
  const rows = (chart.categories || []).map((c, i) => [c, ...(chart.series || []).map((s) => s.data[i]), ...extra.map((s) => s.data[i])])
  return { columns, rows }
}

/** 阈值参考线的颜色：与推送卡片里的图片一致 */
const THRESHOLD_COLOR = '#D6455D'

export function buildOption(chart: ChartSpec, type: string, t: Tokens): EChartsOption {
  const opt = buildBase(chart, type, t) as any
  const th = typeof chart.threshold === 'number' && isFinite(chart.threshold) ? chart.threshold : null
  if (th === null || (type !== 'line' && type !== 'bar') || !Array.isArray(opt.series) || !opt.series.length) return opt
  // 横向柱状图的数值轴在 x 上
  const horizontal = opt.yAxis?.type === 'category'
  opt.series[0] = {
    ...opt.series[0],
    markLine: {
      silent: true, symbol: 'none',
      lineStyle: { color: THRESHOLD_COLOR, type: 'dashed', width: 1.5 },
      label: { formatter: chart.threshold_label || `阈值 ${th.toLocaleString('zh-CN')}`, color: THRESHOLD_COLOR, fontFamily: t.font, fontSize: 11, position: 'insideEndTop' },
      data: [horizontal ? { xAxis: th } : { yAxis: th }],
    },
  }
  // 阈值比数据都大时也要画得出来：数值轴的上限至少到阈值
  const key = horizontal ? 'xAxis' : 'yAxis'
  opt[key] = { ...opt[key], max: (v: { max: number }) => Math.max(v.max, th) }
  return opt
}
