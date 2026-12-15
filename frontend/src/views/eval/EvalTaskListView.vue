<script setup lang="ts">
/**
 * 问数评测：评测任务 + 评测集。
 * - session：评测已有的问数回合；
 * - benchmark：用评测集重放后评测，RSI 自迭代以它的得分为目标。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ClipboardCheck, Info, ListChecks, LoaderCircle, Pencil, Play, Plus, RefreshCw, Search, Trash2 } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import Switch from '@/components/ui/Switch.vue'
import Pagination from '@/components/ui/Pagination.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Empty from '@/components/ui/Empty.vue'
import TagsInput from '@/components/ui/TagsInput.vue'
import AgentTags from '@/components/eval/AgentTags.vue'
import { confirm, toast } from '@/components/ui/toast'
import { useAuth } from '@/stores/auth'
import {
  CASE_SOURCE, INTENTS, MODE_META, RUN_STATUS, agentsMatch, datasourceOptions, evalApi, modelOptions,
  type EvalCase, type EvalTask, type Opt,
} from '@/api/eval'
import { INTENT_LABEL, INTENT_TAG, ago, fmtTime, markWords, matchWords } from '@/utils/format'

const auth = useAuth()
const route = useRoute()
const router = useRouter()
const canEdit = computed(() => auth.can('eval:edit'))
const tab = ref<'tasks' | 'cases'>(route.query.tab === 'cases' ? 'cases' : 'tasks')

// ================================================================ 评测任务
const tasks = ref<EvalTask[]>([])
const tLoading = ref(true)
const tFailed = ref(false)
const models = ref<Opt[]>([])
const running = ref<number[]>([])
/** 评测名称模糊搜索（名称和说明）、Agent 模糊搜索 */
const tq = ref('')
const ta = ref('')
const tSearching = computed(() => !!(tq.value.trim() || ta.value.trim()))
const shownTasks = computed(() => tasks.value.filter((t) => matchWords(`${t.name} ${t.description || ''}`, tq.value) && agentsMatch(t.agents, ta.value)))
function clearTaskSearch() {
  tq.value = ''
  ta.value = ''
}

async function loadTasks() {
  tLoading.value = true
  try {
    tasks.value = await evalApi.tasks()
    tFailed.value = false
  } catch {
    tFailed.value = true
  } finally {
    tLoading.value = false
  }
}

function blankTask() {
  return {
    name: '', description: '', mode: 'session', judgeModelRef: null as string | null,
    timeMode: 'all', from: '', to: '', recentHours: 24, keyword: '', intents: [] as string[],
    caseTags: [] as string[], criteria: '', passScore: 60, skipEvaluated: true,
    triggerMode: 'manual', cron: '', enabled: true,
  }
}
const tf = reactive(blankTask())
const taskModal = reactive({ open: false, id: null as number | null, busy: false })
const TIME_MODES: Opt[] = [
  { value: 'all', label: '全部回合' },
  { value: 'range', label: '指定时间段' },
  { value: 'recent', label: '最近 N 小时' },
]

/** 2026-11-30T09:00 <-> 2026-11-30 09:00:00 */
function toServerTime(v: string): string {
  if (!v) return ''
  const s = v.replace('T', ' ')
  return s.length === 16 ? s + ':00' : s
}
function fromServerTime(v: any): string {
  return v ? String(v).replace(' ', 'T').slice(0, 16) : ''
}

async function ensureModels() {
  if (models.value.length) return
  try {
    models.value = await modelOptions()
  } catch {
    models.value = []
  }
}

async function openTask(t?: EvalTask) {
  Object.assign(tf, blankTask())
  taskModal.id = t ? t.id : null
  taskModal.busy = false
  if (t) {
    const f = t.filters || {}
    Object.assign(tf, {
      name: t.name, description: t.description || '', mode: t.mode || 'session', judgeModelRef: t.judgeModelRef || null,
      timeMode: f.timeMode || 'all', from: fromServerTime(f.from), to: fromServerTime(f.to),
      recentHours: Number(f.recentHours) || 24, keyword: f.keyword || '',
      intents: Array.isArray(f.intents) ? [...f.intents] : [],
      caseTags: Array.isArray(f.caseTags) ? [...f.caseTags] : [],
      criteria: t.criteria || '', passScore: t.passScore ?? 60, skipEvaluated: t.skipEvaluated !== false,
      triggerMode: t.triggerMode || 'manual', cron: t.cron || '', enabled: t.enabled !== false,
    })
  }
  taskModal.open = true
  await ensureModels()
  if (!tf.judgeModelRef && models.value.length) {
    const def = models.value.find((m) => (m.sub || '').includes('默认')) || models.value[0]
    tf.judgeModelRef = def.value
  }
}

function taskFilters() {
  if (tf.mode === 'benchmark') return { caseTags: tf.caseTags, caseIds: [] }
  const f: Record<string, any> = { timeMode: tf.timeMode, keyword: tf.keyword.trim(), intents: tf.intents }
  if (tf.timeMode === 'range') {
    f.from = toServerTime(tf.from)
    f.to = toServerTime(tf.to)
  }
  if (tf.timeMode === 'recent') f.recentHours = Math.max(1, Number(tf.recentHours) || 24)
  return f
}

async function saveTask() {
  if (!tf.name.trim()) return toast.warning('请输入任务名称')
  if (!tf.judgeModelRef) return toast.warning('请选择评测模型')
  if (tf.mode === 'session' && tf.timeMode === 'range' && (!tf.from || !tf.to)) return toast.warning('请填写时间段的起止时间')
  if (tf.triggerMode === 'schedule' && !tf.cron.trim()) return toast.warning('定时触发需要填写 cron 表达式')
  const body = {
    name: tf.name.trim(), description: tf.description.trim(), mode: tf.mode, judgeModelRef: tf.judgeModelRef,
    filters: taskFilters(), criteria: tf.criteria.trim(),
    passScore: Math.min(100, Math.max(0, Number(tf.passScore) || 0)), skipEvaluated: tf.skipEvaluated,
    triggerMode: tf.triggerMode, cron: tf.triggerMode === 'schedule' ? tf.cron.trim() : null, enabled: tf.enabled,
  }
  taskModal.busy = true
  try {
    if (taskModal.id) await evalApi.updateTask(taskModal.id, body)
    else await evalApi.createTask(body)
    taskModal.open = false
    toast.success(taskModal.id ? '任务已更新' : '任务已创建')
    await loadTasks()
  } catch {
    /* 错误已提示 */
  } finally {
    taskModal.busy = false
  }
}

async function runTask(t: EvalTask) {
  if (running.value.includes(t.id)) return
  running.value = [...running.value, t.id]
  try {
    const r = await evalApi.runTask(t.id)
    toast.success('已开始评测')
    router.push({ path: '/evals/' + t.id, query: r && r.runId ? { run: String(r.runId) } : {} })
  } catch {
    /* 错误已提示 */
  } finally {
    running.value = running.value.filter((x) => x !== t.id)
  }
}

async function removeTask(t: EvalTask) {
  const ok = await confirm({ title: '删除评测任务', message: `确定删除「${t.name}」吗？它的评测批次与结果也会一并删除。`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await evalApi.removeTask(t.id)
    tasks.value = tasks.value.filter((x) => x.id !== t.id)
    toast.success('已删除')
  } catch {
    /* 错误已提示 */
  }
}

// ================================================================ 评测集
const cases = ref<EvalCase[]>([])
const cLoading = ref(false)
const cLoaded = ref(false)
const cFailed = ref(false)
const cq = reactive({ q: '', tag: '' })
const cPage = reactive({ page: 1, size: 20, total: 0 })
const datasources = ref<Opt[]>([])

async function loadCases(page = cPage.page) {
  cLoading.value = true
  try {
    const p = await evalApi.cases({ q: cq.q.trim(), tag: cq.tag.trim(), page, size: cPage.size })
    cases.value = p.records
    cPage.page = p.page
    cPage.total = p.total
    cFailed.value = false
  } catch {
    cFailed.value = true
  } finally {
    cLoading.value = false
    cLoaded.value = true
  }
}

function blankCase() {
  return {
    question: '', expectedIntent: null as string | null, expectedSql: '', expectedNotes: '',
    pluginId: null as number | null, tags: [] as string[], enabled: true,
  }
}
const cf = reactive(blankCase())
const caseModal = reactive({ open: false, id: null as number | null, busy: false })

async function openCase(c?: EvalCase) {
  Object.assign(cf, blankCase())
  caseModal.id = c ? c.id : null
  caseModal.busy = false
  if (c) {
    Object.assign(cf, {
      question: c.question, expectedIntent: c.expectedIntent || null, expectedSql: c.expectedSql || '',
      expectedNotes: c.expectedNotes || '', pluginId: c.pluginId ?? null,
      tags: Array.isArray(c.tags) ? [...c.tags] : [], enabled: c.enabled !== false,
    })
  }
  caseModal.open = true
  if (!datasources.value.length) {
    try {
      datasources.value = await datasourceOptions()
    } catch {
      datasources.value = []
    }
  }
}

function caseBody(c: { question: string; expectedIntent?: string | null; expectedSql?: string | null; expectedNotes?: string | null; pluginId?: number | null; tags?: string[] | null; enabled?: boolean }) {
  return {
    question: (c.question || '').trim(),
    expectedIntent: c.expectedIntent || null,
    expectedSql: (c.expectedSql || '').trim() || null,
    expectedNotes: (c.expectedNotes || '').trim() || null,
    pluginId: c.pluginId ?? null,
    tags: Array.isArray(c.tags) ? c.tags : [],
    enabled: c.enabled !== false,
  }
}

async function saveCase() {
  if (!cf.question.trim()) return toast.warning('请输入问题')
  caseModal.busy = true
  try {
    if (caseModal.id) await evalApi.updateCase(caseModal.id, caseBody(cf))
    else await evalApi.createCase(caseBody(cf))
    caseModal.open = false
    toast.success(caseModal.id ? '用例已更新' : '用例已添加')
    await loadCases(caseModal.id ? cPage.page : 1)
  } catch {
    /* 错误已提示 */
  } finally {
    caseModal.busy = false
  }
}

async function toggleCase(c: EvalCase, v: boolean) {
  const old = c.enabled
  c.enabled = v
  try {
    await evalApi.updateCase(c.id, { ...caseBody(c), enabled: v })
  } catch {
    c.enabled = old
  }
}

async function removeCase(c: EvalCase) {
  const ok = await confirm({ title: '删除用例', message: '确定从评测集里删除这条用例吗？', danger: true, okText: '删除' })
  if (!ok) return
  try {
    await evalApi.removeCase(c.id)
    toast.success('已删除')
    await loadCases(cases.value.length === 1 && cPage.page > 1 ? cPage.page - 1 : cPage.page)
  } catch {
    /* 错误已提示 */
  }
}

function switchTab(t: 'tasks' | 'cases') {
  tab.value = t
  router.replace({ query: t === 'cases' ? { tab: 'cases' } : {} })
  if (t === 'cases' && !cLoaded.value) loadCases(1)
}

onMounted(() => {
  loadTasks()
  if (tab.value === 'cases') loadCases(1)
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title"><ClipboardCheck class="title-ico" /> 问数评测</h1>
        <p class="page-sub">用评测模型给问数结果打分：意图识别、指标口径、SQL 正确性、数据准确性、话术与建议质量。</p>
      </div>
      <div class="page-actions">
        <RouterLink class="btn" to="/annotations" style="text-decoration: none">人工打标</RouterLink>
        <button v-if="canEdit && tab === 'tasks'" class="btn btn-primary" @click="openTask()"><Plus /> 新建评测任务</button>
        <button v-if="canEdit && tab === 'cases'" class="btn btn-primary" @click="openCase()"><Plus /> 新建用例</button>
      </div>
    </div>

    <div class="mode-cards">
      <div class="card card-pad mode-card">
        <div class="row"><span class="tag" :class="MODE_META.session.tag">{{ MODE_META.session.label }}</span><span class="bold">session · 评测已有问数回合</span></div>
        <p class="small muted">按时间、关键词、意图挑出已经发生的问数回合，直接评测当时的 SQL、数据和话术。适合日常质量巡检。</p>
      </div>
      <div class="card card-pad mode-card">
        <div class="row"><span class="tag" :class="MODE_META.benchmark.tag">{{ MODE_META.benchmark.label }}</span><span class="bold">benchmark · 评测集重放</span></div>
        <p class="small muted">把评测集里的问题重新问一遍再评测；有标准 SQL 的用例会执行并比对结果。RSI 自迭代以它的平均分为目标。</p>
      </div>
    </div>

    <div class="tabs" role="tablist">
      <button :class="{ active: tab === 'tasks' }" role="tab" :aria-selected="tab === 'tasks'" @click="switchTab('tasks')">
        <ClipboardCheck /> 评测任务 <span class="count">{{ tasks.length }}</span>
      </button>
      <button :class="{ active: tab === 'cases' }" role="tab" :aria-selected="tab === 'cases'" @click="switchTab('cases')">
        <ListChecks /> 评测集 <span v-if="cLoaded" class="count">{{ cPage.total }}</span>
      </button>
    </div>

    <!-- ============================ 评测任务 ============================ -->
    <template v-if="tab === 'tasks'">
      <div v-if="tLoading" class="skeleton" style="height: 180px" />
      <div v-else-if="tFailed" class="card">
        <Empty title="评测任务加载失败"><button class="btn" @click="loadTasks"><RefreshCw /> 重试</button></Empty>
      </div>
      <div v-else-if="!tasks.length" class="card">
        <Empty :icon="ClipboardCheck" title="还没有评测任务" description="建一个 session 任务评测最近的问数回合；或者先建评测集，再建 benchmark 任务做回归。">
          <button v-if="canEdit" class="btn btn-primary" @click="openTask()"><Plus /> 新建评测任务</button>
        </Empty>
      </div>
      <template v-else>
      <div class="toolbar">
        <SearchInput v-model="tq" placeholder="搜索评测名称" width="220px" />
        <SearchInput v-model="ta" placeholder="搜索 Agent" width="170px" />
        <span v-if="tSearching" class="small muted" aria-live="polite">匹配 {{ shownTasks.length }} / {{ tasks.length }} 个</span>
      </div>
      <div v-if="!shownTasks.length" class="card">
        <Empty :icon="Search" title="没有匹配的评测任务" description="名称、说明里没有这些词，或者没有这个 Agent 参与过。Agent 可以搜名称、标识或类型。">
          <button class="btn" @click="clearTaskSearch">清空搜索</button>
        </Empty>
      </div>
      <div v-else class="table-wrap">
        <table class="table">
          <thead>
            <tr><th>名称</th><th>模式</th><th>参与的 Agent</th><th>评测模型</th><th class="num">及格分</th><th>触发</th><th>最近一次</th><th class="actions">操作</th></tr>
          </thead>
          <tbody>
            <tr v-for="t in shownTasks" :key="t.id" class="clickable" @click="router.push('/evals/' + t.id)">
              <td style="max-width: 320px">
                <div class="cell-main ellipsis">
                  <template v-for="(s, i) in markWords(t.name, tq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
                  <span v-if="t.enabled === false" class="tag" style="margin-left: 6px">已停用</span>
                </div>
                <div v-if="t.description" class="small muted ellipsis">
                  <template v-for="(s, i) in markWords(t.description, tq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
                </div>
              </td>
              <td><span class="tag" :class="(MODE_META[t.mode] || MODE_META.session).tag">{{ (MODE_META[t.mode] || { label: t.mode }).label }}</span></td>
              <td @click.stop><AgentTags :agents="t.agents" :q="ta" /></td>
              <td><span class="code-inline">{{ t.judgeModelRef }}</span></td>
              <td class="num">{{ t.passScore }}</td>
              <td>
                <template v-if="t.triggerMode === 'schedule'">
                  <span class="tag tag-cyan">定时</span> <span class="code-inline">{{ t.cron }}</span>
                  <div v-if="t.nextFireAt" class="tiny muted">下次 {{ fmtTime(t.nextFireAt) }}</div>
                </template>
                <span v-else class="tag">手动</span>
              </td>
              <td>
                <template v-if="t.lastRunAt">
                  <span class="tag" :class="(RUN_STATUS[t.lastStatus || ''] || {}).tag">{{ (RUN_STATUS[t.lastStatus || ''] || { label: t.lastStatus || '-' }).label }}</span>
                  <span class="tiny muted" style="margin-left: 6px" :title="fmtTime(t.lastRunAt)">{{ ago(t.lastRunAt) }}</span>
                </template>
                <span v-else class="faint">还没运行过</span>
              </td>
              <td class="actions" @click.stop>
                <button v-if="canEdit" class="btn btn-sm btn-soft" :disabled="running.includes(t.id)" @click="runTask(t)">
                  <LoaderCircle v-if="running.includes(t.id)" class="spin" /><Play v-else /> 运行
                </button>
                <button v-if="canEdit" class="icon-btn" title="编辑" @click="openTask(t)"><Pencil /></button>
                <button v-if="canEdit" class="icon-btn danger" title="删除" @click="removeTask(t)"><Trash2 /></button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      </template>
    </template>

    <!-- ============================ 评测集 ============================ -->
    <template v-else>
      <div class="toolbar">
        <SearchInput v-model="cq.q" placeholder="搜索问题" width="240px" @search="loadCases(1)" />
        <SearchInput v-model="cq.tag" placeholder="按标签过滤" width="160px" @search="loadCases(1)" />
        <span class="spacer" />
        <span class="small muted">评测集是 benchmark 任务与 RSI 的“考卷”；人工打标时勾选「加入评测集」也会沉淀到这里。</span>
      </div>
      <div v-if="cLoading && !cLoaded" class="skeleton" style="height: 180px" />
      <div v-else-if="cFailed" class="card">
        <Empty title="评测集加载失败"><button class="btn" @click="loadCases(1)"><RefreshCw /> 重试</button></Empty>
      </div>
      <div v-else-if="!cases.length" class="card">
        <Empty :icon="ListChecks" title="评测集还是空的" description="录入有代表性的问题，最好带上标准 SQL；也可以在问数结果或人工打标里一键加入。">
          <button v-if="canEdit" class="btn btn-primary" @click="openCase()"><Plus /> 新建用例</button>
        </Empty>
      </div>
      <template v-else>
        <div class="table-wrap" :style="{ opacity: cLoading ? 0.6 : 1 }">
          <table class="table">
            <thead>
              <tr><th>问题</th><th>期望意图</th><th>标准 SQL</th><th>标签</th><th>来源</th><th>启用</th><th class="actions">操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="c in cases" :key="c.id">
                <td style="max-width: 420px">
                  <div class="clamp-2" :title="c.question">{{ c.question }}</div>
                  <div v-if="c.expectedNotes" class="tiny muted ellipsis" :title="c.expectedNotes">要点：{{ c.expectedNotes }}</div>
                </td>
                <td>
                  <span v-if="c.expectedIntent" class="tag" :class="INTENT_TAG[c.expectedIntent]">{{ INTENT_LABEL[c.expectedIntent] || c.expectedIntent }}</span>
                  <span v-else class="faint">不限</span>
                </td>
                <td>
                  <span v-if="c.expectedSql" class="tag tag-green" :title="c.expectedSql">有</span>
                  <span v-else class="tag">无</span>
                </td>
                <td>
                  <span v-for="t in c.tags || []" :key="t" class="tag" style="margin-right: 4px">{{ t }}</span>
                  <span v-if="!(c.tags || []).length" class="faint">-</span>
                </td>
                <td class="small muted">{{ CASE_SOURCE[c.source || ''] || c.source || '-' }}</td>
                <td><Switch :model-value="c.enabled !== false" :disabled="!canEdit" label="启用用例" @change="(v) => toggleCase(c, v)" /></td>
                <td class="actions">
                  <button v-if="canEdit" class="icon-btn" title="编辑" @click="openCase(c)"><Pencil /></button>
                  <button v-if="canEdit" class="icon-btn danger" title="删除" @click="removeCase(c)"><Trash2 /></button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <Pagination :page="cPage.page" :size="cPage.size" :total="cPage.total" @change="loadCases" />
      </template>
    </template>

    <!-- 新建 / 编辑评测任务 -->
    <Modal :open="taskModal.open" :title="taskModal.id ? '编辑评测任务' : '新建评测任务'" width="640px" @close="taskModal.open = false">
      <div class="form-row">
        <div class="field">
          <label for="et-name">名称 <span class="req">*</span></label>
          <input id="et-name" v-model="tf.name" class="input" placeholder="例如：每日问数质量巡检" maxlength="120" />
        </div>
        <div class="field">
          <label>评测模型 <span class="req">*</span></label>
          <Select v-model="tf.judgeModelRef" :options="models" placeholder="选择评测模型" searchable />
        </div>
      </div>
      <div class="field">
        <label for="et-desc">描述</label>
        <input id="et-desc" v-model="tf.description" class="input" placeholder="可选" maxlength="500" />
      </div>
      <div class="field">
        <label>评测模式</label>
        <div class="segmented" role="radiogroup" aria-label="评测模式">
          <button type="button" :class="{ active: tf.mode === 'session' }" role="radio" :aria-checked="tf.mode === 'session'" @click="tf.mode = 'session'">session · 评测已有回合</button>
          <button type="button" :class="{ active: tf.mode === 'benchmark' }" role="radio" :aria-checked="tf.mode === 'benchmark'" @click="tf.mode = 'benchmark'">benchmark · 评测集重放</button>
        </div>
      </div>

      <fieldset v-if="tf.mode === 'session'" class="fieldset">
        <legend>评测哪些回合</legend>
        <div class="form-row">
          <div class="field">
            <label>时间范围</label>
            <Select v-model="tf.timeMode" :options="TIME_MODES" />
          </div>
          <div v-if="tf.timeMode === 'recent'" class="field">
            <label for="et-hours">最近多少小时</label>
            <input id="et-hours" v-model.number="tf.recentHours" class="input" type="number" min="1" max="8760" />
          </div>
          <div v-else class="field">
            <label for="et-kw">关键词</label>
            <input id="et-kw" v-model="tf.keyword" class="input" placeholder="问题里包含，可留空" />
          </div>
        </div>
        <div v-if="tf.timeMode === 'range'" class="form-row">
          <div class="field">
            <label for="et-from">开始时间</label>
            <input id="et-from" v-model="tf.from" class="input" type="datetime-local" />
          </div>
          <div class="field">
            <label for="et-to">结束时间</label>
            <input id="et-to" v-model="tf.to" class="input" type="datetime-local" />
          </div>
        </div>
        <div v-if="tf.timeMode === 'recent'" class="field">
          <label for="et-kw2">关键词</label>
          <input id="et-kw2" v-model="tf.keyword" class="input" placeholder="问题里包含，可留空" />
        </div>
        <div class="field">
          <label>意图（不选 = 指标、明细、分析都评测）</label>
          <div class="row wrap" style="gap: 16px">
            <label v-for="it in INTENTS" :key="it.value" class="check">
              <input v-model="tf.intents" type="checkbox" :value="it.value" /> {{ it.label }}
            </label>
          </div>
        </div>
        <div class="field">
          <label class="check" style="font-weight: 500">
            <input v-model="tf.skipEvaluated" type="checkbox" /> 跳过本任务已经评测过的回合
          </label>
        </div>
      </fieldset>
      <fieldset v-else class="fieldset">
        <legend>用哪些评测集用例</legend>
        <div class="field">
          <label>用例标签</label>
          <TagsInput v-model="tf.caseTags" placeholder="留空 = 全部启用的用例；填写后命中任一标签即可" />
        </div>
      </fieldset>

      <div class="field">
        <label for="et-criteria">自定义评测标准</label>
        <textarea id="et-criteria" v-model="tf.criteria" class="textarea" rows="3" placeholder="可选，追加到评测提示词。例如：金额必须换算成元；涉及退款必须说明口径是按申请时间还是完成时间。" />
      </div>
      <div class="form-row">
        <div class="field">
          <label for="et-pass">及格分（0-100）</label>
          <input id="et-pass" v-model.number="tf.passScore" class="input" type="number" min="0" max="100" />
        </div>
        <div class="field">
          <label>触发方式</label>
          <div class="segmented" role="radiogroup" aria-label="触发方式">
            <button type="button" :class="{ active: tf.triggerMode === 'manual' }" role="radio" :aria-checked="tf.triggerMode === 'manual'" @click="tf.triggerMode = 'manual'">手动</button>
            <button type="button" :class="{ active: tf.triggerMode === 'schedule' }" role="radio" :aria-checked="tf.triggerMode === 'schedule'" @click="tf.triggerMode = 'schedule'">定时</button>
          </div>
        </div>
      </div>
      <div v-if="tf.triggerMode === 'schedule'" class="field">
        <label for="et-cron">cron 表达式 <span class="req">*</span></label>
        <input id="et-cron" v-model="tf.cron" class="input mono" placeholder="0 0 9 * * *" />
        <span class="hint">6 段 Spring cron（秒 分 时 日 月 周），例如 <span class="code-inline">0 0 9 * * *</span> 表示每天 9 点，<span class="code-inline">0 0/30 * * * *</span> 表示每 30 分钟。</span>
      </div>
      <div class="field" style="margin-bottom: 0">
        <label class="check" style="font-weight: 500"><input v-model="tf.enabled" type="checkbox" /> 启用任务（停用后定时不再触发）</label>
      </div>
      <template #footer>
        <button class="btn" @click="taskModal.open = false">取消</button>
        <button class="btn btn-primary" :disabled="taskModal.busy" @click="saveTask"><LoaderCircle v-if="taskModal.busy" class="spin" /> 保存</button>
      </template>
    </Modal>

    <!-- 新建 / 编辑用例 -->
    <Modal :open="caseModal.open" :title="caseModal.id ? '编辑用例' : '新建用例'" subtitle="有标准 SQL 的用例，评测时会执行它并与实际结果比对。" width="640px" @close="caseModal.open = false">
      <div class="field">
        <label for="ec-q">问题 <span class="req">*</span></label>
        <textarea id="ec-q" v-model="cf.question" class="textarea" rows="2" placeholder="例如：最近7天咨询工单量是多少？" />
      </div>
      <div class="form-row">
        <div class="field">
          <label>期望意图</label>
          <Select v-model="cf.expectedIntent" :options="INTENTS" placeholder="不限" clearable />
        </div>
        <div class="field">
          <label>标准 SQL 的数据源</label>
          <Select v-model="cf.pluginId" :options="datasources" placeholder="默认数据源" clearable />
        </div>
      </div>
      <div class="field">
        <label for="ec-sql">标准 SQL</label>
        <textarea id="ec-sql" v-model="cf.expectedSql" class="textarea mono" rows="6" spellcheck="false" placeholder="可选。只读查询，评测时经 Harness 校验后执行。" />
      </div>
      <div class="field">
        <label for="ec-notes">期望答案要点</label>
        <textarea id="ec-notes" v-model="cf.expectedNotes" class="textarea" rows="2" placeholder="可选。例如：按 pt 统计、只算一级类型为“咨询”的工单、需要给出日趋势。" />
      </div>
      <div class="field">
        <label>标签</label>
        <TagsInput v-model="cf.tags" placeholder="例如：客服域、回归" />
      </div>
      <div class="field" style="margin-bottom: 0">
        <label class="check" style="font-weight: 500"><input v-model="cf.enabled" type="checkbox" /> 启用</label>
      </div>
      <template #footer>
        <button class="btn" @click="caseModal.open = false">取消</button>
        <button class="btn btn-primary" :disabled="caseModal.busy" @click="saveCase"><LoaderCircle v-if="caseModal.busy" class="spin" /> 保存</button>
      </template>
    </Modal>

    <p v-if="!canEdit" class="small muted perm-note"><Info /> 当前角色只能查看评测，新建、运行与编辑需要「管理评测任务与评测集」权限。</p>
  </div>
</template>

<style scoped>
.title-ico { width: 20px; height: 20px; color: var(--primary-text); }
mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
.mode-cards { display: grid; grid-template-columns: 1fr 1fr; gap: 14px; margin-bottom: 14px; }
.mode-card p { margin-top: 6px; line-height: 1.7; }
.perm-note { display: flex; align-items: center; gap: 6px; margin-top: 14px; }
.perm-note svg { width: 14px; height: 14px; flex-shrink: 0; }
@media (max-width: 760px) {
  .mode-cards { grid-template-columns: 1fr; }
}
</style>
