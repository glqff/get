<script setup lang="ts">
/**
 * 低频指标自动清理：设置（默认 + 按指标域单独设置）、统计、按指标域治理、待清理、闲置排行、指标白名单、回收站、清理记录。
 * 长期没人用的指标先标记「待清理」，宽限期满移进回收站，回收站保留期内随时可以恢复，过期才彻底删除。
 * 设置里的「指标域」选一个域：前面的天数改成编辑这个域的单独设置（留空跟默认），下面的统计和列表只看这个域。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { Archive, Eye, History, Layers, ListChecks, LoaderCircle, Pin, PinOff, Play, Plus, RefreshCw, RotateCcw, Search, ShieldCheck, Trash2, Undo2 } from 'lucide-vue-next'
import Switch from '@/components/ui/Switch.vue'
import Modal from '@/components/ui/Modal.vue'
import Empty from '@/components/ui/Empty.vue'
import Select from '@/components/ui/Select.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, fmtTime, markWords, matchWords, thousands } from '@/utils/format'
import {
  CLEANUP_ACTIONS, EXEMPT_KINDS, domainLabel, metricCleanupApi,
  type CleanupConfig, type CleanupMetric, type CleanupOverview, type CleanupRun, type DomainSummary,
} from '@/api/metricCleanup'
import { METRIC_STATUS, labelOf, metricApi, type Metric } from '@/api/metric'

const props = defineProps<{ canEdit: boolean }>()
const emit = defineEmits<{ changed: [] }>()

const data = ref<CleanupOverview | null>(null)
const loading = ref(false)
const settingsEl = ref<HTMLElement | null>(null)
let synced = false

// ---------------- 指标域：设置和下面的统计、列表都跟着它 ----------------
const ALL = '__all__'
const NONE = '__none__'
const scopeKey = ref(ALL)
/** 接口用的指标域：null = 全部，'' = 未分域 */
const scope = computed<string | null>(() => (scopeKey.value === ALL ? null : scopeKey.value === NONE ? '' : scopeKey.value))
const keyOf = (domain: string) => (domain === '' ? NONE : domain)
const curDomain = computed<DomainSummary | null>(() => (scope.value === null ? null : data.value?.domains.find((d) => d.domain === scope.value) || null))
const scopeName = computed(() => (scope.value === null ? '' : domainLabel(scope.value)))
function ruleShort(d: DomainSummary) {
  if (!d.rule) return '跟默认'
  return d.policy.enabled ? '单独设置' : '不参与清理'
}
const scopeOptions = computed(() => [
  { label: '全部指标域（默认设置）', value: ALL, sub: '没有单独设置的指标域都按默认' },
  ...(data.value?.domains || []).map((d) => ({ label: d.label, value: keyOf(d.domain), sub: `${d.metrics} 个指标 · ${ruleShort(d)}` })),
])
const domainHint = computed(() => {
  const d = data.value
  if (!d) return ''
  if (curDomain.value) return `${curDomain.value.metrics} 个指标 · ${ruleShort(curDomain.value)}`
  const own = d.domains.filter((x) => x.rule).length
  return own ? `${own} 个指标域单独设置了；选一个可以改它的规则` : '选一个指标域，单独设置它的清理规则'
})

// ---------------- 默认设置 ----------------
const draft = reactive({ enabled: true, idleDays: 360, graceDays: 30, retentionDays: 30, runTime: '03:00' })
const FIELDS = ['enabled', 'idleDays', 'graceDays', 'retentionDays', 'runTime'] as const
const saving = ref(false)
const configDirty = computed(() => {
  const c = data.value?.config
  return !!c && FIELDS.some((k) => (draft as any)[k] !== (c as any)[k])
})
function syncDraft(c: CleanupConfig) {
  for (const k of FIELDS) (draft as any)[k] = (c as any)[k]
}

// ---------------- 指标域的单独设置（天数留空 = 跟默认） ----------------
type Days = number | ''
const rule = reactive<{ enabled: boolean; idleDays: Days; graceDays: Days; retentionDays: Days }>({ enabled: true, idleDays: '', graceDays: '', retentionDays: '' })
const RULE_FIELDS = ['enabled', 'idleDays', 'graceDays', 'retentionDays'] as const
function ruleBase(d: DomainSummary | null) {
  const r = d?.rule
  return { enabled: r ? r.enabled : true, idleDays: r?.idleDays ?? '', graceDays: r?.graceDays ?? '', retentionDays: r?.retentionDays ?? '' } as typeof rule
}
function syncRule() {
  Object.assign(rule, ruleBase(curDomain.value))
}
const norm = (v: any) => (v === '' || v === null || v === undefined ? '' : typeof v === 'boolean' ? v : Number(v))
const ruleDirty = computed(() => {
  if (scope.value === null) return false
  const b = ruleBase(curDomain.value)
  return RULE_FIELDS.some((k) => norm(rule[k]) !== norm(b[k]))
})
/** 全部跟默认：保存时直接去掉单独设置 */
const ruleIsDefault = computed(() => rule.enabled && rule.idleDays === '' && rule.graceDays === '' && rule.retentionDays === '')
const dirty = computed(() => (scope.value === null ? configDirty.value : ruleDirty.value))
const num = (v: Days) => (v === '' ? null : Number(v))

async function load(): Promise<void> {
  loading.value = true
  let fallback = false
  try {
    const keepDraft = synced && configDirty.value
    const keepRule = synced && ruleDirty.value
    const before = data.value?.scope
    const d = await metricCleanupApi.overview(scope.value)
    data.value = d
    // 第一次加载、或者没有改到一半的设置时，用服务端的设置覆盖表单
    if (!keepDraft) syncDraft(d.config)
    // 选的指标域已经不在了（指标都删了、单独设置也去掉了）：回到全部
    if (scope.value !== null && !d.domains.some((x) => x.domain === scope.value)) fallback = true
    else if (!keepRule || before !== d.scope) syncRule()
    synced = true
  } catch {
    /* 错误已提示 */
  } finally {
    loading.value = false
  }
  if (fallback) {
    scopeKey.value = ALL
    await load()
  }
}

async function changeScope(v: string) {
  if (v === scopeKey.value) return
  if (dirty.value) {
    const ok = await confirm({ title: '切换指标域', message: '有没保存的设置，切换后会丢掉。', okText: '切换' })
    if (!ok) return
  }
  if (data.value) syncDraft(data.value.config)
  scopeKey.value = v
  showAllIdle.value = false
  await load()
  syncRule()
}
async function focusDomain(d: DomainSummary) {
  await changeScope(keyOf(d.domain))
  settingsEl.value?.scrollIntoView({ behavior: 'smooth', block: 'start' })
}

async function save() {
  if (scope.value === null) await saveDefault()
  else await saveRule()
}
async function saveDefault() {
  if (!draft.enabled && data.value?.config.enabled && data.value.stats.flagged > 0) {
    const ok = await confirm({ title: '关闭低频清理', message: `关闭后会取消全部 ${data.value.stats.flagged} 个待清理标记，回收站里的指标保留不动。` })
    if (!ok) return
  }
  saving.value = true
  try {
    const c = await metricCleanupApi.saveConfig({ ...draft, idleDays: Number(draft.idleDays), graceDays: Number(draft.graceDays), retentionDays: Number(draft.retentionDays) })
    syncDraft(c)
    toast.success(c.enabled ? `已保存：没有单独设置的指标域，闲置满 ${c.idleDays} 天的指标会被标记待清理` : '已关闭低频清理')
    await load()
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}
async function saveRule() {
  const d = curDomain.value
  if (!d) return
  if (!rule.enabled && d.flagged > 0) {
    const ok = await confirm({ title: '这个指标域不参与清理', message: `「${d.label}」里 ${d.flagged} 个待清理的指标会取消标记，回收站里的不动。` })
    if (!ok) return
  }
  saving.value = true
  try {
    if (ruleIsDefault.value) {
      if (d.rule) await metricCleanupApi.removeRule(d.domain)
      toast.success(`「${d.label}」跟默认设置`)
    } else {
      await metricCleanupApi.saveRule({ domain: d.domain, enabled: rule.enabled, idleDays: num(rule.idleDays), graceDays: num(rule.graceDays), retentionDays: num(rule.retentionDays) })
      toast.success(rule.enabled ? `已保存「${d.label}」的单独设置` : `「${d.label}」不参与低频清理`)
    }
    await load()
    syncRule()
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}
async function resetRule() {
  const d = curDomain.value
  const c = data.value?.config
  if (!d?.rule || !c) return
  const ok = await confirm({
    title: '恢复跟默认',
    message: `去掉「${d.label}」的单独设置，按默认：闲置 ${c.idleDays} 天、宽限 ${c.graceDays} 天、回收站保留 ${c.retentionDays} 天。`,
    okText: '恢复跟默认',
  })
  if (!ok) return
  saving.value = true
  try {
    await metricCleanupApi.removeRule(d.domain)
    toast.success(`「${d.label}」恢复跟默认设置`)
    await load()
    syncRule()
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}

const statusText = computed(() => {
  const c = data.value?.config
  if (!c) return ''
  const parts: string[] = []
  if (c.lastRunAt) {
    const s = c.lastStats
    const done = s ? [s.flagged && `标记 ${s.flagged} 个`, s.unflagged && `取消标记 ${s.unflagged} 个`, s.recycled && `移进回收站 ${s.recycled} 个`, s.purged && `彻底删除 ${s.purged} 个`].filter(Boolean).join('、') : ''
    const how = (s?.trigger === 'manual' ? '手动' : '定时') + (s?.domain ? ` · 只查了「${s.domain}」` : '')
    parts.push(`上次检查 ${fmtTime(c.lastRunAt)}（${how}）：${done || '没有变化'}`)
  } else parts.push('还没有检查过')
  if (c.enabled && data.value?.nextRunAt) parts.push(`下次 ${fmtTime(data.value.nextRunAt)}`)
  return parts.join('；')
})

// ---------------- 预览 / 立即执行 ----------------
const runOpen = ref(false)
const runResult = ref<CleanupRun | null>(null)
const running = ref<'' | 'preview' | 'run'>('')
async function preview() {
  running.value = 'preview'
  try {
    runResult.value = await metricCleanupApi.run(true, scope.value)
    runOpen.value = true
  } catch {
    /* 错误已提示 */
  } finally {
    running.value = ''
  }
}
async function runNow() {
  const ok = await confirm({
    title: scope.value === null ? '立即执行低频清理' : `只检查「${scopeName.value}」`,
    message: (scope.value === null ? '按当前设置检查一次' : `按「${scopeName.value}」的规则只检查这个指标域`)
      + '：闲置满期的标记待清理，宽限期已过的移进回收站，回收站里过了保留期的彻底删除。建议先点「预览」看看会发生什么。',
    okText: '执行',
  })
  if (!ok) return
  running.value = 'run'
  try {
    runResult.value = await metricCleanupApi.run(false, scope.value)
    runOpen.value = true
    await load()
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    running.value = ''
  }
}
const runEmpty = computed(() => {
  const r = runResult.value
  return !!r && !r.flag.length && !r.unflag.length && !r.recycle.length && !r.purge.length
})
const runTitle = computed(() => {
  const r = runResult.value
  if (!r) return ''
  const where = r.scope === null || r.scope === undefined ? '' : `「${domainLabel(r.scope)}」`
  return r.dryRun ? `预览：现在检查${where}会发生什么` : `执行结果${where ? ' · ' + where : ''}`
})

// ---------------- 单个指标 ----------------
const busy = ref('')
async function act(key: string, fn: () => Promise<any>, ok: string) {
  busy.value = key
  try {
    await fn()
    toast.success(ok)
    await load()
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    busy.value = ''
  }
}
function keep(m: CleanupMetric) {
  act('keep' + m.id, () => metricCleanupApi.keep(m.id), `「${m.name}」重新计时，${m.idleLimit} 天内没人用才会再被标记`)
}
async function unwhitelist(m: CleanupMetric) {
  const ok = await confirm({
    title: '移出白名单',
    message: `「${m.name}」移出白名单后重新参与低频清理和指标治理。如果已经闲置满 ${m.idleLimit} 天，下次检查会标记待清理（之后还有 ${m.graceDays} 天宽限期）。`,
    okText: '移出白名单',
  })
  if (!ok) return
  act('wl' + m.id, () => metricCleanupApi.removeWhitelist(m.id), `「${m.name}」已移出白名单`)
}
async function recycleNow(m: CleanupMetric) {
  const days = curDomain.value?.policy.retentionDays ?? data.value?.domains.find((d) => d.domain === (m.domain || ''))?.policy.retentionDays ?? data.value?.config.retentionDays ?? 30
  const ok = await confirm({
    title: '移进回收站',
    message: `把「${m.name}」（${m.code}）移进回收站：问数不再命中它，向量索引和物化视图一并删除。${days} 天内可以在回收站里恢复，之后彻底删除。`,
    danger: true,
    okText: '移进回收站',
  })
  if (!ok) return
  act('recycle' + m.id, () => metricCleanupApi.recycle(m.id), `「${m.name}」已移进回收站`)
}
function restore(id: number, name: string) {
  act('restore' + id, () => metricCleanupApi.restore(id), `「${name}」已恢复`)
}
async function purge(id: number, name: string) {
  const ok = await confirm({
    title: '彻底删除',
    message: `从回收站彻底删除「${name}」，删除后不能恢复。`,
    danger: true,
    okText: '彻底删除',
  })
  if (!ok) return
  act('purge' + id, () => metricCleanupApi.purge(id), `「${name}」已彻底删除`)
}

// ---------------- 加入白名单（从列表里点 = 只加这一个；「添加指标」= 搜索多选） ----------------
const wl = reactive({ open: false, fixed: null as CleanupMetric | null, q: '', reason: '', picked: new Set<number>(), list: [] as Metric[], searching: false, busy: false })
let seq = 0
const metricText = (m: Metric) => [m.name, m.code, m.domain, m.caliber].filter(Boolean).join(' ')
async function searchMetrics() {
  const kw = wl.q.trim()
  const my = ++seq
  wl.searching = true
  try {
    // 后端按第一个词粗筛，剩下的词在这里再筛
    const page = await metricApi.list({ q: kw.split(/\s+/)[0] || '', domain: scope.value || undefined, page: 1, size: 100 })
    if (my !== seq) return
    let rows = page.records || []
    if (scope.value === '') rows = rows.filter((m) => !m.domain)
    if (kw) rows = rows.filter((m) => matchWords(metricText(m), kw))
    wl.list = rows
  } catch {
    if (my === seq) wl.list = []
  } finally {
    if (my === seq) wl.searching = false
  }
}
function openWhitelist(m?: CleanupMetric) {
  wl.fixed = m || null
  wl.q = ''
  wl.reason = ''
  wl.picked = new Set(m ? [m.id] : [])
  wl.list = []
  wl.open = true
  if (!m) searchMetrics()
}
function togglePick(id?: number) {
  if (!id) return
  const s = new Set(wl.picked)
  if (s.has(id)) s.delete(id)
  else s.add(id)
  wl.picked = s
}
async function submitWhitelist() {
  if (!wl.picked.size || wl.busy) return
  wl.busy = true
  try {
    const r = await metricCleanupApi.addWhitelist([...wl.picked], wl.reason.trim() || undefined)
    toast.success(r.added ? `已加入白名单 ${r.added} 个${r.skipped ? `，${r.skipped} 个本来就在白名单里` : ''}` : '选中的指标本来就在白名单里')
    wl.open = false
    await load()
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    wl.busy = false
  }
}

// ---------------- 展示 ----------------
const statItems = computed(() => {
  const d = data.value
  const s = d?.stats
  let idleLabel = '闲置满期'
  if (d?.scopePolicy) idleLabel = `闲置满 ${d.scopePolicy.idleDays} 天`
  else if (d && !d.domains.some((x) => x.rule && x.policy.enabled && x.policy.idleDays !== d.config.idleDays)) idleLabel = `闲置满 ${d.config.idleDays} 天`
  return [
    { label: '指标总数', value: s?.total ?? 0, strong: true, title: '' },
    { label: idleLabel, value: s?.idle ?? 0, title: idleLabel === '闲置满期' ? '每个指标按所在指标域的闲置天数算' : '' },
    { label: '待清理', value: s?.flagged ?? 0, warn: (s?.flagged ?? 0) > 0, title: '' },
    { label: '白名单', value: s?.whitelisted ?? 0, title: '' },
    { label: '不参与清理', value: s?.exempt ?? 0, title: '白名单、所在指标域不参与、被定时任务监控、被其他指标依赖' },
    { label: '从未被使用', value: s?.neverUsed ?? 0, title: '' },
    { label: '回收站', value: s?.recycle ?? 0, title: '' },
  ]
})
const showAllIdle = ref(false)
const idleShown = computed(() => (showAllIdle.value ? data.value?.idle || [] : (data.value?.idle || []).slice(0, 10)))
function activeText(m: CleanupMetric) {
  if (!m.activeAt) return '—'
  const kind = m.activeAt === m.lastUsedAt ? '使用' : m.activeAt === m.lastMaintainedAt ? '维护' : '登记'
  const a = ago(m.activeAt)
  // 「3 天前使用」；超过一段时间显示日期时中间空一格：「2025-07-20 登记」
  return /[前刚]/.test(a) ? a + kind : `${a} ${kind}`
}
function ruleOf(m: CleanupMetric) {
  return `按${m.ownRule ? `「${domainLabel(m.domain)}」的单独设置` : '默认设置'}：闲置 ${m.idleLimit} 天算低频，宽限 ${m.graceDays} 天`
}
const opName = (id?: number | null) => (id ? '成员 #' + id : '系统')

onMounted(load)
defineExpose({ load })
</script>

<template>
  <div class="cp">
    <!-- 设置 -->
    <div ref="settingsEl" class="card card-pad">
      <div class="cp-head">
        <div>
          <div class="cp-title"><Archive /> 低频指标自动清理</div>
          <p class="hint cp-desc">
            长期没人用的指标先标记「待清理」，宽限期满移进回收站；回收站保留期内随时可以恢复，过期才彻底删除。
            「使用」指真人问数命中（网页、飞书等通道、对外 MCP，不含评测和 RSI 自动跑的）、试跑口径、定时任务取数；修改指标或点「还要用」也会重新计时。
            可以按指标域分开治理：在「指标域」里选一个域，单独设它的闲置天数、宽限期、回收站保留天数，或者让整个域不参与清理。
            白名单里的、被启用中的定时任务监控的、被其他指标依赖的指标不清理。待清理的指标会在指标列表和治理日报里提醒。
          </p>
        </div>
        <Switch
          v-if="data" :model-value="draft.enabled" :disabled="!canEdit || scope !== null" label="开启"
          :title="scope !== null ? '总开关在「全部指标域」里改' : ''" @update:model-value="draft.enabled = $event"
        />
      </div>
      <template v-if="data">
        <div class="cp-grid">
          <template v-if="scope === null">
            <div class="field">
              <label for="cp-idle">闲置多少天算低频</label>
              <div class="cp-unit"><input id="cp-idle" v-model.number="draft.idleDays" type="number" min="30" max="3650" class="input" :disabled="!canEdit" /><span>天</span></div>
              <div class="hint">连续这么多天没人使用就标记待清理</div>
            </div>
            <div class="field">
              <label for="cp-grace">宽限期</label>
              <div class="cp-unit"><input id="cp-grace" v-model.number="draft.graceDays" type="number" min="0" max="180" class="input" :disabled="!canEdit" /><span>天</span></div>
              <div class="hint">标记后再等这么久才移进回收站；0 = 不等</div>
            </div>
            <div class="field">
              <label for="cp-keep">回收站保留</label>
              <div class="cp-unit"><input id="cp-keep" v-model.number="draft.retentionDays" type="number" min="1" max="365" class="input" :disabled="!canEdit" /><span>天</span></div>
              <div class="hint">期满彻底删除，之前随时可以恢复</div>
            </div>
            <div class="field">
              <label for="cp-time">每天几点检查</label>
              <input id="cp-time" v-model="draft.runTime" type="time" class="input" :disabled="!canEdit" />
              <div class="hint">排在治理日报之前</div>
            </div>
          </template>
          <template v-else>
            <div class="field">
              <label for="cp-idle">闲置多少天算低频</label>
              <div class="cp-unit"><input id="cp-idle" v-model.number="rule.idleDays" type="number" min="30" max="3650" class="input" :placeholder="`跟默认 ${data.config.idleDays}`" :disabled="!canEdit || !rule.enabled" /><span>天</span></div>
              <div class="hint">留空跟默认（{{ data.config.idleDays }} 天）</div>
            </div>
            <div class="field">
              <label for="cp-grace">宽限期</label>
              <div class="cp-unit"><input id="cp-grace" v-model.number="rule.graceDays" type="number" min="0" max="180" class="input" :placeholder="`跟默认 ${data.config.graceDays}`" :disabled="!canEdit || !rule.enabled" /><span>天</span></div>
              <div class="hint">留空跟默认（{{ data.config.graceDays }} 天）；0 = 不等</div>
            </div>
            <div class="field">
              <label for="cp-keep">回收站保留</label>
              <div class="cp-unit"><input id="cp-keep" v-model.number="rule.retentionDays" type="number" min="1" max="365" class="input" :placeholder="`跟默认 ${data.config.retentionDays}`" :disabled="!canEdit || !rule.enabled" /><span>天</span></div>
              <div class="hint">留空跟默认（{{ data.config.retentionDays }} 天）</div>
            </div>
            <div class="field">
              <label for="cp-time">每天几点检查</label>
              <input id="cp-time" :value="draft.runTime" type="time" class="input" disabled />
              <div class="hint">全部指标域统一</div>
            </div>
          </template>
          <div class="field">
            <label>指标域</label>
            <Select :model-value="scopeKey" :options="scopeOptions" label="指标域" :searchable="scopeOptions.length > 8" @update:model-value="changeScope" />
            <div class="hint">{{ domainHint }}</div>
          </div>
        </div>
        <div v-if="curDomain" class="cp-rule">
          <Switch :model-value="rule.enabled" :disabled="!canEdit" label="这个指标域参与低频清理" @update:model-value="rule.enabled = $event" />
          <span class="bold">「{{ curDomain.label }}」参与低频清理</span>
          <span class="small muted">{{ rule.enabled ? '关掉后这个域的指标都不清理，已标记的会取消标记' : '这个域的指标不会被标记，也不会移进回收站' }}</span>
          <span class="spacer" />
          <button v-if="canEdit && curDomain.rule" class="btn btn-sm btn-ghost" :disabled="saving" @click="resetRule"><RotateCcw /> 恢复跟默认</button>
        </div>
        <div class="row wrap" style="gap: 8px">
          <span class="small muted">{{ statusText }}</span>
          <span class="spacer" />
          <template v-if="canEdit">
            <button class="btn btn-sm" :disabled="!!running" :title="scope === null ? '按当前设置检查一次，只看结果、不改动' : '只检查这个指标域，只看结果、不改动'" @click="preview">
              <LoaderCircle v-if="running === 'preview'" class="spin" /><Eye v-else /> 预览
            </button>
            <button class="btn btn-sm" :disabled="!!running || dirty" :title="dirty ? '先保存设置' : scope === null ? '按当前设置立即检查一次' : '只检查这个指标域'" @click="runNow">
              <LoaderCircle v-if="running === 'run'" class="spin" /><Play v-else /> 立即执行
            </button>
            <button class="btn btn-primary btn-sm" :disabled="!dirty || saving" @click="save">{{ scope === null ? '保存设置' : '保存这个指标域的设置' }}</button>
          </template>
        </div>
      </template>
      <div v-else class="skeleton" style="height: 120px" />
    </div>

    <!-- 统计 -->
    <div class="card cp-stats">
      <div v-for="it in statItems" :key="it.label" class="cp-stat" :title="it.title || undefined">
        <div class="cp-stat-l">{{ it.label }}</div>
        <div class="cp-stat-v" :class="{ strong: it.strong, warn: it.warn }">{{ data ? thousands(it.value) : '—' }}</div>
      </div>
    </div>

    <!-- 按指标域治理 -->
    <div v-if="data && scope === null && data.domains.length" class="card">
      <div class="cp-bar">
        <Layers /><div class="cp-title">按指标域治理</div>
        <span class="small muted">每个指标域可以单独设闲置天数、宽限期、回收站保留天数，也可以整个域不参与清理；没有单独设置的跟默认</span>
      </div>
      <div class="table-wrap cp-table">
        <table class="table">
          <thead>
            <tr><th>指标域</th><th class="num">指标</th><th class="num">闲置满期</th><th class="num">待清理</th><th class="num">白名单</th><th class="num">回收站</th><th>清理规则</th><th class="actions">操作</th></tr>
          </thead>
          <tbody>
            <tr v-for="d in data.domains" :key="d.domain">
              <td><span class="bold" :class="{ faint: !d.domain }">{{ d.label }}</span></td>
              <td class="num">{{ d.metrics }}</td>
              <td class="num">{{ d.idle }}</td>
              <td class="num"><span :class="{ 'cp-warn': d.flagged }">{{ d.flagged }}</span></td>
              <td class="num">{{ d.whitelisted }}</td>
              <td class="num">{{ d.recycle }}</td>
              <td>
                <span v-if="!d.policy.enabled" class="tag tag-purple">不参与清理</span>
                <template v-else>
                  <span v-if="d.rule" class="tag tag-blue">单独设置</span>
                  <span v-else class="faint">跟默认</span>
                  <span class="small muted"> 闲置 {{ d.policy.idleDays }} 天 · 宽限 {{ d.policy.graceDays }} 天 · 回收站 {{ d.policy.retentionDays }} 天</span>
                </template>
              </td>
              <td class="actions"><button class="btn btn-sm btn-ghost" @click="focusDomain(d)">{{ canEdit ? '设置' : '查看' }}</button></td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 待清理 -->
    <div class="card">
      <div class="cp-bar">
        <div class="cp-title">待清理</div>
        <span v-if="data?.flagged.length" class="tag tag-orange">{{ data.flagged.length }}</span>
        <span v-if="scopeName" class="tag tag-purple">{{ scopeName }}</span>
        <span class="small muted">宽限期内有人用、有人修改、加进白名单，或者点「还要用」，都会自动取消</span>
        <span class="spacer" />
        <button class="btn btn-sm btn-ghost" title="刷新" :disabled="loading" @click="load"><RefreshCw :class="{ spin: loading }" /></button>
      </div>
      <Empty
        v-if="data && !data.flagged.length" :icon="ShieldCheck" title="没有待清理的指标"
        :description="data.scopePolicy ? (data.scopePolicy.enabled ? `「${scopeName}」闲置满 ${data.scopePolicy.idleDays} 天的指标会在每天检查时被标记，宽限 ${data.scopePolicy.graceDays} 天后移进回收站。` : `「${scopeName}」不参与低频清理。`) : '闲置满期的指标会在每天检查时被标记，宽限期过后移进回收站；每个指标按所在指标域的规则。'"
      />
      <div v-else-if="data" class="table-wrap cp-table">
        <table class="table">
          <thead><tr><th>指标</th><th>所属域</th><th>最近活跃</th><th class="num">闲置</th><th>移进回收站</th><th v-if="canEdit" class="actions">操作</th></tr></thead>
          <tbody>
            <tr v-for="m in data.flagged" :key="m.id">
              <td><div class="cell-main">{{ m.name }}</div><div class="cell-sub">{{ m.code }}</div></td>
              <td :class="{ faint: !m.domain }">{{ domainLabel(m.domain) }}</td>
              <td :title="fmtTime(m.activeAt)">{{ activeText(m) }}</td>
              <td class="num" :title="ruleOf(m)">{{ m.idleDays }} 天</td>
              <td><span class="tag tag-orange">{{ m.cleanupAt }}</span> <span class="small muted">{{ m.daysLeft ? `剩 ${m.daysLeft} 天` : '今天' }}</span></td>
              <td v-if="canEdit" class="actions nowrap">
                <button class="btn btn-sm" :disabled="!!busy" @click="keep(m)"><Undo2 /> 还要用</button>
                <button class="btn btn-sm btn-ghost" :disabled="!!busy" @click="openWhitelist(m)"><Pin /> 加入白名单</button>
                <button class="icon-btn danger" title="立即移进回收站" :disabled="!!busy" @click="recycleNow(m)"><Trash2 /></button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 闲置排行 -->
    <div class="card">
      <div class="cp-bar">
        <div class="cp-title">闲置最久的指标</div>
        <span v-if="scopeName" class="tag tag-purple">{{ scopeName }}</span>
        <span class="small muted">按最近活跃时间排序（最近一次使用、维护或登记）；「距离标记」按所在指标域的规则算</span>
      </div>
      <Empty v-if="data && !data.idle.length" :icon="Archive" title="没有指标" />
      <div v-else-if="data" class="table-wrap cp-table">
        <table class="table">
          <thead>
            <tr>
              <th>指标</th><th v-if="scope === null">所属域</th><th>状态</th><th class="num">使用次数</th><th>最近使用</th><th>最近活跃</th>
              <th class="num">闲置</th><th>距离标记</th><th>保护</th><th v-if="canEdit" class="actions">操作</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="m in idleShown" :key="m.id">
              <td><div class="cell-main">{{ m.name }}</div><div class="cell-sub">{{ m.code }}</div></td>
              <td v-if="scope === null" :class="{ faint: !m.domain }">{{ domainLabel(m.domain) }}</td>
              <td>{{ labelOf(METRIC_STATUS, m.status) }}</td>
              <td class="num">{{ thousands(m.useCount) }}</td>
              <td :title="fmtTime(m.lastUsedAt)">{{ m.lastUsedAt ? ago(m.lastUsedAt) : '从未' }}</td>
              <td :title="fmtTime(m.activeAt)">{{ activeText(m) }}</td>
              <td class="num">{{ m.idleDays }} 天</td>
              <td :title="m.exemptReason ? m.exemptReason : ruleOf(m)">
                <span v-if="m.exemptReason" class="faint">不清理</span>
                <span v-else-if="!m.daysToFlag" class="tag tag-orange">下次检查标记</span>
                <span v-else>{{ m.daysToFlag }} 天后</span>
              </td>
              <td>
                <span v-if="m.exemptKind" class="tag" :class="EXEMPT_KINDS[m.exemptKind]?.tag" :title="m.exemptReason">{{ EXEMPT_KINDS[m.exemptKind]?.label || '不清理' }}</span>
                <span v-else class="faint">—</span>
              </td>
              <td v-if="canEdit" class="actions nowrap">
                <button v-if="m.whitelisted" class="btn btn-sm btn-ghost" :disabled="!!busy" @click="unwhitelist(m)"><PinOff /> 移出白名单</button>
                <button v-else class="btn btn-sm btn-ghost" :disabled="!!busy" @click="openWhitelist(m)"><Pin /> 加入白名单</button>
                <button v-if="!m.exemptReason" class="icon-btn danger" title="立即移进回收站" :disabled="!!busy" @click="recycleNow(m)"><Trash2 /></button>
              </td>
            </tr>
          </tbody>
        </table>
        <div v-if="(data.idle.length || 0) > 10" class="cp-more">
          <button class="link-btn small" @click="showAllIdle = !showAllIdle">{{ showAllIdle ? '收起' : `展开全部 ${data.idle.length} 个` }}</button>
        </div>
      </div>
    </div>

    <!-- 指标白名单 -->
    <div class="card">
      <div class="cp-bar">
        <ListChecks /><div class="cp-title">指标白名单</div>
        <span v-if="data?.whitelist.length" class="tag tag-blue">{{ data.whitelist.length }}</span>
        <span v-if="scopeName" class="tag tag-purple">{{ scopeName }}</span>
        <span class="small muted">白名单里的指标不参与低频清理，治理日报的「待治理」不列它，自动解析也不会改它</span>
        <span class="spacer" />
        <button v-if="canEdit" class="btn btn-sm" @click="openWhitelist()"><Plus /> 添加指标</button>
      </div>
      <Empty
        v-if="data && !data.whitelist.length" :icon="ListChecks" title="白名单是空的"
        description="重要但很少被问到的指标（比如年报、监管报送才用的），加进白名单就不会被自动清理。"
      />
      <div v-else-if="data" class="table-wrap cp-table">
        <table class="table">
          <thead><tr><th>指标</th><th v-if="scope === null">所属域</th><th>原因</th><th>加入人</th><th>加入时间</th><th v-if="canEdit" class="actions">操作</th></tr></thead>
          <tbody>
            <tr v-for="m in data.whitelist" :key="m.id">
              <td><div class="cell-main">{{ m.name }}</div><div class="cell-sub">{{ m.code }}</div></td>
              <td v-if="scope === null" :class="{ faint: !m.domain }">{{ domainLabel(m.domain) }}</td>
              <td style="max-width: 320px">{{ m.whitelistReason || '—' }}</td>
              <td>{{ m.whitelistedByName || (m.whitelistedBy ? opName(m.whitelistedBy) : '—') }}</td>
              <td :title="fmtTime(m.whitelistedAt)">{{ m.whitelistedAt ? ago(m.whitelistedAt) : '原「长期保留」' }}</td>
              <td v-if="canEdit" class="actions nowrap">
                <button class="btn btn-sm btn-ghost" :disabled="!!busy" @click="unwhitelist(m)"><PinOff /> 移出白名单</button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 回收站 -->
    <div class="card">
      <div class="cp-bar">
        <div class="cp-title">回收站</div>
        <span v-if="data?.recycle.length" class="tag">{{ data.recycle.length }}</span>
        <span v-if="scopeName" class="tag tag-purple">{{ scopeName }}</span>
        <span class="small muted">恢复后按原来的定义重新登记（编码被占用时换新编码），引用它的定时任务改指向恢复后的指标</span>
      </div>
      <Empty v-if="data && !data.recycle.length" :icon="Trash2" title="回收站是空的" />
      <div v-else-if="data" class="table-wrap cp-table">
        <table class="table">
          <thead><tr><th>指标</th><th v-if="scope === null">所属域</th><th>清理原因</th><th>移进时间</th><th>彻底删除</th><th v-if="canEdit" class="actions">操作</th></tr></thead>
          <tbody>
            <tr v-for="r in data.recycle" :key="r.id">
              <td :title="r.caliber || r.caliberSql || ''"><div class="cell-main">{{ r.name }}</div><div class="cell-sub">{{ r.code }}</div></td>
              <td v-if="scope === null" :class="{ faint: !r.domain }">{{ domainLabel(r.domain) }}</td>
              <td style="max-width: 320px">{{ r.reason || '—' }}<div class="tiny muted">{{ r.deletedBy ? (r.deletedByName || opName(r.deletedBy)) + ' 手动操作' : '自动清理' }}</div></td>
              <td :title="fmtTime(r.deletedAt)">{{ ago(r.deletedAt) }}</td>
              <td>{{ r.purgeAt }} <span class="small muted">{{ r.daysLeft ? `剩 ${r.daysLeft} 天` : '今天' }}</span></td>
              <td v-if="canEdit" class="actions nowrap">
                <button class="btn btn-sm" :disabled="!!busy" @click="restore(r.id, r.name)"><RotateCcw /> 恢复</button>
                <button class="icon-btn danger" title="彻底删除" :disabled="!!busy" @click="purge(r.id, r.name)"><Trash2 /></button>
              </td>
            </tr>
          </tbody>
        </table>
      </div>
    </div>

    <!-- 清理记录 -->
    <div class="card">
      <div class="cp-bar"><History /><div class="cp-title">清理记录</div><span class="small muted">最近 50 条，全部指标域</span></div>
      <Empty v-if="data && !data.logs.length" :icon="History" title="还没有清理记录" />
      <ul v-else-if="data" class="cp-logs">
        <li v-for="l in data.logs" :key="l.id">
          <span class="muted nowrap" :title="fmtTime(l.createdAt)">{{ fmtTime(l.createdAt) }}</span>
          <span class="tag" :class="CLEANUP_ACTIONS[l.action]?.tag">{{ CLEANUP_ACTIONS[l.action]?.label || l.action }}</span>
          <span class="bold">{{ l.name }}</span><span class="tiny faint">{{ l.code }}</span>
          <span class="muted cp-log-d" :title="l.detail || ''">{{ l.detail }}</span>
          <span class="tiny faint nowrap">{{ l.operatorId ? l.operatorName || opName(l.operatorId) : '系统' }}</span>
        </li>
      </ul>
    </div>

    <!-- 预览 / 执行结果 -->
    <Modal :open="runOpen" :title="runTitle" width="760px" @close="runOpen = false">
      <template v-if="runResult">
        <div class="small muted" style="margin-bottom: 10px">
          共 {{ runResult.stats.total }} 个指标，闲置满期 {{ runResult.stats.idle }} 个，不参与清理 {{ runResult.stats.exempt }} 个。
        </div>
        <Empty v-if="runEmpty" :icon="ShieldCheck" :title="runResult.dryRun ? '现在检查不会有任何变化' : '没有变化'" />
        <template v-else>
          <div v-if="runResult.flag.length" class="cp-sec">
            <div class="bold">{{ runResult.dryRun ? '会标记待清理' : '已标记待清理' }}（{{ runResult.flag.length }}）</div>
            <div v-for="m in runResult.flag" :key="m.id" class="cp-line">{{ m.name }} <span class="faint">{{ m.code }} · {{ domainLabel(m.domain) }}</span> · 闲置 {{ m.idleDays }} 天 · {{ m.cleanupAt }} 移进回收站</div>
          </div>
          <div v-if="runResult.recycle.length" class="cp-sec">
            <div class="bold danger-text">{{ runResult.dryRun ? '会移进回收站' : '已移进回收站' }}（{{ runResult.recycle.length }}）</div>
            <div v-for="m in runResult.recycle" :key="m.id" class="cp-line">{{ m.name }} <span class="faint">{{ m.code }} · {{ domainLabel(m.domain) }}</span> · {{ m.reason }}</div>
          </div>
          <div v-if="runResult.unflag.length" class="cp-sec">
            <div class="bold">{{ runResult.dryRun ? '会取消标记' : '已取消标记' }}（{{ runResult.unflag.length }}）</div>
            <div v-for="m in runResult.unflag" :key="m.id" class="cp-line">{{ m.name }} <span class="faint">{{ m.code }}</span> · {{ m.reason }}</div>
          </div>
          <div v-if="runResult.purge.length" class="cp-sec">
            <div class="bold danger-text">{{ runResult.dryRun ? '会从回收站彻底删除' : '已从回收站彻底删除' }}（{{ runResult.purge.length }}）</div>
            <div v-for="p in runResult.purge" :key="p.id" class="cp-line">{{ p.name }} <span class="faint">{{ p.code }}</span></div>
          </div>
        </template>
      </template>
      <template #footer>
        <button v-if="runResult?.dryRun && canEdit && !runEmpty" class="btn" :disabled="!!running || dirty" @click="runOpen = false; runNow()"><Play /> 按这个结果执行</button>
        <button class="btn btn-primary" @click="runOpen = false">关闭</button>
      </template>
    </Modal>

    <!-- 加入白名单 -->
    <Modal :open="wl.open" :title="wl.fixed ? '加入白名单' : '添加指标到白名单'" width="640px" @close="wl.open = false">
      <p v-if="wl.fixed" class="small" style="margin: 0 0 4px">
        把「<b>{{ wl.fixed.name }}</b>」（{{ wl.fixed.code }}）加入白名单：不参与低频清理，治理日报的「待治理」不列它，自动解析也不会改它。<template v-if="wl.fixed.cleanupAt">它现在是待清理，加入后会取消标记。</template>
      </p>
      <template v-else>
        <SearchInput v-model="wl.q" placeholder="搜索指标：名称、编码、口径，空格分隔多个词" width="100%" @search="searchMetrics" />
        <div class="small muted wl-meta">
          <span>{{ scopeName ? `只列「${scopeName}」的指标` : '全部指标域' }}，最多 100 个</span>
          <span class="spacer" />
          <span>已选 <b>{{ wl.picked.size }}</b> 个</span>
        </div>
        <div class="wl-list">
          <div v-if="wl.searching && !wl.list.length" class="skeleton" style="height: 120px; margin: 8px" />
          <Empty
            v-else-if="!wl.list.length" :icon="Search" :title="wl.q.trim() ? '没有匹配的指标' : '没有指标'"
            :description="wl.q.trim() ? `名称、编码、口径里都没有「${wl.q.trim()}」。` : ''"
          />
          <template v-else>
            <label v-for="m in wl.list" :key="m.id" class="wl-row" :class="{ off: m.keepForever }">
              <input type="checkbox" :checked="!!m.keepForever || wl.picked.has(m.id || 0)" :disabled="!!m.keepForever" @change="togglePick(m.id)" />
              <span class="wl-name ellipsis"><template v-for="(s, i) in markWords(m.name, wl.q)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template></span>
              <span class="tiny faint nowrap">{{ m.code }}</span>
              <span class="spacer" />
              <span class="tag" :class="{ faint: !m.domain }">{{ domainLabel(m.domain) }}</span>
              <span v-if="m.keepForever" class="tag tag-blue">已在白名单</span>
              <span v-else-if="m.cleanupAt" class="tag tag-orange">待清理</span>
            </label>
          </template>
        </div>
      </template>
      <div class="field" style="margin-top: 12px">
        <label for="wl-reason">原因（选填）</label>
        <input id="wl-reason" v-model="wl.reason" class="input" maxlength="200" placeholder="比如：年报才用、监管报送口径" />
      </div>
      <template #footer>
        <button class="btn" @click="wl.open = false">取消</button>
        <button class="btn btn-primary" :disabled="!wl.picked.size || wl.busy" @click="submitWhitelist">
          <LoaderCircle v-if="wl.busy" class="spin" /> 加入白名单<template v-if="!wl.fixed && wl.picked.size">（{{ wl.picked.size }}）</template>
        </button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.cp { display: flex; flex-direction: column; gap: 14px; }
.cp-head { display: flex; gap: 16px; align-items: flex-start; justify-content: space-between; margin-bottom: 8px; }
.cp-title { display: flex; align-items: center; gap: 6px; font-weight: 650; font-size: calc(var(--fs) + 1px); }
.cp-title svg, .cp-bar > svg { width: 16px; height: 16px; color: var(--primary-text); }
.cp-desc { margin: 6px 0 0; line-height: 1.7; max-width: 900px; }
.cp-grid { display: grid; grid-template-columns: repeat(4, minmax(0, 190px)) minmax(0, 260px); gap: 16px; margin-top: 6px; }
.cp-unit { display: flex; align-items: center; gap: 6px; }
.cp-unit .input { flex: 1; min-width: 0; }
.cp-unit span { color: var(--text-3); }
.cp-rule { display: flex; align-items: center; flex-wrap: wrap; gap: 10px; padding: 10px 12px; margin: 2px 0 12px; border: 1px solid var(--divider); border-radius: var(--radius-sm); background: var(--bg-muted); }
.cp-stats { display: grid; grid-template-columns: repeat(7, 1fr); padding: 6px 4px; }
.cp-stat { padding: 8px 16px; min-width: 0; }
.cp-stat + .cp-stat { border-left: 1px solid var(--divider); }
.cp-stat-l { font-size: calc(var(--fs) - 1px); color: var(--text-3); white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.cp-stat-v { font-size: calc(var(--fs) + 7px); font-weight: 600; margin-top: 1px; }
.cp-stat-v.strong { font-size: calc(var(--fs) + 9px); }
.cp-stat-v.warn, .cp-warn { color: var(--orange-text); }
.cp-warn { font-weight: 600; }
.cp-bar { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; padding: 12px 14px; border-bottom: 1px solid var(--divider); }
.cp-table { border: none; border-radius: 0; box-shadow: none; }
.cp-table .actions { display: flex; gap: 6px; justify-content: flex-end; align-items: center; }
.cp-more { padding: 8px 14px; border-top: 1px solid var(--divider); }
.cp-logs { list-style: none; margin: 0; padding: 6px 0; max-height: 360px; overflow: auto; }
.cp-logs li { display: flex; align-items: center; gap: 8px; padding: 6px 14px; font-size: calc(var(--fs) - 0.5px); }
.cp-logs li + li { border-top: 1px solid var(--divider); }
.cp-log-d { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.cp-sec { margin-bottom: 14px; }
.cp-line { padding: 3px 0 3px 12px; border-left: 2px solid var(--border); margin-top: 4px; font-size: calc(var(--fs) - 0.5px); }
.wl-meta { display: flex; align-items: center; gap: 8px; margin: 8px 0 6px; }
.wl-list { border: 1px solid var(--divider); border-radius: var(--radius-sm); max-height: 320px; overflow: auto; }
.wl-row { display: flex; align-items: center; gap: 8px; padding: 7px 12px; cursor: pointer; }
.wl-row + .wl-row { border-top: 1px solid var(--divider); }
.wl-row:hover { background: var(--bg-hover); }
.wl-row.off { cursor: default; opacity: 0.7; }
.wl-name { min-width: 0; max-width: 260px; font-weight: 550; }
mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
@media (max-width: 1200px) {
  .cp-grid { grid-template-columns: 1fr 1fr; }
  .cp-stats { grid-template-columns: repeat(4, 1fr); }
  .cp-stat:nth-child(5) { border-left: none; }
}
</style>
