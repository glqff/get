<script setup lang="ts">
/**
 * AI 读取 SQL 登记指标：粘贴一段取数 SQL → AI 识别其中的指标（口径、维度、来源表）→ 逐条确认/修改 → 批量登记。
 * 派生/复合指标会带上 AI 匹配的依赖（指标血缘）：可以是已有指标，也可以是这次一起识别出来的指标；确认时可删可补。
 */
import { computed, reactive, ref, watch } from 'vue'
import { AlertTriangle, ArrowLeft, ChevronDown, ChevronRight, LoaderCircle, Sparkles, X } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import { toast } from '@/components/ui/toast'
import { METRIC_TYPES, PERIODS, asList, labelOf, metricApi, splitList, type Metric, type MetricOption } from '@/api/metric'
import type { McpOption } from '@/api/mcp'

/** 一条依赖：已有指标（id），或这次一起识别出来的另一条草稿（draftUid） */
interface DepRef {
  key: string
  id?: number
  name?: string
  code?: string
  draftUid?: number
}

interface Draft {
  uid: number
  checked: boolean
  open: boolean
  error: string
  name: string
  code: string
  metricType: string
  unit: string
  period: string
  domain: string
  securityLevel: string
  dimensionsText: string
  sourceTablesText: string
  caliber: string
  caliberSql: string
  timeColumn: string
  synonyms: string[]
  pluginId: number | null
  /** 空间里已有同名/同编码指标时它的 id（这条不勾选时，依赖它的指标改为依赖已有的那个） */
  existsId: number | null
  deps: DepRef[]
}

/** 各类型能依赖的类型：派生指标基于原子指标（最多一个），复合指标依赖派生指标 */
const NEED: Record<string, string> = { derived: 'atomic', composite: 'derived' }

const props = defineProps<{ open: boolean; servers: McpOption[] }>()
const emit = defineEmits<{ close: []; done: [] }>()

const SQL_PH = "SELECT dt, channel,\n       COUNT(DISTINCT order_id) AS order_cnt,\n       SUM(pay_amount) AS gmv\nFROM dw.orders\nWHERE dt >= '2026-01-01'\nGROUP BY dt, channel"

const step = ref<'input' | 'drafts'>('input')
const form = reactive({ sql: '', hint: '', pluginId: null as number | null })
const running = ref(false)
const saving = ref(false)
const drafts = ref<Draft[]>([])
let seq = 0

const serverOptions = computed(() => props.servers.map((s) => ({ label: s.name, value: s.id as number | null, sub: s.dsType })))
const selected = computed(() => drafts.value.filter((d) => d.checked))
const allChecked = computed(() => drafts.value.length > 0 && drafts.value.every((d) => d.checked))

watch(() => props.open, (v) => {
  if (!v) return
  step.value = 'input'
  drafts.value = []
  form.sql = ''
  form.hint = ''
  form.pluginId = props.servers.length === 1 ? props.servers[0].id : form.pluginId
}, { immediate: true })

/** 后端草稿字段可能是驼峰也可能是下划线，统一成表单结构 */
function normalize(d: any): Draft {
  return {
    uid: ++seq,
    checked: true,
    open: false,
    error: '',
    name: String(d?.name || '').trim(),
    code: String(d?.code || '').trim(),
    metricType: d?.metricType || d?.metric_type || 'atomic',
    unit: d?.unit || '',
    period: d?.period || 'day',
    domain: d?.domain || '',
    securityLevel: d?.securityLevel || d?.security_level || 'L1',
    dimensionsText: asList(d?.dimensions).join(', '),
    sourceTablesText: asList(d?.sourceTables ?? d?.source_tables).join(', '),
    caliber: d?.caliber || '',
    caliberSql: d?.caliberSql || d?.caliber_sql || '',
    timeColumn: d?.timeColumn || d?.time_column || '',
    synonyms: asList(d?.synonyms),
    pluginId: d?.pluginId ?? d?.plugin_id ?? form.pluginId,
    existsId: d?.existsId != null ? Number(d.existsId) : null,
    deps: [],
  }
}

/** 后端给的依赖：{id, code, name}（已有指标）或 {index}（草稿下标）→ 统一成 DepRef */
function toDeps(raw: any, all: Draft[]): DepRef[] {
  const out: DepRef[] = []
  for (const x of Array.isArray(raw) ? raw : []) {
    if (x?.id != null) out.push({ key: 'm:' + x.id, id: Number(x.id), name: String(x.name || ''), code: String(x.code || '') })
    else if (x?.index != null && all[Number(x.index)]) out.push({ key: 'd:' + all[Number(x.index)].uid, draftUid: all[Number(x.index)].uid })
  }
  return out
}

async function run() {
  if (!form.sql.trim()) return toast.warning('请先粘贴一段取数 SQL')
  running.value = true
  try {
    const r = await metricApi.aiRegister({ sql: form.sql.trim(), pluginId: form.pluginId, hint: form.hint.trim() || undefined })
    const raw: any[] = Array.isArray(r?.metrics) ? r.metrics : []
    const list = raw.map(normalize)
    raw.forEach((x, i) => { list[i].deps = toDeps(x?.deps, list) })
    optsLoaded.value = false  // 每次重新识别都刷新一次可选的已有指标（可能刚登记过新的）
    drafts.value = list
    if (!drafts.value.length) return toast.warning('没有从这段 SQL 里识别出指标，可以补充说明后再试一次')
    drafts.value[0].open = drafts.value.length === 1
    step.value = 'drafts'
    if (list.some((d) => NEED[d.metricType])) loadOptions()
  } catch {
    /* 错误已提示 */
  } finally {
    running.value = false
  }
}

function toggleAll() {
  const v = !allChecked.value
  drafts.value.forEach((d) => { d.checked = v })
}

// ------------------------------------------------------------------ 依赖（指标血缘）

const atomicOpts = ref<MetricOption[]>([])
const derivedOpts = ref<MetricOption[]>([])
const optsLoaded = ref(false)
let optsBusy = false
async function loadOptions() {
  if (optsLoaded.value || optsBusy) return
  optsBusy = true
  try {
    const [a, d] = await Promise.all([metricApi.options('atomic'), metricApi.options('derived')])
    atomicOpts.value = a || []
    derivedOpts.value = d || []
    optsLoaded.value = true
  } catch {
    /* 错误已提示；下次展开再试 */
  } finally {
    optsBusy = false
  }
}

// 展开了派生/复合指标（或把类型改成了它们）时再拉可选的已有指标
watch(() => drafts.value.some((d) => d.open && NEED[d.metricType]), (v) => { if (v) loadOptions() })

const byUid = computed(() => new Map(drafts.value.map((d) => [d.uid, d] as const)))
/** 当前类型下生效的依赖：原子指标没有依赖；派生指标只取一个 */
const depsOf = (d: Draft) => (!NEED[d.metricType] ? [] : d.metricType === 'derived' ? d.deps.slice(0, 1) : d.deps)

/** 依赖在界面上的样子；off=这条依赖不会生效（引用的指标没勾选、类型对不上或已删掉） */
function depView(d: Draft, r: DepRef): { name: string; note: string; title: string; off: boolean } {
  if (r.id != null) return { name: r.name || `#${r.id}`, note: '', title: `已有指标${r.code ? ' · ' + r.code : ''}`, off: false }
  const t = byUid.value.get(r.draftUid as number)
  if (!t) return { name: '（已移除）', note: '', title: '', off: true }
  const name = t.name.trim() || '（未命名指标）'
  if (t.metricType !== NEED[d.metricType]) {
    return { name, note: '类型不符', title: `${labelOf(METRIC_TYPES, d.metricType)}指标只能依赖${labelOf(METRIC_TYPES, NEED[d.metricType])}指标，这条不会生效`, off: true }
  }
  if (!t.checked) {
    return t.existsId
      ? { name, note: '已有', title: '这条没勾选，会改为依赖空间里已有的同名指标', off: false }
      : { name, note: '未勾选', title: '这条没勾选、不会登记，这个依赖不会生效', off: true }
  }
  return { name, note: '本次', title: '和这个指标一起登记，会先登记它', off: false }
}

function addOptions(d: Draft) {
  const need = NEED[d.metricType]
  if (!need) return []
  const taken = new Set(depsOf(d).map((r) => r.key))
  const mine = drafts.value
    .filter((x) => x.uid !== d.uid && x.metricType === need && x.name.trim() && !taken.has('d:' + x.uid))
    .map((x) => ({ label: x.name.trim(), value: 'd:' + x.uid, sub: x.checked ? '本次识别' : '本次识别 · 未勾选' }))
  const existing = (need === 'atomic' ? atomicOpts.value : derivedOpts.value)
    .filter((o) => !taken.has('m:' + o.id))
    .map((o) => ({ label: o.name, value: 'm:' + o.id, sub: [o.code, o.domain || '未分类'].join(' · ') }))
  return [...mine, ...existing]
}

function addDep(d: Draft, key: string | null) {
  if (!key || depsOf(d).some((r) => r.key === key)) return
  let ref: DepRef | null = null
  if (key.startsWith('d:')) ref = { key, draftUid: Number(key.slice(2)) }
  else {
    const o = [...atomicOpts.value, ...derivedOpts.value].find((x) => 'm:' + x.id === key)
    if (o) ref = { key, id: o.id, name: o.name, code: o.code }
  }
  if (!ref) return
  // 派生指标只基于一个原子指标：选新的就替换
  d.deps = d.metricType === 'derived' ? [ref] : [...depsOf(d), ref]
}

function removeDep(d: Draft, key: string) {
  d.deps = d.deps.filter((r) => r.key !== key)
}

/** 提交时的依赖：已有指标给 id；一起登记的给它在这批里的下标（pos）；没勾选但空间里已有同名的，给已有那个的 id */
function depPayload(d: Draft, pos: Map<number, number>) {
  const ids: number[] = []
  const batch: number[] = []
  for (const r of depsOf(d)) {
    if (r.id != null) {
      if (!ids.includes(r.id)) ids.push(r.id)
      continue
    }
    const t = byUid.value.get(r.draftUid as number)
    if (!t || t.metricType !== NEED[d.metricType]) continue
    if (t.checked && pos.has(t.uid)) batch.push(pos.get(t.uid) as number)
    else if (!t.checked && t.existsId && !ids.includes(t.existsId)) ids.push(t.existsId)
  }
  return { ids, batch }
}

function toMetric(d: Draft, pos: Map<number, number>): Metric {
  const m: Metric = {
    name: d.name.trim(),
    metricType: d.metricType,
    unit: d.unit.trim() || null,
    period: d.period,
    domain: d.domain.trim() || null,
    securityLevel: d.securityLevel,
    dimensions: splitList(d.dimensionsText),
    sourceTables: splitList(d.sourceTablesText),
    caliber: d.caliber.trim() || null,
    caliberSql: d.caliberSql.trim() || null,
    pluginId: d.pluginId,
    timeColumn: d.timeColumn.trim() || null,
    synonyms: [...d.synonyms],
    status: 'active',
    source: 'sql_import',
  }
  if (d.code.trim()) m.code = d.code.trim()
  const { ids, batch } = depPayload(d, pos)
  m.dependsOn = ids
  if (batch.length) m.dependsOnBatch = batch
  return m
}

async function submit() {
  const list = selected.value
  if (!list.length) return toast.warning('请至少勾选一个指标')
  const bad = list.find((d) => !d.name.trim())
  if (bad) {
    bad.open = true
    return toast.warning('有指标没有填写名称')
  }
  const badCode = list.find((d) => d.code.trim() && !/^[A-Za-z][A-Za-z0-9_]{1,62}$/.test(d.code.trim()))
  if (badCode) {
    badCode.open = true
    return toast.warning(`「${badCode.name}」的编码不合法：须以字母开头，只能包含字母、数字、下划线（或留空自动生成）`)
  }
  saving.value = true
  try {
    const pos = new Map(list.map((d, i) => [d.uid, i] as const))
    const r = await metricApi.batch(list.map((d) => toMetric(d, pos)), 'sql_import')
    const saved = Array.isArray(r?.saved) ? r.saved : []
    const failed = Array.isArray(r?.failed) ? r.failed : []
    // 按下标对回草稿（同名的也不会认错）
    const savedOf = new Map<number, Metric>()
    saved.forEach((m) => { const d = m?.batchIndex != null ? list[m.batchIndex] : undefined; if (d) savedOf.set(d.uid, m) })
    list.forEach((d, i) => {
      d.error = failed.find((f) => (f?.batchIndex != null ? f.batchIndex === i : f?.name === d.name.trim()))?.error || ''
    })
    if (saved.length) toast.success(`已登记 ${saved.length} 个指标`)
    if (failed.length) toast.error(`${failed.length} 个指标登记失败：${failed.map((f) => f?.name).join('、')}`)
    if (saved.length) emit('done')
    // 成功的从列表里移除，失败的留下来改了再试；留下的指标如果依赖刚登记成功的，改成依赖登记好的那个
    drafts.value = drafts.value.filter((d) => !savedOf.has(d.uid) && (!d.checked || !!d.error))
    drafts.value.forEach((d) => {
      d.deps = d.deps.map((x) => {
        const m = x.draftUid != null ? savedOf.get(x.draftUid) : undefined
        return m?.id != null ? { key: 'm:' + m.id, id: m.id, name: m.name, code: m.code } : x
      })
      if (d.error) d.open = true
    })
    if (!drafts.value.length) emit('close')
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal
    :open="open" title="AI 读取 SQL 登记指标"
    :subtitle="step === 'input' ? '粘贴报表或取数用的 SQL，AI 会识别其中的指标、口径、维度和来源表，确认后登记到指标库。' : '检查 AI 识别的结果，可展开修改；勾选后批量登记，来源标记为「SQL 导入」。'"
    width="860px" :mask-closable="false" @close="emit('close')"
  >
    <!-- 第一步：输入 SQL -->
    <template v-if="step === 'input'">
      <div class="form-row">
        <div class="field">
          <label>数据源</label>
          <Select v-model="form.pluginId" :options="serverOptions" placeholder="默认数据源" clearable />
          <span class="hint">用于确定 SQL 方言，并作为这些指标的默认数据源。</span>
        </div>
        <div class="field">
          <label for="ai-hint">补充说明（可选）</label>
          <input id="ai-hint" v-model="form.hint" class="input" placeholder="例如：金额单位是分；只登记工单相关的指标" maxlength="500" />
        </div>
      </div>
      <div class="field" style="margin-bottom: 0">
        <label for="ai-sql">SQL <span class="req">*</span></label>
        <textarea
          id="ai-sql" v-model="form.sql" class="textarea mono sql" rows="14" spellcheck="false" :disabled="running" :placeholder="SQL_PH"
        />
        <span class="hint">一段 SQL 里可以有多个指标（多个聚合列），AI 会分别登记。识别通常需要 10~60 秒。</span>
      </div>
    </template>

    <!-- 第二步：确认草稿 -->
    <template v-else>
      <div class="row" style="margin-bottom: 10px">
        <label class="check"><input type="checkbox" :checked="allChecked" @change="toggleAll" /><span>全选</span></label>
        <span class="small muted">识别出 {{ drafts.length }} 个指标，已选 {{ selected.length }} 个</span>
        <span class="spacer" />
        <span class="tiny muted">同名或同编码的指标已存在时不会覆盖人工维护的内容</span>
      </div>
      <div class="drafts">
        <div v-for="d in drafts" :key="d.uid" class="draft" :class="{ on: d.checked, bad: !!d.error }">
          <div class="draft-head">
            <input type="checkbox" v-model="d.checked" :aria-label="'选择指标 ' + d.name" />
            <button type="button" class="draft-toggle" :aria-expanded="d.open" @click="d.open = !d.open">
              <ChevronDown v-if="d.open" /><ChevronRight v-else />
              <span class="bold ellipsis">{{ d.name || '（未命名指标）' }}</span>
              <span class="tag tag-blue">{{ labelOf(METRIC_TYPES, d.metricType) }}</span>
              <span v-if="d.unit" class="tag">{{ d.unit }}</span>
              <span v-if="d.code" class="tag tag-mono">{{ d.code }}</span>
            </button>
          </div>
          <div v-if="!d.open" class="draft-sub small muted clamp-2">{{ d.caliber || '没有识别出业务口径，建议展开补充' }}</div>
          <!-- 依赖（指标血缘）：收起时只读展示 -->
          <div v-if="!d.open && NEED[d.metricType]" class="dep-line">
            <span class="tiny muted">{{ d.metricType === 'derived' ? '基于' : '依赖' }}</span>
            <template v-if="depsOf(d).length">
              <span
                v-for="r in depsOf(d)" :key="r.key" class="dep-chip ro" :class="{ off: depView(d, r).off }" :title="depView(d, r).title"
              >
                <span class="ellipsis">{{ depView(d, r).name }}</span>
                <span v-if="depView(d, r).note" class="dep-note">{{ depView(d, r).note }}</span>
              </span>
            </template>
            <span v-else-if="d.metricType === 'composite'" class="tiny dep-warn">没匹配到派生指标，展开可以补上，也可以登记后在指标管理里编辑</span>
            <span v-else class="tiny muted">没匹配到原子指标（可不填）</span>
          </div>
          <div v-if="d.error" class="notice notice-danger" style="margin: 8px 0 0"><AlertTriangle />{{ d.error }}</div>

          <div v-if="d.open" class="draft-body">
            <div class="form-row">
              <div class="field">
                <label :for="'d-name-' + d.uid">指标名称 <span class="req">*</span></label>
                <input :id="'d-name-' + d.uid" v-model="d.name" class="input" maxlength="128" />
              </div>
              <div class="field">
                <label :for="'d-code-' + d.uid">编码</label>
                <input :id="'d-code-' + d.uid" v-model="d.code" class="input mono" placeholder="留空自动生成（m_xxx）" maxlength="64" />
              </div>
            </div>
            <div class="form-row-4">
              <div class="field"><label>类型</label><Select v-model="d.metricType" :options="METRIC_TYPES" /></div>
              <div class="field">
                <label :for="'d-unit-' + d.uid">单位</label>
                <input :id="'d-unit-' + d.uid" v-model="d.unit" class="input" placeholder="元 / % / 笔" maxlength="32" />
              </div>
              <div class="field"><label>周期</label><Select v-model="d.period" :options="PERIODS" /></div>
              <div class="field">
                <label :for="'d-domain-' + d.uid">所属域</label>
                <input :id="'d-domain-' + d.uid" v-model="d.domain" class="input" maxlength="64" />
              </div>
            </div>
            <!-- 依赖（指标血缘）：派生指标基于哪个原子指标；复合指标由哪些派生指标计算 -->
            <div v-if="NEED[d.metricType]" class="field">
              <label>{{ d.metricType === 'derived' ? '基于的原子指标' : '依赖的派生指标' }}</label>
              <div class="dep-box">
                <span v-for="r in depsOf(d)" :key="r.key" class="dep-chip" :class="{ off: depView(d, r).off }" :title="depView(d, r).title">
                  <span class="ellipsis">{{ depView(d, r).name }}</span>
                  <span v-if="depView(d, r).note" class="dep-note">{{ depView(d, r).note }}</span>
                  <button type="button" class="dep-x" :aria-label="'移除依赖 ' + depView(d, r).name" @click="removeDep(d, r.key)"><X /></button>
                </span>
                <div class="dep-add">
                  <Select
                    :model-value="null" :options="addOptions(d)" size="sm" searchable
                    :label="d.metricType === 'derived' ? '选择基于的原子指标' : '添加依赖的派生指标'"
                    :placeholder="d.metricType === 'derived' ? (depsOf(d).length ? '更换' : '选择原子指标（可不选）') : (depsOf(d).length ? '继续添加' : '选择参与计算的派生指标')"
                    @update:model-value="(v) => addDep(d, v)"
                  />
                </div>
              </div>
              <span class="hint">
                {{ d.metricType === 'derived'
                  ? 'AI 按口径匹配；可以选已有的原子指标，也可以选这次一起识别出来的。'
                  : 'AI 按口径匹配；可以选已有的派生指标，也可以选这次一起识别出来的（会先登记它们）。' }}
              </span>
            </div>
            <div class="field">
              <label :for="'d-caliber-' + d.uid">业务口径</label>
              <textarea :id="'d-caliber-' + d.uid" v-model="d.caliber" class="textarea" rows="2" maxlength="2048" />
            </div>
            <div class="form-row">
              <div class="field">
                <label :for="'d-dims-' + d.uid">维度</label>
                <input :id="'d-dims-' + d.uid" v-model="d.dimensionsText" class="input" placeholder="逗号分隔" />
              </div>
              <div class="field">
                <label :for="'d-tables-' + d.uid">来源表</label>
                <input :id="'d-tables-' + d.uid" v-model="d.sourceTablesText" class="input mono" placeholder="逗号分隔：db.table" />
              </div>
            </div>
            <div class="field" style="margin-bottom: 0">
              <label :for="'d-sql-' + d.uid">口径 SQL</label>
              <textarea :id="'d-sql-' + d.uid" v-model="d.caliberSql" class="textarea mono" rows="6" spellcheck="false" />
            </div>
          </div>
        </div>
      </div>
    </template>

    <template #footer>
      <template v-if="step === 'input'">
        <button class="btn" @click="emit('close')">取消</button>
        <button class="btn btn-primary" :disabled="running || !form.sql.trim()" @click="run">
          <LoaderCircle v-if="running" class="spin" /><Sparkles v-else /> {{ running ? 'AI 正在读取 SQL…' : '开始识别' }}
        </button>
      </template>
      <template v-else>
        <button class="btn" :disabled="saving" @click="step = 'input'"><ArrowLeft /> 返回修改 SQL</button>
        <span class="spacer" />
        <button class="btn" @click="emit('close')">关闭</button>
        <button class="btn btn-primary" :disabled="saving || !selected.length" @click="submit">
          <LoaderCircle v-if="saving" class="spin" /> 登记选中的指标（{{ selected.length }}）
        </button>
      </template>
    </template>
  </Modal>
</template>

<style scoped>
.sql { min-height: 260px; line-height: 1.6; }
.drafts { display: flex; flex-direction: column; gap: 10px; }
.draft { border: 1px solid var(--border); border-radius: var(--radius-md); padding: 10px 12px; transition: border-color .15s; }
.draft.on { border-color: var(--primary-soft-2); }
.draft.bad { border-color: var(--red); }
.draft-head { display: flex; align-items: center; gap: 10px; }
.draft-head input[type="checkbox"] { accent-color: var(--primary); width: 15px; height: 15px; flex-shrink: 0; }
.draft-toggle { display: flex; align-items: center; gap: 8px; flex: 1; min-width: 0; border: none; background: transparent; padding: 2px 0; cursor: pointer; text-align: left; font-size: calc(var(--fs) + 0.5px); }
.draft-toggle svg { width: 15px; height: 15px; color: var(--text-3); flex-shrink: 0; }
.draft-toggle:focus-visible { outline: none; box-shadow: var(--ring); border-radius: var(--radius-sm); }
.draft-sub { margin: 4px 0 0 25px; }
.draft-body { margin-top: 12px; padding-top: 12px; border-top: 1px solid var(--divider); }
/* 依赖（指标血缘） */
.dep-line { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin: 6px 0 0 25px; }
.dep-box {
  display: flex; flex-wrap: wrap; align-items: center; gap: 6px; min-height: calc(34px * var(--scale)); padding: 3px 4px;
  border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-input);
}
.dep-chip {
  display: inline-flex; align-items: center; gap: 2px; max-width: 280px; height: 26px; padding: 0 2px 0 10px;
  border-radius: var(--radius-pill); background: var(--primary-soft); color: var(--primary-text); font-size: calc(var(--fs) - 1px);
}
.dep-chip.ro { height: 22px; padding: 0 9px; }
.dep-chip.off { background: var(--bg-muted); color: var(--text-3); }
.dep-chip.off .ellipsis { text-decoration: line-through; }
.dep-note { flex: none; margin-left: 4px; font-size: calc(var(--fs) - 2.5px); opacity: .75; }
.dep-x {
  display: inline-flex; align-items: center; justify-content: center; width: 20px; height: 20px; flex: none;
  border: 0; border-radius: 50%; background: transparent; color: inherit; cursor: pointer;
}
.dep-x:hover { background: var(--bg-hover); }
.dep-x:focus-visible { outline: none; box-shadow: var(--ring); }
.dep-x svg { width: 13px; height: 13px; }
.dep-add { flex: 1 1 180px; min-width: 160px; }
.dep-add :deep(.select) { border-color: transparent; background: transparent; box-shadow: none; }
.dep-warn { color: var(--orange-text); }
</style>
