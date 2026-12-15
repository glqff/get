<script setup lang="ts">
/**
 * 报表设置：搭建时没选中组件，右侧显示这一块。
 *   - 筛选器：报表顶部的筛选栏，列出已有的（类型、绑定了几个组件、默认值），可以新建、修改、删除；
 *   - Tab 页：启用 / 关闭、改名、调顺序、删除（页里的组件移到相邻的页）、样式、每一页的筛选；
 *   - 报表层级目录：显示开关、当前页的章节列表（点一下选中那个章节）、加一级章节 / 二级小节。
 * 改动都先放在搭建的工作副本里，点「完成」才保存；可以撤销。
 */
import { computed } from 'vue'
import { ArrowLeft, ArrowRight, ListFilter, ListTree, PanelTop, Pencil, Plus, Trash2 } from 'lucide-vue-next'
import Switch from '@/components/ui/Switch.vue'
import FilterEditor from './FilterEditor.vue'
import { TAB_STYLES, filterValueText, rfilterTypeLabel, type DataField, type FilterCond, type ReportConfig } from '@/api/report'

const props = defineProps<{
  config: ReportConfig | null
  activeTab: string
  /** 每个 Tab 页里的组件数 */
  counts: Record<string, number>
  /** 当前页里各组件数据的字段（并集），给这一页的筛选用 */
  fields: DataField[]
  /** 当前页的章节 */
  sections: { id: string; no: string; title: string; level: 1 | 2 }[]
  /** 每个筛选器实际绑定的组件数 */
  filterCounts: Record<string, number>
}>()
const emit = defineEmits<{
  'update:config': [c: ReportConfig]
  'update:activeTab': [id: string]
  enableTabs: []
  disableTabs: []
  addTab: []
  removeTab: [id: string]
  select: [id: string]
  addSection: [level: 1 | 2]
  createFilter: []
  editFilter: [id: string]
  removeFilter: [id: string]
}>()
const rfilters = computed(() => props.config?.filters || [])

const tabs = computed(() => (props.config?.tabs && props.config.tabs.length >= 2 ? props.config.tabs : []))
const cur = computed(() => tabs.value.find((t) => t.id === props.activeTab) || tabs.value[0] || null)
const tocShown = computed(() => props.config?.toc?.show !== false)

function patch(p: Partial<ReportConfig>) {
  emit('update:config', { ...(props.config || {}), ...p })
}
function rename(id: string, title: string) {
  patch({ tabs: tabs.value.map((t) => (t.id === id ? { ...t, title } : t)) })
}
function moveTab(i: number, d: number) {
  const j = i + d
  if (j < 0 || j >= tabs.value.length) return
  const arr = [...tabs.value]
  const t = arr[i]
  arr[i] = arr[j]
  arr[j] = t
  patch({ tabs: arr })
}
function setFilters(list: FilterCond[]) {
  const id = cur.value?.id
  if (!id) return
  patch({ tabs: tabs.value.map((t) => (t.id === id ? { ...t, filters: list } : t)) })
}
</script>

<template>
  <aside class="rsp" aria-label="报表设置">
    <header class="rsp-head">
      <span class="bold">报表设置</span>
      <span class="tiny muted">点选一个组件，可以改它的展示方式</span>
    </header>
    <div class="rsp-body">
      <!-- 筛选器 -->
      <section>
        <h4><ListFilter /> 筛选器</h4>
        <p v-if="!rfilters.length" class="hint">在报表顶部放日期、数值或文本筛选器，绑定要跟着筛的图表（可多选，也可只选几个），查看的人改一次值，这些图表一起变。</p>
        <div v-else class="rf-list" role="list">
          <div v-for="f in rfilters" :key="f.id" class="rf-row" role="listitem">
            <button type="button" class="rf-main" :title="`设置筛选器「${f.title}」`" @click="emit('editFilter', f.id)">
              <span class="rf-top"><span class="ellipsis bold">{{ f.title || '未命名' }}</span><span class="tag">{{ rfilterTypeLabel(f.type) }}</span></span>
              <span class="tiny muted ellipsis">
                <template v-if="filterCounts[f.id]">绑定 {{ filterCounts[f.id] }} 个组件</template><span v-else class="warn-text">还没绑定组件</span>
                · 默认 {{ filterValueText(f.type, f.def) }}
              </span>
            </button>
            <button class="icon-btn sm" title="设置" :aria-label="`设置筛选器「${f.title}」`" @click="emit('editFilter', f.id)"><Pencil /></button>
            <button class="icon-btn sm danger" title="删除" :aria-label="`删除筛选器「${f.title}」`" @click="emit('removeFilter', f.id)"><Trash2 /></button>
          </div>
        </div>
        <button class="btn btn-sm" :style="rfilters.length ? 'margin-top: 8px' : ''" @click="emit('createFilter')"><Plus /> 创建筛选器</button>
      </section>

      <!-- Tab 页 -->
      <section>
        <h4><PanelTop /> Tab 页</h4>
        <template v-if="!tabs.length">
          <p class="hint">把内容分到多个 Tab 页里，报表更短、更好找；每一页可以有自己的筛选。</p>
          <button class="btn btn-sm" @click="emit('enableTabs')"><Plus /> 启用 Tab 页</button>
        </template>
        <template v-else>
          <div class="tab-list" role="list">
            <div
              v-for="(t, i) in tabs" :key="t.id" class="tab-row" :class="{ active: t.id === cur?.id }" role="listitem"
              @click="emit('update:activeTab', t.id)"
            >
              <input
                class="input input-sm" :value="t.title" maxlength="30" placeholder="Tab 名称" :aria-label="`第 ${i + 1} 个 Tab 页的名称`"
                @input="rename(t.id, ($event.target as HTMLInputElement).value)" @focus="emit('update:activeTab', t.id)"
              />
              <span class="tiny faint nowrap" :title="`这一页有 ${counts[t.id] || 0} 个组件`">{{ counts[t.id] || 0 }}</span>
              <button class="icon-btn sm" title="往前挪" aria-label="往前挪" :disabled="i === 0" @click.stop="moveTab(i, -1)"><ArrowLeft /></button>
              <button class="icon-btn sm" title="往后挪" aria-label="往后挪" :disabled="i === tabs.length - 1" @click.stop="moveTab(i, 1)"><ArrowRight /></button>
              <button class="icon-btn sm danger" title="删除这个 Tab 页" aria-label="删除这个 Tab 页" @click.stop="emit('removeTab', t.id)"><Trash2 /></button>
            </div>
          </div>
          <button class="link-btn small" style="margin-top: 6px" @click="emit('addTab')"><Plus /> 新增 Tab 页</button>

          <div class="field" style="margin-top: 12px">
            <label>样式</label>
            <div class="chips" role="radiogroup" aria-label="Tab 样式">
              <button
                v-for="s in TAB_STYLES" :key="s.value" type="button" role="radio" :aria-checked="(config?.tabStyle || 'underline') === s.value"
                :class="{ active: (config?.tabStyle || 'underline') === s.value }" @click="patch({ tabStyle: s.value })"
              >{{ s.label }}</button>
            </div>
          </div>

          <div v-if="cur" class="field">
            <label>「{{ cur.title || '未命名' }}」这一页的筛选</label>
            <FilterEditor :model-value="cur.filters || []" :fields="fields" @update:model-value="setFilters" />
            <span class="hint">对这一页里含有该字段的组件生效。查看报表的人可以临时关掉某个条件，不影响别人。</span>
          </div>

          <button class="link-btn small" @click="emit('disableTabs')">关闭 Tab 页（合并成一页）</button>
        </template>
      </section>

      <!-- 报表层级目录 -->
      <section>
        <h4><ListTree /> 报表层级目录</h4>
        <p class="hint">在组件之间插入章节，查看报表时顶部会出现一条目录：点节点跳到对应章节，往下读时自动高亮读到的章节。</p>
        <template v-if="sections.length">
          <div class="cfg-row">
            <span>在报表顶部显示目录</span>
            <Switch :model-value="tocShown" label="在报表顶部显示目录" @update:model-value="(v: boolean) => patch({ toc: { show: v } })" />
          </div>
          <div class="sec-list">
            <button v-for="s in sections" :key="s.id" type="button" class="sec-row" :class="'l' + s.level" :title="'选中这个章节'" @click="emit('select', s.id)">
              <span class="tnum">{{ s.no }}</span><span class="ellipsis">{{ s.title || '未命名' }}</span>
            </button>
          </div>
        </template>
        <div class="row" style="gap: 6px">
          <button class="btn btn-sm" @click="emit('addSection', 1)"><Plus /> 一级章节</button>
          <button class="btn btn-sm" @click="emit('addSection', 2)"><Plus /> 二级小节</button>
        </div>
        <p class="hint" style="margin-top: 8px">新章节加在{{ tabs.length ? '当前页的' : '' }}最后，拖动左上角的把手放到要分段的位置；也可以先选中一个组件，再从「添加组件」里加，章节会紧跟在它后面。</p>
      </section>
    </div>
  </aside>
</template>

<style scoped>
.rsp { width: 316px; flex-shrink: 0; background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-lg); display: flex; flex-direction: column; min-height: 0; max-height: 100%; overflow: hidden; }
.rsp-head { display: flex; flex-direction: column; gap: 2px; padding: 10px 14px; border-bottom: 1px solid var(--divider); }
.rsp-body { overflow-y: auto; padding: 4px 14px 14px; min-height: 0; }
section { padding: 12px 0; border-bottom: 1px solid var(--divider); }
section:last-child { border-bottom: none; padding-bottom: 0; }
h4 { display: flex; align-items: center; gap: 6px; font-size: calc(var(--fs) - 1px); color: var(--text-3); font-weight: 600; margin-bottom: 8px; }
h4 svg { width: 14px; height: 14px; }
.hint { display: block; margin: 0 0 8px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); line-height: 1.6; }
.field { margin-bottom: 12px; }
.field > label { display: block; margin-bottom: 6px; font-size: calc(var(--fs) - 1px); font-weight: 500; }
.field .hint { margin-top: 6px; }
.cfg-row { display: flex; align-items: center; justify-content: space-between; margin-bottom: 10px; font-size: calc(var(--fs) - 1px); color: var(--text-2); }
.chips { display: flex; flex-wrap: wrap; gap: 6px; }
.chips button { border: 1px solid var(--border); background: var(--bg-elev); color: var(--text-2); border-radius: var(--radius-sm); height: 24px; padding: 0 9px; font-size: calc(var(--fs) - 1.5px); cursor: pointer; }
.chips button:hover { border-color: var(--border-strong); color: var(--text); }
.chips button.active { background: var(--primary-soft); border-color: transparent; color: var(--primary-text); font-weight: 600; }
.chips button:focus-visible { outline: none; box-shadow: var(--ring); }
.tab-list { display: flex; flex-direction: column; gap: 4px; }
.tab-row { display: flex; align-items: center; gap: 2px; padding: 4px; border: 1px solid transparent; border-radius: var(--radius); cursor: pointer; }
.tab-row:hover { background: var(--bg-hover); }
.tab-row.active { border-color: var(--primary); background: var(--primary-soft); }
.tab-row .input { flex: 1; min-width: 0; margin-right: 4px; }
.tab-row .tiny { min-width: 18px; text-align: center; font-variant-numeric: tabular-nums; }
.sec-list { display: flex; flex-direction: column; gap: 2px; margin-bottom: 10px; padding: 4px; border: 1px solid var(--border); border-radius: var(--radius); max-height: 220px; overflow: auto; }
.sec-row { display: flex; align-items: center; gap: 8px; min-width: 0; padding: 5px 8px; border: none; border-radius: var(--radius-sm); background: transparent; color: var(--text); text-align: left; cursor: pointer; font-size: calc(var(--fs) - 0.5px); }
.sec-row:hover { background: var(--bg-hover); }
.sec-row:focus-visible { outline: none; box-shadow: var(--ring); }
.sec-row .tnum { font-variant-numeric: tabular-nums; color: var(--primary-text); font-weight: 600; flex-shrink: 0; min-width: 22px; }
.sec-row.l2 { padding-left: 26px; color: var(--text-2); font-size: calc(var(--fs) - 1px); }
.rf-list { display: flex; flex-direction: column; gap: 4px; }
.rf-row { display: flex; align-items: center; gap: 2px; padding: 2px 2px 2px 0; border: 1px solid var(--border); border-radius: var(--radius); }
.rf-main { display: flex; flex-direction: column; gap: 2px; flex: 1; min-width: 0; padding: 6px 8px; border: none; background: transparent; text-align: left; color: var(--text); cursor: pointer; border-radius: var(--radius-sm); }
.rf-main:hover { background: var(--bg-hover); }
.rf-main:focus-visible { outline: none; box-shadow: var(--ring); }
.rf-top { display: flex; align-items: center; gap: 6px; min-width: 0; font-size: calc(var(--fs) - 0.5px); }
.warn-text { color: var(--orange-text); }
</style>
