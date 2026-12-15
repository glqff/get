import { http } from '@/api/http'
import { asList, normalizeFavorite, type Favorite, type FavoriteTable } from '@/api/favorite'
import { funnelLayers, timeLike, type ChartSpec } from '@/components/chart/chartOptions'

/**
 * 组件类型：favorite = 收藏夹里的图表 / 表格 / SQL / 分析；text = 文本说明；kpi = 指标卡（取某条收藏里的关键数字）；
 * section = 章节（报表层级目录里的一个节点）；metric = 指标图表（把指标管理里的派生 / 复合指标和维度拖进来，
 * 做柱状 / 折线 / 饼图、明细表、交叉表，打开报表时现取数）
 */
export type WidgetType = 'favorite' | 'text' | 'kpi' | 'section' | 'metric'

/** 指标图表的展示形式 */
export type MetricChartType = 'bar' | 'line' | 'pie' | 'detail' | 'pivot'
export const METRIC_CHART_TYPES: { value: MetricChartType; label: string; hint: string }[] = [
  { value: 'bar', label: '柱状图', hint: '比较各类别的大小，或看每天的变化' },
  { value: 'line', label: '折线图', hint: '看走势：类别轴放「日期」' },
  { value: 'pie', label: '饼图', hint: '看构成：1 个维度、1 个指标' },
  { value: 'detail', label: '明细表', hint: '按维度汇总后原样列出每一行' },
  { value: 'pivot', label: '交叉表', hint: '行 × 列交叉汇总，带小计和总计' },
]
/** 日期维度：按各指标的时间字段按天汇总 */
export const DATE_DIM = '__date'
/** 放进指标图表的指标（存一份名称和单位，指标被删了也能说清是哪个） */
export interface MetricRef { id: number; code?: string; name: string; unit?: string; type?: string }
/** 放进指标图表的维度：field 字段名（日期是 __date），label 显示名 */
export interface DimRef { field: string; label?: string }
/** 时间范围：最近 N 天（截至昨天 / 今天），或固定起止日期 */
export type MetricRange = { mode: 'recent'; days: number; end: 'yesterday' | 'today' } | { mode: 'fixed'; start: string; end: string }
/**
 * 指标图表的取数设置。dims 是主维度（柱状 / 折线的类别轴、饼图的扇区、明细表的维度列、交叉表的行），
 * colDims 是第二维度（柱状 / 折线按它拆成多个系列；交叉表的列）
 */
export interface MetricQuery {
  metrics: MetricRef[]
  dims: DimRef[]
  colDims?: DimRef[]
  range: MetricRange
  /** 交叉表显示小计 / 总计（默认显示） */
  totals?: boolean
}
/** 每种展示形式能放几个：主维度、第二维度、指标 */
export const METRIC_LIMITS: Record<MetricChartType, { dims: number; colDims: number; metrics: number }> = {
  bar: { dims: 1, colDims: 1, metrics: 6 },
  line: { dims: 1, colDims: 1, metrics: 6 },
  pie: { dims: 1, colDims: 0, metrics: 1 },
  detail: { dims: 3, colDims: 0, metrics: 6 },
  pivot: { dims: 2, colDims: 1, metrics: 6 },
}
export const isMetricChartType = (t: any): t is MetricChartType => METRIC_CHART_TYPES.some((x) => x.value === t)
export const metricTypeLabel = (t?: string) => METRIC_CHART_TYPES.find((x) => x.value === t)?.label || '柱状图'

/** 指标库里的一项（GET /report-metrics/fields） */
export interface MetricField {
  id: number
  code: string
  name: string
  /** atomic / derived / composite */
  type: string
  unit?: string
  domain?: string
  status?: string
  caliber?: string
  /** 数据标识：数据源 + 来源表；相同才能放进同一个组件 */
  data: string
  /** 数据的显示名：表注释（表名） */
  dataLabel: string
  dims: DimRef[]
  /** 能不能放进报表（派生 / 复合、已生效、口径完整）；不能时 reason 是原因 */
  usable: boolean
  reason?: string
}
export interface MetricFields { metrics: MetricField[]; dateDim: DimRef }
/** 一层结果：dims 是这一层按哪几个维度（请求里 dims 的下标）汇总；rows = [维度值…, 各指标的值…] */
export interface MetricLevel { dims: number[]; rows: any[][]; truncated?: boolean }
/** 取数结果（POST /report-metrics/query） */
export interface MetricResult {
  metrics: { id: number; key: string; name: string; unit?: string | null; type?: string }[]
  dims: DimRef[]
  levels: MetricLevel[]
  range: { start: string; end: string }
  dataLabel: string
  sqls: string[]
  errors: { metric: string; error: string }[]
  notes: string[]
  masked: string[]
}

/** 图表组件在报表里能切换的展示形式：收藏自带的（折线 / 柱状 / 饼图 / 帕累托 / 表格）之外，报表里还能用这几种 */
export type ReportChartType = 'trend' | 'funnel' | 'rank'

/**
 * 过滤条件的运算符。notin（不属于）、between（介于 a~b）、daterange（日期落在 起~止）只在报表筛选器生效时内部用，
 * 组件和 Tab 页的过滤器里选不到，也不会保存。
 */
export type FilterOp = '>' | '>=' | '<' | '<=' | '=' | '!=' | 'contains' | 'notcontains' | 'in' | 'null' | 'notnull' | 'notin' | 'between' | 'daterange'
/**
 * 过滤条件：字段是图表的类目名（维度）/ 系列名（度量），或者表格的列名。
 * values 是报表筛选器里多选的值：逐个精确匹配（值里带逗号也不拆开）；没有时 in 按逗号拆 value。
 * ref 只给 daterange 用：数据里的日期没写年份时（问数的趋势图同一年内只存 11-24），按这段时间（起~止）推断年份。
 */
export interface FilterCond { field: string; op: FilterOp; value?: string; values?: string[]; ref?: string }

export const FILTER_OPS: { value: FilterOp; label: string; forNumber: boolean; forText: boolean; noValue?: boolean }[] = [
  { value: '>', label: '大于', forNumber: true, forText: false },
  { value: '>=', label: '大于等于', forNumber: true, forText: true },
  { value: '<', label: '小于', forNumber: true, forText: false },
  { value: '<=', label: '小于等于', forNumber: true, forText: true },
  { value: '=', label: '等于', forNumber: true, forText: true },
  { value: '!=', label: '不等于', forNumber: true, forText: true },
  { value: 'contains', label: '包含', forNumber: false, forText: true },
  { value: 'notcontains', label: '不包含', forNumber: false, forText: true },
  { value: 'in', label: '属于（多个值）', forNumber: false, forText: true },
  { value: 'notnull', label: '不为空', forNumber: true, forText: true, noValue: true },
  { value: 'null', label: '为空', forNumber: true, forText: true, noValue: true },
]
const INNER_OPS: Record<string, string> = { notin: '不属于', between: '介于', daterange: '在' }
const OP_SET = new Set<string>([...FILTER_OPS.map((o) => o.value), ...Object.keys(INNER_OPS)])
export const opLabel = (op: string) => INNER_OPS[op] || FILTER_OPS.find((o) => o.value === op)?.label.replace(/（.*）/, '') || op
/** 「a~b」拆成两头（缺一头时是空串） */
export function rangeParts(s?: string): [string, string] {
  const t = String(s ?? '')
  const i = t.indexOf('~')
  return i < 0 ? [t.trim(), ''] : [t.slice(0, i).trim(), t.slice(i + 1).trim()]
}
/** 一条条件写成一句话：工单量 大于 100；工单量 介于 100 ~ 500；日期 在 2026-11-01 ~ 2026-11-30 */
export function condText(c: FilterCond): string {
  if (c.op === 'null' || c.op === 'notnull') return `${c.field} ${opLabel(c.op)}`
  if (c.op === 'between') {
    const [a, b] = rangeParts(c.value)
    return a && b ? `${c.field} 介于 ${a} ~ ${b}` : a ? `${c.field} 大于等于 ${a}` : `${c.field} 小于等于 ${b}`
  }
  if (c.op === 'daterange') {
    const [a, b] = rangeParts(c.value)
    return a === b ? `${c.field} 是 ${a}` : `${c.field} 在 ${a} ~ ${b}`
  }
  return `${c.field} ${opLabel(c.op)} ${c.values?.length ? c.values.join('、') : c.value || ''}`
}

/** Tab 样式：下划线 / 分割线 / 选中块 / 胶囊滑块 */
export type TabStyle = 'underline' | 'divider' | 'block' | 'capsule'
export const TAB_STYLES: { value: TabStyle; label: string }[] = [
  { value: 'underline', label: '下划线' },
  { value: 'divider', label: '分割线' },
  { value: 'block', label: '选中块' },
  { value: 'capsule', label: '胶囊滑块' },
]
/** Tab 页：组件用 tab 字段指向所在的页；filters 是这一页的筛选，对页里含有该字段的组件生效 */
export interface ReportTab { id: string; title: string; filters?: FilterCond[] }
/** 报表设置：Tab 页（至少两个才分页）、Tab 样式、报表层级目录、筛选器 */
export interface ReportConfig {
  tabs?: ReportTab[]
  tabStyle?: TabStyle
  /** 报表层级目录：有章节时默认显示 */
  toc?: { show: boolean }
  /** 筛选器（查询控件）：报表顶部的筛选栏，各自绑定报表里的一部分组件 */
  filters?: ReportFilter[]
}

// ------------------------------------------------------------------ 报表筛选器（查询控件）

/** 筛选器的类型：日期 / 数值（整数、小数）/ 文本 */
export type RFilterType = 'date' | 'number' | 'text'
export const RFILTER_TYPES: { value: RFilterType; label: string; hint: string }[] = [
  { value: 'date', label: '日期', hint: '按时间区间筛选：昨天、最近 7 天、本月、上月，或者自选起止日期' },
  { value: 'number', label: '数值', hint: '按整数或小数筛选：介于、大于、小于、等于……' },
  { value: 'text', label: '文本', hint: '从数据里出现过的值里多选，或者按包含 / 不包含筛选' },
]
export const rfilterTypeLabel = (t?: string) => RFILTER_TYPES.find((x) => x.value === t)?.label || ''
/** 日期筛选的值：最近 N 天（截至昨天 / 今天）、按月（0 本月、-1 上月…）、固定起止日期 */
export type DateFilterValue =
  | { mode: 'recent'; days: number; end: 'yesterday' | 'today' }
  | { mode: 'month'; offset: number }
  | { mode: 'fixed'; start: string; end: string }
export type NumberFilterOp = 'between' | '>' | '>=' | '<' | '<=' | '=' | '!='
export const NUMBER_FILTER_OPS: { value: NumberFilterOp; label: string; sym: string }[] = [
  { value: 'between', label: '介于', sym: '' },
  { value: '>=', label: '大于等于', sym: '≥' },
  { value: '>', label: '大于', sym: '>' },
  { value: '<=', label: '小于等于', sym: '≤' },
  { value: '<', label: '小于', sym: '<' },
  { value: '=', label: '等于', sym: '=' },
  { value: '!=', label: '不等于', sym: '≠' },
]
/** 数值筛选的值：介于用 a、b（可以只填一头），其余只用 a */
export interface NumberFilterValue { op: NumberFilterOp; a?: string; b?: string }
export type TextFilterOp = 'in' | 'notin' | 'contains' | 'notcontains'
export const TEXT_FILTER_OPS: { value: TextFilterOp; label: string }[] = [
  { value: 'in', label: '属于' },
  { value: 'notin', label: '不属于' },
  { value: 'contains', label: '包含' },
  { value: 'notcontains', label: '不包含' },
]
/** 文本筛选的值：属于 / 不属于是多选的值，包含 / 不包含只用第一个 */
export interface TextFilterValue { op: TextFilterOp; values: string[] }
export type RFilterValue = DateFilterValue | NumberFilterValue | TextFilterValue
/** 筛选器绑定的组件：w 是组件 id，field 是用这个组件里的哪个字段筛（指标图表的数据时间是 __date） */
export interface RFilterBinding { w: string; field: string }
/** 筛选器：def 是默认值（打开报表时生效，没有就是不筛选）；看报表的人可以临时改，只影响自己，不保存 */
export interface ReportFilter {
  id: string
  title: string
  type: RFilterType
  bind: RFilterBinding[]
  def?: RFilterValue | null
}
/** 一张报表最多几个筛选器、一个筛选器最多绑几个组件（和后端一致） */
export const RFILTER_MAX = 20
export const RFILTER_BIND_MAX = 60

/** 搭建报表时用户对组件做的干预：都只作用于这张报表里的展示，不改动收藏本身 */
export interface WidgetOptions {
  // 图表
  /** 不显示的系列名 */
  hiddenSeries?: string[]
  /** 类目排序：none 原始顺序 / desc 按数值降序 / asc 按数值升序 / name 按名称 */
  sort?: 'none' | 'desc' | 'asc' | 'name'
  /** 只保留前 N 个类目（0 = 全部） */
  topN?: number
  /** 前 N 以外的类目合并成「其他」（只适合可相加的数量） */
  foldOther?: boolean
  /** 数据标签：auto 由图表自己决定 / on / off */
  labels?: 'auto' | 'on' | 'off'
  /** 数据展示：标出最大值和最小值（折线 / 柱状） */
  extremes?: boolean
  // 图表和表格
  /** 过滤器：只看满足所有条件的数据（作用在数据快照上） */
  filters?: FilterCond[]
  // 章节
  /** 层级：1 一级章节 / 2 二级小节 */
  level?: 1 | 2
  // 表格
  /** 显示哪些列，按这个顺序；空 = 全部 */
  columns?: string[]
  /** 最多显示多少行（0 = 全部） */
  rows?: number
  // 指标卡
  /** 显示哪几个关键数字：按 key（total / compare / peak / trough…），旧数据是下标；空 = 全部 */
  kpis?: (string | number)[]
  // 文本
  /** Markdown 内容 */
  text?: string
  // 指标图表
  /** 放了哪些指标、维度，时间范围 */
  query?: MetricQuery
}

/** 报表布局项：12 列栅格里的一个组件 */
export interface LayoutItem {
  /** 组件 id（报表内唯一） */
  id: string
  type: WidgetType
  /** favorite / kpi 类型引用的收藏 */
  favoriteId?: number
  /** 所在 Tab 页的 id；报表没分 Tab 页或找不到这个页时算第一页 */
  tab?: string
  /** 占几列：1 ~ 12 */
  span: number
  /** 内容区高度（px） */
  height: number
  title?: string
  /** 标题下的一行说明 */
  desc?: string
  chartType?: string
  /** 不显示标题栏（文本、指标卡常用） */
  hideHeader?: boolean
  options?: WidgetOptions
}

/** 一键美化的方案 */
export type StylePreset = 'card' | 'business' | 'compact'

/** 报表样式：null = 默认样式。before 是美化前的版式，用来「恢复美化前」 */
export interface ReportStyle {
  preset: StylePreset
  /** 美化时间（ISO） */
  at?: string
  before?: { layout: LayoutItem[]; style: { preset: StylePreset } | null } | null
  /** 美化后版式的指纹：再点美化时判断中间有没有手动改过（没改过就沿用最早的备份） */
  sig?: string
}

export interface ReportOwner { id: number; username?: string; displayName?: string; avatar?: string | null }

export interface Report {
  id: number
  title: string
  description?: string | null
  layout: LayoutItem[]
  summary?: string | null
  status: string
  ownerId?: number
  owner?: ReportOwner | null
  mine?: boolean
  /** 我能不能删除（报表作者或空间管理员），详情接口给 */
  canDelete?: boolean
  /** 打开记录：最近一次被打开、累计打开次数（看报表页、对外 AI 读取、推送都算；同一人 30 分钟内只算一次） */
  lastViewedAt?: string | null
  viewCount?: number
  style?: ReportStyle | null
  /** 报表设置：Tab 页、Tab 样式、层级目录 */
  config?: ReportConfig | null
  /** 列表接口只给方案名 */
  stylePreset?: StylePreset | null
  /** 各组件显示的名字（自己起的标题、收藏的标题、文本第一行、指标名）；只有「我的报表」列表（scope=mine）给，搜索用 */
  widgetNames?: string[]
  createdAt?: string
  updatedAt?: string
}

/** 报表广场的一项 */
export interface PlazaReport {
  id: number
  title: string
  description?: string | null
  owner?: ReportOwner | null
  mine: boolean
  itemCount: number
  /** 组件组成：chart / table / sql / insight / summary / kpi / text 各几个 */
  composition: Record<string, number>
  widgetTitles: string[]
  hasSummary: boolean
  summaryPreview: string
  stylePreset?: StylePreset | null
  /** 搜索时标题、描述以外命中的地方：作者、组件「…」、AI 总结 */
  matched: string[]
  createdAt?: string
  updatedAt?: string
  /** 所在文件夹；null = 在广场首页 */
  folder: { id: number; name: string } | null
  /** 我能不能移动它（报表作者或空间管理员） */
  canMove: boolean
  /** 我能不能删除它（报表作者或空间管理员） */
  canDelete: boolean
  /** 累计打开次数、最近一次被打开（从上线打开记录那天开始统计） */
  viewCount: number
  lastViewedAt: string | null
}

/** 报表广场的文件夹：空间内共享，只有一层 */
export interface ReportFolder {
  id: number
  name: string
  /** 里面已发布的报表数 */
  count: number
  /** 我建的 */
  mine: boolean
  /** 我能不能重命名 / 删除（建它的人或空间管理员） */
  canEdit: boolean
  /** 建的人 */
  creator: string
}

export interface PlazaResult {
  items: PlazaReport[]
  /** 空间里已发布报表的总数（不受搜索影响） */
  total: number
  authors: { id: number; displayName: string; count: number; mine: boolean }[]
  /** 当前范围（某个文件夹 / 整个广场）里的总数和我发布的数，给「全部 / 我发布的 / 别人发布的」用 */
  scope: { total: number; mine: number }
  /** 不在任何文件夹里的报表数 */
  rootCount: number
  /** 我是不是空间管理员（能改别人的文件夹、移动别人的报表） */
  canManage: boolean
  /** 空间里所有文件夹，按名称排序 */
  folders: ReportFolder[]
  /** 当前打开的文件夹；null = 广场首页 */
  folder: ReportFolder | null
}

export interface ReportItem extends LayoutItem {
  /** 引用的收藏；文本组件没有，收藏已被删除时为 null */
  favorite: Favorite | null
}

export interface ReportDetail {
  report: Report
  items: ReportItem[]
}

export const SPANS = [3, 4, 6, 8, 12]
export const HEIGHTS: { value: number; label: string }[] = [
  { value: 200, label: '矮' },
  { value: 300, label: '中' },
  { value: 400, label: '高' },
]
export const MIN_SPAN = 2
export const MIN_HEIGHT = 80
export const MAX_HEIGHT = 900
export const REPORT_STATUS: Record<string, { label: string; tag: string }> = {
  draft: { label: '草稿', tag: '' },
  published: { label: '已发布', tag: 'tag-green' },
}

export function uid(): string {
  return 'w' + Math.random().toString(36).slice(2, 10) + Date.now().toString(36).slice(-3)
}

/** 新加入报表的收藏的默认版式：图表半宽，表格与 SQL 整行，文字半宽 */
export function defaultLayoutItem(f: Favorite): LayoutItem {
  const wide = f.itemType === 'table' || f.itemType === 'sql'
  return { id: uid(), type: 'favorite', favoriteId: f.id, span: wide ? 12 : 6, height: 300 }
}
export function textWidget(text = '## 小标题\n\n在这里写说明、结论或口径备注。支持 Markdown。'): LayoutItem {
  return { id: uid(), type: 'text', span: 12, height: 120, hideHeader: true, options: { text } }
}
export function kpiWidget(f: Favorite): LayoutItem {
  return { id: uid(), type: 'kpi', favoriteId: f.id, span: 12, height: 110, hideHeader: true }
}
/** 章节：报表层级目录里的一个节点（高度由内容决定，height 只占位，取最小值和后端一致） */
export function sectionWidget(level: 1 | 2 = 1): LayoutItem {
  return { id: uid(), type: 'section', span: 12, height: MIN_HEIGHT, title: level === 1 ? '章节标题' : '小节标题', options: { level } }
}
/** 指标图表：先放一个空组件，在右侧面板里拖指标和维度进来；默认看最近 7 天（截至昨天） */
export function metricWidget(ct: MetricChartType): LayoutItem {
  const wide = ct === 'detail' || ct === 'pivot'
  return {
    id: uid(), type: 'metric', chartType: ct, span: wide ? 12 : 6, height: wide ? 320 : 300,
    options: { query: { metrics: [], dims: [], range: { mode: 'recent', days: 7, end: 'yesterday' } } },
  }
}
/** 指标图表的标题兜底：放了哪些指标 */
export function metricTitle(q?: MetricQuery | null): string {
  const names = (q?.metrics || []).map((m) => m.name)
  if (!names.length) return ''
  return names.length > 3 ? `${names.slice(0, 3).join('、')} 等 ${names.length} 个指标` : names.join('、')
}
/** 本地日期 yyyy-mm-dd（offset 天） */
function localDay(offset = 0): string {
  const d = new Date()
  d.setDate(d.getDate() + offset)
  const p2 = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())}`
}
/** 时间范围换成起止日期（最近 N 天按今天推算；和后端按报表时区算的结果一致） */
export function metricRangeDates(r?: MetricRange | null): { start: string; end: string } | null {
  if (!r) return null
  if (r.mode === 'fixed') return r.start && r.end ? { start: r.start, end: r.end } : null
  const end = r.end === 'today' ? 0 : -1
  return { start: localDay(end - (r.days - 1)), end: localDay(end) }
}
/** 时间范围的说明：最近 7 天（截至昨天） / 2026-11-01 ~ 2026-11-30 */
export function metricRangeLabel(r?: MetricRange | null): string {
  if (!r) return ''
  if (r.mode === 'fixed') return r.start && r.end ? `${r.start} ~ ${r.end}` : '还没选日期'
  return `最近 ${r.days} 天（截至${r.end === 'today' ? '今天' : '昨天'}）`
}

/**
 * 每种展示形式实际用到的维度：rows 是主维度（类别轴 / 扇区 / 维度列 / 交叉表的行），cols 是第二维度（图例拆分 / 交叉表的列）。
 * 切换展示形式时面板会把维度挪好；这里再兜一次底，存进来的设置超出了也能画。
 */
export function metricDims(ct: MetricChartType, q: MetricQuery): { rows: DimRef[]; cols: DimRef[] } {
  const dims = q.dims || []
  const cols = q.colDims || []
  if (ct === 'pie') return { rows: dims.slice(0, 1), cols: [] }
  if (ct === 'detail') return { rows: [...dims, ...cols].slice(0, 3), cols: [] }
  if (ct === 'pivot') return { rows: dims.slice(0, 2), cols: cols.slice(0, 1) }
  // 柱状 / 折线：只放 1 个指标时才能按第二个维度拆系列
  return { rows: dims.slice(0, 1), cols: q.metrics.length <= 1 ? cols.slice(0, 1) : [] }
}
/** 实际取数的指标：饼图只用第一个 */
export function metricsUsed(ct: MetricChartType, q: MetricQuery): MetricRef[] {
  return ct === 'pie' ? q.metrics.slice(0, 1) : q.metrics.slice(0, 6)
}
const dimLabel = (d: DimRef) => d.label || (d.field === DATE_DIM ? '日期' : d.field)

/**
 * 过滤条件里落在维度上的 → 放进查询（只查满足条件的数据）：{field, op, values}；字段写的是维度名称，和页面上一致。
 * 与后端 ReportMetricService.serverFilters 对应。
 */
export function metricServerFilters(ct: MetricChartType, q: MetricQuery, conds: FilterCond[]): { field: string; op: string; values: string[] }[] {
  const { rows, cols } = metricDims(ct, q)
  const byName = new Map<string, string>()
  ;[...rows, ...cols].forEach((d) => {
    if (!byName.has(dimLabel(d))) byName.set(dimLabel(d), d.field)
    if (!byName.has(d.field)) byName.set(d.field, d.field)
  })
  return cleanFilters(conds, RUN_MAX)
    .filter((c) => byName.has(c.field))
    .flatMap((c) => {
      const field = byName.get(c.field) as string
      // 介于、日期区间：拆成「大于等于」「小于等于」两条
      if (c.op === 'between' || c.op === 'daterange') {
        const [a, b] = rangeParts(c.value)
        return [...(a ? [{ field, op: '>=', values: [a] }] : []), ...(b ? [{ field, op: '<=', values: [b] }] : [])]
      }
      const values = c.op === 'null' || c.op === 'notnull' ? []
        : c.op === 'in' || c.op === 'notin' ? (c.values?.length ? c.values : splitValues(c.value || ''))
          : [String(c.value || '').trim()]
      return [{ field, op: c.op as string, values }]
    })
}
/** 过滤条件里落在指标上的 → 在查询结果上过滤（指标名 → 第几个指标） */
export function metricValueFilters(ct: MetricChartType, q: MetricQuery, conds: FilterCond[]): { k: number; c: FilterCond }[] {
  const { rows, cols } = metricDims(ct, q)
  const dimNames = new Set([...rows, ...cols].flatMap((d) => [dimLabel(d), d.field]))
  const ms = metricsUsed(ct, q)
  return cleanFilters(conds, RUN_MAX)
    .filter((c) => !dimNames.has(c.field))
    .map((c) => ({ k: ms.findIndex((m) => m.name === c.field), c }))
    .filter((x) => x.k >= 0)
}
/** 交叉表要算的各层：第一层是明细，后面是小计（按前几个行维度）、每列的合计、总计。去重数、比率不能相加，所以每层单独查 */
export function pivotLevels(nRows: number, nCols: number, totals: boolean): number[][] {
  const all = Array.from({ length: nRows + nCols }, (_, i) => i)
  if (!totals) return [all]
  const out: number[][] = [all]
  const seen = new Set([all.join(',')])
  for (let p = nRows; p >= 0; p--) {
    const head = Array.from({ length: p }, (_, i) => i)
    const cands = nCols ? [[...head, nRows], head] : [head]
    for (const c of cands) {
      const k = c.join(',')
      if (!seen.has(k)) {
        seen.add(k)
        out.push(c)
      }
    }
  }
  return out
}

/** 指标趋势卡 / 漏斗图 / 排行榜：引用一条图表收藏，换一种展示形式 */
export function chartWidget(f: Favorite, chartType: ReportChartType): LayoutItem {
  if (chartType === 'trend') return { id: uid(), type: 'favorite', favoriteId: f.id, span: 12, height: 190, chartType }
  if (chartType === 'funnel') return { id: uid(), type: 'favorite', favoriteId: f.id, span: 6, height: 320, chartType }
  return { id: uid(), type: 'favorite', favoriteId: f.id, span: 6, height: 360, chartType, options: { sort: 'desc' } }
}

/** 保存的过滤条件最多 10 条；展示时组件自己的 + Tab 页的 + 报表筛选器的合在一起，上限放宽 */
const RUN_MAX = 60
function normFilters(a: any, max = 10): FilterCond[] {
  if (!Array.isArray(a)) return []
  return a
    .filter((f) => f && typeof f.field === 'string' && f.field.trim() && OP_SET.has(f.op))
    .slice(0, max)
    .map((f) => {
      if (f.op === 'null' || f.op === 'notnull') return { field: String(f.field), op: f.op }
      const c: FilterCond = { field: String(f.field), op: f.op, value: String(f.value ?? '') }
      if (Array.isArray(f.values)) c.values = f.values.map((x: any) => String(x ?? '')).filter((x: string) => x.trim() !== '').slice(0, 200)
      if (f.op === 'daterange' && typeof f.ref === 'string' && f.ref.trim()) c.ref = f.ref.trim().slice(0, 40)
      return c
    })
}
/** 保存前：去掉还没填值的条件 */
export function cleanFilters(a?: FilterCond[], max = 10): FilterCond[] {
  return normFilters(a, max).filter((f) => f.op === 'null' || f.op === 'notnull' || (f.values?.length || 0) > 0 || (f.value || '').trim() !== '')
}

const DAY_RE = /^\d{4}-\d{2}-\d{2}$/
/** 能当数值用的输入：去掉空格后是数字（允许千分位逗号）；不是数字时返回空串 */
const numText = (x: any) => {
  const s = String(x ?? '').trim().replace(/,/g, '')
  return s && asNum(s) !== null && !/%$/.test(s) ? s.slice(0, 40) : ''
}
/** 筛选器的值：不完整、不合法时返回 null（= 不筛选） */
export function normFilterValue(type: RFilterType, v: any): RFilterValue | null {
  if (!v || typeof v !== 'object') return null
  if (type === 'date') {
    if (v.mode === 'recent') {
      const days = Math.round(Number(v.days))
      return days >= 1 && days <= 366 ? { mode: 'recent', days, end: v.end === 'today' ? 'today' : 'yesterday' } : null
    }
    if (v.mode === 'month') {
      const offset = Math.round(Number(v.offset))
      return offset <= 0 && offset >= -24 ? { mode: 'month', offset } : null
    }
    if (v.mode === 'fixed') {
      const s = String(v.start || '')
      const e = String(v.end || '')
      return DAY_RE.test(s) && DAY_RE.test(e) && s <= e ? { mode: 'fixed', start: s, end: e } : null
    }
    return null
  }
  if (type === 'number') {
    const op = NUMBER_FILTER_OPS.find((o) => o.value === v.op)?.value
    if (!op) return null
    const a = numText(v.a)
    const b = op === 'between' ? numText(v.b) : ''
    if (!a && !b) return null
    return { op, ...(a ? { a } : {}), ...(b ? { b } : {}) }
  }
  const op = TEXT_FILTER_OPS.find((o) => o.value === v.op)?.value
  if (!op) return null
  const multi = op === 'in' || op === 'notin'
  const seen = new Set<string>()
  const values: string[] = []
  for (const x of Array.isArray(v.values) ? v.values : []) {
    const s = String(x ?? '').trim().slice(0, 200)
    if (!s || seen.has(s)) continue
    seen.add(s)
    values.push(s)
    if (values.length >= (multi ? 200 : 1)) break
  }
  return values.length ? { op, values } : null
}
function normReportFilters(a: any): ReportFilter[] {
  if (!Array.isArray(a)) return []
  const ids = new Set<string>()
  const out: ReportFilter[] = []
  for (const f of a) {
    if (out.length >= RFILTER_MAX) break
    const id = f && typeof f.id === 'string' ? f.id.replace(/[^A-Za-z0-9_-]/g, '').slice(0, 40) : ''
    const type = RFILTER_TYPES.find((t) => t.value === f?.type)?.value
    if (!id || !type || ids.has(id)) continue
    ids.add(id)
    const ws = new Set<string>()
    const bind: RFilterBinding[] = []
    for (const b of Array.isArray(f.bind) ? f.bind : []) {
      const w = b && typeof b.w === 'string' ? b.w : ''
      const field = b && typeof b.field === 'string' ? b.field.trim().slice(0, 128) : ''
      if (!w || !field || ws.has(w)) continue
      ws.add(w)
      bind.push({ w, field })
      if (bind.length >= RFILTER_BIND_MAX) break
    }
    const def = normFilterValue(type, f.def)
    out.push({ id, title: String(f.title || '').slice(0, 30), type, bind, ...(def ? { def } : {}) })
  }
  return out
}

const TAB_STYLE_KEYS = TAB_STYLES.map((t) => t.value)
export function normConfig(c: any): ReportConfig | null {
  if (!c || typeof c !== 'object') return null
  const out: ReportConfig = {}
  if (Array.isArray(c.tabs)) {
    const seen = new Set<string>()
    const tabs: ReportTab[] = []
    for (const t of c.tabs) {
      const id = t && t.id ? String(t.id) : ''
      if (!id || seen.has(id)) continue
      seen.add(id)
      const filters = normFilters(t.filters)
      tabs.push({ id, title: String(t.title || ''), ...(filters.length ? { filters } : {}) })
    }
    if (tabs.length) out.tabs = tabs
  }
  if (TAB_STYLE_KEYS.includes(c.tabStyle)) out.tabStyle = c.tabStyle
  if (c.toc && typeof c.toc === 'object' && 'show' in c.toc) out.toc = { show: c.toc.show !== false }
  const filters = normReportFilters(c.filters)
  if (filters.length) out.filters = filters
  return Object.keys(out).length ? out : null
}
/**
 * 保存前：只有一个 Tab 时不算分页；去掉没填完的筛选条件；
 * 筛选器去掉指向已移除组件的绑定（widgetIds 是报表里现有的组件），没起名的按顺序叫「筛选器 N」
 */
export function cleanConfig(c: ReportConfig | null | undefined, widgetIds?: Set<string>): ReportConfig | null {
  const n = normConfig(c)
  if (!n) return null
  const out: ReportConfig = { ...n }
  if (out.tabs && out.tabs.length >= 2) {
    out.tabs = out.tabs.map((t) => {
      const filters = cleanFilters(t.filters)
      return { id: t.id, title: t.title.trim() || '未命名', ...(filters.length ? { filters } : {}) }
    })
  } else delete out.tabs
  if (out.filters) {
    out.filters = out.filters.map((f, k) => ({
      ...f,
      title: f.title.trim() || `筛选器 ${k + 1}`,
      bind: widgetIds ? f.bind.filter((b) => widgetIds.has(b.w)) : f.bind,
    }))
  }
  return Object.keys(out).length ? out : null
}

function normOptions(o: any): WidgetOptions | undefined {
  if (!o || typeof o !== 'object') return undefined
  const out: WidgetOptions = {}
  if (Array.isArray(o.hiddenSeries) && o.hiddenSeries.length) out.hiddenSeries = o.hiddenSeries.map(String)
  if (['desc', 'asc', 'name'].includes(o.sort)) out.sort = o.sort
  if (Number(o.topN) > 0) out.topN = Math.min(200, Math.round(Number(o.topN)))
  if (o.foldOther) out.foldOther = true
  if (o.labels === 'on' || o.labels === 'off') out.labels = o.labels
  if (Array.isArray(o.columns) && o.columns.length) out.columns = o.columns.map(String)
  if (Number(o.rows) > 0) out.rows = Math.min(1000, Math.round(Number(o.rows)))
  if (Array.isArray(o.kpis) && o.kpis.length) {
    const list = o.kpis.map((v: any) => (typeof v === 'string' ? v : Number(v))).filter((v: any) => (typeof v === 'string' ? !!v : v >= 0))
    if (list.length) out.kpis = list
  }
  if (typeof o.text === 'string') out.text = o.text
  const filters = normFilters(o.filters)
  if (filters.length) out.filters = filters
  if (o.extremes) out.extremes = true
  if (o.level === 1 || o.level === 2) out.level = o.level
  if (o.query && typeof o.query === 'object') out.query = normQuery(o.query)
  return Object.keys(out).length ? out : undefined
}

function normDims(a: any, max: number, used: Set<string>): DimRef[] {
  if (!Array.isArray(a)) return []
  const out: DimRef[] = []
  for (const d of a) {
    const field = d && typeof d.field === 'string' ? (d.field === DATE_DIM ? d.field : d.field.trim().toLowerCase()) : ''
    if (!field || used.has(field) || out.length >= max) continue
    used.add(field)
    out.push(d.label ? { field, label: String(d.label) } : { field })
  }
  return out
}
export function normQuery(q: any): MetricQuery {
  const metrics: MetricRef[] = []
  for (const m of Array.isArray(q?.metrics) ? q.metrics : []) {
    const id = Number(m?.id)
    if (!(id > 0) || metrics.some((x) => x.id === id) || metrics.length >= 6) continue
    metrics.push({ id, name: String(m.name || '指标'), ...(m.code ? { code: String(m.code) } : {}), ...(m.unit ? { unit: String(m.unit) } : {}), ...(m.type ? { type: String(m.type) } : {}) })
  }
  const used = new Set<string>()
  const dims = normDims(q?.dims, 3, used)
  const colDims = normDims(q?.colDims, 1, used)
  const r = q?.range || {}
  const range: MetricRange = r.mode === 'fixed'
    ? { mode: 'fixed', start: String(r.start || ''), end: String(r.end || '') }
    : { mode: 'recent', days: Math.max(1, Math.min(366, Math.round(Number(r.days)) || 7)), end: r.end === 'today' ? 'today' : 'yesterday' }
  return { metrics, dims, ...(colDims.length ? { colDims } : {}), range, ...(typeof q?.totals === 'boolean' ? { totals: q.totals } : {}) }
}

/** 文本、章节、指标图表不引用收藏 */
export const needsFavorite = (type: WidgetType) => type !== 'text' && type !== 'section' && type !== 'metric'

export function normLayoutItem(it: any): LayoutItem {
  const span = Math.round(Number(it?.span))
  const height = Number(it?.height)
  const fid = Number(it?.favoriteId ?? it?.favorite_id)
  const type: WidgetType = ['text', 'kpi', 'section', 'metric'].includes(it?.type) ? it.type : 'favorite'
  const out: LayoutItem = {
    id: it?.id ? String(it.id) : uid(),
    type,
    span: span >= 1 && span <= 12 ? span : 6,
    height: height >= MIN_HEIGHT && height <= 1200 ? Math.round(height) : type === 'favorite' || type === 'metric' ? 300 : 120,
  }
  if (needsFavorite(type) && fid > 0) out.favoriteId = fid
  if (it?.tab) out.tab = String(it.tab)
  if (it?.title) out.title = String(it.title)
  if (it?.desc) out.desc = String(it.desc)
  if (it?.chartType) out.chartType = String(it.chartType)
  if (it?.hideHeader) out.hideHeader = true
  const options = normOptions(it?.options)
  if (options) out.options = options
  return out
}

/** 保存前去掉空值，报表 JSON 保持精简 */
export function cleanLayoutItem(it: LayoutItem): LayoutItem {
  const out: LayoutItem = { id: it.id, type: it.type, span: it.span, height: it.height }
  if (needsFavorite(it.type) && it.favoriteId) out.favoriteId = it.favoriteId
  if (it.tab) out.tab = it.tab
  if (it.title && it.title.trim()) out.title = it.title.trim()
  if (it.desc && it.desc.trim()) out.desc = it.desc.trim()
  if (it.chartType) out.chartType = it.chartType
  if (it.hideHeader) out.hideHeader = true
  const options = normOptions(it.options ? { ...it.options, filters: cleanFilters(it.options.filters) } : undefined)
  if (options) out.options = options
  return out
}

const PRESET_KEYS: StylePreset[] = ['card', 'business', 'compact']

function normStyle(s: any): ReportStyle | null {
  if (!s || typeof s !== 'object' || !PRESET_KEYS.includes(s.preset)) return null
  const out: ReportStyle = { preset: s.preset }
  if (typeof s.at === 'string') out.at = s.at
  if (typeof s.sig === 'string') out.sig = s.sig
  if (s.before && Array.isArray(s.before.layout)) {
    out.before = {
      layout: s.before.layout.map(normLayoutItem),
      style: s.before.style && PRESET_KEYS.includes(s.before.style.preset) ? { preset: s.before.style.preset } : null,
    }
  }
  return out
}

export function normReport(r: any): Report {
  return {
    ...r,
    layout: Array.isArray(r?.layout)
      ? r.layout.map(normLayoutItem).filter((x: LayoutItem) => !needsFavorite(x.type) || !!x.favoriteId)
      : [],
    status: r?.status || 'draft',
    style: normStyle(r?.style),
    config: normConfig(r?.config),
    stylePreset: PRESET_KEYS.includes(r?.stylePreset) ? r.stylePreset : normStyle(r?.style)?.preset ?? null,
  }
}

// ------------------------------------------------------------------ 过滤器（只作用在数据快照上，不改收藏和 SQL）

const isBlank = (v: any) => v === null || v === undefined || (typeof v === 'string' && v.trim() === '')
/** 能当数字比的值：数字，或者「1,234」「12.5%」这样的文字 */
function asNum(v: any): number | null {
  if (typeof v === 'number') return isFinite(v) ? v : null
  if (typeof v !== 'string') return null
  const s = v.trim().replace(/,/g, '').replace(/%$/, '')
  if (!s || !/^[-+]?(\d+\.?\d*|\.\d+)(e[-+]?\d+)?$/i.test(s)) return null
  const n = Number(s)
  return isFinite(n) ? n : null
}
const splitValues = (s: string) => s.split(/[,，、;；\n]/).map((x) => x.trim()).filter(Boolean)
function sameValue(v: any, want: string): boolean {
  const a = asNum(v)
  const b = asNum(want)
  if (a !== null && b !== null) return a === b
  return String(v).trim() === want.trim()
}

const p2 = (n: number) => String(n).padStart(2, '0')
const fmtDay = (d: Date) => `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())}`
function validDay(y: number, m: number, d: number): string | null {
  if (m < 1 || m > 12 || d < 1 || d > 31) return null
  const x = new Date(y, m - 1, d)
  return x.getMonth() === m - 1 ? fmtDay(x) : null
}
/** yyyy-mm-dd 换成天数，只用来比远近 */
const dayNum = (s: string) => Date.UTC(+s.slice(0, 4), +s.slice(5, 7) - 1, +s.slice(8, 10)) / 86400000
/**
 * 没写年份的日期（11-24）：在参照时间范围（起~止，可以只有一头）前后各一年里，挑离这段时间最近的那一年。
 * 落在范围里的距离是 0，所以跨年的范围（2025-12-28 ~ 2026-01-03）里 12-28 是上一年、01-02 是下一年。
 */
function noYearDay(mo: number, d: number, ref: string): string | null {
  const [a, b] = rangeParts(ref)
  const lo = DAY_RE.test(a) ? a : DAY_RE.test(b) ? b : ''
  if (!lo) return null
  const hi = DAY_RE.test(b) && b >= lo ? b : lo
  let best: string | null = null
  let gap = Infinity
  for (let y = +lo.slice(0, 4) - 1; y <= +hi.slice(0, 4) + 1; y++) {
    const day = validDay(y, mo, d)
    if (!day) continue
    const g = day < lo ? dayNum(lo) - dayNum(day) : day > hi ? dayNum(day) - dayNum(hi) : 0
    if (g < gap) {
      gap = g
      best = day
    }
  }
  return best
}
/**
 * 一个值代表的日期区间（起止都是 yyyy-mm-dd）：日期 / 日期时间 → 当天；年月 → 整月；ISO 周（2026-W48）→ 周一到周日；
 * 季度 → 整季；年 → 整年。认不出来时返回 null。按日期筛选时，区间和筛选的起止有交集就算满足。
 * ref 是这份数据的时间范围（起~止，见 yearRef）：给了它，没写年份的 11-24、11/24、11月24日 也认，年份按它推断；
 * 不给时不认这种写法（同样的写法也可能是编号、分组）。点号分隔的 11.24 不认，免得把小数当日期。
 */
export function dayRange(v: any, ref?: string | null): { from: string; to: string } | null {
  if (isBlank(v)) return null
  const s = String(v).trim()
  let m = s.match(/^(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})日?(?:$|[\sT])/) || s.match(/^(\d{4})(\d{2})(\d{2})$/)
  if (m) {
    const d = validDay(+m[1], +m[2], +m[3])
    return d ? { from: d, to: d } : null
  }
  m = s.match(/^(\d{4})[-/.年](\d{1,2})月?$/)
  if (m) {
    const y = +m[1]
    const mo = +m[2]
    if (mo < 1 || mo > 12) return null
    return { from: fmtDay(new Date(y, mo - 1, 1)), to: fmtDay(new Date(y, mo, 0)) }
  }
  m = s.match(/^(\d{4})-?W(\d{1,2})$/i)
  if (m) {
    const w = +m[2]
    if (w < 1 || w > 53) return null
    const jan4 = new Date(+m[1], 0, 4)
    const mon = new Date(+m[1], 0, 4 - ((jan4.getDay() + 6) % 7) + (w - 1) * 7)
    return { from: fmtDay(mon), to: fmtDay(new Date(mon.getFullYear(), mon.getMonth(), mon.getDate() + 6)) }
  }
  m = s.match(/^(\d{4})\s*[-年]?\s*(?:Q|第)([1-4])(?:季度?)?$/i)
  if (m) {
    const q = +m[2]
    return { from: fmtDay(new Date(+m[1], q * 3 - 3, 1)), to: fmtDay(new Date(+m[1], q * 3, 0)) }
  }
  m = s.match(/^(\d{4})\s*年$/)
  if (m) return { from: `${m[1]}-01-01`, to: `${m[1]}-12-31` }
  if (ref) {
    m = s.match(/^(\d{1,2})[-/月](\d{1,2})日?$/)
    if (m) {
      const d = noYearDay(+m[1], +m[2], ref)
      return d ? { from: d, to: d } : null
    }
  }
  return null
}
/**
 * 收藏数据的时间范围（起~止），给数据里没写年份的日期推断年份用：记录了时间范围就用它；
 * 没有时用取数的那天（重新取数的时间，没有就用收藏的时间）往前一年。都没有时返回空串（不认没写年份的日期）。
 */
export function yearRef(f?: Favorite | null): string {
  if (!f) return ''
  const p: any = f.payload || {}
  const tr = p.time_range
  const s = tr && tr.start ? String(tr.start).slice(0, 10) : ''
  const e = tr && tr.end ? String(tr.end).slice(0, 10) : ''
  if (DAY_RE.test(s)) return `${s}~${DAY_RE.test(e) && e >= s ? e : s}`
  const at = String(p.refreshed_at || f.createdAt || '').slice(0, 10)
  if (!DAY_RE.test(at)) return ''
  return `${fmtDay(new Date(+at.slice(0, 4), +at.slice(5, 7) - 1, +at.slice(8, 10) - 365))}~${at}`
}
/** 一列值看起来是日期：八成以上认得出日期区间（ref 见 dayRange） */
function dateLike(vals: any[], ref?: string): boolean {
  const xs = vals.filter((v) => !isBlank(v)).slice(0, 30)
  return xs.length > 0 && xs.filter((v) => dayRange(v, ref) !== null).length >= Math.ceil(xs.length * 0.8)
}

/**
 * 一个值满不满足一条条件：两边都是数字时按数值比，否则按文字比（日期也按文字比：2026-11-01 < 2026-11-15）。
 * 报表筛选器的 between 按数值比（a~b，可以只有一头），daterange 按日期区间有没有交集比。
 */
export function testCond(v: any, c: FilterCond): boolean {
  if (c.op === 'null') return isBlank(v)
  if (c.op === 'notnull') return !isBlank(v)
  const want = String(c.value ?? '').trim()
  if (c.op === 'daterange') {
    const [a, b] = rangeParts(want)
    const r = dayRange(v, c.ref)
    return !!r && (!a || r.to >= a) && (!b || r.from <= b)
  }
  if (c.op === 'between') {
    const n = asNum(v)
    if (n === null) return false
    const [a, b] = rangeParts(want).map(asNum)
    return (a === null || n >= a) && (b === null || n <= b)
  }
  // 空值只满足「不等于」「不包含」「不属于」
  if (isBlank(v)) return c.op === '!=' || c.op === 'notcontains' || c.op === 'notin'
  const s = String(v).trim()
  const list = () => (c.values?.length ? c.values : splitValues(want))
  switch (c.op) {
    case 'contains': return s.toLowerCase().includes(want.toLowerCase())
    case 'notcontains': return !s.toLowerCase().includes(want.toLowerCase())
    case 'in': return list().some((x) => sameValue(v, x))
    case 'notin': return !list().some((x) => sameValue(v, x))
    case '=': return sameValue(v, want)
    case '!=': return !sameValue(v, want)
  }
  const a = asNum(v)
  const b = asNum(want)
  const cmp = a !== null && b !== null ? a - b : s.localeCompare(want, 'zh-CN', { numeric: true })
  switch (c.op) {
    case '>': return cmp > 0
    case '>=': return cmp >= 0
    case '<': return cmp < 0
    case '<=': return cmp <= 0
  }
  return true
}

/** 过滤器里的字段：dim 图表的维度 / measure 图表的系列 / text、number 表格的列 */
export type FieldKind = 'dim' | 'measure' | 'text' | 'number'
export interface DataField { name: string; kind: FieldKind }

/** 图表维度（类目）在过滤器里的名字：和表格视图的第一列一致 */
export const dimName = (chart: ChartSpec) => chart?.x_label || '维度'

function kindOfValues(vals: any[]): 'text' | 'number' {
  const xs = vals.filter((v) => !isBlank(v)).slice(0, 30)
  return xs.length > 0 && xs.every((v) => asNum(v) !== null) ? 'number' : 'text'
}

/**
 * 组件数据里能用来过滤的字段：图表 = 维度 + 各系列；只有表格的图表 = 完整结果的列；明细表 = 各列；
 * 指标图表 = 放进来的维度（条件放进查询）+ 各指标（在结果上过滤）
 */
export function fieldsOf(it: { type: WidgetType; favorite?: Favorite | null; chartType?: string; options?: WidgetOptions }): DataField[] {
  if (it.type === 'metric') {
    const q = it.options?.query
    if (!q) return []
    const ct: MetricChartType = isMetricChartType(it.chartType) ? it.chartType : 'bar'
    const { rows, cols } = metricDims(ct, q)
    const out: DataField[] = [...rows, ...cols].map((d) => ({ name: dimLabel(d), kind: 'dim' as FieldKind }))
    metricsUsed(ct, q).forEach((m) => { if (!out.some((f) => f.name === m.name)) out.push({ name: m.name, kind: 'measure' }) })
    return out
  }
  if (it.type !== 'favorite' || !it.favorite) return []
  const p: any = it.favorite.payload || {}
  if (it.favorite.itemType === 'chart' && p.chart) {
    const c: ChartSpec = p.chart
    const raw = c.raw
    if (!(c.categories || []).length) {
      return raw?.columns?.length ? raw.columns.map((name, k) => ({ name, kind: kindOfValues((raw.rows || []).map((r) => r[k])) })) : []
    }
    const out: DataField[] = [{ name: dimName(c), kind: 'dim' }]
    ;[...(c.series || []), ...(c.extra_series || [])].forEach((x) => {
      if (x?.name && !out.some((f) => f.name === x.name)) out.push({ name: x.name, kind: 'measure' })
    })
    return out
  }
  if (it.favorite.itemType === 'table' && p.table) {
    const t: FavoriteTable = p.table
    return (t.columns || []).map((c, k) => ({ name: c.label || c.name, kind: kindOfValues((t.rows || []).map((r) => r[k])) }))
  }
  return []
}

/**
 * 按条件过滤图表的类目：字段是维度时比类目本身，是系列名时比这个类目上该系列的数值。
 * 对不上任何字段的条件不生效——Tab 页的筛选只对含有这个字段的组件起作用。
 */
export function filterChart(chart: ChartSpec, conds: FilterCond[]): ChartSpec {
  if (!chart || !conds.length) return chart
  const cats = chart.categories || []
  const raw = chart.raw
  if (!cats.length && raw?.columns?.length) {
    const use = conds.map((c) => ({ c, k: raw.columns.indexOf(c.field) })).filter((x) => x.k >= 0)
    if (!use.length) return chart
    return { ...chart, raw: { columns: raw.columns, rows: (raw.rows || []).filter((r) => use.every((x) => testCond(r[x.k], x.c))) } }
  }
  const dim = dimName(chart)
  const all = [...(chart.series || []), ...(chart.extra_series || [])]
  const use: { c: FilterCond; get: (i: number) => any }[] = []
  for (const c of conds) {
    if (c.field === dim) use.push({ c, get: (i) => cats[i] })
    else {
      const s = all.find((x) => x.name === c.field)
      if (s) use.push({ c, get: (i) => s.data?.[i] })
    }
  }
  if (!use.length) return chart
  const keep = cats.map((_, i) => i).filter((i) => use.every((u) => testCond(u.get(i), u.c)))
  if (keep.length === cats.length) return chart
  const pick = (d: any[] = []) => keep.map((i) => d[i])
  const out: ChartSpec = {
    ...chart,
    categories: pick(cats),
    series: (chart.series || []).map((s) => ({ name: s.name, data: pick(s.data) })),
    ...(chart.extra_series ? { extra_series: chart.extra_series.map((s) => ({ name: s.name, data: pick(s.data) })) } : {}),
  }
  // 完整结果（raw）的行和过滤后的类目对不上了：表格视图改用图上的数据
  delete out.raw
  return out
}

/** 漏斗最多几层 */
export const FUNNEL_MAX_LAYERS = 12

/** 这种展示形式适不适合这份图表数据（报表里添加 / 切换时用） */
export function fitsChartType(chart: ChartSpec | null | undefined, type: string): boolean {
  if (!chart || !(chart.series || []).length) return false
  const cats = chart.categories || []
  if (type === 'trend') return cats.length >= 2 && timeLike(cats)
  if (type === 'funnel') {
    // 漏斗的每一层是一个阶段：按日期 / 月份分组的数据不是阶段；层数太多也读不了
    const n = funnelLayers(chart).length
    return n >= 2 && n <= FUNNEL_MAX_LAYERS && !(cats.length > 1 && timeLike(cats))
  }
  if (type === 'rank') return cats.length >= 2 && !timeLike(cats)
  return true
}

/** 组件实际生效的过滤条件：自己的 + 所在 Tab 页里对得上字段的 */
export function activeFilters(it: ReportItem, tabFilters?: FilterCond[]): FilterCond[] {
  const own = cleanFilters(it.options?.filters)
  const tab = cleanFilters(tabFilters)
  if (!tab.length) return own
  const names = new Set(fieldsOf(it).map((f) => f.name))
  return [...own, ...tab.filter((c) => names.has(c.field))]
}

// ------------------------------------------------------------------ 报表筛选器：绑定哪些组件、落到组件上是什么效果

/** 筛选器能绑定的组件：收藏的图表（含趋势卡、漏斗、排行榜）和表格、指标图表。指标卡、文本、SQL、分析建议不行 */
export function filterable(it: { type: WidgetType; favorite?: Favorite | null }): boolean {
  if (it.type === 'metric') return true
  if (it.type !== 'favorite' || !it.favorite) return false
  const p: any = it.favorite.payload || {}
  return (it.favorite.itemType === 'chart' && !!p.chart) || (it.favorite.itemType === 'table' && !!p.table)
}
/** 收藏的数据按列看：图表 = 维度列 + 各系列；只有完整结果的图表、表格 = 各列 */
function favColumns(f: Favorite): { name: string; values: any[]; role: 'dim' | 'series' | 'col' }[] {
  const p: any = f.payload || {}
  if (f.itemType === 'chart' && p.chart) {
    const c: ChartSpec = p.chart
    const cats = c.categories || []
    if (cats.length) {
      const out: { name: string; values: any[]; role: 'dim' | 'series' | 'col' }[] = [{ name: dimName(c), values: cats, role: 'dim' }]
      ;[...(c.series || []), ...(c.extra_series || [])].forEach((x) => {
        if (x?.name && !out.some((o) => o.name === x.name)) out.push({ name: x.name, values: x.data || [], role: 'series' })
      })
      return out
    }
    const raw = c.raw
    return raw?.columns?.length ? raw.columns.map((name, k) => ({ name, values: (raw.rows || []).map((r) => r[k]), role: 'col' as const })) : []
  }
  if (f.itemType === 'table' && p.table) {
    const t: FavoriteTable = p.table
    return (t.columns || []).map((col, k) => ({ name: col.label || col.name, values: (t.rows || []).map((r) => r[k]), role: 'col' as const }))
  }
  return []
}
/** 绑定时可选的字段：name 存进绑定里，label 给人看 */
export interface BindField { name: string; label: string }
/**
 * 一个组件里能给某种筛选器用的字段：
 *   - 日期：看起来是日期的维度 / 列；指标图表固定是「数据时间」（按筛选的日期现查）；
 *   - 数值：图表的系列、数值列；指标图表的各指标；
 *   - 文本：图表的维度、非数值列；指标图表放进来的维度（日期除外）。
 */
export function bindableFields(it: ReportItem, type: RFilterType): BindField[] {
  if (it.type === 'metric') {
    const q = it.options?.query
    if (!q) return []
    const ct: MetricChartType = isMetricChartType(it.chartType) ? it.chartType : 'bar'
    const ms = metricsUsed(ct, q)
    if (type === 'date') return ms.length ? [{ name: DATE_DIM, label: '数据时间' }] : []
    if (type === 'number') return ms.map((m) => ({ name: m.name, label: m.name }))
    const { rows, cols } = metricDims(ct, q)
    return [...rows, ...cols].filter((d) => d.field !== DATE_DIM).map((d) => ({ name: dimLabel(d), label: dimLabel(d) }))
  }
  if (!filterable(it) || !it.favorite) return []
  const ref = yearRef(it.favorite)
  return favColumns(it.favorite)
    .filter((c) => {
      if (type === 'date') return c.role !== 'series' && dateLike(c.values, ref)
      const num = c.role === 'series' || (c.role === 'col' && kindOfValues(c.values) === 'number')
      return type === 'number' ? num : !num
    })
    .map((c) => ({ name: c.name, label: c.name }))
}
/** 收藏里某个字段出现过的值（去重，给文本筛选器做候选）；指标图表的值由页面从取数结果里收集 */
export function favFieldValues(it: ReportItem, field: string, max = 300): string[] {
  if (it.type !== 'favorite' || !it.favorite) return []
  const col = favColumns(it.favorite).find((c) => c.name === field)
  if (!col) return []
  const out = new Set<string>()
  for (const v of col.values) {
    if (isBlank(v)) continue
    out.add(String(v).trim())
    if (out.size >= max) break
  }
  return [...out]
}

/** 日期筛选的值换成起止日期（最近 N 天、本月按今天推算） */
export function dateFilterRange(v: DateFilterValue | null | undefined): { start: string; end: string } | null {
  if (!v) return null
  if (v.mode === 'fixed') return v.start && v.end ? { start: v.start, end: v.end } : null
  if (v.mode === 'recent') return metricRangeDates(v)
  const now = new Date()
  const first = new Date(now.getFullYear(), now.getMonth() + v.offset, 1)
  return { start: fmtDay(first), end: v.offset === 0 ? fmtDay(now) : fmtDay(new Date(first.getFullYear(), first.getMonth() + 1, 0)) }
}
/** 筛选器的值写成一句话：最近 7 天 / 100 ~ 500 / 电话、邮件；没有值是「全部」 */
export function filterValueText(type: RFilterType, v: RFilterValue | null | undefined): string {
  if (!v) return '全部'
  if (type === 'date') {
    const d = v as DateFilterValue
    if (d.mode === 'recent') return d.days === 1 ? (d.end === 'today' ? '今天' : '昨天') : `最近 ${d.days} 天${d.end === 'today' ? '（含今天）' : ''}`
    if (d.mode === 'month') return d.offset === 0 ? '本月' : d.offset === -1 ? '上月' : (dateFilterRange(d)?.start || '').slice(0, 7)
    return d.start === d.end ? d.start : `${d.start} ~ ${d.end}`
  }
  if (type === 'number') {
    const n = v as NumberFilterValue
    if (n.op === 'between') return n.a && n.b ? `${n.a} ~ ${n.b}` : n.a ? `≥ ${n.a}` : `≤ ${n.b}`
    return `${NUMBER_FILTER_OPS.find((o) => o.value === n.op)?.sym || n.op} ${n.a}`
  }
  const t = v as TextFilterValue
  const head = t.values.slice(0, 2).join('、') + (t.values.length > 2 ? ` 等 ${t.values.length} 个` : '')
  if (t.op === 'in') return head
  if (t.op === 'notin') return `排除 ${head}`
  return `${t.op === 'contains' ? '包含' : '不包含'}「${t.values[0]}」`
}
/** 筛选器落到一个组件上的效果：过滤条件；绑定了指标图表的数据时间时，还有替换它的时间范围 */
export interface FilterEffect {
  conds: FilterCond[]
  range: MetricRange | null
  /** 给人看的说明：数据时间 2026-11-24 ~ 2026-11-30（筛选器「日期」） */
  notes: string[]
}
export function filterEffect(filters: ReportFilter[], valueOf: (f: ReportFilter) => RFilterValue | null, it: ReportItem): FilterEffect {
  const out: FilterEffect = { conds: [], range: null, notes: [] }
  for (const f of filters) {
    const b = f.bind.find((x) => x.w === it.id)
    if (!b) continue
    const v = valueOf(f)
    if (!v) continue
    if (f.type === 'date') {
      const d = v as DateFilterValue
      const r = dateFilterRange(d)
      if (!r) continue
      if (it.type === 'metric' && b.field === DATE_DIM) {
        out.range = d.mode === 'recent' ? { mode: 'recent', days: d.days, end: d.end } : { mode: 'fixed', start: r.start, end: r.end }
        out.notes.push(`数据时间 ${r.start === r.end ? r.start : r.start + ' ~ ' + r.end}（筛选器「${f.title || '日期'}」）`)
      } else {
        // 收藏的数据里可能有没写年份的日期（11-24）：带上收藏的时间范围，按它推断年份
        const ref = it.type === 'favorite' ? yearRef(it.favorite) : ''
        out.conds.push({ field: b.field, op: 'daterange', value: `${r.start}~${r.end}`, ...(ref ? { ref } : {}) })
      }
    } else if (f.type === 'number') {
      const n = v as NumberFilterValue
      out.conds.push(n.op === 'between' ? { field: b.field, op: 'between', value: `${n.a || ''}~${n.b || ''}` } : { field: b.field, op: n.op, value: n.a || '' })
    } else {
      const t = v as TextFilterValue
      if (t.op === 'in' || t.op === 'notin') out.conds.push({ field: b.field, op: t.op, value: t.values.join('、'), values: t.values })
      else out.conds.push({ field: b.field, op: t.op, value: t.values[0] })
    }
  }
  return out
}

// ------------------------------------------------------------------ 把组件设置应用到数据上（只影响展示）

const numOf = (v: any) => {
  const n = typeof v === 'number' ? v : Number(v)
  return isFinite(n) ? n : 0
}

/** 图表：过滤 → 隐藏系列 → 排序 → Top N（可把其余合并为「其他」）→ 数据标签、最大最小值。extraFilters 是所在 Tab 页的筛选和绑定了它的报表筛选器 */
export function applyChartOptions(chart: ChartSpec, o?: WidgetOptions, extraFilters?: FilterCond[]): ChartSpec {
  if (!chart) return chart
  const conds = cleanFilters([...(o?.filters || []), ...(extraFilters || [])], RUN_MAX)
  if (conds.length) chart = filterChart(chart, conds)
  if (!o) return chart
  const hidden = new Set(o.hiddenSeries || [])
  let series = (chart.series || []).filter((s) => !hidden.has(s.name))
  if (!series.length) series = (chart.series || []).slice(0, 1)
  let idx = (chart.categories || []).map((_, i) => i)
  const first = series[0]?.data || []
  if (o.sort === 'desc') idx.sort((a, b) => numOf(first[b]) - numOf(first[a]))
  else if (o.sort === 'asc') idx.sort((a, b) => numOf(first[a]) - numOf(first[b]))
  else if (o.sort === 'name') idx.sort((a, b) => String(chart.categories[a]).localeCompare(String(chart.categories[b]), 'zh-CN', { numeric: true }))
  let categories = idx.map((i) => chart.categories[i])
  let data = series.map((s) => idx.map((i) => s.data[i]))
  const n = o.topN || 0
  if (n > 0 && categories.length > n) {
    const rest = data.map((d) => d.slice(n).reduce((a, b) => a + numOf(b), 0))
    categories = categories.slice(0, n)
    data = data.map((d) => d.slice(0, n))
    if (o.foldOther) {
      categories = [...categories, '其他']
      data = data.map((d, k) => [...d, rest[k]])
    }
  }
  const extra = (chart.extra_series || []).map((s) => ({ name: s.name, data: idx.map((i) => s.data[i]).slice(0, n > 0 ? n : undefined) }))
  return {
    ...chart,
    categories,
    series: series.map((s, k) => ({ name: s.name, data: data[k] })),
    // 合并出了「其他」之后，附加列对不上行数，表格视图里就不再带了
    extra_series: n > 0 && o.foldOther ? [] : extra,
    ...(o.labels === 'on' || o.labels === 'off' ? { show_labels: o.labels === 'on' } : {}),
    ...(o.extremes ? { show_extremes: true } : {}),
  }
}

/** 指标卡：按设置挑出要显示的关键数字（按 key；旧设置按下标） */
export function pickKpis(all: any[], pick?: (string | number)[]): any[] {
  if (!pick || !pick.length) return all
  return pick.map((p) => (typeof p === 'string' ? all.find((k) => k && k.key === p) : all[p])).filter(Boolean)
}

/** 表格：过滤行 → 按设置挑列、调整列顺序 → 限制行数。extraFilters 是所在 Tab 页的筛选和绑定了它的报表筛选器 */
export function applyTableOptions(table: FavoriteTable, o?: WidgetOptions, extraFilters?: FilterCond[]): FavoriteTable {
  if (!table) return table
  let columns = table.columns || []
  let rows = table.rows || []
  let filteredFrom = 0
  const conds = cleanFilters([...(o?.filters || []), ...(extraFilters || [])], RUN_MAX)
  if (conds.length) {
    const use = conds
      .map((c) => ({ c, k: columns.findIndex((col) => (col.label || col.name) === c.field || col.name === c.field) }))
      .filter((x) => x.k >= 0)
    if (use.length) {
      const before = rows.length
      rows = rows.filter((r) => use.every((x) => testCond(r[x.k], x.c)))
      if (rows.length < before) filteredFrom = before
    }
  }
  const mark = filteredFrom ? { filtered_from: filteredFrom } : {}
  if (!o) return filteredFrom ? { ...table, rows, ...mark } : table
  if (o.columns && o.columns.length) {
    const pos = new Map(columns.map((c, i) => [c.name, i] as [string, number]))
    const pick = o.columns.filter((name) => pos.has(name)).map((name) => pos.get(name) as number)
    if (pick.length) {
      columns = pick.map((i) => table.columns[i])
      rows = rows.map((r) => pick.map((i) => r[i]))
    }
  }
  const saved = rows.length
  if (o.rows && o.rows > 0) rows = rows.slice(0, o.rows)
  return { ...table, columns, rows, ...(rows.length < saved ? { snapshot_rows: saved } : {}), ...mark }
}

function normFolder(f: any): ReportFolder {
  return {
    id: Number(f?.id) || 0,
    name: String(f?.name || ''),
    count: Number(f?.count) || 0,
    mine: !!f?.mine,
    canEdit: !!f?.canEdit,
    creator: String(f?.creator || ''),
  }
}

export const reportApi = {
  /** scope=mine：只要自己的报表；不传：自己的 + 空间内已发布的 */
  async list(scope?: 'mine'): Promise<Report[]> {
    return asList(await http.get<any>('/reports', scope ? { size: 200, scope } : { size: 200 })).map(normReport)
  },
  /**
   * 报表广场：空间里所有人已发布的报表；q 空格分隔的关键词，who 只看自己 / 别人发布的。
   * folder 只看这个文件夹里的；不传是广场首页（只列不在文件夹里的，搜索或按作者筛选时连文件夹里的一起找）
   */
  async plaza(q?: string, who?: 'mine' | 'others', folder?: number | null): Promise<PlazaResult> {
    const params: Record<string, string> = {}
    if (q && q.trim()) params.q = q.trim()
    if (who) params.who = who
    if (folder) params.folder = String(folder)
    const r = await http.get<any>('/reports/plaza', params)
    return {
      items: Array.isArray(r?.items) ? r.items.map((x: any) => ({
        ...x,
        composition: x?.composition && typeof x.composition === 'object' ? x.composition : {},
        widgetTitles: Array.isArray(x?.widgetTitles) ? x.widgetTitles.map(String) : [],
        matched: Array.isArray(x?.matched) ? x.matched.map(String) : [],
        summaryPreview: x?.summaryPreview || '',
        stylePreset: PRESET_KEYS.includes(x?.stylePreset) ? x.stylePreset : null,
        folder: x?.folder && x.folder.id ? { id: Number(x.folder.id), name: String(x.folder.name || '') } : null,
        canMove: !!x?.canMove,
        canDelete: !!x?.canDelete,
        viewCount: Number(x?.viewCount) || 0,
        lastViewedAt: x?.lastViewedAt || null,
      })) : [],
      total: Number(r?.total) || 0,
      authors: Array.isArray(r?.authors) ? r.authors : [],
      scope: { total: Number(r?.scope?.total) || 0, mine: Number(r?.scope?.mine) || 0 },
      rootCount: Number(r?.rootCount) || 0,
      canManage: !!r?.canManage,
      folders: Array.isArray(r?.folders) ? r.folders.map(normFolder) : [],
      folder: r?.folder ? normFolder(r.folder) : null,
    }
  },
  /** 新建文件夹（空间内共享） */
  async createFolder(name: string): Promise<ReportFolder> {
    return normFolder(await http.post<any>('/reports/folders', { name }))
  },
  async renameFolder(id: number, name: string): Promise<ReportFolder> {
    return normFolder(await http.put<any>(`/reports/folders/${id}`, { name }))
  },
  /** 删除文件夹：里面的报表回到广场首页，返回移回去的报表数 */
  async removeFolder(id: number): Promise<number> {
    const r = await http.del<any>(`/reports/folders/${id}`)
    return Number(r?.moved) || 0
  },
  /** 把报表放进文件夹；folderId 为 null 时移出文件夹（不改报表的更新时间） */
  moveToFolder: (id: number, folderId: number | null) => http.put<any>(`/reports/${id}/folder`, { folderId }),
  async create(body: { title: string; description?: string }): Promise<Report> {
    return normReport(await http.post<any>('/reports', body))
  },
  /** 报表详情：{report, items}，items 为按 layout 解析出的组件（带上引用的收藏） */
  async get(id: number): Promise<ReportDetail> {
    const r = await http.get<any>(`/reports/${id}`)
    const report = normReport(r?.report ?? r)
    const raw: any[] = Array.isArray(r?.items) ? r.items : report.layout.map((l) => ({ ...l, favorite: null }))
    const items = raw
      .map((it) => ({ ...normLayoutItem(it), favorite: it?.favorite ? normalizeFavorite(it.favorite) : null }))
      .filter((it) => !needsFavorite(it.type) || !!it.favoriteId)
    return { report, items }
  },
  /** style：传对象 = 设置美化方案；传 null = 回到默认样式；不传 = 不动。config 同理（Tab 页、层级目录） */
  update: (id: number, body: { title: string; description?: string | null; layout: LayoutItem[]; status?: string; style?: ReportStyle | null; config?: ReportConfig | null }) =>
    http.put<any>(`/reports/${id}`, body),
  /** 删除报表：作者或空间管理员；报表里引用的收藏不会被删除，删除后不能恢复 */
  remove: (id: number) => http.del(`/reports/${id}`),
  /** 指标图表的指标库：空间里没停用的指标，带能不能放进报表、属于哪份数据、有哪些维度 */
  async metricFields(): Promise<MetricFields> {
    const r = await http.get<any>('/report-metrics/fields')
    const metrics: MetricField[] = (Array.isArray(r?.metrics) ? r.metrics : []).map((m: any) => ({
      ...m,
      id: Number(m.id),
      name: String(m.name || m.code || ''),
      type: String(m.type || ''),
      data: String(m.data || ''),
      dataLabel: String(m.dataLabel || ''),
      dims: Array.isArray(m.dims) ? m.dims.map((d: any) => ({ field: String(d.field), label: String(d.label || d.field) })) : [],
      usable: !!m.usable,
    }))
    return { metrics, dateDim: r?.dateDim?.field ? r.dateDim : { field: DATE_DIM, label: '日期' } }
  },
  /** 指标图表取数（以当前用户身份经过数据过滤 Harness）；出错时不弹全局提示，由组件自己显示原因 */
  metricQuery: (body: Record<string, any>) => http.post<MetricResult>('/report-metrics/query', body, { silent: true }),
  /** AI 总结报表（可能耗时几十秒） */
  summary: (id: number) => http.post<any>(`/reports/${id}/summary`),
  push: (id: number, channelId?: string | null) => http.post<any>(`/reports/${id}/push`, channelId ? { channelId } : {}),
}
