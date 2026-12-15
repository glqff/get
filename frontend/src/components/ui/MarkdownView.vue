<script setup lang="ts">
import { computed } from 'vue'
import { marked } from 'marked'
import DOMPurify from 'dompurify'

const props = defineProps<{ source?: string | null; compact?: boolean }>()
// 模型输出与知识库内容都是不可信文本：先 marked 再 DOMPurify，禁止脚本与事件属性
const html = computed(() => DOMPurify.sanitize(marked.parse(props.source || '', { async: false, breaks: true, gfm: true }) as string))
</script>

<template>
  <div class="md" :class="{ compact }" v-html="html" />
</template>
