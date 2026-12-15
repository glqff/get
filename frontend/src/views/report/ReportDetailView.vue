<script setup lang="ts">
/**
 * 报表：查看 + 搭建。
 * 搭建模式参考 BI 仪表板的做法，让用户干预每一步：
 *   - 画布是 12 列栅格：拖动组件左上角的把手调整顺序，拖右边 / 下边 / 右下角调整宽高（也保留按钮，键盘可操作）；
 *   - 组件除了收藏夹里的图表 / 表格 / SQL / 分析，还可以加「文本」「指标卡」「指标趋势卡」「漏斗图」「排行榜」和「章节」；
 *   - 可以分 Tab 页（每页有自己的筛选，四种样式）；章节组成「报表层级目录」，查看时顶部吸顶，点节点跳转、往下读自动高亮；
 *   - 点选一个组件，在右侧面板里改标题、图表类型、系列显隐、排序、Top N、数据标签、表格列与行数等；
 *   - 这些设置只影响这张报表里的展示，不改收藏本身；「重新取数」才会用保存的 SQL 更新数据。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { onBeforeRouteLeave, useRoute, useRouter } from 'vue-router'
import {
  ArrowLeft, ArrowRight, BarChart3, CalendarDays, Check, ChevronDown, ChevronLeft, ChevronRight, ChevronUp, Clock, Filter, Gauge, Grid3x3, GripVertical, LayoutDashboard,
  LineChart, ListFilter, ListTree, LoaderCircle, Pencil, PieChart, Plus, Printer, Redo2, RefreshCw, RotateCcw, Send, Sparkles, Star, Table2, Trash2, TrendingUp, Trophy, Type, Undo2,
  UserRound, WandSparkles,
} from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Empty from '@/components/ui/Empty.vue'
import Popover from '@/components/ui/Popover.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import ReportWidget from '@/components/report/ReportWidget.vue'
import WidgetConfigPanel from '@/components/report/WidgetConfigPanel.vue'
import ReportSettingsPanel from '@/components/report/ReportSettingsPanel.vue'
import ReportTabs from '@/components/report/ReportTabs.vue'
import ReportToc, { type TocNode } from '@/components/report/ReportToc.vue'
import ReportFilterBar from '@/components/report/ReportFilterBar.vue'
import ReportFilterDialog, { type FilterWidget } from '@/components/report/ReportFilterDialog.vue'
import { candidateValues } from '@/components/report/filterValues'
import { confirm, toast } from '@/components/ui/toast'
import { useAuth } from '@/stores/auth'
import { FAVORITE_TYPES, canRefresh, favType, favoriteApi, normalizeFavorite, rangeText, type Favorite } from '@/api/favorite'
import {
  MAX_HEIGHT, MIN_HEIGHT, MIN_SPAN, REPORT_STATUS, RFILTER_MAX, activeFilters, chartWidget, cleanConfig, cleanFilters, cleanLayoutItem, condText, defaultLayoutItem,
  fieldsOf, filterEffect, filterable, fitsChartType, kpiWidget, metricRangeDates, metricTitle, metricTypeLabel, metricWidget, normReport, rangeParts, reportApi, sectionWidget,
  textWidget, uid,
  type DataField, type FilterCond, type FilterEffect, type LayoutItem, type MetricChartType, type Report, type ReportChartType, type ReportConfig, type ReportFilter,
  type ReportItem, type ReportStyle, type ReportTab, type RFilterValue, type StylePreset,
} from '@/api/report'
import { PRESETS, PRESET_META, beautifyLayout, nextStyle, restoreLayout } from '@/components/report/beautify'
import { reloadMetric } from '@/components/report/metricStore'
import '@/styles/report-styles.css'
import { ago, fmtTime } from '@/utils/format'

const route = useRoute()
const router = useRouter()
const auth = useAuth()

const id = computed(() => Number(route.params.id))
const loading = ref(true)
const failed = ref(false)
const report = ref<Report | null>(null)
const items = ref<ReportItem[]>([])
const editing = ref(false)
const saving = ref(false)
const summarizing = ref(false)
const pushing = ref(false)
const form = reactive({ title: '', description: '', status: 'draft', style: null as ReportStyle | null, config: null as ReportConfig | null })
const clone = <T,>(v: T): T => (v == null ? v : JSON.parse(JSON.stringify(v)))

const statusMeta = computed(() => REPORT_STATUS[report.value?.status || 'draft'] || REPORT_STATUS.draft)
const canEdit = computed(() => report.value?.mine !== false)
/** 从报表广场打开的（/report-plaza/:id）：返回到广场 */
const fromPlaza = computed(() => route.path.startsWith('/report-plaza'))
const backTo = computed(() => (fromPlaza.value ? '/report-plaza' : '/reports'))
/** 上一页就是列表 / 广场时直接后退：广场的搜索词和滚动位置都还在 */
function goBack() {
  const prev = (window.history.state as { back?: string } | null)?.back
  if (prev && prev.split('?')[0] === backTo.value) router.back()
  else router.push(backTo.value)
}
const ownerName = computed(() => report.value?.owner?.displayName || report.value?.owner?.username || '')

async function load(quiet = false) {
  if (!quiet) loading.value = true
  try {
    const d = await reportApi.get(id.value)
    if (!d.report || !d.report.id) throw new Error('not found')
    report.value = d.report
    // 组件 id 在一张报表里唯一；同一条收藏可以出现多次（例如既当图表又当指标卡）
    const seen = new Set<string>()
    items.value = d.items.map((it) => (seen.has(it.id) ? { ...it, id: uid() } : (seen.add(it.id), it)))
    items.value.forEach((it) => it.favorite && favCache.set(it.favorite.id, it.favorite))
    Object.assign(form, { title: d.report.title, description: d.report.description || '', status: d.report.status || 'draft', style: d.report.style || null, config: clone(d.report.config || null) })
    normalizeTabs()
    if (!quiet) {
      activeTab.value = typeof route.query.tab === 'string' ? route.query.tab : ''
      offConds.clear()
      resetRf()
    }
    failed.value = false
  } catch {
    failed.value = true
  } finally {
    loading.value = false
    measureSummary()
  }
}
/** 撤销把移除的组件加回来时，要找回它引用的收藏 */
const favCache = new Map<number, Favorite>()

function layoutOf(): LayoutItem[] {
  return items.value.map((it) => cleanLayoutItem(it))
}
function snapshot() {
  return JSON.stringify({ t: form.title, d: form.description, s: form.status, y: form.style, c: form.config, l: layoutOf() })
}
let savedSnapshot = ''
const dirty = () => editing.value && snapshot() !== savedSnapshot

async function save(silent = false): Promise<boolean> {
  if (!report.value) return false
  const title = form.title.trim()
  if (!title) {
    toast.warning('报表标题不能为空')
    return false
  }
  saving.value = true
  try {
    const layout = layoutOf()
    // 筛选器只保留指向现有、能筛选的组件（收藏的图表 / 表格、指标图表）的绑定
    const config = cleanConfig(form.config, new Set(layout.filter((l) => l.type === 'favorite' || l.type === 'metric').map((l) => l.id)))
    const r = await reportApi.update(report.value.id, { title, description: form.description, layout, status: form.status, style: form.style, config })
    const fresh = r && r.id ? normReport(r) : null
    report.value = {
      ...report.value,
      ...(fresh ? { updatedAt: fresh.updatedAt, summary: fresh.summary ?? report.value.summary } : {}),
      title, description: form.description, status: form.status, layout,
      style: fresh ? fresh.style : form.style,
      config,
    }
    if (fresh) form.style = fresh.style || null
    // 没填完的筛选条件不保存：工作副本和保存的保持一致
    form.config = clone(config)
    savedSnapshot = snapshot()
    if (!silent) toast.success('已保存')
    return true
  } catch {
    return false
  } finally {
    saving.value = false
  }
}

// ---------------- 搭建模式 ----------------
const selectedId = ref('')
const selected = computed(() => items.value.find((it) => it.id === selectedId.value) || null)

function startEdit() {
  if (!report.value) return
  Object.assign(form, { title: report.value.title, description: report.value.description || '', status: report.value.status || 'draft', style: report.value.style || null, config: clone(report.value.config || null) })
  normalizeTabs()
  editing.value = true
  // 先不选组件：右侧显示报表设置（Tab 页、层级目录）
  selectedId.value = ''
  savedSnapshot = snapshot()
  history.value = [savedSnapshot]
  cursor.value = 0
}
async function finishEdit() {
  if (await save()) {
    editing.value = false
    selectedId.value = ''
  }
}
async function cancelEdit() {
  if (dirty()) {
    const ok = await confirm({ title: '放弃修改', message: '这次搭建里还没保存的改动会丢失。', okText: '放弃', danger: true })
    if (!ok) return
  }
  editing.value = false
  selectedId.value = ''
  await load(true)
}
onBeforeRouteLeave(async () => {
  if (!dirty()) return true
  return await confirm({ title: '离开报表', message: '搭建里还有没保存的改动，离开后会丢失。', okText: '离开', danger: true })
})

function select(it: ReportItem) {
  if (editing.value) selectedId.value = it.id
}
function selectById(id: string) {
  selectedId.value = id
  nextTick(() => document.querySelector(`[data-widget="${id}"]`)?.scrollIntoView({ behavior: 'smooth', block: 'center' }))
}
function patch(it: ReportItem, p: Partial<ReportItem>) {
  Object.assign(it, p)
  // 换了所在的 Tab 页：跟过去，组件保持选中
  if (p.tab && tabs.value.length && p.tab !== curTabId.value) {
    setTab(p.tab)
    toast.success(`已移到「${tabs.value.find((t) => t.id === p.tab)?.title || '未命名'}」页`)
  }
}
/** 在当前页里和前 / 后一个组件换位置（分了 Tab 页时，数组里相邻的可能在别的页） */
function moveVisible(vi: number, d: number) {
  const a = visible.value[vi]
  const b = visible.value[vi + d]
  if (!a || !b) return
  const arr = [...items.value]
  arr[a.idx] = b.it
  arr[b.idx] = a.it
  items.value = arr
}
function removeItem(it: ReportItem) {
  const vis = visible.value.map((v) => v.it.id)
  const vi = vis.indexOf(it.id)
  items.value = items.value.filter((x) => x.id !== it.id)
  if (selectedId.value === it.id) {
    const rest = vis.filter((x) => x !== it.id)
    selectedId.value = rest[Math.min(Math.max(vi, 0), rest.length - 1)] || ''
  }
}
function duplicate(it: ReportItem) {
  const i = items.value.findIndex((x) => x.id === it.id)
  const copy: ReportItem = { ...JSON.parse(JSON.stringify(cleanLayoutItem(it))), id: uid(), favorite: it.favorite }
  const arr = [...items.value]
  arr.splice(i + 1, 0, copy)
  items.value = arr
  selectedId.value = copy.id
}
/** 引用的收藏已被删除：随时可以移除，查看模式下立即保存 */
async function removeMissing(it: ReportItem) {
  removeItem(it)
  if (!editing.value) await save(true)
}

// 撤销 / 重做：记录的是版式（标题、状态、各组件的设置），不含数据。连续输入、拖动调整会合并成一步。
const history = ref<string[]>([])
const cursor = ref(-1)
let histTimer = 0
let restoring = false
function pushHistory() {
  histTimer = 0
  const s = snapshot()
  if (history.value[cursor.value] === s) return
  history.value = [...history.value.slice(0, cursor.value + 1), s].slice(-80)
  cursor.value = history.value.length - 1
}
watch(() => (editing.value ? snapshot() : ''), () => {
  if (!editing.value || restoring) return
  clearTimeout(histTimer)
  histTimer = window.setTimeout(pushHistory, 350)
})
function restore(s: string) {
  const v = JSON.parse(s)
  restoring = true
  Object.assign(form, { title: v.t, description: v.d, status: v.s, style: v.y ?? null, config: v.c ?? null })
  items.value = (v.l as LayoutItem[]).map((l) => ({ ...l, favorite: l.favoriteId ? favCache.get(l.favoriteId) || null : null }))
  if (!items.value.some((it) => it.id === selectedId.value)) selectedId.value = ''
  nextTick(() => { restoring = false })
}
const canUndo = computed(() => editing.value && cursor.value > 0)
const canRedo = computed(() => editing.value && cursor.value < history.value.length - 1)
function undo() {
  if (histTimer) { clearTimeout(histTimer); pushHistory() }
  if (cursor.value <= 0) return
  cursor.value--
  restore(history.value[cursor.value])
}
function redo() {
  if (histTimer || cursor.value >= history.value.length - 1) return
  cursor.value++
  restore(history.value[cursor.value])
}
function onKeydown(e: KeyboardEvent) {
  if (!editing.value || !(e.metaKey || e.ctrlKey) || e.key.toLowerCase() !== 'z') return
  const t = e.target as HTMLElement | null
  // 输入框里的 ⌘Z 留给浏览器撤销文字
  if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)) return
  e.preventDefault()
  if (e.shiftKey) redo()
  else undo()
}
onMounted(() => window.addEventListener('keydown', onKeydown))
onBeforeUnmount(() => {
  window.removeEventListener('keydown', onKeydown)
  clearTimeout(histTimer)
})

// 拖动排序（HTML5 拖放：只有把手可拖，落点用一条指示线表示）
const gridEl = ref<HTMLElement | null>(null)
const drag = reactive<{ from: number; over: number; before: boolean }>({ from: -1, over: -1, before: true })
function onDragStart(e: DragEvent, i: number) {
  drag.from = i
  const card = (e.target as HTMLElement).closest('.rp-item') as HTMLElement | null
  if (e.dataTransfer) {
    e.dataTransfer.effectAllowed = 'move'
    e.dataTransfer.setData('text/plain', String(i))
    if (card) e.dataTransfer.setDragImage(card, 24, 18)
  }
}
function onDragOver(e: DragEvent, i: number) {
  if (drag.from < 0) return
  e.preventDefault()
  const rect = (e.currentTarget as HTMLElement).getBoundingClientRect()
  const gridW = gridEl.value?.getBoundingClientRect().width || rect.width
  // 整行的组件按上下半区判断，并排的组件按左右半区判断
  const fullRow = rect.width > gridW * 0.9
  drag.over = i
  drag.before = fullRow ? e.clientY < rect.top + rect.height / 2 : e.clientX < rect.left + rect.width / 2
}
function onDrop() {
  const { from, over, before } = drag
  drag.from = -1
  drag.over = -1
  if (from < 0 || over < 0 || from === over) return
  const arr = [...items.value]
  const [moved] = arr.splice(from, 1)
  let to = over > from ? over - 1 : over
  if (!before) to += 1
  arr.splice(Math.max(0, Math.min(arr.length, to)), 0, moved)
  items.value = arr
  selectedId.value = moved.id
}
function onDragEnd() {
  drag.from = -1
  drag.over = -1
}

// 拖动调整宽高：右边改列数，下边改高度，右下角两个一起改
const resizing = ref('')
function startResize(e: PointerEvent, it: ReportItem, mode: 'e' | 's' | 'se') {
  const grid = gridEl.value
  const card = (e.currentTarget as HTMLElement).closest('.rp-item') as HTMLElement | null
  if (!grid || !card) return
  e.preventDefault()
  e.stopPropagation()
  selectedId.value = it.id
  const gap = parseFloat(getComputedStyle(grid).columnGap || '14') || 14
  const col = (grid.getBoundingClientRect().width - gap * 11) / 12
  const left = card.getBoundingClientRect().left
  const startY = e.clientY
  const startH = it.height
  const clamp = (v: number, lo: number, hi: number) => Math.max(lo, Math.min(hi, v))
  const onMove = (ev: PointerEvent) => {
    if (mode !== 's') it.span = clamp(Math.round((ev.clientX - left + gap) / (col + gap)), MIN_SPAN, 12)
    if (mode !== 'e') it.height = clamp(Math.round((startH + ev.clientY - startY) / 10) * 10, MIN_HEIGHT, MAX_HEIGHT)
  }
  const onUp = () => {
    window.removeEventListener('pointermove', onMove)
    window.removeEventListener('pointerup', onUp)
    document.body.classList.remove('rp-resizing')
    resizing.value = ''
  }
  window.addEventListener('pointermove', onMove)
  window.addEventListener('pointerup', onUp)
  document.body.classList.add('rp-resizing')
  resizing.value = it.id
}
onBeforeUnmount(() => document.body.classList.remove('rp-resizing'))

// ---------------- 一键美化 ----------------
// 按规则重排宽高、对齐同一行的高度，再套一套样式方案（封面、卡片、小标题、指标卡、单系列图表的颜色）。
// 查看时点了立即保存；搭建时只改工作副本，可以撤销，点「完成」才保存。
const beautyOpen = ref(false)
const beautyBtn = ref<HTMLElement | null>(null)
const beautifying = ref(false)
const activePreset = computed<StylePreset | null>(() => form.style?.preset || null)
const canRestore = computed(() => !!form.style?.before)
/** 主题卡片、商务简报在查看时有封面；紧凑看板不加 */
const showCover = computed(() => !editing.value && (activePreset.value === 'card' || activePreset.value === 'business'))

async function beautify(preset?: StylePreset) {
  if (!report.value || !canEdit.value || beautifying.value) return
  beautyOpen.value = false
  if (!items.value.length) {
    toast.warning('报表里还没有组件，先添加内容再美化')
    return
  }
  const p: StylePreset = preset || activePreset.value || 'card'
  const prevItems = items.value
  const prevStyle = form.style
  const current = layoutOf()
  const r = beautifyLayout(items.value, p)
  items.value = r.items
  form.style = nextStyle(prevStyle, p, current, layoutOf())
  const msg = `已套用「${PRESET_META[p].label}」` + (r.changes.length ? '：' + r.changes.join('，') : '')
  if (editing.value) {
    toast.success(msg + '。点「完成」保存')
    return
  }
  beautifying.value = true
  const ok = await save(true)
  beautifying.value = false
  if (ok) {
    toast.success(msg + '。不满意可以在旁边的下拉里换方案，或恢复美化前')
  } else {
    items.value = prevItems
    form.style = prevStyle
  }
}

async function restoreBeauty() {
  beautyOpen.value = false
  const b = form.style?.before
  if (!b || !report.value) return
  const ok = await confirm({
    title: '恢复美化前',
    message: '把各组件的宽高、图表类型、排序和报表样式改回美化前的样子。标题、文字和数据不受影响；美化之后新加的组件保留。',
    okText: '恢复',
  })
  if (!ok) return
  const prevItems = items.value
  const prevStyle = form.style
  items.value = restoreLayout(items.value, b.layout)
  form.style = b.style ? { preset: b.style.preset } : null
  if (editing.value) {
    toast.success('已恢复美化前的样子。点「完成」保存')
    return
  }
  beautifying.value = true
  const saved = await save(true)
  beautifying.value = false
  if (saved) toast.success('已恢复美化前的样子')
  else {
    items.value = prevItems
    form.style = prevStyle
  }
}

// ---------------- 添加组件 ----------------
const addMenu = ref(false)
const addBtn = ref<HTMLElement | null>(null)
type AddMode = 'favorite' | 'kpi' | ReportChartType
const ADD_META: Record<AddMode, { title: string; sub: string; empty: string; emptyDesc: string }> = {
  favorite: { title: '添加收藏的内容', sub: '从我的收藏里挑选要放进报表的内容，可多选；同一条收藏可以放多次，各自设置不同的展示方式。', empty: '没有符合条件的收藏', emptyDesc: '' },
  kpi: { title: '添加指标卡', sub: '选一条带关键数字的收藏（指标类问题的图表收藏会带上合计、环比、峰值、谷值）。', empty: '没有带关键数字的收藏', emptyDesc: '问一个指标类问题（例如「最近7天的工单量」），收藏它的图表，就能在这里做成指标卡。' },
  trend: { title: '添加指标趋势卡', sub: '选一条按日期、周或月分组的图表收藏：每个指标一张卡，显示最近一期的值、环比 / 同比和迷你趋势线。', empty: '没有按时间分组的图表收藏', emptyDesc: '问一个趋势类问题（例如「最近30天每天的工单量」），收藏它的图表就能用。' },
  funnel: { title: '添加漏斗图', sub: '选一条按阶段分组的图表收藏（例如各环节的人数）：按顺序逐层画成漏斗，右边标出每一步的转化率。', empty: '没有适合画漏斗的图表收藏', emptyDesc: '需要至少两个阶段的数据，例如「本月各环节的人数」。' },
  rank: { title: '添加排行榜', sub: '选一条按类别分组的图表收藏（例如各渠道的工单量）：按数值从高到低排名，前三名带皇冠。', empty: '没有按类别分组的图表收藏', emptyDesc: '问一个分组对比的问题（例如「各渠道的工单量」），收藏它的图表就能用。' },
}
const add = reactive({ open: false, mode: 'favorite' as AddMode, loading: false, q: '', type: '', picked: [] as number[] })
const addMeta = computed(() => ADD_META[add.mode])
const myFavs = ref<Favorite[]>([])
const addShown = computed(() => {
  const k = add.q.trim().toLowerCase()
  const fits = (f: Favorite) => {
    if (add.mode === 'kpi') return (f.payload?.kpis || []).length > 0
    if (add.mode === 'favorite') return !add.type || f.itemType === add.type
    return f.itemType === 'chart' && fitsChartType(f.payload?.chart, add.mode)
  }
  return myFavs.value.filter((f) => fits(f) && (!k || (f.title + ' ' + (f.payload?.question || '')).toLowerCase().includes(k)))
})
function inReport(fid: number) {
  return items.value.some((it) => it.type === 'favorite' && it.favoriteId === fid)
}
async function openAdd(mode: AddMode) {
  addMenu.value = false
  Object.assign(add, { open: true, mode, loading: true, q: '', type: '', picked: [] })
  try {
    myFavs.value = await favoriteApi.list()
  } catch {
    myFavs.value = []
  } finally {
    add.loading = false
  }
}
async function append(list: ReportItem[]) {
  if (!list.length) return
  // 分了 Tab 页：加到当前页
  if (tabs.value.length) list.forEach((x) => { x.tab = curTabId.value })
  // 加在选中的组件后面；没有选中就加到当前页的最后
  const sel = selected.value && visible.value.find((v) => v.it.id === selected.value!.id)
  const lastVisible = visible.value[visible.value.length - 1]
  const at = sel ? sel.idx + 1 : tabs.value.length && lastVisible ? lastVisible.idx + 1 : items.value.length
  const arr = [...items.value]
  arr.splice(at, 0, ...list)
  items.value = arr
  if (editing.value) {
    selectedId.value = list[0].id
    await nextTick()
    document.querySelector(`[data-widget="${list[0].id}"]`)?.scrollIntoView({ behavior: 'smooth', block: 'center' })
  } else if (await save(true)) {
    toast.success(`已添加 ${list.length} 个组件`)
  }
}
async function confirmAdd() {
  const favs = myFavs.value.filter((f) => add.picked.includes(f.id))
  add.open = false
  const mode = add.mode
  await append(favs.map((f) => (mode === 'kpi'
    ? { ...kpiWidget(f), favorite: f }
    : mode === 'favorite' ? { ...defaultLayoutItem(f), favorite: f } : { ...chartWidget(f, mode), favorite: f })))
}
function addText() {
  addMenu.value = false
  append([{ ...textWidget(), favorite: null }])
}
/** 章节（报表层级目录的节点）：查看模式下加了就保存，搭建模式下选中它好填标题 */
function addSection(level: 1 | 2 = 1) {
  addMenu.value = false
  append([{ ...sectionWidget(level), favorite: null }])
}
/** 指标图表：先放一个空组件并选中它，在右侧面板里拖指标和维度进来 */
function addMetric(ct: MetricChartType) {
  addMenu.value = false
  append([{ ...metricWidget(ct), favorite: null }])
}

// ---------------- 重新取数 / 数据时间 ----------------
const refreshing = reactive<Record<number, boolean>>({})
const refreshAllBusy = ref(false)
/** 数据在总结生成之后又刷新过：提示总结可能过期 */
const summaryStale = ref(false)
type Shift = { shiftDays?: number; endDate?: string }
function refreshable(it: ReportItem) {
  return it.type !== 'text' && it.type !== 'section' && canRefresh(it.favorite)
}
async function refreshFavorite(fid: number, silent = false, opts?: Shift): Promise<Favorite | null> {
  if (refreshing[fid]) return null
  refreshing[fid] = true
  try {
    const r = await favoriteApi.refresh(fid, opts)
    const fresh = normalizeFavorite(r?.favorite ?? r)
    if (!fresh || !fresh.id) return null
    favCache.set(fid, fresh)
    items.value.forEach((it) => { if (it.favoriteId === fid) it.favorite = fresh })
    if (report.value?.summary) summaryStale.value = true
    if (!silent) {
      const notes = fresh.payload?.refresh_notes || []
      if (notes.length) toast.warning(notes.join('；'))
      else toast.success('已用保存的 SQL 重新取数')
    }
    return fresh
  } catch {
    return null
  } finally {
    delete refreshing[fid]
  }
}

/** 报表里能重新取数的收藏（同一条收藏被多个组件引用时只算一次） */
const dataFavs = computed<Favorite[]>(() => {
  const seen = new Map<number, Favorite>()
  items.value.filter(refreshable).forEach((it) => { if (it.favorite && !seen.has(it.favorite.id)) seen.set(it.favorite.id, it.favorite) })
  return [...seen.values()]
})
function spanDays(tr: any): number {
  const n = Number(tr?.days)
  if (n > 0) return n
  const d = (Date.parse(tr?.end) - Date.parse(tr?.start)) / 86400000
  return isFinite(d) ? Math.round(d) + 1 : 1
}
/** 报表里出现的时间范围（去重）：通常只有一个，例如都是「最近 7 天」 */
const rangeGroups = computed(() => {
  const m = new Map<string, { text: string; days: number; n: number }>()
  dataFavs.value.forEach((f) => {
    const tr = f.payload?.time_range
    if (!tr?.start || !tr?.end) return
    const k = tr.start + '~' + tr.end
    const g = m.get(k) || { text: rangeText(tr), days: spanDays(tr), n: 0 }
    g.n++
    m.set(k, g)
  })
  return [...m.values()]
})
/** 收藏来的分析建议 / 总结：是文字快照，重新取数不会改它 */
const staticTexts = computed(() => items.value.filter((it) => it.type === 'favorite' && (it.favorite?.itemType === 'insight' || it.favorite?.itemType === 'summary')).length)
const rangeLabel = computed(() => (rangeGroups.value.length === 1 ? rangeGroups.value[0].text : rangeGroups.value.length > 1 ? '多个时间范围' : ''))

/**
 * 全部重新取数。shift 给了就同时调整时间范围：
 *   endDate —— 把每个组件的结束日期对齐到这一天；periods —— 每个组件按自己的天数往前（-1）/ 往后（+1）挪一个周期。
 * 没有时间范围的组件（例如只查维表的）照常刷新。
 */
async function refreshAll(shift?: { endDate?: string; periods?: number }) {
  const favs = dataFavs.value
  // 指标图表按自己的时间范围现取数：「刷新数据」时一起重查，平移时间范围不影响它们
  const metrics = items.value.filter((it) => it.type === 'metric').length
  if (metrics && !shift) reloadMetric()
  if (!favs.length) {
    if (metrics && !shift) toast.success(`已重新查询 ${metrics} 个指标图表`)
    else toast.warning('这张报表里没有可以重新取数的组件')
    return
  }
  refreshAllBusy.value = true
  let ok = 0
  const notes = new Set<string>()
  for (const f of favs) {
    const tr = f.payload?.time_range
    let opts: Shift | undefined
    if (shift && tr?.start && tr?.end) {
      if (shift.endDate) opts = { endDate: shift.endDate }
      else if (shift.periods) opts = { shiftDays: shift.periods * spanDays(tr) }
    }
    const fresh = await refreshFavorite(f.id, true, opts)
    if (fresh) {
      ok++
      ;(fresh.payload?.refresh_notes || []).forEach((n: string) => notes.add(n))
    }
  }
  refreshAllBusy.value = false
  if (ok === favs.length) toast.success(shift ? `已把 ${ok} 个数据组件调整到新的时间范围` : `已刷新 ${ok} 个数据组件`)
  else toast.warning(`刷新了 ${ok} / ${favs.length} 个数据组件，其余失败（原因见上方提示）`)
  if (notes.size) toast.warning([...notes].join('；'))
}

const timeBtn = ref<HTMLElement | null>(null)
const timeOpen = ref(false)
const time = reactive({ mode: 'yesterday' as 'yesterday' | 'today' | 'date', date: '' })
function isoDay(offset = 0) {
  const d = new Date()
  d.setDate(d.getDate() + offset)
  const p2 = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p2(d.getMonth() + 1)}-${p2(d.getDate())}`
}
const targetEnd = computed(() => (time.mode === 'today' ? isoDay(0) : time.mode === 'yesterday' ? isoDay(-1) : time.date))
function applyTime(shift?: { endDate?: string; periods?: number }) {
  if (shift?.endDate !== undefined && !/^\d{4}-\d{2}-\d{2}$/.test(shift.endDate)) {
    toast.warning('请选择结束日期')
    return
  }
  timeOpen.value = false
  refreshAll(shift)
}

// ---------------- AI 总结 / 推送 / 打印 ----------------
async function summarize() {
  if (!report.value || summarizing.value) return
  if (!items.value.some((it) => it.favorite || (it.options?.text || '').trim() || (it.type === 'metric' && (it.options?.query?.metrics || []).length))) {
    toast.warning('报表里还没有内容，先添加组件')
    return
  }
  summarizing.value = true
  try {
    const r = await reportApi.summary(report.value.id)
    const text = typeof r === 'string' ? r : r?.summary ?? r?.report?.summary ?? ''
    if (text) {
      report.value = { ...report.value, summary: text }
      toast.success('已生成总结')
    } else {
      await load(true)
    }
    summaryStale.value = false
    sumOpen.value = true
  } catch {
    /* 错误已提示 */
  } finally {
    summarizing.value = false
    measureSummary()
  }
}
// 总结默认折叠成几行，报表本身才是主角
const sumOpen = ref(false)
const sumTall = ref(false)
const sumEl = ref<HTMLElement | null>(null)
function measureSummary() {
  nextTick(() => { sumTall.value = (sumEl.value?.scrollHeight || 0) > 236 })
}

// 搭建时工具栏吸顶：右侧面板要让出它的高度
const headEl = ref<HTMLElement | null>(null)
const headH = ref(0)
let headObs: ResizeObserver | null = null
watch(headEl, (el) => {
  headObs?.disconnect()
  if (!el || typeof ResizeObserver === 'undefined') return
  headObs = new ResizeObserver(() => { headH.value = el.offsetHeight })
  headObs.observe(el)
})
onBeforeUnmount(() => headObs?.disconnect())

async function push() {
  if (!report.value || pushing.value) return
  const ok = await confirm({
    title: '推送报表',
    message: `将把「${report.value.title}」的总结（没有总结时为各组件标题）和报表链接发送到默认消息通道，通道里的成员都会看到。确定发送吗？`,
    okText: '发送',
  })
  if (!ok) return
  pushing.value = true
  try {
    await reportApi.push(report.value.id)
    toast.success('已推送到消息通道')
  } catch {
    /* 错误已提示 */
  } finally {
    pushing.value = false
  }
}

function printReport() {
  window.print()
}

// ---------------- 删除报表（作者或空间管理员；比如已经没人用了） ----------------
const deleting = ref(false)
async function removeReport() {
  const r = report.value
  if (!r || deleting.value) return
  const who = r.mine === false ? `这是 ${ownerName.value || '已删除的用户'} 的报表，你是空间管理员，可以删除。\n` : ''
  const ok = await confirm({
    title: `删除报表「${r.title}」？`,
    message: who + '删除后不能恢复，' + (r.status === 'published' ? '报表广场里也不再有它；' : '') + '报表里引用的收藏不会被删除。',
    danger: true,
    okText: '删除报表',
  })
  if (!ok) return
  deleting.value = true
  try {
    await reportApi.remove(r.id)
    toast.success(`已删除报表「${r.title}」`)
    router.replace(backTo.value)
  } catch {
    /* 错误已提示 */
  } finally {
    deleting.value = false
  }
}

function titleOf(it: ReportItem) {
  if (it.type === 'metric') return it.title || metricTitle(it.options?.query)
  return it.title || it.favorite?.title || ''
}
const SPECIAL_LABEL: Record<string, string> = { trend: '趋势卡', funnel: '漏斗图', rank: '排行榜' }
function kindOf(it: ReportItem) {
  if (it.type === 'text') return { label: '文本', tag: 'tag-purple' }
  if (it.type === 'kpi') return { label: '指标卡', tag: 'tag-purple' }
  if (it.type === 'section') return { label: it.options?.level === 2 ? '小节' : '章节', tag: 'tag-purple' }
  if (it.type === 'metric') return { label: metricTypeLabel(it.chartType), tag: 'tag-blue' }
  const t = favType(it.favorite?.itemType)
  return it.favorite?.itemType === 'chart' && it.chartType && SPECIAL_LABEL[it.chartType] ? { ...t, label: SPECIAL_LABEL[it.chartType] } : t
}

function rangeOf(it: ReportItem) {
  // 指标图表绑定了日期筛选器的「数据时间」：显示筛选的时间范围
  if (it.type === 'metric') return rangeText(metricRangeDates(effects.value.get(it.id)?.range || it.options?.query?.range))
  if (it.type === 'text' || it.type === 'section') return ''
  const tr = it.favorite?.payload?.time_range
  // 收藏的数据被日期筛选器缩小了：显示快照时间范围和筛选范围重叠的部分
  let s = tr?.start ? String(tr.start).slice(0, 10) : ''
  let e = tr?.end ? String(tr.end).slice(0, 10) : s
  if (!s) return ''
  for (const c of effects.value.get(it.id)?.conds || []) {
    if (c.op !== 'daterange' || !c.value) continue
    const [a, b] = rangeParts(c.value)
    if (a && a > s) s = a
    if (b && b < e) e = b
  }
  return s <= e ? rangeText({ start: s, end: e }) : rangeText(tr)
}
/** 标题下的组件数：章节不算 */
const widgetCount = computed(() => items.value.filter((it) => it.type !== 'section').length)

// ---------------- Tab 页 ----------------
// 组件用 tab 字段指向所在的页；至少两个页才分页。当前页记在地址的 ?tab= 上，刷新、分享链接都还在这一页。
const activeTab = ref('')
const tabs = computed<ReportTab[]>(() => (form.config?.tabs && form.config.tabs.length >= 2 ? form.config.tabs : []))
const curTabId = computed(() => (tabs.value.some((t) => t.id === activeTab.value) ? activeTab.value : tabs.value[0]?.id || ''))
const curTab = computed(() => tabs.value.find((t) => t.id === curTabId.value) || null)
function tabOf(it: LayoutItem): string {
  if (!tabs.value.length) return ''
  return it.tab && tabs.value.some((t) => t.id === it.tab) ? it.tab : tabs.value[0].id
}
/** 当前页的组件；idx 是在整张报表里的位置（拖动排序用） */
const visible = computed(() => items.value.map((it, idx) => ({ it, idx })).filter((x) => !tabs.value.length || tabOf(x.it) === curTabId.value))
const tabCounts = computed(() => {
  const m: Record<string, number> = {}
  items.value.forEach((it) => {
    const t = tabOf(it)
    if (t && it.type !== 'section') m[t] = (m[t] || 0) + 1
  })
  return m
})
/** 没分页时去掉组件上残留的 tab；分了页时找不到页的组件归到第一页 */
function normalizeTabs() {
  if (!tabs.value.length) {
    items.value.forEach((it) => { if (it.tab) delete it.tab })
    return
  }
  items.value.forEach((it) => { it.tab = tabOf(it) })
}
function setTab(id: string) {
  if (!id || id === curTabId.value) return
  activeTab.value = id
  if (selected.value && tabOf(selected.value) !== id) selectedId.value = ''
  router.replace({ query: { ...route.query, tab: id } }).catch(() => {})
}
const newTabId = () => 't' + uid().slice(1)
function enableTabs() {
  const a = newTabId()
  const b = newTabId()
  form.config = { ...(form.config || {}), tabs: [{ id: a, title: '默认' }, { id: b, title: 'Tab 2' }], tabStyle: form.config?.tabStyle || 'underline' }
  items.value.forEach((it) => { it.tab = a })
  activeTab.value = a
  toast.success('已启用 Tab 页：现有组件都在「默认」页，可以在组件设置里换到别的页')
}
function addTab() {
  const id = newTabId()
  form.config = { ...(form.config || {}), tabs: [...tabs.value, { id, title: `Tab ${tabs.value.length + 1}` }] }
  selectedId.value = ''
  setTab(id)
}
/** 合并成一页：按 Tab 页的顺序排，去掉各页的筛选 */
function mergeTabs() {
  const order = new Map(tabs.value.map((t, k) => [t.id, k] as [string, number]))
  const arr = items.value
    .map((it, k) => ({ it, k, t: order.get(tabOf(it)) ?? 0 }))
    .sort((a, b) => a.t - b.t || a.k - b.k)
    .map((x) => x.it)
  arr.forEach((it) => { delete it.tab })
  items.value = arr
  const c: ReportConfig = { ...(form.config || {}) }
  delete c.tabs
  form.config = Object.keys(c).length ? c : null
  activeTab.value = ''
  if (route.query.tab) router.replace({ query: { ...route.query, tab: undefined } }).catch(() => {})
}
async function removeTab(id: string) {
  const list = tabs.value
  const i = list.findIndex((t) => t.id === id)
  if (i < 0) return
  const target = list[i === 0 ? 1 : i - 1]
  const n = items.value.filter((it) => tabOf(it) === id).length
  const name = (t: ReportTab) => t.title || '未命名'
  const ok = await confirm({
    title: '删除 Tab 页',
    message: n ? `「${name(list[i])}」里的 ${n} 个组件会移到「${name(target)}」，这一页的筛选会去掉。` : `删除「${name(list[i])}」这一页。`,
    okText: '删除',
    danger: true,
  })
  if (!ok) return
  items.value.forEach((it) => { if (tabOf(it) === id) it.tab = target.id })
  const rest = list.filter((t) => t.id !== id)
  if (rest.length < 2) {
    mergeTabs()
    return
  }
  form.config = { ...(form.config || {}), tabs: rest }
  selectedId.value = ''
  setTab(target.id)
}
async function disableTabs() {
  const ok = await confirm({ title: '关闭 Tab 页', message: '所有组件合并到一页，按 Tab 页的顺序排列；各页的筛选会去掉。', okText: '合并成一页' })
  if (ok) mergeTabs()
}

// ---------------- 筛选 ----------------
// 当前页的筛选：对页里含有该字段的组件生效。查看的人可以临时关掉某个条件（只影响自己，不保存）
const offConds = reactive(new Set<string>())
const tabFilterList = computed<FilterCond[]>(() => cleanFilters(curTab.value?.filters))
const condKey = (k: number) => curTabId.value + ':' + k
const tabFilters = computed(() => tabFilterList.value.filter((_, k) => !offConds.has(condKey(k))))
function toggleCond(k: number) {
  const key = condKey(k)
  if (offConds.has(key)) offConds.delete(key)
  else offConds.add(key)
}
/** 每个组件实际生效的过滤条件（自己的 + 当前页里对得上字段的 + 绑定了它的报表筛选器） */
const condMap = computed(() => new Map(visible.value.map(({ it }) => [it.id, [...activeFilters(it, tabFilters.value), ...(effects.value.get(it.id)?.conds || [])]] as [string, FilterCond[]])))
/** 组件标题栏「已过滤」的说明：过滤条件 + 筛选器定的数据时间 */
function filterTips(it: ReportItem): string[] {
  return [...(condMap.value.get(it.id) || []).map(condText), ...(effects.value.get(it.id)?.notes || [])]
}

// ---------------- 报表筛选器（查询控件） ----------------
// 报表顶部的筛选栏：每个筛选器绑定一部分组件，值变了这些组件一起按新值筛。
// 默认值随报表保存；查看的人改的值只影响自己（不保存），「恢复默认」回到默认值。
const rfilters = computed<ReportFilter[]>(() => form.config?.filters || [])
const fvals = reactive<Record<string, RFilterValue | null>>({})
const rfValue = (f: ReportFilter): RFilterValue | null => (f.id in fvals ? fvals[f.id] : f.def ?? null)
const rfChanged = computed(() => rfilters.value.some((f) => f.id in fvals && JSON.stringify(fvals[f.id]) !== JSON.stringify(f.def ?? null)))
function applyRf(id: string, v: RFilterValue | null) {
  fvals[id] = v
}
function resetRf() {
  Object.keys(fvals).forEach((k) => delete fvals[k])
}
/** 每个组件上筛选器的效果：过滤条件、指标图表的时间范围 */
const effects = computed(() => new Map(items.value.map((it) => [it.id, filterEffect(rfilters.value, rfValue, it)] as [string, FilterEffect])))
const itemById = computed(() => new Map(items.value.map((it) => [it.id, it] as [string, ReportItem])))
/** 筛选器真正起作用的绑定：组件还在，而且是能筛选的组件（搭建时移除了的、文本之类的不算） */
const liveBinds = (f: ReportFilter) => f.bind.filter((b) => {
  const it = itemById.value.get(b.w)
  return !!it && filterable(it)
})
/** 每个筛选器实际绑定的组件数 */
const rfCounts = computed(() => Object.fromEntries(rfilters.value.map((f) => [f.id, liveBinds(f).length])) as Record<string, number>)
/** 筛选栏里显示哪些：搭建时全部；查看时只显示绑定了当前页组件的 */
const barFilters = computed(() => {
  if (editing.value) return rfilters.value
  const ids = new Set(visible.value.map((v) => v.it.id))
  return rfilters.value.filter((f) => liveBinds(f).some((b) => ids.has(b.w)))
})
const rfCandidates = (f: ReportFilter) => candidateValues(items.value, f.bind)

const fd = reactive({ open: false, id: '' })
const fdFilter = computed(() => rfilters.value.find((f) => f.id === fd.id) || null)
/** 能绑定筛选器的组件（按报表里的顺序；分了 Tab 页时带上页名） */
const fdWidgets = computed<FilterWidget[]>(() => items.value.filter(filterable).map((it) => ({
  item: it,
  title: titleOf(it) || kindOf(it).label,
  kind: kindOf(it).label,
  tab: tabs.value.length ? tabs.value.find((t) => t.id === tabOf(it))?.title || '' : undefined,
})))
function openFilterDialog(id = '') {
  if (!id && rfilters.value.length >= RFILTER_MAX) {
    toast.warning(`一张报表最多 ${RFILTER_MAX} 个筛选器`)
    return
  }
  if (!id && !fdWidgets.value.length) {
    toast.warning('报表里还没有能筛选的组件：先添加收藏的图表 / 表格，或者指标图表')
    return
  }
  fd.id = id
  fd.open = true
}
function saveFilter(f: ReportFilter) {
  const list = rfilters.value
  const exists = list.some((x) => x.id === f.id)
  form.config = { ...(form.config || {}), filters: exists ? list.map((x) => (x.id === f.id ? f : x)) : [...list, f] }
  // 改了设置：回到（新的）默认值
  delete fvals[f.id]
  fd.open = false
  toast.success(`${exists ? '已更新' : '已创建'}筛选器「${f.title}」，绑定了 ${f.bind.length} 个组件。点「完成」保存`)
}
async function removeFilter(id: string) {
  const f = rfilters.value.find((x) => x.id === id)
  if (!f) return
  const ok = await confirm({ title: '删除筛选器', message: `删除「${f.title}」后，绑定的组件不再跟着它筛选。点「完成」才会保存，之前可以撤销。`, okText: '删除', danger: true })
  if (!ok) return
  const rest = rfilters.value.filter((x) => x.id !== id)
  const c: ReportConfig = { ...(form.config || {}) }
  if (rest.length) c.filters = rest
  else delete c.filters
  form.config = Object.keys(c).length ? c : null
  delete fvals[id]
  fd.open = false
}
/** 搭建时在筛选栏里「设为默认值」 */
function setRfDefault(id: string, v: RFilterValue | null) {
  form.config = {
    ...(form.config || {}),
    filters: rfilters.value.map((f) => {
      if (f.id !== id) return f
      const { def: _old, ...rest } = f
      return v ? { ...rest, def: v } : rest
    }),
  }
  delete fvals[id]
  toast.success(v ? '已设为默认值，点「完成」保存' : '已去掉默认值（打开报表时看全部），点「完成」保存')
}
/** 当前页各组件数据字段的并集：给这一页的筛选挑字段 */
const tabFields = computed<DataField[]>(() => {
  const out: DataField[] = []
  visible.value.forEach(({ it }) => fieldsOf(it).forEach((f) => { if (!out.some((x) => x.name === f.name)) out.push(f) }))
  return out
})

// ---------------- 报表层级目录 ----------------
// 章节按出现顺序编号：一级 01、02…，二级 1.1、1.2…；分了 Tab 页时每页各自编号
const sections = computed(() => {
  let a = 0
  let b = 0
  const out: { id: string; no: string; title: string; desc: string; level: 1 | 2 }[] = []
  for (const { it } of visible.value) {
    if (it.type !== 'section') continue
    if (it.options?.level === 2) {
      b++
      out.push({ id: it.id, no: `${a || 1}.${b}`, title: it.title || '', desc: it.desc || '', level: 2 })
    } else {
      a++
      b = 0
      out.push({ id: it.id, no: String(a).padStart(2, '0'), title: it.title || '', desc: it.desc || '', level: 1 })
    }
  }
  return out
})
const secNo = computed(() => new Map(sections.value.map((x) => [x.id, x.no] as [string, string])))
const tocNodes = computed<TocNode[]>(() => {
  const nodes: TocNode[] = []
  for (const x of sections.value) {
    if (x.level === 1 || !nodes.length) nodes.push({ id: x.id, no: x.no, title: x.title, desc: x.desc, children: [] })
    else nodes[nodes.length - 1].children.push({ id: x.id, no: x.no, title: x.title })
  }
  return nodes
})
const showToc = computed(() => tocNodes.value.length > 0 && form.config?.toc?.show !== false)

// 读到哪一章：看哪个章节的顶端已经滚到目录条下面
const pageEl = ref<HTMLElement | null>(null)
const tocEl = ref<HTMLElement | null>(null)
const tocH = ref(0)
const activeSec = ref('')
let scroller: HTMLElement | Window | null = null
let spyRaf = 0
function findScroller(el: HTMLElement | null): HTMLElement | Window {
  const content = el?.closest('.content') as HTMLElement | null
  if (content) return content
  let p = el?.parentElement || null
  while (p) {
    const oy = getComputedStyle(p).overflowY
    if (oy === 'auto' || oy === 'scroll') return p
    p = p.parentElement
  }
  return window
}
function spy() {
  spyRaf = 0
  const list = sections.value
  if (!list.length) {
    activeSec.value = ''
    return
  }
  const line = Math.max(tocEl.value?.getBoundingClientRect().bottom ?? 0, headEl.value && editing.value ? headEl.value.getBoundingClientRect().bottom : 0) + 24
  let cur = list[0].id
  for (const x of list) {
    const el = document.querySelector(`[data-widget="${x.id}"]`)
    if (!el) continue
    if (el.getBoundingClientRect().top <= line) cur = x.id
    else break
  }
  // 已经滚到底：最后几个章节的顶端到不了基准线，把视口里看得到的最后一个章节算作读到的
  const sc = scroller
  const atBottom = !sc ? false : sc instanceof Window
    ? sc.scrollY > 0 && sc.scrollY + sc.innerHeight >= document.documentElement.scrollHeight - 4
    : sc.scrollTop > 0 && sc.scrollTop + sc.clientHeight >= sc.scrollHeight - 4
  if (atBottom) {
    const bottom = sc instanceof Window ? sc.innerHeight : (sc as HTMLElement).getBoundingClientRect().bottom
    for (const x of list) {
      const el = document.querySelector(`[data-widget="${x.id}"]`)
      if (el && el.getBoundingClientRect().top < bottom - 24) cur = x.id
    }
  }
  activeSec.value = cur
}
function onScroll() {
  if (!spyRaf) spyRaf = requestAnimationFrame(spy)
}
function bindScroll() {
  scroller?.removeEventListener('scroll', onScroll)
  scroller = findScroller(pageEl.value)
  scroller.addEventListener('scroll', onScroll, { passive: true })
  spy()
}
watch(() => [loading.value, sections.value.map((x) => x.id).join(','), curTabId.value], () => nextTick(bindScroll))
let tocObs: ResizeObserver | null = null
watch(tocEl, (el) => {
  tocObs?.disconnect()
  tocH.value = el ? el.offsetHeight : 0
  if (!el || typeof ResizeObserver === 'undefined') return
  tocObs = new ResizeObserver(() => { tocH.value = el.offsetHeight })
  tocObs.observe(el)
})
onBeforeUnmount(() => {
  scroller?.removeEventListener('scroll', onScroll)
  cancelAnimationFrame(spyRaf)
  tocObs?.disconnect()
})
function jumpTo(id: string) {
  const el = document.querySelector<HTMLElement>(`[data-widget="${id}"]`)
  if (!el) return
  el.scrollIntoView({ behavior: 'smooth', block: 'start' })
  activeSec.value = id
  if (editing.value) selectedId.value = id
}

onMounted(() => load())
watch(id, (v, old) => {
  if (v && v !== old) {
    editing.value = false
    selectedId.value = ''
    activeTab.value = ''
    summaryStale.value = false
    sumOpen.value = false
    load()
  }
})
</script>

<template>
  <div
    ref="pageEl" class="page report-page" :class="[{ building: editing, 'rs-pretty': !!activePreset }, activePreset ? 'rs-' + activePreset : '']"
    :style="{ '--rp-head-h': headH + 'px', '--rp-stick': (editing ? headH : showToc ? tocH : 0) + 'px' }"
  >
    <div v-if="loading">
      <div class="skeleton" style="height: 26px; width: 320px" />
      <div class="skeleton" style="height: 320px; margin-top: 18px" />
    </div>
    <div v-else-if="failed || !report" class="card">
      <Empty title="报表不存在或加载失败" description="它可能已被删除、改回了草稿，或者你没有访问权限。">
        <button class="btn" @click="goBack"><ArrowLeft /> {{ fromPlaza ? '返回报表广场' : '返回报表列表' }}</button>
      </Empty>
    </div>

    <template v-else>
      <div ref="headEl" class="page-head rp-head">
        <div class="rp-heading">
          <button class="icon-btn bordered no-print" :title="fromPlaza ? '返回报表广场' : '返回报表列表'" @click="goBack"><ArrowLeft /></button>
          <div style="min-width: 0; flex: 1">
            <template v-if="editing">
              <input v-model="form.title" class="input rp-title-input" maxlength="200" placeholder="报表标题" aria-label="报表标题" />
              <input v-model="form.description" class="input input-sm" maxlength="1000" placeholder="一句话说明这张报表给谁看、看什么（可选）" aria-label="报表描述" style="margin-top: 6px" />
            </template>
            <!-- 有封面时标题和说明放在封面上 -->
            <template v-else-if="!showCover">
              <h1 class="page-title">
                <span class="ellipsis">{{ report.title }}</span>
                <span class="tag" :class="statusMeta.tag">{{ statusMeta.label }}</span>
              </h1>
              <p class="page-sub">
                <template v-if="report.description">{{ report.description }} · </template>{{ widgetCount }} 个组件<template v-if="tabs.length"> · {{ tabs.length }} 个 Tab 页</template>
                <template v-if="!report.mine && ownerName"> · 作者 {{ ownerName }}</template>
                <template v-if="report.updatedAt"> · <span :title="fmtTime(report.updatedAt)">{{ ago(report.updatedAt) }}更新</span></template>
              </p>
            </template>
          </div>
        </div>
        <div class="page-actions no-print">
          <span v-if="canEdit" class="split-btn">
            <button class="btn" :disabled="beautifying || !items.length" title="按规则重排宽高、对齐同一行的高度，再套一套报表样式；可以恢复" @click="beautify()">
              <LoaderCircle v-if="beautifying" class="spin" /><WandSparkles v-else /> 一键美化
            </button>
            <button ref="beautyBtn" class="btn split-caret" :disabled="beautifying" :aria-expanded="beautyOpen" aria-haspopup="menu" aria-label="选择美化方案" title="选择美化方案" @click="beautyOpen = !beautyOpen">
              <ChevronDown />
            </button>
          </span>
          <template v-if="editing">
            <div class="segmented" role="radiogroup" aria-label="报表状态" title="已发布的报表，空间里的其他成员可以只读查看">
              <button type="button" :class="{ active: form.status === 'draft' }" role="radio" :aria-checked="form.status === 'draft'" @click="form.status = 'draft'">草稿</button>
              <button type="button" :class="{ active: form.status === 'published' }" role="radio" :aria-checked="form.status === 'published'" @click="form.status = 'published'">已发布</button>
            </div>
            <span class="row" style="gap: 2px">
              <button class="icon-btn bordered" title="撤销（⌘Z）" aria-label="撤销" :disabled="!canUndo" @click="undo"><Undo2 /></button>
              <button class="icon-btn bordered" title="重做（⇧⌘Z）" aria-label="重做" :disabled="!canRedo" @click="redo"><Redo2 /></button>
            </span>
            <button ref="addBtn" class="btn" :aria-expanded="addMenu" @click="addMenu = !addMenu"><Plus /> 添加组件</button>
            <button class="btn" title="在报表顶部加一个日期 / 数值 / 文本筛选器，绑定要跟着筛的图表" @click="openFilterDialog()"><ListFilter /> 创建筛选器</button>
            <button v-if="dataFavs.length" ref="timeBtn" class="btn" :disabled="refreshAllBusy" :aria-expanded="timeOpen" title="调整时间范围并重新取数" @click="timeOpen = !timeOpen">
              <LoaderCircle v-if="refreshAllBusy" class="spin" /><CalendarDays v-else /> {{ rangeLabel || '数据时间' }} <ChevronDown class="caret" />
            </button>
            <button class="btn" :disabled="saving" @click="cancelEdit">取消</button>
            <button class="btn btn-primary" :disabled="saving" @click="finishEdit">
              <LoaderCircle v-if="saving" class="spin" /><Check v-else /> 完成
            </button>
          </template>
          <template v-else>
            <button v-if="canEdit" class="btn btn-primary" @click="startEdit"><Pencil /> 搭建报表</button>
            <button v-if="canEdit && dataFavs.length" ref="timeBtn" class="btn" :disabled="refreshAllBusy" :aria-expanded="timeOpen" title="调整时间范围并重新取数" @click="timeOpen = !timeOpen">
              <CalendarDays /> {{ rangeLabel || '数据时间' }} <ChevronDown class="caret" />
            </button>
            <button v-if="canEdit" class="btn" :disabled="refreshAllBusy" title="用各组件保存的 SQL 重新查询，时间范围不变" @click="refreshAll()">
              <LoaderCircle v-if="refreshAllBusy" class="spin" /><RefreshCw v-else /> 刷新数据
            </button>
            <button v-if="canEdit" class="btn" :disabled="summarizing" @click="summarize">
              <LoaderCircle v-if="summarizing" class="spin" /><Sparkles v-else /> {{ summarizing ? '生成中…' : 'AI 总结' }}
            </button>
            <button v-if="auth.can('channel:edit')" class="btn" :disabled="pushing" @click="push">
              <LoaderCircle v-if="pushing" class="spin" /><Send v-else /> 推送
            </button>
            <button class="btn" @click="printReport"><Printer /> 打印</button>
            <button
              v-if="report.canDelete" class="icon-btn bordered danger no-print" title="删除报表" aria-label="删除报表" :disabled="deleting"
              @click="removeReport"
            ><LoaderCircle v-if="deleting" class="spin" /><Trash2 v-else /></button>
          </template>
        </div>
      </div>

      <Popover :open="addMenu" :anchor="addBtn" :min-width="260" :max-height="600" align="end" @close="addMenu = false">
        <div class="add-menu">
          <button @click="openAdd('favorite')"><Star /><span><b>收藏的内容</b><i>图表、明细表、SQL、分析建议</i></span></button>
          <button @click="openAdd('kpi')"><Gauge /><span><b>指标卡</b><i>把某条收藏里的关键数字做成卡片</i></span></button>
          <button @click="openAdd('trend')"><TrendingUp /><span><b>指标趋势卡</b><i>最近一期的值、日环比 / 周同比和迷你趋势线</i></span></button>
          <button @click="openAdd('funnel')"><Filter /><span><b>漏斗图</b><i>按阶段逐层看转化率</i></span></button>
          <button @click="openAdd('rank')"><Trophy /><span><b>排行榜</b><i>按数值排名，前三名带皇冠</i></span></button>
          <div class="add-sep" />
          <div class="add-group">指标图表<span>拖指标管理里的派生 / 复合指标和维度，打开时现取数</span></div>
          <button @click="addMetric('bar')"><BarChart3 /><span><b>柱状图</b><i>比较各类别的大小，或看每天的变化</i></span></button>
          <button @click="addMetric('line')"><LineChart /><span><b>折线图</b><i>类别轴放「日期」看走势</i></span></button>
          <button @click="addMetric('pie')"><PieChart /><span><b>饼图</b><i>1 个维度、1 个指标，看构成</i></span></button>
          <button @click="addMetric('detail')"><Table2 /><span><b>明细表</b><i>按维度汇总后原样列出每一行</i></span></button>
          <button @click="addMetric('pivot')"><Grid3x3 /><span><b>交叉表</b><i>行 × 列交叉汇总，带小计和总计</i></span></button>
          <div class="add-sep" />
          <button @click="addText"><Type /><span><b>文本</b><i>小标题、结论、口径备注（Markdown）</i></span></button>
          <button @click="addSection(1)"><ListTree /><span><b>章节</b><i>报表层级目录的节点，查看时点目录跳到这里</i></span></button>
        </div>
      </Popover>

      <Popover :open="timeOpen" :anchor="timeBtn" :min-width="340" :max-height="520" align="end" @close="timeOpen = false">
        <div class="time-pop">
          <div class="bold">数据时间</div>
          <p class="small muted">各组件用保存的 SQL 取数。把时间范围整体平移，报表就能滚动到新的周期；每个组件保持自己的天数。</p>
          <div v-if="rangeGroups.length" class="time-now">
            <div v-for="g in rangeGroups" :key="g.text" class="row">
              <span class="tnum">{{ g.text }}</span><span class="tiny muted">{{ g.days }} 天 · {{ g.n }} 个数据组件</span>
            </div>
          </div>
          <p v-else class="small muted">这张报表里的数据组件没有记录时间范围，只能原样重新取数。</p>
          <template v-if="rangeGroups.length">
            <div class="row">
              <button class="btn btn-sm" style="flex: 1" @click="applyTime({ periods: -1 })"><ChevronLeft /> 上一周期</button>
              <button class="btn btn-sm" style="flex: 1" @click="applyTime({ periods: 1 })">下一周期 <ChevronRight /></button>
            </div>
            <div class="time-sep"><span>或者把结束日期对齐到</span></div>
            <div class="time-opts" role="radiogroup" aria-label="结束日期">
              <label class="check"><input v-model="time.mode" type="radio" value="yesterday" /> 昨天 <span class="tiny muted tnum">{{ isoDay(-1) }}</span></label>
              <label class="check"><input v-model="time.mode" type="radio" value="today" /> 今天 <span class="tiny muted tnum">{{ isoDay(0) }}</span></label>
              <label class="check">
                <input v-model="time.mode" type="radio" value="date" /> 指定日期
                <input v-model="time.date" class="input input-sm" type="date" aria-label="指定结束日期" style="width: 150px" @focus="time.mode = 'date'" />
              </label>
            </div>
            <button class="btn btn-primary btn-sm" style="width: 100%" @click="applyTime({ endDate: targetEnd })">应用并重新取数</button>
          </template>
          <button v-else class="btn btn-primary btn-sm" style="width: 100%" @click="applyTime()">重新取数</button>
          <p class="tiny muted">会更新这些收藏的数据快照；引用同一条收藏的其他报表也会跟着变。SQL 里的日期按天整体平移，天数不变。</p>
          <p v-if="staticTexts" class="tiny muted">报表里有 {{ staticTexts }} 个「分析建议 / 总结」组件：它们是当时写下的文字，不会随时间范围变化。</p>
        </div>
      </Popover>

      <Popover :open="beautyOpen" :anchor="beautyBtn" :min-width="340" :max-height="560" align="end" @close="beautyOpen = false">
        <div class="beauty-pop" role="menu" aria-label="美化方案">
          <div class="bold">美化方案</div>
          <p class="tiny muted">重排宽高、对齐同一行的高度，再套一套样式。只改这张报表的展示，不改收藏和数据；发布后别人看到的也是美化后的样子。</p>
          <button
            v-for="p in PRESETS" :key="p.key" type="button" class="beauty-opt" :class="{ active: activePreset === p.key }"
            role="menuitemradio" :aria-checked="activePreset === p.key" @click="beautify(p.key)"
          >
            <span class="beauty-swatch" aria-hidden="true"><i :style="{ background: p.swatch[0] }" /><i :style="{ background: p.swatch[1] }" /><i :style="{ background: p.swatch[2] }" /></span>
            <span class="beauty-text"><b>{{ p.label }}</b><i>{{ p.desc }}</i></span>
            <Check v-if="activePreset === p.key" class="beauty-check" />
          </button>
          <template v-if="canRestore">
            <div class="beauty-sep" />
            <button type="button" class="beauty-opt" role="menuitem" @click="restoreBeauty">
              <span class="beauty-swatch plain" aria-hidden="true"><RotateCcw /></span>
              <span class="beauty-text"><b>恢复美化前</b><i>宽高、图表类型、排序和样式改回美化前的样子</i></span>
            </button>
          </template>
        </div>
      </Popover>

      <!-- 美化后的封面：标题放在主色色块上（大字），说明和信息放在下面的浅色条上，保证文字对比度 -->
      <section v-if="showCover" class="rs-cover" aria-label="报表封面">
        <div class="rs-cover-band">
          <h1 class="rs-cover-title">{{ report.title }}</h1>
        </div>
        <div class="rs-cover-foot">
          <p v-if="report.description" class="rs-cover-desc">{{ report.description }}</p>
          <div class="rs-cover-meta">
            <span class="tag" :class="statusMeta.tag">{{ statusMeta.label }}</span>
            <span v-if="rangeLabel" class="rs-chip"><CalendarDays /> {{ rangeLabel }}</span>
            <span class="rs-chip"><LayoutDashboard /> {{ widgetCount }} 个组件</span>
            <span v-if="ownerName" class="rs-chip"><UserRound /> {{ ownerName }}</span>
            <span v-if="report.updatedAt" class="rs-chip" :title="fmtTime(report.updatedAt)"><Clock /> {{ ago(report.updatedAt) }}更新</span>
          </div>
        </div>
      </section>

      <div v-if="editing" class="tip no-print">
        <LayoutDashboard /> 拖动组件左上角的 <GripVertical class="inline" /> 调整顺序，拖组件的右边、下边调整宽高；点选一个组件，在右侧修改它的展示方式。设置只影响这张报表，点「完成」保存。
      </div>

      <section v-if="!editing && (report.summary || summarizing)" class="card rp-summary" aria-label="AI 总结">
        <div class="card-head">
          <span class="row"><Sparkles class="sum-ico" /> AI 总结<span v-if="summaryStale && !summarizing" class="tag tag-orange no-print">数据已更新，总结可能过期</span></span>
          <button v-if="canEdit && report.summary && !summarizing" class="link-btn small no-print" @click="summarize"><RefreshCw /> 重新生成</button>
        </div>
        <div class="card-body">
          <div v-if="summarizing && !report.summary">
            <div class="skeleton" style="height: 14px; width: 82%" />
            <div class="skeleton" style="height: 14px; width: 64%; margin-top: 10px" />
            <div class="skeleton" style="height: 14px; width: 73%; margin-top: 10px" />
          </div>
          <template v-else>
            <div ref="sumEl" class="sum-wrap" :class="{ folded: sumTall && !sumOpen, dim: summarizing }">
              <MarkdownView :source="report.summary" />
            </div>
            <button v-if="sumTall" class="link-btn small no-print" style="margin-top: 8px" :aria-expanded="sumOpen" @click="sumOpen = !sumOpen">
              <ChevronUp v-if="sumOpen" /><ChevronDown v-else /> {{ sumOpen ? '收起' : '展开全文' }}
            </button>
          </template>
        </div>
      </section>

      <!-- Tab 页 + 这一页的筛选 -->
      <div v-if="tabs.length || tabFilterList.length" class="rp-tabbar">
        <ReportTabs v-if="tabs.length" :tabs="tabs" :active="curTabId" :variant="form.config?.tabStyle" :editing="editing" @update:active="setTab" @add="addTab" />
        <div v-if="tabFilterList.length" class="rp-tabfilters" role="group" aria-label="这一页的筛选">
          <span class="rp-tf-label"><Filter /> 这一页的筛选</span>
          <button
            v-for="(c, k) in tabFilterList" :key="curTabId + k" type="button" class="rp-fchip" :class="{ off: offConds.has(condKey(k)) }"
            :aria-pressed="!offConds.has(condKey(k))" :title="offConds.has(condKey(k)) ? '点一下重新启用这个条件' : '点一下临时关掉这个条件（只影响你自己看到的，不保存）'"
            @click="toggleCond(k)"
          ><Check v-if="!offConds.has(condKey(k))" />{{ condText(c) }}</button>
        </div>
      </div>

      <!-- 报表筛选器：查看的人改值只影响自己；搭建时可以设置、设默认值、新建 -->
      <ReportFilterBar
        v-if="barFilters.length" class="rp-fbar" :filters="barFilters" :value-of="rfValue" :candidates="rfCandidates" :counts="rfCounts" :editing="editing"
        :changed="rfChanged" @apply="applyRf" @reset="resetRf" @edit="openFilterDialog" @create="openFilterDialog()" @set-default="setRfDefault"
      />

      <!-- 报表层级目录：查看时吸顶 -->
      <div v-if="showToc" ref="tocEl" class="rp-toc no-print" :class="{ sticky: !editing }">
        <ReportToc :nodes="tocNodes" :active="activeSec" @jump="jumpTo" />
      </div>

      <div class="builder">
        <div class="canvas" @click.self="editing && (selectedId = '')">
          <div v-if="!items.length" class="card no-print">
            <Empty title="报表还是空的" description="从收藏夹里挑选图表、明细表、SQL 或分析建议放进来，也可以加文本和指标卡，再调整顺序与宽高。">
              <div v-if="canEdit" class="row">
                <button class="btn btn-primary" @click="openAdd('favorite')"><Plus /> 添加收藏的内容</button>
                <button class="btn" @click="addText"><Type /> 加一段文本</button>
              </div>
            </Empty>
          </div>

          <div v-else-if="!visible.length" class="card">
            <Empty
              title="这一页还没有内容"
              :description="editing ? '用上面的「添加组件」往这一页里加内容，或者选中别的页里的组件，在右侧把它换到这一页。' : '作者还没有往这一页里放内容。'"
            />
          </div>

          <!-- 换样式方案时整体重建一次：图表要重新读报表容器上的颜色变量 -->
          <div v-else ref="gridEl" :key="'grid-' + (activePreset || 'none')" class="rp-grid" @dragover.prevent @drop.prevent="onDrop" @click.self="editing && (selectedId = '')">
            <article
              v-for="({ it, idx }, i) in visible" :key="it.id" class="card rp-item" :data-widget="it.id"
              :class="{
                editing, selected: editing && selectedId === it.id, section: it.type === 'section',
                plain: !editing && (it.type === 'section' || (it.hideHeader && it.type !== 'favorite')),
                dragging: drag.from === idx, 'drop-before': drag.over === idx && drag.before && drag.from !== idx, 'drop-after': drag.over === idx && !drag.before && drag.from !== idx,
              }"
              :style="{ gridColumn: 'span ' + it.span }"
              @click="select(it)" @dragover="onDragOver($event, idx)"
            >
              <header v-if="editing || (!it.hideHeader && it.type !== 'section')" class="rp-item-head">
                <span
                  v-if="editing" class="grip no-print" draggable="true" title="拖动调整顺序" role="button" :aria-label="'拖动调整「' + (titleOf(it) || kindOf(it).label) + '」的顺序'"
                  @dragstart="onDragStart($event, idx)" @dragend="onDragEnd"
                ><GripVertical /></span>
                <div style="min-width: 0; flex: 1">
                  <div class="rp-item-title ellipsis" :class="{ ghost: editing && it.hideHeader }">
                    {{ titleOf(it) || (editing ? kindOf(it).label : '') }}<span v-if="editing && it.hideHeader" class="tiny faint">　标题栏已隐藏</span>
                  </div>
                  <div v-if="it.desc && !(editing && it.hideHeader)" class="rp-item-desc ellipsis" :title="it.desc">{{ it.desc }}</div>
                </div>
                <span v-if="filterTips(it).length" class="rp-filtered" :title="'只看满足这些条件的数据：' + filterTips(it).join('；')"><Filter /> 已过滤</span>
                <span v-if="!editing && rangeOf(it)" class="rp-item-range tnum" title="这份数据的时间范围">{{ rangeOf(it) }}</span>
                <span v-if="editing || it.type === 'favorite' || it.type === 'metric'" class="tag no-print" :class="kindOf(it).tag">{{ kindOf(it).label }}</span>
                <template v-if="editing">
                  <button class="icon-btn sm no-print" title="前移" :disabled="i === 0" @click.stop="moveVisible(i, -1)"><ArrowLeft /></button>
                  <button class="icon-btn sm no-print" title="后移" :disabled="i === visible.length - 1" @click.stop="moveVisible(i, 1)"><ArrowRight /></button>
                  <button class="icon-btn sm danger no-print" title="从报表移除" @click.stop="removeItem(it)"><Trash2 /></button>
                </template>
              </header>

              <div class="rp-item-body">
                <ReportWidget
                  :item="it" :editing="editing" :tab-filters="tabFilters" :report-conds="effects.get(it.id)?.conds" :range-override="effects.get(it.id)?.range"
                  :section-no="secNo.get(it.id)" @update:chartType="(t: string) => (it.chartType = t)" @remove="removeMissing(it)"
                />
              </div>

              <template v-if="editing && it.type !== 'section'">
                <span class="rs rs-e no-print" title="拖动调整宽度" @pointerdown="startResize($event, it, 'e')" />
                <span class="rs rs-s no-print" title="拖动调整高度" @pointerdown="startResize($event, it, 's')" />
                <span class="rs rs-se no-print" title="拖动调整宽高" @pointerdown="startResize($event, it, 'se')" />
                <span v-if="resizing === it.id" class="size-tip">{{ it.span }} / 12 列 · {{ it.height }} px</span>
              </template>
            </article>
          </div>
        </div>

        <WidgetConfigPanel
          v-if="editing && selected" class="no-print panel" :item="selected" :tabs="tabs" :refreshing="!!(selected.favoriteId && refreshing[selected.favoriteId])"
          :range-note="effects.get(selected.id)?.notes?.[0]"
          @change="(p) => patch(selected!, p)" @refresh="selected!.favoriteId && refreshFavorite(selected!.favoriteId)"
          @duplicate="duplicate(selected!)" @remove="removeItem(selected!)" @close="selectedId = ''"
        />
        <ReportSettingsPanel
          v-else-if="editing" class="no-print panel" :config="form.config" :active-tab="curTabId" :counts="tabCounts" :fields="tabFields" :sections="sections"
          :filter-counts="rfCounts"
          @update:config="(c: ReportConfig) => (form.config = c)" @update:activeTab="setTab" @enable-tabs="enableTabs" @disable-tabs="disableTabs"
          @add-tab="addTab" @remove-tab="removeTab" @select="selectById" @add-section="addSection"
          @create-filter="openFilterDialog()" @edit-filter="openFilterDialog" @remove-filter="removeFilter"
        />
      </div>
    </template>

    <!-- 创建 / 编辑筛选器 -->
    <ReportFilterDialog
      :open="fd.open" :filter="fdFilter" :widgets="fdWidgets" :items="items" :count="rfilters.length"
      @close="fd.open = false" @save="saveFilter" @remove="removeFilter"
    />

    <!-- 添加收藏的内容 / 指标卡 -->
    <Modal :open="add.open" :title="addMeta.title" :subtitle="addMeta.sub" width="660px" @close="add.open = false">
      <div class="toolbar">
        <div v-if="add.mode === 'favorite'" class="segmented" role="tablist" aria-label="收藏类型">
          <button :class="{ active: add.type === '' }" role="tab" :aria-selected="add.type === ''" @click="add.type = ''">全部</button>
          <button
            v-for="t in FAVORITE_TYPES" :key="t.value" :class="{ active: add.type === t.value }"
            role="tab" :aria-selected="add.type === t.value" @click="add.type = t.value"
          >{{ t.label }}</button>
        </div>
        <SearchInput v-model="add.q" placeholder="搜索标题或问题" width="200px" />
      </div>
      <div v-if="add.loading" class="skeleton" style="height: 140px" />
      <Empty v-else-if="!myFavs.length" title="还没有收藏" description="先在「智能问数」的结果里收藏图表、表格、SQL 或分析建议。">
        <RouterLink class="btn" to="/chat" style="text-decoration: none">去问数</RouterLink>
      </Empty>
      <Empty v-else-if="!addShown.length" :title="addMeta.empty" :description="addMeta.emptyDesc" />
      <div v-else class="pick-list">
        <label v-for="f in addShown" :key="f.id" class="pick-row">
          <input v-model="add.picked" type="checkbox" :value="f.id" />
          <span class="tag" :class="favType(f.itemType).tag">{{ favType(f.itemType).label }}</span>
          <span class="pick-main">
            <span class="ellipsis bold">{{ f.title }}</span>
            <span v-if="add.mode === 'kpi'" class="tiny muted ellipsis">{{ (f.payload?.kpis || []).map((k: any) => k.label + ' ' + k.value + (k.unit || '')).join(' · ') }}</span>
            <span v-else-if="f.payload?.question" class="tiny muted ellipsis">来自：{{ f.payload.question }}</span>
          </span>
          <span v-if="add.mode === 'favorite' && inReport(f.id)" class="tag">已在报表中</span>
          <span v-else class="tiny faint nowrap">{{ ago(f.createdAt) }}</span>
        </label>
      </div>
      <template #footer>
        <span class="small muted" style="margin-right: auto">已选 {{ add.picked.length }} 项</span>
        <button class="btn" @click="add.open = false">取消</button>
        <button class="btn btn-primary" :disabled="!add.picked.length" @click="confirmAdd">添加</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
/* 标题区至少留 300px：按钮多、页面窄时让按钮换到下一行，而不是把标题挤成一列 */
.rp-heading { display: flex; align-items: flex-start; gap: 12px; flex: 1 1 300px; min-width: min(300px, 100%); }
.rp-title-input { font-size: calc(var(--fs) + 4px); font-weight: 650; height: calc(38px * var(--scale)); }
.rp-summary { margin-bottom: 14px; }
.sum-wrap.folded { max-height: 210px; overflow: hidden; position: relative; }
.sum-wrap.folded::after { content: ""; position: absolute; left: 0; right: 0; bottom: 0; height: 56px; pointer-events: none; background: linear-gradient(to bottom, transparent, var(--bg-elev)); }
.rp-head { flex-wrap: wrap; }
.rp-head .page-actions { flex-wrap: wrap; justify-content: flex-end; margin-left: auto; }
.caret { width: 13px; height: 13px; opacity: .6; margin-left: -2px; }
.tnum { font-variant-numeric: tabular-nums; }
/* 搭建时工具栏吸顶：往下滚也能随时添加组件、撤销、完成 */
.building .rp-head { position: sticky; top: 0; z-index: 20; margin-top: -10px; padding: 10px 0; margin-bottom: 8px; background: var(--bg); box-shadow: 0 0 0 100vmax var(--bg); clip-path: inset(0 -100vmax -1px -100vmax); border-bottom: 1px solid var(--border); }
.time-pop { display: flex; flex-direction: column; gap: 10px; padding: 12px 14px; width: 340px; max-width: 86vw; }
.time-pop p { line-height: 1.6; }
.time-now { display: flex; flex-direction: column; gap: 4px; padding: 8px 10px; border-radius: var(--radius); background: var(--bg-muted); }
.time-now .row { justify-content: space-between; }
.time-sep { display: flex; align-items: center; gap: 8px; color: var(--text-4); font-size: calc(var(--fs) - 1.5px); }
.time-sep::before, .time-sep::after { content: ""; flex: 1; height: 1px; background: var(--divider); }
.time-opts { display: flex; flex-direction: column; gap: 8px; font-size: calc(var(--fs) - 0.5px); }
.time-opts input[type="radio"] { accent-color: var(--primary); }
.rp-item-range { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); white-space: nowrap; flex-shrink: 0; }
.sum-ico { width: 15px; height: 15px; color: var(--primary-text); }
.dim { opacity: .5; }
.tip { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; padding: 8px 12px; margin-bottom: 12px; border-radius: var(--radius-md); background: var(--primary-soft); color: var(--primary-text); font-size: calc(var(--fs) - 1px); }
.tip > svg { width: 15px; height: 15px; flex-shrink: 0; }
.tip .inline { width: 13px; height: 13px; vertical-align: -2px; }

.builder { display: flex; gap: 14px; align-items: flex-start; }
.canvas { flex: 1; min-width: 0; }
.panel { position: sticky; top: calc(var(--rp-head-h, 0px) + 4px); max-height: calc(100vh - var(--topbar-h) - var(--rp-head-h, 0px) - 28px); }
.hint-panel { width: 316px; flex-shrink: 0; border: 1px dashed var(--border-strong); border-radius: var(--radius-lg); padding: 28px 18px; text-align: center; color: var(--text-3); display: flex; flex-direction: column; align-items: center; gap: 6px; }
.hint-panel > svg { width: 22px; height: 22px; }

.rp-grid { display: grid; grid-template-columns: repeat(12, minmax(0, 1fr)); gap: 14px; align-items: start; }
.rp-item { position: relative; min-width: 0; padding: 12px 14px 14px; }
.rp-item.plain { border-color: transparent; background: transparent; box-shadow: none; padding: 2px 0; }
.rp-item.editing { cursor: pointer; border-style: dashed; border-color: var(--border-strong); transition: border-color .12s, box-shadow .12s; }
.rp-item.editing:hover { border-color: var(--primary); }
.rp-item.selected { border-style: solid; border-color: var(--primary); box-shadow: var(--ring); }
.rp-item.dragging { opacity: .45; }
/* 落点指示线：并排的组件画在左右，整行的组件画在上下 */
.rp-item.drop-before::before, .rp-item.drop-after::after { content: ""; position: absolute; background: var(--primary); border-radius: 3px; z-index: 3; }
.rp-item.drop-before::before { left: -9px; top: 0; bottom: 0; width: 4px; }
.rp-item.drop-after::after { right: -9px; top: 0; bottom: 0; width: 4px; }
.rp-item[style*="span 12"].drop-before::before { left: 0; right: 0; top: -9px; bottom: auto; width: auto; height: 4px; }
.rp-item[style*="span 12"].drop-after::after { left: 0; right: 0; bottom: -9px; top: auto; width: auto; height: 4px; }

.rp-item-head { display: flex; align-items: center; gap: 6px; margin-bottom: 8px; min-height: 26px; }
.rp-item-title { font-weight: 600; font-size: calc(var(--fs) + 0.5px); }
.rp-item-title.ghost { color: var(--text-4); font-weight: 500; }
.rp-item-desc { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); margin-top: 1px; }
.rp-item-body { min-width: 0; }
.grip { display: inline-flex; align-items: center; justify-content: center; width: 22px; height: 22px; margin-left: -6px; border-radius: var(--radius-sm); color: var(--text-4); cursor: grab; flex-shrink: 0; }
.grip:hover { background: var(--bg-hover); color: var(--text); }
.grip:active { cursor: grabbing; }
.grip svg { width: 14px; height: 14px; }

.rs { position: absolute; z-index: 2; }
.rs-e { top: 12px; bottom: 12px; right: -5px; width: 10px; cursor: ew-resize; }
.rs-s { left: 12px; right: 12px; bottom: -5px; height: 10px; cursor: ns-resize; }
.rs-se { right: -4px; bottom: -4px; width: 14px; height: 14px; cursor: nwse-resize; }
.rs-e::after, .rs-s::after { content: ""; position: absolute; background: var(--primary); border-radius: 3px; opacity: 0; transition: opacity .12s; }
.rs-e::after { top: 30%; bottom: 30%; left: 3px; width: 4px; }
.rs-s::after { left: 40%; right: 40%; top: 3px; height: 4px; }
.rp-item.editing:hover .rs::after, .rp-item.selected .rs::after { opacity: .55; }
.rs:hover::after { opacity: 1 !important; }
.size-tip { position: absolute; right: 8px; bottom: 8px; z-index: 4; padding: 2px 8px; border-radius: var(--radius-sm); background: var(--text); color: var(--bg-elev); font-size: 11px; font-variant-numeric: tabular-nums; pointer-events: none; }

/* 一键美化：主按钮 + 下拉选方案 */
.split-btn { display: inline-flex; }
.split-btn > .btn:first-child { border-top-right-radius: 0; border-bottom-right-radius: 0; }
.split-caret { border-top-left-radius: 0; border-bottom-left-radius: 0; margin-left: -1px; padding-left: 7px; padding-right: 7px; }
.split-caret svg { width: 14px; height: 14px; }
.beauty-pop { display: flex; flex-direction: column; gap: 4px; padding: 12px; width: 360px; max-width: 88vw; }
.beauty-pop > p { margin: 0 2px 6px; line-height: 1.6; }
.beauty-pop > .bold { margin: 0 2px; }
.beauty-opt { display: flex; align-items: center; gap: 12px; padding: 9px 10px; border: 1px solid transparent; border-radius: var(--radius-md); background: transparent; cursor: pointer; text-align: left; color: var(--text); }
.beauty-opt:hover { background: var(--bg-hover); }
.beauty-opt:focus-visible { outline: none; box-shadow: var(--ring); }
.beauty-opt.active { border-color: var(--primary); background: var(--primary-soft); }
.beauty-swatch { display: inline-flex; flex-shrink: 0; width: 44px; height: 30px; border-radius: 7px; overflow: hidden; border: 1px solid var(--border); }
.beauty-swatch i { flex: 1; }
.beauty-swatch i:nth-child(2) { flex: 1.4; }
.beauty-swatch.plain { align-items: center; justify-content: center; background: var(--bg-muted); color: var(--text-2); }
.beauty-swatch.plain svg { width: 15px; height: 15px; }
.beauty-text { display: flex; flex-direction: column; min-width: 0; flex: 1; line-height: 1.45; }
.beauty-text b { font-weight: 600; }
.beauty-text i { font-style: normal; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.beauty-check { width: 16px; height: 16px; color: var(--primary-text); flex-shrink: 0; }
.beauty-sep { height: 1px; background: var(--divider); margin: 4px 2px; }

.add-menu { display: flex; flex-direction: column; padding: 4px; }
.add-menu button { display: flex; align-items: center; gap: 10px; padding: 8px 10px; border: none; background: transparent; border-radius: var(--radius-sm); cursor: pointer; text-align: left; }
.add-menu button:hover { background: var(--bg-hover); }
.add-menu button:focus-visible { outline: none; box-shadow: var(--ring); }
.add-menu svg { width: 16px; height: 16px; color: var(--primary-text); flex-shrink: 0; }
.add-menu span { display: flex; flex-direction: column; line-height: 1.4; }
.add-menu b { font-weight: 600; }
.add-menu i { font-style: normal; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.add-sep { height: 1px; background: var(--divider); margin: 4px 6px; }
.add-group { padding: 6px 10px 2px; font-size: calc(var(--fs) - 1px); font-weight: 600; color: var(--text-2); }
.add-menu .add-group span { font-weight: 400; font-size: calc(var(--fs) - 2px); color: var(--text-4); }

/* Tab 页和这一页的筛选 */
.rp-tabbar { display: flex; flex-direction: column; gap: 10px; margin-bottom: 14px; }
.rp-tabfilters { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; }
.rp-tf-label { display: inline-flex; align-items: center; gap: 4px; margin-right: 2px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.rp-tf-label svg { width: 13px; height: 13px; }
.rp-fchip { display: inline-flex; align-items: center; gap: 4px; height: 26px; padding: 0 10px; border: 1px solid transparent; border-radius: 999px; background: var(--primary-soft); color: var(--primary-text); font-size: calc(var(--fs) - 1.5px); cursor: pointer; }
.rp-fchip svg { width: 12px; height: 12px; }
.rp-fchip:hover { border-color: var(--primary); }
.rp-fchip:focus-visible { outline: none; box-shadow: var(--ring); }
.rp-fchip.off { background: transparent; border-color: var(--border); color: var(--text-4); text-decoration: line-through; }
/* 报表筛选器 */
.rp-fbar { margin-bottom: 14px; }
/* 报表层级目录：查看时吸顶，背景铺满整行 */
.rp-toc { margin-bottom: 14px; }
.rp-toc.sticky { position: sticky; top: 0; z-index: 12; padding: 8px 0; margin-top: -8px; background: var(--bg); box-shadow: 0 0 0 100vmax var(--bg); clip-path: inset(0 -100vmax -1px -100vmax); border-bottom: 1px solid var(--border); }
.rp-item { scroll-margin-top: calc(var(--rp-stick, 0px) + 14px); }
.rp-item.section.plain { padding: 6px 0 0; }
.rp-filtered { display: inline-flex; align-items: center; gap: 3px; height: 20px; padding: 0 7px; border-radius: 999px; background: var(--primary-soft); color: var(--primary-text); font-size: calc(var(--fs) - 2px); white-space: nowrap; flex-shrink: 0; }
.rp-filtered svg { width: 11px; height: 11px; }

.pick-list { max-height: 420px; overflow: auto; border: 1px solid var(--border); border-radius: var(--radius-md); }
.pick-row { display: flex; align-items: center; gap: 10px; padding: 9px 12px; border-bottom: 1px solid var(--divider); cursor: pointer; }
.pick-row:last-child { border-bottom: none; }
.pick-row:hover { background: var(--bg-hover); }
.pick-row input { accent-color: var(--primary); width: 14px; height: 14px; flex-shrink: 0; }
.pick-main { display: flex; flex-direction: column; min-width: 0; flex: 1; line-height: 1.4; }
@media (max-width: 1100px) {
  .builder { flex-direction: column; }
  .panel, .hint-panel { position: static; width: 100%; max-height: none; }
}
@media (max-width: 900px) {
  .rp-item { grid-column: span 12 !important; }
}
</style>

<!-- 拖动调整宽高时：全局光标与禁止选中文字 -->
<style>
body.rp-resizing { user-select: none; cursor: nwse-resize; }
body.rp-resizing .chart-host { pointer-events: none; }
</style>

<!-- 打印：只留报表本身（侧栏、顶栏、操作按钮、图表类型切换都隐藏） -->
<style>
@media print {
  .no-print { display: none !important; }
  .shell { display: block !important; height: auto !important; overflow: visible !important; }
  .shell > .sidebar, .shell .topbar, .shell .topnav { display: none !important; }
  .shell .main, .shell .content { display: block !important; height: auto !important; overflow: visible !important; }
  .report-page { padding: 0 !important; }
  .report-page .rp-item, .report-page .rp-summary { break-inside: avoid; box-shadow: none !important; }
  .report-page .sum-wrap.folded { max-height: none !important; }
  .report-page .sum-wrap.folded::after { display: none; }
  .report-page .chart-head .segmented, .report-page .icon-btn { display: none !important; }
}
</style>
