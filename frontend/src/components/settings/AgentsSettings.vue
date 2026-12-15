<script setup lang="ts">
/**
 * Agent 配置：两个内置 Agent（问数主 Agent、记忆 Agent，不能删除）
 * + 自己添加的扩展 Agent（挂在问数链路的审核环节上，不通过就带着意见打回，让问数主 Agent 重写）
 */
import { computed, nextTick, onMounted, reactive, ref } from 'vue'
import { AlertTriangle, Bot, Brain, ClipboardCheck, LoaderCircle, Lock, Plus, RefreshCw, Save, ShieldCheck, Trash2 } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import {
  settingsApi, AGENT_ROLES, AGENT_ROLE_META, AGENT_TEMPLATES,
  type AgentInfo, type AgentRole, type AgentTemplate, type ModelOptionGroup,
} from '@/api/settings'
import Select from '@/components/ui/Select.vue'
import Switch from '@/components/ui/Switch.vue'
import Empty from '@/components/ui/Empty.vue'
import Modal from '@/components/ui/Modal.vue'
import AgentFlow from './AgentFlow.vue'
import { confirm, toast } from '@/components/ui/toast'
import { fmtTime } from '@/utils/format'

interface AgentDraft {
  id: string
  name: string
  kind: string
  identifier: string
  description: string
  updatedAt?: string
  modelRef: string
  /** 原始 config，保存时保留未在界面上暴露的键 */
  raw: Record<string, any>
  // 问数主 Agent
  historyTurns: number
  autoRegisterMetric: boolean
  effortIntent: string
  effortPlan: string
  effortInsight: string
  // 记忆 Agent
  maxOpsPerTurn: number
  minConfidence: number
  // 共用
  autoReflect: boolean
  extraPrompt: string
  /** 加载时的快照，用于判断是否有改动 */
  snapshot: string
}

/** 扩展 Agent（审核型） */
interface CustomDraft {
  id: string
  name: string
  identifier: string
  description: string
  role: AgentRole
  updatedAt?: string
  modelRef: string
  enabled: boolean
  prompt: string
  maxRounds: number
  onFail: 'continue' | 'stop'
  effort: string
  stats: AgentInfo['stats']
  raw: Record<string, any>
  snapshot: string
}

const MAX_CUSTOM = 10
const auth = useAuth()
const canEdit = computed(() => auth.can('agent:edit'))

const EFFORTS = [
  { value: 'low', label: 'low', sub: '最快' },
  { value: 'medium', label: 'medium', sub: '均衡' },
  { value: 'high', label: 'high', sub: '更仔细，更慢' },
]
const ROUND_OPTS = [
  { value: 0, label: '不打回', sub: '只把审核意见写进回答里提示' },
  { value: 1, label: '1 次', sub: '默认' },
  { value: 2, label: '2 次' },
  { value: 3, label: '3 次', sub: '最多' },
]
const failOpts = (role: AgentRole) => AGENT_ROLE_META[role]?.onFail || []

const loading = ref(true)
const failed = ref(false)
const drafts = ref<AgentDraft[]>([])
const customs = ref<CustomDraft[]>([])
const modelGroups = ref<ModelOptionGroup[]>([])
const saving = reactive<Record<string, boolean>>({})
const deleting = reactive<Record<string, boolean>>({})
const flash = ref('')

const modelOptions = computed(() => {
  const opts: { label: string; value: string; sub?: string }[] = [{ label: '跟随空间默认', value: '', sub: '使用「模型管理」里标记为默认的模型' }]
  modelGroups.value.forEach((g) => (g.models || []).forEach((m) => {
    opts.push({ label: (m.displayName || m.modelId) + (m.isDefault ? '（默认）' : ''), value: m.ref, sub: g.providerName + ' · ' + m.ref })
  }))
  return opts
})

// ---------------------------------------------------------------- 内置 Agent

function payloadOf(d: AgentDraft) {
  const config: Record<string, any> = { ...d.raw, autoReflect: d.autoReflect, extraPrompt: d.extraPrompt }
  if (d.kind === 'memory') {
    config.maxOpsPerTurn = Math.max(1, Math.min(10, Math.round(Number(d.maxOpsPerTurn) || 3)))
    config.minConfidence = Math.max(0, Math.min(1, Number(d.minConfidence) || 0))
  } else {
    config.historyTurns = Math.max(0, Math.min(20, Math.round(Number(d.historyTurns) || 0)))
    config.autoRegisterMetric = d.autoRegisterMetric
    config.effort = { ...(d.raw.effort || {}), intent: d.effortIntent, plan: d.effortPlan, insight: d.effortInsight }
  }
  return { modelRef: d.modelRef || '', config }
}

function toDraft(a: AgentInfo): AgentDraft {
  const c = (a.config && typeof a.config === 'object' ? a.config : {}) as Record<string, any>
  const d: AgentDraft = {
    id: a.id,
    name: a.name,
    kind: a.kind,
    identifier: a.identifier,
    description: a.description || '',
    updatedAt: a.updatedAt,
    modelRef: a.modelRef || '',
    raw: c,
    historyTurns: Number(c.historyTurns ?? 6),
    autoRegisterMetric: c.autoRegisterMetric !== false,
    effortIntent: c.effort?.intent || 'low',
    effortPlan: c.effort?.plan || 'medium',
    effortInsight: c.effort?.insight || 'low',
    maxOpsPerTurn: Number(c.maxOpsPerTurn ?? 3),
    minConfidence: Number(c.minConfidence ?? 0.6),
    autoReflect: c.autoReflect !== false,
    extraPrompt: c.extraPrompt || '',
    snapshot: '',
  }
  d.snapshot = JSON.stringify(payloadOf(d))
  return d
}

const dirty = (d: AgentDraft) => JSON.stringify(payloadOf(d)) !== d.snapshot

async function save(d: AgentDraft) {
  saving[d.id] = true
  try {
    const body = payloadOf(d)
    const saved = await settingsApi.updateAgent(d.id, body)
    toast.success(`「${d.name}」配置已保存`)
    const i = drafts.value.findIndex((x) => x.id === d.id)
    if (i >= 0) drafts.value[i] = toDraft(saved && saved.id ? saved : { ...(d as any), modelRef: body.modelRef, config: body.config })
  } catch {
    /* 错误已提示 */
  } finally {
    saving[d.id] = false
  }
}

// ---------------------------------------------------------------- 扩展 Agent

function customPayload(d: CustomDraft) {
  return {
    name: d.name.trim(),
    description: d.description.trim(),
    modelRef: d.modelRef || '',
    config: {
      ...d.raw,
      enabled: d.enabled,
      prompt: d.prompt.trim(),
      maxRounds: Math.max(0, Math.min(3, Math.round(Number(d.maxRounds) || 0))),
      onFail: d.onFail === 'stop' ? 'stop' : 'continue',
      effort: d.effort,
    },
  }
}

function toCustom(a: AgentInfo, stats?: AgentInfo['stats']): CustomDraft {
  const c = (a.config && typeof a.config === 'object' ? a.config : {}) as Record<string, any>
  const role = (String(a.role || c.role || 'sql_review') === 'answer_review' ? 'answer_review' : 'sql_review') as AgentRole
  const d: CustomDraft = {
    id: a.id,
    name: a.name,
    identifier: a.identifier,
    description: a.description || '',
    role,
    updatedAt: a.updatedAt,
    modelRef: a.modelRef || '',
    enabled: c.enabled !== false,
    prompt: c.prompt || '',
    maxRounds: Number(c.maxRounds ?? 1),
    onFail: c.onFail === 'stop' ? 'stop' : 'continue',
    effort: c.effort || 'medium',
    stats: a.stats ?? stats ?? null,
    raw: c,
    snapshot: '',
  }
  d.snapshot = JSON.stringify(customPayload(d))
  return d
}

const customDirty = (d: CustomDraft) => JSON.stringify(customPayload(d)) !== d.snapshot

async function saveCustom(d: CustomDraft) {
  const body = customPayload(d)
  if (!body.name) { toast.error('名称不能为空'); return }
  saving[d.id] = true
  try {
    const saved = await settingsApi.updateAgent(d.id, body)
    toast.success(`「${body.name}」配置已保存`)
    const i = customs.value.findIndex((x) => x.id === d.id)
    if (i >= 0 && saved && saved.id) customs.value[i] = toCustom(saved, d.stats)
  } catch {
    /* 错误已提示 */
  } finally {
    saving[d.id] = false
  }
}

async function removeCustom(d: CustomDraft) {
  const ok = await confirm({
    title: `删除「${d.name}」`,
    message: `删除后，问数链路里不再有这个${AGENT_ROLE_META[d.role]?.label || ''} Agent；它以前的用量记录会保留。`,
    okText: '删除',
    danger: true,
  })
  if (!ok) return
  deleting[d.id] = true
  try {
    await settingsApi.deleteAgent(d.id)
    customs.value = customs.value.filter((x) => x.id !== d.id)
    toast.success(`已删除「${d.name}」`)
  } catch {
    /* 错误已提示 */
  } finally {
    deleting[d.id] = false
  }
}

function statsText(d: CustomDraft): string {
  const s = d.stats
  if (!s || !s.runs) return `近 ${s?.days || 7} 天还没有审核记录`
  return `近 ${s.days} 天审核 ${s.runs} 轮问数，其中打回过 ${s.rejected} 轮，最后仍没通过 ${s.failed} 轮`
}

/** 流程图里显示已启用的扩展 Agent（按已保存的状态，不跟着未保存的修改变） */
const flowReviewers = computed(() => customs.value
  .filter((d) => JSON.parse(d.snapshot).config.enabled !== false)
  .map((d) => {
    const saved = JSON.parse(d.snapshot)
    return { id: d.id, name: saved.name || d.name, role: d.role, maxRounds: Number(saved.config.maxRounds) || 0 }
  }))

async function focusAgent(id: string) {
  await nextTick()
  const el = document.getElementById('agent-' + id)
  if (!el) return
  el.scrollIntoView({ behavior: 'smooth', block: 'center' })
  flash.value = id
  window.setTimeout(() => { if (flash.value === id) flash.value = '' }, 1600)
}

// ---------------------------------------------------------------- 添加扩展 Agent

const addOpen = ref(false)
const adding = ref(false)
const form = reactive({
  template: '' as string,
  role: 'sql_review' as AgentRole,
  name: '',
  identifier: '',
  description: '',
  modelRef: '',
  prompt: '',
  maxRounds: 1,
  onFail: 'continue' as 'continue' | 'stop',
  effort: 'medium',
})

const takenIds = computed(() => new Set([...drafts.value.map((d) => d.identifier), ...customs.value.map((d) => d.identifier)]))
const takenNames = computed(() => new Set([...drafts.value.map((d) => d.name), ...customs.value.map((d) => d.name)]))
function freeIdentifier(base: string): string {
  if (!takenIds.value.has(base)) return base
  for (let i = 2; i < 100; i++) if (!takenIds.value.has(`${base}-${i}`)) return `${base}-${i}`
  return base
}
function freeName(base: string): string {
  if (!takenNames.value.has(base)) return base
  for (let i = 2; i < 100; i++) if (!takenNames.value.has(`${base} ${i}`)) return `${base} ${i}`
  return base
}

function useTemplate(t: AgentTemplate) {
  form.template = t.key
  form.role = t.role
  form.name = freeName(t.name)
  form.identifier = freeIdentifier(t.identifier)
  form.description = t.description
  form.prompt = t.prompt
  form.onFail = 'continue'
}
function blank(role: AgentRole = form.role) {
  form.template = ''
  form.role = role
  form.name = ''
  form.identifier = ''
  form.description = ''
  form.prompt = ''
  form.onFail = 'continue'
}

function openAdd(role?: AgentRole) {
  if (customs.value.length >= MAX_CUSTOM) { toast.error(`每个空间最多添加 ${MAX_CUSTOM} 个扩展 Agent`); return }
  form.modelRef = ''
  form.maxRounds = 1
  form.effort = 'medium'
  const t = AGENT_TEMPLATES.find((x) => x.role === (role || 'sql_review'))
  if (t) useTemplate(t)
  else blank(role)
  addOpen.value = true
}

const IDENT_RE = /^[a-z][a-z0-9-]{2,39}$/
const formError = computed(() => {
  if (!form.name.trim()) return '请填写名称'
  if (form.name.trim().length > 40) return '名称最长 40 个字'
  if (takenNames.value.has(form.name.trim())) return `已经有一个叫「${form.name.trim()}」的 Agent`
  if (!IDENT_RE.test(form.identifier.trim())) return '标识要以小写字母开头，只能用小写字母、数字和连字符，3～40 位'
  if (takenIds.value.has(form.identifier.trim())) return `标识「${form.identifier.trim()}」已经被占用`
  return ''
})

async function submitAdd() {
  if (formError.value) { toast.error(formError.value); return }
  adding.value = true
  try {
    const created = await settingsApi.createAgent({
      name: form.name.trim(),
      identifier: form.identifier.trim(),
      role: form.role,
      description: form.description.trim() || undefined,
      modelRef: form.modelRef || undefined,
      config: { enabled: true, prompt: form.prompt.trim(), maxRounds: form.maxRounds, onFail: form.onFail, effort: form.effort },
    })
    addOpen.value = false
    toast.success(`已添加「${form.name.trim()}」，下一轮问数开始生效`)
    if (created && created.id) {
      customs.value.push(toCustom(created, { days: 7, runs: 0, rejected: 0, failed: 0 }))
      focusAgent(created.id)
    } else {
      await load()
    }
  } catch {
    /* 错误已提示 */
  } finally {
    adding.value = false
  }
}

// ---------------------------------------------------------------- 加载

async function load() {
  loading.value = true
  failed.value = false
  try {
    const [agents, groups] = await Promise.all([settingsApi.agents(), settingsApi.modelOptions().catch(() => [] as ModelOptionGroup[])])
    const list = agents || []
    const isBuiltin = (a: AgentInfo) => a.builtin ?? (a.kind === 'chatbi' || a.kind === 'memory')
    // 主 Agent 在前
    drafts.value = list.filter(isBuiltin).map(toDraft).sort((a, b) => (a.kind === 'chatbi' ? -1 : 1) - (b.kind === 'chatbi' ? -1 : 1))
    customs.value = list.filter((a) => !isBuiltin(a)).map((a) => toCustom(a))
    modelGroups.value = groups || []
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="agents">
    <AgentFlow v-if="!loading && !failed" :reviewers="flowReviewers" :can-add="canEdit && customs.length < MAX_CUSTOM" @add="openAdd" @focus="focusAgent" />
    <div v-if="!canEdit" class="notice notice-warn"><AlertTriangle />当前角色没有「Agent 配置」权限，以下内容只读。</div>

    <div v-if="loading" class="grid-2">
      <div v-for="i in 2" :key="i" class="card card-pad">
        <div class="skeleton" style="height: 18px; width: 160px; margin-bottom: 14px" />
        <div v-for="j in 4" :key="j" class="skeleton" style="height: 34px; margin-bottom: 10px" />
      </div>
    </div>
    <div v-else-if="failed" class="card">
      <div class="empty">
        <div class="empty-icon"><AlertTriangle /></div>
        <div class="empty-title">Agent 配置加载失败</div>
        <button class="btn btn-sm" style="margin-top: 8px" @click="load"><RefreshCw /> 重试</button>
      </div>
    </div>
    <div v-else-if="!drafts.length" class="card"><Empty title="没有找到 Agent" description="空间创建时会自动生成问数主 Agent 与记忆 Agent。" /></div>

    <template v-else>
      <!-- 内置 Agent -->
      <div class="sec-head">
        <div style="min-width: 0">
          <div class="section-title">内置 Agent</div>
          <div class="small muted">问数主 Agent 负责整条问数链路，对两个记忆库都只读；记忆 Agent 是唯一能写大模型记忆库的 Agent。两者的执行链路、线程和用量记录完全分开，都不能删除。</div>
        </div>
      </div>
      <div class="agent-grid">
        <div v-for="d in drafts" :id="'agent-' + d.id" :key="d.id" class="card agent">
          <div class="card-head">
            <div class="row" style="min-width: 0">
              <span class="agent-ico" :class="d.kind"><Brain v-if="d.kind === 'memory'" /><Bot v-else /></span>
              <div style="min-width: 0">
                <div class="row" style="flex-wrap: wrap">
                  <span class="ellipsis">{{ d.name }}</span>
                  <span class="tag" :class="d.kind === 'memory' ? 'tag-purple' : 'tag-blue'">{{ d.kind === 'memory' ? '记忆 Agent · 可写大模型记忆库' : '问数主 Agent · 只读记忆' }}</span>
                  <span class="tag lock-tag" title="内置 Agent 不能删除"><Lock />内置 · 不可删除</span>
                </div>
                <div class="tiny muted mono" style="font-weight: 400">{{ d.identifier }}<template v-if="d.updatedAt"> · 更新于 {{ fmtTime(d.updatedAt) }}</template></div>
              </div>
            </div>
          </div>
          <div class="card-body">
            <p class="small muted" style="margin-bottom: 14px; line-height: 1.7">{{ d.description }}</p>

            <div class="field">
              <label>模型</label>
              <Select v-model="d.modelRef" :options="modelOptions" :disabled="!canEdit" searchable />
              <span class="hint">不单独指定时跟随空间默认模型。</span>
            </div>

            <!-- 问数主 Agent -->
            <template v-if="d.kind !== 'memory'">
              <div class="field">
                <label :for="'ht-' + d.id">上下文回合数</label>
                <input :id="'ht-' + d.id" v-model.number="d.historyTurns" class="input" type="number" min="0" max="20" :disabled="!canEdit" style="max-width: 160px" />
                <span class="hint">意图识别时带上最近几轮问答，用于追问与指代消解（0 表示不带上下文）。</span>
              </div>
              <div class="opts">
                <div class="opt-row">
                  <div>
                    <div class="bold">指标库没有时由 AI 给出口径</div>
                    <div class="tiny muted">问到未登记的指标时，由 AI 根据表结构临时给出口径。开启了「指标管理 → 自动解析」时先不登记，被问得够多才在第二天自动解析登记；关闭自动解析时当场登记为「AI 生成」。</div>
                  </div>
                  <Switch v-model="d.autoRegisterMetric" :disabled="!canEdit" label="指标库没有时由 AI 给出口径" />
                </div>
                <div class="opt-row">
                  <div>
                    <div class="bold">每轮结束后交给记忆 Agent 反思</div>
                    <div class="tiny muted">问数成功后异步投递给记忆 Agent，主链路不等待、不受其成败影响。</div>
                  </div>
                  <Switch v-model="d.autoReflect" :disabled="!canEdit" label="每轮结束后交给记忆 Agent 反思" />
                </div>
              </div>
              <div class="label" style="margin: 14px 0 6px">推理强度（越高越仔细，也越慢）</div>
              <div class="form-row-3">
                <div class="field"><label>意图识别</label><Select v-model="d.effortIntent" :options="EFFORTS" :disabled="!canEdit" /></div>
                <div class="field"><label>查询计划与 SQL</label><Select v-model="d.effortPlan" :options="EFFORTS" :disabled="!canEdit" /></div>
                <div class="field"><label>分析建议与话术</label><Select v-model="d.effortInsight" :options="EFFORTS" :disabled="!canEdit" /></div>
              </div>
            </template>

            <!-- 记忆 Agent -->
            <template v-else>
              <div class="opts" style="margin-bottom: 14px">
                <div class="opt-row">
                  <div>
                    <div class="bold">自动反思</div>
                    <div class="tiny muted">关闭后只在「记忆库」页面手动触发，或在 RSI 自迭代中运行。</div>
                  </div>
                  <Switch v-model="d.autoReflect" :disabled="!canEdit" label="自动反思" />
                </div>
              </div>
              <div class="form-row">
                <div class="field">
                  <label :for="'mo-' + d.id">每轮最多写入条数</label>
                  <input :id="'mo-' + d.id" v-model.number="d.maxOpsPerTurn" class="input" type="number" min="1" max="10" :disabled="!canEdit" />
                  <span class="hint">一次反思最多新增或修改几条记忆。</span>
                </div>
                <div class="field">
                  <label :for="'mc-' + d.id">最低置信度</label>
                  <input :id="'mc-' + d.id" v-model.number="d.minConfidence" class="input" type="number" min="0" max="1" step="0.05" :disabled="!canEdit" />
                  <span class="hint">0 ~ 1，低于它的结论不写入记忆库。</span>
                </div>
              </div>
            </template>

            <div class="field" style="margin-bottom: 0">
              <label :for="'ep-' + d.id">补充提示词</label>
              <textarea
                :id="'ep-' + d.id" v-model="d.extraPrompt" class="textarea" rows="4" :disabled="!canEdit"
                :placeholder="d.kind === 'memory' ? '例如：只沉淀与商家域相关的术语和 SQL 范式；不要记录任何人名、手机号。' : '例如：金额字段单位是分，回答时换算成元；默认只看自营商品。'"
              />
              <span class="hint">追加在内置提示词之后，用来说明本空间特有的口径与偏好。</span>
            </div>
          </div>
          <div v-if="canEdit" class="agent-foot">
            <span v-if="dirty(d)" class="small muted">有未保存的修改</span>
            <span class="spacer" />
            <button class="btn btn-primary btn-sm" :disabled="saving[d.id] || !dirty(d)" @click="save(d)">
              <LoaderCircle v-if="saving[d.id]" class="spin" /><Save v-else /> 保存
            </button>
          </div>
        </div>
      </div>

      <!-- 扩展 Agent -->
      <div class="sec-head" style="margin-top: 22px">
        <div style="min-width: 0">
          <div class="section-title">扩展 Agent <span class="cnt">{{ customs.length }} / {{ MAX_CUSTOM }}</span></div>
          <div class="small muted">挂在问数链路的审核环节上，比如在执行前核对 SQL 准不准：不通过就带着意见打回，让问数主 Agent 重写。每启用一个，每轮问数会多一到几次模型调用，回答也会慢一些。</div>
        </div>
        <button v-if="canEdit" class="btn btn-primary btn-sm" :disabled="customs.length >= MAX_CUSTOM" @click="openAdd()"><Plus /> 添加 Agent</button>
      </div>

      <div v-if="!customs.length" class="ext-empty">
        <div class="bold">还没有扩展 Agent</div>
        <div class="small muted">问数主 Agent 生成的 SQL 和回答目前直接给到用户。可以从下面的模板开始，加一道审核。</div>
        <div v-if="canEdit" class="ext-tpls">
          <button v-for="t in AGENT_TEMPLATES" :key="t.key" class="btn btn-sm" @click="openAdd(t.role)">
            <ShieldCheck v-if="t.role === 'sql_review'" /><ClipboardCheck v-else /> {{ t.name }}
          </button>
        </div>
      </div>

      <div v-else class="agent-grid">
        <div v-for="d in customs" :id="'agent-' + d.id" :key="d.id" class="card agent" :class="{ flash: flash === d.id, off: !d.enabled }">
          <div class="card-head">
            <div class="row" style="min-width: 0">
              <span class="agent-ico ext"><ShieldCheck v-if="d.role === 'sql_review'" /><ClipboardCheck v-else /></span>
              <div style="min-width: 0">
                <div class="row" style="flex-wrap: wrap">
                  <span class="ellipsis">{{ d.name || '未命名' }}</span>
                  <span class="tag tag-blue" :title="AGENT_ROLE_META[d.role]?.where">{{ AGENT_ROLE_META[d.role]?.label }} · {{ AGENT_ROLE_META[d.role]?.where }}</span>
                  <span v-if="!d.enabled" class="tag">已停用</span>
                </div>
                <div class="tiny muted mono" style="font-weight: 400">{{ d.identifier }}<template v-if="d.updatedAt"> · 更新于 {{ fmtTime(d.updatedAt) }}</template></div>
              </div>
            </div>
            <Switch v-model="d.enabled" :disabled="!canEdit" :label="d.enabled ? '停用这个 Agent' : '启用这个 Agent'" />
          </div>
          <div class="card-body">
            <p class="small muted" style="margin-bottom: 12px; line-height: 1.7">{{ AGENT_ROLE_META[d.role]?.what }}</p>
            <div class="form-row">
              <div class="field">
                <label :for="'cn-' + d.id">名称</label>
                <input :id="'cn-' + d.id" v-model="d.name" class="input" maxlength="40" :disabled="!canEdit" />
              </div>
              <div class="field">
                <label>模型</label>
                <Select v-model="d.modelRef" :options="modelOptions" :disabled="!canEdit" searchable />
              </div>
            </div>
            <div class="field">
              <label :for="'cd-' + d.id">说明</label>
              <input :id="'cd-' + d.id" v-model="d.description" class="input" maxlength="500" :disabled="!canEdit" placeholder="一句话说明这个 Agent 管什么" />
            </div>
            <div class="field">
              <label :for="'cp-' + d.id">审核要点</label>
              <textarea
                :id="'cp-' + d.id" v-model="d.prompt" class="textarea" rows="5" maxlength="4000" :disabled="!canEdit"
                :placeholder="d.role === 'sql_review' ? '例如：订单量必须按 order_id 去重；退款相关的问题只看 refund_status = 成功。' : '例如：金额统一写成「万元」；不要出现数据里没有的原因分析。'"
              />
              <span class="hint">追加在内置审核规则之后，写本空间特有的口径和要求，审核 Agent 会逐条核对。</span>
            </div>
            <div class="form-row-3">
              <div class="field"><label>最多打回次数</label><Select v-model="d.maxRounds" :options="ROUND_OPTS" :disabled="!canEdit" /></div>
              <div class="field"><label>仍不通过时</label><Select v-model="d.onFail" :options="failOpts(d.role)" :disabled="!canEdit" /></div>
              <div class="field"><label>推理强度</label><Select v-model="d.effort" :options="EFFORTS" :disabled="!canEdit" /></div>
            </div>
            <div class="stats small muted">{{ statsText(d) }}</div>
          </div>
          <div v-if="canEdit" class="agent-foot">
            <button class="btn btn-ghost btn-danger-ghost btn-sm" :disabled="deleting[d.id]" @click="removeCustom(d)">
              <LoaderCircle v-if="deleting[d.id]" class="spin" /><Trash2 v-else /> 删除
            </button>
            <span class="spacer" />
            <span v-if="customDirty(d)" class="small muted">有未保存的修改</span>
            <button class="btn btn-primary btn-sm" :disabled="saving[d.id] || !customDirty(d)" @click="saveCustom(d)">
              <LoaderCircle v-if="saving[d.id]" class="spin" /><Save v-else /> 保存
            </button>
          </div>
        </div>
      </div>
    </template>

    <!-- 添加扩展 Agent -->
    <Modal :open="addOpen" title="添加扩展 Agent" subtitle="挂在问数链路的审核环节上：不通过就带着意见打回，让问数主 Agent 重写。" width="640px" @close="addOpen = false">
      <div class="label" style="margin-bottom: 6px">从模板开始</div>
      <div class="tpls">
        <button v-for="t in AGENT_TEMPLATES" :key="t.key" type="button" class="tpl" :class="{ on: form.template === t.key }" @click="useTemplate(t)">
          <span class="tpl-ico"><ShieldCheck v-if="t.role === 'sql_review'" /><ClipboardCheck v-else /></span>
          <span style="min-width: 0">
            <span class="tpl-t">{{ t.name }}</span>
            <span class="tpl-s">{{ t.description }}</span>
          </span>
        </button>
        <button type="button" class="tpl" :class="{ on: form.template === '' }" @click="blank()">
          <span class="tpl-ico"><Plus /></span>
          <span style="min-width: 0">
            <span class="tpl-t">从空白开始</span>
            <span class="tpl-s">自己选挂载环节，自己写审核要点。</span>
          </span>
        </button>
      </div>

      <div class="field" style="margin-top: 14px">
        <label>挂载环节</label>
        <div class="roles" role="radiogroup" aria-label="挂载环节">
          <button
            v-for="r in AGENT_ROLES" :key="r.key" type="button" class="role-opt" :class="{ on: form.role === r.key }" role="radio" :aria-checked="form.role === r.key"
            @click="form.role = r.key; form.onFail = 'continue'"
          >
            <span class="tpl-t">{{ r.label }}</span>
            <span class="tpl-s">{{ r.where }}</span>
          </button>
        </div>
        <span class="hint">{{ AGENT_ROLE_META[form.role]?.what }} 添加后不能改挂载环节。</span>
      </div>
      <div class="form-row">
        <div class="field">
          <label for="na-name">名称</label>
          <input id="na-name" v-model="form.name" class="input" maxlength="40" placeholder="例如 SQL 准确性审核" />
        </div>
        <div class="field">
          <label for="na-id">标识</label>
          <input id="na-id" v-model="form.identifier" class="input mono" maxlength="40" placeholder="例如 sql-reviewer" />
          <span class="hint">小写字母开头，只用小写字母、数字和连字符；用量记录里按它区分。</span>
        </div>
      </div>
      <div class="field">
        <label for="na-desc">说明</label>
        <input id="na-desc" v-model="form.description" class="input" maxlength="500" placeholder="一句话说明这个 Agent 管什么" />
      </div>
      <div class="field">
        <label>模型</label>
        <Select v-model="form.modelRef" :options="modelOptions" searchable />
        <span class="hint">审核可以用和问数主 Agent 不同的模型，比如用更仔细的模型来审。</span>
      </div>
      <div class="field">
        <label for="na-prompt">审核要点</label>
        <textarea id="na-prompt" v-model="form.prompt" class="textarea" rows="5" maxlength="4000" />
        <span class="hint">追加在内置审核规则之后，写本空间特有的口径和要求。</span>
      </div>
      <div class="form-row-3">
        <div class="field" style="margin-bottom: 0"><label>最多打回次数</label><Select v-model="form.maxRounds" :options="ROUND_OPTS" /></div>
        <div class="field" style="margin-bottom: 0"><label>仍不通过时</label><Select v-model="form.onFail" :options="failOpts(form.role)" /></div>
        <div class="field" style="margin-bottom: 0"><label>推理强度</label><Select v-model="form.effort" :options="EFFORTS" /></div>
      </div>
      <template #footer>
        <span v-if="formError" class="small muted form-err">{{ formError }}</span>
        <span class="spacer" />
        <button class="btn" @click="addOpen = false">取消</button>
        <button class="btn btn-primary" :disabled="adding || !!formError" @click="submitAdd">
          <LoaderCircle v-if="adding" class="spin" /><Plus v-else /> 添加
        </button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.agents { display: flex; flex-direction: column; }
.sec-head { display: flex; align-items: flex-end; justify-content: space-between; gap: 16px; margin-bottom: 10px; }
.sec-head .section-title { display: flex; align-items: center; gap: 8px; margin-bottom: 3px; }
.cnt { font-size: calc(var(--fs) - 1.5px); font-weight: 500; color: var(--text-3); }
.agent-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 16px; align-items: start; }
.agent { display: flex; flex-direction: column; min-width: 0; transition: box-shadow 0.2s, border-color 0.2s; }
.agent.flash { border-color: var(--primary); box-shadow: var(--ring); }
.agent.off .card-body { opacity: 0.72; }
.agent-ico { width: 32px; height: 32px; border-radius: var(--radius); display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; background: var(--primary-soft); color: var(--primary-text); }
.agent-ico.memory { background: var(--purple-soft); color: var(--purple-text); }
.agent-ico.ext { background: var(--primary); color: var(--on-primary); }
.agent-ico svg { width: 17px; height: 17px; }
.lock-tag { display: inline-flex; align-items: center; gap: 3px; }
.lock-tag svg { width: 11px; height: 11px; }
.opts { border: 1px solid var(--border); border-radius: var(--radius-md); }
.opt-row { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 10px 12px; }
.opt-row + .opt-row { border-top: 1px solid var(--divider); }
.agent-foot { display: flex; align-items: center; gap: 10px; padding: 10px 16px; border-top: 1px solid var(--divider); }
.stats { padding-top: 2px; }
.ext-empty { display: flex; flex-direction: column; align-items: center; gap: 6px; padding: 24px 16px; border: 1px dashed var(--border-strong); border-radius: var(--radius-lg); text-align: center; }
.ext-tpls { display: flex; gap: 8px; flex-wrap: wrap; justify-content: center; margin-top: 6px; }

/* 添加弹窗 */
.tpls { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 8px; }
.tpl, .role-opt { display: flex; align-items: flex-start; gap: 9px; min-width: 0; padding: 10px 11px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--bg-elev); color: var(--text); font: inherit; text-align: left; cursor: pointer; transition: border-color 0.15s, background 0.15s; }
.tpl:hover, .role-opt:hover { border-color: var(--border-strong); }
.tpl.on, .role-opt.on { border-color: var(--primary); background: var(--primary-soft); box-shadow: inset 0 0 0 1px var(--primary); }
.tpl-ico { width: 26px; height: 26px; border-radius: var(--radius); flex-shrink: 0; display: inline-flex; align-items: center; justify-content: center; background: var(--primary); color: var(--on-primary); }
.tpl-ico svg { width: 14px; height: 14px; }
.tpl-t { display: block; font-weight: 600; font-size: calc(var(--fs) - 0.5px); }
.tpl-s { display: block; margin-top: 2px; font-size: calc(var(--fs) - 2px); color: var(--text-3); line-height: 1.5; }
.roles { display: grid; grid-template-columns: 1fr 1fr; gap: 8px; }
.role-opt { flex-direction: column; gap: 0; }
.form-err { color: var(--red-text); }
@media (max-width: 1100px) {
  .agent-grid { grid-template-columns: 1fr; }
}
@media (max-width: 720px) {
  .tpls { grid-template-columns: 1fr; }
  .sec-head { flex-direction: column; align-items: stretch; }
}
</style>
