<script setup lang="ts">
/**
 * 报表的筛选栏：每个筛选器一个按钮，显示「名称：当前值」；点开改值，「确定」后绑定的组件按新值筛选。
 * 看报表的人改的值只影响自己、不保存，「恢复默认」回到作者设的默认值。
 * 搭建时每个筛选器旁边多一个设置按钮，弹层里能「设为默认值」，末尾可以新建筛选器。
 */
import { computed, ref } from 'vue'
import { AlertTriangle, ChevronDown, ListFilter, Plus, RotateCcw, Settings2 } from 'lucide-vue-next'
import Popover from '@/components/ui/Popover.vue'
import FilterValueEditor from './FilterValueEditor.vue'
import { filterValueText, normFilterValue, rfilterTypeLabel, type ReportFilter, type RFilterValue } from '@/api/report'

const props = defineProps<{
  filters: ReportFilter[]
  valueOf: (f: ReportFilter) => RFilterValue | null
  /** 文本筛选器的候选值 */
  candidates: (f: ReportFilter) => string[]
  /** 每个筛选器实际绑定的组件数（去掉已经移除的组件） */
  counts: Record<string, number>
  editing?: boolean
  /** 有筛选器的值和默认值不一样 */
  changed?: boolean
}>()
const emit = defineEmits<{
  apply: [id: string, v: RFilterValue | null]
  reset: []
  edit: [id: string]
  create: []
  setDefault: [id: string, v: RFilterValue | null]
}>()

const openId = ref('')
const anchor = ref<HTMLElement | null>(null)
const draft = ref<any>(null)
const cur = computed(() => props.filters.find((f) => f.id === openId.value) || null)
const cands = computed(() => (cur.value && cur.value.type === 'text' ? props.candidates(cur.value) : []))
const normalized = computed(() => (cur.value ? normFilterValue(cur.value.type, draft.value) : null))
/** 填了东西但不完整（例如数值不是数字）：「确定」会当成「全部」，先提示 */
const incomplete = computed(() => !!draft.value && !normalized.value)

function open(f: ReportFilter, e: MouseEvent) {
  if (openId.value === f.id) {
    openId.value = ''
    return
  }
  anchor.value = e.currentTarget as HTMLElement
  draft.value = JSON.parse(JSON.stringify(props.valueOf(f)))
  openId.value = f.id
}
function close() {
  openId.value = ''
}
function apply() {
  if (!cur.value) return
  emit('apply', cur.value.id, normalized.value)
  close()
}
function clear() {
  if (!cur.value) return
  emit('apply', cur.value.id, null)
  close()
}
function setDefault() {
  if (!cur.value) return
  emit('setDefault', cur.value.id, normalized.value)
  close()
}
/** 在数值、文字、日期框里按回车 = 确定（文本筛选的搜索框回车是添加值，它自己会拦下；输入法选字的回车不算） */
function onEnter(e: KeyboardEvent) {
  if (e.defaultPrevented || e.isComposing || e.keyCode === 229) return
  const t = e.target as HTMLElement | null
  if (!t || t.tagName !== 'INPUT' || (t as HTMLInputElement).type === 'checkbox' || (t as HTMLInputElement).type === 'radio') return
  e.preventDefault()
  apply()
}
const isSet = (f: ReportFilter) => !!props.valueOf(f)
</script>

<template>
  <div class="fb" role="group" aria-label="报表筛选器">
    <span class="fb-label"><ListFilter /> 筛选</span>
    <span v-for="f in filters" :key="f.id" class="fb-item">
      <button
        type="button" class="fb-pill" :class="{ set: isSet(f), open: openId === f.id }" :aria-expanded="openId === f.id" aria-haspopup="dialog"
        :aria-label="`筛选器「${f.title}」：${filterValueText(f.type, valueOf(f))}`"
        :title="`${rfilterTypeLabel(f.type)}筛选器，绑定了 ${counts[f.id] || 0} 个组件`" @click="open(f, $event)"
      >
        <span class="fb-name">{{ f.title }}</span>
        <span class="fb-val ellipsis">{{ filterValueText(f.type, valueOf(f)) }}</span>
        <ChevronDown class="fb-caret" />
      </button>
      <span v-if="editing && !counts[f.id]" class="fb-warn no-print" title="没有绑定组件：点旁边的设置按钮勾选要筛的组件"><AlertTriangle /></span>
      <button v-if="editing" type="button" class="icon-btn sm no-print" :title="`设置筛选器「${f.title}」`" :aria-label="`设置筛选器「${f.title}」`" @click="emit('edit', f.id)">
        <Settings2 />
      </button>
    </span>
    <button v-if="changed" type="button" class="link-btn small no-print" title="把各筛选器恢复成作者设的默认值" @click="emit('reset')"><RotateCcw /> 恢复默认</button>
    <button v-if="editing" type="button" class="fb-add no-print" @click="emit('create')"><Plus /> 创建筛选器</button>

    <Popover :open="!!cur" :anchor="anchor" :min-width="340" :max-height="560" @close="close">
      <div v-if="cur" class="fb-pop" role="dialog" :aria-label="`筛选：${cur.title}`" @keydown.enter="onEnter">
        <div class="fb-pop-head">
          <b class="ellipsis">{{ cur.title }}</b>
          <span class="tag">{{ rfilterTypeLabel(cur.type) }}</span>
          <span class="tiny muted nowrap">绑定 {{ counts[cur.id] || 0 }} 个组件</span>
        </div>
        <FilterValueEditor :key="cur.id" v-model="draft" :type="cur.type" :candidates="cands" />
        <p v-if="incomplete" class="fb-pop-warn">还没填完整，现在点「确定」等于不筛选（看全部）</p>
        <p v-if="!editing" class="tiny muted fb-pop-note">只影响你自己看到的数据，不会改动报表。</p>
        <div class="fb-pop-foot">
          <button type="button" class="link-btn small" @click="clear">清除（看全部）</button>
          <span style="flex: 1" />
          <button v-if="editing" type="button" class="btn btn-sm" title="打开报表时默认按这个值筛选" @click="setDefault">设为默认值</button>
          <button type="button" class="btn btn-sm" @click="close">取消</button>
          <button type="button" class="btn btn-sm btn-primary" @click="apply">确定</button>
        </div>
      </div>
    </Popover>
  </div>
</template>

<style scoped>
.fb { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; min-width: 0; }
.fb-label { display: inline-flex; align-items: center; gap: 4px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.fb-label svg { width: 14px; height: 14px; }
.fb-item { display: inline-flex; align-items: center; gap: 2px; min-width: 0; max-width: 100%; }
.fb-pill { display: inline-flex; align-items: center; gap: 6px; min-width: 0; max-width: 360px; height: 30px; padding: 0 10px; border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-elev); color: var(--text); font-size: calc(var(--fs) - 1px); cursor: pointer; }
.fb-pill:hover { border-color: var(--border-strong); }
.fb-pill:focus-visible { outline: none; box-shadow: var(--ring); }
.fb-pill.open { border-color: var(--primary); box-shadow: var(--ring); }
.fb-pill.set { border-color: var(--primary); background: var(--primary-soft); }
.fb-name { color: var(--text-3); flex-shrink: 0; }
.fb-name::after { content: "："; }
.fb-val { font-weight: 600; min-width: 0; }
.fb-pill.set .fb-val { color: var(--primary-text); }
.fb-caret { width: 13px; height: 13px; opacity: .6; flex-shrink: 0; }
.fb-warn { display: inline-flex; color: var(--orange-text); }
.fb-warn svg { width: 14px; height: 14px; }
.fb-add { display: inline-flex; align-items: center; gap: 4px; height: 30px; padding: 0 10px; border: 1px dashed var(--border-strong); border-radius: var(--radius); background: transparent; color: var(--text-2); font-size: calc(var(--fs) - 1px); cursor: pointer; }
.fb-add:hover { border-color: var(--primary); color: var(--primary-text); }
.fb-add svg { width: 14px; height: 14px; }
.fb-pop { display: flex; flex-direction: column; gap: 10px; padding: 10px 12px 12px; width: 360px; max-width: 88vw; }
.fb-pop-head { display: flex; align-items: center; gap: 8px; min-width: 0; }
.fb-pop-head b { min-width: 0; }
.fb-pop-warn { margin: 0; font-size: calc(var(--fs) - 1.5px); color: var(--orange-text, var(--text-3)); }
.fb-pop-note { margin: 0; }
.fb-pop-foot { display: flex; align-items: center; gap: 6px; flex-wrap: wrap; padding-top: 8px; border-top: 1px solid var(--divider); }
@media print {
  .fb-caret { display: none; }
}
</style>
