<script setup lang="ts">
/**
 * 按收藏类型渲染一个收藏的内容，收藏夹（compact 预览）与报表（完整）共用。
 * chart → ChartView；table → DataTable + CSV 下载；sql → 代码块 + 翻译；insight / summary → Markdown。
 */
import { computed, ref, watch } from 'vue'
import { Copy, Download } from 'lucide-vue-next'
import ChartView from '@/components/chart/ChartView.vue'
import { HTML_TYPES } from '@/components/chart/chartOptions'
import DataTable from '@/components/chart/DataTable.vue'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import { authedUrl } from '@/api/http'
import { copyText, thousands } from '@/utils/format'
import type { Favorite, FavoritePayload } from '@/api/favorite'

const props = withDefaults(defineProps<{
  favorite: Favorite
  /** 内容区高度（px） */
  height?: number
  /** 覆盖图表类型：line / bar / pie / pareto / table；报表里还有 trend / funnel / rank */
  chartType?: string
  /** 预览模式：不显示切换与操作，内容截断 */
  compact?: boolean
}>(), { height: 300, compact: false })
const emit = defineEmits<{ 'update:chartType': [t: string] }>()

const payload = computed<FavoritePayload>(() => (props.favorite?.payload || {}) as FavoritePayload)
const kind = computed(() => props.favorite?.itemType || payload.value.itemType)

function initialType(): string {
  return props.chartType || payload.value.chart_type || payload.value.chart?.type || 'line'
}
const type = ref(initialType())
watch(() => [props.chartType, props.favorite?.id, payload.value.chart_type], () => { type.value = initialType() })
function onType(t: string) {
  type.value = t
  emit('update:chartType', t)
}

const table = computed(() => payload.value.table)
const columns = computed(() => table.value?.columns || [])
const rows = computed(() => {
  const r = table.value?.rows || []
  return props.compact ? r.slice(0, 30) : r
})
const total = computed(() => Number(table.value?.total ?? table.value?.rows?.length ?? 0))
const loaded = computed(() => table.value?.rows?.length || 0)
const csvUrl = computed(() => {
  const id = table.value?.csv?.file_id
  return id ? authedUrl('/files/' + id + '/download') : ''
})
const steps = computed(() => payload.value.sql_steps || [])
/** 图表区高度：ECharts 至少 160px；趋势卡、漏斗、排行榜是 HTML，可以更矮 */
const chartHeight = computed(() => (props.compact ? props.height : Math.max(HTML_TYPES.has(type.value) ? 80 : 160, props.height - 36)))
</script>

<template>
  <div class="fav-content" :class="{ compact }">
    <!-- 图表 -->
    <template v-if="kind === 'chart'">
      <ChartView
        v-if="payload.chart" :chart="payload.chart" :type="type"
        :height="chartHeight" :switchable="!compact" @update:type="onType"
      />
      <div v-else class="empty-box">这条收藏里没有图表数据</div>
    </template>

    <!-- 明细表 -->
    <template v-else-if="kind === 'table'">
      <template v-if="table && columns.length">
        <DataTable :columns="columns" :rows="rows" :max-height="Math.max(120, height - 30)" />
        <div class="fc-foot">
          <span v-if="table.filtered_from">
            过滤后 {{ thousands(table.snapshot_rows || loaded) }} 行（快照里共 {{ thousands(table.filtered_from) }} 行）<template v-if="table.snapshot_rows && loaded < table.snapshot_rows">，这里显示前 {{ thousands(loaded) }} 行</template>
          </span>
          <span v-else>
            共 {{ thousands(total) }} 行<template v-if="table.snapshot_rows && loaded < table.snapshot_rows">，这里显示前 {{ thousands(loaded) }} 行</template>
            <template v-else-if="loaded < total">，这里保存了前 {{ thousands(loaded) }} 行</template>
          </span>
          <span class="spacer" />
          <a v-if="csvUrl && !compact" class="link-btn" :href="csvUrl" :download="table.csv?.name || ''"><Download /> 下载完整 CSV</a>
        </div>
      </template>
      <div v-else class="empty-box">这条收藏里没有表格数据</div>
    </template>

    <!-- SQL -->
    <template v-else-if="kind === 'sql'">
      <div class="fc-scroll" :style="{ maxHeight: height + 'px' }">
        <div v-for="s in steps" :key="s.id" class="sql-step">
          <div class="sql-head">
            <span class="bold ellipsis">{{ s.title || s.id }}</span>
            <span v-if="s.server" class="tag tag-mono">{{ s.server }}{{ s.database ? ' · ' + s.database : '' }}</span>
            <span class="spacer" />
            <button v-if="!compact" class="icon-btn sm" title="复制 SQL" @click="copyText(s.sql, 'SQL 已复制')"><Copy /></button>
          </div>
          <pre class="code-block">{{ s.sql }}</pre>
          <p v-if="s.explain && !compact" class="small muted sql-explain">{{ s.explain }}</p>
        </div>
        <div v-if="!steps.length" class="empty-box">这条收藏里没有 SQL</div>
      </div>
    </template>

    <!-- 分析建议 / 总结 -->
    <template v-else>
      <div class="fc-scroll text" :style="{ maxHeight: height + 'px' }">
        <MarkdownView v-if="payload.text" :source="payload.text" compact />
        <div v-else class="empty-box">这条收藏里没有文字内容</div>
      </div>
    </template>
  </div>
</template>

<style scoped>
.fav-content { min-width: 0; }
.fc-foot { display: flex; align-items: center; gap: 8px; margin-top: 6px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); min-height: 22px; }
.fc-scroll { overflow: auto; }
.compact .fc-scroll { overflow: hidden; position: relative; }
.compact .fc-scroll::after {
  content: ""; position: absolute; left: 0; right: 0; bottom: 0; height: 36px; pointer-events: none;
  background: linear-gradient(to bottom, transparent, var(--bg-elev));
}
.sql-step + .sql-step { margin-top: 12px; }
.sql-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; min-height: 22px; font-size: calc(var(--fs) - 0.5px); }
.sql-step .code-block { margin: 0; }
.sql-explain { margin-top: 6px; line-height: 1.7; }
</style>
