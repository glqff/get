<script setup lang="ts">
/** 文件中心：上传的文件与问数产物（CSV 明细、总结等），支持下载、文本/CSV 预览、删除。 */
import { computed, onMounted, reactive, ref } from 'vue'
import { Download, Eye, FileSpreadsheet, FileText, LoaderCircle, RefreshCw, Trash2, Upload } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import { FILE_CATEGORY, FILE_SOURCE, fileApi, previewable, type FileInfo } from '@/api/file'
import Modal from '@/components/ui/Modal.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Pagination from '@/components/ui/Pagination.vue'
import Empty from '@/components/ui/Empty.vue'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import DataTable from '@/components/chart/DataTable.vue'
import { confirm, toast } from '@/components/ui/toast'
import { bytes, fmtTime } from '@/utils/format'

const auth = useAuth()
const canEdit = computed(() => auth.can('file:edit'))

const TABS = [
  { value: '', label: '全部' },
  { value: 'upload', label: '上传文件' },
  { value: 'artifact', label: '问数产物' },
]
const PREVIEW_ROWS = 200
const MAX_UPLOAD = 100 * 1024 * 1024

const category = ref('')
const q = ref('')
const list = reactive({ records: [] as FileInfo[], total: 0, page: 1, size: 20, loading: false, failed: false })

async function load(page = list.page) {
  list.loading = true
  list.failed = false
  try {
    const r = await fileApi.list({ category: category.value, q: q.value.trim(), page, size: list.size })
    list.records = r?.records || []
    list.total = r?.total || 0
    list.page = page
  } catch {
    list.failed = true
  } finally {
    list.loading = false
  }
}
function switchTab(v: string) {
  if (category.value === v) return
  category.value = v
  load(1)
}

const categoryOf = (v: string) => FILE_CATEGORY[v] || { label: v || '-', tag: '' }
function ext(f: FileInfo): string {
  const n = f.fileName || f.name || ''
  const i = n.lastIndexOf('.')
  return i >= 0 ? n.slice(i + 1).toLowerCase() : ''
}
const isSheet = (f: FileInfo) => ['csv', 'xlsx', 'xls'].includes(ext(f))
function uploaderOf(f: FileInfo): string {
  return f.uploader?.displayName || f.uploader?.username || (f.uploaderId ? '用户 #' + f.uploaderId : '-')
}

// ---------------- 上传 ----------------
const fileInput = ref<HTMLInputElement | null>(null)
const uploading = ref(false)
async function onUpload(e: Event) {
  const input = e.target as HTMLInputElement
  const files = Array.from(input.files || [])
  input.value = ''
  if (!files.length) return
  const big = files.find((f) => f.size > MAX_UPLOAD)
  if (big) return toast.warning(`「${big.name}」超过 100MB 限制`)
  uploading.value = true
  let ok = 0
  try {
    for (const f of files) {
      try {
        await fileApi.upload(f)
        ok++
      } catch {
        /* 单个文件失败不影响其余，错误已提示 */
      }
    }
    if (ok) toast.success(`已上传 ${ok} 个文件`)
    category.value = category.value === 'artifact' ? '' : category.value
    await load(1)
  } finally {
    uploading.value = false
  }
}

async function remove(f: FileInfo) {
  const ok = await confirm({ title: '删除文件', message: `将删除「${f.name}」及其物理文件，无法恢复。${f.category === 'artifact' ? '对应问数回合里的 CSV 下载链接会失效。' : ''}`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await fileApi.remove(f.id)
    toast.success('已删除')
    await load(list.records.length === 1 && list.page > 1 ? list.page - 1 : list.page)
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 预览 ----------------
const preview = reactive({
  open: false, file: null as FileInfo | null, loading: false, kind: 'text' as 'text' | 'csv' | 'md',
  content: '', columns: [] as string[], rows: [] as string[][], more: false,
})

/** 简单 CSV 解析（支持引号、转义引号、CRLF、BOM），只取前 limit 行数据 */
function parseCsv(text: string, limit: number): { columns: string[]; rows: string[][]; more: boolean } {
  const out: string[][] = []
  let row: string[] = []
  let cell = ''
  let inQuote = false
  let more = false
  let i = text.charCodeAt(0) === 0xfeff ? 1 : 0
  for (; i < text.length; i++) {
    const ch = text[i]
    if (inQuote) {
      if (ch === '"') {
        if (text[i + 1] === '"') { cell += '"'; i++ } else inQuote = false
      } else cell += ch
    } else if (ch === '"') inQuote = true
    else if (ch === ',') { row.push(cell); cell = '' }
    else if (ch === '\n' || ch === '\r') {
      if (ch === '\r' && text[i + 1] === '\n') i++
      row.push(cell)
      cell = ''
      if (row.length > 1 || row[0] !== '') out.push(row)
      row = []
      if (out.length > limit + 1) { more = true; break }
    } else cell += ch
  }
  if (!more && (cell !== '' || row.length)) {
    row.push(cell)
    out.push(row)
  }
  const columns = (out.shift() || []).map((c, idx) => c || `列${idx + 1}`)
  if (out.length > limit) more = true
  const rows = out.slice(0, limit).map((r) => {
    const padded = r.slice(0, columns.length)
    while (padded.length < columns.length) padded.push('')
    return padded
  })
  return { columns, rows, more }
}

async function openPreview(f: FileInfo) {
  Object.assign(preview, { open: true, file: f, loading: true, kind: 'text', content: '', columns: [], rows: [], more: false })
  try {
    const r = await fileApi.text(f.id)
    if (preview.file?.id !== f.id) return
    const content = r?.content || ''
    const e = ext(f)
    if (e === 'csv') {
      const t = parseCsv(content, PREVIEW_ROWS)
      Object.assign(preview, { kind: 'csv', columns: t.columns, rows: t.rows, more: t.more })
    } else if (e === 'md') {
      Object.assign(preview, { kind: 'md', content })
    } else if (e === 'json') {
      let pretty = content
      try { pretty = JSON.stringify(JSON.parse(content), null, 2) } catch { /* 保持原样 */ }
      Object.assign(preview, { kind: 'text', content: pretty })
    } else {
      Object.assign(preview, { kind: 'text', content })
    }
  } catch {
    preview.open = false
  } finally {
    preview.loading = false
  }
}

onMounted(() => load(1))
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">文件中心</h1>
        <p class="page-sub">上传的文件和问数产生的文件都在这里：明细查询的完整 CSV、上下文总结等产物会自动登记，并关联到对应会话。</p>
      </div>
      <div v-if="canEdit" class="page-actions">
        <input ref="fileInput" type="file" multiple hidden @change="onUpload" />
        <button class="btn btn-primary" :disabled="uploading" @click="fileInput?.click()">
          <LoaderCircle v-if="uploading" class="spin" /><Upload v-else /> 上传文件
        </button>
      </div>
    </div>

    <div class="toolbar">
      <div class="segmented" role="tablist" aria-label="文件分类">
        <button v-for="t in TABS" :key="t.value" :class="{ active: category === t.value }" role="tab" :aria-selected="category === t.value" @click="switchTab(t.value)">{{ t.label }}</button>
      </div>
      <SearchInput v-model="q" placeholder="搜索文件名" width="240px" @search="load(1)" />
      <span class="spacer" />
      <button class="btn btn-sm" :disabled="list.loading" @click="load()"><RefreshCw :class="{ spin: list.loading }" /> 刷新</button>
    </div>

    <div class="table-wrap" :class="{ dim: list.loading && list.records.length }">
      <table class="table">
        <thead>
          <tr>
            <th>名称</th>
            <th>类型</th>
            <th class="num">大小</th>
            <th>来源</th>
            <th>会话</th>
            <th>上传人</th>
            <th>时间</th>
            <th class="actions">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="f in list.records" :key="f.id">
            <td style="max-width: 380px">
              <div class="row" style="min-width: 0">
                <component :is="isSheet(f) ? FileSpreadsheet : FileText" class="f-ico" aria-hidden="true" />
                <div style="min-width: 0">
                  <div class="cell-main ellipsis" :title="f.name">{{ f.name }}</div>
                  <div v-if="f.fileName && f.fileName !== f.name" class="cell-sub ellipsis">{{ f.fileName }}</div>
                </div>
              </div>
            </td>
            <td class="nowrap">
              <span class="tag" :class="categoryOf(f.category).tag">{{ categoryOf(f.category).label }}</span>
              <span v-if="ext(f)" class="tag tag-mono" style="margin-left: 4px">{{ ext(f) }}</span>
              <span v-if="f.metadata?.rows" class="tiny faint" style="margin-left: 6px">{{ f.metadata.rows }} 行</span>
            </td>
            <td class="num">{{ bytes(f.size) }}</td>
            <td class="small">{{ FILE_SOURCE[f.source || ''] || f.source || '-' }}</td>
            <td>
              <RouterLink v-if="f.sessionId" :to="'/chat/' + f.sessionId" class="small">查看会话</RouterLink>
              <span v-else class="faint">—</span>
            </td>
            <td class="small">{{ uploaderOf(f) }}</td>
            <td class="nowrap small">{{ fmtTime(f.createdAt) }}</td>
            <td class="actions">
              <a class="icon-btn" :href="fileApi.downloadUrl(f.id)" :download="f.fileName || f.name" title="下载"><Download /></a>
              <button v-if="previewable(f)" class="icon-btn" title="预览" @click="openPreview(f)"><Eye /></button>
              <button v-if="canEdit" class="icon-btn danger" title="删除" @click="remove(f)"><Trash2 /></button>
            </td>
          </tr>
          <tr v-if="!list.records.length">
            <td colspan="8">
              <div v-if="list.loading" class="skeleton" style="height: 18px; margin: 12px 0" />
              <Empty v-else-if="list.failed" title="文件列表加载失败"><button class="btn" @click="load()"><RefreshCw /> 重试</button></Empty>
              <Empty v-else-if="q.trim()" title="没有匹配的文件" description="换个关键词试试。" />
              <Empty
                v-else :icon="FileText"
                :title="category === 'artifact' ? '还没有问数产物' : '还没有文件'"
                :description="category === 'artifact' ? '在智能问数里查询明细后，完整结果的 CSV 会出现在这里。' : '可以上传文档；问数产生的 CSV 也会自动登记到这里。'"
              />
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    <Pagination v-if="list.total > 0" :page="list.page" :size="list.size" :total="list.total" @change="load" />

    <Modal :open="preview.open" :title="preview.file?.name || '预览'" :subtitle="preview.file ? bytes(preview.file.size) + ' · ' + fmtTime(preview.file.createdAt) : ''" width="960px" @close="preview.open = false">
      <div v-if="preview.loading" class="skeleton" style="height: 260px" />
      <template v-else-if="preview.kind === 'csv'">
        <div class="row small muted" style="margin-bottom: 8px">
          <span>{{ preview.columns.length }} 列 · 预览前 {{ preview.rows.length }} 行</span>
          <span v-if="preview.more">（文件更长，完整内容请下载）</span>
        </div>
        <DataTable :columns="preview.columns" :rows="preview.rows" :max-height="460" />
      </template>
      <div v-else-if="preview.kind === 'md'" class="md-box"><MarkdownView :source="preview.content" compact /></div>
      <pre v-else-if="preview.content" class="code-soft pre-box">{{ preview.content }}</pre>
      <div v-else class="empty-box">文件内容为空</div>
      <template #footer>
        <a v-if="preview.file" class="btn" :href="fileApi.downloadUrl(preview.file.id)" :download="preview.file.fileName || preview.file.name"><Download /> 下载</a>
        <button class="btn btn-primary" @click="preview.open = false">关闭</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.dim { opacity: .55; transition: opacity .15s; }
.f-ico { width: 16px; height: 16px; color: var(--text-3); flex-shrink: 0; }
.md-box { max-height: 520px; overflow: auto; padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--bg-muted); }
.pre-box { max-height: 520px; margin: 0; }
a.icon-btn { text-decoration: none; }
a.btn { text-decoration: none; }
</style>
