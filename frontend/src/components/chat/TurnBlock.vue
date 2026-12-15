<script setup lang="ts">
/** 一个问数回合：用户问题 + 执行进度 / 话术 / 结果工作台 / 操作 */
import { computed, provide, reactive, ref } from 'vue'
import {
  BookOpenText, CalendarRange, ChevronRight, CircleAlert, ClipboardPlus, Copy, Download, Filter as FilterIcon, Highlighter, ListTree, RotateCcw,
  Send, SlidersHorizontal, Square, Star, ThumbsDown, ThumbsUp,
} from 'lucide-vue-next'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import Popover from '@/components/ui/Popover.vue'
import StepProgress from './StepProgress.vue'
import ResultWorkbench, { type FavoriteDraft } from './ResultWorkbench.vue'
import MarkableText from './MarkableText.vue'
import AnnotatePanel from './AnnotatePanel.vue'
import { ANNOTATE_KEY, newMarkId, type AnnotateCtx } from './annotate'
import {
  chatApi, type AnnotateBody, type ChatTurn, type MarkTarget, type ReplyMark, type SessionEvent, type TurnAnnotationRow,
  type TurnAnnotations, type TurnResult,
} from '@/api/chat'
import { labelMeta } from '@/api/eval'
import { useAuth } from '@/stores/auth'
import { confirm, toast } from '@/components/ui/toast'
import { copyText, downloadText, duration, fmtTime, INTENT_LABEL, INTENT_TAG, kfmt } from '@/utils/format'

const props = defineProps<{
  turn: ChatTurn
  events: SessionEvent[]
  stream?: { answer: string; insight: string }
  /** 会话里有回合正在执行：禁止再次提问 */
  busy?: boolean
  /** 这个回合上的打标（自己的 + 别人的） */
  annotation?: TurnAnnotations | null
}>()
const emit = defineEmits<{
  ask: [q: string]
  adjust: [t: ChatTurn]
  favorite: [f: FavoriteDraft, t: ChatTurn]
  trace: [t: ChatTurn]
  stop: []
  updated: [t: ChatTurn]
  annotated: [turnId: number, a: TurnAnnotations]
}>()
const auth = useAuth()

const r = computed<TurnResult | null>(() => (props.turn.result as TurnResult) || null)
const intent = computed(() => r.value?.intent || props.turn.intent || '')
const running = computed(() => props.turn.status === 'running')
const answer = computed(() => r.value?.answer || props.turn.answer || '')
const rewritten = computed(() => {
  const w = r.value?.rewritten || props.turn.rewritten || ''
  // 调整筛选后重查的回合：改写是在应用调整之前生成的，里面的日期可能已经不对，不展示
  if (props.turn.overrides) return ''
  return w && w.replace(/\s+/g, '') !== props.turn.question.replace(/\s+/g, '') ? w : ''
})
const hasBoard = computed(() => !!r.value && ['metric', 'detail', 'analysis'].includes(intent.value))
const filters = computed(() => r.value?.filters || [])
const notes = computed(() => r.value?.notes || [])
const notesOpen = ref(false)
const memory = computed(() => r.value?.memory_used || [])
const memUser = computed(() => memory.value.filter((m) => m.owner === 'user').length)
const memOpen = ref(false)
const memBtn = ref<HTMLElement | null>(null)
const usage = computed(() => r.value?.usage || {})
const SOURCE_CN: Record<string, string> = { user: '你的筛选', harness: 'Harness 规则', memory: '来自记忆库', default: '默认条件' }

// ---------------- 反馈 ----------------
const fbOpen = ref(false)
const fbText = ref('')
const fbBusy = ref(false)
async function rate(v: number) {
  if (v < 0 && props.turn.rating !== -1) {
    fbText.value = props.turn.feedback || ''
    fbOpen.value = true
    return
  }
  const next = props.turn.rating === v ? 0 : v
  const t = await chatApi.feedback(props.turn.id, next)
  emit('updated', { ...props.turn, rating: t.rating ?? null, feedback: t.feedback ?? null })
  if (next > 0) toast.success('感谢反馈')
}
async function submitDown() {
  fbBusy.value = true
  try {
    const t = await chatApi.feedback(props.turn.id, -1, fbText.value.trim() || undefined)
    emit('updated', { ...props.turn, rating: t.rating ?? -1, feedback: t.feedback ?? null })
    fbOpen.value = false
    toast.success('已记录，记忆 Agent 会据此反思并更新大模型记忆库')
  } finally {
    fbBusy.value = false
  }
}

// ---------------- 推送 / 评测集 / 收藏总结 ----------------
const pushing = ref(false)
async function push() {
  const ok = await confirm({ title: '推送到消息通道', message: '把这一轮的问题、结论、关键数字和分析建议发送到默认消息通道（默认是飞书群）。发送后群成员都能看到。', okText: '发送' })
  if (!ok) return
  pushing.value = true
  try {
    await chatApi.push(props.turn.id)
    toast.success('已推送到默认消息通道')
  } finally {
    pushing.value = false
  }
}
async function toCase() {
  await chatApi.toCase(props.turn.id)
  toast.success('已加入评测集，可在「问数评测」里补充期望结果')
}
/** 总结报告下载成 Markdown 文件 */
function downloadSummary() {
  const name = String((r.value as any)?.title || '会话总结').replace(/[\\/:*?"<>|]+/g, ' ').trim() || '会话总结'
  downloadText(name + '.md', answer.value, 'text/markdown;charset=utf-8')
}
function favSummary() {
  emit('favorite', {
    itemType: 'summary', title: (r.value as any)?.title || '会话总结',
    payload: { itemType: 'summary', question: props.turn.question, turn_intent: 'summary', text: answer.value },
  }, props.turn)
}

// ---------------- 在回复上打标（整体评价 + 划词标注片段） ----------------
const ann = computed<TurnAnnotations>(() => props.annotation || { mine: null, others: [] })
const mine = computed(() => ann.value.mine)
const myMarks = computed<ReplyMark[]>(() => mine.value?.marks || [])
const canAnnotate = computed(() => props.turn.status === 'success' && auth.can('eval:annotate'))
const annOpen = ref(false)
const annSaving = ref(false)
const lost = reactive<Record<string, string[]>>({ answer: [], insight: [] })
const lostIds = computed(() => [...(lost.answer || []), ...(lost.insight || [])])
const focusing = ref<{ id: string; target: MarkTarget } | null>(null)
const annBadge = computed(() => {
  const parts: string[] = []
  if (mine.value?.label) parts.push(labelMeta(mine.value.label).label)
  if (myMarks.value.length) parts.push(myMarks.value.length + ' 处')
  if (!parts.length && ann.value.others.length) parts.push(ann.value.others.length + ' 人已标')
  return parts.join(' · ')
})

function setMine(m: TurnAnnotationRow | null) {
  emit('annotated', props.turn.id, { mine: m, others: ann.value.others })
}
async function resync() {
  try {
    const a = await chatApi.annotation(props.turn.id)
    emit('annotated', props.turn.id, { mine: a.mine, others: a.others || [] })
  } catch {
    /* 读不到就保持现状 */
  }
}
// 打标请求排队发：每次发出时才取当时最新的片段标注，连续标几处也不会互相覆盖
let chain: Promise<unknown> = Promise.resolve()
let queued = 0
function enqueue(body: () => AnnotateBody): Promise<TurnAnnotationRow | null> {
  queued++
  const p = chain.then(async () => {
    try {
      const row = await chatApi.annotate(props.turn.id, body())
      queued--
      if (queued === 0) setMine(row)
      return row
    } catch (e) {
      queued--
      await resync()
      throw e
    }
  })
  chain = p.catch(() => {})
  return p
}
function commitMarks(next: ReplyMark[]) {
  const base: TurnAnnotationRow = mine.value || { id: 0, mode: 'turn', turnId: props.turn.id, tags: [] }
  setMine(next.length || base.id ? { ...base, marks: next } : null)
  enqueue(() => ({ marks: myMarks.value })).catch(() => {})
}
const annCtx: AnnotateCtx = {
  editable: canAnnotate,
  marks(target) {
    const others = ann.value.others.flatMap((o) => (o.marks || []).filter((m) => (m.target || 'answer') === target)
      .map((m) => ({ ...m, own: false, by: o.annotator?.displayName || '其他人' })))
    // 自己的放后面：和别人的重叠时以自己的颜色显示
    return [...others, ...myMarks.value.filter((m) => m.target === target).map((m) => ({ ...m, own: true }))]
  },
  add(p) {
    const m: ReplyMark = { ...p, id: newMarkId() }
    commitMarks([...myMarks.value, m])
    return m
  },
  update(id, patch) {
    commitMarks(myMarks.value.map((m) => (m.id === id ? { ...m, ...patch } : m)))
  },
  remove(id) {
    commitMarks(myMarks.value.filter((m) => m.id !== id))
  },
  focusing,
  focus(id) {
    const m = myMarks.value.find((x) => x.id === id)
    if (m) focusing.value = { id, target: m.target }
  },
  reportLost(target, ids) {
    const cur = lost[target] || []
    if (cur.length !== ids.length || cur.some((x, i) => x !== ids[i])) lost[target] = ids
  },
}
provide(ANNOTATE_KEY, annCtx)

async function saveAnnotation(body: AnnotateBody) {
  annSaving.value = true
  try {
    const row = await enqueue(() => ({ ...body, marks: myMarks.value }))
    annOpen.value = false
    if (!row) toast.success('打标已清空')
    else toast.success(['打标已保存', body.toMemory ? '已沉淀到用户记忆库' : '', body.toCase ? '已加入评测集' : ''].filter(Boolean).join('，'))
  } catch {
    /* 错误已提示 */
  } finally {
    annSaving.value = false
  }
}
async function clearAnnotation() {
  const ok = await confirm({
    title: '清除我的打标', danger: true, okText: '清除',
    message: '清除你对这条回复的整体评价、意见、修正和全部片段标注。已经沉淀到记忆库、加入评测集的内容不会被删除。',
  })
  if (!ok) return
  annSaving.value = true
  try {
    await chain
    await chatApi.unannotate(props.turn.id)
    setMine(null)
    annOpen.value = false
    toast.success('已清除')
  } catch {
    /* 错误已提示 */
  } finally {
    annSaving.value = false
  }
}
</script>

<template>
  <article class="turn" :data-turn="turn.id">
    <div class="q-row">
      <div class="q-bubble">{{ turn.question }}</div>
      <div class="q-meta">
        <span v-if="turn.overrides" class="tag tag-outline"><SlidersHorizontal /> 调整筛选后重查</span>
        <span>{{ fmtTime(turn.createdAt) }}</span>
      </div>
    </div>

    <div class="a">
      <!-- 执行中 -->
      <div v-if="running" class="run card">
        <StepProgress :events="events" running />
        <div v-if="stream?.answer" class="stream"><MarkdownView :source="stream.answer" /></div>
        <div v-if="stream?.insight" class="stream-insight">
          <div class="small muted" style="margin-bottom: 4px">正在生成分析建议…</div>
          <MarkdownView :source="stream.insight" compact />
        </div>
        <div class="run-foot">
          <span class="small muted">大模型每次调用需要 10~40 秒，整轮通常在 1 分钟左右</span>
          <span class="spacer" />
          <button class="btn btn-sm" @click="emit('stop')"><Square /> 停止</button>
        </div>
      </div>

      <!-- 失败 / 停止 -->
      <div v-else-if="turn.status === 'failed' || turn.status === 'stopped'" class="fail card">
        <div class="fail-head" :class="turn.status">
          <CircleAlert />
          <div style="min-width: 0; flex: 1">
            <div class="bold">{{ turn.status === 'stopped' ? '已停止' : '这一轮没有执行成功' }}</div>
            <div v-if="turn.error" class="fail-text">{{ turn.error }}</div>
          </div>
          <button class="btn btn-sm" :disabled="busy" @click="emit('ask', turn.question)"><RotateCcw /> 重试</button>
          <button class="btn btn-sm btn-ghost" @click="emit('trace', turn)"><ListTree /> 执行过程</button>
        </div>
        <StepProgress v-if="events.length" :events="events" style="margin-top: 12px" />
      </div>

      <!-- 成功 -->
      <template v-else>
        <div class="a-head">
          <span v-if="intent" class="tag" :class="INTENT_TAG[intent]">{{ INTENT_LABEL[intent] || intent }}</span>
          <span v-if="rewritten" class="understood ellipsis" :title="rewritten">已理解为：{{ rewritten }}</span>
        </div>

        <div class="answer" :class="{ summary: intent === 'summary' }">
          <MarkableText v-if="answer" :source="answer" target="answer" />
          <MarkdownView v-else source="（没有文字结论）" />
        </div>

        <div v-if="hasBoard" class="chips">
          <span v-if="r?.time_range?.start" class="chip" title="本次查询的时间范围">
            <CalendarRange /> {{ r.time_range.label && !r.time_range.label.includes('~') ? r.time_range.label + '：' : '' }}{{ r.time_range.start }} ~ {{ r.time_range.end }}
          </span>
          <span v-for="(f, i) in filters" :key="i" class="chip" :class="f.source" :title="SOURCE_CN[f.source || 'user'] || ''">
            <FilterIcon /> {{ f.label || `${f.column} ${f.op} ${f.value}` }}
            <span v-if="f.source && f.source !== 'user'" class="chip-src">{{ SOURCE_CN[f.source] }}</span>
          </span>
          <button class="chip chip-btn" :disabled="busy" title="修改时间范围或筛选条件后重新查询" @click="emit('adjust', turn)">
            <SlidersHorizontal /> 调整筛选
          </button>
          <button v-if="memory.length" ref="memBtn" class="chip chip-btn" title="这一轮参考的知识库片段（人工与大模型记忆库一起读取）" @click="memOpen = !memOpen">
            <BookOpenText /> 参考记忆：人工 {{ memUser }} · 大模型 {{ memory.length - memUser }}
          </button>
          <Popover :open="memOpen" :anchor="memBtn" :min-width="320" @close="memOpen = false">
            <div class="mem-list">
              <div v-for="(m, i) in memory" :key="i" class="mem-item">
                <span class="tag" :class="m.owner === 'user' ? 'tag-blue' : 'tag-purple'">{{ m.owner === 'user' ? '人工' : '大模型' }}</span>
                <span class="ellipsis" style="flex: 1" :title="m.title">{{ m.title }}</span>
                <span class="tiny faint">{{ m.score != null ? Number(m.score).toFixed(2) : '' }}</span>
              </div>
              <div class="tiny faint" style="padding: 6px 8px 2px">两类记忆冲突时以人工为准</div>
            </div>
          </Popover>
        </div>

        <div v-if="notes.length" class="notes">
          <button class="link-btn small" :aria-expanded="notesOpen" @click="notesOpen = !notesOpen">
            <ChevronRight class="chev" :class="{ open: notesOpen }" /> 口径与假设说明（{{ notes.length }} 条）
          </button>
          <ul v-if="notesOpen"><li v-for="(n, i) in notes" :key="i">{{ n }}</li></ul>
        </div>

        <ResultWorkbench v-if="hasBoard" :turn="turn" style="margin-top: 12px" @ask="(q) => emit('ask', q)" @favorite="(f) => emit('favorite', f, turn)" @updated="(t) => emit('updated', t)" />

        <div v-else-if="r?.guess?.length" class="chat-guess">
          <button v-for="g in r.guess" :key="g" class="chip chip-btn" :disabled="busy" @click="emit('ask', g)">{{ g }}</button>
        </div>

        <footer class="t-foot">
          <button class="icon-btn" :class="{ active: turn.rating === 1 }" title="有帮助" :aria-pressed="turn.rating === 1" @click="rate(1)"><ThumbsUp /></button>
          <button class="icon-btn" :class="{ active: turn.rating === -1 }" title="不对 / 没帮助" :aria-pressed="turn.rating === -1" @click="rate(-1)"><ThumbsDown /></button>
          <span class="v-divider" />
          <button
            v-if="canAnnotate || mine || ann.others.length" class="btn btn-sm btn-ghost" :class="{ 'ann-on': annOpen }" :aria-expanded="annOpen"
            :title="canAnnotate ? '给这条回复打标；也可以直接在回答或分析建议里选中文字，标出哪句话对、哪句话有问题' : '查看这条回复的打标'"
            @click="annOpen = !annOpen"
          >
            <Highlighter /> 打标<span v-if="annBadge" class="ann-badge">{{ annBadge }}</span>
          </button>
          <button class="btn btn-sm btn-ghost" @click="copyText(answer)"><Copy /> 复制结论</button>
          <button v-if="intent === 'summary' && auth.can('favorite:use')" class="btn btn-sm btn-ghost" @click="favSummary"><Star /> 收藏总结</button>
          <button v-if="intent === 'summary' && answer" class="btn btn-sm btn-ghost" title="下载成 Markdown 文件" @click="downloadSummary"><Download /> 下载报告</button>
          <button v-if="auth.can('channel:edit')" class="btn btn-sm btn-ghost" :disabled="pushing" @click="push"><Send /> 推送</button>
          <button v-if="hasBoard && auth.can('eval:edit')" class="btn btn-sm btn-ghost" title="把这一轮加入评测集，用于 问数评测与 RSI 自迭代" @click="toCase"><ClipboardPlus /> 加入评测集</button>
          <button v-if="intent !== 'summary'" class="btn btn-sm btn-ghost" @click="emit('trace', turn)"><ListTree /> 执行过程</button>
          <span class="spacer" />
          <span class="t-usage">
            <template v-if="turn.durationMs">用时 {{ duration(turn.durationMs) }}</template>
            <template v-if="usage.input_tokens || usage.output_tokens"> · {{ kfmt((usage.input_tokens || 0) + (usage.cache_read || 0) + (usage.cache_write || 0)) }} 入 / {{ kfmt(usage.output_tokens) }} 出</template>
          </span>
        </footer>

        <AnnotatePanel
          v-if="annOpen" :turn="turn" :mine="mine" :others="ann.others" :lost="lostIds" :editable="canAnnotate" :saving="annSaving"
          @save="saveAnnotation" @clear="clearAnnotation" @focus="annCtx.focus" @remove="annCtx.remove" @close="annOpen = false"
        />

        <div v-if="fbOpen" class="fb card">
          <div class="bold small">哪里不对？</div>
          <textarea v-model="fbText" class="textarea" rows="2" placeholder="例如：工单量应该按工单创建时间统计，不是业务日期；「加急」指 priority_code = 2。写得越具体，下次越准。" />
          <div class="row" style="justify-content: flex-end">
            <button class="btn btn-sm" @click="fbOpen = false">取消</button>
            <button class="btn btn-sm btn-primary" :disabled="fbBusy" @click="submitDown">提交反馈</button>
          </div>
        </div>
        <div v-else-if="turn.rating === -1 && turn.feedback" class="fb-done small muted">你的反馈：{{ turn.feedback }}</div>
      </template>
    </div>
  </article>
</template>

<style scoped>
.turn { margin-bottom: 30px; min-width: 0; }
.q-row { display: flex; flex-direction: column; align-items: flex-end; gap: 4px; margin-bottom: 12px; }
.q-bubble { max-width: min(720px, 86%); background: var(--primary-soft); color: var(--text); padding: 9px 14px; border-radius: var(--radius-lg); border-bottom-right-radius: calc(var(--r) * 0.4); font-size: calc(var(--fs) + 1px); line-height: 1.6; white-space: pre-wrap; overflow-wrap: anywhere; }
.q-meta { display: flex; align-items: center; gap: 8px; font-size: calc(var(--fs) - 2px); color: var(--text-4); }
.a { min-width: 0; }
.a-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; min-width: 0; }
.understood { font-size: calc(var(--fs) - 1px); color: var(--text-3); }
.answer { max-width: 900px; }
.answer.summary { background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-lg); padding: 16px 20px; max-width: none; }

.chips { display: flex; flex-wrap: wrap; gap: 6px; margin-top: 10px; align-items: center; }
.chip { display: inline-flex; align-items: center; gap: 5px; min-height: 26px; padding: 2px 10px; border-radius: var(--radius-pill); border: 1px solid var(--border); background: var(--bg-elev); color: var(--text-2); font-size: calc(var(--fs) - 1px); line-height: 1.4; max-width: 100%; }
.chip svg { width: 12px; height: 12px; color: var(--text-4); flex-shrink: 0; }
.chip-src { color: var(--text-4); font-size: calc(var(--fs) - 2px); padding-left: 5px; border-left: 1px solid var(--border); margin-left: 2px; white-space: nowrap; }
.chip-btn { cursor: pointer; color: var(--primary-text); border-style: dashed; border-color: var(--border-strong); text-align: left; }
.chip-btn svg { color: var(--primary-text); }
.chip-btn:hover { background: var(--primary-soft); border-style: solid; border-color: var(--primary-soft-2); }
.chip-btn:disabled { opacity: .5; cursor: not-allowed; }
.chip-btn:focus-visible { outline: none; box-shadow: var(--ring); }
.mem-list { padding: 4px; max-width: 420px; }
.mem-item { display: flex; align-items: center; gap: 8px; padding: 6px 8px; font-size: calc(var(--fs) - 0.5px); }

.notes { margin-top: 8px; }
.notes ul { margin: 6px 0 0; padding-left: 22px; color: var(--text-2); font-size: calc(var(--fs) - 0.5px); line-height: 1.75; max-width: 900px; }
.chev { transition: transform .15s; }
.chev.open { transform: rotate(90deg); }
.chat-guess { display: flex; flex-wrap: wrap; gap: 8px; margin-top: 12px; }

.t-foot { display: flex; align-items: center; gap: 4px; margin-top: 10px; flex-wrap: wrap; }
.t-foot .v-divider { margin: 0 4px; }
.t-usage { font-size: calc(var(--fs) - 2px); color: var(--text-4); font-variant-numeric: tabular-nums; white-space: nowrap; }
.ann-on { background: var(--primary-soft); color: var(--primary-text); }
.ann-badge { margin-left: 4px; padding: 0 6px; border-radius: var(--radius-pill); background: var(--bg-muted); color: var(--text-2); font-size: calc(var(--fs) - 2px); line-height: 18px; }
.ann-on .ann-badge { background: var(--bg-elev); }
.fb { margin-top: 8px; padding: 12px 14px; display: flex; flex-direction: column; gap: 8px; max-width: 640px; }
.fb-done { margin-top: 6px; }

.run { padding: 14px 16px 12px; }
.stream { margin-top: 14px; padding-top: 12px; border-top: 1px solid var(--divider); max-width: 900px; }
.stream-insight { margin-top: 10px; padding: 10px 12px; background: var(--bg-muted); border-radius: var(--radius); max-height: 220px; overflow: auto; }
.run-foot { display: flex; align-items: center; gap: 8px; margin-top: 12px; }
.fail { padding: 14px 16px; }
.fail-head { display: flex; align-items: flex-start; gap: 10px; }
.fail-head > svg { width: 17px; height: 17px; color: var(--red-text); flex-shrink: 0; margin-top: 2px; }
.fail-head.stopped > svg { color: var(--text-3); }
.fail-text { color: var(--text-2); margin-top: 2px; line-height: 1.65; white-space: pre-wrap; overflow-wrap: anywhere; }
</style>
