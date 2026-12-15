<script setup lang="ts">
/**
 * 报表广场：空间里所有人已发布的报表。
 * 搜索框按空格拆词，每个词都要在标题、描述、作者、组件标题 / 文本、AI 总结里出现（后端检索，按匹配程度排序）；
 * 关键词留在地址栏（?q=），从报表返回时搜索结果还在。草稿只在作者自己的「我的报表」里。
 * 文件夹：空间内共享，只有一层（?folder=）。广场首页列文件夹和没放进文件夹的报表；搜索或按作者筛选时连文件夹里的一起找。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  BarChart3, ChevronRight, Code2, Compass, FileText, Folder, FolderInput, FolderOpen, FolderOutput, FolderPlus, Gauge,
  LayoutDashboard, Lightbulb, MoreHorizontal, Pencil, RefreshCw, Search, Sigma, Sparkles, Table2, Trash2, Type, X,
} from 'lucide-vue-next'
import Empty from '@/components/ui/Empty.vue'
import Popover from '@/components/ui/Popover.vue'
import UserAvatar from '@/components/ui/UserAvatar.vue'
import FolderNameModal from '@/components/report/FolderNameModal.vue'
import MoveToFolderModal from '@/components/report/MoveToFolderModal.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ApiError } from '@/api/http'
import { reportApi, type PlazaReport, type PlazaResult, type ReportFolder } from '@/api/report'
import { PRESET_META } from '@/components/report/beautify'
import { ago, fmtTime } from '@/utils/format'

const PATH = '/report-plaza'
const route = useRoute()
const router = useRouter()

function parseFolder(v: unknown): number | null {
  const n = Number(typeof v === 'string' ? v : '')
  return Number.isInteger(n) && n > 0 ? n : null
}
const parseWho = (v: unknown): '' | 'mine' | 'others' => (v === 'mine' || v === 'others' ? v : '')

const q = ref(typeof route.query.q === 'string' ? route.query.q : '')
const who = ref<'' | 'mine' | 'others'>(parseWho(route.query.who))
const folderId = ref<number | null>(parseFolder(route.query.folder))
const loading = ref(true)
const loaded = ref(false)
const failed = ref(false)
const result = ref<PlazaResult>({
  items: [], total: 0, authors: [], scope: { total: 0, mine: 0 }, rootCount: 0, canManage: false, folders: [], folder: null,
})
const inputEl = ref<HTMLInputElement | null>(null)

let seq = 0
async function load() {
  const my = ++seq
  loading.value = true
  try {
    const r = await reportApi.plaza(q.value, who.value || undefined, folderId.value)
    if (my !== seq) return
    result.value = r
    failed.value = false
    loaded.value = true
  } catch (e) {
    if (my !== seq) return
    // 文件夹已经被删掉了（比如别人删的）：回到广场首页
    if (folderId.value && e instanceof ApiError && e.code === 404) {
      goRoot(true)
      return
    }
    failed.value = true
  } finally {
    if (my === seq) loading.value = false
  }
}

function buildQuery(): Record<string, string> {
  const query: Record<string, string> = {}
  if (folderId.value) query.folder = String(folderId.value)
  if (q.value.trim()) query.q = q.value.trim()
  if (who.value) query.who = who.value
  return query
}

// 输入框、筛选按钮 → 地址栏（防抖）；地址栏变了再加载，前进后退和从报表返回都走同一条路
let timer = 0
watch([q, who], () => {
  clearTimeout(timer)
  timer = window.setTimeout(() => router.replace({ query: buildQuery() }), 250)
})
watch(() => route.fullPath, () => {
  if (route.path !== PATH) return
  const uq = typeof route.query.q === 'string' ? route.query.q : ''
  // 只在关键词真的不同时才改输入框，免得吃掉用户刚敲的空格
  if (q.value.trim() !== uq.trim()) q.value = uq
  who.value = parseWho(route.query.who)
  folderId.value = parseFolder(route.query.folder)
  load()
})

/** 进文件夹用 push：浏览器后退能回到广场首页 */
function enterFolder(id: number) {
  clearTimeout(timer)
  q.value = ''
  who.value = ''
  router.push({ path: PATH, query: { folder: String(id) } })
}
function goRoot(replace = false) {
  clearTimeout(timer)
  q.value = ''
  who.value = ''
  if (replace) router.replace({ path: PATH, query: {} })
  else router.push({ path: PATH, query: {} })
}

// 按「/」聚焦搜索框（输入框里不拦）
function onKey(e: KeyboardEvent) {
  const t = e.target as HTMLElement | null
  if (e.key !== '/' || e.metaKey || e.ctrlKey || e.altKey) return
  if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)) return
  e.preventDefault()
  inputEl.value?.focus()
}
onMounted(() => {
  load()
  window.addEventListener('keydown', onKey)
})
onBeforeUnmount(() => {
  clearTimeout(timer)
  window.removeEventListener('keydown', onKey)
})

const allCount = computed(() => result.value.scope.total)
const mineCount = computed(() => result.value.scope.mine)
const othersCount = computed(() => Math.max(0, allCount.value - mineCount.value))
const searching = computed(() => !!q.value.trim())

// ---------------- 关键词高亮（纯文本分段，不拼 HTML） ----------------
const terms = computed(() => q.value.trim().toLowerCase().split(/\s+/).filter(Boolean).slice(0, 8))
function hl(text?: string | null): { text: string; hit: boolean }[] {
  const s = text || ''
  const lower = s.toLowerCase()
  if (!s || !terms.value.length || lower.length !== s.length) return [{ text: s, hit: false }]
  const marks: boolean[] = new Array(s.length).fill(false)
  for (const t of terms.value) {
    let from = 0
    while ((from = lower.indexOf(t, from)) >= 0) {
      for (let i = from; i < from + t.length; i++) marks[i] = true
      from += t.length
    }
  }
  const out: { text: string; hit: boolean }[] = []
  for (let i = 0; i < s.length; i++) {
    const last = out[out.length - 1]
    if (last && last.hit === marks[i]) last.text += s[i]
    else out.push({ text: s[i], hit: marks[i] })
  }
  return out
}

// ---------------- 文件夹 ----------------
/** 广场首页显示的文件夹：按作者筛选时不显示；搜索时只显示名字里包含所有关键词的 */
const visibleFolders = computed(() => {
  if (folderId.value || who.value) return []
  const list = result.value.folders
  if (!terms.value.length) return list
  return list.filter((f) => terms.value.every((t) => f.name.toLowerCase().includes(t)))
})
const statusText = computed(() => {
  const n = result.value.items.length
  if (loading.value) return searching.value ? '搜索中…' : '加载中…'
  if (folderId.value) return searching.value ? `在这个文件夹里找到 ${n} 张` : `共 ${n} 张`
  if (searching.value) return `找到 ${n} 张报表` + (visibleFolders.value.length ? ` · ${visibleFolders.value.length} 个文件夹` : '')
  if (who.value) return `共 ${n} 张（包括文件夹里的）`
  const fc = result.value.folders.length
  return fc ? `${fc} 个文件夹 · ${n} 张没放进文件夹的报表` : `共 ${n} 张`
})

const nameOpen = ref(false)
const nameTarget = ref<ReportFolder | null>(null)
function openCreate() {
  closeMenu()
  nameTarget.value = null
  nameOpen.value = true
}
function openRename(f: ReportFolder) {
  closeMenu()
  nameTarget.value = f
  nameOpen.value = true
}
function onNameSaved(f: ReportFolder) {
  const renamed = !!nameTarget.value
  nameOpen.value = false
  toast.success(renamed ? `已重命名为「${f.name}」` : `已新建文件夹「${f.name}」`)
  load()
}
async function removeFolder(f: ReportFolder) {
  closeMenu()
  const ok = await confirm({
    title: `删除文件夹「${f.name}」？`,
    message: f.count ? `里面的 ${f.count} 张报表会回到报表广场首页，报表本身不会被删除。` : '这个文件夹是空的，删除后不影响任何报表。',
    danger: true,
    okText: '删除文件夹',
  })
  if (!ok) return
  try {
    await reportApi.removeFolder(f.id)
    toast.success(`已删除文件夹「${f.name}」` + (f.count ? '，里面的报表回到了广场首页' : ''))
    if (folderId.value === f.id) goRoot(true)
    else load()
  } catch {
    // http 层已提示
  }
}
const renameCurrent = () => result.value.folder && openRename(result.value.folder)
const removeCurrent = () => result.value.folder && removeFolder(result.value.folder)

// ---------------- 卡片和文件夹上的「⋯」菜单 ----------------
const menuAnchor = ref<HTMLElement | null>(null)
const menuReport = ref<PlazaReport | null>(null)
const menuFolder = ref<ReportFolder | null>(null)
const menuOpen = computed(() => !!menuReport.value || !!menuFolder.value)
function closeMenu() {
  menuReport.value = null
  menuFolder.value = null
}
function openReportMenu(e: Event, r: PlazaReport) {
  const same = menuReport.value?.id === r.id
  closeMenu()
  if (same) return
  menuAnchor.value = e.currentTarget as HTMLElement
  menuReport.value = r
}
function openFolderMenu(e: Event, f: ReportFolder) {
  const same = menuFolder.value?.id === f.id
  closeMenu()
  if (same) return
  menuAnchor.value = e.currentTarget as HTMLElement
  menuFolder.value = f
}
function menuMove() {
  if (menuReport.value) openMove(menuReport.value)
}
function menuMoveOut() {
  if (menuReport.value) moveOut(menuReport.value)
}
function menuDelete() {
  if (menuReport.value) removeReport(menuReport.value)
}
function menuRename() {
  if (menuFolder.value) openRename(menuFolder.value)
}
function menuRemove() {
  if (menuFolder.value) removeFolder(menuFolder.value)
}

// ---------------- 移动报表 ----------------
const moveOpen = ref(false)
const moveTarget = ref<PlazaReport | null>(null)
let createdInMove = false
function openMove(r: PlazaReport) {
  closeMenu()
  moveTarget.value = r
  createdInMove = false
  moveOpen.value = true
}
function onMoved() {
  moveOpen.value = false
  load()
}
function markCreated() {
  createdInMove = true
}
function onMoveClose() {
  moveOpen.value = false
  if (createdInMove) load()
}
async function moveOut(r: PlazaReport) {
  closeMenu()
  try {
    await reportApi.moveToFolder(r.id, null)
    toast.success('已移出文件夹，回到广场首页')
    load()
  } catch {
    // http 层已提示
  }
}

// ---------------- 删除报表（作者或空间管理员；比如已经没人用了） ----------------
function openedText(r: PlazaReport): string {
  if (!r.viewCount) return '从开始记录打开情况以来，还没有人打开过。'
  return `累计打开 ${r.viewCount} 次，最近一次是${ago(r.lastViewedAt)}。`
}
async function removeReport(r: PlazaReport) {
  closeMenu()
  const who = r.mine ? '' : `这是 ${r.owner?.displayName || r.owner?.username || '已删除的用户'} 发布的报表，你是空间管理员，可以删除。\n`
  const ok = await confirm({
    title: `删除报表「${r.title}」？`,
    message: who + openedText(r) + '\n删除后不能恢复，看过它的人也打不开了；报表里引用的收藏不会被删除。',
    danger: true,
    okText: '删除报表',
  })
  if (!ok) return
  try {
    await reportApi.remove(r.id)
    toast.success(`已删除报表「${r.title}」`)
    load()
  } catch {
    // http 层已提示
  }
}

// ---------------- 卡片 ----------------
const COMP: { key: string; label: string; icon: any }[] = [
  { key: 'kpi', label: '指标卡', icon: Gauge },
  { key: 'chart', label: '图表', icon: BarChart3 },
  { key: 'metric', label: '指标图表', icon: Sigma },
  { key: 'table', label: '明细表', icon: Table2 },
  { key: 'insight', label: '分析建议', icon: Lightbulb },
  { key: 'summary', label: '总结', icon: FileText },
  { key: 'sql', label: 'SQL', icon: Code2 },
  { key: 'text', label: '文本', icon: Type },
]
function chips(r: PlazaReport) {
  return COMP.filter((c) => (r.composition[c.key] || 0) > 0).map((c) => ({ ...c, n: r.composition[c.key] }))
}
function n(r: PlazaReport, key: string) {
  return r.composition[key] || 0
}
/** 缩略图里的块：按组成画（指标卡一排小块、图表若干方块、明细表几条线），不是真实截图 */
function thumbCharts(r: PlazaReport) {
  const c = Math.min(3, n(r, 'chart') + n(r, 'metric'))
  return c ? Array.from({ length: c }, (_, i) => i) : []
}

function open(r: PlazaReport) {
  router.push('/report-plaza/' + r.id)
}
function clear() {
  q.value = ''
  inputEl.value?.focus()
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title"><Compass class="title-ico" /> 报表广场</h1>
        <p class="page-sub">空间里所有人发布的报表都在这里，可以按标题、作者、组件名或总结里的词搜索，也可以建文件夹把报表分类放好。草稿只在作者自己的「我的报表」里，发布后才会出现在这里。</p>
      </div>
      <div class="page-actions">
        <button class="btn" @click="openCreate"><FolderPlus /> 新建文件夹</button>
        <RouterLink class="btn" to="/reports" style="text-decoration: none"><LayoutDashboard /> 我的报表</RouterLink>
      </div>
    </div>

    <nav v-if="folderId" class="pz-crumbs" aria-label="当前位置">
      <button type="button" class="pz-crumb" @click="goRoot()"><Compass /> 报表广场</button>
      <ChevronRight class="pz-sep" aria-hidden="true" />
      <span class="pz-crumb cur"><FolderOpen /><span class="ellipsis">{{ result.folder?.name || '…' }}</span></span>
      <span v-if="result.folder" class="tiny muted nowrap">{{ result.folder.mine ? '我' : result.folder.creator }}建的</span>
      <span class="spacer" />
      <template v-if="result.folder?.canEdit">
        <button class="btn btn-sm" @click="renameCurrent"><Pencil /> 重命名</button>
        <button class="btn btn-sm btn-danger-ghost" @click="removeCurrent"><Trash2 /> 删除文件夹</button>
      </template>
    </nav>

    <div class="pz-search" :class="{ active: searching }">
      <Search class="pz-search-ico" aria-hidden="true" />
      <input
        ref="inputEl" v-model="q" class="pz-input" type="search" maxlength="200" autocomplete="off"
        :placeholder="folderId ? `在「${result.folder?.name || '这个文件夹'}」里搜索：标题、作者、组件名、总结里的词` : '搜索报表：标题、作者、组件名、总结里的词，空格分隔多个词'"
        aria-label="搜索报表" @keydown.esc="q = ''"
      />
      <button v-if="q" class="icon-btn sm" title="清空搜索" aria-label="清空搜索" @click="clear"><X /></button>
      <kbd v-else class="pz-kbd" title="按 / 开始搜索">/</kbd>
    </div>

    <div class="pz-toolbar">
      <div class="segmented" role="radiogroup" aria-label="按作者筛选">
        <button type="button" role="radio" :aria-checked="who === ''" :class="{ active: who === '' }" @click="who = ''">全部 <span class="pz-count">{{ allCount }}</span></button>
        <button type="button" role="radio" :aria-checked="who === 'mine'" :class="{ active: who === 'mine' }" @click="who = 'mine'">我发布的 <span class="pz-count">{{ mineCount }}</span></button>
        <button type="button" role="radio" :aria-checked="who === 'others'" :class="{ active: who === 'others' }" @click="who = 'others'">别人发布的 <span class="pz-count">{{ othersCount }}</span></button>
      </div>
      <span class="small muted" aria-live="polite">{{ statusText }}</span>
    </div>

    <div v-if="!loaded && loading" class="pz-grid">
      <div v-for="i in 6" :key="i" class="card pz-card">
        <div class="skeleton" style="height: 112px; border-radius: 0" />
        <div style="padding: 14px 16px"><div class="skeleton" style="height: 16px; width: 60%" /><div class="skeleton" style="height: 34px; margin-top: 12px" /></div>
      </div>
    </div>
    <div v-else-if="failed" class="card">
      <Empty title="报表广场加载失败" description="请确认后端服务可用后重试。">
        <button class="btn" @click="load"><RefreshCw /> 重试</button>
      </Empty>
    </div>
    <div v-else-if="!folderId && !result.total && !result.folders.length" class="card">
      <Empty :icon="Compass" title="还没有人发布报表" description="在报表里点「搭建报表」，把状态切到「已发布」并保存，报表就会出现在报表广场，空间里的成员都能只读查看。">
        <RouterLink class="btn btn-primary" to="/reports" style="text-decoration: none"><LayoutDashboard /> 去我的报表</RouterLink>
      </Empty>
    </div>
    <div v-else-if="folderId && !result.scope.total" class="card">
      <Empty :icon="FolderOpen" title="这个文件夹还是空的" description="在报表卡片右下角的「⋯」里选「移动到文件夹」，就能把报表放进来。报表作者或空间管理员可以移动报表。">
        <button class="btn" @click="goRoot()"><Compass /> 回到报表广场</button>
      </Empty>
    </div>

    <template v-else>
      <section v-if="visibleFolders.length" class="pz-folders" :class="{ dim: loading }" aria-label="文件夹">
        <div class="pz-sec">文件夹 <span class="pz-count">{{ visibleFolders.length }}</span></div>
        <div class="pz-fgrid">
          <div
            v-for="f in visibleFolders" :key="f.id" class="pz-folder" role="link" tabindex="0" :aria-label="'打开文件夹 ' + f.name"
            @click="enterFolder(f.id)" @keydown.enter="enterFolder(f.id)"
          >
            <span class="pz-fico" aria-hidden="true"><Folder /></span>
            <span class="pz-ftext">
              <span class="pz-fname ellipsis" :title="f.name">
                <template v-for="(s, i) in hl(f.name)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
              </span>
              <span class="tiny muted ellipsis">{{ f.count }} 张报表 · {{ f.mine ? '我' : f.creator }}建的</span>
            </span>
            <button
              v-if="f.canEdit" type="button" class="icon-btn sm pz-more" :class="{ on: menuFolder?.id === f.id }" title="文件夹操作" aria-label="文件夹操作"
              aria-haspopup="menu" @click.stop="openFolderMenu($event, f)" @keydown.enter.stop @keydown.space.stop
            ><MoreHorizontal /></button>
          </div>
        </div>
        <div v-if="result.items.length" class="pz-sec">{{ searching ? '报表' : '没放进文件夹的报表' }} <span class="pz-count">{{ result.items.length }}</span></div>
      </section>

      <div v-if="result.items.length" class="pz-grid" :class="{ dim: loading }">
        <article
          v-for="r in result.items" :key="r.id" class="card pz-card" tabindex="0" role="link" :aria-label="'打开报表 ' + r.title"
          @click="open(r)" @keydown.enter="open(r)"
        >
          <div class="pz-thumb" :class="'th-' + (r.stylePreset || 'plain')" aria-hidden="true">
            <div class="pz-band"><i /><i /></div>
            <div v-if="n(r, 'kpi')" class="pz-kpis"><i v-for="k in 4" :key="k" /></div>
            <div v-if="thumbCharts(r).length" class="pz-charts">
              <span v-for="i in thumbCharts(r)" :key="i" class="pz-chart">
                <svg viewBox="0 0 60 24" preserveAspectRatio="none"><polyline :points="i % 2 ? '0,18 12,14 24,16 36,8 48,10 60,4' : '0,20 12,12 24,15 36,9 48,12 60,6'" /></svg>
              </span>
            </div>
            <div v-if="n(r, 'table') || n(r, 'sql')" class="pz-rows"><i /><i /><i /></div>
            <span v-if="r.stylePreset" class="pz-style">{{ PRESET_META[r.stylePreset].label }}</span>
          </div>

          <div class="pz-body">
            <header class="pz-head">
              <h3 class="pz-title ellipsis" :title="r.title">
                <template v-for="(s, i) in hl(r.title)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
              </h3>
              <span v-if="r.mine" class="tag tag-blue">我的</span>
            </header>
            <p class="pz-desc small clamp-2" :class="{ faint: !r.description }">
              <template v-if="r.description">
                <template v-for="(s, i) in hl(r.description)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
              </template>
              <template v-else>没有描述</template>
            </p>
            <p v-if="searching && r.matched.length" class="pz-hit tiny"><Search /> 命中：{{ r.matched.join('、') }}</p>
            <!-- 总结预览：不搜索时都显示；搜索时只在命中了 AI 总结时显示（带高亮） -->
            <p v-if="r.summaryPreview && (!searching || r.matched.includes('AI 总结'))" class="pz-sum tiny" :title="r.summaryPreview">
              <Sparkles />
              <span class="clamp-2"><template v-for="(s, i) in hl(r.summaryPreview)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template></span>
            </p>
            <div v-if="chips(r).length" class="pz-comp">
              <span v-for="c in chips(r)" :key="c.key" class="pz-chip"><component :is="c.icon" /> {{ c.label }} {{ c.n }}</span>
            </div>
          </div>

          <footer class="pz-foot">
            <UserAvatar :name="r.owner?.displayName || r.owner?.username || '已删除的用户'" :avatar="r.owner?.avatar" :size="22" show-name />
            <span class="spacer" />
            <!-- 搜索 / 按作者筛选时连文件夹里的一起列出来：标出在哪个文件夹，点一下进去 -->
            <button
              v-if="r.folder && !folderId" type="button" class="pz-in" :title="'打开文件夹 ' + r.folder.name"
              @click.stop="enterFolder(r.folder.id)" @keydown.enter.stop
            ><Folder /><span class="ellipsis">{{ r.folder.name }}</span></button>
            <span v-else class="tiny faint nowrap" :title="fmtTime(r.updatedAt)">{{ ago(r.updatedAt) }}更新</span>
            <button
              v-if="r.canMove || r.canDelete" type="button" class="icon-btn sm pz-more" :class="{ on: menuReport?.id === r.id }" title="移动、删除" aria-label="报表操作"
              aria-haspopup="menu" @click.stop="openReportMenu($event, r)" @keydown.enter.stop @keydown.space.stop
            ><MoreHorizontal /></button>
          </footer>
        </article>
      </div>
      <div v-else-if="searching || who" class="card">
        <Empty
          :icon="Search"
          :title="searching ? `没有找到包含「${q.trim()}」的报表` : who === 'mine' ? '你还没有发布报表' : '还没有别人发布的报表'"
          :description="searching ? (folderId ? '换个词试试，或者回到报表广场在所有报表里搜。' : '换个词试试，或者少输几个词；也可以切到「全部」再搜。') : ''"
        >
          <button v-if="searching" class="btn" @click="clear"><X /> 清空搜索</button>
        </Empty>
      </div>
      <p v-else-if="!folderId" class="small muted pz-allin">
        {{ result.total ? '报表都放进文件夹里了，打开文件夹查看。' : '还没有人发布报表。发布后的报表先出现在广场首页，报表作者或空间管理员可以把它移到文件夹里。' }}
      </p>
    </template>

    <Popover :open="menuOpen" :anchor="menuAnchor" :min-width="176" align="end" @close="closeMenu">
      <div class="pz-menu" role="menu">
        <template v-if="menuReport">
          <button type="button" role="menuitem" @click="menuMove"><FolderInput /> 移动到文件夹…</button>
          <button v-if="menuReport.folder" type="button" role="menuitem" @click="menuMoveOut"><FolderOutput /> 移出文件夹</button>
          <template v-if="menuReport.canDelete">
            <div class="pz-menu-sep" role="separator" />
            <button type="button" role="menuitem" class="danger" @click="menuDelete"><Trash2 /> 删除报表</button>
          </template>
        </template>
        <template v-else-if="menuFolder">
          <button type="button" role="menuitem" @click="menuRename"><Pencil /> 重命名</button>
          <button type="button" role="menuitem" class="danger" @click="menuRemove"><Trash2 /> 删除文件夹</button>
        </template>
      </div>
    </Popover>

    <FolderNameModal :open="nameOpen" :folder="nameTarget" @close="nameOpen = false" @saved="onNameSaved" />
    <MoveToFolderModal
      :open="moveOpen" :report-id="moveTarget?.id ?? null" :report-title="moveTarget?.title" :current="moveTarget?.folder?.id ?? null"
      :folders="result.folders" @close="onMoveClose" @moved="onMoved" @created="markCreated"
    />
  </div>
</template>

<style scoped>
.title-ico { width: 20px; height: 20px; color: var(--primary-text); }

.pz-search {
  display: flex; align-items: center; gap: 10px; height: calc(46px * var(--scale, 1)); padding: 0 14px; margin-bottom: 12px;
  background: var(--bg-elev); border: 1px solid var(--border-strong); border-radius: var(--radius-lg); box-shadow: var(--shadow-sm);
  transition: border-color 0.15s, box-shadow 0.15s;
}
.pz-search:focus-within { border-color: var(--primary); box-shadow: var(--ring); }
.pz-search-ico { width: 18px; height: 18px; color: var(--text-3); flex-shrink: 0; }
.pz-input { flex: 1; min-width: 0; height: 100%; border: none; outline: none; background: transparent; color: var(--text); font: inherit; font-size: calc(var(--fs) + 1px); }
.pz-input::placeholder { color: var(--text-4); }
.pz-input::-webkit-search-cancel-button { display: none; }
.pz-kbd { font: 11px/1 var(--font-mono, monospace); color: var(--text-3); border: 1px solid var(--border); border-bottom-width: 2px; border-radius: 5px; padding: 3px 6px; background: var(--bg-muted); }

.pz-toolbar { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 14px; }
.pz-count { font-variant-numeric: tabular-nums; opacity: 0.7; margin-left: 2px; }

.pz-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(300px, 1fr)); gap: 14px; transition: opacity 0.15s; }
.pz-grid.dim { opacity: 0.6; }
.pz-card { display: flex; flex-direction: column; overflow: hidden; cursor: pointer; transition: border-color 0.15s, box-shadow 0.15s, transform 0.15s; min-width: 0; }
.pz-card:hover { border-color: var(--border-strong); box-shadow: var(--shadow-md); transform: translateY(-1px); }
.pz-card:focus-visible { outline: none; border-color: var(--primary); box-shadow: var(--ring); }

/* 缩略图：按报表的组成画的示意块，颜色跟美化方案走 */
.pz-thumb { position: relative; display: flex; flex-direction: column; gap: 6px; height: 112px; padding: 10px 12px; background: var(--bg-muted); border-bottom: 1px solid var(--divider); overflow: hidden; }
.pz-thumb i { display: block; border-radius: 3px; }
.pz-band { display: flex; flex-direction: column; justify-content: center; gap: 4px; height: 24px; padding: 0 8px; border-radius: 5px; background: var(--bg-elev); flex-shrink: 0; }
.pz-band i:first-child { width: 46%; height: 6px; background: var(--text-4); }
.pz-band i:last-child { width: 28%; height: 4px; background: var(--border-strong); }
.pz-thumb.th-card .pz-band { background: var(--primary); }
.pz-thumb.th-business .pz-band { background: #17365d; }
.pz-thumb.th-card .pz-band i, .pz-thumb.th-business .pz-band i { background: rgba(255, 255, 255, 0.85) !important; }
.pz-thumb.th-card .pz-band i:last-child, .pz-thumb.th-business .pz-band i:last-child { background: rgba(255, 255, 255, 0.5) !important; }
.pz-kpis { display: grid; grid-template-columns: repeat(4, 1fr); gap: 5px; flex-shrink: 0; }
.pz-kpis i { height: 12px; background: var(--bg-elev); border-top: 2px solid var(--border-strong); }
.pz-thumb.th-card .pz-kpis i, .pz-thumb.th-compact .pz-kpis i { border-top-color: var(--primary); }
.pz-thumb.th-business .pz-kpis i { border-top: none; border-left: 2px solid #1f4e8c; }
.pz-charts { display: flex; gap: 5px; flex: 1; min-height: 0; }
.pz-chart { flex: 1; display: flex; align-items: flex-end; padding: 4px; background: var(--bg-elev); border-radius: 4px; min-height: 18px; }
.pz-chart svg { width: 100%; height: 100%; }
.pz-chart polyline { fill: none; stroke: var(--viz-1); stroke-width: 2; vector-effect: non-scaling-stroke; stroke-linejoin: round; }
.pz-thumb.th-card .pz-chart polyline, .pz-thumb.th-compact .pz-chart polyline { stroke: var(--primary); }
.pz-thumb.th-business .pz-chart polyline { stroke: #1f4e8c; }
.pz-rows { display: flex; flex-direction: column; gap: 3px; flex-shrink: 0; }
.pz-rows i { height: 4px; background: var(--border-strong); }
.pz-rows i:nth-child(2) { width: 86%; }
.pz-rows i:nth-child(3) { width: 72%; }
.pz-style { position: absolute; right: 8px; bottom: 8px; padding: 1px 7px; border-radius: 999px; background: var(--bg-elev); color: var(--text-3); font-size: 11px; box-shadow: var(--shadow-sm); }

.pz-body { display: flex; flex-direction: column; gap: 6px; padding: 12px 16px 10px; flex: 1; min-width: 0; }
.pz-head { display: flex; align-items: center; gap: 8px; min-width: 0; }
.pz-title { flex: 1; min-width: 0; margin: 0; font-size: calc(var(--fs) + 1.5px); font-weight: 650; }
.pz-desc { margin: 0; color: var(--text-2); line-height: 1.55; min-height: 3.1em; }
.pz-hit, .pz-sum { display: flex; align-items: flex-start; gap: 5px; margin: 0; color: var(--text-3); line-height: 1.55; }
.pz-hit svg, .pz-sum svg { width: 12px; height: 12px; flex-shrink: 0; margin-top: 3px; color: var(--primary-text); }
.pz-comp { display: flex; flex-wrap: wrap; gap: 5px; margin-top: 2px; }
.pz-chip { display: inline-flex; align-items: center; gap: 4px; padding: 1px 8px; border-radius: 999px; background: var(--bg-muted); color: var(--text-2); font-size: calc(var(--fs) - 2px); font-variant-numeric: tabular-nums; }
.pz-chip svg { width: 12px; height: 12px; color: var(--text-3); }
.pz-foot { display: flex; align-items: center; gap: 8px; padding: 9px 16px; border-top: 1px solid var(--divider); min-width: 0; }


/* 文件夹 */
.pz-crumbs { display: flex; align-items: center; gap: 6px; margin: -2px 0 12px; min-width: 0; flex-wrap: wrap; }
.pz-crumb { display: inline-flex; align-items: center; gap: 6px; min-width: 0; font-size: calc(var(--fs) + 1px); }
.pz-crumb svg { width: 16px; height: 16px; flex-shrink: 0; }
button.pz-crumb { border: none; background: none; padding: 4px 6px; margin-left: -6px; border-radius: var(--radius-sm); cursor: pointer; color: var(--text-3); font-family: inherit; }
button.pz-crumb:hover { background: var(--bg-hover); color: var(--text); }
button.pz-crumb:focus-visible { outline: none; box-shadow: var(--ring); }
.pz-crumb.cur { font-weight: 650; color: var(--text); max-width: 50%; }
.pz-crumb.cur svg { color: var(--primary-text); }
.pz-sep { width: 14px; height: 14px; color: var(--text-4); flex-shrink: 0; }

.pz-folders { transition: opacity 0.15s; }
.pz-folders.dim { opacity: 0.6; }
.pz-sec { display: flex; align-items: center; gap: 4px; margin: 0 0 8px; color: var(--text-3); font-size: calc(var(--fs) - 0.5px); font-weight: 600; }
.pz-fgrid { display: grid; grid-template-columns: repeat(auto-fill, minmax(230px, 1fr)); gap: 10px; margin-bottom: 18px; }
.pz-folder {
  display: flex; align-items: center; gap: 10px; padding: 10px 8px 10px 12px; min-width: 0; cursor: pointer;
  background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-lg); transition: border-color 0.15s, box-shadow 0.15s;
}
.pz-folder:hover { border-color: var(--border-strong); box-shadow: var(--shadow-sm); }
.pz-folder:focus-visible { outline: none; border-color: var(--primary); box-shadow: var(--ring); }
.pz-fico { display: inline-flex; align-items: center; justify-content: center; width: 34px; height: 34px; border-radius: 9px; background: var(--primary-soft); color: var(--primary-text); flex-shrink: 0; }
.pz-fico svg { width: 18px; height: 18px; }
.pz-ftext { display: flex; flex-direction: column; flex: 1; min-width: 0; line-height: 1.45; }
.pz-fname { font-weight: 600; }
.pz-more { flex-shrink: 0; }
.pz-more.on { background: var(--bg-hover); color: var(--text); }
.pz-in {
  display: inline-flex; align-items: center; gap: 4px; max-width: 46%; min-width: 0; padding: 1px 8px; border: none; border-radius: 999px;
  background: var(--bg-muted); color: var(--text-2); font: inherit; font-size: calc(var(--fs) - 2px); cursor: pointer;
}
.pz-in:hover { background: var(--bg-hover); color: var(--text); }
.pz-in:focus-visible { outline: none; box-shadow: var(--ring); }
.pz-in svg { width: 12px; height: 12px; color: var(--primary-text); flex-shrink: 0; }
.pz-allin { margin: 4px 2px; }
.pz-menu { display: flex; flex-direction: column; }
.pz-menu button {
  display: flex; align-items: center; gap: 8px; padding: 7px 10px; border: none; border-radius: var(--radius-sm);
  background: transparent; color: var(--text); font: inherit; text-align: left; cursor: pointer;
}
.pz-menu button:hover { background: var(--bg-hover); }
.pz-menu button:focus-visible { outline: none; box-shadow: var(--ring); }
.pz-menu svg { width: 15px; height: 15px; color: var(--text-3); flex-shrink: 0; }
.pz-menu button.danger, .pz-menu button.danger svg { color: var(--red-text); }
.pz-menu-sep { height: 1px; margin: 4px 2px; background: var(--border); }

mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
</style>
