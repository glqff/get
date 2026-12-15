<script setup lang="ts">
/**
 * Agent 配置页顶部的问数链路图：知识与数据 → 问数主 Agent（含扩展 Agent 的两个审核环节）→ 输出 → 沉淀与迭代。
 * 只用主色铺底 + 白色节点两种颜色；悬停左侧的资源，高亮用到它的步骤。
 */
import { computed, ref } from 'vue'
import {
  Archive, ArrowDown, ArrowRight, BarChart3, Binary, BookOpen, Bot, Brain, Braces, CalendarClock, ChevronDown, ChevronUp,
  ClipboardCheck, Cpu, Database, FileText, Filter, Gauge, Lightbulb, ListPlus, LocateFixed, MessageCircleQuestion,
  MessagesSquare, Play, Plug, Plus, Repeat, Search, Send, ShieldCheck, Table2, Tags, Wrench,
} from 'lucide-vue-next'

interface FlowReviewer { id: string; name: string; role: string; maxRounds: number }
type Role = 'sql_review' | 'answer_review'

const props = defineProps<{
  /** 已启用的扩展 Agent */
  reviewers: FlowReviewer[]
  /** 能不能点空环节去添加 */
  canAdd: boolean
}>()
const emit = defineEmits<{ add: [role: Role]; focus: [id: string] }>()

const KEY = 'get.agentFlow'
const open = ref(localStorage.getItem(KEY) !== 'closed')
function toggle() {
  open.value = !open.value
  localStorage.setItem(KEY, open.value ? 'open' : 'closed')
}

/** 知识与数据：每个资源用在哪几步（和执行器里的实际调用一致） */
const RES = [
  { key: 'vector', label: '向量库', sub: 'Embedding · BGE', icon: Binary, uses: ['embedding', 'retrieve'],
    tip: '问题先转成向量，再到向量库里找相近的指标、数据表、Skill 和记忆。' },
  { key: 'memory', label: '用户记忆库 · 大模型记忆库', icon: Archive, uses: ['retrieve', 'plan', 'insight'],
    tip: '检索到的记忆写进生成 SQL 和分析建议的提示词。问数主 Agent 对两个记忆库都只读。' },
  { key: 'skill', label: 'Skill', icon: BookOpen, uses: ['retrieve', 'plan', 'insight'],
    tip: '分析方法：检索命中的 Skill 用在生成 SQL 和分析建议里。' },
  { key: 'data', label: '数据源 · 指标 · 物化视图', sub: '推荐 OLAP', icon: Database, uses: ['retrieve', 'metadata', 'query'],
    tip: '指标口径和表结构用来生成 SQL；查询下发到数据源，OLAP 引擎会自动命中指标的物化视图。' },
  { key: 'harness', label: '数据 Harness', icon: Filter, uses: ['harness', 'query'],
    tip: '先定好筛选条件和行级权限，执行前再校验、改写 SQL，结果里的敏感字段打码。' },
  { key: 'provider', label: '模型 Provider', icon: Cpu, uses: ['intent', 'plan', 'insight', 'sql_review', 'answer_review'],
    tip: '意图识别、生成 SQL、分析建议和审核 Agent 都要调用模型；每个 Agent 可以单独选模型。' },
  { key: 'mcp', label: 'MCP / CLI', icon: Plug, uses: ['metadata', 'query'],
    tip: '读表结构、执行查询都通过数据源的 MCP 服务。CLI 工具在「数据源 · MCP」里单独管理，不参与问数。' },
]
const hover = ref<string | null>(null)
const hoverRes = computed(() => RES.find((r) => r.key === hover.value) || null)
const hl = (k: string) => !!hoverRes.value && hoverRes.value.uses.includes(k)
const dim = (k: string) => !!hoverRes.value && !hoverRes.value.uses.includes(k)

interface Step { key: string; n?: number; label: string; sub: string; icon: any }
const ROW1: Step[] = [
  { key: 'ask', label: '用户提问', sub: '平台 · 飞书群', icon: MessageCircleQuestion },
  { key: 'embedding', n: 1, label: '向量化', sub: '问题转成向量', icon: Binary },
  { key: 'retrieve', n: 2, label: '检索知识', sub: '指标 · 表 · Skill · 记忆', icon: Search },
  { key: 'intent', n: 3, label: '意图识别', sub: '改写问题 · 抽取条件', icon: LocateFixed },
  { key: 'metadata', n: 4, label: '指标元数据', sub: '口径 · 表结构', icon: Gauge },
  { key: 'harness', n: 5, label: '数据 Harness', sub: '筛选 · 权限 · 规则', icon: Filter },
]
type Cell = Step | { slot: Role }
const ROW2: Cell[] = [
  { key: 'plan', n: 6, label: '生成 SQL', sub: '查询计划 · 分段查询', icon: Braces },
  { slot: 'sql_review' },
  { key: 'query', n: 7, label: '执行查询', sub: '校验、改写后下发', icon: Play },
  { key: 'render', n: 8, label: '整理图表', sub: '图表 · 表格 · 关键数字', icon: BarChart3 },
  { key: 'insight', n: 9, label: '分析建议', sub: '回答 · 建议 · 猜你想问', icon: Lightbulb },
  { slot: 'answer_review' },
]
const SLOT: Record<Role, { label: string; back: number }> = {
  sql_review: { label: 'SQL 审核', back: 6 },
  answer_review: { label: '回答审核', back: 9 },
}
const byRole = computed(() => {
  const m: Record<Role, FlowReviewer[]> = { sql_review: [], answer_review: [] }
  props.reviewers.forEach((r) => { if (r.role === 'sql_review' || r.role === 'answer_review') m[r.role].push(r) })
  return m
})
const isSlot = (c: Cell): c is { slot: Role } => 'slot' in c
function rvSub(r: FlowReviewer, role: Role): string {
  const n = Number(r.maxRounds) || 0
  return n > 0 ? `不通过 → 打回 ${SLOT[role].back} 重写 · 最多 ${n} 次` : '只提示，不打回'
}
</script>

<template>
  <div class="card flow">
    <div class="flow-head">
      <div style="min-width: 0">
        <div class="flow-title">问数链路</div>
        <div class="tiny muted">一个问题从提出到出结果，经过哪些 Agent 和环节。扩展 Agent 挂在两个审核环节上。</div>
      </div>
      <span class="spacer" />
      <div v-if="open" class="legend">
        <span class="lg"><span class="sw"><i class="s-step" /></span>问数主 Agent 的步骤</span>
        <span class="lg"><span class="sw"><i class="s-rv" /></span>扩展 Agent（审核）</span>
        <span class="lg"><span class="sw"><i class="s-ghost" /></span>可以挂审核 Agent 的环节</span>
      </div>
      <button class="btn btn-ghost btn-sm" :aria-expanded="open" @click="toggle">
        <ChevronUp v-if="open" /><ChevronDown v-else /> {{ open ? '收起' : '展开' }}
      </button>
    </div>

    <div v-show="open" class="flow-body">
      <!-- 知识与数据 -->
      <section class="lane">
        <div class="lane-label"><Database /> 知识与数据</div>
        <div class="res-list" @mouseleave="hover = null">
          <span
            v-for="r in RES" :key="r.key" class="res" :class="{ on: hover === r.key }" tabindex="0"
            @mouseenter="hover = r.key" @focus="hover = r.key" @blur="hover = null"
          >
            <component :is="r.icon" />{{ r.label }}<small v-if="r.sub">{{ r.sub }}</small>
          </span>
          <div class="res-tip">{{ hoverRes ? hoverRes.tip : '把鼠标放到一个资源上，看它用在问数的哪几步。' }}</div>
        </div>
      </section>
      <div class="lane-gap"><ArrowDown /> 提供知识、数据和模型</div>

      <!-- 问数主 Agent：主色铺底 -->
      <section class="lane">
        <div class="lane-label"><Bot /> 问数主 Agent</div>
        <div class="band">
          <div class="row6">
            <template v-for="(s, i) in ROW1" :key="s.key">
              <div class="node" :class="{ hl: hl(s.key), dim: dim(s.key) }">
                <i v-if="s.n" class="num">{{ s.n }}</i><span v-else class="num ico"><component :is="s.icon" /></span>
                <div style="min-width: 0">
                  <div class="node-t">{{ s.label }}</div>
                  <div class="node-s">{{ s.sub }}</div>
                </div>
              </div>
              <span v-if="i < ROW1.length - 1" class="arr"><ArrowRight /></span>
            </template>
          </div>
          <div class="turn" aria-hidden="true"><span class="turn-a" /><span class="turn-b" /><span class="turn-down"><ArrowDown /></span></div>
          <div class="row6">
            <template v-for="(c, i) in ROW2" :key="isSlot(c) ? c.slot : c.key">
              <div v-if="isSlot(c)" class="slot" :class="{ dim: dim(c.slot) }">
                <template v-if="byRole[c.slot].length">
                  <button
                    v-for="r in byRole[c.slot].slice(0, 2)" :key="r.id" type="button" class="rv" :class="{ hl: hl(c.slot) }"
                    :title="`「${r.name}」· ${SLOT[c.slot].label}，点击查看配置`" @click="emit('focus', r.id)"
                  >
                    <ShieldCheck />
                    <span style="min-width: 0">
                      <span class="rv-t">{{ r.name }}</span>
                      <span class="rv-s">{{ rvSub(r, c.slot) }}</span>
                    </span>
                  </button>
                  <span v-if="byRole[c.slot].length > 2" class="rv-more">还有 {{ byRole[c.slot].length - 2 }} 个，依次审核</span>
                </template>
                <button
                  v-else type="button" class="ghost" :disabled="!canAdd"
                  :title="canAdd ? `添加一个${SLOT[c.slot].label} Agent` : `这个环节还没有启用审核 Agent`" @click="emit('add', c.slot)"
                >
                  <span class="ghost-t"><Plus v-if="canAdd" />{{ SLOT[c.slot].label }}</span>
                  <span class="ghost-s">{{ canAdd ? '可选，点这里添加' : '未启用' }}</span>
                </button>
              </div>
              <div v-else class="node" :class="{ hl: hl(c.key), dim: dim(c.key) }">
                <i class="num">{{ c.n }}</i>
                <div style="min-width: 0">
                  <div class="node-t">{{ c.label }}</div>
                  <div class="node-s">{{ c.sub }}</div>
                </div>
              </div>
              <span v-if="i < ROW2.length - 1" class="arr"><ArrowRight /></span>
            </template>
          </div>
        </div>
      </section>
      <div class="lane-gap"><ArrowDown /> 一轮问数的产出</div>

      <!-- 输出 -->
      <section class="lane">
        <div class="lane-label"><BarChart3 /> 输出</div>
        <div class="out-list">
          <span class="out"><BarChart3 />图表</span>
          <span class="out"><Lightbulb />分析建议</span>
          <span class="out"><MessagesSquare />猜你想问</span>
          <span class="out"><Table2 />指标口径及数据表</span>
          <span class="out"><FileText />对话 → 报表 / 总结报告</span>
          <span class="out-sep" />
          <span class="out alone" title="不经过问数链路：按设定的时间直接跑指标，再推送到消息通道"><CalendarClock />指标定时运行<ArrowRight class="a" /><Send />推送到群</span>
        </div>
      </section>
      <div class="lane-gap"><ArrowDown /> 每轮结束后，异步交给记忆 Agent（主链路不等待）</div>

      <!-- 沉淀与迭代 -->
      <section class="lane">
        <div class="lane-label"><Brain /> 沉淀与迭代</div>
        <div class="loop">
          <div class="chain">
            <span class="m solid"><Brain />记忆 Agent</span><ArrowRight class="a" />
            <span class="m"><Archive />大模型记忆库</span><ArrowRight class="a" />
            <span class="m"><ClipboardCheck />问数评测 · 人工打标</span><ArrowRight class="a" />
            <span class="m"><Repeat />RSI 自迭代</span>
            <span class="back"><Repeat />结果回写大模型记忆库</span>
          </div>
          <div class="chain">
            <span class="m"><Tags />问数记录</span><ArrowRight class="a" />
            <span class="m"><ListPlus />指标自动登记</span><ArrowRight class="a" />
            <span class="m"><Wrench />指标自动治理</span>
          </div>
        </div>
      </section>
    </div>
  </div>
</template>

<style scoped>
.flow { margin-bottom: 18px; container-type: inline-size; container-name: flow; }
.flow-head { display: flex; align-items: center; gap: 14px; padding: 12px 16px; flex-wrap: wrap; }
.flow-title { font-weight: 600; font-size: calc(var(--fs) + 1px); }
.legend { display: flex; align-items: center; gap: 14px; flex-wrap: wrap; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.lg { display: inline-flex; align-items: center; gap: 6px; white-space: nowrap; }
.sw { width: 26px; height: 17px; border-radius: 4px; background: var(--primary); display: inline-flex; align-items: center; justify-content: center; }
.sw i { width: 15px; height: 9px; border-radius: 2px; display: block; }
.sw .s-step { background: var(--bg-elev); }
.sw .s-rv { border: 1.5px solid var(--on-primary); }
.sw .s-ghost { border: 1.5px dashed color-mix(in srgb, var(--on-primary) 70%, transparent); }

.flow-body { padding: 2px 16px 16px; border-top: 1px solid var(--divider); padding-top: 14px; }
.lane { display: grid; grid-template-columns: 104px minmax(0, 1fr); gap: 12px; }
.lane-label { display: flex; align-items: center; gap: 7px; font-weight: 600; color: var(--text-2); font-size: calc(var(--fs) - 0.5px); }
.lane-label svg { width: 15px; height: 15px; color: var(--primary-text); flex-shrink: 0; }
.lane-gap { display: flex; align-items: center; gap: 6px; padding: 7px 0 7px 116px; color: var(--text-4); font-size: calc(var(--fs) - 2px); }
.lane-gap svg { width: 13px; height: 13px; flex-shrink: 0; }

/* 知识与数据 */
.res-list { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.res { display: inline-flex; align-items: center; gap: 6px; padding: 5px 11px; border: 1px solid var(--border); border-radius: var(--radius-pill); background: var(--bg-muted); color: var(--text-2); font-size: calc(var(--fs) - 1px); cursor: default; transition: background 0.15s, border-color 0.15s, color 0.15s; }
.res svg { width: 14px; height: 14px; color: var(--primary-text); flex-shrink: 0; }
.res small { color: var(--text-4); font-size: calc(var(--fs) - 2.5px); }
.res.on, .res:focus-visible { background: var(--primary-soft); border-color: var(--primary); color: var(--primary-text); outline: none; }
.res.on small, .res:focus-visible small { color: var(--primary-text); }
.res-tip { flex-basis: 100%; min-height: 18px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }

/* 问数主 Agent */
.band { background: var(--primary); color: var(--on-primary); border-radius: var(--radius-lg); padding: 14px; min-width: 0; }
.row6 { display: grid; grid-template-columns: repeat(5, minmax(0, 1fr) 20px) minmax(0, 1fr); align-items: stretch; }
.arr { display: flex; align-items: center; justify-content: center; color: color-mix(in srgb, var(--on-primary) 72%, transparent); }
.arr svg { width: 14px; height: 14px; }
.node { display: flex; align-items: flex-start; gap: 8px; min-width: 0; padding: 9px 10px; border-radius: var(--radius-md); background: var(--bg-elev); color: var(--text); transition: opacity 0.15s, box-shadow 0.15s; }
.num { flex-shrink: 0; width: 20px; height: 20px; margin-top: 1px; border-radius: 50%; background: var(--primary); color: var(--on-primary); font-style: normal; font-size: 11px; font-weight: 700; display: inline-flex; align-items: center; justify-content: center; }
.num.ico svg { width: 12px; height: 12px; }
.node-t { font-weight: 600; font-size: calc(var(--fs) - 0.5px); line-height: 1.35; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.node-s { margin-top: 1px; font-size: calc(var(--fs) - 2.5px); line-height: 1.35; color: var(--text-3); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.hl { box-shadow: 0 0 0 3px color-mix(in srgb, var(--on-primary) 55%, transparent); }
.dim { opacity: 0.35; }

/* 第一排末尾折回第二排开头：中心线落在第 1 个和第 6 个节点的正中 */
.turn { position: relative; height: 26px; }
.turn-a { position: absolute; top: 0; height: 50%; left: calc((100% - 100px) / 12 + 8px); right: calc((100% - 100px) / 12); border-right: 2px solid color-mix(in srgb, var(--on-primary) 72%, transparent); border-bottom: 2px solid color-mix(in srgb, var(--on-primary) 72%, transparent); border-bottom-right-radius: 8px; }
.turn-b { position: absolute; top: calc(50% - 2px); bottom: 3px; left: calc((100% - 100px) / 12 - 1px); width: 10px; border-left: 2px solid color-mix(in srgb, var(--on-primary) 72%, transparent); border-top: 2px solid color-mix(in srgb, var(--on-primary) 72%, transparent); border-top-left-radius: 8px; }
.turn-b::after { content: ''; position: absolute; left: -6px; bottom: -4px; border: 5px solid transparent; border-bottom: 0; border-top-color: color-mix(in srgb, var(--on-primary) 72%, transparent); }
.turn-down { display: none; align-items: center; justify-content: center; height: 100%; color: color-mix(in srgb, var(--on-primary) 72%, transparent); }
.turn-down svg { width: 14px; height: 14px; }

/* 审核环节：扩展 Agent 是描边节点，空环节是虚线框 */
.slot { display: flex; flex-direction: column; justify-content: center; gap: 6px; min-width: 0; transition: opacity 0.15s; }
.rv { display: flex; align-items: flex-start; gap: 7px; width: 100%; min-width: 0; padding: 7px 9px; border: 1.5px solid var(--on-primary); border-radius: var(--radius-md); background: transparent; color: var(--on-primary); font: inherit; text-align: left; cursor: pointer; transition: background 0.15s, box-shadow 0.15s; }
.rv:hover { background: color-mix(in srgb, var(--on-primary) 12%, transparent); }
.rv svg { width: 15px; height: 15px; flex-shrink: 0; margin-top: 2px; }
.rv-t, .rv-s { display: block; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.rv-t { font-weight: 600; font-size: calc(var(--fs) - 1px); line-height: 1.35; }
.rv-s { margin-top: 1px; font-size: calc(var(--fs) - 2.5px); line-height: 1.35; opacity: 0.85; }
.rv-more { font-size: calc(var(--fs) - 2.5px); opacity: 0.85; text-align: center; }
.ghost { display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 2px; height: 100%; min-height: 52px; padding: 7px 9px; border: 1.5px dashed color-mix(in srgb, var(--on-primary) 62%, transparent); border-radius: var(--radius-md); background: transparent; color: color-mix(in srgb, var(--on-primary) 88%, transparent); font: inherit; cursor: pointer; transition: background 0.15s, border-color 0.15s; }
.ghost:not(:disabled):hover { background: color-mix(in srgb, var(--on-primary) 10%, transparent); border-color: var(--on-primary); }
.ghost:disabled { cursor: default; opacity: 0.75; }
.ghost-t { display: inline-flex; align-items: center; gap: 4px; font-weight: 600; font-size: calc(var(--fs) - 1px); }
.ghost-t svg { width: 13px; height: 13px; }
.ghost-s { font-size: calc(var(--fs) - 2.5px); opacity: 0.85; }

/* 输出 */
.out-list { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.out { display: inline-flex; align-items: center; gap: 6px; padding: 6px 11px; border-radius: var(--radius-md); background: var(--primary-soft); color: var(--primary-text); font-size: calc(var(--fs) - 1px); font-weight: 500; }
.out svg { width: 14px; height: 14px; flex-shrink: 0; }
.out.alone { background: var(--bg-elev); border: 1px dashed var(--primary); }
.out .a { width: 12px; height: 12px; opacity: 0.7; }
.out-sep { width: 1px; height: 22px; background: var(--border); margin: 0 4px; }

/* 沉淀与迭代 */
.loop { display: flex; flex-direction: column; gap: 8px; min-width: 0; }
.chain { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; }
.chain .a { width: 14px; height: 14px; color: var(--text-4); flex-shrink: 0; }
.m { display: inline-flex; align-items: center; gap: 6px; padding: 6px 11px; border: 1.5px solid var(--primary); border-radius: var(--radius-md); background: var(--bg-elev); color: var(--primary-text); font-size: calc(var(--fs) - 1px); font-weight: 600; }
.m.solid { background: var(--primary); color: var(--on-primary); }
.m svg { width: 14px; height: 14px; flex-shrink: 0; }
.back { display: inline-flex; align-items: center; gap: 4px; margin-left: 4px; font-size: calc(var(--fs) - 2px); color: var(--text-3); }
.back svg { width: 12px; height: 12px; }

/* 窄屏：一列竖排 */
@container flow (max-width: 920px) {
  .lane { grid-template-columns: minmax(0, 1fr); gap: 8px; }
  .lane-gap { padding-left: 0; }
  .legend { display: none; }
  .row6 { grid-template-columns: minmax(0, 1fr); }
  .arr { height: 18px; }
  .arr svg { transform: rotate(90deg); }
  .turn { height: 18px; }
  .turn-a, .turn-b { display: none; }
  .turn-down { display: flex; }
  .ghost { min-height: 44px; }
}
</style>
