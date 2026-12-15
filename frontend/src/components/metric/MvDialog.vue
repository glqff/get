<script setup lang="ts">
/**
 * 一个指标的物化加速详情：数据源、视图状态、改写命中验证、维度选择、刷新方式、建视图语句。
 * 视图在建 / 刷新时每 5 秒查一次进度。
 */
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { AlertTriangle, Check, ChevronDown, ChevronRight, Copy, Database, Gauge, LoaderCircle, Power, RefreshCw, ShieldCheck, Wrench, X, Zap } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, copyText, duration, fmtTime, thousands } from '@/utils/format'
import { MV_STATUS, describeRefresh, engineLabel, metricMvApi, type MvDetail, type MvDim } from '@/api/metricMv'

const props = defineProps<{ open: boolean; metricId: number | null; metricName?: string; canEdit: boolean }>()
const emit = defineEmits<{ close: []; changed: [] }>()

const d = ref<MvDetail | null>(null)
const loading = ref(false)
const busy = ref<'' | 'build' | 'refresh' | 'verify' | 'off' | 'plan'>('')
const showDdl = ref(false)
let timer = 0

const mv = computed(() => d.value?.mv)
const st = computed(() => MV_STATUS[mv.value?.status || 'none'] || { label: mv.value?.status || '', tag: '' })
const hasView = computed(() => !!mv.value?.mvName && ['building', 'ready', 'stale', 'failed'].includes(mv.value?.status || ''))
const working = computed(() => ['building', 'pending'].includes(mv.value?.status || ''))
const verify = computed(() => mv.value?.verify || null)

// ---------------- 维度与刷新方式（重建时用） ----------------
const candidates = computed<MvDim[]>(() => mv.value?.plan?.candidates || [])
const picked = ref<string[]>([])
const custom = computed(() => !!mv.value?.customDims?.length)
const refreshMode = ref<'hourly' | 'daily' | 'manual'>('hourly')
const refreshTime = ref('02:00')
const refreshValue = computed(() => (refreshMode.value === 'daily' ? `daily@${refreshTime.value || '02:00'}` : refreshMode.value))

function syncForm() {
  const m = mv.value
  picked.value = (m?.dims || []).map((x) => x.name)
  const r = m?.refresh || d.value?.defaultRefresh || 'hourly'
  if (r.startsWith('daily@')) {
    refreshMode.value = 'daily'
    refreshTime.value = r.slice(6)
  } else refreshMode.value = r === 'manual' ? 'manual' : 'hourly'
}
const dimsChanged = computed(() => {
  const a = [...picked.value].sort().join(',')
  const b = (mv.value?.dims || []).map((x) => x.name).sort().join(',')
  return a !== b
})
const refreshChanged = computed(() => refreshValue.value !== (mv.value?.refresh || d.value?.defaultRefresh || 'hourly'))
function toggleDim(name: string) {
  picked.value = picked.value.includes(name) ? picked.value.filter((x) => x !== name) : [...picked.value, name]
}

// ---------------- 加载与轮询 ----------------
async function load(live = true) {
  if (!props.metricId) return
  loading.value = !d.value
  try {
    d.value = await metricMvApi.detail(props.metricId, live)
    syncForm()
  } catch {
    /* 错误已提示 */
  } finally {
    loading.value = false
  }
  schedule()
}
function schedule() {
  window.clearTimeout(timer)
  if (props.open && working.value) timer = window.setTimeout(() => load(true), 5000)
}
watch(() => [props.open, props.metricId] as const, ([open]) => {
  window.clearTimeout(timer)
  if (open) {
    d.value = null
    showDdl.value = false
    load(true)
  }
}, { immediate: true })
onBeforeUnmount(() => window.clearTimeout(timer))

// ---------------- 操作 ----------------
async function build(opts: { dims?: string[] } = {}) {
  if (!props.metricId) return
  busy.value = 'build'
  try {
    d.value = await metricMvApi.build(props.metricId, { ...opts, refresh: refreshValue.value })
    syncForm()
    const s = d.value?.mv?.status
    if (s === 'building') toast.success('已提交建视图，建好后会自动验证一次')
    else if (s === 'failed' || s === 'unsupported') toast.warning(d.value?.mv?.message || '没有建成')
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    busy.value = ''
  }
  schedule()
}
async function refresh() {
  if (!props.metricId) return
  busy.value = 'refresh'
  try {
    d.value = await metricMvApi.refresh(props.metricId)
    toast.success('已触发刷新：只重算底表有变化的分区')
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    busy.value = ''
  }
  schedule()
}
async function runVerify() {
  if (!props.metricId) return
  busy.value = 'verify'
  try {
    d.value = await metricMvApi.verify(props.metricId)
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    busy.value = ''
  }
}
async function turnOff() {
  if (!props.metricId) return
  const ok = await confirm({
    title: '关闭物化加速',
    message: '会删掉这个指标的物化视图，之后查询照常查底表；口径变化时也不会再自动重建。随时可以重新建。',
    danger: true,
    okText: '关闭加速',
  })
  if (!ok) return
  busy.value = 'off'
  try {
    d.value = await metricMvApi.off(props.metricId)
    toast.success('已关闭加速，视图已删除')
    emit('changed')
  } catch {
    /* 错误已提示 */
  } finally {
    busy.value = ''
  }
}

// ---------------- 展示用 ----------------
const ratio = computed(() => {
  const m = mv.value
  if (!m?.rowsCount || !m?.baseRows) return null
  return m.rowsCount / m.baseRows
})
const estRatio = computed(() => {
  const p = mv.value?.plan
  if (!p?.est_rows_30d || !p?.base_rows_30d) return null
  return Math.min(p.est_rows_30d / p.base_rows_30d, 1)
})
function pct(x: number) {
  return x >= 0.995 ? Math.round(x * 100) + '%' : (x * 100).toFixed(x < 0.1 ? 1 : 0) + '%'
}
const speed = computed(() => {
  const v = verify.value
  if (!v || !v.mv_ms || !v.base_ms) return ''
  const r = v.base_ms / v.mv_ms
  if (r >= 1.2) return `快 ${r.toFixed(r >= 10 ? 0 : 1)} 倍`
  if (r <= 0.83) return '数据量小，看不出加速'
  return '耗时差不多'
})
</script>

<template>
  <Modal :open="open" :title="'物化加速 · ' + (d?.metricName || metricName || '')" width="880px" @close="emit('close')">
    <template #head-extra>
      <span v-if="mv" class="tag" :class="st.tag" style="margin-right: 8px">
        <LoaderCircle v-if="working" class="spin" /><Zap v-else-if="mv.status === 'ready'" />{{ st.label }}
      </span>
    </template>

    <div v-if="loading" class="mv-loading"><LoaderCircle class="spin" /> 正在读取…</div>
    <template v-else-if="d && mv">
      <!-- 数据源 -->
      <div class="mv-source">
        <Database />
        <span class="bold">{{ d.pluginName || '没有数据源' }}</span>
        <span v-if="d.engine" class="tag tag-mono">{{ engineLabel(d.engine) }}</span>
        <span v-if="d.engine" class="tag" :class="d.olap ? 'tag-blue' : ''">{{ d.olap ? 'OLAP' : '非 OLAP' }}</span>
        <span v-if="d.defaultSource" class="small muted">指标没指定数据源，用的是空间默认数据源</span>
      </div>

      <!-- 不能建 -->
      <div v-if="!d.canBuild" class="notice" :class="d.olap ? 'notice-warn' : 'notice-info'">
        <AlertTriangle />
        <div>
          <div class="bold">{{ d.olap ? '这个指标暂时没法加速' : '非 OLAP 数据源不提供物化加速' }}</div>
          <div>{{ d.gateMessage }}</div>
        </div>
      </div>

      <template v-else>
        <!-- 状态说明 -->
        <div v-if="mv.status === 'failed' || mv.status === 'unsupported'" class="notice" :class="mv.status === 'failed' ? 'notice-danger' : 'notice-warn'">
          <AlertTriangle /><span class="pre">{{ mv.message }}</span>
        </div>
        <div v-else-if="mv.status === 'none' || mv.status === 'off' || mv.status === 'skipped'" class="notice notice-info">
          <Gauge />
          <span>{{ mv.message || '还没建物化视图' }}。建好后问数、试跑、定时任务里这个指标的查询会自动走视图，不用改 SQL。</span>
        </div>
        <div v-else-if="working" class="notice notice-info">
          <LoaderCircle class="spin" />
          <span>正在建视图（第一次要把底表全部算一遍，表大时需要一些时间）。建好后会自动验证一次查询有没有走视图。</span>
        </div>
        <div v-else-if="mv.status === 'stale'" class="notice notice-warn">
          <AlertTriangle /><span>底表有新数据，视图还没刷新：没刷新的日期照常查底表，结果不受影响。</span>
        </div>

        <!-- 概况 -->
        <div v-if="mv.mvName" class="mv-grid">
          <div class="mv-kv"><span class="k">物化视图</span><span class="v mono" :title="mv.mvDatabase + '.' + mv.mvName">{{ mv.mvDatabase }}.{{ mv.mvName }}</span></div>
          <div class="mv-kv"><span class="k">底表</span><span class="v mono">{{ mv.baseTable }}</span></div>
          <div class="mv-kv"><span class="k">刷新</span><span class="v">{{ describeRefresh(mv.refresh) }}<template v-if="mv.plan?.partitioned">，按分区增量</template></span></div>
          <div class="mv-kv"><span class="k">最近刷新</span><span class="v" :title="fmtTime(mv.lastRefreshAt)">{{ mv.lastRefreshAt ? ago(mv.lastRefreshAt) : '—' }}</span></div>
          <div class="mv-kv">
            <span class="k">行数</span>
            <span class="v">
              <template v-if="mv.rowsCount !== null && mv.rowsCount !== undefined">视图 {{ thousands(mv.rowsCount) }}</template>
              <template v-if="mv.baseRows"> / 底表 {{ thousands(mv.baseRows) }}</template>
              <span v-if="ratio !== null" class="muted">（{{ pct(ratio) }}）</span>
              <template v-if="mv.rowsCount === null || mv.rowsCount === undefined">—</template>
            </span>
          </div>
          <div class="mv-kv"><span class="k">时间字段</span><span class="v mono">{{ mv.timeColumn || '—' }}</span></div>
        </div>

        <!-- 验证 -->
        <section v-if="hasView || verify" class="mv-sec">
          <div class="mv-sec-head">
            <ShieldCheck /><span class="bold">查询有没有走视图</span>
            <span v-if="verify" class="small muted">· {{ mv.verifiedAt ? ago(mv.verifiedAt) + '验证' : '' }}</span>
            <span class="spacer" />
            <button v-if="canEdit && hasView" class="btn btn-sm" :disabled="!!busy || mv.status !== 'ready' && mv.status !== 'stale'" @click="runVerify">
              <LoaderCircle v-if="busy === 'verify'" class="spin" /><ShieldCheck v-else /> {{ verify ? '重新验证' : '验证' }}
            </button>
          </div>
          <template v-if="verify">
            <div class="mv-verdict">
              <span class="tag" :class="verify.all_hit ? 'tag-green' : verify.hit ? 'tag-orange' : 'tag-red'">
                <Check v-if="verify.all_hit" /><X v-else />{{ verify.all_hit ? '全部命中改写' : verify.hit ? '部分命中' : '没有命中' }}
              </span>
              <span v-if="verify.same !== null && verify.same !== undefined" class="tag" :class="verify.same ? 'tag-green' : 'tag-red'">
                <Check v-if="verify.same" /><X v-else />{{ verify.same ? '结果和查底表一致' : '结果不一致' }}
              </span>
              <span v-if="verify.mv_ms !== undefined" class="small muted">
                合计耗时：走视图 {{ duration(verify.mv_ms) }} · 查底表 {{ duration(verify.base_ms) }}<template v-if="speed">（{{ speed }}）</template>
              </span>
            </div>
            <div class="table-wrap">
              <table class="table">
                <thead><tr><th>典型查询</th><th>命中改写</th><th class="num">走视图</th><th class="num">查底表</th><th>结果</th></tr></thead>
                <tbody>
                  <tr v-for="q in verify.queries" :key="q.label">
                    <td :title="q.sql">{{ q.label }}<div v-if="q.error" class="tiny danger-text">{{ q.error }}</div></td>
                    <td><span class="tag" :class="q.hit ? 'tag-green' : 'tag-red'">{{ q.hit ? '命中' : '未命中' }}</span></td>
                    <td class="num">{{ q.mv_ms !== undefined ? duration(q.mv_ms) : '—' }}</td>
                    <td class="num">{{ q.base_ms !== undefined ? duration(q.base_ms) : '—' }}</td>
                    <td>{{ q.same === undefined ? '—' : q.same ? '一致' : '不一致' }}</td>
                  </tr>
                </tbody>
              </table>
            </div>
            <div class="hint" style="margin-top: 6px">
              「查底表」是临时关掉物化视图改写后跑同一条 SQL；两边都关掉结果缓存，各跑两次取较快的一次。底表很小时（几万行以内）改写本身的开销会盖过收益；表越大、视图比底表小得越多，加速越明显（本机 600 万行的明细表上实测快 2.5～4 倍）。
            </div>
          </template>
          <div v-else class="small muted">视图建好后会自动验证一次：用这个指标的几类典型查询看有没有走视图，并和查底表比较耗时和结果。</div>
        </section>

        <!-- 维度 -->
        <section v-if="candidates.length || mv.dims?.length" class="mv-sec">
          <div class="mv-sec-head">
            <Wrench /><span class="bold">视图里放哪些维度</span>
            <span class="small muted">· {{ custom ? '手动选择' : '自动挑选：最近 30 天基数低的维度' }}</span>
          </div>
          <div class="mv-dims">
            <label v-for="c in candidates" :key="c.name" class="check mv-dim" :class="{ on: picked.includes(c.name) }" :title="c.comment || c.name">
              <input type="checkbox" :checked="picked.includes(c.name)" :disabled="!canEdit" @change="toggleDim(c.name)" />
              <span class="mono">{{ c.name }}</span>
              <span v-if="c.comment" class="muted ellipsis mv-dim-c">{{ c.comment }}</span>
              <span class="tiny faint">{{ c.ndv !== null && c.ndv !== undefined ? c.ndv + ' 个值' : '' }}</span>
            </label>
          </div>
          <div class="hint">
            按放进视图的维度拆分的查询才会走视图；没放进去的维度照常查底表，结果不受影响。维度越多、基数越高，视图越大、加速越少。
            <template v-if="mv.plan?.distinct?.length">去重字段（{{ mv.plan.distinct.join('、') }}）会一起放进视图，保证去重计数精确。</template>
          </div>
        </section>

        <!-- 说明 -->
        <ul v-if="mv.plan?.notes?.length" class="mv-notes">
          <li v-for="n in mv.plan.notes" :key="n">{{ n }}</li>
          <li v-if="estRatio !== null && !mv.rowsCount">估算：最近 30 天视图约 {{ thousands(mv.plan.est_rows_30d) }} 行，底表 {{ thousands(mv.plan.base_rows_30d) }} 行（{{ pct(estRatio) }}）</li>
        </ul>

        <!-- 重建设置 -->
        <section v-if="canEdit" class="mv-sec">
          <div class="mv-sec-head"><RefreshCw /><span class="bold">刷新方式</span></div>
          <div class="row wrap" style="gap: 10px">
            <div class="segmented">
              <button :class="{ active: refreshMode === 'hourly' }" @click="refreshMode = 'hourly'">每小时</button>
              <button :class="{ active: refreshMode === 'daily' }" @click="refreshMode = 'daily'">每天定时</button>
              <button :class="{ active: refreshMode === 'manual' }" @click="refreshMode = 'manual'">只手动</button>
            </div>
            <input v-if="refreshMode === 'daily'" v-model="refreshTime" type="time" class="input input-sm" style="width: 120px" aria-label="每天几点刷新" />
            <span class="small muted">只重算底表有变化的分区；改了刷新方式要重建才生效</span>
          </div>
        </section>

        <!-- 建视图语句 -->
        <section v-if="mv.ddl" class="mv-sec">
          <button class="link-btn mv-toggle" @click="showDdl = !showDdl">
            <ChevronDown v-if="showDdl" /><ChevronRight v-else /> 建视图语句
          </button>
          <template v-if="showDdl">
            <div class="row" style="margin: 6px 0">
              <span class="small muted">由 GET 经数据源的内置 SQL 服务执行；没有建视图权限时，可以把这段交给 DBA</span>
              <span class="spacer" />
              <button class="btn btn-sm btn-ghost" @click="copyText(mv.ddl || '')"><Copy /> 复制</button>
            </div>
            <pre class="code-block mv-ddl">{{ mv.ddl }}</pre>
          </template>
        </section>
      </template>
    </template>

    <template #footer>
      <template v-if="canEdit && d?.canBuild && mv">
        <button v-if="hasView || mv.status === 'unsupported' || mv.status === 'skipped'" class="btn btn-ghost danger-text" :disabled="!!busy" @click="turnOff">
          <LoaderCircle v-if="busy === 'off'" class="spin" /><Power v-else /> 关闭加速
        </button>
        <span class="spacer" />
        <button v-if="hasView && !working" class="btn" :disabled="!!busy" @click="refresh">
          <LoaderCircle v-if="busy === 'refresh'" class="spin" /><RefreshCw v-else /> 立即刷新
        </button>
        <button v-if="custom" class="btn" :disabled="!!busy" title="改回按基数自动挑选维度" @click="build({ dims: [] })">改回自动挑选</button>
        <button class="btn btn-primary" :disabled="!!busy || working" @click="build(dimsChanged ? { dims: picked } : {})">
          <LoaderCircle v-if="busy === 'build'" class="spin" /><Zap v-else />
          {{ !hasView ? '建物化视图' : dimsChanged ? '按所选维度重建' : refreshChanged ? '按新的刷新方式重建' : '重建' }}
        </button>
      </template>
      <button v-else class="btn btn-primary" @click="emit('close')">关闭</button>
    </template>
  </Modal>
</template>

<style scoped>
.mv-loading { display: flex; align-items: center; justify-content: center; gap: 8px; padding: 48px 16px; color: var(--text-3); }
.mv-loading svg { width: 18px; height: 18px; }
.mv-source { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 14px; }
.mv-source > svg { width: 16px; height: 16px; color: var(--text-3); }
.mv-grid { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 10px 18px; padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius-md); margin-bottom: 14px; }
.mv-kv { display: flex; flex-direction: column; gap: 2px; min-width: 0; }
.mv-kv .k { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.mv-kv .v { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.mv-sec { margin-bottom: 16px; }
.mv-sec-head { display: flex; align-items: center; gap: 6px; margin-bottom: 8px; }
.mv-sec-head > svg { width: 15px; height: 15px; color: var(--primary-text); }
.mv-verdict { display: flex; align-items: center; flex-wrap: wrap; gap: 8px; margin-bottom: 8px; }
.mv-dims { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 6px; margin-bottom: 6px; }
.mv-dim { padding: 6px 10px; border: 1px solid var(--border); border-radius: var(--radius-md); min-width: 0; }
.mv-dim.on { border-color: var(--primary-soft-2); background: var(--primary-soft); }
.mv-dim-c { flex: 1; min-width: 0; font-size: calc(var(--fs) - 1px); }
.mv-notes { margin: 0 0 16px; padding-left: 18px; color: var(--text-2); font-size: calc(var(--fs) - 0.5px); line-height: 1.7; }
.mv-toggle { display: inline-flex; align-items: center; gap: 4px; font-weight: 600; }
.mv-toggle svg { width: 14px; height: 14px; }
.mv-ddl { margin: 0; max-height: 260px; white-space: pre-wrap; word-break: break-all; }
.pre { white-space: pre-wrap; word-break: break-word; }
@media (max-width: 760px) {
  .mv-grid { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .mv-dims { grid-template-columns: 1fr; }
}
</style>
