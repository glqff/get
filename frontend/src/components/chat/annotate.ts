/**
 * 在回复内容上划词打标：标注类型、回合内共享的打标上下文，以及把标注定位、高亮到渲染后文字上的工具。
 *
 * 定位方式：把渲染后的回复看成一串纯文本（容器里所有文字节点按顺序拼起来），
 * 一处标注记下 [start, end) 和选中的原文 quote、前后各 32 个字。显示时先按位置核对原文，
 * 对不上再在全文里找原文、按前后文挑最像的一处；都找不到就算「原文已变化」。
 */
import type { InjectionKey, Ref } from 'vue'
import type { MarkKind, MarkTarget, ReplyMark } from '@/api/chat'

export type Tone = 'green' | 'red' | 'orange' | 'purple' | 'yellow' | 'blue'

export const MARK_KINDS: { value: MarkKind; label: string; hint: string; tone: Tone; problem: boolean }[] = [
  { value: 'good', label: '正确', hint: '这句话没问题', tone: 'green', problem: false },
  { value: 'wrong', label: '有误', hint: '结论或说法不对', tone: 'red', problem: true },
  { value: 'number', label: '数字不对', hint: '数值、占比、排名或变化幅度不对', tone: 'red', problem: true },
  { value: 'caliber', label: '口径不对', hint: '指标定义、统计范围或时间口径不对', tone: 'orange', problem: true },
  { value: 'baseless', label: '无依据', hint: '数据里看不出来，像是模型自己编的', tone: 'purple', problem: true },
  { value: 'unclear', label: '表述不清', hint: '说法含糊、啰嗦或容易误解', tone: 'yellow', problem: true },
  { value: 'note', label: '批注', hint: '只写一句说明', tone: 'blue', problem: false },
]
export const KIND_META: Record<string, (typeof MARK_KINDS)[number]> = Object.fromEntries(MARK_KINDS.map((k) => [k.value, k]))
export const TARGET_LABEL: Record<string, string> = { answer: '回答', insight: '分析建议' }
export const TONE_TAG: Record<Tone, string> = {
  green: 'tag-green', red: 'tag-red', orange: 'tag-orange', purple: 'tag-purple', yellow: 'tag-yellow', blue: 'tag-blue',
}
export function kindTag(kind: string): string {
  return TONE_TAG[KIND_META[kind]?.tone || 'blue']
}
export function isProblem(kind: string): boolean {
  return !!KIND_META[kind]?.problem
}

/** 页面上显示的一处标注：own=自己的（可改），by=别人的显示名 */
export interface ShownMark extends ReplyMark { own: boolean; by?: string }

/** 一个回合里各处可标注文字共享的打标上下文（TurnBlock 提供，回答和分析建议里的 MarkableText 读取） */
export interface AnnotateCtx {
  /** 能不能新加、修改自己的标注 */
  editable: Ref<boolean>
  marks(target: MarkTarget): ShownMark[]
  add(m: Omit<ReplyMark, 'id' | 'at'>): ReplyMark
  update(id: string, patch: Partial<ReplyMark>): void
  remove(id: string): void
  /** 要滚动过去并打开的标注 */
  focusing: Ref<{ id: string; target: MarkTarget } | null>
  focus(id: string): void
  /** 渲染后没能在原文里找到的标注 */
  reportLost(target: MarkTarget, ids: string[]): void
}
export const ANNOTATE_KEY: InjectionKey<AnnotateCtx> = Symbol('annotate')

export function newMarkId(): string {
  return 'm' + Date.now().toString(36) + Math.random().toString(36).slice(2, 7)
}

// ---------------------------------------------------------------- 选区 → 位置

export interface Anchor { start: number; end: number; quote: string; prefix: string; suffix: string }

/** 容器开头到某个边界点之间的文字长度（Range 的字符串化只拼文字节点，和 textContent 一致） */
function offsetOf(root: Node, node: Node, offset: number): number {
  const r = document.createRange()
  r.setStart(root, 0)
  r.setEnd(node, offset)
  return r.toString().length
}

/**
 * 当前选区落在容器里的部分（至少一端在容器里）。去掉两头的空白；没有选中文字时返回 null。
 * 超过 maxLen 个字返回 'too-long'。
 */
export function selectionAnchor(root: HTMLElement, maxLen = 1000): Anchor | 'too-long' | null {
  const sel = window.getSelection()
  if (!sel || sel.rangeCount === 0 || sel.isCollapsed) return null
  const range = sel.getRangeAt(0)
  const inStart = root.contains(range.startContainer)
  const inEnd = root.contains(range.endContainer)
  if (!inStart && !inEnd) return null
  const text = root.textContent || ''
  let start = inStart ? offsetOf(root, range.startContainer, range.startOffset) : 0
  let end = inEnd ? offsetOf(root, range.endContainer, range.endOffset) : text.length
  while (start < end && /\s/.test(text[start])) start++
  while (end > start && /\s/.test(text[end - 1])) end--
  if (end <= start) return null
  if (end - start > maxLen) return 'too-long'
  return {
    start, end, quote: text.slice(start, end),
    prefix: text.slice(Math.max(0, start - 32), start), suffix: text.slice(end, end + 32),
  }
}

// ---------------------------------------------------------------- 位置 → 高亮

function commonSuffix(a: string, b: string): number {
  let n = 0
  while (n < a.length && n < b.length && a[a.length - 1 - n] === b[b.length - 1 - n]) n++
  return n
}
function commonPrefix(a: string, b: string): number {
  let n = 0
  while (n < a.length && n < b.length && a[n] === b[n]) n++
  return n
}

/** 在纯文本里找回一处标注：先核对原位置，再按原文 + 前后文找最像的一处 */
export function locate(text: string, m: Pick<ReplyMark, 'start' | 'end' | 'quote' | 'prefix' | 'suffix'>): [number, number] | null {
  const q = m.quote || ''
  if (!q) return null
  if (text.slice(m.start, m.end) === q) return [m.start, m.end]
  let best: [number, number] | null = null
  let bestScore = -1
  let bestDist = Infinity
  for (let i = text.indexOf(q); i >= 0; i = text.indexOf(q, i + 1)) {
    const pre = m.prefix || ''
    const suf = m.suffix || ''
    const score = commonSuffix(text.slice(Math.max(0, i - pre.length), i), pre) + commonPrefix(text.slice(i + q.length, i + q.length + suf.length), suf)
    const dist = Math.abs(i - (m.start || 0))
    if (score > bestScore || (score === bestScore && dist < bestDist)) {
      best = [i, i + q.length]
      bestScore = score
      bestDist = dist
    }
  }
  return best
}

export function markTitle(list: ShownMark[], editable: boolean): string {
  return list.map((m) => {
    const who = m.own ? (editable ? '我的标注' : '标注') : (m.by || '其他人') + '的标注'
    let s = KIND_META[m.kind]?.label || m.kind
    if (m.comment) s += '：' + m.comment
    if (m.correction) s += (m.comment ? '；' : '：') + '应为 ' + m.correction
    return `${s}（${who}）`
  }).join('\n') + (editable ? '\n点击查看或修改' : '')
}

/**
 * 把标注画成 <mark class="rm k-{kind} own|other" data-ids="…">。
 * 只拆分、包裹文字节点，不增删文字，所以画完之后纯文本和位置都不变。返回找到了的标注 id。
 */
export function paint(root: HTMLElement, marks: ShownMark[], editable: boolean): Set<string> {
  const text = root.textContent || ''
  const spans: { s: number; e: number; m: ShownMark }[] = []
  const found = new Set<string>()
  for (const m of marks) {
    const r = locate(text, m)
    if (!r) continue
    spans.push({ s: r[0], e: r[1], m })
    found.add(m.id)
  }
  if (!spans.length) return found
  const cuts = new Set<number>()
  spans.forEach((sp) => { cuts.add(sp.s); cuts.add(sp.e) })

  const nodes: { node: Text; start: number }[] = []
  const w = document.createTreeWalker(root, NodeFilter.SHOW_TEXT)
  let pos = 0
  for (let n = w.nextNode() as Text | null; n; n = w.nextNode() as Text | null) {
    nodes.push({ node: n, start: pos })
    pos += n.data.length
  }
  for (const { node, start } of nodes) {
    const end = start + node.data.length
    if (!spans.some((sp) => sp.s < end && sp.e > start)) continue
    const points = [...cuts].filter((c) => c > start && c < end).sort((a, b) => a - b)
    const pieces: { node: Text; s: number }[] = []
    let cur = node
    let curStart = start
    for (const p of points) {
      const rest = cur.splitText(p - curStart)
      pieces.push({ node: cur, s: curStart })
      cur = rest
      curStart = p
    }
    pieces.push({ node: cur, s: curStart })
    for (const pc of pieces) {
      const pe = pc.s + pc.node.data.length
      const covering = spans.filter((sp) => sp.s <= pc.s && sp.e >= pe).map((sp) => sp.m)
      // 块元素之间的空白文字节点不包（包进 <mark> 会破坏列表、表格结构）
      if (!covering.length || !pc.node.data.trim()) continue
      const top = covering[covering.length - 1]
      const el = document.createElement('mark')
      el.className = `rm k-${top.kind} ${covering.some((c) => c.own) ? 'own' : 'other'}`
      el.dataset.ids = covering.map((c) => c.id).join(' ')
      el.title = markTitle(covering, editable)
      el.tabIndex = 0
      pc.node.parentNode?.insertBefore(el, pc.node)
      el.appendChild(pc.node)
    }
  }
  return found
}
