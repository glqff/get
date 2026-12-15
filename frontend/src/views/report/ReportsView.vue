<script setup lang="ts">
/** 我的报表：用收藏的图表、表格、SQL、分析建议自由组合 */
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Compass, LayoutDashboard, LoaderCircle, Plus, RefreshCw, Search, Star, Trash2, WandSparkles } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Empty from '@/components/ui/Empty.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import { confirm, toast } from '@/components/ui/toast'
import { REPORT_STATUS, reportApi, type Report } from '@/api/report'
import { PRESET_META } from '@/components/report/beautify'
import { ago, fmtTime, markWords, matchWords } from '@/utils/format'

const PATH = '/reports'
const route = useRoute()
const router = useRouter()
const loading = ref(true)
const failed = ref(false)
const reports = ref<Report[]>([])

// ---------------- 搜索：在已经加载的列表里找，不再请求后端 ----------------
// 关键词留在地址栏（?q=）：打开一张报表再返回，搜索结果还在
const q = ref(typeof route.query.q === 'string' ? route.query.q : '')
const barEl = ref<HTMLElement | null>(null)

const statusOf = (r: Report) => REPORT_STATUS[r.status] || REPORT_STATUS.draft
const presetLabel = (r: Report) => (r.stylePreset ? PRESET_META[r.stylePreset].label : '')
/** 卡片上看得见的文字：标题、描述、状态、美化方案 */
const visibleText = (r: Report) => [r.title, r.description, statusOf(r).label, presetLabel(r)].filter(Boolean).join('\n')
/** 组件里的文字：文本组件的正文、章节的说明（组件名另由后端给） */
function widgetText(r: Report): string {
  return (r.layout || []).map((it) => [it.desc, it.type === 'text' ? String(it.options?.text || '').slice(0, 400) : ''].filter(Boolean).join(' ')).filter(Boolean).join('\n')
}
const searchText = (r: Report) => [visibleText(r), ...(r.widgetNames || []), widgetText(r), r.summary].filter(Boolean).join('\n')
const shown = computed(() => (q.value.trim() ? reports.value.filter((r) => matchWords(searchText(r), q.value)) : reports.value))

/** 命中的词不在卡片看得见的地方时，说明是在哪里命中的 */
function hitNote(r: Report): string {
  const words = q.value.trim().toLowerCase().split(/\s+/).filter(Boolean).slice(0, 8)
  const visible = visibleText(r).toLowerCase()
  const w = words.find((x) => !visible.includes(x))
  if (!w) return ''
  const name = (r.widgetNames || []).find((n) => n.toLowerCase().includes(w))
  if (name) return `组件「${name.length > 24 ? name.slice(0, 24) + '…' : name}」`
  if (widgetText(r).toLowerCase().includes(w)) return '组件里的文字'
  return (r.summary || '').toLowerCase().includes(w) ? 'AI 总结' : ''
}

let timer = 0
watch(q, () => {
  clearTimeout(timer)
  timer = window.setTimeout(() => {
    const v = q.value.trim()
    if (route.path !== PATH || (typeof route.query.q === 'string' ? route.query.q : '') === v) return
    router.replace({ path: PATH, query: v ? { q: v } : {} })
  }, 250)
})
// 前进 / 后退改了地址栏：只在关键词真的不同时才改输入框，免得吃掉刚敲的空格
watch(() => route.query.q, (v) => {
  if (route.path !== PATH) return
  const uq = typeof v === 'string' ? v : ''
  if (q.value.trim() !== uq.trim()) q.value = uq
})

// 按「/」聚焦搜索框（输入框里、弹窗打开时不拦）
function onKey(e: KeyboardEvent) {
  const t = e.target as HTMLElement | null
  if (e.key !== '/' || e.metaKey || e.ctrlKey || e.altKey || create.open) return
  if (t && (t.tagName === 'INPUT' || t.tagName === 'TEXTAREA' || t.isContentEditable)) return
  const input = barEl.value?.querySelector('input')
  if (!input) return
  e.preventDefault()
  input.focus()
}

async function load() {
  loading.value = true
  try {
    // 只列自己的报表（草稿 + 已发布）；别人发布的在「报表广场」
    reports.value = await reportApi.list('mine')
    failed.value = false
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

const create = reactive({ open: false, busy: false, title: '', description: '' })
function openCreate() {
  Object.assign(create, { open: true, busy: false, title: '', description: '' })
}
async function submitCreate() {
  const title = create.title.trim()
  if (!title) {
    toast.warning('请输入报表标题')
    return
  }
  create.busy = true
  try {
    const r = await reportApi.create({ title, description: create.description.trim() })
    create.open = false
    toast.success('报表已创建，接下来添加收藏')
    router.push('/reports/' + r.id)
  } catch {
    /* 错误已提示 */
  } finally {
    create.busy = false
  }
}

async function remove(r: Report) {
  const ok = await confirm({ title: '删除报表', message: `确定删除报表「${r.title}」吗？报表里的收藏不会被删除。`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await reportApi.remove(r.id)
    reports.value = reports.value.filter((x) => x.id !== r.id)
    toast.success('已删除')
  } catch {
    /* 错误已提示 */
  }
}

onMounted(() => {
  load()
  window.addEventListener('keydown', onKey)
})
onBeforeUnmount(() => {
  clearTimeout(timer)
  window.removeEventListener('keydown', onKey)
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title"><LayoutDashboard class="title-ico" /> 我的报表</h1>
        <p class="page-sub">把收藏的图表、明细表、SQL 和分析建议自由组合成报表：调整顺序与宽高，一键美化，让 AI 写一段总结，再推送到消息通道或打印。发布后的报表会出现在「报表广场」。</p>
      </div>
      <div class="page-actions">
        <RouterLink class="btn" to="/report-plaza" style="text-decoration: none"><Compass /> 报表广场</RouterLink>
        <RouterLink class="btn" to="/favorites" style="text-decoration: none"><Star /> 收藏夹</RouterLink>
        <button class="btn btn-primary" @click="openCreate"><Plus /> 新建报表</button>
      </div>
    </div>

    <div v-if="!loading && !failed && reports.length" ref="barEl" class="toolbar">
      <SearchInput v-model="q" placeholder="搜索标题、描述、组件名或 AI 总结" width="min(340px, 100%)" />
      <span v-if="q.trim()" class="small muted" aria-live="polite">匹配 {{ shown.length }} / {{ reports.length }} 张</span>
      <span v-else class="small faint">共 {{ reports.length }} 张 · 按 <kbd class="rp-kbd">/</kbd> 搜索</span>
    </div>

    <div v-if="loading" class="rp-grid">
      <div v-for="i in 3" :key="i" class="card card-pad"><div class="skeleton" style="height: 18px; width: 55%" /><div class="skeleton" style="height: 40px; margin-top: 14px" /></div>
    </div>
    <div v-else-if="failed" class="card">
      <Empty title="报表加载失败" description="请确认后端服务可用后重试。">
        <button class="btn" @click="load"><RefreshCw /> 重试</button>
      </Empty>
    </div>
    <div v-else-if="!reports.length" class="card">
      <Empty :icon="LayoutDashboard" title="还没有报表" description="先在「智能问数」里把有用的图表和表格收藏起来，再回到这里把它们拼成一份报表。">
        <div class="row" style="justify-content: center">
          <button class="btn btn-primary" @click="openCreate"><Plus /> 新建报表</button>
          <RouterLink class="btn" to="/favorites" style="text-decoration: none">去收藏夹挑选</RouterLink>
        </div>
      </Empty>
    </div>

    <div v-else-if="!shown.length" class="card">
      <Empty :icon="Search" title="没有匹配的报表" :description="`标题、描述、组件名和 AI 总结里都没有「${q.trim()}」。`">
        <button class="btn btn-sm" @click="q = ''">清空搜索</button>
      </Empty>
    </div>

    <div v-else class="rp-grid">
      <!-- 外面这层只用来量宽度：卡片的高度和留白按它的宽度等比例变 -->
      <div v-for="r in shown" :key="r.id" class="rp-cell">
      <article
        class="card rp-card" tabindex="0" role="link" :aria-label="'打开报表 ' + r.title"
        @click="router.push('/reports/' + r.id)" @keydown.enter="router.push('/reports/' + r.id)"
      >
        <header class="rp-head">
          <div class="rp-title ellipsis" :title="r.title">
            <template v-for="(s, i) in markWords(r.title, q)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
          </div>
          <span class="tag" :class="statusOf(r).tag">{{ statusOf(r).label }}</span>
        </header>
        <p class="rp-desc small muted clamp-3">
          <template v-if="r.description"><template v-for="(s, i) in markWords(r.description, q)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template></template>
          <template v-else>没有描述</template>
        </p>
        <p v-if="q.trim() && hitNote(r)" class="rp-hit tiny muted ellipsis">命中：{{ hitNote(r) }}</p>
        <footer class="rp-foot">
          <span class="tag tag-blue">{{ r.layout.length }} 个组件</span>
          <span v-if="r.summary" class="tag tag-green">已有 AI 总结</span>
          <span v-if="r.stylePreset" class="tag tag-purple" :title="'美化方案：' + PRESET_META[r.stylePreset].label"><WandSparkles class="tag-ico" /> {{ PRESET_META[r.stylePreset].label }}</span>
          <!-- 更新时间和删除按钮绑在一起靠右：标签多时整组换到下一行，不会被挤出卡片 -->
          <span class="rp-foot-end">
            <span class="tiny faint nowrap" :title="fmtTime(r.updatedAt)">{{ ago(r.updatedAt) }}更新</span>
            <button class="icon-btn danger" title="删除报表" aria-label="删除报表" @click.stop="remove(r)"><Trash2 /></button>
          </span>
        </footer>
      </article>
      </div>
    </div>

    <Modal :open="create.open" title="新建报表" subtitle="创建后在报表里添加收藏并调整布局。" width="460px" @close="create.open = false">
      <div class="field">
        <label for="new-rp-title">标题 <span class="req">*</span></label>
        <input id="new-rp-title" v-model="create.title" class="input" placeholder="例如：商家客服周报" maxlength="200" @keydown.enter="submitCreate" />
      </div>
      <div class="field">
        <label for="new-rp-desc">描述</label>
        <textarea id="new-rp-desc" v-model="create.description" class="textarea" placeholder="可选：这份报表给谁看、看什么" maxlength="1000" />
      </div>
      <template #footer>
        <button class="btn" @click="create.open = false">取消</button>
        <button class="btn btn-primary" :disabled="create.busy" @click="submitCreate"><LoaderCircle v-if="create.busy" class="spin" /> 创建</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.title-ico { width: 20px; height: 20px; color: var(--primary-text); }
/*
 * 卡片跟着窗口变：
 *   宽：一行放几张由可用宽度决定，每张最窄 32 个字宽（调大字号时跟着变宽），一行里平分；
 *   高：按卡片自己的宽度等比例变（cqi = 外层 .rp-cell 宽度的 1%），留白也一起变，到一个上限为止（一行只放一张时不会高得发空）；内容更多时再被内容撑高。
 * 不认 cqi 的旧浏览器用每组第一条的固定值。
 */
.rp-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(min(32em, 100%), 1fr)); gap: 14px; }
.rp-cell { container-type: inline-size; display: flex; min-width: 0; }
.rp-card {
  flex: 1; min-width: 0; display: flex; flex-direction: column; cursor: pointer; transition: border-color .15s, box-shadow .15s;
  padding: 14px 16px 10px;
  padding: clamp(14px, 3.2cqi, 20px) clamp(16px, 3.6cqi, 22px) clamp(10px, 2.4cqi, 14px);
  min-height: clamp(8.4em, 26cqi, 11.6em);
}
.rp-card:hover { border-color: var(--border-strong); box-shadow: var(--shadow); }
.rp-card:focus-visible { outline: none; border-color: var(--primary); box-shadow: var(--ring); }
.rp-head { display: flex; align-items: center; gap: 8px; }
.rp-title { flex: 1; font-weight: 600; font-size: calc(var(--fs) + 1.5px); }
.rp-desc { margin-top: 6px; line-height: 1.5; }
.rp-hit { margin-top: 4px; }
/* 底栏贴着卡片底边：同一行里高矮不同的卡片，标签和删除按钮也对齐 */
.rp-foot { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; margin-top: auto; padding-top: 10px; min-width: 0; }
.rp-kbd { display: inline-block; min-width: 1.5em; padding: 0 4px; border: 1px solid var(--border); border-radius: 4px; background: var(--bg-muted); font: inherit; font-size: .92em; text-align: center; }
mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
.rp-foot-end { display: inline-flex; align-items: center; gap: 6px; margin-left: auto; flex-shrink: 0; }
.tag-ico { width: 11px; height: 11px; }
</style>
