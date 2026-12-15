<script setup lang="ts">
/**
 * 数据过滤 Harness：规则列表 + 按类型的表单 + SQL 预检。
 * 链路：用户筛选与权限先过滤 → 再生成 SQL → 校验/改写 → 才查询。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ArrowRight, CheckCircle2, ChevronDown, ChevronRight, Copy, LoaderCircle, Pencil, Play, Plus, RefreshCw, Search, ShieldCheck, Trash2, XCircle } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import { RULE_TYPES, configSummary, defaultConfig, harnessApi, ruleTypeOf, type CheckResult, type HarnessRule } from '@/api/harness'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import Switch from '@/components/ui/Switch.vue'
import Empty from '@/components/ui/Empty.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import TagsInput from '@/components/ui/TagsInput.vue'
import JsonEditor from '@/components/ui/JsonEditor.vue'
import { confirm, toast } from '@/components/ui/toast'
import { copyText, markWords, matchWords } from '@/utils/format'

const auth = useAuth()
const canEdit = computed(() => auth.can('harness:edit'))

// 模板占位符放在脚本里，避免被模板当成插值
const TPL_ATTR = '{{user.attrs.seller_id}}'
const TPL_NAME = '{{user.username}}'
const TPL_ID = '{{user.id}}'

const STEPS = [
  { title: '用户筛选归一', desc: '从问题和上下文里提取时间范围、筛选条件，统一成结构化条件' },
  { title: '权限与规则过滤', desc: '套用行级过滤、敏感字段、时间范围规则；记忆进入提示词前先过滤' },
  { title: '生成 SQL', desc: '模型带着已确定的过滤条件生成查询，跨表问题拆成分段查询' },
  { title: '校验与改写', desc: '只读校验、补上缺失的强制条件、限制行数、拦截禁止字段' },
  { title: '执行查询', desc: '通过后才下发到数据源；结果里的敏感字段打码' },
]

const rules = ref<HarnessRule[]>([])
const loading = ref(true)
const failed = ref(false)
const roles = ref<{ code: string; name: string }[]>([])
const members = ref<{ userId: number; username: string; displayName: string }[]>([])
const datasources = ref<{ id: number; name: string; dsType?: string }[]>([])
const toggling = reactive<Record<number, boolean>>({})

async function load() {
  loading.value = true
  failed.value = false
  try {
    rules.value = (await harnessApi.rules()) || []
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
async function loadRefs() {
  const [r, m, d] = await Promise.allSettled([harnessApi.roles(), harnessApi.members(), harnessApi.datasources()])
  roles.value = r.status === 'fulfilled' && Array.isArray(r.value) ? r.value : []
  members.value = m.status === 'fulfilled' && Array.isArray(m.value) ? m.value : []
  datasources.value = d.status === 'fulfilled' && Array.isArray(d.value) ? d.value : []
  if (!check.pluginId && datasources.value.length) check.pluginId = datasources.value[0].id
}

function refsOf(r: { scopeRef?: string | null }): string[] {
  return (r.scopeRef || '').split(/[,，\s]+/).map((s) => s.trim()).filter(Boolean)
}
function scopeText(r: HarnessRule): string {
  const refs = refsOf(r)
  if (r.scopeType === 'role') {
    return '角色：' + (refs.map((c) => roles.value.find((x) => x.code === c)?.name || c).join('、') || '未指定')
  }
  if (r.scopeType === 'user') {
    return '用户：' + (refs.map((id) => members.value.find((x) => String(x.userId) === id)?.displayName || '#' + id).join('、') || '未指定')
  }
  return '全员'
}

/** 规则模糊搜索：名称、说明、类型、适用范围、表匹配、参数里包含所有关键词 */
const rq = ref('')
function ruleText(r: HarnessRule): string {
  return [r.name, r.description, ruleTypeOf(r.ruleType).label, scopeText(r), r.tablePattern, configSummary(r), r.isSystem ? '系统' : ''].filter(Boolean).join(' ')
}
const shownRules = computed(() => (rq.value.trim() ? rules.value.filter((r) => matchWords(ruleText(r), rq.value)) : rules.value))

function bodyOf(r: HarnessRule): HarnessRule {
  return {
    name: r.name, description: r.description || '', ruleType: r.ruleType, scopeType: r.scopeType || 'space', scopeRef: r.scopeRef || null,
    tablePattern: r.tablePattern || null, config: r.config || {}, priority: r.priority ?? 100, enabled: !!r.enabled,
  }
}
async function toggleEnabled(r: HarnessRule, v: boolean) {
  if (!r.id || toggling[r.id]) return
  toggling[r.id] = true
  const before = r.enabled
  r.enabled = v
  try {
    await harnessApi.update(r.id, bodyOf(r))
    toast.success(v ? `已启用「${r.name}」` : `已停用「${r.name}」`)
  } catch {
    r.enabled = before
  } finally {
    toggling[r.id] = false
  }
}
async function remove(r: HarnessRule) {
  if (!r.id) return
  const ok = await confirm({ title: '删除规则', message: `将删除「${r.name}」，删除后该规则不再对查询生效。`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await harnessApi.remove(r.id)
    toast.success('已删除')
    await load()
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 新建 / 编辑 ----------------
const typeOptions = RULE_TYPES.map((t) => ({ label: t.label, value: t.value, sub: t.desc }))
const scopeOptions = [
  { label: '全员', value: 'space', sub: '空间内所有人' },
  { label: '指定角色', value: 'role' },
  { label: '指定用户', value: 'user' },
]
const opOptions = ['=', '!=', 'in', 'like', '>=', '<='].map((o) => ({ label: o, value: o }))
const missingOptions = [
  { label: '拒绝查询', value: 'deny', sub: '取不到模板里的值时直接拒绝，最安全' },
  { label: '跳过该规则', value: 'skip', sub: '取不到值时不加这个条件' },
]
const joinOptions = [
  { label: '分段查询', value: 'segmented', sub: '先查 A 表，再用结果去查 B 表，最后在内存中合并' },
  { label: '允许 JOIN', value: 'allow', sub: '允许在一条 SQL 里关联多张表' },
]

const editor = reactive({
  open: false, id: 0, isSystem: false, name: '', description: '', ruleType: 'row_filter', scopeType: 'space',
  scopeRefs: [] as string[], scopeManual: '', tablePattern: '', priority: 100, enabled: true,
  cfg: defaultConfig('row_filter') as Record<string, any>, advanced: false, configText: '', saving: false,
})
const usesTable = computed(() => ruleTypeOf(editor.ruleType).usesTable)
const scopeList = computed(() => (editor.scopeType === 'role'
  ? roles.value.map((r) => ({ value: r.code, label: r.name, sub: r.code }))
  : members.value.map((m) => ({ value: String(m.userId), label: m.displayName || m.username, sub: m.username }))))

function clone<T>(v: T): T {
  return JSON.parse(JSON.stringify(v ?? {}))
}
function openCreate() {
  Object.assign(editor, {
    open: true, id: 0, isSystem: false, name: '', description: '', ruleType: 'row_filter', scopeType: 'space', scopeRefs: [], scopeManual: '',
    tablePattern: '', priority: 100, enabled: true, cfg: defaultConfig('row_filter'), advanced: false, configText: '', saving: false,
  })
}
function openEdit(r: HarnessRule) {
  Object.assign(editor, {
    open: true, id: r.id || 0, isSystem: !!r.isSystem, name: r.name, description: r.description || '', ruleType: r.ruleType,
    scopeType: r.scopeType || 'space', scopeRefs: refsOf(r), scopeManual: r.scopeRef || '', tablePattern: r.tablePattern || '',
    priority: r.priority ?? 100, enabled: !!r.enabled, cfg: { ...defaultConfig(r.ruleType), ...clone(r.config) },
    advanced: false, configText: '', saving: false,
  })
  if (!Array.isArray(editor.cfg.patterns) && (r.ruleType === 'column_mask' || r.ruleType === 'column_deny')) editor.cfg.patterns = []
}
function onTypeChange() {
  editor.cfg = defaultConfig(editor.ruleType)
  if (editor.advanced) editor.configText = JSON.stringify(editor.cfg, null, 2)
}
function onScopeChange() {
  editor.scopeRefs = []
  editor.scopeManual = ''
}
function toggleRef(v: string) {
  const i = editor.scopeRefs.indexOf(v)
  if (i >= 0) editor.scopeRefs.splice(i, 1)
  else editor.scopeRefs.push(v)
}
function onHumanFirst(e: Event) {
  editor.cfg.humanFirst = (e.target as HTMLInputElement).checked
}
function toggleAdvanced() {
  if (!editor.advanced) {
    editor.configText = JSON.stringify(normalizedConfig(), null, 2)
    editor.advanced = true
    return
  }
  try {
    const parsed = JSON.parse(editor.configText || '{}')
    if (!parsed || typeof parsed !== 'object' || Array.isArray(parsed)) throw new Error('需要是一个 JSON 对象')
    editor.cfg = { ...defaultConfig(editor.ruleType), ...parsed }
    editor.advanced = false
  } catch (e: any) {
    toast.error('JSON 格式错误，无法切回表单：' + e.message)
  }
}

/** 表单值 -> config（数字字段转成数字） */
function normalizedConfig(): Record<string, any> {
  const c = clone(editor.cfg)
  const num = (k: string) => { if (c[k] !== undefined && c[k] !== '') c[k] = Number(c[k]) }
  switch (editor.ruleType) {
    case 'row_filter':
      c.column = String(c.column || '').trim()
      c.value = typeof c.value === 'string' ? c.value.trim() : c.value
      break
    case 'time_filter': num('defaultDays'); num('maxDays'); c.exemptTables = Array.isArray(c.exemptTables) ? c.exemptTables.map((x: any) => String(x).trim()).filter(Boolean) : ['dim_*']; break
    case 'row_limit': num('preview'); num('export'); break
    case 'memory_filter': num('minScore'); num('topK'); num('maxChars'); c.humanFirst = c.humanFirst !== false; break
  }
  return c
}
function validate(c: Record<string, any>): string {
  switch (editor.ruleType) {
    case 'row_filter':
      if (!c.column) return '请填写过滤字段'
      if (c.value === undefined || c.value === null || c.value === '') return '请填写过滤值'
      break
    case 'time_filter':
      if (!(c.defaultDays >= 1)) return '默认天数至少为 1'
      if (!(c.maxDays >= c.defaultDays)) return '最长天数不能小于默认天数'
      break
    case 'column_mask':
    case 'column_deny':
      if (!Array.isArray(c.patterns) || !c.patterns.length) return '请至少填写一个字段匹配'
      break
    case 'row_limit':
      if (!(c.preview >= 1)) return '预览行数至少为 1'
      if (!(c.export >= c.preview)) return '导出行数不能小于预览行数'
      break
    case 'memory_filter':
      if (!(c.minScore >= 0 && c.minScore <= 1)) return '相似度阈值应在 0 到 1 之间'
      if (!(c.topK >= 1 && c.topK <= 50)) return 'TopK 应在 1 到 50 之间'
      if (!(c.maxChars >= 200)) return '长度上限至少 200 字'
      break
  }
  return ''
}
async function save() {
  if (!editor.name.trim()) return toast.warning('请输入规则名称')
  let config: Record<string, any>
  if (editor.advanced) {
    try {
      config = JSON.parse(editor.configText || '{}')
      if (!config || typeof config !== 'object' || Array.isArray(config)) throw new Error('需要是一个 JSON 对象')
    } catch (e: any) {
      return toast.error('规则参数 JSON 格式错误：' + e.message)
    }
  } else {
    config = normalizedConfig()
    const err = validate(config)
    if (err) return toast.warning(err)
  }
  let scopeRef: string | null = null
  if (editor.scopeType !== 'space') {
    scopeRef = (scopeList.value.length ? editor.scopeRefs.join(',') : editor.scopeManual.trim()) || null
    if (!scopeRef) return toast.warning(editor.scopeType === 'role' ? '请选择适用的角色' : '请选择适用的用户')
  }
  const body: HarnessRule = {
    name: editor.name.trim(), description: editor.description.trim(), ruleType: editor.ruleType, scopeType: editor.scopeType, scopeRef,
    tablePattern: usesTable.value ? editor.tablePattern.trim() || null : null, config, priority: Number(editor.priority) || 100, enabled: editor.enabled,
  }
  editor.saving = true
  try {
    if (editor.id) await harnessApi.update(editor.id, body)
    else await harnessApi.create(body)
    toast.success(editor.id ? '规则已保存' : '规则已创建')
    editor.open = false
    await load()
  } catch {
    /* 错误已提示 */
  } finally {
    editor.saving = false
  }
}

// ---------------- SQL 预检 ----------------
const check = reactive({ pluginId: null as number | null, sql: '', loading: false, result: null as CheckResult | null, open: true })
const dsOptions = computed(() => datasources.value.map((d) => ({ label: d.name, value: d.id, sub: d.dsType })))

function itemText(x: any): string {
  if (x === null || x === undefined) return ''
  if (typeof x === 'string') return x
  const head = x.rule || x.name || x.type || x.code || ''
  const body = x.message || x.description || x.detail || x.condition || x.sql || ''
  if (head && body) return `${head}：${body}`
  return head || body || JSON.stringify(x)
}
async function runCheck() {
  if (!check.pluginId) return toast.warning('请选择数据源')
  if (!check.sql.trim()) return toast.warning('请输入要预检的 SQL')
  check.loading = true
  try {
    check.result = await harnessApi.check(check.sql.trim(), check.pluginId)
  } catch {
    check.result = null
  } finally {
    check.loading = false
  }
}

onMounted(() => {
  load()
  loadRefs()
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">数据过滤 Harness</h1>
        <p class="page-sub">问数不是「生成 SQL 就查」：用户筛选与权限先过滤，再生成 SQL，校验 / 改写之后才查询。这些规则对问数、指标试跑、收藏刷新和评测里的 SQL 一律生效。</p>
      </div>
      <div v-if="canEdit" class="page-actions">
        <button class="btn btn-primary" @click="openCreate"><Plus /> 新建规则</button>
      </div>
    </div>

    <ol class="flow" aria-label="数据过滤链路">
      <li v-for="(s, i) in STEPS" :key="s.title" class="flow-step">
        <div class="flow-card">
          <div class="flow-no">{{ i + 1 }}</div>
          <div style="min-width: 0">
            <div class="flow-title">{{ s.title }}</div>
            <div class="flow-desc">{{ s.desc }}</div>
          </div>
        </div>
        <ArrowRight v-if="i < STEPS.length - 1" class="flow-arrow" aria-hidden="true" />
      </li>
    </ol>

    <div class="toolbar">
      <span class="section-title">规则</span>
      <span class="small muted">共 {{ rules.length }} 条，已启用 {{ rules.filter((r) => r.enabled).length }} 条 · 按优先级从小到大依次生效</span>
      <span class="spacer" />
      <span v-if="rq.trim()" class="small muted" aria-live="polite">匹配 {{ shownRules.length }} / {{ rules.length }} 条</span>
      <SearchInput v-model="rq" placeholder="搜索规则：名称、类型、表、字段" width="250px" />
      <button class="btn btn-sm" :disabled="loading" @click="load"><RefreshCw :class="{ spin: loading }" /> 刷新</button>
    </div>

    <div class="table-wrap" :class="{ dim: loading && rules.length }">
      <table class="table">
        <thead>
          <tr>
            <th>名称</th>
            <th>类型</th>
            <th>适用范围</th>
            <th>表匹配</th>
            <th>参数</th>
            <th class="num">优先级</th>
            <th>启用</th>
            <th class="actions">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="r in shownRules" :key="r.id">
            <td style="max-width: 300px">
              <div class="row" style="min-width: 0">
                <span class="cell-main ellipsis"><template v-for="(s, i) in markWords(r.name, rq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template></span>
                <span v-if="r.isSystem" class="tag" title="系统内置规则：可以调整参数和启停，不能删除">系统</span>
              </div>
              <div v-if="r.description" class="small muted clamp-2" style="margin-top: 2px">{{ r.description }}</div>
            </td>
            <td><span class="tag" :class="ruleTypeOf(r.ruleType).tag">{{ ruleTypeOf(r.ruleType).label }}</span></td>
            <td class="small">{{ scopeText(r) }}</td>
            <td>
              <span v-if="!ruleTypeOf(r.ruleType).usesTable" class="faint">—</span>
              <span v-else-if="r.tablePattern" class="code-inline">{{ r.tablePattern }}</span>
              <span v-else class="small muted">全部表</span>
            </td>
            <td class="small" style="max-width: 320px"><span class="clamp-2">{{ configSummary(r) }}</span></td>
            <td class="num">{{ r.priority }}</td>
            <td><Switch :model-value="!!r.enabled" :disabled="!canEdit || !!toggling[r.id || 0]" :label="(r.enabled ? '停用 ' : '启用 ') + r.name" @change="(v) => toggleEnabled(r, v)" /></td>
            <td class="actions">
              <template v-if="canEdit">
                <button class="icon-btn" title="编辑" @click="openEdit(r)"><Pencil /></button>
                <button v-if="!r.isSystem" class="icon-btn danger" title="删除" @click="remove(r)"><Trash2 /></button>
              </template>
            </td>
          </tr>
          <tr v-if="rules.length && !shownRules.length">
            <td colspan="8">
              <Empty :icon="Search" title="没有匹配的规则" :description="`名称、说明、类型、适用范围、表匹配和参数里都没有「${rq.trim()}」。`">
                <button class="btn" @click="rq = ''">清空搜索</button>
              </Empty>
            </td>
          </tr>
          <tr v-if="!rules.length">
            <td colspan="8">
              <div v-if="loading" class="skeleton" style="height: 18px; margin: 12px 0" />
              <Empty v-else-if="failed" title="规则加载失败"><button class="btn" @click="load"><RefreshCw /> 重试</button></Empty>
              <Empty v-else :icon="ShieldCheck" title="还没有规则" description="新建空间时会自动写入行数上限、强制时间过滤、跨表分段查询、敏感字段脱敏、记忆过滤五条系统规则。">
                <button v-if="canEdit" class="btn btn-primary" @click="openCreate"><Plus /> 新建规则</button>
              </Empty>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- SQL 预检 -->
    <section class="card" style="margin-top: 18px">
      <header class="card-head">
        <div>
          <div>SQL 预检</div>
          <div class="section-sub" style="font-weight: 400">用当前账号的角色与规则，看一条 SQL 会不会被拦截、会被改写成什么样。只做校验，不执行查询。</div>
        </div>
        <button class="icon-btn" :title="check.open ? '收起' : '展开'" :aria-expanded="check.open" @click="check.open = !check.open">
          <ChevronDown v-if="check.open" /><ChevronRight v-else />
        </button>
      </header>
      <div v-if="check.open" class="card-body">
        <div class="check-grid">
          <div>
            <div class="field">
              <label>数据源</label>
              <Select v-model="check.pluginId" :options="dsOptions" placeholder="选择数据源" />
              <span v-if="!datasources.length" class="hint">还没有可用的数据源，请先在「数据源 · MCP」中添加。</span>
            </div>
            <div class="field">
              <label for="hc-sql">SQL</label>
              <textarea id="hc-sql" v-model="check.sql" class="textarea mono" rows="8" spellcheck="false" placeholder="SELECT seller_id, buyer_mobile FROM ecom_dw.dwm_trade_order_detail_di" />
            </div>
            <button class="btn btn-primary" :disabled="check.loading" @click="runCheck">
              <LoaderCircle v-if="check.loading" class="spin" /><Play v-else /> 预检
            </button>
          </div>
          <div class="check-result" :class="{ dim: check.loading }">
            <div v-if="!check.result" class="empty-box" style="height: 100%; display: flex; align-items: center; justify-content: center">预检结果会显示在这里</div>
            <template v-else>
              <div class="row" style="margin-bottom: 10px">
                <span v-if="check.result.ok" class="verdict ok"><CheckCircle2 /> 通过</span>
                <span v-else class="verdict bad"><XCircle /> 未通过</span>
                <span v-if="check.result.tables.length" class="small muted">涉及表：{{ check.result.tables.map(itemText).join('、') }}</span>
              </div>
              <div v-if="check.result.error" class="notice notice-danger">{{ check.result.error }}</div>
              <template v-if="check.result.violations.length">
                <div class="label" style="margin-bottom: 4px">违规项</div>
                <ul class="plain bad-list">
                  <li v-for="(v, i) in check.result.violations" :key="i">{{ itemText(v) }}</li>
                </ul>
              </template>
              <template v-if="check.result.applied.length">
                <div class="label" style="margin: 10px 0 4px">已应用的规则</div>
                <ul class="plain">
                  <li v-for="(a, i) in check.result.applied" :key="i">{{ itemText(a) }}</li>
                </ul>
              </template>
              <template v-if="check.result.finalSql">
                <div class="row" style="margin: 10px 0 4px">
                  <span class="label">改写后的 SQL</span>
                  <span class="spacer" />
                  <button class="link-btn tiny" @click="copyText(check.result.finalSql)"><Copy /> 复制</button>
                </div>
                <pre class="code-block" style="margin: 0">{{ check.result.finalSql }}</pre>
              </template>
            </template>
          </div>
        </div>
      </div>
    </section>

    <!-- 新建 / 编辑规则 -->
    <Modal :open="editor.open" :title="editor.id ? '编辑规则' : '新建规则'" :subtitle="editor.isSystem ? '系统内置规则：可以调整参数和启停，不能删除' : ''" width="700px" @close="editor.open = false">
      <div class="form-row">
        <div class="field">
          <label for="hr-name">名称 <span class="req">*</span></label>
          <input id="hr-name" v-model="editor.name" class="input" maxlength="120" placeholder="例如：商家只能看自己的数据" />
        </div>
        <div class="field">
          <label>类型</label>
          <Select v-model="editor.ruleType" :options="typeOptions" :disabled="!!editor.id" @change="onTypeChange" />
        </div>
      </div>
      <div class="field">
        <label for="hr-desc">说明</label>
        <input id="hr-desc" v-model="editor.description" class="input" maxlength="500" :placeholder="ruleTypeOf(editor.ruleType).desc" />
      </div>

      <div class="form-row">
        <div class="field">
          <label>适用范围</label>
          <Select v-model="editor.scopeType" :options="scopeOptions" @change="onScopeChange" />
        </div>
        <div class="field">
          <label for="hr-pri">优先级</label>
          <input id="hr-pri" v-model.number="editor.priority" class="input" type="number" min="1" max="9999" />
          <span class="hint">数字越小越先生效</span>
        </div>
      </div>
      <div v-if="editor.scopeType !== 'space'" class="field">
        <label>{{ editor.scopeType === 'role' ? '适用角色' : '适用用户' }} <span class="req">*</span></label>
        <div v-if="scopeList.length" class="ref-list">
          <label v-for="o in scopeList" :key="o.value" class="check">
            <input type="checkbox" :checked="editor.scopeRefs.includes(o.value)" @change="toggleRef(o.value)" />
            {{ o.label }} <span class="tiny faint">{{ o.sub }}</span>
          </label>
        </div>
        <template v-else>
          <input v-model="editor.scopeManual" class="input mono" :placeholder="editor.scopeType === 'role' ? '角色 code，逗号分隔，例如 member,guest' : '用户 id，逗号分隔'" :aria-label="editor.scopeType === 'role' ? '适用角色' : '适用用户'" />
          <span class="hint">没有权限读取{{ editor.scopeType === 'role' ? '角色' : '成员' }}列表，请直接填写。</span>
        </template>
      </div>
      <div v-if="usesTable" class="field">
        <label for="hr-table">表匹配</label>
        <input id="hr-table" v-model="editor.tablePattern" class="input mono" maxlength="250" placeholder="ecom_dw.* 或 ecom_dw.dwm_trade_order_detail_di；留空 = 全部表" />
        <span class="hint">格式 db.table，支持 * 通配</span>
      </div>

      <fieldset class="fieldset">
        <legend>规则参数</legend>
        <div v-if="editor.advanced" class="field">
          <JsonEditor v-model="editor.configText" :rows="9" />
        </div>

        <template v-else-if="editor.ruleType === 'row_filter'">
          <div class="form-row-3">
            <div class="field">
              <label for="hr-col">过滤字段 <span class="req">*</span></label>
              <input id="hr-col" v-model="editor.cfg.column" class="input mono" placeholder="seller_id" />
            </div>
            <div class="field">
              <label>运算符</label>
              <Select v-model="editor.cfg.op" :options="opOptions" />
            </div>
            <div class="field">
              <label for="hr-val">过滤值 <span class="req">*</span></label>
              <input id="hr-val" v-model="editor.cfg.value" class="input mono" :placeholder="TPL_ATTR" />
            </div>
          </div>
          <p class="hint" style="margin: -6px 0 12px">
            过滤值支持模板：<span class="code-inline">{{ TPL_ATTR }}</span>（成员的数据属性，在「空间配置 → 成员管理」里维护）、
            <span class="code-inline">{{ TPL_NAME }}</span>、<span class="code-inline">{{ TPL_ID }}</span>；运算符为 in 时用英文逗号分隔多个值。
          </p>
          <div class="field">
            <label>取不到模板值时</label>
            <Select v-model="editor.cfg.onMissing" :options="missingOptions" />
          </div>
        </template>

        <div v-else-if="editor.ruleType === 'time_filter'" class="form-row">
          <div class="field">
            <label for="hr-dd">默认天数</label>
            <input id="hr-dd" v-model.number="editor.cfg.defaultDays" class="input" type="number" min="1" />
            <span class="hint">用户没说时间范围时，默认查最近多少天</span>
          </div>
          <div class="field">
            <label for="hr-md">最长天数</label>
            <input id="hr-md" v-model.number="editor.cfg.maxDays" class="input" type="number" min="1" />
            <span class="hint">单次查询允许的最大时间跨度</span>
          </div>
          <div class="field" style="grid-column: 1 / -1">
            <label>不按时间过滤的表（维表）</label>
            <TagsInput :model-value="editor.cfg.exemptTables || []" @update:model-value="(v: string[]) => (editor.cfg.exemptTables = v)" />
            <span class="hint">表名匹配，支持 * 通配，例如 dim_*。商家、商品、类目这类主数据表不应该被问题的时间范围过滤，否则跨表分段查询时关联不上；同一主键有多条记录时取时间字段最新的一条。</span>
          </div>
        </div>

        <template v-else-if="editor.ruleType === 'column_mask' || editor.ruleType === 'column_deny'">
          <div class="field">
            <label>字段匹配 <span class="req">*</span></label>
            <TagsInput v-model="editor.cfg.patterns" placeholder="输入后回车添加，例如 *mobile*、bank_account" />
            <span class="hint">按字段名匹配，支持 * 通配。{{ editor.ruleType === 'column_mask' ? '命中的字段在结果与 CSV 中打码。' : '命中的字段不允许出现在查询里。' }}</span>
          </div>
          <div v-if="editor.ruleType === 'column_mask'" class="field">
            <label for="hr-ex">豁免权限点</label>
            <input id="hr-ex" v-model="editor.cfg.exemptPerm" class="input mono" placeholder="data:sensitive" />
            <span class="hint">拥有该权限点的角色看到明文；留空表示所有人都脱敏</span>
          </div>
        </template>

        <div v-else-if="editor.ruleType === 'row_limit'" class="form-row">
          <div class="field">
            <label for="hr-pv">预览行数</label>
            <input id="hr-pv" v-model.number="editor.cfg.preview" class="input" type="number" min="1" />
            <span class="hint">明细页面最多展示多少行</span>
          </div>
          <div class="field">
            <label for="hr-ep">导出行数</label>
            <input id="hr-ep" v-model.number="editor.cfg.export" class="input" type="number" min="1" />
            <span class="hint">完整 CSV 的行数上限</span>
          </div>
        </div>

        <div v-else-if="editor.ruleType === 'join_policy'" class="field">
          <label>跨表策略</label>
          <Select v-model="editor.cfg.mode" :options="joinOptions" />
        </div>

        <template v-else-if="editor.ruleType === 'memory_filter'">
          <div class="form-row-3">
            <div class="field">
              <label for="hr-ms">相似度阈值</label>
              <input id="hr-ms" v-model.number="editor.cfg.minScore" class="input" type="number" min="0" max="1" step="0.05" />
            </div>
            <div class="field">
              <label for="hr-tk">TopK</label>
              <input id="hr-tk" v-model.number="editor.cfg.topK" class="input" type="number" min="1" max="50" />
            </div>
            <div class="field">
              <label for="hr-mc">长度上限（字）</label>
              <input id="hr-mc" v-model.number="editor.cfg.maxChars" class="input" type="number" min="200" step="500" />
            </div>
          </div>
          <label class="check" style="margin-bottom: 12px">
            <input type="checkbox" :checked="editor.cfg.humanFirst !== false" @change="onHumanFirst" />
            人工记忆优先（与大模型记忆冲突时以用户记忆库为准，同源未改动的拷贝去重）
          </label>
        </template>

        <div class="row" style="margin-bottom: 10px">
          <button type="button" class="link-btn small" :aria-expanded="editor.advanced" @click="toggleAdvanced">
            <ChevronDown v-if="editor.advanced" /><ChevronRight v-else /> {{ editor.advanced ? '切回表单' : '高级：直接编辑 JSON' }}
          </button>
        </div>
      </fieldset>

      <label class="check">
        <input v-model="editor.enabled" type="checkbox" /> 保存后立即启用
      </label>

      <template #footer>
        <button class="btn" @click="editor.open = false">取消</button>
        <button class="btn btn-primary" :disabled="editor.saving" @click="save"><LoaderCircle v-if="editor.saving" class="spin" />保存</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
.dim { opacity: .55; transition: opacity .15s; }
.flow { list-style: none; margin: 0 0 20px; padding: 0; display: flex; align-items: stretch; gap: 6px; }
.flow-step { flex: 1; min-width: 0; display: flex; align-items: center; gap: 6px; }
.flow-card { flex: 1; min-width: 0; height: 100%; display: flex; gap: 10px; padding: 12px 14px; background: var(--bg-elev); border: 1px solid var(--border); border-radius: var(--radius-lg); }
.flow-no { width: 22px; height: 22px; border-radius: 50%; background: var(--primary); color: var(--on-primary); font-size: 12px; font-weight: 700; display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.flow-title { font-weight: 650; }
.flow-desc { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); margin-top: 3px; line-height: 1.5; }
.flow-arrow { width: 16px; height: 16px; color: var(--text-4); flex-shrink: 0; }
.check-grid { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); gap: 18px; }
.check-result { min-height: 220px; min-width: 0; transition: opacity .15s; }
.verdict { display: inline-flex; align-items: center; gap: 6px; font-weight: 650; font-size: calc(var(--fs) + 1px); }
.verdict svg { width: 17px; height: 17px; }
.verdict.ok { color: var(--green-text); }
.verdict.bad { color: var(--red-text); }
.plain { margin: 0; padding-left: 18px; font-size: calc(var(--fs) - 0.5px); line-height: 1.8; color: var(--text-2); }
.bad-list { color: var(--red-text); }
.ref-list { display: flex; flex-wrap: wrap; gap: 8px 18px; padding: 10px 12px; border: 1px solid var(--border); border-radius: var(--radius); max-height: 150px; overflow: auto; }
@media (max-width: 1100px) {
  .flow { flex-wrap: wrap; }
  .flow-step { flex: 1 1 30%; }
  .flow-arrow { display: none; }
  .check-grid { grid-template-columns: 1fr; }
}
@media (max-width: 760px) {
  .flow-step { flex: 1 1 100%; }
}
</style>
