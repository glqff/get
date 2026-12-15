<script setup lang="ts">
/**
 * 指标推送任务（kind 决定是哪一种）：
 * - governance 治理推送：给自己负责的域建监控任务，每天把这个域的指标治理日报推到飞书 / 钉钉 / 企业微信；
 * - alert 阈值定时任务：定时取指标最近 N 天的按天数据，最新值（或较前一天的变化）超过阈值就推送卡片（表格 + 折线 / 柱状图）。
 * 预览只取数、组卡片，不发送；「立即推送」会真的发消息，需要确认。
 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { BellRing, Eye, History, LoaderCircle, Pencil, Plus, RefreshCw, Send, Trash2, TrendingUp } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import Switch from '@/components/ui/Switch.vue'
import Empty from '@/components/ui/Empty.vue'
import CardPreview from '@/components/metric/CardPreview.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, fmtTime, duration } from '@/utils/format'
import { metricApi, type Metric } from '@/api/metric'
import {
  CHANNEL_LABEL, GOV_SECTIONS, OPS, WEEKDAYS, cronOf, defaultAlertConfig, describeCron, metricOpsApi, parseCron,
  type ChannelOption, type MetricTask, type Preview, type Schedule, type TaskKind, type TaskRun,
} from '@/api/metricOps'

const props = defineProps<{ kind: TaskKind; canEdit: boolean }>()
const isAlert = computed(() => props.kind === 'alert')

// ---------------- 列表 ----------------
const tasks = ref<MetricTask[]>([])
const loading = ref(true)
const channels = ref<ChannelOption[]>([])
const metrics = ref<Metric[]>([])
const domains = ref<string[]>([])

async function load() {
  loading.value = true
  try {
    tasks.value = await metricOpsApi.tasks(props.kind)
  } catch {
    /* 错误已提示 */
  } finally {
    loading.value = false
  }
}
async function loadOptions() {
  const [c, m, d] = await Promise.all([
    metricOpsApi.channelOptions().catch(() => [] as ChannelOption[]),
    isAlert.value ? metricApi.list({ size: 200 }).then((p) => p?.records || []).catch(() => [] as Metric[]) : Promise.resolve([] as Metric[]),
    metricApi.domains().catch(() => [] as string[]),
  ])
  channels.value = c
  metrics.value = m
  domains.value = d
}

const STATUS: Record<string, { label: string; tag: string }> = {
  sent: { label: '已推送', tag: 'tag-green' },
  quiet: { label: '未触发', tag: '' },
  failed: { label: '失败', tag: 'tag-red' },
}
const opLabel = (op?: string) => OPS.find((o) => o.value === op)?.label || '>'
function ruleText(t: MetricTask): string {
  const c = t.config || {}
  const unit = c.mode === 'dod_pct' ? '%' : t.metric?.unit || ''
  const what = c.mode === 'dod_pct' ? '较前一天变化' : t.metric?.name || '指标'
  return `${what} ${opLabel(c.op)} ${Number(c.threshold ?? 0).toLocaleString('zh-CN')}${unit}` + (c.dimension ? ` · 按 ${c.dimension} 拆分` : '')
}

async function toggleEnabled(t: MetricTask, v: boolean) {
  try {
    await metricOpsApi.update(t.id!, { enabled: v })
    t.enabled = v
    toast.success(v ? '已启用' : '已停用')
    load()
  } catch {
    /* 错误已提示 */
  }
}
async function remove(t: MetricTask) {
  const ok = await confirm({ title: '删除任务', message: `确定删除「${t.name}」吗？执行记录一起删除。`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await metricOpsApi.remove(t.id!)
    toast.success('已删除')
    load()
  } catch {
    /* 错误已提示 */
  }
}
async function pushNow(t: MetricTask) {
  const where = (t.channel ? `${CHANNEL_LABEL[t.channel.type] || ''}「${t.channel.name}」` : '所选通道') + (t.chatId ? `的群 ${t.chatId}` : '')
  const ok = await confirm({
    title: '立即推送',
    message: `会马上取数并把卡片发到${where}（不管有没有触发阈值都会发）。确定发送吗？`,
    okText: '发送',
  })
  if (!ok) return
  try {
    const r = await metricOpsApi.runNow(t.id!)
    if (r.status === 'failed') toast.error('推送失败：' + (r.error || '未知错误'))
    else toast.success('已推送')
    load()
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 新建 / 编辑 ----------------
const formOpen = ref(false)
const editing = ref<MetricTask | null>(null)
const form = reactive<MetricTask>(blank())
const sched = reactive<Schedule>(parseCron('0 9 * * *'))
const saving = ref(false)
const advanced = ref(false)
const FREQS: { value: Schedule['freq']; label: string }[] = [
  { value: 'daily', label: '每天' }, { value: 'weekdays', label: '工作日' }, { value: 'weekly', label: '每周' },
  { value: 'hourly', label: '每小时' }, { value: 'custom', label: '自定义' },
]

function blank(): MetricTask {
  return {
    kind: props.kind, name: '', domain: null, metricId: null, cron: props.kind === 'governance' ? '30 10 * * *' : '0 9 * * *',
    channelId: '', chatId: '', enabled: true,
    config: props.kind === 'governance' ? { sections: GOV_SECTIONS.map((s) => s.value), reportIdleDays: 30 } : defaultAlertConfig(),
  }
}
function openForm(t: MetricTask | null) {
  editing.value = t
  const b = t ? JSON.parse(JSON.stringify(t)) : blank()
  Object.assign(form, blank(), b)
  form.config = { ...(blank().config), ...(b.config || {}) }
  if (!form.channelId) form.channelId = channels.value.find((c) => c.isDefault)?.id || channels.value[0]?.id || ''
  Object.assign(sched, parseCron(form.cron))
  advanced.value = !!form.config.customSql
  formOpen.value = true
}
const channelOptions = computed(() => channels.value.map((c) => ({
  label: `${CHANNEL_LABEL[c.type] || c.type} · ${c.name}`, value: c.id, sub: c.status === 'active' ? '' : '已停用', disabled: c.status === 'disabled',
})))
const formChannel = computed(() => channels.value.find((c) => c.id === form.channelId))
const metricOptions = computed(() => metrics.value.map((m) => ({ label: m.name, value: m.id, sub: m.code + (m.caliberSql ? '' : ' · 没有口径 SQL') })))
const formMetric = computed(() => metrics.value.find((m) => m.id === form.metricId))
const dimOptions = computed(() => (formMetric.value?.dimensions || []).map((d) => ({ label: d, value: d })))
const domainOptions = computed(() => [{ label: '全部域', value: null }, ...domains.value.map((d) => ({ label: d, value: d }))])
const thresholdUnit = computed(() => (form.config.mode === 'dod_pct' ? '%' : formMetric.value?.unit || ''))

watch(() => form.metricId, (id, old) => {
  if (!formOpen.value || id === old) return
  const m = metrics.value.find((x) => x.id === id)
  if (m && !form.name) form.name = `${m.name}监控`
  if (form.config.dimension && !(m?.dimensions || []).includes(form.config.dimension)) form.config.dimension = ''
})
watch(() => form.domain, (d) => {
  if (formOpen.value && props.kind === 'governance' && !form.name) form.name = `${d || '全部域'}指标治理日报`
})

function payload(): MetricTask {
  form.cron = cronOf(sched)
  const cfg = { ...form.config }
  if (isAlert.value && !advanced.value) cfg.customSql = ''
  return { ...form, config: cfg, chatId: formChannel.value?.type === 'feishu' ? form.chatId || '' : '' }
}
async function save() {
  saving.value = true
  try {
    const body = payload()
    if (editing.value?.id) await metricOpsApi.update(editing.value.id, body)
    else await metricOpsApi.create(body)
    toast.success('已保存')
    formOpen.value = false
    load()
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}

// ---------------- 预览（不发送） ----------------
const previewOpen = ref(false)
const previewing = ref(false)
const preview = ref<Preview | null>(null)
const previewError = ref('')
async function openPreview(t: Partial<MetricTask>) {
  preview.value = null
  previewError.value = ''
  previewOpen.value = true
  previewing.value = true
  try {
    preview.value = await metricOpsApi.preview(t)
  } catch (e: any) {
    previewError.value = e?.message || '预览失败'
  } finally {
    previewing.value = false
  }
}
function previewForm() {
  openPreview({ ...payload(), id: editing.value?.id })
}

// ---------------- 执行记录 ----------------
const runsOpen = ref(false)
const runsTask = ref<MetricTask | null>(null)
const runs = ref<TaskRun[]>([])
const runCard = ref<TaskRun | null>(null)
async function openRuns(t: MetricTask) {
  runsTask.value = t
  runs.value = []
  runCard.value = null
  runsOpen.value = true
  try {
    runs.value = await metricOpsApi.taskRuns(t.id!)
  } catch {
    /* 错误已提示 */
  }
}

const intro = computed(() => isAlert.value
  ? '定时取指标最近几天的按天数据，最新一天的值（或较前一天的变化）超过阈值就把卡片推到群里：摘要 + 表格 + 折线 / 柱状图。可以按一个维度拆开看哪些超了。取数用任务创建人的身份，同样经过数据过滤 Harness。'
  : '给自己负责的域建一个监控任务，每天把这个域的指标治理日报推到群里：昨天自动解析的结果、被问最多的指标、待治理的问题（缺口径、索引失败、草稿、没人问、疑似重名）和近 7 天走势。')

onMounted(() => {
  load()
  loadOptions()
})
</script>

<template>
  <div class="tp">
    <div class="tp-bar">
      <p class="hint tp-intro">{{ intro }}</p>
      <span class="spacer" />
      <button class="btn btn-sm btn-ghost" title="刷新" :disabled="loading" @click="load"><RefreshCw :class="{ spin: loading }" /></button>
      <button v-if="canEdit" class="btn btn-primary btn-sm" @click="openForm(null)"><Plus /> {{ isAlert ? '新建定时任务' : '新建治理推送' }}</button>
    </div>

    <div v-if="loading && !tasks.length" class="card card-pad"><div v-for="i in 3" :key="i" class="skeleton" style="height: 30px; margin-bottom: 10px" /></div>
    <div v-else-if="!tasks.length" class="card">
      <Empty :icon="isAlert ? TrendingUp : BellRing" :title="isAlert ? '还没有指标定时任务' : '还没有治理推送'"
             :description="isAlert ? '选一个指标，设好阈值和推送时间，超过阈值时就会在群里收到卡片。' : '选一个你负责的域，每天在群里收到这个域的指标治理日报。'">
        <button v-if="canEdit" class="btn btn-primary btn-sm" @click="openForm(null)"><Plus /> 新建</button>
      </Empty>
    </div>
    <div v-else class="table-wrap">
      <table class="table">
        <thead>
          <tr>
            <th>名称</th><th>{{ isAlert ? '监控规则' : '覆盖的域' }}</th><th>推送时间</th><th>推送到</th><th>最近一次</th><th>启用</th><th class="actions">操作</th>
          </tr>
        </thead>
        <tbody>
          <tr v-for="t in tasks" :key="t.id">
            <td style="min-width: 160px">
              <div class="cell-main">{{ t.name }}</div>
              <div class="cell-sub">{{ t.ownerName ? t.ownerName + ' 创建' : '' }}</div>
            </td>
            <td style="max-width: 320px">
              <template v-if="isAlert">
                <div class="cell-main ellipsis" :title="ruleText(t)">{{ ruleText(t) }}</div>
                <div class="cell-sub">{{ t.config?.pushWhen === 'always' ? '每次都推送' : '触发时才推送' }} · {{ t.config?.chartType === 'bar' ? '柱状图' : '折线图' }}</div>
              </template>
              <template v-else>
                <div class="cell-main">{{ t.domain || '全部域' }}</div>
                <div class="cell-sub">{{ (t.config?.sections || []).length }} 项内容</div>
              </template>
            </td>
            <td class="nowrap">
              <div>{{ describeCron(t.cron) }}</div>
              <div v-if="t.enabled && t.nextRunAt" class="cell-sub">下次 {{ fmtTime(t.nextRunAt).slice(5, 16) }}</div>
            </td>
            <td class="nowrap">
              <template v-if="t.channel">{{ CHANNEL_LABEL[t.channel.type] || t.channel.type }} · {{ t.channel.name }}</template>
              <span v-else class="danger-text">通道已删除</span>
              <div v-if="t.chatId" class="cell-sub mono">{{ t.chatId }}</div>
            </td>
            <td style="max-width: 280px">
              <template v-if="t.lastStatus">
                <span class="tag" :class="STATUS[t.lastStatus]?.tag">{{ STATUS[t.lastStatus]?.label }}</span>
                <span class="small muted"> {{ ago(t.lastRunAt) }}</span>
                <div class="cell-sub ellipsis" :title="t.lastMessage || ''">{{ t.lastMessage }}</div>
              </template>
              <span v-else class="faint">还没执行过</span>
            </td>
            <td><Switch :model-value="t.enabled" :disabled="!t.canEdit" @update:model-value="toggleEnabled(t, $event)" /></td>
            <td class="actions nowrap">
              <button class="icon-btn" title="预览卡片（不发送）" @click="openPreview({ id: t.id })"><Eye /></button>
              <button class="icon-btn" title="执行记录" @click="openRuns(t)"><History /></button>
              <template v-if="t.canEdit">
                <button class="icon-btn" title="立即推送" @click="pushNow(t)"><Send /></button>
                <button class="icon-btn" title="编辑" @click="openForm(t)"><Pencil /></button>
                <button class="icon-btn danger" title="删除" @click="remove(t)"><Trash2 /></button>
              </template>
            </td>
          </tr>
        </tbody>
      </table>
    </div>

    <!-- 新建 / 编辑 -->
    <Modal :open="formOpen" :title="(editing ? '编辑' : '新建') + (isAlert ? '指标定时任务' : '指标治理推送')" width="720px" @close="formOpen = false">
      <div class="field">
        <label>任务名称 <span class="req">*</span></label>
        <input v-model="form.name" class="input" maxlength="128" :placeholder="isAlert ? '例如：风控GMV 日监控' : '例如：交易域指标治理日报'" />
      </div>

      <template v-if="isAlert">
        <div class="form-row">
          <div class="field">
            <label>监控的指标 <span class="req">*</span></label>
            <Select v-model="form.metricId" :options="metricOptions" searchable placeholder="选择指标" label="监控的指标" />
          </div>
          <div class="field">
            <label>按维度拆分</label>
            <Select v-model="form.config.dimension" :options="dimOptions" clearable searchable placeholder="不拆分，看总数" label="按维度拆分" />
          </div>
        </div>
        <div class="field">
          <label>判断规则 <span class="req">*</span></label>
          <div class="tp-rule">
            <div class="segmented">
              <button :class="{ active: form.config.mode === 'value' }" @click="form.config.mode = 'value'">数值</button>
              <button :class="{ active: form.config.mode === 'dod_pct' }" @click="form.config.mode = 'dod_pct'">较前一天变化率</button>
            </div>
            <div class="tp-op"><Select v-model="form.config.op" :options="OPS" size="sm" label="比较方式" /></div>
            <input v-model.number="form.config.threshold" type="number" class="input tp-th" placeholder="阈值" aria-label="阈值" />
            <span class="muted">{{ thresholdUnit }}</span>
          </div>
          <div class="hint">
            {{ form.config.mode === 'dod_pct' ? '较前一天变化率：正数表示涨幅（如 > 20 是涨了 20% 以上），负数表示跌幅（如 < -20 是跌了 20% 以上）。' : '拿判断日期那一天的值和阈值比较；按维度拆分时每个维度值分别比较。' }}
          </div>
        </div>
        <div class="form-row-3">
          <div class="field">
            <label>判断日期</label>
            <div class="segmented">
              <button :class="{ active: form.config.evalDay === 'latest' }" @click="form.config.evalDay = 'latest'">最近有数据的一天</button>
              <button :class="{ active: form.config.evalDay === 'yesterday' }" @click="form.config.evalDay = 'yesterday'">昨天</button>
            </div>
          </div>
          <div class="field">
            <label>看最近几天</label>
            <input v-model.number="form.config.windowDays" type="number" min="3" max="90" class="input" />
          </div>
          <div class="field">
            <label>拆分后取前几个</label>
            <input v-model.number="form.config.topN" type="number" min="1" max="50" class="input" :disabled="!form.config.dimension" />
          </div>
        </div>
        <div class="form-row">
          <div class="field">
            <label>图表</label>
            <div class="segmented">
              <button :class="{ active: form.config.chartType === 'line' }" @click="form.config.chartType = 'line'">折线图</button>
              <button :class="{ active: form.config.chartType === 'bar' }" @click="form.config.chartType = 'bar'">柱状图</button>
            </div>
            <div class="hint">{{ form.config.dimension ? '柱状图：判断日期各维度的值；折线图：前 5 个维度的走势' : '最近几天的走势，带阈值虚线' }}</div>
          </div>
          <div class="field">
            <label>什么时候推送</label>
            <div class="segmented">
              <button :class="{ active: form.config.pushWhen === 'triggered' }" @click="form.config.pushWhen = 'triggered'">触发时才推送</button>
              <button :class="{ active: form.config.pushWhen === 'always' }" @click="form.config.pushWhen = 'always'">每次都推送</button>
            </div>
          </div>
        </div>
        <button class="link-btn small" style="margin-bottom: 10px" @click="advanced = !advanced">{{ advanced ? '收起' : '展开' }}自定义取数 SQL</button>
        <div v-if="advanced" class="field">
          <label>自定义取数 SQL</label>
          <textarea v-model="form.config.customSql" class="textarea mono" rows="5" placeholder="SELECT pt AS dt, SUM(pay_amt) / 100 AS value FROM … WHERE pt BETWEEN '{start}' AND '{end}' GROUP BY pt" />
          <div class="hint">口径 SQL 自带分组、或者没法自动改写成按天汇总时用。输出 dt、value 两列（按维度拆分再加一列 dim），用 {start}、{end} 表示日期区间。留空则用指标的口径 SQL 自动改写。</div>
        </div>
      </template>

      <template v-else>
        <div class="field">
          <label>覆盖的域</label>
          <Select v-model="form.domain" :options="domainOptions" searchable placeholder="全部域" label="覆盖的域" />
        </div>
        <div class="field">
          <label>推送内容</label>
          <div class="tp-secs">
            <label v-for="s in GOV_SECTIONS" :key="s.value" class="tp-sec">
              <input v-model="form.config.sections" type="checkbox" :value="s.value" />
              <span><b>{{ s.label }}</b><span class="hint tp-sec-hint">{{ s.hint }}</span></span>
            </label>
          </div>
          <div v-if="form.config.sections?.includes('reports')" class="tp-idle">
            <span class="muted">低频报表：超过</span>
            <input v-model.number="form.config.reportIdleDays" type="number" min="7" max="365" class="input input-sm tp-idle-days" aria-label="超过多少天没人打开算低频报表" />
            <span class="muted">天没人打开算低频（7~365 天）</span>
          </div>
        </div>
      </template>

      <div class="field">
        <label>推送时间</label>
        <div class="tp-sched">
          <div class="segmented">
            <button v-for="f in FREQS" :key="f.value" :class="{ active: sched.freq === f.value }" @click="sched.freq = f.value">{{ f.label }}</button>
          </div>
          <div v-if="sched.freq === 'weekly'" class="tp-op"><Select v-model="sched.weekday" :options="WEEKDAYS.map((w, i) => ({ label: w, value: i + 1 }))" size="sm" label="星期几" /></div>
          <input v-if="['daily', 'weekdays', 'weekly'].includes(sched.freq)" v-model="sched.time" type="time" class="input input-sm tp-time" aria-label="推送时刻" />
          <template v-if="sched.freq === 'hourly'"><span class="muted">第</span><input v-model.number="sched.minute" type="number" min="0" max="59" class="input input-sm tp-min" aria-label="第几分钟" /><span class="muted">分</span></template>
          <input v-if="sched.freq === 'custom'" v-model="sched.cron" class="input input-sm mono tp-cron" placeholder="分 时 日 月 周，例如 0 9 * * 1-5" aria-label="cron 表达式" />
        </div>
        <div class="hint">{{ isAlert ? '按天的指标一般每天推一次；需要更勤时可以选每小时。' : '自动解析默认每天 10:00 跑完，治理推送放在它之后（默认 10:30）。' }}</div>
      </div>

      <div class="form-row">
        <div class="field">
          <label>推送到 <span class="req">*</span></label>
          <Select v-model="form.channelId" :options="channelOptions" placeholder="选择消息通道" label="推送到" />
          <div v-if="!channels.length" class="hint">还没有消息通道，先在「运营 → 消息通道」里添加飞书、钉钉或企业微信机器人。</div>
        </div>
        <div v-if="formChannel?.type === 'feishu'" class="field">
          <label>飞书群 chat_id</label>
          <input v-model="form.chatId" class="input mono" :placeholder="formChannel.defaultChatId ? '留空 = 默认群 ' + formChannel.defaultChatId : '留空 = 通道的默认群'" />
        </div>
      </div>
      <div class="row tp-enable">
        <Switch v-model="form.enabled" label="启用（到点自动执行）" />
        <span>启用</span><span class="hint">打开后到点自动执行并推送；先关着也可以，用「预览卡片」看效果</span>
      </div>

      <template #footer>
        <button class="btn" @click="formOpen = false">取消</button>
        <button class="btn" :disabled="previewing" @click="previewForm"><Eye /> 预览卡片</button>
        <button class="btn btn-primary" :disabled="saving" @click="save">保存</button>
      </template>
    </Modal>

    <!-- 预览 -->
    <Modal :open="previewOpen" title="卡片预览" subtitle="现在取一次数、组好卡片给你看，不会发送到群里。" width="820px" @close="previewOpen = false">
      <div v-if="previewing" class="empty" style="padding: 48px 16px">
        <LoaderCircle class="spin" style="width: 22px; height: 22px" />
        <div>正在取数并组装卡片…</div>
      </div>
      <div v-else-if="previewError" class="notice notice-danger">{{ previewError }}</div>
      <template v-else-if="preview">
        <div class="row wrap" style="margin-bottom: 10px; gap: 8px">
          <span v-if="isAlert" class="tag" :class="preview.triggered ? 'tag-red' : 'tag-green'">{{ preview.triggered ? '现在会触发' : '现在不会触发' }}</span>
          <span class="small muted">{{ preview.push ? '定时执行时会推送到' : '定时执行时不推送（只在触发时推送）；目标通道：' }} {{ CHANNEL_LABEL[preview.channelType] || preview.channelType }} · {{ preview.channelName }}</span>
        </div>
        <CardPreview :card="preview.card" :render="preview.render" :channel-name="preview.channelName" />
        <div v-if="preview.renderError" class="notice notice-warn" style="margin-top: 10px">消息体渲染失败：{{ preview.renderError }}</div>
      </template>
      <template #footer><button class="btn btn-primary" @click="previewOpen = false">关闭</button></template>
    </Modal>

    <!-- 执行记录 -->
    <Modal :open="runsOpen" :title="'执行记录 · ' + (runsTask?.name || '')" width="820px" @close="runsOpen = false">
      <div v-if="!runs.length" class="empty-box">还没有执行记录</div>
      <div v-else class="table-wrap">
        <table class="table">
          <thead><tr><th>时间</th><th>触发</th><th>结果</th><th>摘要</th><th class="num">耗时</th><th></th></tr></thead>
          <tbody>
            <tr v-for="r in runs" :key="r.id" :class="{ on: runCard?.id === r.id }">
              <td class="nowrap muted">{{ fmtTime(r.startedAt) }}</td>
              <td>{{ r.triggerType === 'schedule' ? '定时' : '手动' }}</td>
              <td><span class="tag" :class="STATUS[r.status]?.tag">{{ STATUS[r.status]?.label }}</span></td>
              <td style="max-width: 360px"><span :class="{ 'danger-text': r.status === 'failed' }">{{ r.status === 'failed' ? r.error : r.summary }}</span></td>
              <td class="num muted">{{ duration(r.durationMs) }}</td>
              <td><button v-if="r.card" class="link-btn small" @click="runCard = runCard?.id === r.id ? null : r">{{ runCard?.id === r.id ? '收起' : '看卡片' }}</button></td>
            </tr>
          </tbody>
        </table>
      </div>
      <div v-if="runCard?.card" style="margin-top: 12px"><CardPreview :card="runCard.card" /></div>
      <template #footer><button class="btn btn-primary" @click="runsOpen = false">关闭</button></template>
    </Modal>
  </div>
</template>

<style scoped>
.tp { display: flex; flex-direction: column; gap: 12px; }
.tp-bar { display: flex; align-items: flex-start; gap: 8px; }
.tp-intro { margin: 2px 0 0; max-width: 900px; line-height: 1.7; }
.tp-rule, .tp-sched { display: flex; flex-wrap: wrap; align-items: center; gap: 8px; }
.tp-op { width: 92px; }
.tp-th { width: 160px; }
.tp-time { width: 120px; }
.tp-min { width: 70px; }
.tp-cron { width: 260px; }
.tp-secs { display: flex; flex-direction: column; gap: 6px; }
.tp-sec { display: flex; gap: 8px; align-items: baseline; font-weight: 400; cursor: pointer; }
.tp-sec-hint { margin-left: 8px; }
.tp-idle { display: flex; align-items: center; gap: 6px; margin-top: 8px; padding-left: 22px; flex-wrap: wrap; }
.tp-idle-days { width: 72px; }
.tp-enable { gap: 8px; }
tr.on td { background: var(--primary-soft); }
</style>
