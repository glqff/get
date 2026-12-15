<script setup lang="ts">
import { Inbox } from 'lucide-vue-next'

defineProps<{ title?: string; description?: string; icon?: any }>()
</script>

<template>
  <div class="empty">
    <div class="empty-icon"><component :is="icon || Inbox" /></div>
    <div class="empty-title">{{ title || '暂无数据' }}</div>
    <div v-if="description" class="small" style="max-width: 420px">{{ description }}</div>
    <div v-if="$slots.default" style="margin-top: 8px"><slot /></div>
  </div>
</template>
