<script setup lang="ts">
/**
 * 推送卡片预览：上面按卡片内容画出效果（标题条、摘要、表格、带阈值线的图表），
 * 下面可以切到「实际消息体」看发给飞书 / 企业微信 / 钉钉的原始内容（企业微信、钉钉附图表图片）。
 */
import { computed, ref } from 'vue'
import { ExternalLink } from 'lucide-vue-next'
import MarkdownView from '@/components/ui/MarkdownView.vue'
import ChartView from '@/components/chart/ChartView.vue'
import { CHANNEL_LABEL, type Card, type CardColumn, type Preview } from '@/api/metricOps'
import { copyText } from '@/utils/format'

const props = defineProps<{ card: Card; render?: Preview['render'] | null; channelName?: string }>()

const view = ref<'card' | 'payload'>('card')
const TAG: Record<string, string> = { red: 'tag-red', green: 'tag-green', orange: 'tag-orange', blue: 'tag-blue' }

function fmt(col: CardColumn, v: any): string {
  if (v === null || v === undefined || v === '') return '—'
  if (col.type === 'number' && typeof v === 'number') {
    const p = col.precision ?? (Number.isInteger(v) ? 0 : 2)
    return v.toLocaleString('zh-CN', { minimumFractionDigits: p, maximumFractionDigits: p })
  }
  return String(v)
}

const chart = computed(() => {
  const c = props.card.chart
  if (!c || !c.categories?.length || !c.series?.length) return null
  return { type: c.type, title: c.title, unit: c.unit, categories: c.categories, series: c.series, threshold: c.threshold ?? null, threshold_label: c.threshold_label }
})
const payloadText = computed(() => JSON.stringify(props.render?.payload ?? null, null, 2))
</script>

<template>
  <div class="cp">
    <div v-if="render" class="segmented cp-switch">
      <button :class="{ active: view === 'card' }" @click="view = 'card'">卡片效果</button>
      <button :class="{ active: view === 'payload' }" @click="view = 'payload'">实际消息体（{{ CHANNEL_LABEL[render.type] || render.type }}）</button>
    </div>

    <div v-show="view === 'card'" class="cp-card" :class="'lv-' + card.level">
      <div class="cp-head">{{ card.title }}</div>
      <div class="cp-body">
        <MarkdownView v-if="card.summary" :source="card.summary" compact class="cp-summary" />
        <div v-for="(t, i) in card.tables || []" :key="i" class="cp-table">
          <div v-if="t.title" class="cp-sub">{{ t.title }}</div>
          <div class="cp-scroll">
            <table class="table">
              <thead>
                <tr><th v-for="c in t.columns" :key="c.key" :class="{ num: c.type === 'number' }">{{ c.label }}</th></tr>
              </thead>
              <tbody>
                <tr v-for="(r, j) in t.rows" :key="j">
                  <td v-for="c in t.columns" :key="c.key" :class="{ num: c.type === 'number' }">
                    <span v-if="c.type === 'tag'" class="tag" :class="TAG[r[c.key]?.color] || ''">{{ r[c.key]?.text || '—' }}</span>
                    <template v-else>{{ fmt(c, r[c.key]) }}</template>
                  </td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>
        <div v-if="chart" class="cp-chart">
          <div class="cp-sub">{{ chart.title }}<span v-if="chart.unit" class="faint">（{{ chart.unit }}）</span></div>
          <ChartView :chart="chart" :height="240" />
        </div>
        <a v-if="card.link" class="btn btn-sm cp-link" :href="card.link" target="_blank" rel="noopener"><ExternalLink /> 在 GET 中查看</a>
        <div v-if="card.footer" class="cp-foot">{{ card.footer }}</div>
      </div>
    </div>

    <div v-if="render" v-show="view === 'payload'" class="cp-payload">
      <div v-if="render.image_note" class="notice notice-warn" style="margin-bottom: 10px">{{ render.image_note }}</div>
      <div class="row" style="margin-bottom: 6px">
        <span class="label">发给{{ channelName || CHANNEL_LABEL[render.type] || '通道' }}的内容</span>
        <span class="spacer" />
        <button class="btn btn-sm btn-ghost" @click="copyText(payloadText)">复制</button>
      </div>
      <pre class="code-block cp-code">{{ payloadText }}</pre>
      <template v-if="render.image">
        <div class="label" style="margin: 12px 0 6px">随消息发送的图表图片</div>
        <img class="cp-img" :src="render.image" alt="推送卡片里的图表图片" />
      </template>
    </div>
  </div>
</template>

<style scoped>
.cp-switch { margin-bottom: 12px; }
.cp-card { border: 1px solid var(--border); border-radius: var(--radius-lg); overflow: hidden; background: var(--bg-elev); }
/* 标题条：淡底 + 同色深字（橙色、绿色上压白字对比度不够） */
.cp-head { padding: 10px 14px; font-weight: 650; color: var(--primary-text); background: var(--primary-soft); border-bottom: 1px solid var(--border); }
.lv-alert .cp-head { background: var(--red-soft); color: var(--red-text); }
.lv-warn .cp-head { background: var(--orange-soft); color: var(--orange-text); }
.lv-ok .cp-head { background: var(--green-soft); color: var(--green-text); }
.cp-body { padding: 12px 14px 14px; display: flex; flex-direction: column; gap: 12px; }
.cp-summary :deep(p) { margin: 0 0 4px; }
.cp-sub { font-weight: 600; margin-bottom: 6px; font-size: calc(var(--fs) - 0.5px); }
.cp-scroll { max-height: 320px; overflow: auto; border: 1px solid var(--border); border-radius: var(--radius-md); }
.cp-scroll .table { margin: 0; }
.cp-link { align-self: flex-start; }
.cp-foot { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.cp-code { max-height: 360px; margin: 0; }
.cp-img { max-width: 100%; border: 1px solid var(--border); border-radius: var(--radius-md); background: #fff; }
</style>
