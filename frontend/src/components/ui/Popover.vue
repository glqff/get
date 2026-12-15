<script setup lang="ts">
import { nextTick, onBeforeUnmount, ref, watch } from 'vue'

const props = withDefaults(defineProps<{
  open: boolean
  anchor: HTMLElement | null
  matchWidth?: boolean
  minWidth?: number
  maxHeight?: number
  align?: 'start' | 'end'
}>(), { minWidth: 160, maxHeight: 340, align: 'start' })
const emit = defineEmits<{ close: [] }>()

const el = ref<HTMLElement | null>(null)
const style = ref<Record<string, string>>({})

function place() {
  const a = props.anchor
  if (!a) return
  const r = a.getBoundingClientRect()
  const width = Math.max(props.minWidth, props.matchWidth ? r.width : 0)
  const h = el.value?.offsetHeight || 0
  const below = window.innerHeight - r.bottom
  const up = below < Math.min(h, props.maxHeight) + 12 && r.top > below
  let left = props.align === 'end' ? r.right - Math.max(width, el.value?.offsetWidth || 0) : r.left
  left = Math.max(8, Math.min(left, window.innerWidth - Math.max(width, el.value?.offsetWidth || 0) - 8))
  style.value = {
    left: left + 'px',
    minWidth: width + 'px',
    maxHeight: props.maxHeight + 'px',
    ...(up ? { bottom: window.innerHeight - r.top + 4 + 'px' } : { top: r.bottom + 4 + 'px' }),
  }
}

function onDown(e: MouseEvent) {
  const t = e.target as Node
  if (el.value?.contains(t) || props.anchor?.contains(t)) return
  emit('close')
}
function onKey(e: KeyboardEvent) {
  if (e.key === 'Escape') emit('close')
}
function bind(on: boolean) {
  const fn = on ? 'addEventListener' : 'removeEventListener'
  document[fn]('mousedown', onDown as any, true)
  document[fn]('keydown', onKey as any)
  window[fn]('resize', place)
  window[fn]('scroll', place, true)
}
watch(() => props.open, async (v) => {
  bind(v)
  if (v) {
    place()
    await nextTick()
    place()
  }
})
onBeforeUnmount(() => bind(false))
</script>

<template>
  <Teleport to="body">
    <Transition name="pop">
      <div v-if="open" ref="el" class="popover" :style="style"><slot /></div>
    </Transition>
  </Teleport>
</template>

<style scoped>
.popover { position: fixed; z-index: 1500; overflow: auto; padding: 4px; background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-md); box-shadow: var(--shadow-md); }
</style>
