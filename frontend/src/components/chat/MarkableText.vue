<script setup lang="ts">
/**
 * 可以划词打标的 Markdown 文本（渲染方式和 MarkdownView 一致）。
 * - 放在问答回合里（TurnBlock 提供了打标上下文）：选中文字弹出标注条，一键标成「正确 / 有误 / 数字不对……」；
 *   点高亮可以改类型、补说明和「应为」、删除。别人的标注用虚线下划线显示，只能看。
 * - 没有打标上下文时（如人工打标页），按传入的 marks 只读高亮。
 */
import { computed, inject, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { marked } from 'marked'
import DOMPurify from 'dompurify'
import { Trash2 } from 'lucide-vue-next'
import { toast } from '@/components/ui/toast'
import type { MarkKind, MarkTarget, ReplyMark } from '@/api/chat'
import { ANNOTATE_KEY, KIND_META, MARK_KINDS, isProblem, kindTag, paint, selectionAnchor, type Anchor, type ShownMark } from './annotate'

defineOptions({ inheritAttrs: false })
const props = defineProps<{ source?: string | null; target: MarkTarget; compact?: boolean; marks?: ReplyMark[] | null }>()
const ctx = inject(ANNOTATE_KEY, null)

const html = computed(() => DOMPurify.sanitize(marked.parse(props.source || '', { async: false, breaks: true, gfm: true }) as string))
const shown = computed<ShownMark[]>(() => {
  if (ctx) return ctx.marks(props.target)
  return (props.marks || []).filter((m) => (m.target || 'answer') === props.target).map((m) => ({ ...m, own: true }))
})
const editable = computed(() => !!ctx && ctx.editable.value)
const root = ref<HTMLElement | null>(null)

// ---------------------------------------------------------------- 渲染与高亮
let lastSig = ''
function render(force = false) {
  const el = root.value
  if (!el) return
  const sig = html.value + '\u0000' + editable.value + JSON.stringify(shown.value.map((m) => [m.id, m.kind, m.start, m.end, m.quote, m.own, m.by, m.comment, m.correction]))
  if (!force && sig === lastSig) return
  lastSig = sig
  el.innerHTML = html.value
  const found = paint(el, shown.value, editable.value)
  ctx?.reportLost(props.target, shown.value.filter((m) => m.own && !found.has(m.id)).map((m) => m.id))
  if (card.open) reanchor()
}
watch([html, shown, editable], () => render(), { flush: 'post' })

function markEl(id: string): HTMLElement | null {
  return (root.value?.querySelector(`mark.rm[data-ids~="${id}"]`) as HTMLElement | null) || null
}

// ---------------------------------------------------------------- 选中文字 → 标注条
const bar = reactive({ open: false, placed: false, x: 0, y: 0, anchor: null as Anchor | null })
const barEl = ref<HTMLElement | null>(null)

/** 松开鼠标时，选区是从这段文字里开始选的就弹出标注条（拖到文字外面松开也算） */
function onDocUp(e: PointerEvent) {
  if (!editable.value || e.button !== 0) return
  const t = e.target as Node
  if (barEl.value?.contains(t) || cardEl.value?.contains(t)) return
  const x = e.clientX
  const y = e.clientY
  // 等浏览器把选区定下来
  setTimeout(() => {
    const sel = window.getSelection()
    if (!sel || sel.isCollapsed || !sel.anchorNode || !root.value?.contains(sel.anchorNode)) return
    showBar(x, y)
  }, 0)
}
function onKeyUp(e: KeyboardEvent) {
  if (!editable.value || !e.shiftKey) return
  const sel = window.getSelection()
  if (!sel || sel.isCollapsed || !sel.rangeCount) return
  const r = sel.getRangeAt(0).getBoundingClientRect()
  showBar(r.right, r.bottom)
}
function showBar(x: number, y: number) {
  const el = root.value
  if (!el) return
  const a = selectionAnchor(el)
  if (a === 'too-long') {
    hideBar()
    toast.warning('一处最多标注 1000 个字，请少选一些')
    return
  }
  if (!a) {
    hideBar()
    return
  }
  closeCard()
  bar.anchor = a
  bar.open = true
  bar.placed = false
  nextTick(() => {
    const w = barEl.value?.offsetWidth || 460
    const h = barEl.value?.offsetHeight || 36
    bar.x = Math.max(8, Math.min(x - w / 2, window.innerWidth - w - 8))
    bar.y = y - h - 14 < 8 ? y + 18 : y - h - 14
    bar.placed = true
  })
}
function hideBar() {
  bar.open = false
  bar.anchor = null
}
async function pick(kind: MarkKind) {
  const a = bar.anchor
  if (!a || !ctx) return
  const m = ctx.add({ target: props.target, kind, ...a })
  hideBar()
  window.getSelection()?.removeAllRanges()
  if (kind === 'good') return
  // 指出问题时顺手打开卡片，方便补一句说明或「应为」
  await nextTick()
  if (!openCardFor(m.id, true)) requestAnimationFrame(() => openCardFor(m.id, true))
}

// ---------------------------------------------------------------- 点高亮 → 标注卡片
const card = reactive({ open: false, placed: false, x: 0, y: 0, ids: [] as string[] })
const cardEl = ref<HTMLElement | null>(null)
let cardAnchor: HTMLElement | null = null
const drafts = reactive<Record<string, { comment: string; correction: string }>>({})
const cardMarks = computed(() => card.ids.map((id) => shown.value.find((m) => m.id === id)).filter((m): m is ShownMark => !!m))
const cardOwn = computed(() => editable.value && cardMarks.value.some((m) => m.own))

function openCard(ids: string[], el: HTMLElement, focusInput = false) {
  hideBar()
  card.ids = ids
  for (const id of ids) {
    const m = shown.value.find((x) => x.id === id)
    if (m) drafts[id] = { comment: m.comment || '', correction: m.correction || '' }
  }
  cardAnchor = el
  card.open = true
  card.placed = false
  nextTick(() => {
    placeCard()
    // 定好位置、卡片变成可见之后才能聚焦（visibility: hidden 的输入框聚焦不了）
    if (focusInput) nextTick(() => (cardEl.value?.querySelector('input') as HTMLInputElement | null)?.focus())
  })
}
function openCardFor(id: string, focusInput = false): boolean {
  const el = markEl(id)
  if (!el) return false
  const ids = (el.dataset.ids || id).split(' ').filter(Boolean)
  openCard([id, ...ids.filter((x) => x !== id)], el, focusInput)
  return true
}
function placeCard() {
  if (!cardAnchor || !cardAnchor.isConnected) {
    closeCard()
    return
  }
  const r = cardAnchor.getBoundingClientRect()
  const w = cardEl.value?.offsetWidth || 360
  const h = cardEl.value?.offsetHeight || 180
  card.x = Math.max(8, Math.min(r.left, window.innerWidth - w - 8))
  card.y = r.bottom + 6 + h > window.innerHeight - 8 && r.top - h - 6 > 8 ? r.top - h - 6 : r.bottom + 6
  card.placed = true
}
/** 重新画过高亮后 <mark> 换了新元素：卡片跟到新元素上，删掉了的标注从卡片里去掉 */
function reanchor() {
  card.ids = card.ids.filter((id) => shown.value.some((m) => m.id === id))
  const el = card.ids.length ? markEl(card.ids[0]) : null
  if (!el) {
    closeCard()
    return
  }
  cardAnchor = el
  nextTick(placeCard)
}
function closeCard() {
  card.open = false
  cardAnchor = null
}
/** 卡片里自己的标注排在前面 */
function ownFirst(ids: string[]): string[] {
  const own = new Set(shown.value.filter((m) => m.own).map((m) => m.id))
  return [...ids.filter((id) => own.has(id)), ...ids.filter((id) => !own.has(id))]
}
function onClick(e: MouseEvent) {
  const sel = window.getSelection()
  if (sel && !sel.isCollapsed) return
  const el = (e.target as HTMLElement | null)?.closest?.('mark.rm') as HTMLElement | null
  if (!el || !root.value?.contains(el)) return
  openCard(ownFirst((el.dataset.ids || '').split(' ').filter(Boolean)), el)
}
function onEnter(e: KeyboardEvent) {
  const el = (e.target as HTMLElement | null)?.closest?.('mark.rm') as HTMLElement | null
  if (!el || !root.value?.contains(el)) return
  e.preventDefault()
  openCard(ownFirst((el.dataset.ids || '').split(' ').filter(Boolean)), el, true)
}

/** 把卡片里改过的说明 /「应为」连同其它改动一起提交 */
function apply(m: ShownMark, patch: Partial<ReplyMark> = {}) {
  if (!ctx || !m.own) return
  const d = drafts[m.id]
  const comment = d ? d.comment.trim() || null : m.comment || null
  let correction = d ? d.correction.trim() || null : m.correction || null
  const kind = patch.kind || m.kind
  if (!isProblem(kind)) correction = null
  const next = { comment, correction, ...patch }
  if ((m.comment || null) === next.comment && (m.correction || null) === next.correction && kind === m.kind) return
  ctx.update(m.id, next)
}
function setKind(m: ShownMark, kind: MarkKind) {
  if (m.kind !== kind) apply(m, { kind })
}
function del(m: ShownMark) {
  if (!ctx || !m.own) return
  ctx.remove(m.id)
  card.ids = card.ids.filter((id) => id !== m.id)
  if (!card.ids.length) closeCard()
}

// ---------------------------------------------------------------- 从打标面板定位到某处标注
function checkFocus() {
  const f = ctx?.focusing.value
  if (!f || f.target !== props.target) return
  const el = markEl(f.id)
  if (!el) return
  ctx!.focusing.value = null
  el.scrollIntoView({ block: 'center', behavior: 'smooth' })
  el.classList.add('flash')
  setTimeout(() => el.classList.remove('flash'), 1700)
  setTimeout(() => openCardFor(f.id), 380)
}
if (ctx) watch(() => ctx.focusing.value, () => nextTick(checkFocus))

// ---------------------------------------------------------------- 全局事件
function onDocDown(e: Event) {
  const t = e.target as Node
  if (barEl.value?.contains(t) || cardEl.value?.contains(t)) return
  hideBar()
  const onMark = t instanceof Element && !!t.closest('mark.rm') && !!root.value?.contains(t)
  if (card.open && !onMark) closeCard()
}
function onKey(e: KeyboardEvent) {
  if (e.key !== 'Escape') return
  hideBar()
  closeCard()
}
function onScroll() {
  if (bar.open) hideBar()
  if (card.open) placeCard()
}
let bound = false
function bind(on: boolean) {
  if (on === bound) return
  bound = on
  const fn = on ? 'addEventListener' : 'removeEventListener'
  document[fn]('pointerdown', onDocDown as EventListener, true)
  document[fn]('keydown', onKey as EventListener)
  window[fn]('scroll', onScroll, true)
  window[fn]('resize', onScroll)
}
watch(() => bar.open || card.open, (v) => bind(v))

onMounted(() => {
  render(true)
  checkFocus()
  if (ctx) document.addEventListener('pointerup', onDocUp)
})
onBeforeUnmount(() => {
  bind(false)
  document.removeEventListener('pointerup', onDocUp)
  ctx?.reportLost(props.target, [])
})
</script>

<template>
  <div
    ref="root" class="md mk" :class="{ compact, editable }" v-bind="$attrs"
    @keyup="onKeyUp" @click="onClick" @keydown.enter="onEnter"
  />
  <Teleport to="body">
    <div
      v-if="bar.open" ref="barEl" class="mk-bar" role="toolbar" aria-label="标注选中的文字"
      :style="{ left: bar.x + 'px', top: bar.y + 'px', visibility: bar.placed ? 'visible' : 'hidden' }" @mousedown.prevent
    >
      <span class="mk-bar-t">标为</span>
      <button v-for="k in MARK_KINDS" :key="k.value" type="button" class="mk-k" :class="'t-' + k.tone" :title="k.hint" :aria-label="'标为' + k.label" @click="pick(k.value)">
        <i />{{ k.label }}
      </button>
    </div>
    <div
      v-if="card.open && cardMarks.length" ref="cardEl" class="mk-card" role="dialog" aria-label="片段标注"
      :style="{ left: card.x + 'px', top: card.y + 'px', visibility: card.placed ? 'visible' : 'hidden' }"
    >
      <div v-for="m in cardMarks" :key="m.id" class="mk-item">
        <div class="mk-item-head">
          <span class="tag" :class="kindTag(m.kind)">{{ KIND_META[m.kind]?.label || m.kind }}</span>
          <span class="tiny muted">{{ m.own ? (editable ? '我的标注' : '标注') : (m.by || '其他人') + ' 的标注' }}</span>
          <span class="spacer" />
          <button v-if="m.own && editable" type="button" class="icon-btn sm" title="删除这处标注" @click="del(m)"><Trash2 /></button>
        </div>
        <div class="mk-quote">「{{ m.quote }}」</div>
        <template v-if="m.own && editable && drafts[m.id]">
          <div class="mk-kinds" role="radiogroup" aria-label="标注类型">
            <button
              v-for="k in MARK_KINDS" :key="k.value" type="button" class="mk-k sm" :class="['t-' + k.tone, { on: m.kind === k.value }]"
              role="radio" :aria-checked="m.kind === k.value" :title="k.hint" @click="setKind(m, k.value)"
            ><i />{{ k.label }}</button>
          </div>
          <input
            v-model="drafts[m.id].comment" class="input input-sm" maxlength="1000" placeholder="说明（选填）：哪里不对、为什么"
            @keydown.enter.prevent="apply(m)" @blur="apply(m)"
          />
          <input
            v-if="isProblem(m.kind)" v-model="drafts[m.id].correction" class="input input-sm" maxlength="1000"
            placeholder="应为（选填）：正确的数字、口径或说法" @keydown.enter.prevent="apply(m)" @blur="apply(m)"
          />
        </template>
        <template v-else>
          <div v-if="m.comment" class="mk-text">{{ m.comment }}</div>
          <div v-if="m.correction" class="mk-text">应为：{{ m.correction }}</div>
        </template>
      </div>
      <div class="mk-card-foot">
        <span class="tiny faint">{{ cardOwn ? '改动自动保存' : '' }}</span>
        <span class="spacer" />
        <button type="button" class="btn btn-sm" @click="closeCard">{{ cardOwn ? '完成' : '关闭' }}</button>
      </div>
    </div>
  </Teleport>
</template>

<style scoped>
.mk.editable { cursor: text; }
.mk :deep(mark.rm) {
  color: inherit; background: transparent; border-radius: 3px; padding: 1px 1px 0; margin: 0 -1px; cursor: pointer;
  transition: background .15s, box-shadow .15s, outline-color .15s; outline: 2px solid transparent; outline-offset: 1px;
}
.mk :deep(mark.rm.own.k-good) { background: var(--green-soft); box-shadow: inset 0 -2px 0 var(--green); }
.mk :deep(mark.rm.own.k-wrong), .mk :deep(mark.rm.own.k-number) { background: var(--red-soft); box-shadow: inset 0 -2px 0 var(--red); }
.mk :deep(mark.rm.own.k-caliber) { background: var(--orange-soft); box-shadow: inset 0 -2px 0 var(--orange); }
.mk :deep(mark.rm.own.k-baseless) { background: var(--purple-soft); box-shadow: inset 0 -2px 0 var(--purple); }
.mk :deep(mark.rm.own.k-unclear) { background: var(--yellow-soft); box-shadow: inset 0 -2px 0 var(--orange); }
.mk :deep(mark.rm.own.k-note) { background: var(--primary-soft); box-shadow: inset 0 -2px 0 var(--primary); }
.mk :deep(mark.rm.other) { text-decoration: underline dashed 2px; text-underline-offset: 4px; text-decoration-color: var(--text-4); }
.mk :deep(mark.rm.other.k-good) { text-decoration-color: var(--green); }
.mk :deep(mark.rm.other.k-wrong), .mk :deep(mark.rm.other.k-number) { text-decoration-color: var(--red); }
.mk :deep(mark.rm.other.k-caliber), .mk :deep(mark.rm.other.k-unclear) { text-decoration-color: var(--orange); }
.mk :deep(mark.rm.other.k-baseless) { text-decoration-color: var(--purple); }
.mk :deep(mark.rm.other.k-note) { text-decoration-color: var(--primary); }
.mk :deep(mark.rm:hover) { filter: saturate(1.4) brightness(0.97); }
.mk :deep(mark.rm:focus-visible) { outline-color: var(--primary); }
.mk :deep(mark.rm.flash) { animation: mk-flash .55s ease-in-out 3; }
@keyframes mk-flash { 50% { outline-color: var(--primary); } }

.mk-bar {
  position: fixed; z-index: 1600; display: flex; align-items: center; gap: 2px; padding: 4px; max-width: calc(100vw - 16px); flex-wrap: wrap;
  background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-pill); box-shadow: var(--shadow-md);
}
.mk-bar-t { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); padding: 0 6px 0 8px; white-space: nowrap; }
.mk-k {
  display: inline-flex; align-items: center; gap: 5px; height: 26px; padding: 0 9px; border: 1px solid transparent; border-radius: var(--radius-pill);
  background: transparent; color: var(--text-2); font-size: calc(var(--fs) - 1px); cursor: pointer; white-space: nowrap;
}
.mk-k i { width: 8px; height: 8px; border-radius: 50%; background: var(--k, var(--primary)); flex-shrink: 0; }
.mk-k:hover { background: var(--bg-muted); color: var(--text); }
.mk-k:focus-visible { outline: none; box-shadow: var(--ring); }
.mk-k.sm { height: 24px; padding: 0 8px; font-size: calc(var(--fs) - 1.5px); border-color: var(--border); }
.mk-k.sm.on { border-color: var(--k, var(--primary)); color: var(--text); background: var(--bg-muted); font-weight: 600; }
.t-green { --k: var(--green); }
.t-red { --k: var(--red); }
.t-orange { --k: var(--orange); }
.t-purple { --k: var(--purple); }
.t-yellow { --k: #e9b949; }
.t-blue { --k: var(--primary); }

.mk-card {
  position: fixed; z-index: 1600; width: 360px; max-width: calc(100vw - 16px); max-height: min(420px, calc(100vh - 16px)); overflow: auto;
  background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-md); box-shadow: var(--shadow-md); padding: 10px 12px;
}
.mk-item + .mk-item { margin-top: 10px; padding-top: 10px; border-top: 1px solid var(--divider); }
.mk-item { display: flex; flex-direction: column; gap: 6px; }
.mk-item-head { display: flex; align-items: center; gap: 6px; }
.mk-quote { font-size: calc(var(--fs) - 0.5px); color: var(--text-2); line-height: 1.6; max-height: 4.8em; overflow: hidden; overflow-wrap: anywhere; }
.mk-kinds { display: flex; flex-wrap: wrap; gap: 4px; }
.mk-text { font-size: calc(var(--fs) - 0.5px); color: var(--text); line-height: 1.6; white-space: pre-wrap; overflow-wrap: anywhere; }
.mk-card-foot { display: flex; align-items: center; gap: 8px; margin-top: 10px; }
</style>
