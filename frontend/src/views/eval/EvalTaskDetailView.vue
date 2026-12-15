<script setup lang="ts">
/** 评测任务详情：任务信息、评测批次（运行中每 3 秒轮询）、批次结果、单条结果的分维度评分 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowLeft, ExternalLink, LoaderCircle, Play, RefreshCw, Square, Tags } from 'lucide-vue-next'
import Drawer from '@/components/ui/Drawer.vue'
import Empty from '@/components/ui/Empty.vue'
import Pagination from '@/components/ui/Pagination.vue'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import { confirm, toast } from '@/components/ui/toast'
import { useAuth } from '@/stores/auth'
import { INTENTS, MATCH_META, MODE_META, RUN_STATUS, evalApi, fmtScore, type EvalResult, type EvalRun, type EvalTask } from '@/api/eval'
import { INTENT_LABEL, INTENT_TAG, ago, duration, fmtTime, kfmt } from '@/utils/format'

const route = useRoute()
const router = useRouter()
const auth = useAuth()
const taskId = computed(() => Number(route.params.id))
const canEdit = computed(() => auth.can('eval:edit'))

const loading = ref(true)
const failed = ref(false)
const task = ref<EvalTask | null>(null)
const runs = ref<EvalRun[]>([])
const runId = ref<number | null>(null)
const results = ref<EvalResult[]>([])
const rPage = reactive({ page: 1, size: 20, total: 0 })
const rLoading = ref(false)
/** '' 全部 / '1' 通过 / '0' 未通过 */
const passed = ref('')
const starting = ref(false)
let timer: any = null

const TRIGGER: Record<string, string> = { manual: '手动', schedule: '定时', rsi: 'RSI' }
const TIME_MODE: Record<string, string> = { all: '全部回合', range: '指定时间段', recent: '最近 N 小时' }

const currentRun = computed(() => runs.value.find((r) => r.id === runId.value) || null)
const passScore = computed(() => Number(task.value?.passScore ?? 60))
const isActive = (r?: EvalRun | null) => !!r && (r.status === 'running' || r.status === 'pending')
const shownResults = computed(() => {
  if (passed.value === '1') return results.value.filter((r) => r.passed === true)
  if (passed.value === '0') return results.value.filter((r) => r.passed === false)
  return results.value
})

const filterSummary = computed(() => {
  const t = task.value
  if (!t) return ''
  const f = t.filters || {}
  if (t.mode === 'benchmark') {
    const tags = Array.isArray(f.caseTags) ? f.caseTags : []
    return tags.length ? '标签命中任一：' + tags.join('、') : '全部启用的评测集用例'
  }
  const parts: string[] = []
  if (f.timeMode === 'range') parts.push(`${f.from || '?'} ~ ${f.to || '?'}`)
  else if (f.timeMode === 'recent') parts.push(`最近 ${f.recentHours || 24} 小时`)
  else parts.push(TIME_MODE.all)
  if (f.keyword) parts.push(`问题包含「${f.keyword}」`)
  const intents = Array.isArray(f.intents) ? f.intents : []
  if (intents.length) parts.push('意图：' + intents.map((i: string) => INTENTS.find((x) => x.value === i)?.label || i).join('、'))
  if (t.skipEvaluated !== false) parts.push('跳过已评测')
  return parts.join(' · ')
})

function sortRuns(list: EvalRun[]): EvalRun[] {
  return [...list].sort((a, b) => b.id - a.id)
}
function pct(r: EvalRun): number {
  if (!isActive(r)) return 100
  if (!r.total) return 0
  return Math.max(0, Math.min(100, Math.round(((r.done || 0) / r.total) * 100)))
}
function scoreTag(score: any): string {
  if (score === null || score === undefined || score === '') return ''
  return Number(score) >= passScore.value ? 'tag-green' : 'tag-red'
}

async function load() {
  loading.value = true
  try {
    const [t, rs] = await Promise.all([evalApi.task(taskId.value), evalApi.runs(taskId.value)])
    task.value = t
    runs.value = sortRuns(rs)
    failed.value = !t || !t.id
    const q = Number(route.query.run)
    runId.value = runs.value.some((r) => r.id === q) ? q : runs.value.length ? runs.value[0].id : null
    if (runId.value) await loadResults(1)
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

async function loadResults(page = rPage.page, quiet = false) {
  if (!runId.value) {
    results.value = []
    rPage.total = 0
    return
  }
  if (!quiet) rLoading.value = true
  try {
    const p = await evalApi.results(runId.value, { passed: passed.value, page, size: rPage.size }, quiet)
    results.value = p.records
    rPage.page = p.page
    rPage.total = p.total
  } catch {
    /* 错误已提示 */
  } finally {
    rLoading.value = false
  }
}

function selectRun(id: number) {
  if (runId.value === id) return
  runId.value = id
  passed.value = ''
  router.replace({ query: { run: String(id) } })
  loadResults(1)
}
function setPassed(v: string) {
  passed.value = v
  loadResults(1)
}

/** 有批次在运行时每 3 秒刷新一次批次进度与当前批次的结果 */
async function tick() {
  if (!runs.value.some((r) => isActive(r))) return
  try {
    const wasActive = isActive(currentRun.value)
    runs.value = sortRuns(await evalApi.runs(taskId.value, true))
    if (wasActive || isActive(currentRun.value)) await loadResults(rPage.page, true)
  } catch {
    /* 轮询失败忽略，下次再试 */
  }
}

async function runNow() {
  if (starting.value) return
  starting.value = true
  try {
    const r = await evalApi.runTask(taskId.value)
    toast.success('已开始评测')
    runs.value = sortRuns(await evalApi.runs(taskId.value, true))
    const id = r && r.runId ? r.runId : runs.value.length ? runs.value[0].id : null
    if (id) {
      runId.value = id
      passed.value = ''
      router.replace({ query: { run: String(id) } })
      await loadResults(1)
    }
  } catch {
    /* 错误已提示 */
  } finally {
    starting.value = false
  }
}

async function stopRun(r: EvalRun) {
  const ok = await confirm({ title: '停止评测', message: `确定停止批次 #${r.id} 吗？已经评完的结果会保留。`, okText: '停止' })
  if (!ok) return
  try {
    await evalApi.stopRun(r.id)
    toast.success('已请求停止')
    runs.value = sortRuns(await evalApi.runs(taskId.value, true))
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 单条结果详情 ----------------
const detail = reactive({ open: false, loading: false, failed: false, result: null as EvalResult | null, turn: null as any })
async function openResult(r: EvalResult) {
  Object.assign(detail, { open: true, loading: true, failed: false, result: r, turn: null })
  try {
    const d: any = await evalApi.result(r.id)
    detail.result = d && d.result ? d.result : r
    detail.turn = d && d.turn ? d.turn : null
  } catch {
    detail.failed = true
  } finally {
    detail.loading = false
  }
}
const dims = computed(() => detail.result?.dimensions || [])
const dimScale = computed(() => {
  const m = Math.max(0, ...dims.value.map((d) => Number(d.score) || 0))
  return m <= 5 ? 5 : m <= 10 ? 10 : 100
})
function dimPct(s: any): number {
  return Math.max(0, Math.min(100, ((Number(s) || 0) / dimScale.value) * 100))
}
const turnSteps = computed<any[]>(() => detail.turn?.result?.sql_steps || [])
function sev(s?: string): { label: string; tag: string } {
  const k = (s || '').toLowerCase()
  if (k === 'critical' || k === 'severe' || k === '严重') return { label: '严重', tag: 'tag-red' }
  if (k === 'high' || k === '高') return { label: '高', tag: 'tag-red' }
  if (k === 'medium' || k === 'major' || k === 'moderate' || k === '中') return { label: '中', tag: 'tag-orange' }
  if (k === 'low' || k === 'minor' || k === '低') return { label: '低', tag: '' }
  return { label: s || '-', tag: '' }
}
function goAnnotate() {
  if (!detail.result) return
  router.push({ path: '/annotations', query: { resultId: String(detail.result.id) } })
}

onMounted(() => {
  load()
  timer = setInterval(tick, 3000)
})
onBeforeUnmount(() => clearInterval(timer))
</script>

<template>
  <div class="page">
    <div v-if="loading">
      <div class="skeleton" style="height: 26px; width: 300px" />
      <div class="skeleton" style="height: 260px; margin-top: 18px" />
    </div>
    <div v-else-if="failed || !task" class="card">
      <Empty title="评测任务不存在或加载失败">
        <button class="btn" @click="router.push('/evals')"><ArrowLeft /> 返回评测任务</button>
      </Empty>
    </div>

    <template v-else>
      <div class="page-head">
        <div class="row" style="align-items: flex-start; gap: 12px; min-width: 0; flex: 1">
          <button class="icon-btn bordered" title="返回评测任务" @click="router.push('/evals')"><ArrowLeft /></button>
          <div style="min-width: 0">
            <h1 class="page-title">
              <span class="ellipsis">{{ task.name }}</span>
              <span class="tag" :class="(MODE_META[task.mode] || MODE_META.session).tag">{{ (MODE_META[task.mode] || { label: task.mode }).label }}</span>
              <span v-if="task.enabled === false" class="tag">已停用</span>
            </h1>
            <p class="page-sub">{{ task.description || (MODE_META[task.mode] || MODE_META.session).desc }}</p>
          </div>
        </div>
        <div class="page-actions">
          <button class="btn" title="刷新" @click="load"><RefreshCw /> 刷新</button>
          <button v-if="canEdit" class="btn btn-primary" :disabled="starting" @click="runNow">
            <LoaderCircle v-if="starting" class="spin" /><Play v-else /> 运行评测
          </button>
        </div>
      </div>

      <section class="card card-pad info" aria-label="任务信息">
        <div class="info-item"><div class="info-k">评测模型</div><div class="info-v"><span class="code-inline">{{ task.judgeModelRef }}</span></div></div>
        <div class="info-item"><div class="info-k">及格分</div><div class="info-v">{{ task.passScore }}</div></div>
        <div class="info-item">
          <div class="info-k">触发方式</div>
          <div class="info-v">
            <template v-if="task.triggerMode === 'schedule'">定时 <span class="code-inline">{{ task.cron }}</span><span v-if="task.nextFireAt" class="tiny muted"> · 下次 {{ fmtTime(task.nextFireAt) }}</span></template>
            <template v-else>手动</template>
          </div>
        </div>
        <div class="info-item wide"><div class="info-k">{{ task.mode === 'benchmark' ? '用例范围' : '回合范围' }}</div><div class="info-v">{{ filterSummary }}</div></div>
        <div v-if="task.criteria" class="info-item full"><div class="info-k">自定义评测标准</div><div class="info-v pre">{{ task.criteria }}</div></div>
      </section>

      <div v-if="!runs.length" class="card">
        <Empty title="还没有评测批次" description="点「运行评测」开始第一批；评测会调用评测模型，benchmark 模式还会把评测集里的问题重新问一遍。">
          <button v-if="canEdit" class="btn btn-primary" :disabled="starting" @click="runNow"><Play /> 运行评测</button>
        </Empty>
      </div>

      <div v-else class="ev-layout">
        <!-- 批次 -->
        <section class="card" aria-label="评测批次">
          <div class="card-head"><span>评测批次</span><span class="tiny muted">{{ runs.length }} 个</span></div>
          <div class="run-list">
            <button v-for="r in runs" :key="r.id" class="run-row" :class="{ active: r.id === runId }" :aria-pressed="r.id === runId" @click="selectRun(r.id)">
              <div class="row">
                <span class="bold">#{{ r.id }}</span>
                <span class="tag" :class="(RUN_STATUS[r.status] || {}).tag">
                  <LoaderCircle v-if="isActive(r)" class="spin" />{{ (RUN_STATUS[r.status] || { label: r.status }).label }}
                </span>
                <span class="tag tag-outline">{{ TRIGGER[r.triggerType] || r.triggerType }}</span>
                <span class="spacer" />
                <span class="tiny muted" :title="fmtTime(r.startedAt)">{{ ago(r.startedAt) }}</span>
              </div>
              <div class="run-bar" role="progressbar" :aria-valuenow="pct(r)" aria-valuemin="0" aria-valuemax="100"><div class="run-fill" :style="{ width: pct(r) + '%' }" /></div>
              <div class="row tiny muted">
                <span>进度 {{ r.done || 0 }}/{{ r.total || 0 }}</span>
                <span v-if="r.failed">· 失败 {{ r.failed }}</span>
                <span class="spacer" />
                <span>均分 <b class="strong">{{ fmtScore(r.avgScore) }}</b></span>
                <span>· 通过 {{ r.passCount || 0 }}</span>
              </div>
            </button>
          </div>
        </section>

        <!-- 结果 -->
        <section class="card" style="min-width: 0" aria-label="评测结果">
          <div class="card-head">
            <span class="row">
              批次 #{{ runId }} 的结果
              <span v-if="currentRun" class="tag" :class="(RUN_STATUS[currentRun.status] || {}).tag">{{ (RUN_STATUS[currentRun.status] || { label: currentRun.status }).label }}</span>
            </span>
            <span class="row">
              <button v-if="canEdit && currentRun && isActive(currentRun)" class="btn btn-sm btn-danger-ghost" @click="stopRun(currentRun)"><Square /> 停止</button>
              <div class="segmented" role="tablist" aria-label="按是否通过过滤">
                <button :class="{ active: passed === '' }" role="tab" :aria-selected="passed === ''" @click="setPassed('')">全部</button>
                <button :class="{ active: passed === '1' }" role="tab" :aria-selected="passed === '1'" @click="setPassed('1')">通过</button>
                <button :class="{ active: passed === '0' }" role="tab" :aria-selected="passed === '0'" @click="setPassed('0')">未通过</button>
              </div>
            </span>
          </div>
          <div v-if="currentRun && currentRun.error" class="notice notice-danger" style="margin: 12px 16px 0">{{ currentRun.error }}</div>
          <div v-if="rLoading && !results.length" class="card-body"><div class="skeleton" style="height: 160px" /></div>
          <Empty
            v-else-if="!shownResults.length"
            :title="currentRun && isActive(currentRun) ? '评测进行中，结果会陆续出现' : '没有符合条件的结果'"
          />
          <div v-else class="res-wrap" :style="{ opacity: rLoading ? 0.6 : 1 }">
            <table class="table">
              <thead>
                <tr><th>问题</th><th>意图</th><th class="num">得分</th><th>通过</th><th>结果比对</th><th>结论</th><th class="num">耗时</th></tr>
              </thead>
              <tbody>
                <tr v-for="r in shownResults" :key="r.id" class="clickable" tabindex="0" @click="openResult(r)" @keydown.enter="openResult(r)">
                  <td style="max-width: 280px"><div class="clamp-2" :title="r.question">{{ r.question || '回合 #' + r.turnId }}</div></td>
                  <td>
                    <span v-if="r.intent" class="tag" :class="INTENT_TAG[r.intent]">{{ INTENT_LABEL[r.intent] || r.intent }}</span>
                    <span v-else class="faint">-</span>
                  </td>
                  <td class="num">
                    <span v-if="r.status === 'failed'" class="tag tag-orange" :title="r.error || ''">评测失败</span>
                    <span v-else-if="r.status === 'running' || r.status === 'pending'" class="tag tag-blue">评测中</span>
                    <span v-else class="tag" :class="scoreTag(r.score)">{{ fmtScore(r.score) }}</span>
                  </td>
                  <td>
                    <span v-if="r.passed === true" class="tag tag-green">通过</span>
                    <span v-else-if="r.passed === false" class="tag tag-red">未通过</span>
                    <span v-else class="faint">-</span>
                  </td>
                  <td>
                    <span v-if="r.resultMatch" class="tag" :class="(MATCH_META[r.resultMatch] || {}).tag">{{ (MATCH_META[r.resultMatch] || { label: r.resultMatch }).label }}</span>
                    <span v-else class="faint">-</span>
                  </td>
                  <td style="max-width: 320px"><div class="clamp-2 small muted">{{ r.summary || r.error || '-' }}</div></td>
                  <td class="num small muted">{{ duration(r.durationMs) }}</td>
                </tr>
              </tbody>
            </table>
          </div>
          <div v-if="rPage.total > rPage.size" style="padding: 0 14px">
            <Pagination :page="rPage.page" :size="rPage.size" :total="rPage.total" @change="loadResults" />
          </div>
        </section>
      </div>
    </template>

    <!-- 单条结果 -->
    <Drawer :open="detail.open" title="评测结果" :subtitle="detail.result ? (detail.result.question || '') : ''" width="720px" @close="detail.open = false">
      <div v-if="detail.loading" class="skeleton" style="height: 240px" />
      <template v-else-if="detail.result">
        <div v-if="detail.failed" class="notice notice-warn">详情加载失败，下面只显示列表里已有的信息。</div>
        <div class="score-row">
          <div class="score-big">{{ fmtScore(detail.result.score) }}<span class="score-unit">分</span></div>
          <div class="col" style="gap: 6px">
            <div class="row wrap">
              <span v-if="detail.result.passed === true" class="tag tag-green">通过（及格分 {{ passScore }}）</span>
              <span v-else-if="detail.result.passed === false" class="tag tag-red">未通过（及格分 {{ passScore }}）</span>
              <span v-if="detail.result.resultMatch" class="tag" :class="(MATCH_META[detail.result.resultMatch] || {}).tag">{{ (MATCH_META[detail.result.resultMatch] || { label: detail.result.resultMatch }).label }}</span>
              <span v-if="detail.result.intent" class="tag" :class="INTENT_TAG[detail.result.intent]">{{ INTENT_LABEL[detail.result.intent] || detail.result.intent }}</span>
            </div>
            <div class="tiny muted">
              评测模型 {{ detail.result.judgeModelRef }} · 耗时 {{ duration(detail.result.durationMs) }} · tokens {{ kfmt(detail.result.judgeInputTokens) }} 入 / {{ kfmt(detail.result.judgeOutputTokens) }} 出
            </div>
          </div>
        </div>
        <div v-if="detail.result.error" class="notice notice-danger">{{ detail.result.error }}</div>
        <p v-if="detail.result.summary" class="sum">{{ detail.result.summary }}</p>

        <section v-if="dims.length" class="blk">
          <h3 class="blk-title">分维度得分</h3>
          <div v-for="(d, i) in dims" :key="d.key || d.name || i" class="dim">
            <div class="dim-head"><span class="bold">{{ d.name || d.key }}</span><span class="dim-score">{{ fmtScore(d.score) }} / {{ dimScale }}</span></div>
            <div class="dim-track"><div class="dim-fill" :style="{ width: dimPct(d.score) + '%' }" /></div>
            <div v-if="d.comment" class="small muted dim-comment">{{ d.comment }}</div>
          </div>
        </section>

        <section v-if="(detail.result.issues || []).length" class="blk">
          <h3 class="blk-title">发现的问题</h3>
          <div v-for="(it, i) in detail.result.issues || []" :key="i" class="issue">
            <span class="tag" :class="sev(it.severity).tag">{{ sev(it.severity).label }}</span>
            <div style="min-width: 0">
              <span v-if="it.step" class="code-inline" style="margin-right: 6px">{{ it.step }}</span>{{ it.description }}
            </div>
          </div>
        </section>

        <section v-if="(detail.result.suggestions || []).length" class="blk">
          <h3 class="blk-title">改进意见</h3>
          <ul class="sugg"><li v-for="(s, i) in detail.result.suggestions || []" :key="i">{{ s }}</li></ul>
        </section>

        <section v-if="detail.result.improvedReply" class="blk">
          <h3 class="blk-title">建议的改写回复</h3>
          <div class="soft-box"><MarkdownView :source="detail.result.improvedReply" compact /></div>
        </section>

        <section class="blk">
          <h3 class="blk-title">被评测的回合</h3>
          <template v-if="detail.turn">
            <div class="kv"><span class="k">问题</span><span>{{ detail.turn.question }}</span></div>
            <div v-if="detail.turn.rewritten && detail.turn.rewritten !== detail.turn.question" class="kv"><span class="k">改写</span><span>{{ detail.turn.rewritten }}</span></div>
            <div class="kv top"><span class="k">回答</span><div class="soft-box" style="flex: 1; min-width: 0"><MarkdownView :source="detail.turn.answer || '（无）'" compact /></div></div>
            <div v-for="s in turnSteps" :key="s.id" class="step">
              <div class="row small"><span class="bold">{{ s.title || s.id }}</span><span v-if="s.purpose" class="tag tag-mono">{{ s.purpose }}</span><span v-if="s.rows !== undefined" class="muted">{{ s.rows }} 行</span></div>
              <pre class="code-block">{{ s.sql }}</pre>
              <p v-if="s.explain" class="small muted">{{ s.explain }}</p>
            </div>
            <div v-if="!turnSteps.length && detail.turn.sqlText" class="step"><pre class="code-block">{{ detail.turn.sqlText }}</pre></div>
          </template>
          <div v-else class="empty-box">没有取到回合内容（回合可能已被删除）。</div>
        </section>
      </template>
      <template #footer>
        <button v-if="detail.turn && detail.turn.sessionId" class="btn" @click="router.push('/chat/' + detail.turn.sessionId)"><ExternalLink /> 查看原会话</button>
        <button class="btn btn-primary" :disabled="!detail.result" @click="goAnnotate"><Tags /> 去打标</button>
      </template>
    </Drawer>
  </div>
</template>

<style scoped>
.info { display: grid; grid-template-columns: repeat(4, minmax(0, 1fr)); gap: 14px 20px; margin-bottom: 14px; }
.info-item.wide { grid-column: span 1; }
.info-item.full { grid-column: 1 / -1; }
.info-k { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); margin-bottom: 3px; }
.info-v { line-height: 1.6; word-break: break-word; }
.info-v.pre { white-space: pre-wrap; color: var(--text-2); }
.ev-layout { display: grid; grid-template-columns: 330px minmax(0, 1fr); gap: 14px; align-items: start; }
.run-list { max-height: 560px; overflow: auto; padding: 6px; display: flex; flex-direction: column; gap: 4px; }
.run-row {
  display: flex; flex-direction: column; gap: 7px; width: 100%; text-align: left; padding: 9px 10px; border-radius: var(--radius);
  border: 1px solid transparent; background: transparent; cursor: pointer; transition: background .12s, border-color .12s;
}
.run-row:hover { background: var(--bg-hover); }
.run-row.active { background: var(--primary-soft); border-color: var(--primary-soft-2); }
.run-row:focus-visible { outline: none; box-shadow: var(--ring); }
.run-bar { height: 4px; border-radius: 2px; background: var(--primary-soft-2); overflow: hidden; }
.run-fill { height: 100%; border-radius: 2px; background: var(--primary); transition: width .4s ease; }
.strong { color: var(--text); }
.res-wrap { overflow: auto; }
.score-row { display: flex; align-items: center; gap: 18px; margin-bottom: 12px; }
.score-big { font-size: 44px; font-weight: 700; letter-spacing: -0.02em; line-height: 1; }
.score-unit { font-size: calc(var(--fs) + 1px); font-weight: 500; color: var(--text-3); margin-left: 4px; }
.sum { line-height: 1.75; color: var(--text-2); margin-bottom: 4px; }
.blk { margin-top: 20px; }
.blk-title { font-size: calc(var(--fs) + 1px); margin-bottom: 10px; }
.dim { margin-bottom: 12px; }
.dim-head { display: flex; align-items: center; justify-content: space-between; gap: 8px; margin-bottom: 5px; }
.dim-score { font-variant-numeric: tabular-nums; color: var(--text-2); font-size: calc(var(--fs) - 0.5px); }
.dim-track { height: 6px; border-radius: 3px; background: var(--primary-soft-2); overflow: hidden; }
.dim-fill { height: 100%; border-radius: 3px; background: var(--primary); }
.dim-comment { margin-top: 5px; line-height: 1.6; }
.issue { display: flex; align-items: flex-start; gap: 8px; padding: 7px 0; border-bottom: 1px solid var(--divider); line-height: 1.6; }
.issue:last-child { border-bottom: none; }
.sugg { margin: 0; padding-left: 20px; line-height: 1.9; color: var(--text-2); }
.soft-box { padding: 10px 12px; border-radius: var(--radius); background: var(--bg-muted); border: 1px solid var(--border); }
.kv { display: flex; gap: 10px; margin-bottom: 8px; line-height: 1.6; }
.kv.top { align-items: flex-start; }
.kv .k { flex-shrink: 0; width: 36px; color: var(--text-3); font-size: calc(var(--fs) - 0.5px); }
.step { margin-top: 12px; }
.step .code-block { margin: 6px 0 4px; }
@media (max-width: 1000px) {
  .ev-layout { grid-template-columns: 1fr; }
  .info { grid-template-columns: 1fr 1fr; }
}
</style>
