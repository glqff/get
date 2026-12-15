<script setup lang="ts">
/** 收藏夹：问数结果里的图表 / 表格 / SQL / 分析建议 / 总结，可刷新数据，可拼成报表 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ExternalLink, Folder, LayoutDashboard, ListPlus, LoaderCircle, Pencil, RefreshCw, Star, Trash2 } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Empty from '@/components/ui/Empty.vue'
import TagsInput from '@/components/ui/TagsInput.vue'
import { confirm, toast } from '@/components/ui/toast'
import FavoriteContent from '@/components/favorite/FavoriteContent.vue'
import { FAVORITE_TYPES, canRefresh, favType, favoriteApi, type Favorite } from '@/api/favorite'
import { defaultLayoutItem, reportApi, type Report } from '@/api/report'
import { ago, fmtTime } from '@/utils/format'

const router = useRouter()
const loading = ref(true)
const failed = ref(false)
const list = ref<Favorite[]>([])
const serverFolders = ref<string[]>([])
const filter = reactive({ type: '', folder: null as string | null, q: '' })
const selected = ref<number[]>([])
const refreshing = ref<number[]>([])

const folders = computed(() => {
  const set = new Set<string>(serverFolders.value)
  list.value.forEach((f) => { if (f.folder) set.add(f.folder) })
  return [...set].sort((a, b) => a.localeCompare(b, 'zh-CN'))
})
const folderOptions = computed(() => folders.value.map((f) => ({ label: f, value: f })))
const shown = computed(() => {
  const k = filter.q.trim().toLowerCase()
  return list.value.filter((f) =>
    (!filter.type || f.itemType === filter.type)
    && (!filter.folder || f.folder === filter.folder)
    && (!k || (f.title + ' ' + (f.payload?.question || '') + ' ' + (f.tags || []).join(' ')).toLowerCase().includes(k)))
})
const counts = computed(() => {
  const c: Record<string, number> = {}
  list.value.forEach((f) => { c[f.itemType] = (c[f.itemType] || 0) + 1 })
  return c
})

async function load(quiet = false) {
  if (!quiet) loading.value = true
  try {
    list.value = await favoriteApi.list()
    selected.value = selected.value.filter((id) => list.value.some((f) => f.id === id))
    failed.value = false
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
async function loadFolders() {
  try {
    serverFolders.value = await favoriteApi.folders()
  } catch {
    serverFolders.value = []
  }
}

function togglePick(id: number) {
  selected.value = selected.value.includes(id) ? selected.value.filter((x) => x !== id) : [...selected.value, id]
}
function timeRange(f: Favorite): string {
  const tr = f.payload?.time_range
  if (!tr || !tr.start) return ''
  const span = tr.start === tr.end || !tr.end ? tr.start : `${tr.start} ~ ${tr.end}`
  return tr.label ? `${tr.label} · ${span}` : span
}

// ---------------- 刷新数据 / 删除 ----------------
async function refresh(f: Favorite) {
  if (refreshing.value.includes(f.id)) return
  refreshing.value = [...refreshing.value, f.id]
  try {
    const r = await favoriteApi.refresh(f.id)
    const fresh = r && r.id && r.payload ? r : r && r.favorite && r.favorite.payload ? r.favorite : null
    if (fresh) {
      const i = list.value.findIndex((x) => x.id === f.id)
      if (i >= 0) list.value[i] = { ...list.value[i], ...fresh, tags: Array.isArray(fresh.tags) ? fresh.tags : list.value[i].tags }
    } else {
      await load(true)
    }
    const notes: string[] = fresh?.payload?.refresh_notes || []
    if (notes.length) toast.warning(notes.join('；'))
    else toast.success('已用保存的 SQL 重新取数')
  } catch {
    /* 错误已提示 */
  } finally {
    refreshing.value = refreshing.value.filter((x) => x !== f.id)
  }
}

async function remove(f: Favorite) {
  const ok = await confirm({
    title: '删除收藏',
    message: `确定删除「${f.title}」吗？用到它的报表里会显示“收藏已删除”。`,
    danger: true,
    okText: '删除',
  })
  if (!ok) return
  try {
    await favoriteApi.remove(f.id)
    list.value = list.value.filter((x) => x.id !== f.id)
    selected.value = selected.value.filter((x) => x !== f.id)
    toast.success('已删除')
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 重命名 / 文件夹 / 标签 ----------------
const edit = reactive({ open: false, busy: false, id: 0, title: '', folder: '', tags: [] as string[] })
function openEdit(f: Favorite) {
  Object.assign(edit, { open: true, busy: false, id: f.id, title: f.title, folder: f.folder || '', tags: [...(f.tags || [])] })
}
async function saveEdit() {
  const title = edit.title.trim()
  if (!title) {
    toast.warning('标题不能为空')
    return
  }
  edit.busy = true
  try {
    const folder = edit.folder.trim() || null
    await favoriteApi.update(edit.id, { title, folder, tags: edit.tags })
    const f = list.value.find((x) => x.id === edit.id)
    if (f) {
      f.title = title
      f.folder = folder
      f.tags = [...edit.tags]
    }
    edit.open = false
    toast.success('已保存')
    loadFolders()
  } catch {
    /* 错误已提示 */
  } finally {
    edit.busy = false
  }
}

// ---------------- 加入报表 / 新建报表 ----------------
const addTo = reactive({
  open: false, busy: false, loading: false,
  favIds: [] as number[], mode: 'existing' as 'existing' | 'new',
  reportId: null as number | null, title: '', description: '',
})
const reports = ref<Report[]>([])
const reportOptions = computed(() => reports.value.map((r) => ({ label: r.title, value: r.id, sub: `${r.layout.length} 个组件` })))

async function openAddTo(ids: number[], mode: 'existing' | 'new') {
  if (!ids.length) return
  Object.assign(addTo, { open: true, busy: false, loading: true, favIds: [...ids], mode, reportId: null, title: '', description: '' })
  try {
    reports.value = await reportApi.list('mine')
  } catch {
    reports.value = []
  } finally {
    addTo.loading = false
  }
  if (!reports.value.length) addTo.mode = 'new'
  if (addTo.mode === 'new' && ids.length === 1) {
    const f = list.value.find((x) => x.id === ids[0])
    if (f) addTo.title = f.title
  }
}

async function submitAddTo() {
  const favs = addTo.favIds.map((id) => list.value.find((f) => f.id === id)).filter((f) => !!f) as Favorite[]
  if (!favs.length) return
  if (addTo.mode === 'new' && !addTo.title.trim()) {
    toast.warning('请输入报表标题')
    return
  }
  if (addTo.mode === 'existing' && !addTo.reportId) {
    toast.warning('请选择一个报表')
    return
  }
  addTo.busy = true
  try {
    const report = addTo.mode === 'new'
      ? await reportApi.create({ title: addTo.title.trim(), description: addTo.description.trim() })
      : (await reportApi.get(addTo.reportId as number)).report
    const layout = [...report.layout]
    let added = 0
    favs.forEach((f) => {
      if (!layout.some((it) => it.favoriteId === f.id)) {
        layout.push(defaultLayoutItem(f))
        added++
      }
    })
    if (added) {
      await reportApi.update(report.id, { title: report.title, description: report.description || '', layout, status: report.status || 'draft' })
    }
    addTo.open = false
    selected.value = []
    if (addTo.mode === 'new') {
      toast.success(`报表「${report.title}」已创建`)
      router.push('/reports/' + report.id)
    } else {
      toast.success(added ? `已把 ${added} 项加入「${report.title}」` : `这些收藏已经在「${report.title}」里了`)
    }
  } catch {
    /* 错误已提示 */
  } finally {
    addTo.busy = false
  }
}

onMounted(() => {
  load()
  loadFolders()
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title"><Star class="title-ico" /> 收藏夹</h1>
        <p class="page-sub">问数结果里的图表、明细表、SQL、分析建议和总结都可以收藏。收藏是一份快照：可以用保存的 SQL 重新取数，也可以拿去拼成报表。</p>
      </div>
      <div class="page-actions">
        <template v-if="selected.length">
          <span class="small muted">已选 {{ selected.length }} 项</span>
          <button class="btn btn-primary" @click="openAddTo(selected, 'new')"><LayoutDashboard /> 用选中的收藏新建报表</button>
          <button class="btn" @click="openAddTo(selected, 'existing')"><ListPlus /> 加入已有报表</button>
          <button class="btn btn-ghost" @click="selected = []">取消选择</button>
        </template>
        <RouterLink v-else class="btn" to="/reports" style="text-decoration: none"><LayoutDashboard /> 我的报表</RouterLink>
      </div>
    </div>

    <div class="toolbar">
      <div class="segmented" role="tablist" aria-label="收藏类型">
        <button :class="{ active: filter.type === '' }" role="tab" :aria-selected="filter.type === ''" @click="filter.type = ''">
          全部 <span class="count">{{ list.length }}</span>
        </button>
        <button
          v-for="t in FAVORITE_TYPES" :key="t.value" :class="{ active: filter.type === t.value }"
          role="tab" :aria-selected="filter.type === t.value" @click="filter.type = t.value"
        >{{ t.label }} <span class="count">{{ counts[t.value] || 0 }}</span></button>
      </div>
      <div style="width: 180px">
        <Select v-model="filter.folder" :options="folderOptions" placeholder="全部文件夹" clearable size="sm" />
      </div>
      <SearchInput v-model="filter.q" placeholder="搜索标题、问题、标签" width="240px" />
      <span class="spacer" />
      <span v-if="!loading && list.length" class="small muted">显示 {{ shown.length }} / {{ list.length }}</span>
    </div>

    <div v-if="loading" class="fav-grid">
      <div v-for="i in 3" :key="i" class="card card-pad"><div class="skeleton" style="height: 18px; width: 60%" /><div class="skeleton" style="height: 220px; margin-top: 14px" /></div>
    </div>
    <div v-else-if="failed" class="card">
      <Empty title="收藏加载失败" description="请确认后端服务可用后重试。">
        <button class="btn" @click="load()"><RefreshCw /> 重试</button>
      </Empty>
    </div>
    <div v-else-if="!list.length" class="card">
      <Empty :icon="Star" title="还没有收藏" description="在「智能问数」的结果里，图表、明细表、SQL 翻译和分析建议右上角都有收藏按钮；收藏后可以在这里刷新数据、拼成报表。">
        <RouterLink class="btn btn-primary" to="/chat" style="text-decoration: none">去问数</RouterLink>
      </Empty>
    </div>
    <div v-else-if="!shown.length" class="card">
      <Empty title="没有符合条件的收藏" description="换个类型、文件夹或关键词试试。" />
    </div>

    <div v-else class="fav-grid">
      <article v-for="f in shown" :key="f.id" class="card fav-card" :class="{ picked: selected.includes(f.id) }">
        <header class="fav-head">
          <label class="check" :title="'选择「' + f.title + '」'">
            <input type="checkbox" :checked="selected.includes(f.id)" @change="togglePick(f.id)" />
          </label>
          <div class="fav-title ellipsis" :title="f.title">{{ f.title }}</div>
          <span class="tag" :class="favType(f.itemType).tag">{{ favType(f.itemType).label }}</span>
        </header>
        <div class="fav-meta">
          <span v-if="f.folder" class="tag tag-outline"><Folder /> {{ f.folder }}</span>
          <span v-for="t in f.tags || []" :key="t" class="tag">{{ t }}</span>
          <span v-if="timeRange(f)" class="tiny muted">{{ timeRange(f) }}</span>
          <span class="spacer" />
          <span class="tiny faint nowrap" :title="fmtTime(f.createdAt)">{{ ago(f.createdAt) }}收藏</span>
        </div>
        <div v-if="f.payload?.question" class="fav-q small muted ellipsis" :title="f.payload.question">来自：{{ f.payload.question }}</div>
        <div class="fav-body">
          <FavoriteContent :favorite="f" :height="220" compact />
        </div>
        <footer class="fav-foot">
          <span v-if="f.payload?.refreshed_at" class="tiny faint">数据刷新于 {{ ago(f.payload.refreshed_at) }}</span>
          <span class="spacer" />
          <button v-if="canRefresh(f)" class="icon-btn" title="用保存的 SQL 重新取数" :disabled="refreshing.includes(f.id)" @click="refresh(f)">
            <LoaderCircle v-if="refreshing.includes(f.id)" class="spin" /><RefreshCw v-else />
          </button>
          <button class="icon-btn" title="加入报表" @click="openAddTo([f.id], 'existing')"><ListPlus /></button>
          <button class="icon-btn" title="重命名、改文件夹与标签" @click="openEdit(f)"><Pencil /></button>
          <button v-if="f.sessionId" class="icon-btn" title="回到原会话" @click="router.push('/chat/' + f.sessionId)"><ExternalLink /></button>
          <button class="icon-btn danger" title="删除收藏" @click="remove(f)"><Trash2 /></button>
        </footer>
      </article>
    </div>

    <!-- 重命名 / 文件夹 / 标签 -->
    <Modal :open="edit.open" title="编辑收藏" width="460px" @close="edit.open = false">
      <div class="field">
        <label for="fav-title">标题 <span class="req">*</span></label>
        <input id="fav-title" v-model="edit.title" class="input" maxlength="200" @keydown.enter="saveEdit" />
      </div>
      <div class="field">
        <label for="fav-folder">文件夹</label>
        <input id="fav-folder" v-model="edit.folder" class="input" list="fav-folder-list" placeholder="可选，输入新名称即新建文件夹" maxlength="60" />
        <datalist id="fav-folder-list"><option v-for="x in folders" :key="x" :value="x" /></datalist>
      </div>
      <div class="field">
        <label>标签</label>
        <TagsInput v-model="edit.tags" placeholder="输入后回车添加" />
      </div>
      <template #footer>
        <button class="btn" @click="edit.open = false">取消</button>
        <button class="btn btn-primary" :disabled="edit.busy" @click="saveEdit"><LoaderCircle v-if="edit.busy" class="spin" /> 保存</button>
      </template>
    </Modal>

    <!-- 加入报表 / 新建报表 -->
    <Modal
      :open="addTo.open" :title="addTo.mode === 'new' ? '用收藏新建报表' : '加入报表'"
      :subtitle="'已选 ' + addTo.favIds.length + ' 项收藏；加入后可以在报表里调整顺序、宽度和高度。'" width="480px" @close="addTo.open = false"
    >
      <div class="segmented" role="radiogroup" aria-label="加入方式" style="margin-bottom: 14px">
        <button type="button" :class="{ active: addTo.mode === 'existing' }" role="radio" :aria-checked="addTo.mode === 'existing'" :disabled="!reports.length" @click="addTo.mode = 'existing'">加入已有报表</button>
        <button type="button" :class="{ active: addTo.mode === 'new' }" role="radio" :aria-checked="addTo.mode === 'new'" @click="addTo.mode = 'new'">新建报表</button>
      </div>
      <div v-if="addTo.loading" class="skeleton" style="height: 34px" />
      <template v-else-if="addTo.mode === 'existing'">
        <div class="field">
          <label>报表</label>
          <Select v-model="addTo.reportId" :options="reportOptions" placeholder="选择一个报表" searchable />
          <span v-if="!reports.length" class="hint">还没有报表，请切换到「新建报表」。</span>
        </div>
      </template>
      <template v-else>
        <div class="field">
          <label for="rp-title">报表标题 <span class="req">*</span></label>
          <input id="rp-title" v-model="addTo.title" class="input" placeholder="例如：商家客服周报" maxlength="200" />
        </div>
        <div class="field">
          <label for="rp-desc">描述</label>
          <textarea id="rp-desc" v-model="addTo.description" class="textarea" placeholder="可选：这份报表给谁看、看什么" maxlength="1000" />
        </div>
      </template>
      <template #footer>
        <button class="btn" @click="addTo.open = false">取消</button>
        <button class="btn btn-primary" :disabled="addTo.busy || addTo.loading" @click="submitAddTo">
          <LoaderCircle v-if="addTo.busy" class="spin" /> {{ addTo.mode === 'new' ? '创建并打开' : '加入' }}
        </button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.title-ico { width: 20px; height: 20px; color: var(--primary-text); }
.fav-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(370px, 1fr)); gap: 14px; }
.fav-card { display: flex; flex-direction: column; min-width: 0; padding: 12px 14px 8px; transition: border-color .15s, box-shadow .15s; }
.fav-card.picked { border-color: var(--primary); box-shadow: var(--ring); }
.fav-head { display: flex; align-items: center; gap: 8px; }
.fav-title { flex: 1; font-weight: 600; font-size: calc(var(--fs) + 1px); }
.fav-meta { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; margin-top: 8px; min-height: 20px; }
.fav-q { margin-top: 6px; }
.fav-body { margin-top: 10px; flex: 1; min-width: 0; min-height: 0; }
.fav-foot { display: flex; align-items: center; gap: 2px; margin-top: 8px; padding-top: 6px; border-top: 1px solid var(--divider); }
@media (max-width: 760px) {
  .fav-grid { grid-template-columns: 1fr; }
}
</style>
