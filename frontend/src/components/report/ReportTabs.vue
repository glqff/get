<script setup lang="ts">
/**
 * 报表的 Tab 页切换条。四种样式：下划线 / 分割线 / 选中块 / 胶囊滑块（下划线和胶囊有滑动的指示条）。
 * 左右方向键、Home / End 切换；有筛选的页在名字后面带一个小圆点。
 */
import { nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { Plus } from 'lucide-vue-next'
import type { ReportTab, TabStyle } from '@/api/report'

const props = defineProps<{ tabs: ReportTab[]; active: string; variant?: TabStyle; editing?: boolean }>()
const emit = defineEmits<{ 'update:active': [id: string]; add: [] }>()

const bar = ref<HTMLElement | null>(null)
const ind = reactive({ left: 0, width: 0, ready: false })
function measure() {
  const el = bar.value?.querySelector<HTMLElement>('.rtab.active')
  if (!el) { ind.ready = false; return }
  ind.left = el.offsetLeft
  ind.width = el.offsetWidth
  ind.ready = true
}
let ro: ResizeObserver | null = null
onMounted(() => {
  nextTick(measure)
  if (typeof ResizeObserver !== 'undefined' && bar.value) {
    ro = new ResizeObserver(measure)
    ro.observe(bar.value)
  }
})
onBeforeUnmount(() => ro?.disconnect())
watch(() => [props.active, props.variant, props.tabs.map((t) => t.title).join('\u0001')], () => nextTick(measure))

function pick(id: string) {
  if (id !== props.active) emit('update:active', id)
}
function onKey(e: KeyboardEvent) {
  const i = props.tabs.findIndex((t) => t.id === props.active)
  let j = -1
  if (e.key === 'ArrowRight') j = (i + 1) % props.tabs.length
  else if (e.key === 'ArrowLeft') j = (i - 1 + props.tabs.length) % props.tabs.length
  else if (e.key === 'Home') j = 0
  else if (e.key === 'End') j = props.tabs.length - 1
  if (j < 0) return
  e.preventDefault()
  pick(props.tabs[j].id)
  nextTick(() => bar.value?.querySelector<HTMLElement>('.rtab.active')?.focus())
}
</script>

<template>
  <div class="rtabs-wrap" :class="'st-' + (variant || 'underline')">
    <div ref="bar" class="rtabs" role="tablist" aria-label="报表页" @keydown="onKey">
      <span v-if="(variant === 'capsule' || !variant || variant === 'underline') && ind.ready" class="rtab-ind" :style="{ transform: `translateX(${ind.left}px)`, width: ind.width + 'px' }" aria-hidden="true" />
      <button
        v-for="t in tabs" :key="t.id" type="button" role="tab" class="rtab" :class="{ active: t.id === active }"
        :aria-selected="t.id === active" :tabindex="t.id === active ? 0 : -1" @click="pick(t.id)"
      >
        <span class="ellipsis">{{ t.title || '未命名' }}</span>
        <i v-if="t.filters?.length" class="rtab-dot" title="这一页设置了筛选" aria-label="有筛选" />
      </button>
    </div>
    <button v-if="editing" type="button" class="rtab-add no-print" title="新增 Tab 页" aria-label="新增 Tab 页" @click="emit('add')"><Plus /></button>
  </div>
</template>

<style scoped>
.rtabs-wrap { display: flex; align-items: center; gap: 6px; min-width: 0; }
.rtabs { position: relative; display: flex; align-items: center; min-width: 0; overflow-x: auto; scrollbar-width: none; }
.rtabs::-webkit-scrollbar { display: none; }
.rtab {
  position: relative; z-index: 1; display: inline-flex; align-items: center; gap: 6px; max-width: 220px; flex-shrink: 0;
  height: 34px; padding: 0 14px; border: none; background: transparent; color: var(--text-2); cursor: pointer;
  font-size: var(--fs); white-space: nowrap; transition: color .15s, background .15s;
}
.rtab:hover { color: var(--text); }
.rtab:focus-visible { outline: none; box-shadow: var(--ring); border-radius: var(--radius-sm); }
.rtab.active { color: var(--text); font-weight: 600; }
.rtab-dot { width: 6px; height: 6px; border-radius: 50%; background: currentColor; opacity: .55; flex-shrink: 0; }
.rtab-ind { position: absolute; left: 0; pointer-events: none; transition: transform .22s ease, width .22s ease; }
.rtab-add { display: inline-flex; align-items: center; justify-content: center; width: 28px; height: 28px; flex-shrink: 0; border: 1px dashed var(--border-strong); border-radius: var(--radius-sm); background: transparent; color: var(--text-3); cursor: pointer; }
.rtab-add:hover { color: var(--primary-text); border-color: var(--primary); }
.rtab-add svg { width: 15px; height: 15px; }

/* 下划线：底部一条细线，选中的页下面一条 2px 主色滑块 */
.st-underline { border-bottom: 1px solid var(--border); }
.st-underline .rtab.active { color: var(--primary-text); }
.st-underline .rtab-ind { bottom: 0; height: 2px; border-radius: 2px; background: var(--primary); }

/* 分割线：页名之间用竖线隔开，选中的页加粗变主色 */
.st-divider .rtab + .rtab::before { content: ""; position: absolute; left: 0; top: 10px; bottom: 10px; width: 1px; background: var(--border-strong); }
.st-divider .rtab.active { color: var(--primary-text); }

/* 选中块：选中的页是一块实心主色 */
.st-block .rtabs { gap: 4px; }
.st-block .rtab { border-radius: var(--radius-md); background: var(--bg-muted); }
.st-block .rtab:hover { background: var(--bg-hover); }
.st-block .rtab.active { background: var(--primary); color: var(--on-primary); }

/* 胶囊滑块：整条是胶囊底，白色胶囊在页之间滑动 */
.st-capsule .rtabs { padding: 3px; border-radius: 999px; background: var(--bg-muted); }
.st-capsule .rtab { height: 30px; border-radius: 999px; }
.st-capsule .rtab-ind { top: 3px; bottom: 3px; border-radius: 999px; background: var(--bg-elev); box-shadow: var(--shadow-sm, 0 1px 2px rgba(16, 24, 40, .08)); }
.st-capsule .rtab.active { color: var(--primary-text); }
</style>
