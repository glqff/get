<script setup lang="ts">
/**
 * 用户头像：有图片用图片，没有就用名字的第一个字。
 * 底色跟主题走：tone="brand"（默认）用品牌色；tone="nav" 用在导航栏里，和导航栏选中项、空间徽标同一组颜色。
 */
import { computed } from 'vue'

const props = withDefaults(defineProps<{ name?: string | null; avatar?: string | null; size?: number; showName?: boolean; sub?: string | null; tone?: 'brand' | 'nav' }>(), { size: 24, tone: 'brand' })
const initial = computed(() => (props.name || '?').trim().slice(0, 1).toUpperCase())
</script>

<template>
  <span class="ua">
    <img v-if="avatar" :src="avatar" class="ua-img" :style="{ width: size + 'px', height: size + 'px' }" alt="" />
    <span v-else class="ua-img" :class="'tone-' + tone" :style="{ width: size + 'px', height: size + 'px', fontSize: Math.round(size * 0.46) + 'px' }">{{ initial }}</span>
    <span v-if="showName" class="ua-text">
      <span class="ellipsis" style="font-weight: 500">{{ name || '-' }}</span>
      <span v-if="sub" class="tiny muted ellipsis">{{ sub }}</span>
    </span>
  </span>
</template>

<style scoped>
.ua { display: inline-flex; align-items: center; gap: 8px; min-width: 0; }
.ua-img { border-radius: 50%; display: inline-flex; align-items: center; justify-content: center; font-weight: 600; flex-shrink: 0; object-fit: cover; }
.ua-img.tone-brand { background: var(--primary); color: var(--on-primary); }
.ua-img.tone-nav { background: var(--side-active-bg); color: var(--side-active-text); }
.ua-text { display: flex; flex-direction: column; min-width: 0; line-height: 1.3; }
</style>
