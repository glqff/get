<script setup lang="ts">
/**
 * 主链路进度：向量化 → 检索 → 意图识别 → 指标元数据 → 数据过滤 → 生成 SQL → 执行查询 → 整理图表 → 分析建议。
 * 数据来自会话事件流里 type=step 的事件（name=步骤 key，result=步骤详情 JSON）。
 * 空间里添加了审核 Agent 时，它们的步骤（key 是 sql_review:<id> / answer_review:<id>）插在「生成 SQL」和「分析建议」后面。
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { Check, ChevronDown, CircleAlert, Loader2 } from 'lucide-vue-next'
import { PIPELINE, type SessionEvent } from '@/api/chat'
import { duration, INTENT_LABEL } from '@/utils/format'

const props = defineProps<{ events: SessionEvent[]; running?: boolean; collapsible?: boolean }>()
const open = ref(false)

function detail(e?: SessionEvent): any {
  if (!e?.result) return {}
  try { return JSON.parse(e.result) || {} } catch { return {} }
}

/** 每一步用一句话说明做了什么（详情在「执行过程」抽屉里） */
function summarize(key: string, d: any): string {
  if (d?.error) return String(d.error)
  switch (key) {
    case 'embedding': return d.model ? `${d.model} · ${d.dim} 维` : ''
    case 'retrieve': {
      const m = d.memory || {}
      const parts = [`候选指标 ${d.metrics?.length || 0} 个`, `数据表 ${d.tables?.length || 0} 张`]
      if (m.user_hits || m.llm_hits) parts.push(`记忆：人工 ${m.user_hits || 0} 条、大模型 ${m.llm_hits || 0} 条，过滤后保留 ${m.kept || 0} 条`)
      else parts.push('没有命中记忆')
      if (d.skills?.length) parts.push(`Skill：${d.skills.join('、')}`)
      return parts.join('；')
    }
    case 'intent': return d.intent ? `${INTENT_LABEL[d.intent] || d.intent}：${d.rewritten || ''}` : ''
    case 'metadata': {
      const names = (d.metrics || []).map((m: any) => m.name)
      const tables = (d.tables || []).map((t: any) => String(t.table).split('.').pop())
      const head = names.length ? `指标库命中：${names.join('、')}` : d.need_new_metric ? `指标库里没有「${(d.metric_names || []).join('、') || '该指标'}」，由 AI 生成口径` : '不需要指标定义'
      return tables.length ? `${head}；读取表结构：${tables.join('、')}` : head
    }
    case 'harness': {
      const parts: string[] = []
      if (d.time_range?.start) parts.push(`时间 ${d.time_range.start} ~ ${d.time_range.end}`)
      if (d.user_filters?.length) parts.push(`用户筛选 ${d.user_filters.length} 项`)
      if (d.row_filters?.length) parts.push(`行级过滤 ${d.row_filters.length} 条`)
      const masked = Object.values(d.masked_columns || {}).reduce((n: number, v: any) => n + (v?.length || 0), 0)
      if (masked) parts.push(`敏感字段 ${masked} 个将脱敏`)
      if (d.join_policy === 'segmented') parts.push('跨表分段查询')
      return parts.join('；')
    }
    case 'plan': {
      const n = d.steps?.length || 0
      const fresh = (d.metrics || []).filter((m: any) => m.is_new).map((m: any) => m.name)
      return n ? `${n} 个查询步骤` + (d.combine ? '，跨表分段后合并' : '') + (fresh.length ? `；AI 生成指标：${fresh.join('、')}` : '') + (d.replanned ? '；按 Harness 校验结果重新规划过一次' : '') : ''
    }
    case 'query': {
      const s = d.steps || []
      return s.length ? s.map((x: any) => `${x.id} ${x.rows} 行`).join('、') + (d.segmented ? '（分段查询）' : '') : ''
    }
    case 'render': {
      const parts: string[] = []
      if (d.charts?.length) parts.push(`图表 ${d.charts.length} 张`)
      if (d.kpis?.length) parts.push(`关键数字 ${d.kpis.length} 个`)
      if (d.table) parts.push(`明细 ${d.table.rows} / ${d.table.total} 行` + (d.table.csv ? '，已生成 CSV' : ''))
      return parts.join('；')
    }
    case 'insight': return d.insight_chars ? `建议 ${d.insight_chars} 字，猜你想问 ${d.guess?.length || 0} 条` : ''
  }
  if (key.startsWith('sql_review:') || key.startsWith('answer_review:')) return reviewText(d, key.startsWith('sql_review:'))
  return ''
}

/** 审核 Agent 这一步的一句话结论 */
function reviewText(d: any, sql: boolean): string {
  if (!d?.verdict) return ''
  const what = sql ? 'SQL' : '回答'
  const why = d.summary ? `：${d.summary}` : ''
  if (d.verdict === 'error') return `没有完成审核（${d.review_error || '原因未知'}）`
  if (d.verdict === 'pass') return d.rejected ? `打回 ${d.rejected} 次，主 Agent 重写后通过${why}` : `通过${why}`
  const end = d.action === 'stopped' ? (sql ? '已按设置终止本轮' : '已按设置不展示文字解读') : '已按设置继续，并在回答里提示'
  return `打回 ${d.rejected || 1} 次后${what}仍没有通过，${end}${why}`
}

/** 审核 Agent 的步骤插在哪一步后面 */
const REVIEW_AFTER: Record<string, string> = { sql_review: 'plan', answer_review: 'insight' }

const steps = computed(() => {
  const byKey = new Map<string, SessionEvent>()
  for (const e of props.events) if (e.type === 'step' && e.name) byKey.set(e.name, e)
  // 固定的九步，加上这一轮实际出现的审核步骤（按出现顺序排在挂载环节后面）
  const defs: { key: string; label: string }[] = []
  for (const p of PIPELINE) {
    defs.push(p)
    for (const k of byKey.keys()) {
      const role = k.split(':')[0]
      if (k.includes(':') && REVIEW_AFTER[role] === p.key) defs.push({ key: k, label: role === 'sql_review' ? 'SQL 审核' : '回答审核' })
    }
  }
  const reached = defs.map((p) => byKey.has(p.key))
  const last = reached.lastIndexOf(true)
  return defs.map((p, i) => {
    const e = byKey.get(p.key)
    const status = e ? (e.status === 'ok' ? 'ok' : e.status === 'error' ? 'error' : 'running') : i < last ? 'skipped' : 'pending'
    return { ...p, title: e?.content || p.label, status, durationMs: e?.durationMs || 0, text: e ? summarize(p.key, detail(e)) : '', startedAt: e?.startedAt || '' }
  })
})
const current = computed(() => steps.value.find((s) => s.status === 'running') || [...steps.value].reverse().find((s) => s.status === 'ok' || s.status === 'error'))
const doneCount = computed(() => steps.value.filter((s) => s.status === 'ok').length)
const total = computed(() => steps.value.reduce((n, s) => n + (s.durationMs || 0), 0))
const expanded = computed(() => !props.collapsible || open.value)

// 当前步骤已经等了多久：优先用步骤的开始时间（刷新页面后也准）；
// 服务器与浏览器时区不一致时算出来会离谱，这时退回到「从看到这一步开始」计时
const since = ref(Date.now())
const now = ref(Date.now())
function startOf(s?: { startedAt?: string }): number {
  const t = s?.startedAt ? new Date(String(s.startedAt).replace(' ', 'T')).getTime() : NaN
  const gap = Date.now() - t
  return isFinite(t) && gap >= 0 && gap < 3600_000 ? t : Date.now()
}
watch(() => (current.value ? current.value.key + ':' + current.value.status : ''), () => { since.value = startOf(current.value) }, { immediate: true })
let timer = 0
onMounted(() => { timer = window.setInterval(() => { now.value = Date.now() }, 1000) })
onBeforeUnmount(() => clearInterval(timer))
const waited = computed(() => Math.max(0, Math.floor((now.value - since.value) / 1000)))
const usesModel = computed(() => !!current.value && (['intent', 'plan', 'insight'].includes(current.value.key) || current.value.key.includes('_review:')))
</script>

<template>
  <div class="steps" :class="{ running }">
    <button v-if="collapsible" class="steps-toggle" :aria-expanded="open" @click="open = !open">
      <Check class="ok-ico" />
      <span>已完成 {{ doneCount }} 个步骤 · 用时 {{ duration(total) }}</span>
      <ChevronDown class="chev" :class="{ up: open }" />
    </button>

    <template v-if="expanded">
      <ol class="rail" :style="{ gridTemplateColumns: `repeat(${steps.length}, minmax(0, 1fr))` }" :aria-label="'执行进度，共 ' + steps.length + ' 步'">
        <li v-for="(s, i) in steps" :key="s.key" :class="s.status" :title="s.title">
          <span class="node">
            <Loader2 v-if="s.status === 'running'" class="spin" />
            <Check v-else-if="s.status === 'ok'" />
            <CircleAlert v-else-if="s.status === 'error'" />
            <template v-else>{{ i + 1 }}</template>
          </span>
          <span class="name">{{ s.label }}</span>
        </li>
      </ol>

      <div v-if="running && current" class="now">
        <span class="now-title">{{ current.title }}</span>
        <span v-if="current.text" class="now-text">{{ current.text }}</span>
        <span v-else-if="current.status === 'running'" class="now-text">
          <span class="pulse">进行中…</span> 已等待 {{ waited }} 秒<template v-if="usesModel && waited >= 60">，模型响应较慢，可以继续等，也可以点「停止」</template>
        </span>
      </div>

      <ul v-if="!running || open" class="list">
        <li v-for="s in steps.filter((x) => x.status === 'ok' || x.status === 'error')" :key="s.key" :class="s.status">
          <span class="l-name">{{ s.title }}</span>
          <span class="l-text">{{ s.text }}</span>
          <span class="l-time">{{ duration(s.durationMs) }}</span>
        </li>
      </ul>
    </template>
  </div>
</template>

<style scoped>
.steps { min-width: 0; }
.steps-toggle { display: inline-flex; align-items: center; gap: 6px; border: none; background: transparent; padding: 2px 0; cursor: pointer; color: var(--text-3); font-size: calc(var(--fs) - 1px); }
.steps-toggle:hover { color: var(--text); }
.steps-toggle .ok-ico { width: 13px; height: 13px; color: var(--green-text); }
.steps-toggle .chev { width: 13px; height: 13px; transition: transform .15s; }
.steps-toggle .chev.up { transform: rotate(180deg); }

.rail { list-style: none; margin: 8px 0 0; padding: 0; display: grid; grid-template-columns: repeat(9, minmax(0, 1fr)); gap: 0; }
.rail li { position: relative; display: flex; flex-direction: column; align-items: center; gap: 5px; min-width: 0; }
.rail li::before { content: ""; position: absolute; top: 10px; left: calc(-50% + 12px); right: calc(50% + 12px); height: 2px; background: var(--border); border-radius: 2px; }
.rail li:first-child::before { display: none; }
.rail li.ok::before, .rail li.running::before, .rail li.error::before { background: var(--primary); }
.node { width: 22px; height: 22px; border-radius: 50%; display: inline-flex; align-items: center; justify-content: center; font-size: 11px; font-weight: 600; background: var(--bg-muted); color: var(--text-4); border: 1px solid var(--border); position: relative; z-index: 1; font-variant-numeric: tabular-nums; }
.node svg { width: 12px; height: 12px; }
.rail li.ok .node { background: var(--primary); border-color: var(--primary); color: var(--on-primary); }
.rail li.running .node { background: var(--primary-soft); border-color: var(--primary); color: var(--primary-text); }
.rail li.error .node { background: var(--red-soft); border-color: var(--red); color: var(--red-text); }
.name { font-size: calc(var(--fs) - 2px); color: var(--text-4); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; max-width: 100%; }
.rail li.ok .name { color: var(--text-3); }
.rail li.running .name { color: var(--text); font-weight: 600; }
.rail li.error .name { color: var(--red-text); }

.now { margin-top: 12px; display: flex; gap: 8px; align-items: baseline; font-size: calc(var(--fs) - 0.5px); min-width: 0; }
.now-title { font-weight: 600; color: var(--text); flex-shrink: 0; }
.now-text { color: var(--text-3); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }

.list { list-style: none; margin: 10px 0 0; padding: 0; display: flex; flex-direction: column; gap: 2px; }
.list li { display: grid; grid-template-columns: 150px minmax(0, 1fr) auto; gap: 10px; align-items: baseline; padding: 4px 8px; border-radius: var(--radius-sm); font-size: calc(var(--fs) - 1px); }
.list li:hover { background: var(--bg-hover); }
.l-name { color: var(--text-2); font-weight: 500; }
.l-text { color: var(--text-3); min-width: 0; overflow-wrap: anywhere; }
.l-time { color: var(--text-4); font-variant-numeric: tabular-nums; white-space: nowrap; }
.list li.error .l-text { color: var(--red-text); }
@media (max-width: 760px) {
  .name { display: none; }
  .list li { grid-template-columns: minmax(0, 1fr) auto; }
  .l-text { grid-column: 1 / -1; }
}
</style>
