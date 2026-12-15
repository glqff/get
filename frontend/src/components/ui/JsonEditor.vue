<script setup lang="ts">
import { computed } from 'vue'
import { WandSparkles } from 'lucide-vue-next'

const props = withDefaults(defineProps<{ modelValue: string; rows?: number; placeholder?: string; disabled?: boolean }>(), { rows: 8 })
const emit = defineEmits<{ 'update:modelValue': [v: string] }>()

const error = computed(() => {
  const s = (props.modelValue || '').trim()
  if (!s) return ''
  try { JSON.parse(s); return '' } catch (e: any) { return e.message }
})
function format() {
  try { emit('update:modelValue', JSON.stringify(JSON.parse(props.modelValue), null, 2)) } catch { /* 保持原样 */ }
}
</script>

<template>
  <div class="json-editor">
    <textarea
      class="textarea mono" :rows="rows" :value="modelValue" :placeholder="placeholder" :disabled="disabled" spellcheck="false"
      @input="emit('update:modelValue', ($event.target as HTMLTextAreaElement).value)"
    />
    <div class="row" style="margin-top: 4px">
      <span v-if="error" class="tiny danger-text ellipsis" style="flex: 1">JSON 格式错误：{{ error }}</span>
      <span v-else class="spacer" />
      <button type="button" class="link-btn tiny" :disabled="!!error || disabled" @click="format"><WandSparkles /> 格式化</button>
    </div>
  </div>
</template>
