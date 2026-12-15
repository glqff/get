<script setup lang="ts">
/**
 * 新建 / 编辑指标。排版与「新建指标」设计稿一致：
 * 名称 → 编码 + 类型 → 单位 + 周期 + 所属域 + 安全等级 → 维度 → 来源表 → 业务口径 → 口径 SQL，
 * 下方补充：数据源、时间字段、状态、同义词。
 * 血缘：派生指标选它基于的原子指标（可不选）；复合指标必须选参与计算的派生指标（至少一个）。
 */
import { computed, reactive, ref, watch } from 'vue'
import { LoaderCircle, X } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import TagsInput from '@/components/ui/TagsInput.vue'
import { toast } from '@/components/ui/toast'
import { METRIC_STATUS, METRIC_TYPES, PERIODS, SECURITY_LEVELS, asList, metricApi, splitList, type Metric, type MetricOption } from '@/api/metric'
import type { McpOption } from '@/api/mcp'
import { engineLabel, isOlap } from '@/api/metricMv'

const props = defineProps<{ open: boolean; metric: Metric | null; servers: McpOption[]; domains: string[] }>()
const emit = defineEmits<{ close: []; saved: [m: Metric] }>()

const editing = computed(() => !!props.metric?.id)
const saving = ref(false)
const form = reactive({
  name: '', code: '', metricType: 'atomic', unit: '', period: 'day', domain: '', securityLevel: 'L1',
  dimensionsText: '', sourceTablesText: '', caliber: '', caliberSql: '',
  pluginId: null as number | null, timeColumn: '', synonyms: [] as string[], status: 'active',
})

/** 依赖：派生指标基于的原子指标 parent；复合指标参与计算的派生指标 list。两份分开存，切换类型时不会互相串 */
const deps = reactive({ parent: null as number | null, list: [] as number[] })
const atomicOpts = ref<MetricOption[]>([])
const derivedOpts = ref<MetricOption[]>([])
const optsLoaded = ref(false)

async function loadOptions() {
  optsLoaded.value = false
  try {
    const [a, d] = await Promise.all([metricApi.options('atomic'), metricApi.options('derived')])
    atomicOpts.value = a || []
    derivedOpts.value = d || []
  } catch {
    /* 错误已提示 */
  } finally {
    optsLoaded.value = true
  }
}

const STATUS_NOTE: Record<string, string> = { draft: '草稿', disabled: '停用' }
const optSub = (o: MetricOption) => [o.code, o.domain || '未分类', STATUS_NOTE[o.status || '']].filter(Boolean).join(' · ')
const selfId = computed(() => props.metric?.id ?? null)
const atomicOptions = computed(() => atomicOpts.value.filter((o) => o.id !== selfId.value).map((o) => ({ label: o.name, value: o.id, sub: optSub(o) })))
const derivedOptions = computed(() => derivedOpts.value
  .filter((o) => o.id !== selfId.value && !deps.list.includes(o.id))
  .map((o) => ({ label: o.name, value: o.id, sub: optSub(o) })))
const depOf = (id: number) => derivedOpts.value.find((o) => o.id === id)
const depName = (id: number) => depOf(id)?.name || `#${id}`
function addDep(id: number | null) {
  if (id != null && !deps.list.includes(id)) deps.list.push(id)
}
function removeDep(id: number) {
  deps.list = deps.list.filter((x) => x !== id)
}

const serverOptions = computed(() => props.servers.map((s) => ({
  label: s.name, value: s.id as number | null, sub: `${engineLabel(s.dsType)} · ${isOlap(s.dsType) ? 'OLAP' : '非 OLAP'}`,
})))
/** 选了哪个数据源、会不会自动建物化视图（没选时用空间默认数据源：第一个启用的） */
const dsHint = computed(() => {
  const s = props.servers.find((x) => x.id === form.pluginId) || (form.pluginId ? undefined : props.servers[0])
  if (!s) return '不选则用空间默认数据源'
  const who = form.pluginId ? '' : `默认：${s.name}，`
  const t = (s.dsType || '').toLowerCase()
  if (t === 'doris' || t === 'starrocks') return `${who}${engineLabel(t)} 是 OLAP，保存后自动建物化视图加速`
  if (t === 'clickhouse') return `${who}ClickHouse 的物化视图不会自动改写查询，暂不自动建`
  return `${who}${engineLabel(t)} 不是 OLAP，不提供物化加速`
})

function reset() {
  const m = props.metric
  form.name = m?.name || ''
  form.code = m?.code || ''
  form.metricType = m?.metricType || 'atomic'
  form.unit = m?.unit || ''
  form.period = m?.period || 'day'
  form.domain = m?.domain || ''
  form.securityLevel = m?.securityLevel || 'L1'
  form.dimensionsText = asList(m?.dimensions).join(', ')
  form.sourceTablesText = asList(m?.sourceTables).join(', ')
  form.caliber = m?.caliber || ''
  form.caliberSql = m?.caliberSql || ''
  form.pluginId = m?.pluginId ?? null
  form.timeColumn = m?.timeColumn || ''
  form.synonyms = asList(m?.synonyms)
  form.status = m?.status || 'active'
  const ids = (m?.dependsOn || []).map(Number).filter((x) => x > 0)
  deps.parent = m?.metricType === 'derived' ? ids[0] ?? null : null
  deps.list = m?.metricType === 'composite' ? ids : []
}
watch(() => props.open, (v) => { if (v) { reset(); loadOptions() } }, { immediate: true })

async function submit() {
  const name = form.name.trim()
  if (!name) return toast.warning('请填写指标名称')
  const code = form.code.trim()
  if (!editing.value && code && !/^[A-Za-z][A-Za-z0-9_]{1,62}$/.test(code)) return toast.warning('编码须以字母开头，只能包含字母、数字、下划线；留空会自动生成 m_xxx')
  if (form.metricType === 'composite' && !deps.list.length) return toast.warning('复合指标需要依赖派生指标：请至少选择一个参与计算的派生指标')
  const body: Metric = {
    name,
    metricType: form.metricType,
    unit: form.unit.trim() || null,
    period: form.period,
    domain: form.domain.trim() || null,
    securityLevel: form.securityLevel,
    dimensions: splitList(form.dimensionsText),
    sourceTables: splitList(form.sourceTablesText),
    caliber: form.caliber.trim() || null,
    caliberSql: form.caliberSql.trim() || null,
    pluginId: form.pluginId,
    timeColumn: form.timeColumn.trim() || null,
    synonyms: [...form.synonyms],
    status: form.status,
    dependsOn: form.metricType === 'derived' ? (deps.parent ? [deps.parent] : [])
      : form.metricType === 'composite' ? [...deps.list] : [],
  }
  saving.value = true
  try {
    let saved: Metric
    if (editing.value && props.metric?.id) {
      body.id = props.metric.id
      body.code = props.metric.code
      saved = await metricApi.update(props.metric.id, body)
    } else {
      if (code) body.code = code
      saved = await metricApi.create(body)
    }
    toast.success(editing.value ? '指标已保存' : `指标已登记${saved?.code ? '，编码 ' + saved.code : ''}`)
    emit('saved', saved)
    emit('close')
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal :open="open" :title="editing ? '编辑指标 · ' + (metric?.name || '') : '新建指标'" width="720px" :mask-closable="false" @close="emit('close')">
    <form class="mf" @submit.prevent>
      <!-- 第 1 行：指标名称 -->
      <div class="field">
        <label for="mf-name">指标名称 <span class="req">*</span></label>
        <input id="mf-name" v-model="form.name" class="input" placeholder="指标名称（必填）" maxlength="128" />
      </div>

      <!-- 第 2 行：编码 + 类型 -->
      <div class="mf-row r2">
        <div class="field">
          <label for="mf-code">编码</label>
          <input id="mf-code" v-model="form.code" class="input mono" placeholder="编码，留空自动生成（m_xxx）" :disabled="editing" maxlength="64" />
        </div>
        <div class="field">
          <label>类型</label>
          <Select v-model="form.metricType" :options="METRIC_TYPES" />
        </div>
      </div>

      <!-- 血缘：派生指标基于哪个原子指标；复合指标由哪些派生指标计算 -->
      <div v-if="form.metricType === 'derived'" class="field">
        <label>基于的原子指标</label>
        <Select
          v-model="deps.parent" :options="atomicOptions" searchable clearable label="基于的原子指标"
          :placeholder="optsLoaded && !atomicOptions.length ? '空间里还没有原子指标' : '选择原子指标（可不选）'"
        />
        <span class="hint">派生指标 = 原子指标 + 时间周期 / 筛选条件，例如「近 7 天退款金额」基于「退款金额」。选上后在血缘里能看到它从哪来。</span>
      </div>
      <div v-else-if="form.metricType === 'composite'" class="field">
        <label>依赖的派生指标 <span class="req">*</span></label>
        <div class="dep-box">
          <span v-for="id in deps.list" :key="id" class="dep-chip" :title="depOf(id) ? optSub(depOf(id)!) : ''">
            <span class="ellipsis">{{ depName(id) }}</span>
            <button type="button" class="dep-x" :aria-label="'移除 ' + depName(id)" @click="removeDep(id)"><X /></button>
          </span>
          <div class="dep-add">
            <Select
              :model-value="null" :options="derivedOptions" size="sm" searchable label="添加依赖的派生指标"
              :placeholder="optsLoaded && !derivedOpts.length ? '空间里还没有派生指标' : deps.list.length ? '继续添加' : '选择参与计算的派生指标'"
              :disabled="optsLoaded && !derivedOptions.length" @update:model-value="addDep"
            />
          </div>
        </div>
        <span v-if="optsLoaded && !derivedOpts.length" class="hint dep-warn">空间里还没有派生指标：先把参与计算的指标登记成派生指标，再来建复合指标。</span>
        <span v-else class="hint">复合指标由派生指标计算得出，例如「退款率 = 近 7 天退款金额 ÷ 近 7 天支付金额」，至少选一个。</span>
      </div>

      <!-- 第 3 行：单位 + 周期 + 所属域 + 安全等级 -->
      <div class="mf-row r3">
        <div class="field">
          <label for="mf-unit">单位</label>
          <input id="mf-unit" v-model="form.unit" class="input" placeholder="单位：元 / % / 笔" maxlength="32" />
        </div>
        <div class="field">
          <label>周期</label>
          <Select v-model="form.period" :options="PERIODS" />
        </div>
        <div class="field">
          <label for="mf-domain">所属域</label>
          <input id="mf-domain" v-model="form.domain" class="input" placeholder="所属域" maxlength="64" list="mf-domains" />
          <datalist id="mf-domains"><option v-for="d in domains" :key="d" :value="d" /></datalist>
        </div>
        <div class="field">
          <label>安全等级</label>
          <Select v-model="form.securityLevel" :options="SECURITY_LEVELS" />
        </div>
      </div>

      <!-- 第 4 行：维度 -->
      <div class="field">
        <label for="mf-dims">维度</label>
        <input id="mf-dims" v-model="form.dimensionsText" class="input" placeholder="维度，逗号分隔：currency, country" />
      </div>

      <!-- 第 5 行：来源表 -->
      <div class="field">
        <label for="mf-tables">来源表</label>
        <input id="mf-tables" v-model="form.sourceTablesText" class="input mono" placeholder="来源表，逗号分隔：db.orders, db.payment" />
      </div>

      <!-- 第 6 行：业务口径 -->
      <div class="field">
        <label for="mf-caliber">业务口径</label>
        <textarea id="mf-caliber" v-model="form.caliber" class="textarea" rows="2" placeholder="业务口径一句话" maxlength="2048" />
      </div>

      <!-- 第 7 行：口径 SQL -->
      <div class="field">
        <label for="mf-sql">口径 SQL</label>
        <textarea id="mf-sql" v-model="form.caliberSql" class="textarea mono sql" rows="9" placeholder="口径 SQL" spellcheck="false" />
        <span class="hint">问数命中这个指标时，会以这段 SQL 作为口径，再叠加用户的时间范围与筛选条件。</span>
      </div>

      <!-- 补充：数据源 / 时间字段 / 状态 / 同义词 -->
      <div class="form-row-3">
        <div class="field">
          <label>数据源</label>
          <Select v-model="form.pluginId" :options="serverOptions" placeholder="默认数据源" clearable />
          <span class="hint">{{ dsHint }}</span>
        </div>
        <div class="field">
          <label for="mf-time">时间字段</label>
          <input id="mf-time" v-model="form.timeColumn" class="input mono" placeholder="例如：pt" maxlength="128" />
        </div>
        <div class="field">
          <label>状态</label>
          <Select v-model="form.status" :options="METRIC_STATUS" />
        </div>
      </div>
      <div class="field" style="margin-bottom: 0">
        <label>同义词</label>
        <TagsInput v-model="form.synonyms" placeholder="用户可能怎么称呼它，回车添加：工单量、咨询单数" />
        <span class="hint">同义词会参与向量召回，帮助问数时命中这个指标。</span>
      </div>
    </form>
    <template #footer>
      <button class="btn" @click="emit('close')">取消</button>
      <button class="btn btn-primary" :disabled="saving" @click="submit"><LoaderCircle v-if="saving" class="spin" /> {{ editing ? '保存' : '登记指标' }}</button>
    </template>
  </Modal>
</template>

<style scoped>
.mf-row { display: grid; gap: 14px; }
/* 与设计稿一致：编码约占一半，类型是右侧的窄下拉 */
.mf-row.r2 { grid-template-columns: minmax(0, 3.1fr) minmax(0, 1.1fr) minmax(0, 1.9fr); }
.mf-row.r3 { grid-template-columns: minmax(0, 1.65fr) minmax(0, 1fr) minmax(0, 1.75fr) minmax(0, 1.25fr) minmax(0, 0.4fr); }
.sql { min-height: 190px; line-height: 1.6; }
.dep-box {
  display: flex; flex-wrap: wrap; align-items: center; gap: 6px; min-height: calc(34px * var(--scale)); padding: 3px 4px;
  border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-input);
}
.dep-chip {
  display: inline-flex; align-items: center; gap: 2px; max-width: 260px; height: 26px; padding: 0 2px 0 10px;
  border-radius: var(--radius-pill); background: var(--primary-soft); color: var(--primary-text); font-size: calc(var(--fs) - 1px);
}
.dep-x {
  display: inline-flex; align-items: center; justify-content: center; width: 20px; height: 20px; flex: none;
  border: 0; border-radius: 50%; background: transparent; color: inherit; cursor: pointer;
}
.dep-x:hover { background: var(--bg-hover); }
.dep-x svg { width: 13px; height: 13px; }
.dep-add { flex: 1 1 180px; min-width: 160px; }
.dep-add :deep(.select) { border-color: transparent; background: transparent; box-shadow: none; }
.dep-warn { color: var(--orange-text); }
@media (max-width: 760px) {
  .mf-row.r2, .mf-row.r3 { grid-template-columns: 1fr 1fr; }
}
</style>
