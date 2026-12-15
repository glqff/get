<script setup lang="ts">
/**
 * RSI 自迭代：以 benchmark 评测得分为目标函数，让记忆 Agent 依据失败用例提出候选记忆 →
 * 带候选重放评测 → 分数提升才采纳、否则否决，循环若干轮。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ArrowDown, ArrowRight, ArrowUp, CalendarClock, Check, Info, LoaderCircle, Minus, Plus, RefreshCcw, RefreshCw, Repeat, Search, Settings2, Square, X } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Switch from '@/components/ui/Switch.vue'
import Drawer from '@/components/ui/Drawer.vue'
import Select from '@/components/ui/Select.vue'
import Empty from '@/components/ui/Empty.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import AgentTags from '@/components/eval/AgentTags.vue'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import ChartView from '@/components/chart/ChartView.vue'
import type { ChartSpec } from '@/components/chart/chartOptions'
import { confirm, toast } from '@/components/ui/toast'
import { useAuth } from '@/stores/auth'
import { agentsMatch, evalApi, fmtScore, type EvalTask } from '@/api/eval'
import { MEMORY_CATEGORY, RSI_STATUS, rsiApi, type RsiIteration, type RsiRun, type RsiSchedule } from '@/api/rsi'
import { ago, duration, fmtTime, kfmt, markWords, matchWords } from '@/utils/format'

const auth = useAuth()
const router = useRouter()
const canRun = computed(() => auth.can('rsi:run'))

const loading = ref(true)
const failed = ref(false)
const runs = ref<RsiRun[]>([])
const tasks = ref<EvalTask[]>([])
/** 名称模糊搜索（名称、结论、评测任务名）、Agent 模糊搜索 */
const rq = ref('')
const ra = ref('')
const rSearching = computed(() => !!(rq.value.trim() || ra.value.trim()))
const shownRuns = computed(() => runs.value.filter((r) => matchWords(`${r.name} ${r.summary || ''} ${taskName(r.evalTaskId)}`, rq.value) && agentsMatch(r.agents, ra.value)))
function clearRunSearch() {
  rq.value = ''
  ra.value = ''
}
let timer: any = null

const STEPS = [
  { title: '基线评测', desc: '用 benchmark 评测集把问题重新问一遍，平均分就是这次迭代的目标函数。' },
  { title: '提出候选记忆', desc: '记忆 Agent 读未通过的用例与评语，写出候选记忆（术语、口径、SQL 范式、纠错经验）。' },
  { title: '带候选重放', desc: '候选记忆只在这次验证里生效，再跑一遍评测集，得到新的平均分。' },
  { title: '提升才采纳', desc: '分数明显提升就把候选转为生效并留下版本记录；否则整批否决，记忆库不变。' },
]

const benchOptions = computed(() => tasks.value
  .filter((t) => t.mode === 'benchmark')
  .map((t) => ({ label: t.name, value: t.id, sub: `及格分 ${t.passScore} · ${t.judgeModelRef}` })))

function taskName(id: number): string {
  const t = tasks.value.find((x) => x.id === id)
  if (t) return t.name
  const r = runs.value.find((x) => x.evalTaskId === id && x.evalTaskName)
  return r?.evalTaskName || '评测任务 #' + id
}
function num(v: any): number {
  const n = Number(v)
  return isFinite(n) ? n : 0
}
function delta(a: any, b: any): number | null {
  if (a === null || a === undefined || b === null || b === undefined) return null
  return +(num(b) - num(a)).toFixed(2)
}
function signed(d: number | null): string {
  if (d === null) return ''
  return (d > 0 ? '+' : '') + fmtScore(d)
}
function deltaClass(d: number | null): string {
  if (d === null || d === 0) return 'flat'
  return d > 0 ? 'up' : 'down'
}
const isActive = (r?: RsiRun | null) => !!r && r.status === 'running'

async function load() {
  loading.value = true
  try {
    const [rs, ts, sc] = await Promise.all([rsiApi.runs(), evalApi.tasks().catch(() => [] as EvalTask[]), rsiApi.schedule(true).catch(() => null)])
    runs.value = rs
    tasks.value = ts
    sched.value = sc
    failed.value = false
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

/** 有运行中的迭代时每 4 秒刷新列表；详情抽屉开着且在运行时一并刷新 */
async function tick() {
  if (!runs.value.some((r) => isActive(r))) return
  try {
    runs.value = await rsiApi.runs(true)
    if (detail.open && detail.run && isActive(detail.run)) {
      const d = await rsiApi.get(detail.run.id, true)
      detail.run = d.run
      detail.iterations = d.iterations
    }
  } catch {
    /* 轮询失败忽略 */
  }
}

// ---------------- 每日定时 ----------------
// 每天按设定时间自动发起一次自迭代：以最后保存设置的人的身份运行；上一次还没跑完就跳过当天
const sched = ref<RsiSchedule | null>(null)
const schedForm = reactive({ open: false, busy: false, enabled: true, runTime: '02:00', evalTaskId: null as number | null, maxRounds: 3, targetScore: null as number | null })
function openSched() {
  const s = sched.value
  Object.assign(schedForm, {
    open: true, busy: false,
    // 从没保存过设置时，打开就默认勾上「开启」；保存过就照实显示
    enabled: s?.updatedByName ? s.enabled : true,
    runTime: s?.runTime || '02:00',
    evalTaskId: s?.evalTaskId ?? (benchOptions.value.length === 1 ? benchOptions.value[0].value : null),
    maxRounds: s?.maxRounds || 3,
    targetScore: s?.targetScore ?? null,
  })
}
async function saveSched() {
  if (!/^([01]\d|2[0-3]):[0-5]\d$/.test(schedForm.runTime || '')) return toast.warning('请选择每天几点运行')
  if (schedForm.enabled && !schedForm.evalTaskId) return toast.warning('请选择一个 benchmark 评测任务')
  const rounds = Math.round(Number(schedForm.maxRounds))
  if (!(rounds >= 1 && rounds <= 8)) return toast.warning('最大轮数需在 1 到 8 之间')
  const raw: any = schedForm.targetScore
  const target = raw === null || raw === undefined || raw === '' || isNaN(Number(raw)) ? null : Math.max(0, Math.min(100, Number(raw)))
  schedForm.busy = true
  try {
    await rsiApi.saveSchedule({ enabled: schedForm.enabled, runTime: schedForm.runTime, evalTaskId: schedForm.evalTaskId, maxRounds: rounds, targetScore: target })
    sched.value = await rsiApi.schedule(true)
    schedForm.open = false
    toast.success(schedForm.enabled ? `已开启：每天 ${schedForm.runTime} 自动自迭代一次` : '已关闭每日定时')
  } catch {
    /* 错误已提示 */
  } finally {
    schedForm.busy = false
  }
}

// ---------------- 发起 ----------------
const create = reactive({ open: false, busy: false, name: '', evalTaskId: null as number | null, maxRounds: 3, targetScore: null as number | null })
function openCreate() {
  Object.assign(create, { open: true, busy: false, name: '', evalTaskId: benchOptions.value.length === 1 ? benchOptions.value[0].value : null, maxRounds: 3, targetScore: null })
}
async function submitCreate() {
  if (!create.name.trim()) return toast.warning('请输入名称')
  if (!create.evalTaskId) return toast.warning('请选择一个 benchmark 评测任务')
  const rounds = Math.round(Number(create.maxRounds))
  if (!(rounds >= 1 && rounds <= 8)) return toast.warning('最大轮数需在 1 到 8 之间')
  const raw: any = create.targetScore
  const target = raw === null || raw === undefined || raw === '' || isNaN(Number(raw)) ? null : Math.max(0, Math.min(100, Number(raw)))
  const ok = await confirm({
    title: '发起 RSI 自迭代',
    message: `将对评测集做 1 次基线评测，之后最多 ${rounds} 轮「提出候选记忆 → 重放验证」。每轮都会重新执行评测集里的问题并调用模型，耗时和 token 消耗与用例数成正比。确定开始吗？`,
    okText: '开始',
  })
  if (!ok) return
  create.busy = true
  try {
    const r = await rsiApi.create({ name: create.name.trim(), evalTaskId: create.evalTaskId, maxRounds: rounds, targetScore: target })
    create.open = false
    toast.success('自迭代已开始')
    runs.value = await rsiApi.runs(true)
    if (r && r.id) openDetail(r)
  } catch {
    /* 错误已提示 */
  } finally {
    create.busy = false
  }
}

async function stop(r: RsiRun) {
  const ok = await confirm({ title: '停止自迭代', message: `确定停止「${r.name}」吗？已经采纳的记忆会保留，尚未验证完的候选会被否决。`, okText: '停止' })
  if (!ok) return
  try {
    await rsiApi.stop(r.id)
    toast.success('已请求停止')
    runs.value = await rsiApi.runs(true)
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 详情 ----------------
const detail = reactive({ open: false, loading: false, run: null as RsiRun | null, iterations: [] as RsiIteration[] })
async function openDetail(r: RsiRun) {
  Object.assign(detail, { open: true, loading: true, run: r, iterations: [] })
  try {
    const d = await rsiApi.get(r.id)
    detail.run = d.run && d.run.id ? d.run : r
    detail.iterations = d.iterations
  } catch {
    /* 错误已提示，保留列表里的信息 */
  } finally {
    detail.loading = false
  }
}

const scoreChart = computed<ChartSpec | null>(() => {
  const run = detail.run
  if (!run || run.baselineScore === null || run.baselineScore === undefined) return null
  const its = detail.iterations.filter((it) => it.scoreAfter !== null && it.scoreAfter !== undefined)
  if (!its.length) return null
  let best = num(run.baselineScore)
  const bestLine = [best]
  its.forEach((it) => {
    if (it.accepted && num(it.scoreAfter) > best) best = num(it.scoreAfter)
    bestLine.push(best)
  })
  return {
    type: 'line',
    alt_types: ['line'],
    title: '评测得分走势',
    x_label: '轮次',
    unit: '分',
    categories: ['基线', ...its.map((it) => `第 ${it.roundNo} 轮`)],
    series: [
      { name: '本轮验证得分', data: [num(run.baselineScore), ...its.map((it) => num(it.scoreAfter))] },
      { name: '采纳后的最佳分', data: bestLine },
    ],
  }
})

/** failures 的结构由后端决定，这里做宽松解析：数组 / {items|failures|cases: []} */
function failureList(f: any): { question: string; note: string; score: any }[] {
  let arr: any[] = []
  if (Array.isArray(f)) arr = f
  else if (f && Array.isArray(f.items)) arr = f.items
  else if (f && Array.isArray(f.failures)) arr = f.failures
  else if (f && Array.isArray(f.cases)) arr = f.cases
  return arr.map((x) => {
    if (typeof x === 'string') return { question: x, note: '', score: null }
    return {
      question: x?.question || x?.title || '用例 #' + (x?.case_id ?? x?.caseId ?? '?'),
      note: x?.judge?.summary || x?.summary || x?.reason || '',
      score: x?.judge?.score ?? x?.score ?? null,
    }
  })
}
function failureRaw(f: any): string {
  if (!f || failureList(f).length) return ''
  if (typeof f === 'string') return f
  if (Array.isArray(f)) return ''
  try {
    return JSON.stringify(f, null, 2)
  } catch {
    return ''
  }
}

onMounted(() => {
  load()
  timer = setInterval(tick, 4000)
})
onBeforeUnmount(() => clearInterval(timer))
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title"><RefreshCcw class="title-ico" /> RSI 自迭代</h1>
        <p class="page-sub">让大模型记忆库依据评测结果自我改进：以 benchmark 评测得分为目标函数，候选记忆只有在验证分数提升时才会被采纳。</p>
      </div>
      <div class="page-actions">
        <button class="btn" title="刷新" @click="load"><RefreshCw /> 刷新</button>
        <button v-if="canRun" class="btn btn-primary" @click="openCreate"><Plus /> 发起自迭代</button>
      </div>
    </div>

    <section class="card card-pad loop" aria-label="RSI 的四步循环">
      <ol class="loop-steps">
        <li v-for="(s, i) in STEPS" :key="s.title" class="loop-step">
          <div class="loop-top">
            <span class="loop-no">{{ i + 1 }}</span>
            <span class="loop-title">{{ s.title }}</span>
            <ArrowRight v-if="i < STEPS.length - 1" class="loop-arrow" aria-hidden="true" />
          </div>
          <p class="small muted">{{ s.desc }}</p>
        </li>
      </ol>
      <div class="loop-back"><Repeat /> 没到目标分且还有轮数时，带着新的失败用例回到第 2 步；每一轮都留有记录，采纳的记忆可以在「记忆库」里回滚。</div>
    </section>

    <!-- 每日定时 -->
    <section v-if="sched" class="card sched" :class="{ on: sched.enabled }" aria-label="每日定时自迭代">
      <CalendarClock class="sched-ico" aria-hidden="true" />
      <div class="sched-text">
        <div class="sched-title">
          每日定时
          <span class="tag" :class="sched.enabled ? 'tag-green' : ''">{{ sched.enabled ? '已开启' : '未开启' }}</span>
        </div>
        <div v-if="sched.enabled" class="small muted">
          每天 {{ sched.runTime }} 用「{{ sched.evalTaskName || '评测任务 #' + sched.evalTaskId }}」自迭代一次，最多 {{ sched.maxRounds }} 轮<template
            v-if="sched.targetScore !== null && sched.targetScore !== undefined">，到 {{ fmtScore(sched.targetScore) }} 分就停</template>；下次 {{ fmtTime(sched.nextRunAt) }}
        </div>
        <div v-else class="small muted">开启后每天按设定时间自动跑一次，不用手动发起。</div>
        <div v-if="sched.lastRunAt" class="tiny muted">上次到点 {{ fmtTime(sched.lastRunAt) }}：{{ sched.lastMessage || '—' }}</div>
        <div v-if="sched.lastRun" class="tiny muted">
          最近一次定时运行：<button class="link-btn tiny" @click="openDetail({ id: sched.lastRun.id, name: sched.lastRun.name } as RsiRun)">{{ sched.lastRun.name }}</button>
          {{ (RSI_STATUS[sched.lastRun.status] || { label: sched.lastRun.status }).label }}<template
            v-if="sched.lastRun.status !== 'running'">，{{ fmtScore(sched.lastRun.baselineScore) }} → {{ fmtScore(sched.lastRun.bestScore) }} 分，采纳 {{ sched.lastRun.acceptedCount || 0 }} 条</template>
        </div>
      </div>
      <button v-if="canRun" class="btn btn-sm" @click="openSched"><Settings2 /> {{ sched.enabled ? '修改' : '设置' }}</button>
    </section>

    <div v-if="loading" class="skeleton" style="height: 180px" />
    <div v-else-if="failed" class="card">
      <Empty title="自迭代记录加载失败"><button class="btn" @click="load"><RefreshCw /> 重试</button></Empty>
    </div>
    <div v-else-if="!runs.length" class="card">
      <Empty :icon="RefreshCcw" title="还没有发起过自迭代" description="需要先有评测集和一个 benchmark 评测任务；评测集越能代表真实问题，迭代出来的记忆越有用。">
        <div class="row" style="justify-content: center">
          <button v-if="canRun" class="btn btn-primary" @click="openCreate"><Plus /> 发起自迭代</button>
          <button class="btn" @click="router.push({ path: '/evals', query: { tab: 'cases' } })">去准备评测集</button>
        </div>
      </Empty>
    </div>
    <template v-else>
    <div class="toolbar">
      <SearchInput v-model="rq" placeholder="搜索名称" width="220px" />
      <SearchInput v-model="ra" placeholder="搜索 Agent" width="170px" />
      <span v-if="rSearching" class="small muted" aria-live="polite">匹配 {{ shownRuns.length }} / {{ runs.length }} 次</span>
    </div>
    <div v-if="!shownRuns.length" class="card">
      <Empty :icon="Search" title="没有匹配的自迭代" description="名称、结论和评测任务名里没有这些词，或者没有这个 Agent 参与。Agent 可以搜名称、标识或类型。">
        <button class="btn" @click="clearRunSearch">清空搜索</button>
      </Empty>
    </div>
    <div v-else class="table-wrap">
      <table class="table">
        <thead>
          <tr><th>名称</th><th>评测任务</th><th>参与的 Agent</th><th>状态</th><th>得分（基线 → 最佳）</th><th class="num">轮数</th><th class="num">采纳</th><th>开始时间</th><th class="actions">操作</th></tr>
        </thead>
        <tbody>
          <tr v-for="r in shownRuns" :key="r.id" class="clickable" tabindex="0" @click="openDetail(r)" @keydown.enter="openDetail(r)">
            <td style="max-width: 260px">
              <div class="cell-main ellipsis">
                <span v-if="r.triggerType === 'schedule'" class="tag tag-purple trig" title="由每日定时自动发起">定时</span>
                <template v-for="(s, i) in markWords(r.name, rq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
              </div>
              <div v-if="r.summary" class="small muted ellipsis" :title="r.summary">
                <template v-for="(s, i) in markWords(r.summary, rq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
              </div>
            </td>
            <td><button class="link-btn" @click.stop="router.push('/evals/' + r.evalTaskId)">
              <template v-for="(s, i) in markWords(taskName(r.evalTaskId), rq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
            </button></td>
            <td><AgentTags :agents="r.agents" :q="ra" /></td>
            <td>
              <span class="tag" :class="(RSI_STATUS[r.status] || {}).tag">
                <LoaderCircle v-if="isActive(r)" class="spin" />{{ (RSI_STATUS[r.status] || { label: r.status }).label }}
              </span>
            </td>
            <td>
              <span class="score-line">
                <span>{{ fmtScore(r.baselineScore) }}</span>
                <ArrowRight class="mini" aria-hidden="true" />
                <b>{{ fmtScore(r.bestScore) }}</b>
                <span v-if="delta(r.baselineScore, r.bestScore) !== null" class="delta" :class="deltaClass(delta(r.baselineScore, r.bestScore))">
                  <ArrowUp v-if="deltaClass(delta(r.baselineScore, r.bestScore)) === 'up'" />
                  <ArrowDown v-else-if="deltaClass(delta(r.baselineScore, r.bestScore)) === 'down'" />
                  <Minus v-else />
                  {{ signed(delta(r.baselineScore, r.bestScore)) }}
                </span>
              </span>
              <div v-if="r.targetScore !== null && r.targetScore !== undefined" class="tiny muted">目标 {{ fmtScore(r.targetScore) }}</div>
            </td>
            <td class="num">{{ r.roundsDone || 0 }} / {{ r.maxRounds }}</td>
            <td class="num">{{ r.acceptedCount || 0 }}</td>
            <td class="small muted nowrap" :title="fmtTime(r.startedAt)">{{ ago(r.startedAt) }}</td>
            <td class="actions" @click.stop>
              <button v-if="canRun && isActive(r)" class="btn btn-sm btn-danger-ghost" @click="stop(r)"><Square /> 停止</button>
              <button class="btn btn-sm" @click="openDetail(r)">详情</button>
            </td>
          </tr>
        </tbody>
      </table>
    </div>
    </template>

    <p v-if="!canRun" class="small muted perm-note"><Info /> 当前角色只能查看，发起与停止需要「发起 RSI 自迭代」权限。</p>

    <!-- 发起 -->
    <Modal :open="create.open" title="发起 RSI 自迭代" subtitle="被迭代的是本空间的默认大模型记忆库；用户记忆库不会被改动。" width="520px" @close="create.open = false">
      <div v-if="!benchOptions.length" class="notice notice-warn">
        <Info />
        <div>
          还没有 benchmark 模式的评测任务。请先在「问数评测」里准备评测集，再新建一个「评测集重放」任务。
          <button class="link-btn" @click="router.push('/evals')">去问数评测</button>
        </div>
      </div>
      <div class="field">
        <label for="rsi-name">名称 <span class="req">*</span></label>
        <input id="rsi-name" v-model="create.name" class="input" placeholder="例如：客服域口径第一轮迭代" maxlength="120" />
      </div>
      <div class="field">
        <label>评测任务（benchmark）<span class="req">*</span></label>
        <Select v-model="create.evalTaskId" :options="benchOptions" placeholder="选择作为目标函数的评测任务" searchable :disabled="!benchOptions.length" />
        <span class="hint">它的平均分就是迭代要提升的目标。</span>
      </div>
      <div class="form-row">
        <div class="field">
          <label for="rsi-rounds">最大轮数（1-8）</label>
          <input id="rsi-rounds" v-model.number="create.maxRounds" class="input" type="number" min="1" max="8" />
        </div>
        <div class="field">
          <label for="rsi-target">目标分（可空）</label>
          <input id="rsi-target" v-model.number="create.targetScore" class="input" type="number" min="0" max="100" placeholder="达到即提前结束" />
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="create.open = false">取消</button>
        <button class="btn btn-primary" :disabled="create.busy || !benchOptions.length" @click="submitCreate"><LoaderCircle v-if="create.busy" class="spin" /> 开始</button>
      </template>
    </Modal>

    <!-- 每日定时设置 -->
    <Modal :open="schedForm.open" title="每日定时自迭代" subtitle="每天按设定时间自动发起一次，过程和手动发起完全一样。" width="520px" @close="schedForm.open = false">
      <div class="sched-switch">
        <div>
          <div class="bold">开启每日定时</div>
          <div class="tiny muted">关闭后不再自动发起，已有的运行记录不受影响。</div>
        </div>
        <Switch v-model="schedForm.enabled" label="开启每日定时" />
      </div>
      <div v-if="!benchOptions.length" class="notice notice-warn">
        <Info />
        <div>
          还没有 benchmark 模式的评测任务。请先在「问数评测」里准备评测集，再新建一个「评测集重放」任务。
          <button class="link-btn" @click="router.push('/evals')">去问数评测</button>
        </div>
      </div>
      <div class="form-row">
        <div class="field">
          <label for="rsi-sched-time">每天几点</label>
          <input id="rsi-sched-time" v-model="schedForm.runTime" class="input" type="time" step="60" />
          <span class="hint">建议放在夜里，不和白天问数抢模型。</span>
        </div>
        <div class="field">
          <label for="rsi-sched-rounds">最大轮数（1-8）</label>
          <input id="rsi-sched-rounds" v-model.number="schedForm.maxRounds" class="input" type="number" min="1" max="8" />
        </div>
      </div>
      <div class="field">
        <label>评测任务（benchmark）<span v-if="schedForm.enabled" class="req">*</span></label>
        <Select v-model="schedForm.evalTaskId" :options="benchOptions" placeholder="选择作为目标函数的评测任务" searchable :disabled="!benchOptions.length" />
      </div>
      <div class="field">
        <label for="rsi-sched-target">目标分（可空）</label>
        <input id="rsi-sched-target" v-model.number="schedForm.targetScore" class="input" type="number" min="0" max="100" placeholder="基线就达到时当天不再改记忆" />
      </div>
      <div class="notice">
        <Info />
        <div class="small">
          以你的身份运行。每次先把评测集重跑一遍做基线；没到目标分、也有没通过的用例，才让记忆 Agent 提候选记忆，分数提升才采纳。
          只改大模型记忆库，每次改动都有版本记录，可以在「记忆库」里回滚。上一次还没跑完就跳过当天。每轮都会重新问一遍评测集，耗时和花费与用例数成正比。
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="schedForm.open = false">取消</button>
        <button class="btn btn-primary" :disabled="schedForm.busy" @click="saveSched"><LoaderCircle v-if="schedForm.busy" class="spin" /> 保存</button>
      </template>
    </Modal>

    <!-- 详情 -->
    <Drawer :open="detail.open" :title="detail.run ? detail.run.name : 'RSI 详情'" :subtitle="detail.run ? taskName(detail.run.evalTaskId) : ''" width="820px" @close="detail.open = false">
      <template v-if="detail.run">
        <div class="d-top">
          <span class="tag" :class="(RSI_STATUS[detail.run.status] || {}).tag">
            <LoaderCircle v-if="isActive(detail.run)" class="spin" />{{ (RSI_STATUS[detail.run.status] || { label: detail.run.status }).label }}
          </span>
          <span class="score-line big">
            <span>基线 {{ fmtScore(detail.run.baselineScore) }}</span>
            <ArrowRight class="mini" aria-hidden="true" />
            <b>最佳 {{ fmtScore(detail.run.bestScore) }}</b>
            <span v-if="delta(detail.run.baselineScore, detail.run.bestScore) !== null" class="delta" :class="deltaClass(delta(detail.run.baselineScore, detail.run.bestScore))">
              {{ signed(delta(detail.run.baselineScore, detail.run.bestScore)) }}
            </span>
          </span>
          <span class="spacer" />
          <span class="small muted">{{ detail.run.roundsDone || 0 }} / {{ detail.run.maxRounds }} 轮 · 采纳 {{ detail.run.acceptedCount || 0 }} 条</span>
        </div>
        <p v-if="detail.run.summary" class="d-sum">{{ detail.run.summary }}</p>
        <div v-if="detail.run.error" class="notice notice-danger">{{ detail.run.error }}</div>

        <div v-if="detail.loading" class="skeleton" style="height: 220px" />
        <template v-else>
          <section v-if="scoreChart" class="card card-pad" style="margin-bottom: 14px">
            <div class="section-title" style="margin-bottom: 8px">评测得分走势</div>
            <ChartView :chart="scoreChart" :height="220" />
          </section>

          <div v-if="!detail.iterations.length" class="empty-box">
            {{ isActive(detail.run) ? '正在做基线评测，第一轮结果出来后会显示在这里。' : '没有迭代轮次（可能基线评测全部通过，或没有产生候选记忆）。' }}
          </div>

          <article v-for="it in detail.iterations" :key="it.id" class="card it-card">
            <header class="it-head">
              <span class="bold">第 {{ it.roundNo }} 轮</span>
              <span v-if="it.accepted === true" class="tag tag-green"><Check /> 采纳</span>
              <span v-else-if="it.accepted === false" class="tag tag-red"><X /> 否决</span>
              <span v-else class="tag tag-blue"><LoaderCircle class="spin" /> 验证中</span>
              <span class="score-line">
                <span>{{ fmtScore(it.scoreBefore) }}</span>
                <ArrowRight class="mini" aria-hidden="true" />
                <b>{{ fmtScore(it.scoreAfter) }}</b>
                <span v-if="delta(it.scoreBefore, it.scoreAfter) !== null" class="delta" :class="deltaClass(delta(it.scoreBefore, it.scoreAfter))">{{ signed(delta(it.scoreBefore, it.scoreAfter)) }}</span>
              </span>
              <span class="spacer" />
              <span class="tiny muted">{{ duration(it.durationMs) }} · tokens {{ kfmt(it.inputTokens) }} 入 / {{ kfmt(it.outputTokens) }} 出</span>
            </header>
            <p v-if="it.note" class="small muted" style="margin-bottom: 8px">{{ it.note }}</p>

            <div class="it-sec">候选记忆（{{ (it.proposals || []).length }}）</div>
            <details v-for="(p, i) in it.proposals || []" :key="i" class="prop">
              <summary>
                <span class="tag">{{ MEMORY_CATEGORY[p.category || ''] || p.category || '其他' }}</span>
                <span class="bold ellipsis">{{ p.title || '未命名' }}</span>
                <span v-if="p.docId" class="tiny faint">#{{ p.docId }}</span>
              </summary>
              <div class="prop-body">
                <MarkdownView :source="p.content || ''" compact />
                <p v-if="p.reason" class="tiny muted" style="margin-top: 6px">理由：{{ p.reason }}</p>
              </div>
            </details>
            <div v-if="!(it.proposals || []).length" class="small faint">本轮没有提出候选记忆。</div>

            <template v-if="failureList(it.failures).length || failureRaw(it.failures)">
              <div class="it-sec">依据的失败用例（{{ failureList(it.failures).length }}）</div>
              <ul v-if="failureList(it.failures).length" class="fails">
                <li v-for="(f, i) in failureList(it.failures)" :key="i">
                  <span>{{ f.question }}</span>
                  <span v-if="f.score !== null && f.score !== undefined" class="tag tag-red" style="margin-left: 6px">{{ fmtScore(f.score) }} 分</span>
                  <div v-if="f.note" class="tiny muted">{{ f.note }}</div>
                </li>
              </ul>
              <pre v-else class="code-soft">{{ failureRaw(it.failures) }}</pre>
            </template>
          </article>
        </template>
      </template>
      <template #footer>
        <button v-if="detail.run && canRun && isActive(detail.run)" class="btn btn-danger-ghost" @click="stop(detail.run)"><Square /> 停止</button>
        <button v-if="detail.run" class="btn" @click="router.push('/evals/' + detail.run.evalTaskId)">查看评测任务</button>
        <button class="btn btn-primary" @click="detail.open = false">关闭</button>
      </template>
    </Drawer>
  </div>
</template>

<style scoped>
mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
.title-ico { width: 20px; height: 20px; color: var(--primary-text); }
.loop { margin-bottom: 14px; }
.sched { display: flex; align-items: center; gap: 12px; padding: 12px 16px; margin-bottom: 14px; }
.sched.on { border-color: var(--primary-soft-2); }
.sched-ico { width: 20px; height: 20px; color: var(--text-3); flex-shrink: 0; }
.sched.on .sched-ico { color: var(--primary-text); }
.sched-text { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 2px; line-height: 1.55; }
.sched-title { display: flex; align-items: center; gap: 8px; font-weight: 600; }
.sched-switch { display: flex; align-items: center; justify-content: space-between; gap: 12px; padding: 10px 12px; margin-bottom: 14px; border-radius: var(--radius-md); background: var(--bg-muted); }
.trig { margin-right: 6px; vertical-align: 1px; }
.loop-steps { list-style: none; margin: 0; padding: 0; display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 16px; }
.loop-top { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.loop-no { width: 22px; height: 22px; border-radius: 50%; background: var(--primary); color: var(--on-primary); font-size: 12px; font-weight: 700; display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
.loop-title { font-weight: 600; }
.loop-arrow { width: 16px; height: 16px; color: var(--text-4); margin-left: auto; flex-shrink: 0; }
.loop-step p { line-height: 1.7; }
.loop-back { display: flex; align-items: center; gap: 8px; margin-top: 12px; padding-top: 10px; border-top: 1px dashed var(--border-strong); font-size: calc(var(--fs) - 1px); color: var(--text-3); }
.loop-back svg { width: 14px; height: 14px; flex-shrink: 0; color: var(--primary-text); }
.score-line { display: inline-flex; align-items: center; gap: 6px; font-variant-numeric: tabular-nums; }
.score-line.big { font-size: calc(var(--fs) + 2px); }
.mini { width: 13px; height: 13px; color: var(--text-4); }
.delta { display: inline-flex; align-items: center; gap: 2px; font-size: calc(var(--fs) - 1px); font-weight: 600; }
.delta svg { width: 12px; height: 12px; }
.delta.up { color: var(--green-text); }
.delta.down { color: var(--red-text); }
.delta.flat { color: var(--text-3); }
.perm-note { display: flex; align-items: center; gap: 6px; margin-top: 14px; }
.perm-note svg { width: 14px; height: 14px; flex-shrink: 0; }
.d-top { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; margin-bottom: 10px; }
.d-sum { line-height: 1.75; color: var(--text-2); margin-bottom: 12px; }
.it-card { padding: 12px 14px; margin-bottom: 12px; }
.it-head { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; margin-bottom: 8px; }
.it-sec { font-size: calc(var(--fs) - 1px); color: var(--text-3); font-weight: 600; margin: 12px 0 6px; }
.prop { border: 1px solid var(--border); border-radius: var(--radius); margin-bottom: 6px; background: var(--bg-elev); }
.prop summary { display: flex; align-items: center; gap: 8px; padding: 7px 10px; cursor: pointer; min-width: 0; }
.prop summary:focus-visible { outline: none; box-shadow: var(--ring); border-radius: var(--radius); }
.prop-body { padding: 4px 12px 10px; border-top: 1px solid var(--divider); }
.fails { margin: 0; padding-left: 18px; line-height: 1.8; }
.fails li { margin-bottom: 4px; }
@media (max-width: 900px) {
  .loop-steps { grid-template-columns: 1fr 1fr; }
  .loop-arrow { display: none; }
}
</style>
