<script setup lang="ts">
/**
 * 人工打标：复核模型评测结果，或直接给问数回合打标。
 * 修正内容可以沉淀到用户记忆库（之后记忆 Agent 会拷贝到大模型记忆库），带修正 SQL 的还可以加入评测集。
 * 待标注可以按问题、按 Agent 模糊搜索，也可以按比例随机抽某个 Agent 参与过的记录（抽样批次），只看这一批来抽检。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Download, ExternalLink, LoaderCircle, Pencil, RefreshCw, Search, Shuffle, Tags, Trash2 } from 'lucide-vue-next'
import Drawer from '@/components/ui/Drawer.vue'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import Pagination from '@/components/ui/Pagination.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Empty from '@/components/ui/Empty.vue'
import TagsInput from '@/components/ui/TagsInput.vue'
import AgentTags from '@/components/eval/AgentTags.vue'
import MarkableText from '@/components/chat/MarkableText.vue'
import { KIND_META, TARGET_LABEL, isProblem, kindTag } from '@/components/chat/annotate'
import type { ReplyMark } from '@/api/chat'
import { confirm, toast } from '@/components/ui/toast'
import { useAuth } from '@/stores/auth'
import {
  LABELS, annotationApi, evalApi, fetchTurn, fmtScore, labelMeta, samplePick,
  type AgentBrief, type Annotation, type AnnotationBody, type AnnotationSample,
} from '@/api/eval'
import { AGENT_KIND_LABEL } from '@/api/usage'
import { INTENT_LABEL, INTENT_TAG, ago, fmtTime, markWords } from '@/utils/format'

const auth = useAuth()
const route = useRoute()
const router = useRouter()
const canAnnotate = computed(() => auth.can('eval:annotate'))
const tab = ref<'pending' | 'done'>('pending')
const source = ref<'eval' | 'turn'>('eval')
const exportUrl = computed(() => annotationApi.exportUrl())

// ---------------------------------------------------------------- 统计
const stats = ref({ total: 0, by: {} as Record<string, number>, avg: null as number | null, agree: null as number | null, marks: 0 })
/** 统计接口字段做了宽松兼容：{total, byLabel, avgScore, agreeRate} 或同义写法 */
function normStats(s: any) {
  const by: Record<string, number> = {}
  const src = s?.byLabel ?? s?.labels ?? s?.label ?? {}
  if (Array.isArray(src)) src.forEach((x: any) => { by[x.label ?? x.key ?? x.name] = Number(x.count ?? x.value ?? x.cnt ?? 0) })
  else if (src && typeof src === 'object') Object.keys(src).forEach((k) => { by[k] = Number(src[k]) || 0 })
  const sum = Object.keys(by).reduce((a, k) => a + by[k], 0)
  const avg = s?.avgScore ?? s?.avg_score ?? s?.averageScore ?? null
  let agree = s?.agreeRate ?? s?.agree_rate ?? s?.modelAgreeRate ?? null
  if (agree !== null && agree !== undefined && Number(agree) <= 1) agree = Number(agree) * 100
  return {
    total: Number(s?.total ?? sum) || 0,
    by,
    avg: avg === null || avg === undefined ? null : Number(avg),
    agree: agree === null || agree === undefined ? null : Number(agree),
    marks: Number(s?.withMarksCount ?? 0) || 0,
  }
}
async function loadStats() {
  try {
    stats.value = normStats(await annotationApi.stats())
  } catch {
    /* 统计失败不影响标注 */
  }
}

// ---------------------------------------------------------------- 待标注
const pend = ref<any[]>([])
const pPage = reactive({ page: 1, size: 20, total: 0 })
const pq = ref('')
/** Agent 模糊搜索：名称、标识或类型（问数主 Agent / 记忆 Agent / 扩展 Agent） */
const pAgent = ref('')
/** 只看某个抽样批次 */
const sampleId = ref<number | null>(null)
const pLoading = ref(true)
const pFailed = ref(false)
const pSearching = computed(() => !!(pq.value.trim() || pAgent.value.trim()))

async function loadPending(page = pPage.page) {
  pLoading.value = true
  try {
    const p = await annotationApi.candidates({
      source: source.value, q: pq.value.trim(), agent: pAgent.value.trim(), sampleId: sampleId.value, page, size: pPage.size,
    })
    pend.value = p.records
    pPage.page = p.page
    pPage.total = p.total
    pFailed.value = false
  } catch {
    pFailed.value = true
  } finally {
    pLoading.value = false
  }
}
function setSource(s: 'eval' | 'turn') {
  if (source.value === s) return
  source.value = s
  // 抽样批次只属于一种来源，换来源就不再只看这一批
  if (curSample.value && curSample.value.source !== s) sampleId.value = null
  pend.value = []
  loadPending(1)
}
function clearPendingSearch() {
  pq.value = ''
  pAgent.value = ''
  loadPending(1)
}
/** 参与过这条记录的 Agent 的悬停说明 */
function agentTitle(a: AgentBrief) {
  return (AGENT_KIND_LABEL[a.kind] || a.kind) + (a.identifier ? ' · ' + a.identifier : '')
}

// ---------------------------------------------------------------- 抽样批次
const samples = ref<AnnotationSample[]>([])
const curSample = computed(() => samples.value.find((s) => s.id === sampleId.value) || null)
const sampleOpts = computed(() => samples.value.map((s) => ({
  label: s.name, value: s.id, sub: `${s.source === 'eval' ? '模型评测' : '回合'} · 已标 ${s.done}/${s.total}`,
})))
async function loadSamples() {
  try {
    samples.value = await annotationApi.samples()
    if (sampleId.value && !curSample.value) sampleId.value = null
  } catch {
    /* 抽样批次取不到不影响标注 */
  }
}
function pickSample(id: number | null) {
  sampleId.value = id
  const s = curSample.value
  if (s && s.source !== source.value) source.value = s.source === 'eval' ? 'eval' : 'turn'
  loadPending(1)
}
function pctText(v: any) {
  const n = Number(v)
  return isNaN(n) ? '-' : String(Number(n.toFixed(2)))
}
/** 按比例本该抽的条数比实际多，说明抽样时设了单批上限 */
function sampleCapped(s: AnnotationSample) {
  return s.total < samplePick(s.poolSize, Number(s.percent), Number.MAX_SAFE_INTEGER)
}
function donePct(s: AnnotationSample) {
  return s.total ? Math.min(100, Math.round((s.done / s.total) * 100)) : 0
}
async function removeSample(s: AnnotationSample) {
  const ok = await confirm({
    title: '删除抽样批次', message: `删除「${s.name}」？只删除这个批次，已经做过的标注都会保留。`, danger: true, okText: '删除',
  })
  if (!ok) return
  try {
    await annotationApi.removeSample(s.id)
    toast.success('已删除抽样批次')
    if (sampleId.value === s.id) sampleId.value = null
    await loadSamples()
    loadPending(1)
  } catch {
    /* 错误已提示 */
  }
}

// 抽样弹窗
const DAY_OPTS = [
  { label: '最近 7 天', value: 7 },
  { label: '最近 30 天', value: 30 },
  { label: '最近 90 天', value: 90 },
  { label: '不限', value: 0 },
]
const PCT_CHIPS = [5, 10, 20, 50]
const agentList = ref<AgentBrief[]>([])
const sm = reactive({
  open: false, source: 'turn' as 'turn' | 'eval', agentId: '', days: 30,
  percent: 10 as number | string | null, limit: 100 as number | string | null, name: '',
  pool: null as number | null, capped: false, previewing: false, saving: false,
})
const agentSelectOpts = computed(() => [
  { label: '全部 Agent', value: '', sub: '不限 Agent' },
  ...agentList.value.map((a) => ({ label: a.name, value: a.id, sub: agentTitle(a) })),
])
const smPct = computed(() => Number(sm.percent))
const smLimit = computed(() => Number(sm.limit))
const smValid = computed(() => smPct.value >= 0.1 && smPct.value <= 100 && Number.isInteger(smLimit.value) && smLimit.value >= 1 && smLimit.value <= 1000)
const smPick = computed(() => (smValid.value ? samplePick(sm.pool || 0, smPct.value, smLimit.value) : 0))
/** 不填名称时自动起的名字（和后端一致） */
const smAutoName = computed(() => {
  const a = agentList.value.find((x) => x.id === sm.agentId)
  return `${a ? a.name : '全部 Agent'} · ${sm.days ? '最近 ' + sm.days + ' 天' : '不限时间'} · ${smValid.value ? pctText(smPct.value) : '?'}%`
})
let previewSeq = 0
async function previewSample() {
  const seq = ++previewSeq
  sm.previewing = true
  try {
    const r = await annotationApi.samplePreview({ source: sm.source, agentId: sm.agentId, days: sm.days })
    if (seq !== previewSeq) return
    sm.pool = Number(r?.pool) || 0
    sm.capped = !!r?.capped
  } catch {
    if (seq === previewSeq) sm.pool = null
  } finally {
    if (seq === previewSeq) sm.previewing = false
  }
}
// 来源、Agent、时间范围一变就重新数一下符合条件的记录
const smKey = computed(() => (sm.open ? `${sm.source}|${sm.agentId}|${sm.days}` : ''))
watch(smKey, (k) => {
  if (k) previewSample()
})
async function openSample() {
  Object.assign(sm, {
    source: source.value, agentId: '', days: 30, percent: 10, limit: 100, name: '',
    pool: null, capped: false, previewing: true, saving: false,
  })
  sm.open = true
  if (!agentList.value.length) {
    try {
      agentList.value = await annotationApi.agents()
    } catch {
      /* 取不到 Agent 时仍可按「全部 Agent」抽 */
    }
  }
}
async function createSample() {
  if (!smValid.value) {
    toast.warning('抽样比例在 0.1% ~ 100% 之间，最多抽 1 ~ 1000 条')
    return
  }
  sm.saving = true
  try {
    const s = await annotationApi.createSample({
      source: sm.source, agentId: sm.agentId || undefined, days: sm.days,
      percent: smPct.value, limit: smLimit.value, name: sm.name.trim() || undefined,
    })
    sm.open = false
    toast.success(`已随机抽出 ${s.total} 条，下面只显示这一批`)
    await loadSamples()
    pq.value = ''
    pAgent.value = ''
    sampleId.value = s.id
    source.value = s.source === 'eval' ? 'eval' : 'turn'
    pend.value = []
    loadPending(1)
  } catch {
    /* 错误已提示 */
  } finally {
    sm.saving = false
  }
}

// ---------------------------------------------------------------- 已标注
const done = ref<Annotation[]>([])
const dPage = reactive({ page: 1, size: 20, total: 0 })
const dFilter = reactive({ mode: null as string | null, label: '' })
const dq = ref('')
const dAgent = ref('')
const dSearching = computed(() => !!(dq.value.trim() || dAgent.value.trim()))
const dLoading = ref(false)
const dLoaded = ref(false)
const dFailed = ref(false)
const MODE_OPTS = [
  { label: '基于模型评测', value: 'eval' },
  { label: '直接基于回合', value: 'turn' },
]

async function loadDone(page = dPage.page) {
  dLoading.value = true
  try {
    const p = await annotationApi.list({
      mode: dFilter.mode || '', label: dFilter.label, q: dq.value.trim(), agent: dAgent.value.trim(), page, size: dPage.size,
    })
    done.value = p.records
    dPage.page = p.page
    dPage.total = p.total
    dFailed.value = false
  } catch {
    dFailed.value = true
  } finally {
    dLoading.value = false
    dLoaded.value = true
  }
}
function setLabelFilter(v: string) {
  dFilter.label = v
  loadDone(1)
}
function clearDoneSearch() {
  dq.value = ''
  dAgent.value = ''
  loadDone(1)
}
function agentNames(list?: AgentBrief[] | null) {
  return (list || []).map((a) => a.name).join('、')
}
function switchTab(t: 'pending' | 'done') {
  tab.value = t
  if (t === 'done' && !dLoaded.value) loadDone(1)
}
function annQuestion(a: Annotation): string {
  return a.question || a.turn?.question || a.turnQuestion || '回合 #' + a.turnId
}
function markSummary(marks?: ReplyMark[] | null): string {
  return (marks || []).map((m) => (KIND_META[m.kind]?.label || m.kind) + '：' + m.quote).join('\n')
}
function annotatorName(a: Annotation): string {
  return a.annotator?.displayName || a.annotatorName || (a.annotatorId ? '用户 #' + a.annotatorId : '-')
}

async function removeAnnotation(a: Annotation) {
  const ok = await confirm({ title: '删除标注', message: '确定删除这条人工标注吗？已经沉淀到记忆库或评测集的内容不会被删除。', danger: true, okText: '删除' })
  if (!ok) return
  try {
    await annotationApi.remove(a.id)
    toast.success('已删除')
    await loadDone(done.value.length === 1 && dPage.page > 1 ? dPage.page - 1 : dPage.page)
    loadStats()
    if (samples.value.length) loadSamples()
  } catch {
    /* 错误已提示 */
  }
}

// ---------------------------------------------------------------- 标注抽屉
const QUICK_TAGS = ['意图错', '口径错', 'SQL 错', '筛选错', '数据不准', '话术差']
function blankForm() {
  return {
    score: null as number | null, label: '', tags: [] as string[], agree: null as boolean | null,
    comment: '', correctedReply: '', correctedSql: '', toMemory: false, toCase: false,
  }
}
const form = reactive(blankForm())
const drawer = reactive({
  open: false, loading: false, saving: false,
  id: null as number | null, mode: 'turn', evalResultId: null as number | null,
  turnId: 0, sessionId: null as string | null,
  result: null as any, turn: null as any, brief: null as any,
  /** 这条标注在回复内容上的片段标注（问答页上划词打的，这里只读） */
  marks: [] as ReplyMark[],
  /** 用户手动动过「沉淀到记忆库」后就不再自动勾选 */
  memoryTouched: false,
})

const ctxQuestion = computed(() => drawer.turn?.question || drawer.result?.question || drawer.brief?.question || '')
const ctxIntent = computed(() => drawer.turn?.intent || drawer.result?.intent || drawer.brief?.intent || '')
const ctxAnswer = computed(() => drawer.turn?.answer || drawer.brief?.answer || '')
const ctxSteps = computed<any[]>(() => drawer.turn?.result?.sql_steps || [])
const ctxKpis = computed<any[]>(() => drawer.turn?.result?.kpis || [])
const ctxInsight = computed(() => drawer.turn?.result?.insight?.text || '')
const problemMarks = computed(() => drawer.marks.filter((m) => isProblem(m.kind)).length)
const hasCorrection = computed(() => !!(form.correctedReply.trim() || form.correctedSql.trim() || form.comment.trim() || problemMarks.value))

watch(hasCorrection, (v) => {
  if (!drawer.memoryTouched) form.toMemory = v
})
watch(() => form.correctedSql, (v) => {
  if (!v.trim()) form.toCase = false
})

function resetDrawer(patch: Record<string, any>) {
  Object.assign(form, blankForm())
  Object.assign(drawer, {
    open: true, loading: true, saving: false, id: null, mode: 'turn', evalResultId: null,
    turnId: 0, sessionId: null, result: null, turn: null, brief: null, memoryTouched: false, marks: [],
  }, patch)
}

/** 基于模型评测结果打标 */
async function openForEval(resultId: number, brief?: any) {
  resetDrawer({ mode: 'eval', evalResultId: resultId, turnId: brief?.turnId || 0, sessionId: brief?.sessionId || null, brief: brief || null, result: brief || null })
  try {
    const d: any = await evalApi.result(resultId)
    drawer.result = d && d.result ? d.result : brief || null
    drawer.turn = d && d.turn ? d.turn : null
    drawer.turnId = drawer.result?.turnId || drawer.turn?.id || drawer.turnId
    drawer.sessionId = drawer.result?.sessionId || drawer.turn?.sessionId || drawer.sessionId
  } catch {
    if (!brief) {
      drawer.open = false
      return
    }
  } finally {
    drawer.loading = false
  }
}

/** 直接基于问数回合打标 */
async function openForTurn(row: any) {
  resetDrawer({ mode: 'turn', turnId: row.id, sessionId: row.sessionId || null, brief: row })
  try {
    drawer.turn = await fetchTurn(row.id, row.sessionId)
  } finally {
    drawer.loading = false
  }
}

async function openEdit(a: Annotation) {
  resetDrawer({ id: a.id, mode: a.mode || 'turn', evalResultId: a.evalResultId ?? null, turnId: a.turnId, sessionId: a.sessionId || null, brief: { question: annQuestion(a) }, memoryTouched: !!a.memoryDocId, marks: Array.isArray(a.marks) ? a.marks : [] })
  Object.assign(form, {
    score: a.score ?? null, label: a.label || '', tags: Array.isArray(a.tags) ? [...a.tags] : [],
    agree: a.agreeWithModel ?? null, comment: a.comment || '', correctedReply: a.correctedReply || '',
    correctedSql: a.correctedSql || '', toMemory: !!a.memoryDocId, toCase: false,
  })
  try {
    if (a.evalResultId) {
      const d: any = await evalApi.result(a.evalResultId)
      drawer.result = d?.result || null
      drawer.turn = d?.turn || null
    }
    if (!drawer.turn) drawer.turn = await fetchTurn(a.turnId, a.sessionId)
  } catch {
    /* 上下文取不到时仍可编辑标注本身 */
  } finally {
    drawer.loading = false
  }
}

function toggleQuick(t: string) {
  form.tags = form.tags.includes(t) ? form.tags.filter((x) => x !== t) : [...form.tags, t]
}
function onRange(e: Event) {
  form.score = Number((e.target as HTMLInputElement).value)
}
function onMemoryToggle(e: Event) {
  drawer.memoryTouched = true
  form.toMemory = (e.target as HTMLInputElement).checked
}
function fillSql() {
  form.correctedSql = ctxSteps.value.map((s) => s.sql).filter((s) => !!s).join('\n\n')
}
function fillReply() {
  form.correctedReply = ctxAnswer.value
}

async function save() {
  if (!canAnnotate.value) return
  if (!drawer.turnId) {
    toast.error('找不到被标注的问数回合（可能已被删除），无法保存')
    return
  }
  if (!form.label) {
    toast.warning('请先选择标签：好 / 可接受 / 差')
    return
  }
  const raw: any = form.score
  const score = raw === null || raw === undefined || raw === '' || isNaN(Number(raw)) ? null : Math.max(0, Math.min(100, Math.round(Number(raw))))
  const body: AnnotationBody = {
    mode: drawer.mode,
    evalResultId: drawer.mode === 'eval' ? drawer.evalResultId : null,
    turnId: drawer.turnId,
    score,
    label: form.label,
    tags: form.tags,
    agreeWithModel: drawer.mode === 'eval' ? form.agree : null,
    comment: form.comment.trim(),
    correctedReply: form.correctedReply.trim(),
    correctedSql: form.correctedSql.trim(),
    toMemory: form.toMemory && hasCorrection.value,
    toCase: form.toCase && !!form.correctedSql.trim(),
  }
  drawer.saving = true
  try {
    if (drawer.id) await annotationApi.update(drawer.id, body)
    else await annotationApi.create(body)
    drawer.open = false
    toast.success(body.toMemory ? '标注已保存，修正内容已沉淀到用户记忆库' : '标注已保存')
    loadStats()
    if (samples.value.length) loadSamples()
    if (tab.value === 'pending') loadPending(pend.value.length === 1 && pPage.page > 1 ? pPage.page - 1 : pPage.page)
    if (dLoaded.value) loadDone(dPage.page)
  } catch {
    /* 错误已提示 */
  } finally {
    drawer.saving = false
  }
}

onMounted(async () => {
  loadStats()
  loadPending(1)
  loadSamples()
  // 从评测结果抽屉跳过来：/annotations?resultId=123
  const rid = Number(route.query.resultId)
  if (rid) {
    router.replace({ query: {} })
    await openForEval(rid)
  }
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title"><Tags class="title-ico" /> 人工打标</h1>
        <p class="page-sub">复核模型评测的结论，或直接给问数回合打分、打标签、写修正。修正内容可以沉淀到用户记忆库，带修正 SQL 的还可以加入评测集。</p>
      </div>
      <div class="page-actions">
        <a class="btn" :href="exportUrl" download style="text-decoration: none"><Download /> 导出 CSV</a>
        <RouterLink class="btn" to="/evals" style="text-decoration: none">评测任务</RouterLink>
      </div>
    </div>

    <div class="stat-row">
      <div class="card stat">
        <div class="stat-label">已标注</div><div class="stat-value">{{ stats.total }}</div>
        <div v-if="stats.marks" class="tiny muted">其中 {{ stats.marks }} 条在回复上划了词</div>
      </div>
      <div v-for="l in LABELS" :key="l.value" class="card stat">
        <div class="stat-label"><span class="tag" :class="l.tag">{{ l.label }}</span></div>
        <div class="stat-value">{{ stats.by[l.value] || 0 }}</div>
      </div>
      <div class="card stat"><div class="stat-label">人工平均分</div><div class="stat-value">{{ stats.avg === null ? '-' : fmtScore(stats.avg) }}</div></div>
      <div class="card stat">
        <div class="stat-label">与模型结论一致率</div>
        <div class="stat-value">{{ stats.agree === null ? '-' : fmtScore(stats.agree) + '%' }}</div>
      </div>
    </div>

    <div class="tabs" role="tablist">
      <button :class="{ active: tab === 'pending' }" role="tab" :aria-selected="tab === 'pending'" @click="switchTab('pending')">
        待标注 <span class="count">{{ pPage.total }}</span>
      </button>
      <button :class="{ active: tab === 'done' }" role="tab" :aria-selected="tab === 'done'" @click="switchTab('done')">
        已标注 <span class="count">{{ dLoaded ? dPage.total : stats.total }}</span>
      </button>
    </div>

    <!-- ============================ 待标注 ============================ -->
    <template v-if="tab === 'pending'">
      <div class="toolbar">
        <div class="segmented" role="tablist" aria-label="待标注来源">
          <button :class="{ active: source === 'eval' }" role="tab" :aria-selected="source === 'eval'" @click="setSource('eval')">基于模型评测</button>
          <button :class="{ active: source === 'turn' }" role="tab" :aria-selected="source === 'turn'" @click="setSource('turn')">直接基于回合</button>
        </div>
        <SearchInput v-model="pq" placeholder="搜索问题，空格分隔多个词" width="230px" @search="loadPending(1)" />
        <SearchInput v-model="pAgent" placeholder="搜索 Agent" width="160px" @search="loadPending(1)" />
        <div v-if="samples.length" style="width: 230px">
          <Select :model-value="sampleId" :options="sampleOpts" placeholder="全部记录（不限抽样批次）" clearable searchable size="sm" @change="pickSample" />
        </div>
        <span class="spacer" />
        <button v-if="canAnnotate" class="btn btn-sm" @click="openSample"><Shuffle /> 按比例抽样</button>
      </div>

      <div v-if="curSample" class="sample-bar">
        <Shuffle class="sb-ico" />
        <div class="sb-main">
          <div class="sb-title ellipsis" :title="curSample.name">抽样批次：{{ curSample.name }}</div>
          <div class="tiny muted">
            {{ curSample.source === 'eval' ? '模型评测结果' : '问数回合' }} · {{ curSample.agentName || '全部 Agent' }} ·
            {{ curSample.days ? '最近 ' + curSample.days + ' 天' : '不限时间' }} · 从 {{ curSample.poolSize }} 条里随机抽了 {{ curSample.total }} 条（按 {{ pctText(curSample.percent) }}%<template v-if="sampleCapped(curSample)">，抽样时设了最多 {{ curSample.total }} 条</template>）
            <template v-if="curSample.creator?.displayName"> · {{ curSample.creator.displayName }}</template> · {{ ago(curSample.createdAt) }}
          </div>
        </div>
        <div class="sb-progress">
          <div class="sb-track" role="progressbar" :aria-valuenow="curSample.done" aria-valuemin="0" :aria-valuemax="curSample.total" aria-label="这一批的标注进度">
            <div class="sb-fill" :style="{ width: donePct(curSample) + '%' }" />
          </div>
          <span class="small nowrap">已标注 <b>{{ curSample.done }}</b> / {{ curSample.total }}</span>
        </div>
        <button class="btn btn-sm" @click="pickSample(null)">看全部记录</button>
        <button v-if="canAnnotate" class="icon-btn danger" title="删除这个抽样批次（已做的标注保留）" @click="removeSample(curSample)"><Trash2 /></button>
      </div>
      <p v-else class="small muted list-hint">{{ source === 'eval' ? '模型已评测、还没有人工复核的结果' : '执行成功、还没有标注过的问数回合' }}</p>

      <div v-if="pLoading && !pend.length" class="skeleton" style="height: 200px" />
      <div v-else-if="pFailed" class="card">
        <Empty title="待标注列表加载失败"><button class="btn" @click="loadPending(1)"><RefreshCw /> 重试</button></Empty>
      </div>
      <div v-else-if="!pend.length" class="card">
        <Empty
          v-if="pSearching" :icon="Search" title="没有匹配的记录"
          :description="`没有${pq.trim() ? '问题里包含「' + pq.trim() + '」' : ''}${pq.trim() && pAgent.trim() ? '、' : ''}${pAgent.trim() ? '「' + pAgent.trim() + '」参与过' : ''}的待标注记录${curSample ? '（只在这一批里找）' : ''}。`"
        ><button class="btn" @click="clearPendingSearch">清空搜索</button></Empty>
        <Empty v-else-if="curSample" :icon="Tags" title="这一批已经全部标注完了" description="可以再抽一批，或者点「看全部记录」。" />
        <Empty
          v-else :icon="Tags" title="没有待标注的内容"
          :description="source === 'eval' ? '先在「问数评测」里跑一批评测，这里会列出等待人工复核的结果。' : '去「智能问数」问几个问题，成功的回合会出现在这里。'"
        />
      </div>
      <template v-else>
        <div class="table-wrap" :style="{ opacity: pLoading ? 0.6 : 1 }">
          <table class="table">
            <thead>
              <tr v-if="source === 'eval'"><th>问题</th><th>意图</th><th>参与的 Agent</th><th class="num">模型评分</th><th>模型结论</th><th>评测时间</th><th class="actions">操作</th></tr>
              <tr v-else><th>问题</th><th>意图</th><th>参与的 Agent</th><th>回答摘要</th><th>提问时间</th><th class="actions">操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="r in pend" :key="source + ':' + r.id">
                <td style="max-width: 320px">
                  <div class="clamp-2" :title="r.question">
                    <template v-for="(s, i) in markWords(r.question || '回合 #' + (r.turnId || r.id), pq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
                  </div>
                </td>
                <td>
                  <span v-if="r.intent" class="tag" :class="INTENT_TAG[r.intent]">{{ INTENT_LABEL[r.intent] || r.intent }}</span>
                  <span v-else class="faint">-</span>
                </td>
                <td><AgentTags :agents="r.agents" :q="pAgent" /></td>
                <template v-if="source === 'eval'">
                  <td class="num">
                    <span class="tag" :class="r.passed === true ? 'tag-green' : r.passed === false ? 'tag-red' : ''">{{ fmtScore(r.score) }}</span>
                  </td>
                  <td style="max-width: 360px"><div class="clamp-2 small muted">{{ r.summary || '-' }}</div></td>
                </template>
                <td v-else style="max-width: 420px"><div class="clamp-2 small muted">{{ r.answer || '-' }}</div></td>
                <td class="small muted nowrap" :title="fmtTime(r.createdAt)">{{ ago(r.createdAt) }}</td>
                <td class="actions">
                  <button class="btn btn-sm btn-soft" @click="source === 'eval' ? openForEval(r.id, r) : openForTurn(r)"><Tags /> {{ canAnnotate ? '标注' : '查看' }}</button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <Pagination :page="pPage.page" :size="pPage.size" :total="pPage.total" @change="loadPending" />
      </template>
    </template>

    <!-- ============================ 已标注 ============================ -->
    <template v-else>
      <div class="toolbar">
        <div style="width: 170px">
          <Select v-model="dFilter.mode" :options="MODE_OPTS" placeholder="全部来源" clearable size="sm" @change="loadDone(1)" />
        </div>
        <div class="segmented" role="tablist" aria-label="按标签过滤">
          <button :class="{ active: dFilter.label === '' }" role="tab" :aria-selected="dFilter.label === ''" @click="setLabelFilter('')">全部</button>
          <button
            v-for="l in LABELS" :key="l.value" :class="{ active: dFilter.label === l.value }"
            role="tab" :aria-selected="dFilter.label === l.value" @click="setLabelFilter(l.value)"
          >{{ l.label }}</button>
        </div>
        <SearchInput v-model="dq" placeholder="搜索问题" width="200px" @search="loadDone(1)" />
        <SearchInput v-model="dAgent" placeholder="搜索 Agent" width="160px" @search="loadDone(1)" />
      </div>

      <div v-if="dLoading && !done.length" class="skeleton" style="height: 200px" />
      <div v-else-if="dFailed" class="card">
        <Empty title="标注列表加载失败"><button class="btn" @click="loadDone(1)"><RefreshCw /> 重试</button></Empty>
      </div>
      <div v-else-if="!done.length" class="card">
        <Empty v-if="dSearching" :icon="Search" title="没有匹配的标注" description="换个关键词试试，Agent 可以搜名称、标识或类型。">
          <button class="btn" @click="clearDoneSearch">清空搜索</button>
        </Empty>
        <Empty v-else title="还没有人工标注" description="在「待标注」里挑一条开始。" />
      </div>
      <template v-else>
        <div class="table-wrap" :style="{ opacity: dLoading ? 0.6 : 1 }">
          <table class="table">
            <thead>
              <tr><th>问题</th><th>来源</th><th>标签</th><th class="num">评分</th><th>问题标签</th><th>沉淀记忆</th><th>标注人</th><th>时间</th><th class="actions">操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="a in done" :key="a.id">
                <td style="max-width: 300px">
                  <div class="clamp-2" :title="annQuestion(a)">
                    <template v-for="(s, i) in markWords(annQuestion(a), dq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
                  </div>
                  <div v-if="a.comment" class="tiny muted ellipsis" :title="a.comment">意见：{{ a.comment }}</div>
                  <div v-if="(a.agents || []).length" class="tiny muted ellipsis" :title="agentNames(a.agents)">
                    Agent：<template v-for="(s, i) in markWords(agentNames(a.agents), dAgent)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
                  </div>
                </td>
                <td><span class="tag" :class="a.mode === 'eval' ? 'tag-purple' : 'tag-blue'">{{ a.mode === 'eval' ? '模型评测' : '回合' }}</span></td>
                <td><span class="tag" :class="labelMeta(a.label).tag">{{ labelMeta(a.label).label }}</span></td>
                <td class="num">{{ fmtScore(a.score) }}</td>
                <td>
                  <span v-for="t in a.tags || []" :key="t" class="tag" style="margin-right: 4px">{{ t }}</span>
                  <span v-if="(a.marks || []).length" class="tag tag-outline" :title="markSummary(a.marks)">片段 {{ (a.marks || []).length }} 处</span>
                  <span v-if="!(a.tags || []).length && !(a.marks || []).length" class="faint">-</span>
                </td>
                <td>
                  <span v-if="a.memoryDocId" class="tag tag-green">已沉淀</span>
                  <span v-else class="faint">-</span>
                </td>
                <td class="small">{{ annotatorName(a) }}</td>
                <td class="small muted nowrap" :title="fmtTime(a.updatedAt || a.createdAt)">{{ ago(a.updatedAt || a.createdAt) }}</td>
                <td class="actions">
                  <button class="icon-btn" :title="canAnnotate ? '编辑标注' : '查看标注'" @click="openEdit(a)"><Pencil /></button>
                  <button v-if="canAnnotate" class="icon-btn danger" title="删除标注" @click="removeAnnotation(a)"><Trash2 /></button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <Pagination :page="dPage.page" :size="dPage.size" :total="dPage.total" @change="loadDone" />
      </template>
    </template>

    <!-- ============================ 抽样 ============================ -->
    <Modal :open="sm.open" title="按比例抽样" subtitle="从某个 Agent 参与过、还没有人工标注的记录里随机抽一批，抽完只看这一批来抽检" width="560px" @close="sm.open = false">
      <div class="field">
        <label>从哪里抽</label>
        <div class="segmented" role="radiogroup" aria-label="抽样来源">
          <button type="button" :class="{ active: sm.source === 'turn' }" role="radio" :aria-checked="sm.source === 'turn'" @click="sm.source = 'turn'">问数回合</button>
          <button type="button" :class="{ active: sm.source === 'eval' }" role="radio" :aria-checked="sm.source === 'eval'" @click="sm.source = 'eval'">模型评测结果</button>
        </div>
      </div>
      <div class="field">
        <label>Agent</label>
        <Select v-model="sm.agentId" :options="agentSelectOpts" searchable placeholder="全部 Agent" />
        <span class="hint">只抽这个 Agent 参与过的记录：问数主 Agent 答过的、扩展 Agent 审核过的、评测时打过分的。</span>
      </div>
      <div class="field">
        <label>时间范围</label>
        <div class="segmented" role="radiogroup" aria-label="时间范围">
          <button
            v-for="d in DAY_OPTS" :key="d.value" type="button" :class="{ active: sm.days === d.value }"
            role="radio" :aria-checked="sm.days === d.value" @click="sm.days = d.value"
          >{{ d.label }}</button>
        </div>
      </div>
      <div class="form-row">
        <div class="field">
          <label for="sm-pct">抽样比例（%）</label>
          <input id="sm-pct" v-model="sm.percent" class="input" type="number" min="0.1" max="100" step="0.1" />
          <div class="row wrap" style="gap: 6px">
            <button
              v-for="p in PCT_CHIPS" :key="p" type="button" class="tag quick" :class="{ 'tag-blue': smPct === p }"
              :aria-pressed="smPct === p" @click="sm.percent = p"
            >{{ p }}%</button>
          </div>
        </div>
        <div class="field">
          <label for="sm-limit">最多抽几条</label>
          <input id="sm-limit" v-model="sm.limit" class="input" type="number" min="1" max="1000" step="1" />
          <span class="hint">1 ~ 1000 条，比例算出来更多时按这个上限抽</span>
        </div>
      </div>
      <div class="field">
        <label for="sm-name">批次名称</label>
        <input id="sm-name" v-model="sm.name" class="input" maxlength="128" :placeholder="smAutoName" />
      </div>
      <div class="sm-preview" aria-live="polite">
        <LoaderCircle v-if="sm.previewing" class="spin" />
        <template v-else-if="sm.pool === null">没数出符合条件的记录，稍后再试。</template>
        <template v-else-if="!sm.pool">符合条件、还没有人工标注的记录是 0 条，换个 Agent 或放宽时间范围再试。</template>
        <template v-else>
          符合条件、还没有人工标注的有 <b>{{ sm.pool }}</b> 条{{ sm.capped ? '（只取最新的这些）' : '' }}，
          <template v-if="smValid">按 {{ pctText(smPct) }}% 会随机抽 <b>{{ smPick }}</b> 条。</template>
          <template v-else>请填好比例和上限。</template>
        </template>
      </div>
      <template #footer>
        <button class="btn" @click="sm.open = false">取消</button>
        <button class="btn btn-primary" :disabled="sm.saving || sm.previewing || !sm.pool || !smValid" @click="createSample">
          <LoaderCircle v-if="sm.saving" class="spin" /> 开始抽样
        </button>
      </template>
    </Modal>

    <!-- ============================ 标注抽屉 ============================ -->
    <Drawer
      :open="drawer.open" :title="drawer.id ? '编辑标注' : '人工标注'"
      :subtitle="drawer.mode === 'eval' ? '基于模型评测结果复核' : '直接基于问数回合'" width="760px" @close="drawer.open = false"
    >
      <div v-if="drawer.loading" class="skeleton" style="height: 220px" />
      <template v-else>
        <!-- 回合内容 -->
        <section class="ctx">
          <div class="ctx-head">
            <span class="bold">被标注的回合</span>
            <span v-if="ctxIntent" class="tag" :class="INTENT_TAG[ctxIntent]">{{ INTENT_LABEL[ctxIntent] || ctxIntent }}</span>
            <span class="spacer" />
            <button v-if="drawer.sessionId" class="link-btn small" @click="router.push('/chat/' + drawer.sessionId)"><ExternalLink /> 原会话</button>
          </div>
          <div class="kv"><span class="k">问题</span><span>{{ ctxQuestion || '（未取到）' }}</span></div>
          <div v-if="ctxKpis.length" class="kv">
            <span class="k">数字</span>
            <span class="row wrap" style="gap: 6px">
              <span v-for="(k, i) in ctxKpis" :key="i" class="tag">{{ k.label }} {{ k.value }}{{ k.unit || '' }}</span>
            </span>
          </div>
          <div class="kv top">
            <span class="k">话术</span>
            <div class="ctx-box"><MarkableText v-if="ctxAnswer" :source="ctxAnswer" target="answer" :marks="drawer.marks" compact /><span v-else class="faint">（未取到回答内容）</span></div>
          </div>
          <div v-if="ctxInsight && drawer.marks.some((m) => m.target === 'insight')" class="kv top">
            <span class="k">建议</span>
            <div class="ctx-box"><MarkableText :source="ctxInsight" target="insight" :marks="drawer.marks" compact /></div>
          </div>
          <details v-if="ctxSteps.length" class="ctx-sql" open>
            <summary>SQL 步骤（{{ ctxSteps.length }}）</summary>
            <div v-for="s in ctxSteps" :key="s.id" class="step">
              <div class="row small"><span class="bold">{{ s.title || s.id }}</span><span v-if="s.purpose" class="tag tag-mono">{{ s.purpose }}</span><span v-if="s.rows !== undefined" class="muted">{{ s.rows }} 行</span></div>
              <pre class="code-block">{{ s.sql }}</pre>
              <p v-if="s.explain" class="small muted">{{ s.explain }}</p>
            </div>
          </details>
          <div v-if="!drawer.turn" class="tiny muted" style="margin-top: 6px">没有取到完整回合（可能是别人的会话或已被删除），只显示列表里已有的信息。</div>
        </section>

        <!-- 模型评测结论 -->
        <section v-if="drawer.mode === 'eval' && drawer.result" class="ctx">
          <div class="ctx-head">
            <span class="bold">模型评测结论</span>
            <span class="tag" :class="drawer.result.passed === true ? 'tag-green' : drawer.result.passed === false ? 'tag-red' : ''">{{ fmtScore(drawer.result.score) }} 分</span>
            <span v-if="drawer.result.judgeModelRef" class="tiny muted">{{ drawer.result.judgeModelRef }}</span>
          </div>
          <p v-if="drawer.result.summary" class="small" style="line-height: 1.7">{{ drawer.result.summary }}</p>
          <ul v-if="(drawer.result.issues || []).length" class="issues">
            <li v-for="(it, i) in drawer.result.issues || []" :key="i"><span v-if="it.severity" class="tag">{{ it.severity }}</span> {{ it.description }}</li>
          </ul>
        </section>

        <!-- 标注表单 -->
        <div v-if="!canAnnotate" class="notice notice-warn">当前角色没有「人工打标」权限，只能查看。</div>
        <fieldset class="ann-form" :disabled="!canAnnotate">
          <div class="form-row">
            <div class="field">
              <label for="ann-score">人工评分（0-100）</label>
              <div class="row">
                <input id="ann-score" v-model.number="form.score" class="input" type="number" min="0" max="100" placeholder="可留空" style="width: 110px" />
                <input class="range" type="range" min="0" max="100" step="1" :value="form.score === null ? 0 : form.score" aria-label="人工评分滑块" @input="onRange" />
              </div>
            </div>
            <div class="field">
              <label>标签 <span class="req">*</span></label>
              <div class="segmented" role="radiogroup" aria-label="标签">
                <button
                  v-for="l in LABELS" :key="l.value" type="button" :class="{ active: form.label === l.value }"
                  role="radio" :aria-checked="form.label === l.value" @click="form.label = l.value"
                >{{ l.label }}</button>
              </div>
            </div>
          </div>

          <div v-if="drawer.mode === 'eval'" class="field">
            <label>是否认可模型的评测结论</label>
            <div class="segmented" role="radiogroup" aria-label="是否认可模型结论">
              <button type="button" :class="{ active: form.agree === true }" role="radio" :aria-checked="form.agree === true" @click="form.agree = true">认可</button>
              <button type="button" :class="{ active: form.agree === false }" role="radio" :aria-checked="form.agree === false" @click="form.agree = false">不认可</button>
              <button type="button" :class="{ active: form.agree === null }" role="radio" :aria-checked="form.agree === null" @click="form.agree = null">不表态</button>
            </div>
          </div>

          <div class="field">
            <label>问题标签</label>
            <TagsInput v-model="form.tags" placeholder="输入后回车添加，或点下面的常用项" :disabled="!canAnnotate" />
            <div class="row wrap" style="gap: 6px">
              <button
                v-for="t in QUICK_TAGS" :key="t" type="button" class="tag quick" :class="{ 'tag-blue': form.tags.includes(t) }"
                :aria-pressed="form.tags.includes(t)" @click="toggleQuick(t)"
              >{{ t }}</button>
            </div>
          </div>

          <div v-if="drawer.marks.length" class="field">
            <label>回复上的片段标注（{{ drawer.marks.length }} 处）<span class="tiny muted" style="font-weight: 400">在问答页上划词标的，上面的回复里已高亮；要修改请回原会话</span></label>
            <ul class="marks">
              <li v-for="m in drawer.marks" :key="m.id">
                <span class="tag" :class="kindTag(m.kind)">{{ KIND_META[m.kind]?.label || m.kind }}</span>
                <span v-if="m.target !== 'answer'" class="tag tag-outline">{{ TARGET_LABEL[m.target] }}</span>
                <span>「{{ m.quote }}」<template v-if="m.comment">：{{ m.comment }}</template><template v-if="m.correction">；应为：{{ m.correction }}</template></span>
              </li>
            </ul>
          </div>
          <div class="field">
            <label for="ann-comment">人工意见</label>
            <textarea id="ann-comment" v-model="form.comment" class="textarea" rows="3" placeholder="哪里不对、正确的理解是什么。写得越具体，沉淀到记忆库后越有用。" />
          </div>
          <div class="field">
            <label for="ann-reply">修正后的回复 <button v-if="ctxAnswer" type="button" class="link-btn tiny" style="margin-left: auto" @click="fillReply">填入原回复再改</button></label>
            <textarea id="ann-reply" v-model="form.correctedReply" class="textarea" rows="4" placeholder="可选：这道题应该怎么回答" />
          </div>
          <div class="field">
            <label for="ann-sql">修正后的 SQL <button v-if="ctxSteps.length" type="button" class="link-btn tiny" style="margin-left: auto" @click="fillSql">填入原 SQL 再改</button></label>
            <textarea id="ann-sql" v-model="form.correctedSql" class="textarea mono" rows="7" spellcheck="false" placeholder="可选：正确的 SQL。有了它才能加入评测集做结果比对。" />
          </div>

          <div class="sinks">
            <label class="check">
              <input type="checkbox" :checked="form.toMemory" :disabled="!hasCorrection" @change="onMemoryToggle" />
              <span>沉淀到用户记忆库<span class="tiny muted">（生成一条“纠错经验”，之后记忆 Agent 会拷贝到大模型记忆库）</span></span>
            </label>
            <label class="check">
              <input v-model="form.toCase" type="checkbox" :disabled="!form.correctedSql.trim()" />
              <span>加入评测集<span class="tiny muted">（需要修正后的 SQL，作为标准 SQL 做结果比对）</span></span>
            </label>
          </div>
        </fieldset>
      </template>
      <template #footer>
        <button class="btn" @click="drawer.open = false">{{ canAnnotate ? '取消' : '关闭' }}</button>
        <button v-if="canAnnotate" class="btn btn-primary" :disabled="drawer.saving || drawer.loading" @click="save">
          <LoaderCircle v-if="drawer.saving" class="spin" /> 保存标注
        </button>
      </template>
    </Drawer>
  </div>
</template>

<style scoped>
.title-ico { width: 20px; height: 20px; color: var(--primary-text); }
.stat-row { display: grid; grid-template-columns: repeat(6, minmax(0, 1fr)); gap: 12px; margin-bottom: 14px; }
.ctx { border: 1px solid var(--border); border-radius: var(--radius-md); padding: 12px 14px; margin-bottom: 14px; background: var(--bg-muted); }
.ctx-head { display: flex; align-items: center; gap: 8px; margin-bottom: 10px; }
.kv { display: flex; gap: 10px; margin-bottom: 8px; line-height: 1.6; }
.kv.top { align-items: flex-start; }
.kv .k { flex-shrink: 0; width: 36px; color: var(--text-3); font-size: calc(var(--fs) - 0.5px); }
.ctx-box { flex: 1; min-width: 0; max-height: 220px; overflow: auto; padding: 8px 10px; border-radius: var(--radius); background: var(--bg-elev); border: 1px solid var(--border); }
.ctx-sql summary { cursor: pointer; font-weight: 600; font-size: calc(var(--fs) - 0.5px); color: var(--text-2); padding: 4px 0; }
.step { margin-top: 8px; }
.step .code-block { margin: 6px 0 4px; max-height: 240px; }
.issues { margin: 8px 0 0; padding-left: 18px; line-height: 1.9; font-size: calc(var(--fs) - 0.5px); color: var(--text-2); }
.ann-form { border: none; padding: 0; margin: 0; min-width: 0; }
.range { flex: 1; accent-color: var(--primary); min-width: 0; }
.quick { cursor: pointer; }
.quick:hover { border-color: var(--border-strong); }
.marks { margin: 0; padding: 0; list-style: none; display: flex; flex-direction: column; gap: 6px; font-size: calc(var(--fs) - 0.5px); line-height: 1.6; }
.marks li { display: flex; align-items: flex-start; gap: 6px; padding: 6px 8px; border-radius: var(--radius); background: var(--bg-muted); overflow-wrap: anywhere; }
.marks .tag { flex-shrink: 0; }
.sinks { display: flex; flex-direction: column; gap: 10px; padding: 12px 14px; border-radius: var(--radius-md); border: 1px dashed var(--border-strong); }
.sinks .check { align-items: flex-start; }
.sinks .check input { margin-top: 3px; flex-shrink: 0; }
.list-hint { margin: -4px 0 10px; }
mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
.sample-bar { display: flex; align-items: center; gap: 12px; padding: 10px 14px; margin-bottom: 12px; border-radius: var(--radius-md); border: 1px solid var(--primary-soft-2); background: var(--primary-soft); }
.sb-ico { width: 18px; height: 18px; color: var(--primary-text); flex-shrink: 0; }
.sb-main { flex: 1; min-width: 0; }
.sb-title { font-weight: 600; color: var(--primary-text); }
.sb-progress { display: flex; align-items: center; gap: 8px; flex-shrink: 0; }
.sb-track { width: 120px; height: 6px; border-radius: 3px; background: var(--bg-elev); overflow: hidden; }
.sb-fill { height: 100%; background: var(--primary); border-radius: 3px; transition: width 0.3s; }
.sm-preview { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; padding: 10px 12px; border-radius: var(--radius-md); background: var(--bg-muted); font-size: calc(var(--fs) - 0.5px); line-height: 1.7; min-height: 42px; }
.sm-preview svg { width: 15px; height: 15px; }
@media (max-width: 900px) {
  .sample-bar { flex-wrap: wrap; }
  .sb-main { flex-basis: 100%; }
}
@media (max-width: 1100px) {
  .stat-row { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}
@media (max-width: 760px) {
  .stat-row { grid-template-columns: 1fr 1fr; }
}
</style>
