<script setup lang="ts">
/** 章节：报表层级目录里的一个节点。一级章节带两位编号和色条，二级小节小一号（编号 1.1、1.2…） */
import { computed } from 'vue'
import type { LayoutItem } from '@/api/report'

const props = defineProps<{ item: LayoutItem; no: string; editing?: boolean }>()
const level = computed(() => (props.item.options?.level === 2 ? 2 : 1))
</script>

<template>
  <div class="sec" :class="'l' + level">
    <span class="sec-no">{{ no }}</span>
    <div class="sec-text">
      <div class="sec-title" :class="{ ghost: !item.title }">{{ item.title || (editing ? '未命名章节，在右侧填写标题' : '') }}</div>
      <div v-if="item.desc" class="sec-desc">{{ item.desc }}</div>
    </div>
  </div>
</template>

<style scoped>
.sec { display: flex; align-items: center; gap: 12px; min-width: 0; }
.sec-text { min-width: 0; flex: 1; }
.sec-no {
  display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; font-variant-numeric: tabular-nums; font-weight: 700;
  -webkit-print-color-adjust: exact; print-color-adjust: exact;
}
.sec-title { font-weight: 700; color: var(--text); overflow-wrap: anywhere; letter-spacing: -0.01em; }
.sec-title.ghost { color: var(--text-4); font-weight: 500; }
.sec-desc { margin-top: 2px; color: var(--text-3); font-size: calc(var(--fs) - 1px); line-height: 1.55; overflow-wrap: anywhere; }

.l1 { padding: 6px 0 8px; border-bottom: 2px solid var(--rs-accent, var(--primary)); }
.l1 .sec-no { min-width: 38px; height: 34px; padding: 0 6px; border-radius: 8px; background: var(--rs-accent, var(--primary)); color: var(--on-primary); font-size: calc(var(--fs) + 3px); }
.l1 .sec-title { font-size: calc(var(--fs) + 5px); }

.l2 { padding: 2px 0 4px 6px; }
.l2 .sec-no { min-width: 30px; height: 22px; padding: 0 6px; border-radius: 6px; background: var(--rs-accent-soft, var(--primary-soft)); color: var(--rs-accent-text, var(--primary-text)); font-size: calc(var(--fs) - 1px); }
.l2 .sec-title { font-size: calc(var(--fs) + 2px); font-weight: 650; }
</style>
