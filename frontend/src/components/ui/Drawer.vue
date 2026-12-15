<script setup lang="ts">
import { onBeforeUnmount, watch } from 'vue'
import { X } from 'lucide-vue-next'

const props = withDefaults(defineProps<{ open: boolean; title?: string; subtitle?: string; width?: string }>(), { width: '480px' })
const emit = defineEmits<{ close: [] }>()

function onKey(e: KeyboardEvent) {
  if (e.key === 'Escape') emit('close')
}
watch(() => props.open, (v) => {
  if (v) document.addEventListener('keydown', onKey)
  else document.removeEventListener('keydown', onKey)
})
onBeforeUnmount(() => document.removeEventListener('keydown', onKey))
</script>

<template>
  <Teleport to="body">
    <Transition name="fade">
      <div v-if="open" class="drawer-mask" @mousedown.self="emit('close')">
        <aside class="drawer" role="dialog" aria-modal="true" :aria-label="title" :style="{ width }">
          <header class="drawer-head">
            <div style="min-width: 0; flex: 1">
              <div class="drawer-title">{{ title }}</div>
              <div v-if="subtitle" class="drawer-sub">{{ subtitle }}</div>
            </div>
            <slot name="head-extra" />
            <button class="icon-btn" title="关闭" @click="emit('close')"><X /></button>
          </header>
          <div class="drawer-body"><slot /></div>
          <footer v-if="$slots.footer" class="drawer-foot"><slot name="footer" /></footer>
        </aside>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.drawer-mask { position: fixed; inset: 0; z-index: 900; background: rgba(15, 18, 25, .35); display: flex; justify-content: flex-end; }
.drawer { max-width: 100vw; height: 100%; display: flex; flex-direction: column; background: var(--bg-elev); border-left: 1px solid var(--border); box-shadow: var(--shadow-lg); }
.drawer-head { display: flex; align-items: flex-start; gap: 10px; padding: 16px 18px 12px; border-bottom: 1px solid var(--divider); }
.drawer-title { font-size: calc(var(--fs) + 3px); font-weight: 650; }
.drawer-sub { font-size: calc(var(--fs) - 0.5px); color: var(--text-3); margin-top: 3px; }
.drawer-body { flex: 1; min-height: 0; overflow: auto; padding: 16px 18px; }
.drawer-foot { display: flex; justify-content: flex-end; gap: 8px; padding: 12px 18px; border-top: 1px solid var(--divider); }
</style>
