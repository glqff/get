<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import { Check, ChevronDown, X } from 'lucide-vue-next'
import Popover from './Popover.vue'

export interface Option { label: string; value: any; sub?: string; disabled?: boolean }

const props = withDefaults(defineProps<{
  modelValue: any
  options: Option[]
  placeholder?: string
  searchable?: boolean
  clearable?: boolean
  disabled?: boolean
  size?: 'sm' | 'md'
  /** 读屏用的名称（旁边没有可关联的 label 时传） */
  label?: string
}>(), { placeholder: '请选择', size: 'md' })
const emit = defineEmits<{ 'update:modelValue': [v: any]; change: [v: any] }>()

const open = ref(false)
const btn = ref<HTMLElement | null>(null)
const q = ref('')
const search = ref<HTMLInputElement | null>(null)
const active = ref(-1)

const current = computed(() => props.options.find((o) => o.value === props.modelValue))
const shown = computed(() => {
  const k = q.value.trim().toLowerCase()
  if (!k) return props.options
  return props.options.filter((o) => (o.label + ' ' + (o.sub || '')).toLowerCase().includes(k))
})

function toggle() {
  if (props.disabled) return
  open.value = !open.value
}
function pick(o: Option) {
  if (o.disabled) return
  emit('update:modelValue', o.value)
  emit('change', o.value)
  open.value = false
}
function clear() {
  emit('update:modelValue', null)
  emit('change', null)
}
function onKey(e: KeyboardEvent) {
  if (!open.value) {
    if (e.key === 'ArrowDown' || e.key === 'Enter' || e.key === ' ') { e.preventDefault(); open.value = true }
    return
  }
  if (e.key === 'ArrowDown') { e.preventDefault(); active.value = Math.min(shown.value.length - 1, active.value + 1) }
  else if (e.key === 'ArrowUp') { e.preventDefault(); active.value = Math.max(0, active.value - 1) }
  else if (e.key === 'Enter') { e.preventDefault(); const o = shown.value[active.value]; if (o) pick(o) }
}
watch(open, async (v) => {
  q.value = ''
  active.value = v ? Math.max(0, shown.value.findIndex((o) => o.value === props.modelValue)) : -1
  if (v && props.searchable) {
    await nextTick()
    search.value?.focus()
  }
})
</script>

<template>
  <button
    ref="btn" type="button" class="select" :class="[size, { open, disabled, placeholder: !current }]"
    :disabled="disabled" aria-haspopup="listbox" :aria-expanded="open" :aria-label="label || undefined" @click="toggle" @keydown="onKey"
  >
    <span class="ellipsis" style="flex: 1; text-align: left">{{ current ? current.label : placeholder }}</span>
    <X v-if="clearable && current && !disabled" class="clear" @click.stop="clear" />
    <ChevronDown class="chev" />
  </button>
  <Popover :open="open" :anchor="btn" match-width @close="open = false">
    <input v-if="searchable" ref="search" v-model="q" class="input input-sm" placeholder="搜索" style="margin-bottom: 4px" @keydown="onKey" />
    <div role="listbox">
      <div
        v-for="(o, i) in shown" :key="String(o.value)" class="opt"
        :class="{ selected: o.value === modelValue, active: i === active, disabled: o.disabled }"
        role="option" :aria-selected="o.value === modelValue" @click="pick(o)" @mouseenter="active = i"
      >
        <div style="min-width: 0; flex: 1">
          <div class="ellipsis">{{ o.label }}</div>
          <div v-if="o.sub" class="opt-sub ellipsis">{{ o.sub }}</div>
        </div>
        <Check v-if="o.value === modelValue" class="opt-check" />
      </div>
      <div v-if="!shown.length" class="opt-empty">无匹配项</div>
    </div>
  </Popover>
</template>

<style scoped>
.select {
  display: inline-flex; align-items: center; gap: 6px; width: 100%; height: calc(34px * var(--scale)); padding: 0 9px 0 11px;
  border-radius: var(--radius); border: 1px solid var(--border); background: var(--bg-input); color: var(--text);
  font-size: var(--fs); cursor: pointer; transition: border-color .15s, box-shadow .15s; min-width: 0;
}
.select.sm { height: calc(28px * var(--scale)); font-size: calc(var(--fs) - 0.5px); }
.select:hover { border-color: var(--border-strong); }
.select.open, .select:focus-visible { outline: none; border-color: var(--primary); box-shadow: var(--ring); }
.select.placeholder { color: var(--text-4); }
.select.disabled { background: var(--bg-muted); color: var(--text-3); cursor: not-allowed; }
.chev { width: 14px; height: 14px; color: var(--text-4); flex-shrink: 0; }
.clear { width: 13px; height: 13px; color: var(--text-4); flex-shrink: 0; }
.clear:hover { color: var(--text); }
.opt { display: flex; align-items: center; gap: 8px; padding: 7px 9px; border-radius: var(--radius-sm); cursor: pointer; font-size: var(--fs); }
.opt.active { background: var(--bg-hover); }
.opt.selected { color: var(--primary-text); font-weight: 600; }
.opt.disabled { opacity: .5; cursor: not-allowed; }
.opt-sub { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); font-weight: 400; }
.opt-check { width: 14px; height: 14px; flex-shrink: 0; }
.opt-empty { padding: 10px; text-align: center; color: var(--text-4); font-size: calc(var(--fs) - 0.5px); }
</style>
