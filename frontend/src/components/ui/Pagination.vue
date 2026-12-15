<script setup lang="ts">
import { computed } from 'vue'
import { ChevronLeft, ChevronRight } from 'lucide-vue-next'

const props = withDefaults(defineProps<{ page: number; size: number; total: number }>(), { page: 1, size: 20, total: 0 })
const emit = defineEmits<{ change: [page: number]; 'update:page': [page: number] }>()
const pages = computed(() => Math.max(1, Math.ceil(props.total / props.size)))
function go(p: number) {
  const n = Math.min(pages.value, Math.max(1, p))
  if (n === props.page) return
  emit('update:page', n)
  emit('change', n)
}
</script>

<template>
  <div class="table-foot">
    <span>共 {{ total }} 条</span>
    <div class="row">
      <button class="icon-btn bordered" :disabled="page <= 1" title="上一页" @click="go(page - 1)"><ChevronLeft /></button>
      <span class="small">{{ page }} / {{ pages }}</span>
      <button class="icon-btn bordered" :disabled="page >= pages" title="下一页" @click="go(page + 1)"><ChevronRight /></button>
    </div>
  </div>
</template>
