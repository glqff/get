<script setup lang="ts">
/**
 * 本次查询的 SQL 翻译：每一步先给大白话解释，再给最终执行的 SQL（已经过 Harness 改写）。
 * 跨表问题会有多步（先查 A 表，再用结果去查 B 表），最后一条说明内存合并的方式。
 */
import { reactive } from 'vue'
import { ChevronRight, Combine as CombineIcon, Copy, ShieldCheck } from 'lucide-vue-next'
import { PURPOSE_LABEL, type Combine, type SqlStep } from '@/api/chat'
import { copyText, duration, thousands } from '@/utils/format'

const props = withDefaults(defineProps<{ steps: SqlStep[]; combine?: Combine | null; openSql?: boolean }>(), { openSql: false })
const shown = reactive<Record<string, boolean>>({})
function isOpen(id: string) {
  return shown[id] ?? props.openSql
}
function toggle(id: string) {
  shown[id] = !isOpen(id)
}
</script>

<template>
  <ol class="sql-steps">
    <li v-for="(s, i) in steps" :key="s.id" class="step">
      <div class="step-head">
        <span class="no">{{ i + 1 }}</span>
        <span class="title">{{ s.title || s.id }}</span>
        <span v-if="s.purpose" class="tag">{{ PURPOSE_LABEL[s.purpose] || s.purpose }}</span>
        <span class="spacer" />
        <span class="meta">{{ thousands(s.rows ?? 0) }} 行<template v-if="s.duration_ms != null"> · {{ duration(s.duration_ms) }}</template></span>
      </div>
      <p v-if="s.explain" class="explain">{{ s.explain }}</p>
      <div v-if="s.applied?.length" class="applied">
        <span v-for="a in s.applied" :key="a" class="tag tag-green" :title="'数据过滤 Harness 自动加上的约束'"><ShieldCheck /> {{ a }}</span>
      </div>
      <div class="sql-bar">
        <button class="link-btn" :aria-expanded="isOpen(s.id)" @click="toggle(s.id)">
          <ChevronRight class="chev" :class="{ open: isOpen(s.id) }" /> {{ isOpen(s.id) ? '收起 SQL' : '查看 SQL' }}
        </button>
        <span v-if="s.server" class="src mono">{{ s.server }}{{ s.database ? ' · ' + s.database : '' }}</span>
        <span class="spacer" />
        <button class="icon-btn sm" title="复制 SQL" @click="copyText(s.sql, 'SQL 已复制')"><Copy /></button>
      </div>
      <pre v-if="isOpen(s.id)" class="code-block sql">{{ s.sql }}</pre>
    </li>
    <li v-if="combine" class="step">
      <div class="step-head">
        <span class="no"><CombineIcon /></span>
        <span class="title">{{ combine.title || '合并结果' }}</span>
        <span class="tag">内存合并</span>
        <span class="spacer" />
        <span v-if="combine.rows != null" class="meta">{{ thousands(combine.rows) }} 行</span>
      </div>
      <p class="explain">{{ combine.explain || `把步骤 ${combine.left} 和 ${combine.right} 的结果在内存中合并` }}。跨表问题不做 JOIN，而是分段查询后合并。</p>
    </li>
    <li v-if="!steps.length" class="none">这一轮没有执行 SQL</li>
  </ol>
</template>

<style scoped>
.sql-steps { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 14px; }
.step { min-width: 0; }
.step-head { display: flex; align-items: center; gap: 8px; min-width: 0; }
.no { width: 20px; height: 20px; border-radius: 50%; background: var(--primary-soft); color: var(--primary-text); font-size: 11px; font-weight: 700; display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
.no svg { width: 11px; height: 11px; }
.title { font-weight: 600; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.meta { font-size: calc(var(--fs) - 1.5px); color: var(--text-4); white-space: nowrap; font-variant-numeric: tabular-nums; }
.explain { margin: 6px 0 0 28px; color: var(--text-2); line-height: 1.7; font-size: var(--fs); }
.applied { margin: 6px 0 0 28px; display: flex; flex-wrap: wrap; gap: 4px; }
.applied .tag { height: auto; min-height: 20px; padding: 2px 7px; white-space: normal; line-height: 1.4; font-weight: 500; }
.sql-bar { margin: 4px 0 0 28px; display: flex; align-items: center; gap: 10px; min-height: 24px; font-size: calc(var(--fs) - 1px); }
.chev { transition: transform .15s; }
.chev.open { transform: rotate(90deg); }
.src { color: var(--text-4); font-size: calc(var(--fs) - 2px); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }
.sql { margin: 6px 0 0 28px; max-height: 260px; white-space: pre; word-break: normal; }
.none { color: var(--text-4); font-size: calc(var(--fs) - 0.5px); }
</style>
