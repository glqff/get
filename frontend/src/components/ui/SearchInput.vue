<script setup lang="ts">
import { Search } from 'lucide-vue-next'

const props = withDefaults(defineProps<{ modelValue: string; placeholder?: string; width?: string }>(), { placeholder: '搜索', width: '220px' })
const emit = defineEmits<{ 'update:modelValue': [v: string]; search: [v: string] }>()
let timer: any = null
function onInput(e: Event) {
  const v = (e.target as HTMLInputElement).value
  emit('update:modelValue', v)
  clearTimeout(timer)
  timer = setTimeout(() => emit('search', v), 320)
}
function onEnter() {
  clearTimeout(timer)
  emit('search', props.modelValue)
}
</script>

<template>
  <div class="input-group" :style="{ width }">
    <Search />
    <input class="input" :value="modelValue" :placeholder="placeholder" :aria-label="placeholder" @input="onInput" @keydown.enter="onEnter" />
  </div>
</template>
