<script setup lang="ts">
const props = defineProps<{ modelValue: boolean; disabled?: boolean; label?: string }>()
const emit = defineEmits<{ 'update:modelValue': [v: boolean]; change: [v: boolean] }>()
function toggle() {
  if (props.disabled) return
  emit('update:modelValue', !props.modelValue)
  emit('change', !props.modelValue)
}
</script>

<template>
  <button type="button" class="switch" :class="{ on: modelValue, disabled }" role="switch" :aria-checked="modelValue" :aria-label="label" :disabled="disabled" @click.stop="toggle">
    <span class="knob" />
  </button>
</template>

<style scoped>
.switch { position: relative; width: 34px; height: 20px; border-radius: 999px; border: none; background: var(--border-strong); cursor: pointer; transition: background .15s; flex-shrink: 0; padding: 0; }
.switch.on { background: var(--primary); }
.switch.disabled { opacity: .5; cursor: not-allowed; }
.switch:focus-visible { outline: none; box-shadow: var(--ring); }
.knob { position: absolute; top: 2px; left: 2px; width: 16px; height: 16px; border-radius: 50%; background: #fff; box-shadow: 0 1px 2px rgba(0, 0, 0, .25); transition: transform .15s; }
.switch.on .knob { transform: translateX(14px); }
</style>
