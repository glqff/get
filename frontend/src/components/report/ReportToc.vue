<script setup lang="ts">
/**
 * 报表层级目录：一级章节排成一条首尾相扣的箭头带（编号 + 标题 + 说明），当前读到的章节高亮；
 * 当前章节有二级小节时，下面再列一排小节。点节点跳到对应章节。放不下时左右滚动。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { ChevronLeft, ChevronRight, ListTree } from 'lucide-vue-next'

export interface TocNode { id: string; no: string; title: string; desc?: string; children: { id: string; no: string; title: string }[] }

const props = defineProps<{ nodes: TocNode[]; active: string }>()
const emit = defineEmits<{ jump: [id: string] }>()

/** 当前高亮的一级节点：自己被读到，或者它的某个小节被读到 */
const activeTop = computed(() => props.nodes.find((n) => n.id === props.active || n.children.some((c) => c.id === props.active))?.id || '')
const kids = computed(() => props.nodes.find((n) => n.id === activeTop.value)?.children || [])

const strip = ref<HTMLElement | null>(null)
const canLeft = ref(false)
const canRight = ref(false)
function measure() {
  const el = strip.value
  if (!el) return
  canLeft.value = el.scrollLeft > 2
  canRight.value = el.scrollLeft + el.clientWidth < el.scrollWidth - 2
}
function scrollBy(d: number) {
  strip.value?.scrollBy({ left: d * Math.max(200, (strip.value?.clientWidth || 600) * 0.6), behavior: 'smooth' })
}
let ro: ResizeObserver | null = null
onMounted(() => {
  nextTick(measure)
  if (typeof ResizeObserver !== 'undefined' && strip.value) {
    ro = new ResizeObserver(measure)
    ro.observe(strip.value)
  }
})
onBeforeUnmount(() => ro?.disconnect())
// 读到的章节滚出了目录条的可视范围：把它滚进来
watch(activeTop, (id) => nextTick(() => {
  const el = strip.value?.querySelector<HTMLElement>(`[data-node="${id}"]`)
  const box = strip.value
  if (!el || !box) return
  if (el.offsetLeft < box.scrollLeft || el.offsetLeft + el.offsetWidth > box.scrollLeft + box.clientWidth) {
    box.scrollTo({ left: Math.max(0, el.offsetLeft - 24), behavior: 'smooth' })
  }
}))
watch(() => props.nodes.length, () => nextTick(measure))
</script>

<template>
  <nav class="toc" aria-label="报表层级目录">
    <div class="toc-row">
      <span class="toc-label" title="报表层级目录：点节点跳到对应章节"><ListTree /></span>
      <button v-if="canLeft" type="button" class="toc-arrow" aria-label="目录向左滚动" @click="scrollBy(-1)"><ChevronLeft /></button>
      <div ref="strip" class="toc-strip" @scroll.passive="measure">
        <button
          v-for="(n, i) in nodes" :key="n.id" type="button" class="toc-node" :class="{ active: n.id === activeTop, first: i === 0, last: i === nodes.length - 1 }"
          :data-node="n.id" :aria-current="n.id === activeTop ? 'true' : undefined" :title="n.desc ? `${n.title}：${n.desc}` : n.title" @click="emit('jump', n.id)"
        >
          <span class="toc-no">{{ n.no }}</span>
          <span class="toc-text">
            <b class="ellipsis">{{ n.title || '未命名章节' }}</b>
            <i v-if="n.desc" class="ellipsis">{{ n.desc }}</i>
          </span>
        </button>
      </div>
      <button v-if="canRight" type="button" class="toc-arrow" aria-label="目录向右滚动" @click="scrollBy(1)"><ChevronRight /></button>
    </div>
    <div v-if="kids.length" class="toc-kids">
      <button
        v-for="c in kids" :key="c.id" type="button" class="toc-kid" :class="{ active: c.id === active }"
        :aria-current="c.id === active ? 'true' : undefined" @click="emit('jump', c.id)"
      ><span class="tnum">{{ c.no }}</span> {{ c.title || '未命名小节' }}</button>
    </div>
  </nav>
</template>

<style scoped>
.toc { display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.toc-row { display: flex; align-items: center; gap: 6px; min-width: 0; }
.toc-label { display: inline-flex; align-items: center; justify-content: center; width: 28px; height: 28px; flex-shrink: 0; color: var(--text-3); }
.toc-label svg { width: 16px; height: 16px; }
.toc-arrow { display: inline-flex; align-items: center; justify-content: center; width: 26px; height: 26px; flex-shrink: 0; border: 1px solid var(--border); border-radius: 50%; background: var(--bg-elev); color: var(--text-2); cursor: pointer; }
.toc-arrow:hover { color: var(--text); border-color: var(--border-strong); }
.toc-arrow svg { width: 15px; height: 15px; }
.toc-strip { display: flex; flex: 1; min-width: 0; overflow-x: auto; scrollbar-width: none; padding: 1px 0; }
.toc-strip::-webkit-scrollbar { display: none; }

/* 首尾相扣的箭头：右边尖角 14px，左边凹进 14px，后一个往左叠 12px，留出 2px 缝 */
.toc-node {
  --notch: 14px;
  display: flex; align-items: center; gap: 10px; flex: 1 0 168px; max-width: 300px; min-width: 0; height: 52px;
  padding: 0 calc(var(--notch) + 12px) 0 calc(var(--notch) + 12px); margin-left: -12px;
  border: none; background: var(--bg-muted); color: var(--text); text-align: left; cursor: pointer;
  clip-path: polygon(0 0, calc(100% - var(--notch)) 0, 100% 50%, calc(100% - var(--notch)) 100%, 0 100%, var(--notch) 50%);
  transition: background .15s, color .15s;
  -webkit-print-color-adjust: exact; print-color-adjust: exact;
}
.toc-node.first { margin-left: 0; padding-left: 14px; border-radius: var(--radius-md) 0 0 var(--radius-md); clip-path: polygon(0 0, calc(100% - var(--notch)) 0, 100% 50%, calc(100% - var(--notch)) 100%, 0 100%); }
.toc-node:hover { background: var(--bg-hover); }
.toc-node:focus-visible { outline: none; background: var(--primary-soft); }
.toc-node.active { background: var(--rs-accent, var(--primary)); color: var(--on-primary); }
.toc-no { font-weight: 700; font-size: calc(var(--fs) + 4px); font-variant-numeric: tabular-nums; letter-spacing: -0.02em; opacity: .9; flex-shrink: 0; }
.toc-node:not(.active) .toc-no { color: var(--rs-accent-text, var(--primary-text)); }
.toc-text { display: flex; flex-direction: column; min-width: 0; line-height: 1.35; }
.toc-text b { font-weight: 600; font-size: calc(var(--fs) - 0.5px); }
.toc-text i { font-style: normal; font-size: calc(var(--fs) - 2px); opacity: .72; }
.toc-node.active .toc-text i { opacity: .92; }

.toc-kids { display: flex; flex-wrap: wrap; gap: 6px; padding-left: 34px; }
.toc-kid { height: 26px; padding: 0 10px; border: 1px solid var(--border); border-radius: 999px; background: var(--bg-elev); color: var(--text-2); font-size: calc(var(--fs) - 1.5px); cursor: pointer; white-space: nowrap; }
.toc-kid:hover { color: var(--text); border-color: var(--border-strong); }
.toc-kid:focus-visible { outline: none; box-shadow: var(--ring); }
.toc-kid.active { border-color: transparent; background: var(--rs-accent-soft, var(--primary-soft)); color: var(--rs-accent-text, var(--primary-text)); font-weight: 600; }
.tnum { font-variant-numeric: tabular-nums; }
</style>
