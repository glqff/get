<script lang="ts">
/** 打开中的弹窗按打开顺序叠放：后打开的在上面（比如弹窗里再弹确认框），Esc 只关最上面那个 */
const openStack: number[] = []
let seq = 0
</script>

<script setup lang="ts">
import { onBeforeUnmount, ref, watch } from 'vue'
import { X } from 'lucide-vue-next'

const props = withDefaults(defineProps<{
  open: boolean
  title?: string
  subtitle?: string
  width?: string
  /** 内容区不留内边距 */
  flush?: boolean
  /** 点击遮罩是否关闭 */
  maskClosable?: boolean
}>(), { width: '520px', maskClosable: true })
const emit = defineEmits<{ close: [] }>()
const panel = ref<HTMLElement | null>(null)
const id = ++seq
const z = ref(1000)

function onKey(e: KeyboardEvent) {
  if (e.key !== 'Escape' || openStack[openStack.length - 1] !== id) return
  e.stopPropagation()
  emit('close')
}
function leave() {
  const i = openStack.indexOf(id)
  if (i >= 0) openStack.splice(i, 1)
  document.removeEventListener('keydown', onKey)
}
watch(() => props.open, (v) => {
  if (v) {
    leave()
    openStack.push(id)
    z.value = 1000 + openStack.length
    document.addEventListener('keydown', onKey)
    requestAnimationFrame(() => panel.value?.focus())
  } else leave()
}, { immediate: true })
onBeforeUnmount(leave)
</script>

<template>
  <Teleport to="body">
    <Transition name="fade">
      <div v-if="open" class="modal-mask" :style="{ zIndex: z }" @mousedown.self="maskClosable && emit('close')">
        <div ref="panel" class="modal" role="dialog" aria-modal="true" :aria-label="title" tabindex="-1" :style="{ width }">
          <header class="modal-head">
            <div style="min-width: 0; flex: 1">
              <div class="modal-title">{{ title }}</div>
              <div v-if="subtitle" class="modal-sub">{{ subtitle }}</div>
            </div>
            <slot name="head-extra" />
            <button class="icon-btn" title="关闭" @click="emit('close')"><X /></button>
          </header>
          <div class="modal-body" :class="{ flush }"><slot /></div>
          <footer v-if="$slots.footer" class="modal-foot"><slot name="footer" /></footer>
        </div>
      </div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.modal-mask { position: fixed; inset: 0; z-index: 1000; background: rgba(15, 18, 25, .45); display: flex; align-items: center; justify-content: center; padding: 24px; }
.modal { max-width: 100%; max-height: 100%; display: flex; flex-direction: column; background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-lg); box-shadow: var(--shadow-lg); outline: none; }
.modal-head { display: flex; align-items: flex-start; gap: 10px; padding: 16px 18px 12px; border-bottom: 1px solid var(--divider); }
.modal-title { font-size: calc(var(--fs) + 3px); font-weight: 650; }
.modal-sub { font-size: calc(var(--fs) - 0.5px); color: var(--text-3); margin-top: 3px; }
.modal-body { padding: 16px 18px; overflow: auto; flex: 1; min-height: 0; }
.modal-body.flush { padding: 0; }
.modal-foot { display: flex; justify-content: flex-end; gap: 8px; padding: 12px 18px; border-top: 1px solid var(--divider); }
</style>
