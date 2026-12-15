<script setup lang="ts">
/**
 * 记忆库详情：条目列表 + 新建/编辑（仅用户库）+ 上传 + 详情抽屉（内容 / 版本记录 / 回滚 / 归档 / 重建索引）。
 * 大模型记忆库只读：只有记忆 Agent 能写入，这里可以查看版本、回滚或归档。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  Archive, ArchiveRestore, ArrowLeft, ChevronDown, ChevronRight, Copy, Eye, Folder, FolderInput, FolderOpen, FolderPlus, Home, Info, LoaderCircle, Pencil, Plus,
  RefreshCw, RotateCcw, Trash2, Upload,
} from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import {
  CATEGORIES, DOC_SOURCES, DOC_STATUSES, categoryOf, changeTypeOf, docSourceOf, docStatusOf, memoryApi,
  type MemoryDoc, type MemoryFolder, type MemoryRevision, type MemoryStore,
} from '@/api/memory'
import Modal from '@/components/ui/Modal.vue'
import Drawer from '@/components/ui/Drawer.vue'
import Select from '@/components/ui/Select.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Pagination from '@/components/ui/Pagination.vue'
import Empty from '@/components/ui/Empty.vue'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import TagsInput from '@/components/ui/TagsInput.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, bytes, copyText, fmtTime } from '@/utils/format'

const auth = useAuth()
const route = useRoute()
const router = useRouter()
const storeId = String(route.params.id)

const store = ref<MemoryStore | null>(null)
const storeLoading = ref(true)
const isLlm = computed(() => store.value?.kind === 'llm')
const canEdit = computed(() => auth.can('memory:edit'))
/** 普通写操作只对用户记忆库开放 */
const canWrite = computed(() => canEdit.value && !!store.value && !isLlm.value)

// ---------------- 文件夹（只有用户记忆库有，可以多层） ----------------
const folders = ref<MemoryFolder[]>([])
/** 当前所在的文件夹，0 = 根目录；记在地址栏 ?folder= 里，刷新、后退都能回到原处 */
const cwd = ref(0)
const hasFolders = computed(() => !!store.value && !isLlm.value)
const folderById = computed(() => new Map(folders.value.map((f) => [f.id, f])))
function childrenOf(pid: number): MemoryFolder[] {
  return folders.value.filter((f) => (f.parentId || 0) === pid).sort((a, b) => a.name.localeCompare(b.name, 'zh-Hans-CN'))
}
const subFolders = computed(() => childrenOf(cwd.value))
/** 能勾选 / 拖动条目（批量移动）：用户记忆库、有编辑权限 */
const canPick = computed(() => canWrite.value)
/** 表格一共几列（空行、文件夹行合并单元格用） */
const colCount = computed(() => 9 + (isLlm.value ? 1 : 0) + (canPick.value ? 1 : 0))
/** 文件夹行只在第一页、没有搜索筛选时显示 */
const showFolderRows = computed(() => hasFolders.value && !hasFilter.value && docs.page === 1 && subFolders.value.length > 0)
/** 面包屑：从根目录到当前文件夹 */
const crumbs = computed(() => {
  const out: MemoryFolder[] = []
  let cur = folderById.value.get(cwd.value)
  for (let i = 0; cur && i < 32; i++) {
    out.unshift(cur)
    cur = folderById.value.get(cur.parentId || 0)
  }
  return out
})
/** 每个文件夹连同子文件夹一共有多少条 */
const deepCounts = computed(() => {
  const m = new Map<number, number>()
  const calc = (id: number, guard = 0): number => {
    if (m.has(id)) return m.get(id)!
    let n = folderById.value.get(id)?.docCount || 0
    if (guard < 32) for (const c of childrenOf(id)) n += calc(c.id, guard + 1)
    m.set(id, n)
    return n
  }
  folders.value.forEach((f) => calc(f.id))
  return m
})
function folderLabel(id?: number | null): string {
  if (!id) return '根目录'
  const names: string[] = []
  let cur = folderById.value.get(id)
  for (let i = 0; cur && i < 32; i++) {
    names.unshift(cur.name)
    cur = folderById.value.get(cur.parentId || 0)
  }
  return names.length ? names.join(' / ') : '（文件夹已删除）'
}
/** 树平铺成带层级的选项（新建条目、移动时选文件夹用）；exclude 的文件夹连同子孙都不出现 */
function folderTree(exclude = 0): { id: number; name: string; depth: number }[] {
  const out = [{ id: 0, name: '根目录', depth: 0 }]
  const walk = (pid: number, d: number) => {
    for (const f of childrenOf(pid)) {
      if (f.id === exclude) continue
      out.push({ id: f.id, name: f.name, depth: d })
      if (d < 32) walk(f.id, d + 1)
    }
  }
  walk(0, 1)
  return out
}

async function loadFolders() {
  if (!hasFolders.value) {
    folders.value = []
    return
  }
  try {
    folders.value = (await memoryApi.folders(storeId)) || []
  } catch {
    /* 文件夹没加载出来时只是看不到文件夹，条目照常 */
  }
  if (cwd.value && !folderById.value.has(cwd.value)) goFolder(0)
}
function goFolder(id: number) {
  if (id !== cwd.value) {
    cwd.value = id
    selected.value = []
    router.replace({ query: { ...route.query, folder: id ? String(id) : undefined } })
  }
  loadDocs(1)
}

// 新建 / 改名
const folderForm = reactive({ open: false, id: 0, parentId: 0, name: '', saving: false })
function openNewFolder() {
  Object.assign(folderForm, { open: true, id: 0, parentId: cwd.value, name: '', saving: false })
}
function openRenameFolder(f: MemoryFolder) {
  Object.assign(folderForm, { open: true, id: f.id, parentId: f.parentId || 0, name: f.name, saving: false })
}
async function saveFolder() {
  const name = folderForm.name.trim()
  if (!name) return toast.warning('请填写文件夹名称')
  if (/[\\/]/.test(name)) return toast.warning('文件夹名称里不能有 / 或 \\')
  folderForm.saving = true
  try {
    if (folderForm.id) await memoryApi.updateFolder(folderForm.id, { name })
    else await memoryApi.createFolder(storeId, { name, parentId: folderForm.parentId })
    toast.success(folderForm.id ? '已改名，里面条目的库内路径已跟着更新' : `已新建文件夹「${name}」`)
    folderForm.open = false
    await loadFolders()
    if (folderForm.id) loadDocs()
  } catch {
    /* 错误已提示 */
  } finally {
    folderForm.saving = false
  }
}
async function removeFolder(f: MemoryFolder) {
  const docsIn = deepCounts.value.get(f.id) || 0
  const subs = childrenOf(f.id).length
  const parent = folderLabel(f.parentId || 0)
  const inside = docsIn || subs
    ? `里面的${docsIn ? ` ${docsIn} 个条目` : ''}${docsIn && subs ? '和' : ''}${subs ? ` ${subs} 个子文件夹` : ''}会移到上一级「${parent}」，条目不会被删除。`
    : '这是个空文件夹。'
  const ok = await confirm({ title: '删除文件夹', message: `删除文件夹「${f.name}」？${inside}`, danger: true, okText: '删除文件夹' })
  if (!ok) return
  try {
    await memoryApi.deleteFolder(f.id)
    toast.success(docsIn || subs ? `已删除，里面的内容移到了「${parent}」` : '已删除')
    await loadFolders()
    loadDocs()
  } catch {
    /* 错误已提示 */
  }
}

// 移动：条目（单条 / 批量 / 拖放）和文件夹共用一个选择框
const selected = ref<number[]>([])
const pageIds = computed(() => docs.records.map((d) => d.id))
const allOnPage = computed(() => pageIds.value.length > 0 && pageIds.value.every((id) => selected.value.includes(id)))
function toggleAll(v: boolean) {
  selected.value = v ? [...new Set([...selected.value, ...pageIds.value])] : selected.value.filter((id) => !pageIds.value.includes(id))
}
function toggleOne(id: number, v: boolean) {
  selected.value = v ? [...selected.value, id] : selected.value.filter((x) => x !== id)
}
const mover = reactive({ open: false, kind: 'docs' as 'docs' | 'folder', ids: [] as number[], folder: null as MemoryFolder | null, from: 0, target: 0, saving: false })
const moverOptions = computed(() => folderTree(mover.kind === 'folder' && mover.folder ? mover.folder.id : 0))
function openMoveDocs(ids: number[], from: number) {
  if (!ids.length) return
  Object.assign(mover, { open: true, kind: 'docs', ids, folder: null, from, target: from, saving: false })
}
function openMoveFolder(f: MemoryFolder) {
  Object.assign(mover, { open: true, kind: 'folder', ids: [], folder: f, from: f.parentId || 0, target: f.parentId || 0, saving: false })
}
async function doMove() {
  if (mover.target === mover.from) return toast.warning('已经在这个位置了，请选一个别的文件夹')
  mover.saving = true
  try {
    if (mover.kind === 'folder' && mover.folder) {
      await memoryApi.updateFolder(mover.folder.id, { parentId: mover.target })
      toast.success(`已把「${mover.folder.name}」移到「${folderLabel(mover.target)}」`)
    } else {
      await moveDocs(mover.ids, mover.target)
    }
    mover.open = false
    await loadFolders()
    loadDocs()
  } catch {
    /* 错误已提示 */
  } finally {
    mover.saving = false
  }
}
async function moveDocs(ids: number[], target: number) {
  const r = await memoryApi.moveDocs(storeId, ids, target)
  selected.value = selected.value.filter((id) => !ids.includes(id))
  toast.success(`已把 ${r?.moved ?? ids.length} 个条目移到「${folderLabel(target)}」`)
}

// 拖放：把条目拖到文件夹行或面包屑上
const dragOver = ref<number | null>(null)
const DRAG_TYPE = 'application/x-get-memory-docs'
function onDragStart(e: DragEvent, d: MemoryDoc) {
  if (!canWrite.value || !e.dataTransfer) return
  const ids = selected.value.includes(d.id) ? [...selected.value] : [d.id]
  e.dataTransfer.setData(DRAG_TYPE, JSON.stringify(ids))
  e.dataTransfer.setData('text/plain', d.title)
  e.dataTransfer.effectAllowed = 'move'
}
function onDragOverFolder(e: DragEvent, id: number) {
  if (!canWrite.value || !e.dataTransfer?.types.includes(DRAG_TYPE)) return
  e.preventDefault()
  e.dataTransfer.dropEffect = 'move'
  dragOver.value = id
}
async function onDropFolder(e: DragEvent, id: number) {
  dragOver.value = null
  const raw = e.dataTransfer?.getData(DRAG_TYPE)
  if (!raw) return
  e.preventDefault()
  let ids: number[] = []
  try { ids = (JSON.parse(raw) as any[]).map(Number).filter((x) => x > 0) } catch { return }
  if (!ids.length || id === cwd.value) return
  try {
    await moveDocs(ids, id)
    await loadFolders()
    loadDocs()
  } catch {
    /* 错误已提示 */
  }
}

async function loadStore() {
  storeLoading.value = true
  try {
    const list = await memoryApi.stores()
    store.value = (list || []).find((s) => s.id === storeId) || null
  } catch {
    store.value = null
  } finally {
    storeLoading.value = false
  }
}

// ---------------- 列表 ----------------
const filters = reactive({ q: '', category: null as string | null, status: null as string | null, source: null as string | null })
const docs = reactive({ records: [] as MemoryDoc[], total: 0, page: 1, size: 20, loading: false, failed: false })
const categoryOptions = CATEGORIES.map((c) => ({ label: c.label, value: c.value }))
const statusOptions = DOC_STATUSES.map((c) => ({ label: c.label, value: c.value }))
const sourceOptions = DOC_SOURCES.map((c) => ({ label: c.label, value: c.value }))

async function loadDocs(page = docs.page) {
  docs.loading = true
  docs.failed = false
  try {
    // 用户记忆库按文件夹浏览：没有搜索 / 筛选时只看当前文件夹里直接放着的；有搜索 / 筛选时连同所有子文件夹一起找
    const where = hasFolders.value ? { folderId: cwd.value, deep: hasFilter.value } : {}
    const r = await memoryApi.docs(storeId, {
      q: filters.q.trim(), category: filters.category, status: filters.status, source: filters.source, page, size: docs.size, ...where,
    })
    docs.records = r?.records || []
    docs.total = r?.total || 0
    docs.page = page
  } catch {
    docs.failed = true
  } finally {
    docs.loading = false
  }
}
const hasFilter = computed(() => !!(filters.q.trim() || filters.category || filters.status || filters.source))

function scopeLabel(d: MemoryDoc): string {
  if (!d.scopeUserId) return ''
  return d.scopeUserId === auth.user?.id ? '仅自己' : `仅用户 #${d.scopeUserId}`
}
function percent(v: any): string {
  if (v === null || v === undefined || v === '') return '-'
  const n = Number(v)
  return isFinite(n) ? Math.round(n * 100) + '%' : '-'
}
const INDEX_LABEL: Record<string, string> = { indexed: '已索引', pending: '待索引', failed: '索引失败', skipped: '未入库' }
function indexLabel(v: any): string {
  return INDEX_LABEL[v] || v || '-'
}

// ---------------- 新建 / 编辑（用户库） ----------------
const editor = reactive({
  open: false, id: 0, title: '', category: 'term', tags: [] as string[], scope: 'all', content: '', preview: false, saving: false, loading: false,
  folderId: 0, wasFolder: 0,
})
const scopeOptions = [
  { label: '全员', value: 'all', sub: '空间内所有人的问数都会参考' },
  { label: '仅自己', value: 'me', sub: '只在我提问时生效（个人偏好）' },
]

function openCreate() {
  Object.assign(editor, {
    open: true, id: 0, title: '', category: 'term', tags: [], scope: 'all', content: '', preview: false, saving: false, loading: false,
    folderId: cwd.value, wasFolder: cwd.value,
  })
}
async function openEdit(d: MemoryDoc) {
  Object.assign(editor, {
    open: true, id: d.id, title: d.title, category: d.category || 'note', tags: [...(d.tags || [])],
    scope: d.scopeUserId ? 'me' : 'all', content: d.content || '', preview: false, saving: false, loading: d.content === undefined || d.content === null,
    folderId: d.folderId || 0, wasFolder: d.folderId || 0,
  })
  if (editor.loading) {
    try {
      const full = await memoryApi.doc(d.id)
      if (editor.id === d.id) editor.content = full.content || ''
    } catch {
      editor.open = false
    } finally {
      editor.loading = false
    }
  }
}
async function save() {
  if (!editor.title.trim()) return toast.warning('请输入标题')
  if (!editor.content.trim()) return toast.warning('请输入内容')
  editor.saving = true
  const body = {
    title: editor.title.trim(), content: editor.content, category: editor.category, tags: editor.tags,
    scopeUserId: editor.scope === 'me' ? auth.user?.id || 0 : 0,
    ...(editor.id || !hasFolders.value ? {} : { folderId: editor.folderId }),
  }
  try {
    if (editor.id) {
      await memoryApi.updateDoc(editor.id, body)
      // 编辑时换了文件夹：内容保存后再挪过去
      if (hasFolders.value && editor.folderId !== editor.wasFolder) await memoryApi.moveDocs(storeId, [editor.id], editor.folderId)
    } else await memoryApi.createDoc(storeId, body)
    toast.success(editor.id ? '已保存，已重新向量化并同步到大模型记忆库' : '已创建，已向量化并拷贝到大模型记忆库')
    const editedId = editor.id
    editor.open = false
    await Promise.all([loadDocs(editor.id ? docs.page : 1), loadStore(), loadFolders()])
    if (detail.open && detail.doc && detail.doc.id === editedId) await openDetailById(editedId)
  } catch {
    /* 错误已提示 */
  } finally {
    editor.saving = false
  }
}
async function remove(d: MemoryDoc) {
  const ok = await confirm({ title: '删除记忆条目', message: `将删除「${d.title}」，向量索引一并清除；大模型记忆库中未改动过的拷贝会被归档。`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await memoryApi.deleteDoc(d.id)
    toast.success('已删除')
    if (detail.doc?.id === d.id) detail.open = false
    await Promise.all([loadDocs(docs.records.length === 1 && docs.page > 1 ? docs.page - 1 : docs.page), loadStore(), loadFolders()])
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 上传 ----------------
const fileInput = ref<HTMLInputElement | null>(null)
// ---------------- 整库重建索引 ----------------
const reindexing = ref(false)
async function reindexAll() {
  if (reindexing.value || !store.value) return
  const ok = await confirm({
    title: '重建整库索引',
    message: `把「${store.value.name}」的全部条目重新向量化、写进向量库。一般只在更换向量模型、维度或向量库之后需要；条目多时要等一会儿。`,
    okText: '开始重建',
  })
  if (!ok) return
  reindexing.value = true
  try {
    const r = await memoryApi.reindexStore(storeId)
    const parts = [`已索引 ${r?.indexed || 0} 条`]
    if (r?.skipped) parts.push(`未入库 ${r.skipped} 条`)
    if (r?.failed) parts.push(`失败 ${r.failed} 条`)
    const msg = `重建完成：共 ${r?.count || 0} 条，${parts.join('，')}`
    if (r?.failed) toast.warning(msg + '。失败原因见列表里的「索引失败」')
    else toast.success(msg)
    await loadDocs()
    if (detail.open && detail.doc) await openDetailById(detail.doc.id)
  } catch {
    /* 错误已提示 */
  } finally {
    reindexing.value = false
  }
}

const uploading = ref(false)
async function onUpload(e: Event) {
  const input = e.target as HTMLInputElement
  const files = Array.from(input.files || [])
  input.value = ''
  if (!files.length) return
  const big = files.find((f) => f.size > 5 * 1024 * 1024)
  if (big) return toast.warning(`「${big.name}」超过 5MB，无法作为记忆条目`)
  uploading.value = true
  try {
    const r = await memoryApi.upload(storeId, files, hasFolders.value ? cwd.value : 0)
    const n = Array.isArray(r) ? r.length : r?.created ?? r?.docs?.length ?? files.length
    toast.success(`已上传并生成 ${n} 条记忆`)
    await Promise.all([loadDocs(1), loadStore(), loadFolders()])
  } catch {
    /* 错误已提示 */
  } finally {
    uploading.value = false
  }
}

// ---------------- 详情抽屉 ----------------
const detail = reactive({
  open: false, doc: null as MemoryDoc | null, tab: 'content', loading: false, busy: '',
  revisions: [] as MemoryRevision[], revLoading: false, revOpen: {} as Record<number, boolean>,
})

async function openDetailById(id: number) {
  detail.open = true
  detail.loading = true
  detail.revOpen = {}
  try {
    detail.doc = await memoryApi.doc(id)
  } catch {
    detail.open = false
    return
  } finally {
    detail.loading = false
  }
  loadRevisions(id)
}
function openDetail(d: MemoryDoc) {
  detail.doc = { ...d }
  detail.tab = 'content'
  detail.revisions = []
  openDetailById(d.id)
}
async function loadRevisions(id: number) {
  detail.revLoading = true
  try {
    detail.revisions = (await memoryApi.revisions(id)) || []
  } catch {
    detail.revisions = []
  } finally {
    detail.revLoading = false
  }
}
async function reindex() {
  if (!detail.doc) return
  detail.busy = 'reindex'
  try {
    await memoryApi.reindex(detail.doc.id)
    toast.success('已重建索引')
    await Promise.all([openDetailById(detail.doc.id), loadDocs()])
  } catch {
    /* 错误已提示 */
  } finally {
    detail.busy = ''
  }
}
async function toggleArchive() {
  const d = detail.doc
  if (!d) return
  const next = d.status === 'archived' ? 'active' : 'archived'
  if (next === 'archived') {
    const ok = await confirm({ title: '归档记忆条目', message: `归档后「${d.title}」不再参与问数检索，可随时恢复。`, okText: '归档' })
    if (!ok) return
  }
  detail.busy = 'status'
  try {
    await memoryApi.setStatus(d.id, next)
    toast.success(next === 'archived' ? '已归档' : '已恢复生效')
    await Promise.all([openDetailById(d.id), loadDocs(), loadStore()])
  } catch {
    /* 错误已提示 */
  } finally {
    detail.busy = ''
  }
}
async function rollback(rev: MemoryRevision) {
  const d = detail.doc
  if (!d) return
  const ok = await confirm({ title: '回滚到历史版本', message: `将把「${d.title}」的标题与内容恢复为 v${rev.version}，并生成一个新版本。`, okText: '回滚' })
  if (!ok) return
  detail.busy = 'rollback'
  try {
    await memoryApi.rollback(d.id, rev.version)
    toast.success(`已回滚到 v${rev.version}`)
    detail.tab = 'content'
    await Promise.all([openDetailById(d.id), loadDocs()])
  } catch {
    /* 错误已提示 */
  } finally {
    detail.busy = ''
  }
}
function editFromDetail() {
  const d = detail.doc
  if (!d) return
  detail.open = false
  openEdit(d)
}

onMounted(async () => {
  await loadStore()
  if (!store.value) return
  cwd.value = hasFolders.value ? Math.max(0, Number(route.query.folder) || 0) : 0
  await loadFolders()
  loadDocs(1)
  const q = Number(route.query.doc)
  if (q > 0) openDetailById(q)
})
</script>

<template>
  <div class="page">
    <div v-if="storeLoading" class="card card-pad"><div class="skeleton" style="height: 60px" /></div>
    <Empty v-else-if="!store" title="记忆库不存在" description="它可能已被删除，或不属于当前空间。">
      <button class="btn" @click="router.push('/memory')"><ArrowLeft /> 返回记忆库</button>
    </Empty>

    <template v-else>
      <div class="page-head">
        <div style="min-width: 0">
          <h1 class="page-title">
            <button class="icon-btn bordered" title="返回记忆库列表" @click="router.push('/memory')"><ArrowLeft /></button>
            <span class="ellipsis">{{ store.name }}</span>
            <span class="tag" :class="isLlm ? 'tag-purple' : 'tag-blue'">{{ isLlm ? '大模型记忆库' : '用户记忆库' }}</span>
            <span v-if="store.isDefault" class="tag">默认</span>
          </h1>
          <p class="page-sub">{{ store.description || '暂无描述' }}</p>
        </div>
        <div v-if="canEdit" class="page-actions">
          <button v-if="canWrite" class="btn" title="建一个文件夹来归类存放条目，可以多层" @click="openNewFolder"><FolderPlus /> 新建文件夹</button>
          <button class="btn" :disabled="reindexing" title="把这个库的全部条目重新向量化。更换向量模型、维度或向量库之后用" @click="reindexAll">
            <LoaderCircle v-if="reindexing" class="spin" /><RefreshCw v-else /> {{ reindexing ? '重建中…' : '重建索引' }}
          </button>
          <input v-if="canWrite" ref="fileInput" type="file" multiple accept=".md,.txt,.csv,.xlsx,.xls,.json,.sql" hidden @change="onUpload" />
          <button v-if="canWrite" class="btn" :disabled="uploading" title="支持 .md / .txt / .csv / .xlsx / .xls / .json / .sql，每个文件生成一条记忆" @click="fileInput?.click()">
            <LoaderCircle v-if="uploading" class="spin" /><Upload v-else /> 上传文件
          </button>
          <button v-if="canWrite" class="btn btn-primary" @click="openCreate"><Plus /> 新建条目</button>
        </div>
      </div>

      <div v-if="isLlm" class="notice notice-info">
        <Info />
        <span>只读：只有记忆 Agent 能写入，可在此查看版本、回滚或归档。拷贝自用户记忆库的条目会随用户库更新；「候选」条目是 RSI 正在验证的改动，评测分数提升才会转为「生效」。</span>
      </div>

      <div class="toolbar">
        <SearchInput v-model="filters.q" placeholder="搜索标题或内容" width="240px" @search="loadDocs(1)" />
        <div style="width: 140px"><Select v-model="filters.category" :options="categoryOptions" placeholder="全部分类" clearable size="sm" @change="loadDocs(1)" /></div>
        <div style="width: 120px"><Select v-model="filters.status" :options="statusOptions" placeholder="全部状态" clearable size="sm" @change="loadDocs(1)" /></div>
        <div style="width: 130px"><Select v-model="filters.source" :options="sourceOptions" placeholder="全部来源" clearable size="sm" @change="loadDocs(1)" /></div>
        <span class="spacer" />
        <button class="btn btn-sm" :disabled="docs.loading" @click="loadDocs()"><RefreshCw :class="{ spin: docs.loading }" /> 刷新</button>
      </div>

      <nav v-if="hasFolders" class="crumbs" aria-label="当前位置">
        <button
          type="button" class="crumb" :class="{ cur: !cwd, over: dragOver === 0 }" :aria-current="!cwd ? 'location' : undefined"
          @click="goFolder(0)" @dragover="onDragOverFolder($event, 0)" @dragleave="dragOver = null" @drop="onDropFolder($event, 0)"
        ><Home /> 全部条目</button>
        <template v-for="(c, i) in crumbs" :key="c.id">
          <ChevronRight class="crumb-sep" aria-hidden="true" />
          <button
            type="button" class="crumb" :class="{ cur: i === crumbs.length - 1, over: dragOver === c.id }" :aria-current="i === crumbs.length - 1 ? 'location' : undefined"
            @click="goFolder(c.id)" @dragover="onDragOverFolder($event, c.id)" @dragleave="dragOver = null" @drop="onDropFolder($event, c.id)"
          ><FolderOpen v-if="i === crumbs.length - 1" /><Folder v-else /><span class="ellipsis">{{ c.name }}</span></button>
        </template>
        <span v-if="hasFilter" class="small muted">· 搜索范围：{{ cwd ? '这个文件夹和它的子文件夹' : '整个库' }}</span>
        <span class="spacer" />
        <template v-if="canWrite && selected.length">
          <span class="small" aria-live="polite">已选 {{ selected.length }} 条</span>
          <button class="btn btn-sm" @click="openMoveDocs([...selected], hasFilter ? -1 : cwd)"><FolderInput /> 移动到…</button>
          <button class="btn btn-sm btn-ghost" @click="selected = []">取消选择</button>
        </template>
      </nav>

      <div class="table-wrap" :class="{ dim: docs.loading && docs.records.length }">
        <table class="table">
          <thead>
            <tr>
              <th v-if="canPick" class="pick-col">
                <input type="checkbox" :checked="allOnPage" :disabled="!docs.records.length" aria-label="全选本页条目" @change="toggleAll(($event.target as HTMLInputElement).checked)" />
              </th>
              <th>标题</th>
              <th>分类</th>
              <th>来源</th>
              <th>状态</th>
              <th>版本</th>
              <th v-if="isLlm" class="num">置信度</th>
              <th>索引</th>
              <th class="num">命中</th>
              <th>更新</th>
              <th class="actions">操作</th>
            </tr>
          </thead>
          <tbody>
            <template v-if="showFolderRows">
              <tr
                v-for="f in subFolders" :key="'folder-' + f.id" class="clickable folder-row" :class="{ over: dragOver === f.id }"
                tabindex="0" :aria-label="'打开文件夹 ' + f.name" @keydown.enter.self="goFolder(f.id)"
                @click="goFolder(f.id)" @dragover="onDragOverFolder($event, f.id)" @dragleave="dragOver = null" @drop="onDropFolder($event, f.id)"
              >
                <td v-if="canPick" class="pick-col" />
                <td style="max-width: 360px">
                  <div class="row" style="min-width: 0"><Folder class="folder-ic" /><span class="cell-main ellipsis">{{ f.name }}</span></div>
                </td>
                <td :colspan="colCount - (canPick ? 3 : 2)" class="small muted">
                  {{ deepCounts.get(f.id) || 0 }} 个条目<template v-if="childrenOf(f.id).length"> · {{ childrenOf(f.id).length }} 个子文件夹</template>
                </td>
                <td class="actions">
                  <template v-if="canWrite">
                    <button class="icon-btn" title="改名" @click.stop="openRenameFolder(f)"><Pencil /></button>
                    <button class="icon-btn" title="移动到…" @click.stop="openMoveFolder(f)"><FolderInput /></button>
                    <button class="icon-btn danger" title="删除文件夹" @click.stop="removeFolder(f)"><Trash2 /></button>
                  </template>
                </td>
              </tr>
            </template>
            <tr
              v-for="d in docs.records" :key="d.id" class="clickable" :class="{ picked: selected.includes(d.id) }" :draggable="canPick"
              @dragstart="onDragStart($event, d)" @dragend="dragOver = null" @click="openDetail(d)"
            >
              <td v-if="canPick" class="pick-col" @click.stop>
                <input type="checkbox" :checked="selected.includes(d.id)" :aria-label="'选择 ' + d.title" @change="toggleOne(d.id, ($event.target as HTMLInputElement).checked)" />
              </td>
              <td style="max-width: 360px">
                <div class="row" style="min-width: 0">
                  <span class="cell-main ellipsis">{{ d.title }}</span>
                  <span v-if="scopeLabel(d)" class="tag tag-green">{{ scopeLabel(d) }}</span>
                </div>
                <div v-if="!hasFolders" class="cell-sub ellipsis">{{ d.path }}</div>
                <div v-else-if="hasFilter" class="cell-sub ellipsis">位置：{{ folderLabel(d.folderId) }}</div>
              </td>
              <td><span class="tag" :class="categoryOf(d.category).tag">{{ categoryOf(d.category).label }}</span></td>
              <td><span class="tag" :class="docSourceOf(d.source).tag">{{ docSourceOf(d.source).label }}</span></td>
              <td><span class="tag" :class="docStatusOf(d.status).tag">{{ docStatusOf(d.status).label }}</span></td>
              <td><span class="tag tag-mono">v{{ d.version }}</span></td>
              <td v-if="isLlm" class="num">{{ percent(d.confidence) }}</td>
              <td class="nowrap">
                <span v-if="d.indexStatus === 'failed'" class="tag tag-red" :title="d.indexError || ''">索引失败</span>
                <span v-else-if="d.indexStatus === 'pending'" class="tag">待索引</span>
                <span v-else-if="d.indexStatus === 'skipped'" class="faint small">未入库</span>
                <span v-else class="small">{{ d.chunkCount ?? 0 }} 块</span>
              </td>
              <td class="num">{{ d.hitCount ?? 0 }}</td>
              <td class="nowrap small">
                <div>{{ d.updatedBy || '-' }}</div>
                <div class="faint tiny">{{ ago(d.updatedAt) }}</div>
              </td>
              <td class="actions">
                <button class="icon-btn" title="查看" @click.stop="openDetail(d)"><Eye /></button>
                <template v-if="canWrite">
                  <button class="icon-btn" title="编辑" @click.stop="openEdit(d)"><Pencil /></button>
                  <button class="icon-btn" title="移动到…" @click.stop="openMoveDocs([d.id], d.folderId || 0)"><FolderInput /></button>
                  <button class="icon-btn danger" title="删除" @click.stop="remove(d)"><Trash2 /></button>
                </template>
              </td>
            </tr>
            <tr v-if="!docs.records.length && !showFolderRows">
              <td :colspan="colCount">
                <div v-if="docs.loading" class="skeleton" style="height: 18px; margin: 12px 0" />
                <Empty v-else-if="docs.failed" title="加载失败"><button class="btn" @click="loadDocs()"><RefreshCw /> 重试</button></Empty>
                <Empty v-else-if="hasFilter" title="没有符合条件的条目" description="换个关键词或清空筛选条件试试。" />
                <Empty v-else-if="cwd" title="这个文件夹还是空的" description="在这里新建或上传的条目会放进这个文件夹；也可以把别处的条目拖到上面的路径里，或用「移动到…」挪过来。">
                  <button v-if="canWrite" class="btn btn-primary" @click="openCreate"><Plus /> 新建条目</button>
                </Empty>
                <Empty
                  v-else
                  :title="isLlm ? '大模型记忆库还是空的' : '还没有记忆条目'"
                  :description="isLlm ? '在用户记忆库里录入知识后会自动拷贝过来；问数成功后记忆 Agent 也会把反思沉淀到这里。' : '录入业务术语、指标口径、SQL 范式等知识，问数时会和大模型记忆库一起被检索。'"
                >
                  <button v-if="canWrite" class="btn btn-primary" @click="openCreate"><Plus /> 新建条目</button>
                </Empty>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <Pagination v-if="docs.total > 0" :page="docs.page" :size="docs.size" :total="docs.total" @change="loadDocs" />
    </template>

    <!-- 新建 / 编辑 -->
    <Modal :open="editor.open" :title="editor.id ? '编辑记忆条目' : '新建记忆条目'" subtitle="保存后自动切块、向量化写入 Milvus，并拷贝到大模型记忆库。" width="780px" @close="editor.open = false">
      <div v-if="editor.loading" class="skeleton" style="height: 240px" />
      <template v-else>
        <div class="field">
          <label for="md-title">标题 <span class="req">*</span></label>
          <input id="md-title" v-model="editor.title" class="input" maxlength="250" placeholder="一句话说明这条知识，例如：咨询工单量的统计口径" />
        </div>
        <div class="form-row">
          <div class="field">
            <label>分类</label>
            <Select v-model="editor.category" :options="categoryOptions" />
            <span class="hint">{{ categoryOf(editor.category).hint }}</span>
          </div>
          <div class="field">
            <label>适用范围</label>
            <Select v-model="editor.scope" :options="scopeOptions" />
          </div>
        </div>
        <div class="field">
          <label>标签</label>
          <TagsInput v-model="editor.tags" placeholder="输入后回车添加，例如：客服域、工单" />
        </div>
        <div v-if="hasFolders" class="field">
          <label for="md-folder">文件夹</label>
          <select id="md-folder" v-model.number="editor.folderId" class="select-native">
            <option v-for="o in folderTree()" :key="o.id" :value="o.id">{{ '　'.repeat(o.depth) + o.name }}</option>
          </select>
        </div>
        <div class="field" style="margin-bottom: 0">
          <div class="row">
            <label for="md-content" class="label">内容（Markdown）<span class="req">*</span></label>
            <span class="spacer" />
            <div class="segmented">
              <button type="button" :class="{ active: !editor.preview }" @click="editor.preview = false">编辑</button>
              <button type="button" :class="{ active: editor.preview }" @click="editor.preview = true">预览</button>
            </div>
          </div>
          <div v-if="editor.preview" class="preview"><MarkdownView :source="editor.content || '*（空）*'" compact /></div>
          <textarea v-else id="md-content" v-model="editor.content" class="textarea mono" rows="14" :placeholder="categoryOf(editor.category).hint" />
        </div>
      </template>
      <template #footer>
        <button class="btn" @click="editor.open = false">取消</button>
        <button class="btn btn-primary" :disabled="editor.saving || editor.loading" @click="save"><LoaderCircle v-if="editor.saving" class="spin" />保存</button>
      </template>
    </Modal>

    <!-- 详情 -->
    <Drawer :open="detail.open" :title="detail.doc?.title || '记忆条目'" :subtitle="detail.doc?.path" width="760px" @close="detail.open = false">
      <div v-if="detail.loading && !detail.doc?.content" class="skeleton" style="height: 200px" />
      <template v-if="detail.doc">
        <div class="row wrap" style="margin-bottom: 12px">
          <span class="tag" :class="categoryOf(detail.doc.category).tag">{{ categoryOf(detail.doc.category).label }}</span>
          <span class="tag" :class="docSourceOf(detail.doc.source).tag">{{ docSourceOf(detail.doc.source).label }}</span>
          <span class="tag" :class="docStatusOf(detail.doc.status).tag">{{ docStatusOf(detail.doc.status).label }}</span>
          <span class="tag tag-mono">v{{ detail.doc.version }}</span>
          <span v-if="scopeLabel(detail.doc)" class="tag tag-green">{{ scopeLabel(detail.doc) }}</span>
          <span v-for="t in detail.doc.tags || []" :key="t" class="tag tag-outline">{{ t }}</span>
        </div>

        <dl class="meta">
          <div v-if="hasFolders"><dt>文件夹</dt><dd class="ellipsis">{{ folderLabel(detail.doc.folderId) }}</dd></div>
          <div><dt>库内路径</dt><dd class="mono ellipsis">{{ detail.doc.path }} <button class="icon-btn sm" title="复制路径" @click="copyText(detail.doc.path)"><Copy /></button></dd></div>
          <div><dt>大小</dt><dd>{{ bytes(detail.doc.size) }}</dd></div>
          <div>
            <dt>向量索引</dt>
            <dd>
              {{ detail.doc.chunkCount ?? 0 }} 块 ·
              <span :class="{ 'danger-text': detail.doc.indexStatus === 'failed' }">{{ indexLabel(detail.doc.indexStatus) }}</span>
            </dd>
          </div>
          <div><dt>命中次数</dt><dd>{{ detail.doc.hitCount ?? 0 }}<span v-if="detail.doc.lastHitAt" class="faint"> · 最近 {{ ago(detail.doc.lastHitAt) }}</span></dd></div>
          <div v-if="isLlm"><dt>置信度</dt><dd>{{ percent(detail.doc.confidence) }}</dd></div>
          <div v-if="detail.doc.originDocId"><dt>拷贝自</dt><dd>用户记忆库条目 #{{ detail.doc.originDocId }}<span v-if="detail.doc.originVersion"> · v{{ detail.doc.originVersion }}</span></dd></div>
          <div><dt>更新</dt><dd>{{ detail.doc.updatedBy || '-' }} · {{ fmtTime(detail.doc.updatedAt) }}</dd></div>
          <div><dt>创建</dt><dd>{{ fmtTime(detail.doc.createdAt) }}</dd></div>
        </dl>
        <div v-if="detail.doc.indexError" class="notice notice-danger">{{ detail.doc.indexError }}</div>

        <div v-if="canEdit" class="row wrap" style="margin-bottom: 14px">
          <button class="btn btn-sm" :disabled="!!detail.busy" @click="reindex">
            <LoaderCircle v-if="detail.busy === 'reindex'" class="spin" /><RefreshCw v-else /> 重建索引
          </button>
          <template v-if="isLlm">
            <button v-if="detail.doc.status === 'active'" class="btn btn-sm" :disabled="!!detail.busy" @click="toggleArchive"><Archive /> 归档</button>
            <button v-else-if="detail.doc.status === 'archived'" class="btn btn-sm" :disabled="!!detail.busy" @click="toggleArchive"><ArchiveRestore /> 恢复生效</button>
          </template>
          <template v-else>
            <button class="btn btn-sm" @click="editFromDetail"><Pencil /> 编辑</button>
            <button class="btn btn-sm btn-danger-ghost" @click="remove(detail.doc)"><Trash2 /> 删除</button>
          </template>
        </div>

        <div class="tabs">
          <button :class="{ active: detail.tab === 'content' }" @click="detail.tab = 'content'">内容</button>
          <button :class="{ active: detail.tab === 'revisions' }" @click="detail.tab = 'revisions'">版本记录 <span class="count">{{ detail.revisions.length }}</span></button>
        </div>

        <div v-if="detail.tab === 'content'" class="content-box">
          <MarkdownView v-if="detail.doc.content" :source="detail.doc.content" compact />
          <div v-else-if="detail.loading" class="skeleton" style="height: 120px" />
          <div v-else class="faint small">（内容为空）</div>
        </div>

        <div v-else>
          <div v-if="detail.revLoading" class="skeleton" style="height: 80px" />
          <Empty v-else-if="!detail.revisions.length" title="还没有版本记录" />
          <ol v-else class="timeline">
            <li v-for="rev in detail.revisions" :key="rev.id">
              <div class="row wrap">
                <span class="tag tag-mono">v{{ rev.version }}</span>
                <span class="tag" :class="changeTypeOf(rev.changeType).tag">{{ changeTypeOf(rev.changeType).label }}</span>
                <span class="small bold">{{ rev.operator || '-' }}</span>
                <span class="tiny faint">{{ fmtTime(rev.createdAt) }}</span>
                <span v-if="rev.version === detail.doc.version" class="tag tag-green">当前</span>
                <span class="spacer" />
                <button class="btn btn-sm btn-ghost" :aria-expanded="!!detail.revOpen[rev.id]" @click="detail.revOpen[rev.id] = !detail.revOpen[rev.id]">
                  <ChevronDown v-if="detail.revOpen[rev.id]" /><ChevronRight v-else /> {{ detail.revOpen[rev.id] ? '收起' : '查看内容' }}
                </button>
                <button
                  v-if="canEdit && rev.version !== detail.doc.version && rev.changeType !== 'delete'"
                  class="btn btn-sm" :disabled="!!detail.busy" @click="rollback(rev)"
                ><RotateCcw /> 回滚到此版本</button>
              </div>
              <div v-if="rev.reason" class="small muted" style="margin-top: 4px">{{ rev.reason }}</div>
              <div v-if="rev.sourceRef" class="tiny faint" style="margin-top: 2px">来源：<span class="code-inline">{{ rev.sourceRef }}</span></div>
              <div v-if="detail.revOpen[rev.id]" class="content-box" style="margin-top: 8px">
                <div v-if="rev.title && rev.title !== detail.doc.title" class="small bold" style="margin-bottom: 6px">{{ rev.title }}</div>
                <MarkdownView v-if="rev.content" :source="rev.content" compact />
                <div v-else class="faint small">（内容为空）</div>
              </div>
            </li>
          </ol>
        </div>
      </template>
    </Drawer>

    <!-- 新建 / 改名文件夹 -->
    <Modal
      :open="folderForm.open" :title="folderForm.id ? '文件夹改名' : '新建文件夹'" width="440px"
      :subtitle="folderForm.id ? '改名后，里面条目的库内路径会跟着变，内容和版本不变。' : '建在：' + folderLabel(folderForm.parentId)" @close="folderForm.open = false"
    >
      <form @submit.prevent="saveFolder">
        <div class="field" style="margin-bottom: 0">
          <label for="mf-name">名称 <span class="req">*</span></label>
          <input id="mf-name" v-model="folderForm.name" class="input" maxlength="64" placeholder="例如：客服域、指标口径" />
        </div>
      </form>
      <template #footer>
        <button class="btn" @click="folderForm.open = false">取消</button>
        <button class="btn btn-primary" :disabled="folderForm.saving" @click="saveFolder"><LoaderCircle v-if="folderForm.saving" class="spin" />{{ folderForm.id ? '保存' : '新建' }}</button>
      </template>
    </Modal>

    <!-- 移动到… -->
    <Modal
      :open="mover.open" width="460px" subtitle="选一个目标文件夹。内容和版本不变，库内路径跟着变。"
      :title="mover.kind === 'folder' ? '移动文件夹「' + (mover.folder?.name || '') + '」' : '移动 ' + mover.ids.length + ' 个条目'" @close="mover.open = false"
    >
      <div class="tree" role="radiogroup" aria-label="目标文件夹">
        <button
          v-for="o in moverOptions" :key="o.id" type="button" class="tree-item" :class="{ on: mover.target === o.id }" :style="{ paddingLeft: 10 + o.depth * 18 + 'px' }"
          role="radio" :aria-checked="mover.target === o.id" @click="mover.target = o.id"
        >
          <Home v-if="!o.id" /><FolderOpen v-else-if="mover.target === o.id" /><Folder v-else />
          <span class="ellipsis">{{ o.name }}</span>
          <span v-if="o.id === mover.from" class="tag" style="margin-left: auto">当前位置</span>
        </button>
      </div>
      <template #footer>
        <button class="btn" @click="mover.open = false">取消</button>
        <button class="btn btn-primary" :disabled="mover.saving || mover.target === mover.from" @click="doMove"><LoaderCircle v-if="mover.saving" class="spin" />移动到这里</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.dim { opacity: .55; transition: opacity .15s; }
.crumbs { display: flex; align-items: center; gap: 2px; margin: -4px 0 10px; min-width: 0; flex-wrap: wrap; min-height: 30px; }
.crumb { display: inline-flex; align-items: center; gap: 6px; max-width: 260px; border: 1px dashed transparent; background: none; padding: 4px 8px; border-radius: var(--radius-sm); cursor: pointer; color: var(--text-3); font-family: inherit; font-size: var(--fs); }
.crumb svg { width: 15px; height: 15px; flex-shrink: 0; }
.crumb:hover { background: var(--bg-hover); color: var(--text); }
.crumb.cur { color: var(--text); font-weight: 650; }
.crumb.cur svg { color: var(--primary-text); }
.crumb:focus-visible { outline: none; box-shadow: var(--ring); }
.crumb.over { background: var(--primary-soft); border-color: var(--primary); color: var(--primary-text); }
.crumb-sep { width: 14px; height: 14px; color: var(--text-3); flex-shrink: 0; }
.folder-ic { width: 16px; height: 16px; color: var(--primary-text); flex-shrink: 0; }
.folder-row.over td { background: var(--primary-soft); }
.pick-col { width: 36px; }
tr.picked td { background: var(--primary-soft); }
.tree { display: flex; flex-direction: column; gap: 2px; max-height: 50vh; overflow: auto; border: 1px solid var(--border); border-radius: var(--radius-md); padding: 4px; }
.tree-item { display: flex; align-items: center; gap: 8px; width: 100%; text-align: left; border: none; background: none; padding: 7px 10px; border-radius: var(--radius-sm); cursor: pointer; color: var(--text); font-family: inherit; font-size: var(--fs); min-width: 0; }
.tree-item svg { width: 15px; height: 15px; flex-shrink: 0; color: var(--text-3); }
.tree-item:hover { background: var(--bg-hover); }
.tree-item.on { background: var(--primary-soft); color: var(--primary-text); font-weight: 600; }
.tree-item.on svg { color: var(--primary-text); }
.tree-item:focus-visible { outline: none; box-shadow: var(--ring); }
.preview { min-height: 280px; max-height: 420px; overflow: auto; padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-muted); }
.meta { display: grid; grid-template-columns: 1fr 1fr; gap: 8px 18px; margin: 0 0 14px; }
.meta > div { min-width: 0; }
.meta dt { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.meta dd { margin: 0; font-size: var(--fs); display: flex; align-items: center; gap: 4px; min-width: 0; }
.meta dd.mono { font-family: var(--mono); font-size: calc(var(--fs) - 1px); }
.content-box { padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--bg-muted); overflow: auto; }
.timeline { list-style: none; margin: 0; padding: 0 0 0 14px; border-left: 2px solid var(--divider); display: flex; flex-direction: column; gap: 16px; }
.timeline li { position: relative; padding-left: 10px; }
.timeline li::before { content: ""; position: absolute; left: -20px; top: 6px; width: 10px; height: 10px; border-radius: 50%; background: var(--bg-elev); border: 2px solid var(--primary); }
@media (max-width: 760px) {
  .meta { grid-template-columns: 1fr; }
}
</style>
