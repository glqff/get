/**
 * 报表一键美化：按规则重排版式，再套一套样式方案。不经过大模型，点下去立刻生效，可以恢复美化前的样子。
 *
 * 排版规则（只改宽高、图表类型和排序，不改组件顺序、标题和数据）：
 *   - 小标题、说明文字、章节、指标卡、指标趋势卡、明细表、SQL、分析建议占整行；漏斗图、排行榜按窄图和别的图并排；
 *   - 分了 Tab 页时，不同页的组件不会被排到一行；
 *   - 相邻的图表两两并排：趋势图和饼图 7 : 5，点很多的长趋势配窄图 8 : 4，连续三个小图 4 : 4 : 4，落单的占整行；
 *   - 同一行的图表高度对齐；明细表按行数定高；
 *   - 饼图的类目超过 8 个改成柱状图；没有排过序的分类柱状图按数值从大到小排（时间类目保持原顺序）。
 * 样式方案只影响这张报表（封面、卡片、小标题、指标卡、单系列图表的颜色），见 styles/report-styles.css。
 */
import type { LayoutItem, ReportItem, ReportStyle, StylePreset } from '@/api/report'
import { timeLike } from '@/components/chart/chartOptions'

export interface PresetMeta {
  key: StylePreset
  label: string
  desc: string
  /** 预览色块：封面色、卡片底色、强调色 */
  swatch: [string, string, string]
}

export const PRESETS: PresetMeta[] = [
  { key: 'card', label: '主题卡片', desc: '跟随界面主色：主色封面，卡片带阴影，小标题和指标卡加色条', swatch: ['var(--primary)', 'var(--bg-elev)', 'var(--primary)'] },
  { key: 'business', label: '商务简报', desc: '深蓝封面、细边框，小标题加下划线，适合转发和打印', swatch: ['#17365d', '#ffffff', '#1f4e8c'] },
  { key: 'compact', label: '紧凑看板', desc: '不加封面，间距和高度更紧凑，一屏看到更多', swatch: ['var(--bg-muted)', 'var(--bg-elev)', 'var(--primary)'] },
]
export const PRESET_META: Record<StylePreset, PresetMeta> = Object.fromEntries(PRESETS.map((p) => [p.key, p])) as Record<StylePreset, PresetMeta>

type Role = 'heading' | 'note' | 'section' | 'kpi' | 'cards' | 'trend' | 'category' | 'pie' | 'funnel' | 'rank' | 'table' | 'sql' | 'prose' | 'missing'

const SIZES: Record<'normal' | 'compact', { chart: number; tall: number; kpi: number; cards: number; text: number; prose: [number, number]; sql: number; table: [number, number] }> = {
  normal: { chart: 300, tall: 360, kpi: 100, cards: 190, text: 80, prose: [140, 340], sql: 240, table: [180, 440] },
  compact: { chart: 250, tall: 300, kpi: 90, cards: 180, text: 80, prose: [120, 280], sql: 200, table: [160, 360] },
}


function chartTypeOf(it: ReportItem): string {
  const p: any = it.favorite?.payload || {}
  return it.chartType || p.chart_type || p.chart?.type || 'line'
}

function textOf(it: ReportItem): string {
  return (it.options?.text || '').trim()
}

function roleOf(it: ReportItem): Role {
  if (it.type === 'section') return 'section'
  if (it.type === 'text') {
    const t = textOf(it)
    const lines = t.split('\n').map((l) => l.trim()).filter(Boolean)
    const heading = /^#{1,4}\s/.test(lines[0] || '') && lines.length <= 3 && t.length <= 260
    return heading || (lines.length <= 2 && t.length <= 60) ? 'heading' : 'note'
  }
  if (it.type === 'metric') {
    // 指标图表：按展示形式和类别轴（日期算趋势）
    const ct = it.chartType || 'bar'
    if (ct === 'detail' || ct === 'pivot') return 'table'
    if (ct === 'pie') return 'pie'
    return ct === 'line' || it.options?.query?.dims?.[0]?.field === '__date' ? 'trend' : 'category'
  }
  if (!it.favorite) return 'missing'
  if (it.type === 'kpi') return 'kpi'
  const kind = it.favorite.itemType
  if (kind === 'chart') {
    const ct = chartTypeOf(it)
    if (ct === 'table') return 'table'
    if (ct === 'pie') return 'pie'
    if (ct === 'trend') return 'cards'
    if (ct === 'funnel') return 'funnel'
    if (ct === 'rank') return 'rank'
    const cats = it.favorite.payload?.chart?.categories || []
    if (ct === 'line' || timeLike(cats)) return 'trend'
    return 'category'
  }
  if (kind === 'table') return 'table'
  if (kind === 'sql') return 'sql'
  return 'prose'
}

/** 图表里实际要画的类目数（考虑 Top N） */
function pointsOf(it: ReportItem): number {
  const top = it.options?.topN || 0
  if (it.type === 'metric') {
    // 指标图表现取数，排版时还不知道有几个类目：日期按时间范围的天数估，其余按 8 个估
    const q = it.options?.query
    const r = q?.range
    const days = !r ? 7 : r.mode === 'recent' ? r.days : Math.round((Date.parse(r.end) - Date.parse(r.start)) / 86400000) + 1 || 7
    const n = q?.dims?.[0]?.field === '__date' ? days : 8
    return top > 0 ? Math.min(n, top + (it.options?.foldOther ? 1 : 0)) : n
  }
  const n = (it.favorite?.payload?.chart?.categories || []).length
  return top > 0 ? Math.min(n, top + (it.options?.foldOther ? 1 : 0)) : n
}

type Width = 'narrow' | 'normal' | 'wide'
function widthOf(role: Role, it: ReportItem): Width {
  if (role === 'pie' || role === 'funnel' || role === 'rank') return 'narrow'
  if (role === 'category' && pointsOf(it) <= 6) return 'narrow'
  if (role === 'trend' && pointsOf(it) > 31) return 'wide'
  return 'normal'
}

const round10 = (n: number) => Math.round(n / 10) * 10
const clamp = (v: number, lo: number, hi: number) => Math.max(lo, Math.min(hi, v))

/** 一对并排图表的列宽 */
function pairSpans(a: Width, b: Width): [number, number] | null {
  if (a === 'wide' && b === 'wide') return null // 两张长趋势各占一行
  if (a === 'wide') return b === 'narrow' ? [8, 4] : [7, 5]
  if (b === 'wide') return a === 'narrow' ? [4, 8] : [5, 7]
  if (a === 'normal' && b === 'narrow') return [7, 5]
  if (a === 'narrow' && b === 'normal') return [5, 7]
  return [6, 6]
}

export interface BeautifyResult {
  items: ReportItem[]
  /** 给用户看的改动说明 */
  changes: string[]
}

/** 按规则重排版式（返回新数组，不改原组件） */
export function beautifyLayout(source: ReportItem[], preset: StylePreset): BeautifyResult {
  const S = SIZES[preset === 'compact' ? 'compact' : 'normal']
  const items: ReportItem[] = source.map((it) => ({ ...it, options: it.options ? { ...it.options } : undefined }))
  let toBar = 0
  let sorted = 0

  // 图表本身的可读性：类目太多的饼图改成柱状图；分类柱状图按数值排序
  items.forEach((it) => {
    if (it.type !== 'favorite' || it.favorite?.itemType !== 'chart') return
    const cats = it.favorite.payload?.chart?.categories || []
    const ct = chartTypeOf(it)
    if (ct === 'pie' && cats.length > 8) {
      it.chartType = 'bar'
      toBar++
    }
    if (chartTypeOf(it) === 'bar' && cats.length >= 5 && !timeLike(cats) && !it.options?.sort) {
      it.options = { ...(it.options || {}), sort: 'desc' }
      sorted++
    }
  })

  const roles = items.map(roleOf)
  const setSize = (it: ReportItem, span: number, height: number) => {
    it.span = span
    it.height = clamp(round10(height), 80, 900)
  }

  const heightOfChart = (k: number) => {
    // 排行榜按行数定高（每行约 36px，最多显示 10 行，再多就在卡片里滚动）
    if (roles[k] === 'rank') return clamp(60 + 36 * Math.min(pointsOf(items[k]) || 6, 10), S.chart, S.tall + 40)
    // 横向柱状图类目多时要更高才放得下
    if (roles[k] === 'category' && pointsOf(items[k]) > 10) return S.tall
    return S.chart
  }

  // 连续的图表攒成一段，再两两（或三个一组）并排
  let run: number[] = []
  const flush = () => {
    let i = 0
    while (i < run.length) {
      const left = run.length - i
      const ws = run.slice(i, i + 3).map((k) => widthOf(roles[k], items[k]))
      if (left >= 3 && ws.every((w) => w === 'narrow') && (left === 3 || left >= 5)) {
        // 三个小图一行（剩 4 个时两两并排更匀称）
        const h = Math.max(...run.slice(i, i + 3).map((k) => heightOfChart(k)))
        run.slice(i, i + 3).forEach((k) => setSize(items[k], 4, h))
        i += 3
        continue
      }
      if (left === 1) {
        setSize(items[run[i]], 12, heightOfChart(run[i]))
        i += 1
        continue
      }
      const [a, b] = [run[i], run[i + 1]]
      const spans = pairSpans(ws[0], ws[1])
      if (!spans) {
        setSize(items[a], 12, heightOfChart(a))
        i += 1
        continue
      }
      const h = Math.max(heightOfChart(a), heightOfChart(b))
      setSize(items[a], spans[0], h)
      setSize(items[b], spans[1], h)
      i += 2
    }
    run = []
  }

  items.forEach((it, k) => {
    const r = roles[k]
    // 不同 Tab 页的组件不排到一行
    if (k > 0 && (it.tab || '') !== (items[k - 1].tab || '')) flush()
    if (r === 'trend' || r === 'category' || r === 'pie' || r === 'funnel' || r === 'rank') {
      run.push(k)
      return
    }
    flush()
    if (r === 'section') {
      setSize(it, 12, it.height)
    } else if (r === 'cards') {
      setSize(it, 12, S.cards)
    } else if (r === 'heading' || r === 'note') {
      it.hideHeader = true
      const lines = textOf(it).split('\n').filter((l) => l.trim()).length
      setSize(it, 12, r === 'heading' ? S.text : Math.max(S.text, 40 + lines * 26))
    } else if (r === 'kpi') {
      it.hideHeader = true
      setSize(it, 12, S.kpi)
    } else if (r === 'table') {
      const rows = it.type === 'metric'
        ? it.options?.rows || 10
        : it.favorite?.itemType === 'chart'
          ? pointsOf(it)
          : Math.min(it.options?.rows || Infinity, it.favorite?.payload?.table?.rows?.length || 0)
      setSize(it, 12, clamp(44 + 34 * Math.min(rows || 6, 12) + 34, S.table[0], S.table[1]))
    } else if (r === 'sql') {
      setSize(it, 12, S.sql)
    } else if (r === 'prose') {
      const len = String(it.favorite?.payload?.text || '').length
      setSize(it, 12, clamp(Math.ceil(len / 70) * 24 + 48, S.prose[0], S.prose[1]))
    } else {
      setSize(it, 12, Math.max(it.height, 120))
    }
  })
  flush()

  const moved = items.filter((it, k) => it.span !== source[k].span || it.height !== source[k].height).length
  const changes: string[] = []
  if (moved) changes.push(`调整了 ${moved} 个组件的宽高`)
  if (toBar) changes.push(`${toBar} 个类目太多的饼图改成了柱状图`)
  if (sorted) changes.push(`${sorted} 个柱状图按数值从大到小排序`)
  return { items, changes }
}

/** 版式指纹：只看美化会改的东西（顺序、宽高、图表类型、排序） */
export function layoutSig(items: LayoutItem[]): string {
  const s = JSON.stringify(items.map((it) => [it.id, it.span, it.height, it.chartType || '', it.options?.sort || '', !!it.hideHeader]))
  let h = 5381
  for (let i = 0; i < s.length; i++) h = ((h << 5) + h + s.charCodeAt(i)) >>> 0
  return h.toString(36) + s.length.toString(36)
}

/**
 * 美化后要存的样式。连续点美化（换方案、再点一次）时，备份保留第一次美化前的样子；
 * 美化之后又手动改过版式，再美化就以改过的样子为备份。
 */
export function nextStyle(prev: ReportStyle | null | undefined, preset: StylePreset, current: LayoutItem[], after: LayoutItem[]): ReportStyle {
  const chained = !!prev?.before && prev.sig === layoutSig(current)
  const before = chained && prev?.before ? prev.before : { layout: current, style: prev ? { preset: prev.preset } : null }
  return { preset, at: new Date().toISOString(), before, sig: layoutSig(after) }
}

/**
 * 恢复美化前：按组件 id 把宽高、图表类型、排序、标题栏显隐改回备份里的样子。
 * 美化之后删掉的组件不会回来，新加的组件保留在原位；标题、文字和数据都不动。
 */
export function restoreLayout(current: ReportItem[], before: LayoutItem[]): ReportItem[] {
  const map = new Map(before.map((b) => [b.id, b]))
  return current.map((it) => {
    const b = map.get(it.id)
    if (!b) return it
    const options = { ...(it.options || {}) }
    if (b.options?.sort) options.sort = b.options.sort
    else delete options.sort
    const out: ReportItem = { ...it, span: b.span, height: b.height, options: Object.keys(options).length ? options : undefined }
    if (b.chartType) out.chartType = b.chartType
    else delete out.chartType
    if (b.hideHeader) out.hideHeader = true
    else delete out.hideHeader
    return out
  })
}
