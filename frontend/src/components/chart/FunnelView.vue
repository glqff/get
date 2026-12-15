<script setup lang="ts">
/**
 * 漏斗图：每层一行——左边层名，中间按数值定宽的梯形（数值写在里面，放不下时写在梯形右边），右边是相对上一层的转化率。
 * 同一个指标的不同阶段，用一个颜色；层与层之间 2px 间隙；底部给整体转化率。悬停看这一层的数值、转化率和占第一层的比例。
 */
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { fmtValue, funnelLayers, type ChartSpec } from './chartOptions'

const props = withDefaults(defineProps<{ chart: ChartSpec; height?: number }>(), { height: 300 })

const layers = computed(() => funnelLayers(props.chart))
const max = computed(() => Math.max(0, ...layers.value.map((l) => l.value)))
/** 最窄的一层也留 18% 宽，保证看得见 */
const MIN_W = 0.18
const widthOf = (v: number) => (max.value > 0 ? MIN_W + (1 - MIN_W) * (Math.max(0, v) / max.value) : MIN_W)

const pctText = (p: number | null) => (p === null ? '—' : (p >= 99.95 || (p > 0 && p < 0.05) ? p.toFixed(0) : p.toFixed(1)) + '%')

const rows = computed(() => layers.value.map((l, i) => {
  const w = widthOf(l.value)
  // 梯形下底对齐下一层的宽度，最后一层收一点
  const next = i < layers.value.length - 1 ? widthOf(layers.value[i + 1].value) : w * 0.86
  const inset = (Math.max(0, w - Math.min(w, next)) / 2 / w) * 100
  const prev = i > 0 ? layers.value[i - 1].value : null
  const first = layers.value[0]?.value || 0
  return {
    ...l,
    w,
    inset,
    text: fmtValue(l.value, props.chart.unit),
    step: prev !== null && prev > 0 ? (l.value / prev) * 100 : null,
    ofFirst: first > 0 ? (l.value / first) * 100 : null,
  }
}))
const overall = computed(() => {
  const ls = layers.value
  return ls.length >= 2 && ls[0].value > 0 ? (ls[ls.length - 1].value / ls[0].value) * 100 : null
})

const gap = 2
// 底部「整体转化率」一行：上边距 8 + 上内边距 6 + 分隔线 1 + 一行字约 20
const footH = computed(() => (overall.value !== null ? 36 : 0))
const rowH = computed(() => {
  const n = Math.max(1, rows.value.length)
  return Math.max(24, Math.min(56, Math.floor((props.height - footH.value - (n - 1) * gap) / n)))
})

// 梯形中间那条轨道的宽度：决定数值放在梯形里面还是外面
const track = ref<HTMLElement | null>(null)
const trackW = ref(0)
function setTrack(el: any, i: number) {
  if (i === 0) track.value = (el as HTMLElement) || null
}
let ro: ResizeObserver | null = null
watch(track, (el) => {
  ro?.disconnect()
  if (!el) return
  trackW.value = el.clientWidth
  if (typeof ResizeObserver === 'undefined') return
  ro = ro || new ResizeObserver(() => { trackW.value = track.value?.clientWidth || 0 })
  ro.observe(el)
})
onBeforeUnmount(() => ro?.disconnect())
function fits(r: { w: number; inset: number; text: string }) {
  const avg = r.w * (1 - r.inset / 100) * trackW.value
  return avg >= r.text.length * 7.4 + 14
}

const hover = ref(-1)
</script>

<template>
  <div class="funnel" :style="{ height: height + 'px' }" role="img" :aria-label="(chart.title || '漏斗图') + '：' + rows.map((r) => r.name + ' ' + r.text).join('，')">
    <div class="f-rows" :style="{ gap: gap + 'px' }" @mouseleave="hover = -1">
      <div v-for="(r, i) in rows" :key="i" class="f-row" :class="{ dim: hover >= 0 && hover !== i }" :style="{ height: rowH + 'px' }" @mouseenter="hover = i">
        <span class="f-name ellipsis" :title="r.name">{{ r.name }}</span>
        <span :ref="(el) => setTrack(el, i)" class="f-track">
          <span
            class="f-shape" :style="{ width: r.w * 100 + '%', clipPath: `polygon(0 0, 100% 0, ${100 - r.inset}% 100%, ${r.inset}% 100%)` }"
          />
          <span v-if="fits(r)" class="f-val in">{{ r.text }}</span>
          <span v-else class="f-val out" :style="{ left: `calc(50% + ${r.w * 50}% + 6px)` }">{{ r.text }}</span>
          <span v-if="hover === i" class="f-tip" role="tooltip">
            <b>{{ r.text }}</b><i>{{ r.name }}</i>
            <span v-if="r.step !== null">较上一层 {{ pctText(r.step) }}</span>
            <span v-if="i > 0 && r.ofFirst !== null">占第一层 {{ pctText(r.ofFirst) }}</span>
          </span>
        </span>
        <span class="f-conv">
          <template v-if="i > 0"><i>转化</i> {{ pctText(r.step) }}</template>
        </span>
      </div>
    </div>
    <div v-if="overall !== null" class="f-foot">整体转化率 <b>{{ pctText(overall) }}</b><span>（{{ rows[rows.length - 1].name }} / {{ rows[0].name }}）</span></div>
    <div v-if="!rows.length" class="empty-box">没有可绘制的数据</div>
  </div>
</template>

<style scoped>
.funnel { display: flex; flex-direction: column; min-width: 0; overflow-x: hidden; overflow-y: auto; }
.f-rows { display: flex; flex-direction: column; }
.f-row { display: grid; grid-template-columns: minmax(48px, 22%) minmax(0, 1fr) minmax(76px, 18%); align-items: center; gap: 10px; transition: opacity .12s; }
.f-row.dim { opacity: .55; }
.f-name { text-align: right; color: var(--text-2); font-size: calc(var(--fs) - 0.5px); }
.f-track { position: relative; height: 100%; display: flex; justify-content: center; }
.f-shape { display: block; height: 100%; background: var(--viz-single, var(--viz-1)); -webkit-print-color-adjust: exact; print-color-adjust: exact; }
.f-val { position: absolute; top: 50%; transform: translateY(-50%); white-space: nowrap; font-size: calc(var(--fs) - 1px); font-weight: 600; font-variant-numeric: tabular-nums; pointer-events: none; }
.f-val.in { left: 50%; transform: translate(-50%, -50%); color: #ffffff; }
.f-val.out { color: var(--text); }
.f-conv { color: var(--text); font-variant-numeric: tabular-nums; font-size: calc(var(--fs) - 0.5px); font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.f-conv i { font-style: normal; font-weight: 400; color: var(--text-3); font-size: calc(var(--fs) - 1.5px); margin-right: 2px; }
.f-foot { flex-shrink: 0; margin-top: 8px; padding-top: 6px; border-top: 1px solid var(--divider); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; font-size: calc(var(--fs) - 1px); color: var(--text-3); text-align: center; }
.f-foot b { color: var(--text); font-variant-numeric: tabular-nums; margin: 0 2px; }
.f-tip {
  position: absolute; z-index: 5; left: 50%; bottom: calc(100% + 6px); transform: translateX(-50%);
  display: flex; flex-direction: column; gap: 1px; padding: 7px 10px; min-width: 120px; white-space: nowrap;
  background: var(--bg-elev); border: 1px solid var(--viz-grid, var(--border)); border-radius: 8px; box-shadow: 0 6px 16px rgba(16, 24, 40, .12);
  font-size: 12px; line-height: 1.5; color: var(--text); pointer-events: none;
}
.f-tip b { font-weight: 600; font-variant-numeric: tabular-nums; }
.f-tip i { font-style: normal; color: var(--text-3); }
.f-row:first-child .f-tip { bottom: auto; top: calc(100% + 6px); }
</style>
