<script setup lang="ts">
/** 把这次会话整理成一张报表：选问题，选带不带明细表 / 回答与分析建议 / 总结报告；生成后跳到报表页继续调整。不调用模型 */
import { computed, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { LayoutDashboard, LoaderCircle } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Switch from '@/components/ui/Switch.vue'
import { chatApi, type ChatTurn } from '@/api/chat'
import { toast } from '@/components/ui/toast'

const props = defineProps<{ open: boolean; sessionId: string; sessionTitle: string; turns: ChatTurn[] }>()
const emit = defineEmits<{ close: [] }>()
const router = useRouter()

const MAX_TURNS = 30
const MAX_WIDGETS = 60

/** 能放进报表的回合：问数成功、不是闲聊 / 总结，并且有图表或明细表（和后端 ChatReportService.eligible 一致） */
const rows = computed(() => props.turns
  .filter((t) => t.status === 'success' && t.intent !== 'chat' && t.intent !== 'summary' && t.result)
  .map((t) => {
    const r: any = t.result || {}
    const charts = Array.isArray(r.charts) ? r.charts.length : 0
    const table = !!(r.table && Array.isArray(r.table.columns) && r.table.columns.length)
    const kpis = Array.isArray(r.kpis) ? r.kpis.length : 0
    const words = !!((t.answer || '').trim() || String(r.insight?.text || '').trim())
    return { id: t.id, q: String(r.rewritten || t.question || ''), charts, table, kpis, words }
  })
  .filter((x) => x.charts > 0 || x.table))
const hasSummary = computed(() => props.turns.some((t) => t.intent === 'summary' && t.status === 'success'))

const form = reactive({ title: '', withTables: true, withInsights: true, withSummary: true })
const picked = ref<Set<number>>(new Set())
const busy = ref(false)

watch(() => props.open, (v) => {
  if (!v) return
  form.title = (props.sessionTitle || '对话报表').slice(0, 120)
  form.withTables = true
  form.withInsights = true
  form.withSummary = true
  picked.value = new Set(rows.value.map((x) => x.id))
}, { immediate: true })

function toggle(id: number) {
  const s = new Set(picked.value)
  if (s.has(id)) s.delete(id)
  else s.add(id)
  picked.value = s
}
const allOn = computed(() => rows.value.length > 0 && rows.value.every((x) => picked.value.has(x.id)))
function setAll(on: boolean) {
  picked.value = new Set(on ? rows.value.map((x) => x.id) : [])
}

function parts(x: (typeof rows.value)[number]): string {
  return [
    x.charts ? `图表 ${x.charts}` : '',
    x.table ? (form.withTables ? '明细表' : '明细表（不带）') : '',
    x.kpis ? `关键数字 ${x.kpis}` : '',
  ].filter(Boolean).join(' · ')
}

/**
 * 预估排版（和后端的排版规则一致）：每个问题一个章节标题 + 关键数字 + 图表 + 明细表 + 回答与分析建议，开头的总结报告是章节 + 文字。
 * 显示的「组件」和报表页一样不算章节标题；上限按全部排版项算（后端也是这么限的）。
 */
const estimate = computed(() => {
  let sections = 0
  let items = 0
  if (hasSummary.value && form.withSummary) { sections++; items++ }
  for (const x of rows.value) {
    if (!picked.value.has(x.id)) continue
    const table = x.table && form.withTables
    if (!x.charts && !table) continue
    sections++
    items += (x.kpis ? 1 : 0) + x.charts + (table ? 1 : 0) + (form.withInsights && x.words ? 1 : 0)
  }
  return { sections, items, total: sections + items }
})
const pickedCount = computed(() => rows.value.filter((x) => picked.value.has(x.id)).length)
const problem = computed(() => {
  if (!form.title.trim()) return '请填写报表标题'
  if (!pickedCount.value) return '至少选一个问题'
  if (pickedCount.value > MAX_TURNS) return `一张报表最多放 ${MAX_TURNS} 个问题，请少选几个`
  return ''
})

async function submit() {
  if (problem.value || busy.value) return
  busy.value = true
  try {
    const res = await chatApi.toReport(props.sessionId, {
      title: form.title.trim(),
      turnIds: rows.value.filter((x) => picked.value.has(x.id)).map((x) => x.id),
      withTables: form.withTables,
      withInsights: form.withInsights,
      withSummary: hasSummary.value && form.withSummary,
    })
    toast.success(res.omitted
      ? `报表已生成；另有 ${res.omitted} 个问题因为组件超过 ${MAX_WIDGETS} 个没有放进来`
      : '报表已生成，可以继续调整布局后发布')
    emit('close')
    router.push('/reports/' + res.reportId)
  } catch {
    /* 错误已提示 */
  } finally {
    busy.value = false
  }
}
</script>

<template>
  <Modal :open="open" title="生成报表" subtitle="把这次会话里的图表、明细表和关键数字拼成一张报表，不调用模型。" width="600px" @close="emit('close')">
    <div class="field">
      <label for="cr-title">报表标题</label>
      <input id="cr-title" v-model="form.title" class="input" maxlength="120" placeholder="例如：客服工单周报" />
    </div>

    <div class="field">
      <div class="pick-head">
        <label>放进报表的问题</label>
        <span class="tiny muted">已选 {{ pickedCount }} / {{ rows.length }}</span>
        <span class="spacer" />
        <button type="button" class="btn btn-ghost btn-sm" :disabled="!rows.length" @click="setAll(!allOn)">{{ allOn ? '全不选' : '全选' }}</button>
      </div>
      <div v-if="rows.length" class="picks">
        <label v-for="x in rows" :key="x.id" class="pick" :class="{ on: picked.has(x.id) }">
          <input type="checkbox" :checked="picked.has(x.id)" @change="toggle(x.id)" />
          <span style="min-width: 0">
            <span class="pick-q">{{ x.q }}</span>
            <span class="pick-s">{{ parts(x) }}</span>
          </span>
        </label>
      </div>
      <div v-else class="empty-box">这次会话还没有带图表或明细表的问数结果。</div>
    </div>

    <div class="opts">
      <div class="opt-row">
        <div><div class="bold">带上明细表</div><div class="tiny muted">明细类的问题把查出来的表格放进报表。</div></div>
        <Switch v-model="form.withTables" label="带上明细表" />
      </div>
      <div class="opt-row">
        <div><div class="bold">带上回答和分析建议</div><div class="tiny muted">每个问题后面放一段文字：当时的回答和分析建议。</div></div>
        <Switch v-model="form.withInsights" label="带上回答和分析建议" />
      </div>
      <div v-if="hasSummary" class="opt-row">
        <div><div class="bold">把总结报告放在开头</div><div class="tiny muted">用这次会话里最近一次「总结报告」的内容。</div></div>
        <Switch v-model="form.withSummary" label="把总结报告放在开头" />
      </div>
    </div>

    <p class="hint" style="margin-top: 12px">
      报表里的图表和表格会先存进收藏夹的「对话报表」文件夹；生成的报表是草稿，可以继续调整布局再发布。预计 {{ estimate.items }} 个组件、{{ estimate.sections }} 个章节<template v-if="estimate.total > MAX_WIDGETS">，章节和组件合计超过 {{ MAX_WIDGETS }} 个，放不下的问题不会放进来</template>。
    </p>

    <template #footer>
      <span v-if="problem" class="small muted">{{ problem }}</span>
      <span class="spacer" />
      <button class="btn" @click="emit('close')">取消</button>
      <button class="btn btn-primary" :disabled="busy || !!problem" @click="submit">
        <LoaderCircle v-if="busy" class="spin" /><LayoutDashboard v-else /> 生成报表
      </button>
    </template>
  </Modal>
</template>

<style scoped>
.pick-head { display: flex; align-items: center; gap: 8px; margin-bottom: 6px; }
.pick-head label { margin: 0; }
.picks { max-height: 260px; overflow: auto; border: 1px solid var(--border); border-radius: var(--radius-md); }
.pick { display: flex; align-items: flex-start; gap: 10px; padding: 9px 12px; cursor: pointer; }
.pick + .pick { border-top: 1px solid var(--divider); }
.pick:hover { background: var(--bg-hover); }
.pick input { margin-top: 3px; flex-shrink: 0; accent-color: var(--primary); }
.pick-q { display: block; font-size: calc(var(--fs) - 0.5px); line-height: 1.5; overflow: hidden; text-overflow: ellipsis; display: -webkit-box; -webkit-line-clamp: 2; -webkit-box-orient: vertical; }
.pick-s { display: block; margin-top: 2px; font-size: calc(var(--fs) - 2px); color: var(--text-3); }
.opts { border: 1px solid var(--border); border-radius: var(--radius-md); }
.opt-row { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 10px 12px; }
.opt-row + .opt-row { border-top: 1px solid var(--divider); }
</style>
