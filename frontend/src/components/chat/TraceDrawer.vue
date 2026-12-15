<script setup lang="ts">
/** 一个回合的执行轨迹：步骤详情、模型调用（token / 耗时）、MCP 工具调用（参数 / 结果） */
import { computed, reactive, ref, watch } from 'vue'
import { Bot, ChevronRight, CircleAlert, Footprints, MessageSquareText, Wrench } from 'lucide-vue-next'
import Drawer from '@/components/ui/Drawer.vue'
import { chatApi, type ChatTurn, type SessionEvent } from '@/api/chat'
import { duration, kfmt } from '@/utils/format'

const props = defineProps<{ open: boolean; turn: ChatTurn | null; live?: SessionEvent[] }>()
const emit = defineEmits<{ close: [] }>()

const events = ref<SessionEvent[]>([])
const loading = ref(false)
const shown = reactive<Record<number, boolean>>({})
const filter = ref<'all' | 'step' | 'model' | 'tool'>('all')

async function load() {
  if (!props.turn) return
  loading.value = true
  try {
    events.value = await chatApi.events(props.turn.sessionId, props.turn.id)
  } catch {
    events.value = props.live || []
  } finally {
    loading.value = false
  }
}
watch(() => [props.open, props.turn?.id], () => {
  if (props.open) {
    Object.keys(shown).forEach((k) => delete shown[Number(k)])
    filter.value = 'all'
    load()
  }
})

const list = computed(() => events.value.filter((e) => e.type !== 'input' && (filter.value === 'all' || e.type === filter.value)))
const stats = computed(() => {
  const m = events.value.filter((e) => e.type === 'model')
  return {
    steps: events.value.filter((e) => e.type === 'step').length,
    models: m.length,
    tools: events.value.filter((e) => e.type === 'tool').length,
    input: m.reduce((n, e) => n + (e.inputTokens || 0), 0),
    output: m.reduce((n, e) => n + (e.outputTokens || 0), 0),
  }
})

function pretty(s?: string) {
  if (!s) return ''
  try { return JSON.stringify(JSON.parse(s), null, 2) } catch { return s }
}
function modelInfo(e: SessionEvent): any {
  try { return JSON.parse(e.content || '{}') } catch { return {} }
}
const PURPOSE: Record<string, string> = { intent: '意图识别', plan: '生成查询计划', repair: '修复 SQL', insight: '分析建议与话术' }
function title(e: SessionEvent) {
  if (e.type === 'step') return e.content || e.name || '步骤'
  if (e.type === 'model') return PURPOSE[modelInfo(e).purpose] || modelInfo(e).purpose || '模型调用'
  if (e.type === 'agent') return '最终回复'
  if (e.type === 'error') return '执行失败'
  if (e.type === 'status') return e.content || '状态变更'
  return e.name || e.type
}
</script>

<template>
  <Drawer :open="open" title="执行过程" :subtitle="turn?.question" width="640px" @close="emit('close')">
    <div class="tr-stats">
      <span>{{ stats.steps }} 个步骤</span>
      <span>{{ stats.models }} 次模型调用</span>
      <span>{{ stats.tools }} 次工具调用</span>
      <span>{{ kfmt(stats.input) }} 入 / {{ kfmt(stats.output) }} 出 tokens</span>
      <span v-if="turn?.durationMs">用时 {{ duration(turn.durationMs) }}</span>
    </div>
    <div class="segmented" style="margin-bottom: 12px">
      <button :class="{ active: filter === 'all' }" @click="filter = 'all'">全部</button>
      <button :class="{ active: filter === 'step' }" @click="filter = 'step'">步骤</button>
      <button :class="{ active: filter === 'model' }" @click="filter = 'model'">模型</button>
      <button :class="{ active: filter === 'tool' }" @click="filter = 'tool'">MCP 工具</button>
    </div>

    <div v-if="loading" class="skeleton" style="height: 120px" />
    <ol v-else class="tr-list">
      <li v-for="e in list" :key="e.id" :class="[e.type, e.status]">
        <button class="tr-head" :aria-expanded="!!shown[e.id]" @click="shown[e.id] = !shown[e.id]">
          <ChevronRight class="chev" :class="{ open: shown[e.id] }" />
          <span class="tr-ico">
            <Footprints v-if="e.type === 'step'" /><Bot v-else-if="e.type === 'model'" /><Wrench v-else-if="e.type === 'tool'" />
            <CircleAlert v-else-if="e.type === 'error'" /><MessageSquareText v-else />
          </span>
          <span class="tr-title ellipsis">{{ title(e) }}</span>
          <span v-if="e.type === 'model'" class="tag tag-mono">{{ e.name }}</span>
          <span v-if="e.status === 'error'" class="tag tag-red">失败</span>
          <span class="spacer" />
          <span v-if="e.type === 'model'" class="tr-meta">{{ kfmt(e.inputTokens) }} / {{ kfmt(e.outputTokens) }}</span>
          <span v-if="e.type === 'step' || e.type === 'model' || e.type === 'tool'" class="tr-meta">{{ duration(e.durationMs) }}</span>
        </button>
        <div v-if="shown[e.id]" class="tr-body">
          <template v-if="e.type === 'tool'">
            <div class="tr-label">参数</div>
            <pre class="code-soft">{{ pretty(e.content) }}</pre>
            <div class="tr-label">结果</div>
            <pre class="code-soft">{{ pretty(e.result) || '（空）' }}</pre>
          </template>
          <template v-else-if="e.type === 'model'">
            <pre class="code-soft">{{ pretty(e.content) }}</pre>
          </template>
          <pre v-else-if="e.type === 'step'" class="code-soft">{{ pretty(e.result) || '（没有详情）' }}</pre>
          <pre v-else class="code-soft">{{ e.content || e.result || '（没有内容）' }}</pre>
        </div>
      </li>
      <li v-if="!list.length" class="muted small" style="padding: 20px 0; text-align: center">没有执行记录</li>
    </ol>
  </Drawer>
</template>

<style scoped>
.tr-stats { display: flex; flex-wrap: wrap; gap: 6px 16px; font-size: calc(var(--fs) - 1px); color: var(--text-3); margin-bottom: 12px; font-variant-numeric: tabular-nums; }
.tr-list { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 2px; }
.tr-list > li.tool { margin-left: 18px; }
.tr-list > li.model { margin-left: 18px; }
.tr-head { width: 100%; display: flex; align-items: center; gap: 8px; border: none; background: transparent; padding: 7px 8px; border-radius: var(--radius-sm); cursor: pointer; text-align: left; min-width: 0; }
.tr-head:hover { background: var(--bg-hover); }
.tr-head:focus-visible { outline: none; box-shadow: var(--ring); }
.chev { width: 13px; height: 13px; color: var(--text-4); transition: transform .15s; flex-shrink: 0; }
.chev.open { transform: rotate(90deg); }
.tr-ico { width: 22px; height: 22px; border-radius: 6px; background: var(--bg-muted); color: var(--text-3); display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
.tr-ico svg { width: 13px; height: 13px; }
li.step .tr-ico { background: var(--primary-soft); color: var(--primary-text); }
li.step .tr-title { font-weight: 600; }
.tr-title { min-width: 0; }
li.tool .tr-title { font-family: var(--mono); font-size: calc(var(--fs) - 1px); }
.tr-meta { font-size: calc(var(--fs) - 1.5px); color: var(--text-4); font-variant-numeric: tabular-nums; white-space: nowrap; }
.tr-body { padding: 2px 8px 10px 38px; }
.tr-label { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); margin: 6px 0 4px; }
.tr-body .code-soft { margin: 0; max-height: 300px; }
</style>
