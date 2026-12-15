<script setup lang="ts">
import { ref } from 'vue'
import { X } from 'lucide-vue-next'

const props = withDefaults(defineProps<{ modelValue: string[] | null | undefined; placeholder?: string; disabled?: boolean }>(), { placeholder: '输入后回车添加' })
const emit = defineEmits<{ 'update:modelValue': [v: string[]] }>()
const text = ref('')

function list() { return Array.isArray(props.modelValue) ? props.modelValue : [] }
function add(raw?: string) {
  const parts = (raw ?? text.value).split(/[,，、\n]/).map((s) => s.trim()).filter(Boolean)
  if (!parts.length) return
  const next = [...list()]
  parts.forEach((p) => { if (!next.includes(p)) next.push(p) })
  emit('update:modelValue', next)
  text.value = ''
}
function remove(i: number) {
  const next = [...list()]
  next.splice(i, 1)
  emit('update:modelValue', next)
}
function onKey(e: KeyboardEvent) {
  if (e.key === 'Enter' || e.key === ',' || e.key === '，') { e.preventDefault(); add() }
  else if (e.key === 'Backspace' && !text.value && list().length) remove(list().length - 1)
}
function onPaste(e: ClipboardEvent) {
  const t = e.clipboardData?.getData('text') || ''
  if (/[,，、\n]/.test(t)) { e.preventDefault(); add(t) }
}
</script>

<template>
  <div class="tags-input" :class="{ disabled }">
    <span v-for="(t, i) in list()" :key="t" class="tag tag-blue">
      {{ t }}<X v-if="!disabled" style="cursor: pointer" @click="remove(i)" />
    </span>
    <input v-model="text" :placeholder="list().length ? '' : placeholder" :disabled="disabled" @keydown="onKey" @blur="add()" @paste="onPaste" />
  </div>
</template>

<style scoped>
.tags-input {
  display: flex; flex-wrap: wrap; align-items: center; gap: 5px; min-height: calc(34px * var(--scale)); padding: 5px 9px;
  border-radius: var(--radius); border: 1px solid var(--border); background: var(--bg-input); transition: border-color .15s, box-shadow .15s;
}
.tags-input:focus-within { border-color: var(--primary); box-shadow: var(--ring); }
.tags-input.disabled { background: var(--bg-muted); }
.tags-input input { flex: 1; min-width: 90px; border: none; outline: none; background: transparent; font-size: var(--fs); height: 22px; }
.tags-input input::placeholder { color: var(--text-4); }
</style>
