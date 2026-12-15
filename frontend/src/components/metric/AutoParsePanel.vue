<script setup lang="ts">
/**
 * 指标自动解析（按提问频次，T+1）：设置 + 解析记录 + 每个候选的结论。
 * 问数时指标库没有的指标先不登记；每天到点读取前一天的问数记录，同一个口径被问得够多才自动解析登记，
 * 已有同口径的不重复登记，名字相近但口径不同的会区分命名。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { AlertTriangle, ChevronRight, LoaderCircle, Play, RefreshCw, Sparkles } from 'lucide-vue-next'
import Switch from '@/components/ui/Switch.vue'
import Empty from '@/components/ui/Empty.vue'
import { toast } from '@/components/ui/toast'
import { fmtTime, duration, thousands } from '@/utils/format'
import { DECISIONS, metricOpsApi, type AutoConfig, type Candidate, type ParseRun } from '@/api/metricOps'

const props = defineProps<{ canEdit: boolean }>()
const emit = defineEmits<{ changed: [] }>()

// ---------------- 设置 ----------------
const cfg = ref<AutoConfig | null>(null)
const draft = reactive<Partial<AutoConfig>>({})
const saving = ref(false)
const FIELDS = ['enabled', 'runTime', 'windowDays', 'uvGt', 'countGt', 'singleGt', 'publishStatus'] as const
const dirty = computed(() => !!cfg.value && FIELDS.some((k) => (draft as any)[k] !== (cfg.value as any)[k]))

async function loadConfig() {
  try {
    cfg.value = await metricOpsApi.config()
    for (const k of FIELDS) (draft as any)[k] = (cfg.value as any)[k]
  } catch {
    /* 错误已提示 */
  }
}
async function save() {
  saving.value = true
  try {
    cfg.value = await metricOpsApi.saveConfig({ ...draft })
    for (const k of FIELDS) (draft as any)[k] = (cfg.value as any)[k]
    toast.success('设置已保存')
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}
const nextText = computed(() => {
  const c = cfg.value
  if (!c) return ''
  if (!c.enabled) return '自动解析已关闭：问数时指标库没有的指标会当场登记'
  const n = c.nextRunAt ? fmtTime(c.nextRunAt).slice(0, 16) : ''
  return (n ? `下次解析：${n}` : '') + (c.lastBizDate ? `，已解析到 ${c.lastBizDate}` : '')
})

// ---------------- 解析记录 ----------------
const iso = (d: Date) => `${d.getFullYear()}-${String(d.getMonth() + 1).padStart(2, '0')}-${String(d.getDate()).padStart(2, '0')}`
const today = iso(new Date())
const bizDate = ref(iso(new Date(Date.now() - 86400000)))
const runs = ref<ParseRun[]>([])
const loadingRuns = ref(false)
const starting = ref(false)
const selected = ref<number | null>(null)
const detail = ref<{ run: ParseRun; candidates: Candidate[] } | null>(null)
const loadingDetail = ref(false)
let timer: number | undefined

async function loadRuns() {
  loadingRuns.value = true
  try {
    runs.value = await metricOpsApi.runs()
    if (selected.value === null && runs.value.length) select(runs.value[0].id)
  } catch {
    /* 错误已提示 */
  } finally {
    loadingRuns.value = false
  }
}
async function select(id: number) {
  selected.value = id
  loadingDetail.value = true
  try {
    detail.value = await metricOpsApi.runDetail(id)
  } catch {
    detail.value = null
  } finally {
    loadingDetail.value = false
  }
}
async function runNow() {
  starting.value = true
  try {
    const r = await metricOpsApi.run(bizDate.value)
    toast.success(`开始解析 ${r.bizDate} 的问数记录`)
    selected.value = r.runId
    await loadRuns()
    await select(r.runId)
    poll(r.runId)
  } catch {
    /* 错误已提示 */
  } finally {
    starting.value = false
  }
}
/** 解析要调模型，一般几十秒：每 3 秒看一次，结束后刷新列表并通知指标列表刷新 */
function poll(id: number) {
  window.clearTimeout(timer)
  timer = window.setTimeout(async () => {
    try {
      const d = await metricOpsApi.runDetail(id)
      if (selected.value === id) detail.value = d
      if (d.run.status === 'running') return poll(id)
      await loadRuns()
      await loadConfig()
      if (d.run.status === 'success') {
        toast.success(`解析完成：新登记 ${d.run.stats?.created ?? 0} 个，已有同口径 ${d.run.stats?.sameExists ?? 0} 个`)
        emit('changed')
      } else toast.error('解析失败：' + (d.run.error || '未知错误'))
    } catch {
      /* 下一次刷新时再看 */
    }
  }, 3000)
}

const STATUS: Record<string, { label: string; tag: string }> = {
  running: { label: '解析中', tag: 'tag-blue' },
  success: { label: '完成', tag: 'tag-green' },
  failed: { label: '失败', tag: 'tag-red' },
}
const statItems = computed(() => {
  const s = detail.value?.run.stats || {}
  return [
    { label: '问数记录', v: s.turns },
    { label: '待解析口径', v: s.candidates },
    { label: '达到条件', v: s.qualified },
    { label: '新登记', v: s.created, strong: true },
    { label: '已有同口径', v: s.sameExists },
    { label: '区分命名', v: s.distinguished },
    { label: '解析失败', v: s.failed },
  ]
})
const expanded = ref<Set<number>>(new Set())
function toggle(id: number) {
  const s = new Set(expanded.value)
  s.has(id) ? s.delete(id) : s.add(id)
  expanded.value = s
}

onMounted(() => {
  loadConfig()
  loadRuns()
})
onBeforeUnmount(() => window.clearTimeout(timer))
</script>

<template>
  <div class="ap">
    <!-- 设置 -->
    <div class="card card-pad">
      <div class="ap-head">
        <div>
          <div class="ap-title"><Sparkles /> 按提问频次自动解析</div>
          <p class="hint ap-desc">
            开启后，问数时指标库里没有的指标不再当场登记：每天到点读取前一天（T）的问数记录，同一个口径被问得够多才自动解析登记。
            指标库里已有同口径的不重复登记，只把用户的叫法补进同义词；名字相近但口径不同的（如「GMV」与「风控GMV」）会区分命名并写明区别。
          </p>
        </div>
        <Switch v-if="cfg" :model-value="!!draft.enabled" :disabled="!canEdit" label="开启" @update:model-value="draft.enabled = $event" />
      </div>
      <template v-if="cfg">
        <div class="ap-grid">
          <div class="field">
            <label for="ap-time">每天几点解析</label>
            <input id="ap-time" v-model="draft.runTime" type="time" class="input" :disabled="!canEdit" />
            <div class="hint">解析前一天（T）的问数记录</div>
          </div>
          <div class="field">
            <label for="ap-days">统计最近几天</label>
            <input id="ap-days" v-model.number="draft.windowDays" type="number" min="1" max="30" class="input" :disabled="!canEdit" />
            <div class="hint">1 = 只看 T 当天</div>
          </div>
          <div class="field">
            <label>解析出的指标</label>
            <div class="segmented">
              <button :class="{ active: draft.publishStatus === 'active' }" :disabled="!canEdit" @click="draft.publishStatus = 'active'">直接生效</button>
              <button :class="{ active: draft.publishStatus === 'draft' }" :disabled="!canEdit" @click="draft.publishStatus = 'draft'">先放草稿</button>
            </div>
            <div class="hint">草稿需要在指标列表里确认后才会被问数命中</div>
          </div>
        </div>
        <div class="field">
          <label>满足任一条件才解析</label>
          <div class="ap-cond">
            <span class="tag tag-blue">多人</span>
            <span>提问人数 &gt;</span><input v-model.number="draft.uvGt" type="number" min="0" class="input input-sm ap-num" aria-label="提问人数阈值" :disabled="!canEdit" />
            <span>且 提问次数 &gt;</span><input v-model.number="draft.countGt" type="number" min="0" class="input input-sm ap-num" aria-label="提问次数阈值" :disabled="!canEdit" />
            <span class="ap-or">或</span>
            <span class="tag tag-purple">单人</span>
            <span>同一个人提问次数 &gt;</span><input v-model.number="draft.singleGt" type="number" min="0" class="input input-sm ap-num" aria-label="单人提问次数阈值" :disabled="!canEdit" />
          </div>
          <div class="hint">「同一个口径」按口径 SQL 判断：写法不同（别名、大小写、条件顺序）但口径相同的算同一个；评测、RSI 自动跑出来的问数不计入</div>
        </div>
        <div class="row">
          <span class="small muted">{{ nextText }}</span>
          <span class="spacer" />
          <button v-if="canEdit" class="btn btn-primary btn-sm" :disabled="!dirty || saving" @click="save">保存设置</button>
        </div>
      </template>
      <div v-else class="skeleton" style="height: 120px" />
    </div>

    <!-- 解析记录 -->
    <div class="card">
      <div class="ap-bar">
        <div class="ap-title">解析记录</div>
        <span class="spacer" />
        <template v-if="canEdit">
          <input v-model="bizDate" type="date" class="input input-sm ap-date" :max="today" aria-label="要解析的日期" />
          <button class="btn btn-sm" :disabled="starting || !!cfg?.running" @click="runNow">
            <LoaderCircle v-if="starting || cfg?.running" class="spin" /><Play v-else /> 解析这一天
          </button>
        </template>
        <button class="btn btn-sm btn-ghost" title="刷新" :disabled="loadingRuns" @click="loadRuns"><RefreshCw :class="{ spin: loadingRuns }" /></button>
      </div>
      <Empty v-if="!runs.length && !loadingRuns" :icon="Sparkles" title="还没有解析记录" description="到了每天的解析时间会自动解析前一天的问数记录；也可以选一个日期手动解析。" />
      <div v-else class="table-wrap ap-runs">
        <table class="table">
          <thead>
            <tr>
              <th>业务日期（T）</th><th>触发</th><th>状态</th><th class="num">问数记录</th><th class="num">待解析口径</th><th class="num">达到条件</th>
              <th class="num">新登记</th><th class="num">已有同口径</th><th class="num">区分命名</th><th>开始时间</th><th class="num">耗时</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="r in runs" :key="r.id" class="clickable" :class="{ on: r.id === selected }" @click="select(r.id)">
              <td class="bold">{{ r.bizDate }}</td>
              <td>{{ r.triggerType === 'schedule' ? '定时' : '手动' }}</td>
              <td><span class="tag" :class="STATUS[r.status]?.tag">{{ STATUS[r.status]?.label || r.status }}</span></td>
              <td class="num">{{ thousands(r.stats?.turns ?? 0) }}</td>
              <td class="num">{{ r.stats?.candidates ?? '—' }}</td>
              <td class="num">{{ r.stats?.qualified ?? '—' }}</td>
              <td class="num bold">{{ r.stats?.created ?? '—' }}</td>
              <td class="num">{{ r.stats?.sameExists ?? '—' }}</td>
              <td class="num">{{ r.stats?.distinguished ?? '—' }}</td>
              <td class="muted nowrap">{{ fmtTime(r.startedAt) }}</td>
              <td class="num muted">{{ r.finishedAt ? duration(new Date(r.finishedAt).getTime() - new Date(r.startedAt).getTime()) : '—' }}</td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 某一批的候选与结论 -->
    <div v-if="detail" class="card card-pad">
      <div class="row wrap" style="margin-bottom: 10px">
        <div class="ap-title">{{ detail.run.bizDate }} 的解析结论</div>
        <span class="tag" :class="STATUS[detail.run.status]?.tag">{{ STATUS[detail.run.status]?.label }}</span>
        <LoaderCircle v-if="detail.run.status === 'running' || loadingDetail" class="spin muted" style="width: 14px; height: 14px" />
        <span v-if="detail.run.inputTokens" class="small muted">模型用量 {{ thousands(detail.run.inputTokens) }} / {{ thousands(detail.run.outputTokens) }} tokens</span>
      </div>
      <div class="ap-stats">
        <div v-for="s in statItems" :key="s.label" class="ap-stat">
          <div class="ap-stat-l">{{ s.label }}</div>
          <div class="ap-stat-v" :class="{ strong: s.strong }">{{ s.v ?? '—' }}</div>
        </div>
      </div>
      <div v-if="detail.run.error" class="notice notice-warn" style="margin: 10px 0 0"><AlertTriangle /><span>{{ detail.run.error }}</span></div>
      <div v-if="detail.run.status === 'running'" class="empty-box" style="margin-top: 10px">正在统计口径、调用模型判断同口径与区分命名……</div>
      <div v-else-if="!detail.candidates.length" class="empty-box" style="margin-top: 10px">这一天没有需要解析的指标：问数时用到的指标都已经在指标库里，或者没有指标类问数</div>
      <div v-else class="table-wrap" style="margin-top: 12px">
        <table class="table">
          <thead>
            <tr><th style="width: 22%">指标（问数时的叫法）</th><th>提问</th><th>结论</th><th>登记为 / 匹配到</th><th style="width: 40%">说明</th></tr>
          </thead>
          <tbody>
            <template v-for="c in detail.candidates" :key="c.id">
              <tr>
                <td>
                  <div class="cell-main">{{ c.name }}</div>
                  <div v-if="c.nameVariants.length > 1" class="cell-sub" :title="c.nameVariants.join('、')">也叫：{{ c.nameVariants.filter((n) => n !== c.name).join('、') }}</div>
                </td>
                <td class="nowrap">
                  <span :class="{ bold: c.qualified }">{{ c.uv }} 人 · {{ c.askCount }} 次</span>
                  <div class="cell-sub">单人最多 {{ c.maxUserCount }} 次</div>
                </td>
                <td><span class="tag" :class="DECISIONS[c.decision]?.tag">{{ DECISIONS[c.decision]?.label || c.decision }}</span></td>
                <td>
                  <template v-if="c.metric">
                    <div class="cell-main">{{ c.metric.name }}</div>
                    <div class="cell-sub mono">{{ c.metric.code }}<span v-if="c.metric.status === 'draft'"> · 草稿</span></div>
                  </template>
                  <span v-else class="faint">—</span>
                </td>
                <td>
                  <div v-for="s in c.similar.filter((x) => x.diff)" :key="s.code" class="ap-diff">
                    <span class="tag tag-orange">与 {{ s.name || s.code }} 的区别</span> {{ s.diff }}
                  </div>
                  <div class="small muted ap-reason">{{ c.reason }}</div>
                  <button class="link-btn small" @click="toggle(c.id)"><ChevronRight :class="{ rot: expanded.has(c.id) }" /> 口径与提问样例</button>
                </td>
              </tr>
              <tr v-if="expanded.has(c.id)" class="ap-more">
                <td colspan="5">
                  <div v-if="c.definition?.caliber" class="small" style="margin-bottom: 6px">问数时 AI 给的口径：{{ c.definition.caliber }}</div>
                  <pre v-if="c.definition?.caliber_sql" class="code-block" style="margin: 0 0 8px; max-height: 160px">{{ c.definition.caliber_sql }}</pre>
                  <div class="small muted">提问样例：</div>
                  <ul class="ap-samples"><li v-for="q in c.samples" :key="q.turnId">{{ q.question }}</li></ul>
                </td>
              </tr>
            </template>
          </tbody>
        </table>
      </div>
    </div>
  </div>
</template>

<style scoped>
.ap { display: flex; flex-direction: column; gap: 14px; }
.ap-head { display: flex; gap: 16px; align-items: flex-start; justify-content: space-between; margin-bottom: 8px; }
.ap-title { display: flex; align-items: center; gap: 6px; font-weight: 650; font-size: calc(var(--fs) + 1px); }
.ap-title svg { width: 16px; height: 16px; color: var(--primary-text); }
.ap-desc { margin: 6px 0 0; line-height: 1.7; max-width: 880px; }
.ap-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 220px)); gap: 16px; margin-top: 6px; }
.ap-cond { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.ap-num { width: 72px; }
.ap-or { color: var(--text-3); margin: 0 6px; }
.ap-bar { display: flex; align-items: center; gap: 8px; padding: 12px 14px; border-bottom: 1px solid var(--divider); }
.ap-date { width: 150px; }
.ap-runs { border: none; border-radius: 0; box-shadow: none; }
.ap-runs tr.clickable { cursor: pointer; }
.ap-runs tr.on td { background: var(--primary-soft); }
.ap-stats { display: grid; grid-template-columns: repeat(7, 1fr); border: 1px solid var(--border); border-radius: var(--radius-md); }
.ap-stat { padding: 8px 12px; }
.ap-stat + .ap-stat { border-left: 1px solid var(--divider); }
.ap-stat-l { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); white-space: nowrap; }
.ap-stat-v { font-size: calc(var(--fs) + 5px); font-weight: 600; }
.ap-stat-v.strong { color: var(--primary-text); }
.ap-diff { margin-bottom: 4px; line-height: 1.6; }
.ap-reason { line-height: 1.6; margin-bottom: 2px; }
.ap-more td { background: var(--bg-muted); }
.ap-samples { margin: 4px 0 0; padding-left: 18px; }
.rot { transform: rotate(90deg); }
.link-btn svg { transition: transform .15s; }
@media (max-width: 1100px) {
  .ap-grid { grid-template-columns: 1fr 1fr; }
  .ap-stats { grid-template-columns: repeat(4, 1fr); }
}
</style>
