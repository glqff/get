<script setup lang="ts">
/**
 * 指标趋势卡：每个系列一张卡——最近一期的值、按时间粒度自动选的环比 / 同比、一条迷你趋势线（悬停看每个点）。
 *   - 按天：日环比（前一天）、周同比（7 天前）；按月：月环比、年同比；按周：周环比；按小时：环比、日同比；认不出粒度时和上一个点比；
 *   - 对比的那一期在数据里没有时显示「—」，不拿别的点凑；百分比指标的变化用「个百分点」；
 *   - 涨跌只用箭头表示方向，数值用文字色：是好是坏取决于指标（工单量涨了未必是好事）。
 */
import { computed, ref } from 'vue'
import { ArrowDownRight, ArrowUpRight, Minus } from 'lucide-vue-next'
import { fmtValue, type ChartSpec } from './chartOptions'

const props = withDefaults(defineProps<{ chart: ChartSpec; height?: number }>(), { height: 150 })

type Gran = 'hour' | 'day' | 'week' | 'month' | 'year' | 'other'
const DAY = 86400000
const MAX_CARDS = 8

/** ISO 周的周一：1 月 4 日所在的那一周是第 1 周 */
function isoWeekStart(y: number, w: number): number {
  const jan4 = Date.UTC(y, 0, 4)
  const dow = (new Date(jan4).getUTCDay() + 6) % 7
  return jan4 - dow * DAY + (w - 1) * 7 * DAY
}
function parseWhen(c: any): { t: number; g: Gran } | null {
  const s = String(c ?? '').trim()
  let m = s.match(/^(\d{4})[-/.年](\d{1,2})[-/.月](\d{1,2})日?(?:[ T](\d{1,2})(?::\d{2}(?::\d{2})?|时|点))?$/)
  if (m) return { t: Date.UTC(+m[1], +m[2] - 1, +m[3], m[4] ? +m[4] : 0), g: m[4] !== undefined ? 'hour' : 'day' }
  m = s.match(/^(\d{4})(\d{2})(\d{2})$/)
  if (m) return { t: Date.UTC(+m[1], +m[2] - 1, +m[3]), g: 'day' }
  m = s.match(/^(\d{4})[-/.年](\d{1,2})月?$/)
  if (m) return { t: Date.UTC(+m[1], +m[2] - 1, 1), g: 'month' }
  m = s.match(/^(\d{4})\s*[-年]?\s*(?:W|第)\s*(\d{1,2})\s*周?$/i)
  if (m) return { t: isoWeekStart(+m[1], +m[2]), g: 'week' }
  m = s.match(/^(\d{4})\s*年?$/)
  if (m) return { t: Date.UTC(+m[1], 0, 1), g: 'year' }
  return null
}
const addMonths = (t: number, n: number) => {
  const d = new Date(t)
  return Date.UTC(d.getUTCFullYear(), d.getUTCMonth() + n, 1)
}
/** 每种粒度对比哪几期：back 给出对比期的时间；没有 back 时和上一个有值的点比 */
const CMPS: Record<Gran, { label: string; back?: (t: number) => number }[]> = {
  hour: [{ label: '环比', back: (t) => t - 3600000 }, { label: '日同比', back: (t) => t - DAY }],
  day: [{ label: '日环比', back: (t) => t - DAY }, { label: '周同比', back: (t) => t - 7 * DAY }],
  week: [{ label: '周环比', back: (t) => t - 7 * DAY }],
  month: [{ label: '月环比', back: (t) => addMonths(t, -1) }, { label: '年同比', back: (t) => addMonths(t, -12) }],
  year: [{ label: '同比', back: (t) => addMonths(t, -12) }],
  other: [{ label: '环比' }],
}

const toNum = (v: any): number | null => {
  if (v === null || v === undefined || v === '') return null
  const n = typeof v === 'number' ? v : Number(v)
  return isFinite(n) ? n : null
}
const cats = computed(() => (props.chart?.categories || []).map((c) => String(c ?? '')))
const whens = computed(() => cats.value.map(parseWhen))
const gran = computed<Gran>(() => {
  const ws = whens.value.filter(Boolean) as { t: number; g: Gran }[]
  if (!ws.length || ws.length < whens.value.length * 0.8) return 'other'
  return ws.every((w) => w.g === ws[0].g) ? ws[0].g : 'other'
})
const unit = computed(() => props.chart?.unit || '')

function change(cur: number | null, base: number | null): { dir: number; text: string } {
  if (cur === null || base === null) return { dir: 0, text: '—' }
  if (unit.value === '%') {
    const d = cur - base
    const a = Math.abs(d)
    return { dir: a < 0.05 ? 0 : Math.sign(d), text: (a < 0.05 ? '0' : a.toFixed(1)) + ' 个百分点' }
  }
  if (base === 0) return cur === 0 ? { dir: 0, text: '0%' } : { dir: Math.sign(cur), text: '—' }
  const r = ((cur - base) / Math.abs(base)) * 100
  const a = Math.abs(r)
  return { dir: a < 0.05 ? 0 : Math.sign(r), text: (a < 0.05 ? '0' : a >= 1000 ? Math.round(a).toLocaleString('zh-CN') : a.toFixed(1)) + '%' }
}

// 迷你趋势线：viewBox 100 × 36，拉伸铺满；线宽不随拉伸变化
const W = 100
const H = 36
const PAD = 4
function spark(vals: (number | null)[]) {
  const pts = vals.map((v, i) => ({ v, i })).filter((p) => p.v !== null) as { v: number; i: number }[]
  if (pts.length < 2) return { line: '', area: '', at: [] as ({ x: number; y: number } | null)[] }
  const lo = Math.min(...pts.map((p) => p.v))
  const hi = Math.max(...pts.map((p) => p.v))
  const n = vals.length
  const x = (i: number) => (n <= 1 ? W / 2 : (i / (n - 1)) * W)
  const y = (v: number) => (hi === lo ? H / 2 : PAD + (1 - (v - lo) / (hi - lo)) * (H - 2 * PAD))
  let line = ''
  let open = false
  vals.forEach((v, i) => {
    if (v === null) { open = false; return }
    line += `${open ? 'L' : 'M'}${x(i).toFixed(2)} ${y(v).toFixed(2)}`
    open = true
  })
  const area = `M${x(pts[0].i).toFixed(2)} ${H}` + pts.map((p) => `L${x(p.i).toFixed(2)} ${y(p.v).toFixed(2)}`).join('') + `L${x(pts[pts.length - 1].i).toFixed(2)} ${H}Z`
  return { line, area, at: vals.map((v, i) => (v === null ? null : { x: (x(i) / W) * 100, y: (y(v) / H) * 100 })) }
}

const cards = computed(() => {
  const ws = whens.value
  const byTime = new Map<number, number>()
  ws.forEach((w, i) => { if (w) byTime.set(w.t, i) })
  return (props.chart?.series || []).slice(0, MAX_CARDS).map((s) => {
    const vals = cats.value.map((_, i) => toNum(s.data?.[i]))
    let last = -1
    for (let i = vals.length - 1; i >= 0; i--) if (vals[i] !== null) { last = i; break }
    const cur = last >= 0 ? vals[last] : null
    const cmps = CMPS[gran.value].map((c) => {
      let j = -1
      if (c.back) {
        const w = last >= 0 ? ws[last] : null
        if (w) j = byTime.get(c.back(w.t)) ?? -1
      } else {
        for (let i = last - 1; i >= 0; i--) if (vals[i] !== null) { j = i; break }
      }
      const base = j >= 0 ? vals[j] : null
      return { label: c.label, ...change(cur, base), base: j >= 0 && base !== null ? `${cats.value[j]}：${fmtValue(base, unit.value)}` : '' }
    })
    return { name: s.name, vals, cur, at: last >= 0 ? cats.value[last] : '', cmps, spark: spark(vals) }
  })
})
const more = computed(() => Math.max(0, (props.chart?.series || []).length - MAX_CARDS))

const hover = ref<{ k: number; i: number } | null>(null)
function onMove(e: MouseEvent, k: number) {
  const el = e.currentTarget as HTMLElement
  const n = cats.value.length
  if (n < 2) return
  const r = el.getBoundingClientRect()
  const i = Math.max(0, Math.min(n - 1, Math.round(((e.clientX - r.left) / r.width) * (n - 1))))
  hover.value = { k, i }
}
const hoverPt = (k: number) => {
  const h = hover.value
  if (!h || h.k !== k) return null
  const p = cards.value[k]?.spark.at[h.i]
  return p ? { ...p, label: cats.value[h.i], value: fmtValue(cards.value[k].vals[h.i], unit.value) } : null
}
</script>

<template>
  <div class="tcards-wrap" :style="{ minHeight: height + 'px' }">
    <div class="tcards">
      <div v-for="(c, k) in cards" :key="k" class="tcard">
        <div class="tc-head">
          <span class="tc-name ellipsis" :title="c.name">{{ c.name }}</span>
          <span v-if="c.at" class="tc-at">{{ c.at }}</span>
        </div>
        <div class="tc-value">
          <span>{{ c.cur === null ? '—' : unit === '%' ? fmtValue(c.cur, '%') : fmtValue(c.cur) }}</span><span v-if="unit && unit !== '%' && c.cur !== null" class="tc-unit">{{ unit }}</span>
        </div>
        <div class="tc-cmps">
          <span v-for="m in c.cmps" :key="m.label" class="tc-cmp" :title="m.base ? '对比 ' + m.base : '数据里没有可对比的那一期'">
            <i>{{ m.label }}</i>
            <ArrowUpRight v-if="m.dir > 0" class="tc-arrow" aria-label="上升" />
            <ArrowDownRight v-else-if="m.dir < 0" class="tc-arrow" aria-label="下降" />
            <Minus v-else-if="m.text !== '—'" class="tc-arrow" aria-label="持平" />
            <b>{{ m.text }}</b>
          </span>
        </div>
        <div v-if="c.spark.line" class="tc-spark" @mousemove="onMove($event, k)" @mouseleave="hover = null">
          <svg :viewBox="`0 0 ${W} ${H}`" preserveAspectRatio="none" aria-hidden="true">
            <path :d="c.spark.area" class="area" />
            <path :d="c.spark.line" class="line" vector-effect="non-scaling-stroke" />
          </svg>
          <template v-if="hoverPt(k)">
            <span class="tc-guide" :style="{ left: hoverPt(k)!.x + '%' }" />
            <span class="tc-dot" :style="{ left: hoverPt(k)!.x + '%', top: hoverPt(k)!.y + '%' }" />
            <span class="tc-tip" :class="{ right: hoverPt(k)!.x > 60 }" :style="{ left: hoverPt(k)!.x + '%' }" role="tooltip">
              <i>{{ hoverPt(k)!.label }}</i><b>{{ hoverPt(k)!.value }}</b>
            </span>
          </template>
        </div>
      </div>
    </div>
    <p v-if="more" class="tc-more">还有 {{ more }} 个指标没有显示，可以在右侧「显示的系列」里挑选。</p>
    <div v-if="!cards.length" class="empty-box">没有可展示的指标</div>
  </div>
</template>

<style scoped>
.tcards-wrap { min-width: 0; }
.tcards { display: grid; grid-template-columns: repeat(auto-fit, minmax(200px, 1fr)); gap: 10px; }
.tcard { display: flex; flex-direction: column; gap: 3px; min-width: 0; padding: 10px 12px 8px; border-radius: var(--radius); background: var(--bg-muted); }
.tc-head { display: flex; align-items: baseline; gap: 8px; min-width: 0; }
.tc-name { flex: 1; font-size: calc(var(--fs) - 1px); color: var(--text-3); }
.tc-at { font-size: calc(var(--fs) - 2px); color: var(--text-4); font-variant-numeric: tabular-nums; white-space: nowrap; }
.tc-value { display: flex; align-items: baseline; gap: 4px; font-size: calc(var(--fs) + 9px); font-weight: 650; letter-spacing: -0.02em; font-variant-numeric: tabular-nums; color: var(--text); line-height: 1.25; }
.tc-unit { font-size: calc(var(--fs) - 1px); font-weight: 500; color: var(--text-3); letter-spacing: 0; }
.tc-cmps { display: flex; flex-wrap: wrap; gap: 2px 12px; font-size: calc(var(--fs) - 1.5px); color: var(--text-2); }
.tc-cmp { display: inline-flex; align-items: center; gap: 3px; white-space: nowrap; }
.tc-cmp i { font-style: normal; color: var(--text-3); margin-right: 1px; }
.tc-cmp b { font-weight: 600; font-variant-numeric: tabular-nums; color: var(--text); }
.tc-arrow { width: 13px; height: 13px; color: var(--text-2); flex-shrink: 0; }
.tc-spark { position: relative; height: 34px; margin-top: 4px; cursor: crosshair; }
.tc-spark svg { display: block; width: 100%; height: 100%; overflow: visible; }
.tc-spark .line { fill: none; stroke: var(--viz-single, var(--viz-1)); stroke-width: 2; stroke-linejoin: round; stroke-linecap: round; }
.tc-spark .area { fill: var(--viz-single, var(--viz-1)); opacity: .12; stroke: none; }
.tc-guide { position: absolute; top: 0; bottom: 0; width: 1px; background: var(--viz-axis, var(--border-strong)); transform: translateX(-0.5px); pointer-events: none; }
.tc-dot { position: absolute; width: 8px; height: 8px; border-radius: 50%; background: var(--viz-single, var(--viz-1)); box-shadow: 0 0 0 2px var(--bg-muted); transform: translate(-50%, -50%); pointer-events: none; }
.tc-tip {
  position: absolute; bottom: calc(100% + 4px); transform: translateX(-12px); z-index: 3; display: inline-flex; gap: 6px; align-items: baseline;
  padding: 3px 8px; border-radius: 6px; background: var(--bg-elev); border: 1px solid var(--viz-grid, var(--border)); box-shadow: 0 4px 12px rgba(16, 24, 40, .12);
  font-size: 12px; white-space: nowrap; pointer-events: none; color: var(--text);
}
.tc-tip.right { transform: translateX(calc(-100% + 12px)); }
.tc-tip i { font-style: normal; color: var(--text-3); }
.tc-tip b { font-weight: 600; font-variant-numeric: tabular-nums; }
.tc-more { margin-top: 8px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
</style>
