<script setup lang="ts">
/**
 * 问答回合下方的打标面板：整体评价、问题标签、回复上的片段标注、意见与修正，
 * 以及是否沉淀到用户记忆库、加入评测集。别人的打标只读显示在最下面。
 */
import { computed, reactive, ref, watch } from 'vue'
import { ChevronRight, Highlighter, LoaderCircle, LocateFixed, Trash2, X } from 'lucide-vue-next'
import { LABELS, labelMeta } from '@/api/eval'
import type { AnnotateBody, ChatTurn, ReplyMark, TurnAnnotationRow } from '@/api/chat'
import { KIND_META, TARGET_LABEL, isProblem, kindTag } from './annotate'
import { ago, fmtTime } from '@/utils/format'

const props = defineProps<{
  turn: ChatTurn
  mine: TurnAnnotationRow | null
  others: TurnAnnotationRow[]
  /** 自己的标注里，在回复原文中找不到的（回复内容变了） */
  lost: string[]
  editable: boolean
  saving: boolean
}>()
const emit = defineEmits<{ save: [body: AnnotateBody]; clear: []; focus: [id: string]; remove: [id: string]; close: [] }>()

const PROBLEM_TAGS = ['意图错', '口径错', 'SQL 错', '筛选错', '数据不准', '话术差']

const marks = computed<ReplyMark[]>(() =>
  [...(props.mine?.marks || [])].sort((a, b) => (a.target === b.target ? a.start - b.start : a.target === 'answer' ? -1 : 1)))
const problems = computed(() => marks.value.filter((m) => isProblem(m.kind)).length)
const answer = computed(() => props.turn.result?.answer || props.turn.answer || '')
const sql = computed(() => (props.turn.result?.sql_steps || []).map((s) => s.sql).filter(Boolean).join('\n\n'))

const m0 = props.mine
const form = reactive({
  label: m0?.label || '',
  tags: [...(m0?.tags || [])],
  comment: m0?.comment || '',
  correctedReply: m0?.correctedReply || '',
  correctedSql: m0?.correctedSql || '',
  toMemory: false,
  toCase: false,
})
const fixOpen = ref(!!(form.correctedReply || form.correctedSql))
/** 有意见、修正，或在回复上指出了问题，才值得沉淀到记忆库 */
const memorable = computed(() => !!(form.comment.trim() || form.correctedReply.trim() || form.correctedSql.trim() || problems.value))
const memTouched = ref(false)
form.toMemory = !!m0?.memoryDocId || memorable.value
watch(memorable, (v) => {
  if (!memTouched.value) form.toMemory = v
})
watch(() => form.correctedSql, (v) => {
  if (!v.trim()) form.toCase = false
})
const filled = computed(() => !!(form.label || form.tags.length || form.comment.trim() || form.correctedReply.trim() || form.correctedSql.trim() || marks.value.length))

function toggleTag(t: string) {
  form.tags = form.tags.includes(t) ? form.tags.filter((x) => x !== t) : [...form.tags, t]
}
function onMemory(e: Event) {
  memTouched.value = true
  form.toMemory = (e.target as HTMLInputElement).checked
}
function save() {
  emit('save', {
    label: form.label || null,
    tags: form.tags,
    comment: form.comment.trim(),
    correctedReply: form.correctedReply.trim(),
    correctedSql: form.correctedSql.trim(),
    toMemory: form.toMemory && memorable.value,
    toCase: form.toCase && !!form.correctedSql.trim(),
  })
}
</script>

<template>
  <section class="ap card" aria-label="给这条回复打标">
    <header class="ap-head">
      <Highlighter class="ap-ico" />
      <span class="bold">给这条回复打标</span>
      <span v-if="mine?.updatedAt" class="tiny faint" :title="fmtTime(mine.updatedAt)">上次保存 {{ ago(mine.updatedAt) }}</span>
      <span class="spacer" />
      <button class="icon-btn sm" title="收起" @click="emit('close')"><X /></button>
    </header>
    <p v-if="editable" class="ap-tip">在上面的回答或分析建议里<b>选中一段文字</b>，就能标出这句话对不对、哪里有问题；整体评价和修正写在这里。</p>

    <fieldset v-if="editable || mine" class="ap-form" :disabled="!editable">
      <div class="ap-row">
        <span class="ap-k">整体评价</span>
        <div class="segmented" role="radiogroup" aria-label="整体评价">
          <button
            v-for="l in LABELS" :key="l.value" type="button" role="radio" :aria-checked="form.label === l.value"
            :class="{ active: form.label === l.value }" @click="form.label = form.label === l.value ? '' : l.value"
          >{{ l.label }}</button>
        </div>
      </div>
      <div class="ap-row">
        <span class="ap-k">问题标签</span>
        <div class="row wrap" style="gap: 6px">
          <button
            v-for="t in PROBLEM_TAGS" :key="t" type="button" class="tag quick" :class="{ 'tag-blue': form.tags.includes(t) }"
            :aria-pressed="form.tags.includes(t)" @click="toggleTag(t)"
          >{{ t }}</button>
          <span v-for="t in form.tags.filter((x) => !PROBLEM_TAGS.includes(x))" :key="t" class="tag tag-blue">{{ t }}</span>
        </div>
      </div>

      <div class="ap-row top">
        <span class="ap-k">片段标注</span>
        <div class="ap-marks">
          <div v-if="!marks.length" class="small muted">{{ editable ? '还没有。选中回复里的文字试试。' : '没有片段标注' }}</div>
          <div v-for="m in marks" :key="m.id" class="ap-mark" :class="{ lost: lost.includes(m.id) }">
            <span class="tag" :class="kindTag(m.kind)">{{ KIND_META[m.kind]?.label || m.kind }}</span>
            <div class="ap-mark-body">
              <div class="ap-quote" :title="m.quote">
                <span v-if="m.target !== 'answer'" class="tag tag-outline">{{ TARGET_LABEL[m.target] }}</span>「{{ m.quote }}」
              </div>
              <div v-if="m.comment || m.correction" class="tiny muted">
                {{ m.comment || '' }}<template v-if="m.comment && m.correction">；</template><template v-if="m.correction">应为：{{ m.correction }}</template>
              </div>
              <div v-if="lost.includes(m.id)" class="tiny faint">回复里找不到这段文字了</div>
            </div>
            <button v-if="!lost.includes(m.id)" type="button" class="icon-btn sm" title="定位到这段文字" @click="emit('focus', m.id)"><LocateFixed /></button>
            <button v-if="editable" type="button" class="icon-btn sm" title="删除这处标注" @click="emit('remove', m.id)"><Trash2 /></button>
          </div>
        </div>
      </div>

      <div class="ap-row top">
        <label class="ap-k" :for="'ap-c-' + turn.id">意见</label>
        <textarea :id="'ap-c-' + turn.id" v-model="form.comment" class="textarea" rows="2" maxlength="4000" placeholder="哪里不对、正确的理解是什么。写得越具体，沉淀到记忆库后越有用。" />
      </div>

      <button type="button" class="link-btn small ap-fix" :aria-expanded="fixOpen" @click="fixOpen = !fixOpen">
        <ChevronRight class="chev" :class="{ open: fixOpen }" /> 填写修正（修正后的回复 / SQL）
      </button>
      <template v-if="fixOpen">
        <div class="ap-row top">
          <span class="ap-k">修正回复</span>
          <div class="ap-fill">
            <textarea v-model="form.correctedReply" class="textarea" rows="3" placeholder="可选：这道题应该怎么回答" />
            <button v-if="answer && editable" type="button" class="link-btn tiny" @click="form.correctedReply = answer">填入原回复再改</button>
          </div>
        </div>
        <div class="ap-row top">
          <span class="ap-k">修正 SQL</span>
          <div class="ap-fill">
            <textarea v-model="form.correctedSql" class="textarea mono" rows="5" spellcheck="false" placeholder="可选：正确的 SQL。有了它才能加入评测集做结果比对。" />
            <button v-if="sql && editable" type="button" class="link-btn tiny" @click="form.correctedSql = sql">填入原 SQL 再改</button>
          </div>
        </div>
      </template>

      <div class="ap-sinks">
        <label class="check">
          <input type="checkbox" :checked="form.toMemory && memorable" :disabled="!memorable" @change="onMemory" />
          <span>沉淀到用户记忆库<span class="tiny muted">（生成一条纠错经验，之后回答同类问题时参考）</span></span>
        </label>
        <label class="check">
          <input v-model="form.toCase" type="checkbox" :disabled="!form.correctedSql.trim()" />
          <span>加入评测集<span class="tiny muted">（需要修正后的 SQL）</span></span>
        </label>
        <span v-if="mine?.memoryDocId" class="tag tag-green">已沉淀到用户记忆库</span>
      </div>
    </fieldset>

    <footer v-if="editable" class="ap-foot">
      <button v-if="mine && mine.id" type="button" class="btn btn-sm btn-ghost danger-text" :disabled="saving" @click="emit('clear')">清除我的打标</button>
      <span class="spacer" />
      <button type="button" class="btn btn-sm" @click="emit('close')">取消</button>
      <button type="button" class="btn btn-sm btn-primary" :disabled="saving || (!filled && !(mine && mine.id))" @click="save">
        <LoaderCircle v-if="saving" class="spin" /> 保存
      </button>
    </footer>

    <details v-if="others.length" class="ap-others" :open="!editable">
      <summary>其他人的打标（{{ others.length }}）</summary>
      <div v-for="o in others" :key="o.id" class="ap-other">
        <div class="row" style="gap: 6px">
          <span class="bold small">{{ o.annotator?.displayName || '其他人' }}</span>
          <span v-if="o.mode === 'eval'" class="tag tag-purple">评测复核</span>
          <span v-if="o.label" class="tag" :class="labelMeta(o.label).tag">{{ labelMeta(o.label).label }}</span>
          <span v-for="t in o.tags || []" :key="t" class="tag">{{ t }}</span>
          <span class="spacer" />
          <span class="tiny faint" :title="fmtTime(o.updatedAt || o.createdAt)">{{ ago(o.updatedAt || o.createdAt) }}</span>
        </div>
        <p v-if="o.comment" class="small ap-other-text">{{ o.comment }}</p>
        <ul v-if="(o.marks || []).length" class="ap-other-marks">
          <li v-for="m in o.marks || []" :key="m.id">
            <span class="tag" :class="kindTag(m.kind)">{{ KIND_META[m.kind]?.label || m.kind }}</span>
            「{{ m.quote }}」<template v-if="m.comment">：{{ m.comment }}</template><template v-if="m.correction">；应为：{{ m.correction }}</template>
          </li>
        </ul>
      </div>
    </details>
  </section>
</template>

<style scoped>
.ap { margin-top: 8px; padding: 12px 14px; max-width: 900px; display: flex; flex-direction: column; gap: 10px; }
.ap-head { display: flex; align-items: center; gap: 8px; }
.ap-ico { width: 15px; height: 15px; color: var(--primary-text); }
.ap-tip { margin: -4px 0 0; font-size: calc(var(--fs) - 1px); color: var(--text-3); line-height: 1.6; }
.ap-form { border: none; padding: 0; margin: 0; min-width: 0; display: flex; flex-direction: column; gap: 10px; }
.ap-row { display: flex; align-items: center; gap: 12px; min-width: 0; }
.ap-row.top { align-items: flex-start; }
.ap-k { flex-shrink: 0; width: 60px; font-size: calc(var(--fs) - 0.5px); color: var(--text-3); line-height: 28px; }
.ap-row .textarea { flex: 1; min-width: 0; min-height: 0; }
.ap-fill { flex: 1; min-width: 0; display: flex; flex-direction: column; align-items: flex-start; gap: 4px; }
.ap-fill .textarea { width: 100%; }
.quick { cursor: pointer; }
.quick:hover { border-color: var(--border-strong); }
.ap-marks { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 6px; padding-top: 4px; }
.ap-mark { display: flex; align-items: flex-start; gap: 8px; padding: 6px 8px; border-radius: var(--radius); background: var(--bg-muted); }
.ap-mark.lost { opacity: .7; }
.ap-mark > .tag { flex-shrink: 0; margin-top: 1px; }
.ap-mark-body { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 2px; }
.ap-quote { font-size: calc(var(--fs) - 0.5px); color: var(--text); line-height: 1.6; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; overflow: hidden; overflow-wrap: anywhere; }
.ap-quote .tag { margin-right: 4px; }
.ap-fix { align-self: flex-start; }
.chev { transition: transform .15s; }
.chev.open { transform: rotate(90deg); }
.ap-sinks { display: flex; align-items: center; flex-wrap: wrap; gap: 8px 18px; padding: 8px 10px; border-radius: var(--radius-md); border: 1px dashed var(--border-strong); }
.ap-sinks .check { align-items: flex-start; }
.ap-sinks .check input { margin-top: 3px; flex-shrink: 0; }
.ap-foot { display: flex; align-items: center; gap: 8px; }
.danger-text { color: var(--red-text); }
.ap-others { border-top: 1px solid var(--divider); padding-top: 8px; }
.ap-others summary { cursor: pointer; font-size: calc(var(--fs) - 0.5px); color: var(--text-2); font-weight: 600; }
.ap-other { padding: 8px 0 2px; }
.ap-other + .ap-other { border-top: 1px dashed var(--divider); }
.ap-other-text { margin: 4px 0 0; line-height: 1.6; white-space: pre-wrap; }
.ap-other-marks { margin: 4px 0 0; padding-left: 18px; font-size: calc(var(--fs) - 0.5px); line-height: 1.9; color: var(--text-2); }
@media (max-width: 640px) {
  .ap-row { flex-direction: column; align-items: stretch; gap: 4px; }
  .ap-k { width: auto; line-height: 1.4; }
}
</style>
