<script setup lang="ts">
/**
 * Skills：分析方法的操作手册（SKILL.md）。问数主 Agent 按语义相似度与触发词自动加载。
 * 修改内容会生成新版本；可上传 .md 或包含 SKILL.md 的 .zip。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ChevronDown, ChevronRight, LoaderCircle, Pencil, Plus, RefreshCw, Sparkles, Trash2, Upload } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import { skillApi, type Skill, type SkillVersion } from '@/api/skill'
import Modal from '@/components/ui/Modal.vue'
import Drawer from '@/components/ui/Drawer.vue'
import Switch from '@/components/ui/Switch.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Empty from '@/components/ui/Empty.vue'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import TagsInput from '@/components/ui/TagsInput.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, bytes, fmtTime } from '@/utils/format'

const auth = useAuth()
const canEdit = computed(() => auth.can('skill:edit'))

const skills = ref<Skill[]>([])
const loading = ref(true)
const failed = ref(false)
const q = ref('')
const toggling = reactive<Record<string, boolean>>({})

const shown = computed(() => {
  const k = q.value.trim().toLowerCase()
  if (!k) return skills.value
  return skills.value.filter((s) =>
    [s.name, s.description, s.category, ...(s.tags || []), ...(s.triggerWords || [])].filter(Boolean).join(' ').toLowerCase().includes(k))
})
const enabledCount = computed(() => skills.value.filter((s) => s.enabled).length)

async function load() {
  loading.value = true
  failed.value = false
  try {
    skills.value = (await skillApi.list()) || []
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

async function toggleEnabled(s: Skill, v: boolean) {
  if (toggling[s.id]) return
  toggling[s.id] = true
  const before = s.enabled
  s.enabled = v
  try {
    await skillApi.setEnabled(s.id, v)
    toast.success(v ? `已启用「${s.name}」` : `已停用「${s.name}」`)
  } catch {
    s.enabled = before
  } finally {
    toggling[s.id] = false
  }
}

// ---------------- 新建 / 编辑 ----------------
const TEMPLATE = `# Skill 名称

## 何时使用
用户的问题里出现哪些说法、想得到什么结论时使用本方法。

## 需要的查询
1. 第一步查什么（按什么维度、什么时间范围）
2. 第二步查什么

## 如何解读
- 看到什么现象说明什么
- 需要提醒用户注意的口径或陷阱

## 输出要求
- 结论先行，给出关键数字
- 给出 2~3 条可执行的建议
`
const editor = reactive({
  open: false, id: '', name: '', description: '', category: '', tags: [] as string[], triggerWords: [] as string[],
  content: '', preview: false, saving: false, loading: false, version: '',
})

function openCreate() {
  Object.assign(editor, {
    open: true, id: '', name: '', description: '', category: '', tags: [], triggerWords: [], content: TEMPLATE, preview: false, saving: false, loading: false, version: '',
  })
}
async function openEdit(s: Skill) {
  Object.assign(editor, {
    open: true, id: s.id, name: s.name, description: s.description || '', category: s.category || '', tags: [...(s.tags || [])],
    triggerWords: [...(s.triggerWords || [])], content: '', preview: false, saving: false, loading: true, version: s.currentVersion || '',
  })
  try {
    const d = await skillApi.detail(s.id)
    if (editor.id === s.id) editor.content = d.content
  } catch {
    editor.open = false
  } finally {
    editor.loading = false
  }
}
async function save() {
  if (!editor.name.trim()) return toast.warning('请输入 Skill 名称')
  if (!editor.description.trim()) return toast.warning('请填写「何时使用」，它决定 Skill 什么时候被加载')
  if (!editor.content.trim()) return toast.warning('请填写 SKILL.md 内容')
  editor.saving = true
  const body = {
    name: editor.name.trim(), description: editor.description.trim(), category: editor.category.trim(),
    tags: editor.tags, triggerWords: editor.triggerWords, content: editor.content,
  }
  try {
    if (editor.id) await skillApi.update(editor.id, body)
    else await skillApi.create(body)
    toast.success(editor.id ? '已保存（内容有变化时会生成新版本）' : 'Skill 已创建')
    const editedId = editor.id
    editor.open = false
    await load()
    if (detail.open && detail.skill?.id === editedId) {
      const s = skills.value.find((x) => x.id === editedId)
      if (s) openDetail(s)
    }
  } catch {
    /* 错误已提示 */
  } finally {
    editor.saving = false
  }
}
async function remove(s: Skill) {
  const ok = await confirm({ title: '删除 Skill', message: `将删除「${s.name}」及其全部版本${s.builtin ? '（这是内置 Skill，删除后不会自动恢复）' : ''}。`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await skillApi.remove(s.id)
    toast.success('已删除')
    if (detail.skill?.id === s.id) detail.open = false
    await load()
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 上传 ----------------
const fileInput = ref<HTMLInputElement | null>(null)
const uploading = ref(false)
async function onUpload(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  if (!/\.(md|zip)$/i.test(file.name)) return toast.warning('只支持 .md 或 .zip（zip 内需包含 SKILL.md）')
  uploading.value = true
  try {
    await skillApi.upload(file)
    toast.success(`已上传「${file.name}」`)
    await load()
  } catch {
    /* 错误已提示 */
  } finally {
    uploading.value = false
  }
}

// ---------------- 详情 ----------------
const detail = reactive({
  open: false, skill: null as Skill | null, content: '', versions: [] as SkillVersion[], tab: 'content', loading: false,
  verOpen: {} as Record<string, boolean>,
})
async function openDetail(s: Skill) {
  Object.assign(detail, { open: true, skill: s, content: '', versions: [], tab: 'content', loading: true, verOpen: {} })
  try {
    const d = await skillApi.detail(s.id)
    if (detail.skill?.id !== s.id) return
    detail.skill = { ...s, ...d.skill }
    detail.content = d.content
    detail.versions = d.versions
  } catch {
    detail.open = false
  } finally {
    detail.loading = false
  }
}
function editFromDetail() {
  const s = detail.skill
  if (!s) return
  detail.open = false
  openEdit(s)
}

onMounted(load)
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">Skills</h1>
        <p class="page-sub">Skill 是分析方法的操作手册：何时用、要查什么、怎么解读、怎么输出。问数主 Agent 会按语义相似度和触发词自动加载相关 Skill，不需要用户点名。</p>
      </div>
      <div v-if="canEdit" class="page-actions">
        <input ref="fileInput" type="file" accept=".md,.zip" hidden @change="onUpload" />
        <button class="btn" :disabled="uploading" title="上传 .md，或包含 SKILL.md 的 .zip" @click="fileInput?.click()">
          <LoaderCircle v-if="uploading" class="spin" /><Upload v-else /> 上传
        </button>
        <button class="btn btn-primary" @click="openCreate"><Plus /> 新建 Skill</button>
      </div>
    </div>

    <div class="toolbar">
      <SearchInput v-model="q" placeholder="搜索名称、描述、触发词" width="260px" />
      <span class="small muted">共 {{ skills.length }} 个，已启用 {{ enabledCount }} 个</span>
      <span class="spacer" />
      <button class="btn btn-sm" :disabled="loading" @click="load"><RefreshCw :class="{ spin: loading }" /> 刷新</button>
    </div>

    <div v-if="loading && !skills.length" class="grid-3">
      <div v-for="i in 3" :key="i" class="card card-pad"><div class="skeleton" style="height: 120px" /></div>
    </div>
    <Empty v-else-if="failed" title="Skills 加载失败"><button class="btn" @click="load"><RefreshCw /> 重试</button></Empty>
    <Empty v-else-if="!skills.length" :icon="Sparkles" title="还没有 Skill" description="把团队常用的分析方法写成 Skill，例如帕累托分析、同比环比、异动归因。">
      <button v-if="canEdit" class="btn btn-primary" @click="openCreate"><Plus /> 新建 Skill</button>
    </Empty>
    <Empty v-else-if="!shown.length" title="没有匹配的 Skill" description="换个关键词试试。" />

    <div v-else class="grid-3" :class="{ dim: loading }">
      <article
        v-for="s in shown" :key="s.id" class="card skill" :class="{ off: !s.enabled }" tabindex="0" role="button"
        :aria-label="'查看 ' + s.name" @click="openDetail(s)" @keydown.enter="openDetail(s)"
      >
        <header class="row" style="align-items: flex-start">
          <span class="skill-ico" aria-hidden="true"><Sparkles /></span>
          <div style="min-width: 0; flex: 1">
            <div class="row" style="min-width: 0">
              <span class="skill-name ellipsis">{{ s.name }}</span>
              <span v-if="s.builtin" class="tag">内置</span>
              <span v-if="s.indexStatus === 'failed'" class="tag tag-red" title="向量索引失败，仍可通过触发词加载">索引失败</span>
            </div>
            <div class="tiny faint">{{ s.category || '未分类' }} · v{{ s.currentVersion || '-' }}</div>
          </div>
          <Switch :model-value="!!s.enabled" :disabled="!canEdit || !!toggling[s.id]" :label="(s.enabled ? '停用 ' : '启用 ') + s.name" @change="(v) => toggleEnabled(s, v)" />
        </header>
        <p class="skill-desc clamp-3">{{ s.description || '暂无描述' }}</p>
        <div v-if="(s.triggerWords || []).length" class="row wrap words">
          <span class="tiny faint">触发词</span>
          <span v-for="w in (s.triggerWords || []).slice(0, 6)" :key="w" class="tag tag-outline">{{ w }}</span>
          <span v-if="(s.triggerWords || []).length > 6" class="tiny faint">+{{ (s.triggerWords || []).length - 6 }}</span>
        </div>
        <div v-if="(s.tags || []).length" class="row wrap words">
          <span v-for="t in (s.tags || []).slice(0, 5)" :key="t" class="tag tag-blue">{{ t }}</span>
        </div>
        <footer class="row">
          <span class="tiny faint">调用 {{ s.callCount ?? 0 }} 次 · 更新于 {{ ago(s.updatedAt) }}</span>
          <span class="spacer" />
          <template v-if="canEdit">
            <button class="icon-btn sm" title="编辑" @click.stop="openEdit(s)"><Pencil /></button>
            <button class="icon-btn sm danger" title="删除" @click.stop="remove(s)"><Trash2 /></button>
          </template>
        </footer>
      </article>
    </div>

    <!-- 新建 / 编辑 -->
    <Modal :open="editor.open" :title="editor.id ? '编辑 Skill' : '新建 Skill'" :subtitle="editor.id ? `当前版本 v${editor.version || '-'}，修改内容会生成新版本` : '保存后自动向量化，问数时按相似度与触发词加载'" width="860px" @close="editor.open = false">
      <div v-if="editor.loading" class="skeleton" style="height: 300px" />
      <template v-else>
        <div class="form-row">
          <div class="field">
            <label for="sk-name">名称 <span class="req">*</span></label>
            <input id="sk-name" v-model="editor.name" class="input" maxlength="120" placeholder="例如：帕累托分析" />
          </div>
          <div class="field">
            <label for="sk-cat">分类</label>
            <input id="sk-cat" v-model="editor.category" class="input" maxlength="60" placeholder="例如：分析方法" />
          </div>
        </div>
        <div class="field">
          <label for="sk-desc">何时使用 <span class="req">*</span></label>
          <textarea id="sk-desc" v-model="editor.description" class="textarea" rows="2" placeholder="一两句话描述适用场景，用于语义召回。例如：用户想知道哪些类别贡献了大部分数量/金额、想找头部或二八分布时使用。" />
        </div>
        <div class="form-row">
          <div class="field">
            <label>触发词</label>
            <TagsInput v-model="editor.triggerWords" placeholder="问题里出现即加载，例如：帕累托、二八、头部" />
          </div>
          <div class="field">
            <label>标签</label>
            <TagsInput v-model="editor.tags" placeholder="输入后回车添加" />
          </div>
        </div>
        <div class="field" style="margin-bottom: 0">
          <div class="row">
            <label for="sk-content" class="label">SKILL.md 内容 <span class="req">*</span></label>
            <span class="spacer" />
            <div class="segmented">
              <button type="button" :class="{ active: !editor.preview }" @click="editor.preview = false">编辑</button>
              <button type="button" :class="{ active: editor.preview }" @click="editor.preview = true">预览</button>
            </div>
          </div>
          <div v-if="editor.preview" class="preview"><MarkdownView :source="editor.content || '*（空）*'" compact /></div>
          <textarea v-else id="sk-content" v-model="editor.content" class="textarea mono" rows="16" spellcheck="false" />
        </div>
      </template>
      <template #footer>
        <button class="btn" @click="editor.open = false">取消</button>
        <button class="btn btn-primary" :disabled="editor.saving || editor.loading" @click="save"><LoaderCircle v-if="editor.saving" class="spin" />保存</button>
      </template>
    </Modal>

    <!-- 详情 -->
    <Drawer :open="detail.open" :title="detail.skill?.name || 'Skill'" :subtitle="detail.skill?.description || ''" width="760px" @close="detail.open = false">
      <template v-if="detail.skill">
        <div class="row wrap" style="margin-bottom: 12px">
          <span class="tag" :class="detail.skill.enabled ? 'tag-green' : ''">{{ detail.skill.enabled ? '已启用' : '已停用' }}</span>
          <span v-if="detail.skill.builtin" class="tag">内置</span>
          <span v-if="detail.skill.category" class="tag tag-purple">{{ detail.skill.category }}</span>
          <span class="tag tag-mono">v{{ detail.skill.currentVersion || '-' }}</span>
          <span class="small muted">调用 {{ detail.skill.callCount ?? 0 }} 次</span>
          <span class="spacer" />
          <button v-if="canEdit" class="btn btn-sm" @click="editFromDetail"><Pencil /> 编辑</button>
        </div>
        <div v-if="(detail.skill.triggerWords || []).length" class="row wrap" style="margin-bottom: 12px">
          <span class="small muted">触发词</span>
          <span v-for="w in detail.skill.triggerWords || []" :key="w" class="tag tag-outline">{{ w }}</span>
        </div>

        <div class="tabs">
          <button :class="{ active: detail.tab === 'content' }" @click="detail.tab = 'content'">SKILL.md</button>
          <button :class="{ active: detail.tab === 'versions' }" @click="detail.tab = 'versions'">版本 <span class="count">{{ detail.versions.length }}</span></button>
        </div>

        <div v-if="detail.loading" class="skeleton" style="height: 200px" />
        <template v-else-if="detail.tab === 'content'">
          <div v-if="detail.content" class="content-box"><MarkdownView :source="detail.content" compact /></div>
          <div v-else class="empty-box">这个 Skill 还没有内容</div>
        </template>
        <template v-else>
          <Empty v-if="!detail.versions.length" title="没有版本记录" />
          <ul v-else class="versions">
            <li v-for="v in detail.versions" :key="v.version">
              <div class="row wrap">
                <span class="tag tag-mono">v{{ v.version }}</span>
                <span v-if="v.version === detail.skill.currentVersion" class="tag tag-green">当前</span>
                <span class="tiny faint">{{ fmtTime(v.createdAt) }}</span>
                <span v-if="v.totalSize" class="tiny faint">{{ bytes(v.totalSize) }}</span>
                <span v-if="v.fileCount && v.fileCount > 1" class="tiny faint">{{ v.fileCount }} 个文件</span>
                <span class="spacer" />
                <button v-if="v.content" class="btn btn-sm btn-ghost" :aria-expanded="!!detail.verOpen[v.version]" @click="detail.verOpen[v.version] = !detail.verOpen[v.version]">
                  <ChevronDown v-if="detail.verOpen[v.version]" /><ChevronRight v-else /> {{ detail.verOpen[v.version] ? '收起' : '查看内容' }}
                </button>
              </div>
              <div v-if="detail.verOpen[v.version] && v.content" class="content-box" style="margin-top: 8px"><MarkdownView :source="v.content" compact /></div>
            </li>
          </ul>
        </template>
      </template>
    </Drawer>
  </div>
</template>

<style scoped>
.dim { opacity: .55; transition: opacity .15s; }
.skill { padding: 14px 16px; display: flex; flex-direction: column; gap: 9px; cursor: pointer; transition: border-color .15s, box-shadow .15s; }
.skill:hover { border-color: var(--border-strong); box-shadow: var(--shadow); }
.skill:focus-visible { outline: none; box-shadow: var(--ring); }
.skill.off .skill-ico { background: var(--bg-muted); color: var(--text-4); }
.skill.off .skill-name, .skill.off .skill-desc { color: var(--text-3); }
.skill-ico { width: 32px; height: 32px; border-radius: var(--radius); background: var(--primary-soft); color: var(--primary-text); display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.skill-ico svg { width: 16px; height: 16px; }
.skill-name { font-weight: 650; font-size: calc(var(--fs) + 1px); }
.skill-desc { color: var(--text-2); font-size: calc(var(--fs) - 0.5px); min-height: 4.3em; }
.words { gap: 5px; }
.skill footer { margin-top: auto; }
.preview { min-height: 320px; max-height: 460px; overflow: auto; padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-muted); }
.content-box { padding: 14px 16px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--bg-muted); overflow: auto; }
.versions { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 12px; }
.versions li { padding-bottom: 12px; border-bottom: 1px solid var(--divider); }
.versions li:last-child { border-bottom: none; }
</style>
