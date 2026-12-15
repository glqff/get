<script setup lang="ts">
/** 参与过某条记录的 Agent，一个一个标签；搜索 Agent 时把命中的字标出来 */
import type { AgentBrief } from '@/api/eval'
import { AGENT_KIND_LABEL } from '@/api/usage'
import { markWords } from '@/utils/format'

const props = withDefaults(defineProps<{ agents?: AgentBrief[] | null; q?: string; max?: number }>(), { q: '', max: 4 })

function title(a: AgentBrief) {
  return (AGENT_KIND_LABEL[a.kind] || a.kind) + (a.identifier ? ' · ' + a.identifier : '')
}
function rest() {
  return (props.agents || []).slice(props.max).map((a) => a.name).join('、')
}
</script>

<template>
  <span class="agent-tags">
    <template v-if="(agents || []).length">
      <span v-for="a in (agents || []).slice(0, max)" :key="a.id" class="tag" :title="title(a)">
        <template v-for="(s, i) in markWords(a.name, q)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template>
      </span>
      <span v-if="(agents || []).length > max" class="tag tag-outline" :title="rest()">+{{ (agents || []).length - max }}</span>
    </template>
    <span v-else class="faint" title="还没有 Agent 执行记录">-</span>
  </span>
</template>

<style scoped>
.agent-tags { display: inline-flex; flex-wrap: wrap; gap: 4px; max-width: 240px; }
mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
</style>
