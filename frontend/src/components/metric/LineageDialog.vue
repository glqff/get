<script setup lang="ts">
/**
 * 指标血缘：数据表 → 原子指标 → 派生指标 → 复合指标，从左往右排。
 * 当前指标高亮；点别的指标卡片就以它为中心重新看（可以返回）；悬停时高亮这个节点所在的整条链路。
 */
import { computed, nextTick, ref, watch } from 'vue'
import { ArrowLeft, Database, LoaderCircle, Pencil } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import { METRIC_TYPES, labelOf, metricApi, type LineageNode, type MetricLineage } from '@/api/metric'

const props = defineProps<{ open: boolean; metricId: number | null; canEdit?: boolean }>()
const emit = defineEmits<{ close: []; edit: [id: number] }>()

const data = ref<MetricLineage | null>(null)
const loading = ref(false)
const failed = ref(false)
/** 点进来的路径，用来返回 */
const trail = ref<{ id: number; name: string }[]>([])
const hover = ref<string | null>(null)

async function load(id: number) {
  loading.value = true
  failed.value = false
  hover.value = null
  try {
    data.value = await metricApi.lineage(id)
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
watch(() => [props.open, props.metricId] as const, ([o, id]) => {
  if (o && id) {
    trail.value = []
    data.value = null
    load(id)
  }
}, { immediate: true })

const focus = computed(() => data.value?.nodes.find((n) => n.focus) || null)

const clickable = (n: LineageNode) => n.kind === 'metric' && !!n.id && !n.focus
function go(n: LineageNode) {
  if (!clickable(n) || loading.value || !focus.value?.id) return
  trail.value.push({ id: focus.value.id, name: focus.value.name })
  load(n.id!)
}
function back() {
  const t = trail.value.pop()
  if (t) load(t.id)
}

// ---------------- 排版：按类型分列，列内按相邻列的平均位置排序，减少交叉 ----------------
// 四列时 4×184 + 3×56 = 904px，正好放进 1040px 宽的弹窗，不用横向滚动
const W = 184
const H = 60
const GX = 56
const GY = 14
const HEAD = 36
const COLS = [
  { key: 'table', label: '数据表' },
  { key: 'atomic', label: '原子指标' },
  { key: 'derived', label: '派生指标' },
  { key: 'composite', label: '复合指标' },
]
const TYPE_TAG: Record<string, string> = { atomic: 'tag-blue', derived: 'tag-green', composite: 'tag-orange' }
const STATUS_NOTE: Record<string, string> = { draft: '草稿', disabled: '停用' }
function colOf(n: LineageNode) {
  if (n.kind === 'table') return 'table'
  return n.metricType === 'derived' || n.metricType === 'composite' ? n.metricType : 'atomic'
}

interface Placed { node: LineageNode; x: number; y: number }
interface Edge { key: string; from: string; to: string; d: string }

const layout = computed(() => {
  const d = data.value
  if (!d) return null
  const cols = COLS.filter((c) => d.nodes.some((n) => colOf(n) === c.key))
  const byCol = cols.map((c) => d.nodes.filter((n) => colOf(n) === c.key).sort((a, b) => a.name.localeCompare(b.name, 'zh-CN')))
  const ups = new Map<string, string[]>()
  const downs = new Map<string, string[]>()
  const push = (m: Map<string, string[]>, k: string, v: string) => {
    const a = m.get(k)
    if (a) a.push(v)
    else m.set(k, [v])
  }
  for (const e of d.edges) {
    push(ups, e.to, e.from)
    push(downs, e.from, e.to)
  }
  const pos = new Map<string, number>()
  const setPos = () => byCol.forEach((col) => col.forEach((n, i) => pos.set(n.key, i - (col.length - 1) / 2)))
  const bary = (n: LineageNode, nb: Map<string, string[]>) => {
    const xs = (nb.get(n.key) || []).map((k) => pos.get(k)).filter((v): v is number => v != null)
    return xs.length ? xs.reduce((a, b) => a + b, 0) / xs.length : pos.get(n.key) ?? 0
  }
  const reorder = (c: number, nb: Map<string, string[]>) => {
    const b = new Map(byCol[c].map((n) => [n.key, bary(n, nb)]))
    byCol[c].sort((x, y) => b.get(x.key)! - b.get(y.key)!)
    setPos()
  }
  setPos()
  for (let pass = 0; pass < 3; pass++) {
    for (let c = 1; c < byCol.length; c++) reorder(c, ups)
    for (let c = byCol.length - 2; c >= 0; c--) reorder(c, downs)
  }

  const rows = Math.max(1, ...byCol.map((c) => c.length))
  const bodyH = rows * H + (rows - 1) * GY
  const placed = new Map<string, Placed>()
  byCol.forEach((col, ci) => {
    const h = col.length * H + (col.length - 1) * GY
    const top = HEAD + (bodyH - h) / 2
    col.forEach((n, i) => placed.set(n.key, { node: n, x: ci * (W + GX), y: top + i * (H + GY) }))
  })
  const edges: Edge[] = []
  for (const e of d.edges) {
    const a = placed.get(e.from)
    const b = placed.get(e.to)
    if (!a || !b) continue
    // 终点留出箭头的位置
    const x1 = a.x + W
    const y1 = a.y + H / 2
    const x2 = b.x - 7
    const y2 = b.y + H / 2
    const dx = Math.max(24, (x2 - x1) / 2)
    edges.push({ key: e.from + '>' + e.to, from: e.from, to: e.to, d: `M${x1},${y1} C${x1 + dx},${y1} ${x2 - dx},${y2} ${x2},${y2}` })
  }
  return {
    cols: cols.map((c, ci) => ({ ...c, x: ci * (W + GX), count: byCol[ci].length })),
    nodes: [...placed.values()],
    edges,
    width: cols.length * W + (cols.length - 1) * GX,
    height: HEAD + bodyH,
  }
})

/** 换了中心指标后，把它滚到可视区域中间（屏幕窄、图比弹窗宽时才用得上） */
const scroller = ref<HTMLElement | null>(null)
watch(layout, async (l) => {
  if (!l) return
  await nextTick()
  const el = scroller.value
  const f = l.nodes.find((p) => p.node.focus)
  if (!el || !f) return
  // 16 / 14 是滚动区的左、上内边距
  el.scrollLeft = Math.max(0, 16 + f.x + W / 2 - el.clientWidth / 2)
  el.scrollTop = Math.max(0, 14 + f.y + H / 2 - el.clientHeight / 2)
})

/** 悬停节点所在的整条链路：往上、往下各走到底 */
const chain = computed(() => {
  const h = hover.value
  const d = data.value
  if (!h || !d) return null
  const keep = new Set([h])
  for (const dir of ['up', 'down'] as const) {
    const q = [h]
    while (q.length) {
      const k = q.shift()!
      for (const e of d.edges) {
        const [a, b] = dir === 'down' ? [e.from, e.to] : [e.to, e.from]
        if (a === k && !keep.has(b)) {
          keep.add(b)
          q.push(b)
        }
      }
    }
  }
  return keep
})
const edgeLit = (e: Edge) => !!chain.value && chain.value.has(e.from) && chain.value.has(e.to)
/** 先画暗的线，亮的线画在上面 */
const edgesOrdered = computed(() => {
  const list = layout.value?.edges || []
  return chain.value ? [...list.filter((e) => !edgeLit(e)), ...list.filter(edgeLit)] : list
})

function tip(n: LineageNode) {
  if (n.kind === 'table') return n.name
  const parts = [`${n.name}（${n.code}）`]
  if (n.unit) parts.push('单位：' + n.unit)
  if (n.caliber) parts.push('口径：' + n.caliber)
  if (clickable(n)) parts.push('点击以它为中心查看')
  return parts.join('\n')
}

/** 当前指标的依赖情况，给一句提示 */
const note = computed(() => {
  const d = data.value
  const f = focus.value
  if (!d || !f) return null
  if (f.metricType === 'composite' && d.upstream === 0) {
    return { warn: true, text: '这个复合指标还没关联参与计算的派生指标。编辑指标选上依赖后，这里就能看到它由哪些指标算出来。' }
  }
  if (f.metricType === 'derived' && d.upstream === 0) {
    return { warn: false, text: '没选它基于的原子指标，所以直接连到来源表。编辑指标可以补上。' }
  }
  if (d.nodes.length === 1) {
    return { warn: false, text: f.metricType === 'atomic' ? '还没登记来源表，也还没有派生指标基于它。' : '还没登记来源表，也还没有其他指标依赖它。' }
  }
  return null
})

const uid = Math.random().toString(36).slice(2, 8)
</script>

<template>
  <Modal :open="open" :title="'指标血缘' + (focus ? ' · ' + focus.name : '')" width="1040px" @close="emit('close')">
    <div class="lg-bar">
      <button v-if="trail.length" type="button" class="btn btn-sm" :disabled="loading" @click="back">
        <ArrowLeft /> 返回「{{ trail[trail.length - 1].name }}」
      </button>
      <span v-if="data" class="muted">上游 {{ data.upstream }} 个指标 · 下游 {{ data.downstream }} 个指标</span>
      <span v-if="data?.truncated" class="tag tag-orange">关联太多，只显示前 60 个</span>
      <span class="lg-hint muted">点指标卡片以它为中心查看，悬停高亮整条链路</span>
    </div>

    <div v-if="note" class="lg-note" :class="{ warn: note.warn }">{{ note.text }}</div>

    <div ref="scroller" class="lg-scroll" :class="{ busy: loading }">
      <div v-if="loading && !layout" class="lg-empty"><LoaderCircle class="spin" /> 正在加载血缘…</div>
      <div v-else-if="failed && !layout" class="lg-empty">血缘没有加载出来，关掉再打开试试。</div>
      <div v-else-if="layout" class="lg-canvas" :style="{ width: layout.width + 'px', height: layout.height + 'px' }">
        <div v-for="c in layout.cols" :key="c.key" class="lg-head" :style="{ left: c.x + 'px', width: W + 'px' }">
          {{ c.label }}<span class="lg-count">{{ c.count }}</span>
        </div>
        <svg class="lg-edges" :width="layout.width" :height="layout.height" aria-hidden="true">
          <defs>
            <marker :id="'lg-a-' + uid" viewBox="0 0 8 8" refX="1" refY="4" markerWidth="8" markerHeight="8" markerUnits="userSpaceOnUse" orient="auto">
              <path class="lg-head-mark" d="M0,0 L8,4 L0,8 z" />
            </marker>
            <marker :id="'lg-al-' + uid" viewBox="0 0 8 8" refX="1" refY="4" markerWidth="8" markerHeight="8" markerUnits="userSpaceOnUse" orient="auto">
              <path class="lg-head-mark lit" d="M0,0 L8,4 L0,8 z" />
            </marker>
          </defs>
          <path
            v-for="e in edgesOrdered" :key="e.key" :d="e.d" class="lg-edge"
            :class="{ lit: edgeLit(e), dim: chain && !edgeLit(e) }"
            :marker-end="`url(#${edgeLit(e) ? 'lg-al-' : 'lg-a-'}${uid})`"
          />
        </svg>
        <component
          :is="clickable(p.node) ? 'button' : 'div'" v-for="p in layout.nodes" :key="p.node.key"
          :type="clickable(p.node) ? 'button' : undefined"
          class="lg-node" :class="[p.node.kind, { focus: p.node.focus, link: clickable(p.node), dim: chain && !chain.has(p.node.key) }]"
          :style="{ left: p.x + 'px', top: p.y + 'px', width: W + 'px', height: H + 'px' }"
          :title="tip(p.node)"
          @mouseenter="hover = p.node.key" @mouseleave="hover = null" @focus="hover = p.node.key" @blur="hover = null"
          @click="go(p.node)"
        >
          <template v-if="p.node.kind === 'table'">
            <div class="lg-name"><Database class="lg-ico" /><span class="ellipsis mono">{{ p.node.name }}</span></div>
            <div class="lg-sub">数据表</div>
          </template>
          <template v-else>
            <span v-if="p.node.focus" class="lg-badge">当前指标</span>
            <div class="lg-name"><span class="ellipsis">{{ p.node.name }}</span></div>
            <div class="lg-sub">
              <span class="ellipsis">{{ p.node.domain || '未分类' }}</span>
              <span v-if="p.node.status && STATUS_NOTE[p.node.status]" class="lg-state">{{ STATUS_NOTE[p.node.status] }}</span>
              <span class="tag lg-type" :class="TYPE_TAG[p.node.metricType || ''] || ''">{{ labelOf(METRIC_TYPES, p.node.metricType) }}</span>
            </div>
          </template>
        </component>
      </div>
    </div>

    <template #footer>
      <button v-if="canEdit && focus?.id" class="btn" :disabled="loading" @click="emit('edit', focus.id)"><Pencil /> 编辑「{{ focus.name }}」</button>
      <button class="btn btn-primary" @click="emit('close')">关闭</button>
    </template>
  </Modal>
</template>

<style scoped>
.lg-bar { display: flex; flex-wrap: wrap; align-items: center; gap: 8px 12px; margin-bottom: 10px; font-size: calc(var(--fs) - 0.5px); }
.lg-hint { margin-left: auto; font-size: calc(var(--fs) - 1.5px); }
.lg-note {
  margin-bottom: 10px; padding: 8px 12px; border-radius: var(--radius); background: var(--bg-muted); color: var(--text-2);
  font-size: calc(var(--fs) - 1px); line-height: 1.6;
}
.lg-note.warn { background: var(--orange-soft); color: var(--orange-text); }
.lg-scroll {
  overflow: auto; max-height: 64vh; padding: 14px 16px 18px; border: 1px solid var(--border); border-radius: var(--radius-lg);
  background: var(--bg-muted); transition: opacity .15s;
}
.lg-scroll.busy { opacity: .6; pointer-events: none; }
.lg-empty { display: flex; align-items: center; justify-content: center; gap: 8px; min-height: 160px; color: var(--text-3); }
.lg-empty svg { width: 16px; height: 16px; }
.lg-canvas { position: relative; margin: 0 auto; }
.lg-head {
  position: absolute; top: 0; height: 22px; display: flex; align-items: center; gap: 6px;
  font-size: calc(var(--fs) - 1.5px); font-weight: 600; color: var(--text-3); letter-spacing: .02em;
}
.lg-count { font-weight: 500; color: var(--text-4); }
.lg-edges { position: absolute; inset: 0; overflow: visible; pointer-events: none; }
.lg-edge { fill: none; stroke: var(--border-strong); stroke-width: 1.5; transition: opacity .15s, stroke .15s; }
.lg-edge.lit { stroke: var(--primary); stroke-width: 2; }
.lg-edge.dim { opacity: .3; }
.lg-head-mark { fill: var(--border-strong); }
.lg-head-mark.lit { fill: var(--primary); }

.lg-node {
  position: absolute; display: flex; flex-direction: column; justify-content: center; gap: 5px; padding: 0 12px;
  border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--bg-elev); color: var(--text);
  box-shadow: var(--shadow-sm); text-align: left; font: inherit; transition: opacity .15s, border-color .15s, box-shadow .15s;
}
.lg-node.link { cursor: pointer; }
.lg-node.link:hover { border-color: var(--border-strong); box-shadow: var(--shadow-md); }
.lg-node.link:focus-visible { outline: none; box-shadow: var(--ring); }
.lg-node.focus { border: 1.5px solid var(--primary); box-shadow: 0 0 0 3px var(--primary-soft); }
.lg-node.table { background: var(--bg-elev); border-style: dashed; }
.lg-node.dim { opacity: .45; }
.lg-name { display: flex; align-items: center; gap: 6px; min-width: 0; font-weight: 600; font-size: calc(var(--fs) - 0.5px); }
.lg-node.table .lg-name { font-weight: 500; font-size: calc(var(--fs) - 1px); }
.lg-ico { width: 14px; height: 14px; flex: none; color: var(--text-3); }
/* 「当前指标」压在卡片右上角的边框上，不占名称的位置 */
.lg-badge {
  position: absolute; top: -9px; right: 10px; padding: 0 7px; height: 18px; line-height: 18px; border-radius: var(--radius-pill);
  background: var(--primary); color: var(--text-inverse); font-size: 11px; font-weight: 500; white-space: nowrap;
}
.lg-sub { display: flex; align-items: center; gap: 6px; min-width: 0; font-size: calc(var(--fs) - 2px); color: var(--text-3); }
.lg-sub > .ellipsis { flex: 1; min-width: 0; }
.lg-state { flex: none; color: var(--orange-text); }
.lg-type { flex: none; height: 18px; padding: 0 6px; font-size: 11px; }
</style>
