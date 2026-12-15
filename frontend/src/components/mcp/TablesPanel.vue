<script setup lang="ts">
/** 数据表元数据：从 MCP 数据源同步而来，向量化后用于问数时选表。可改表注释、时间字段、是否允许问数。 */
import { computed, onMounted, reactive, ref, watch } from 'vue'
import { AlertTriangle, LoaderCircle, RefreshCw, Save, Table2 } from 'lucide-vue-next'
import Select from '@/components/ui/Select.vue'
import Switch from '@/components/ui/Switch.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Pagination from '@/components/ui/Pagination.vue'
import Drawer from '@/components/ui/Drawer.vue'
import Empty from '@/components/ui/Empty.vue'
import DataTable from '@/components/chart/DataTable.vue'
import { toast } from '@/components/ui/toast'
import { fmtTime, thousands } from '@/utils/format'
import { mcpApi, type McpServer, type TableMeta } from '@/api/mcp'

const props = defineProps<{ servers: McpServer[]; canEdit: boolean }>()

const serverId = ref<number | null>(null)
const q = ref('')
const page = ref(1)
const size = 20
const total = ref(0)
const rows = ref<TableMeta[]>([])
const loading = ref(true)
const failed = ref(false)

const serverOptions = computed(() => [
  { label: '全部数据源', value: null as number | null },
  ...props.servers.map((s) => ({ label: s.name, value: s.id as number | null, sub: s.pluginKey })),
])
const serverName = (id: number) => props.servers.find((s) => s.id === id)?.name || '#' + id

const INDEX_TAG: Record<string, { label: string; cls: string }> = {
  indexed: { label: '已向量化', cls: 'tag-green' },
  pending: { label: '待向量化', cls: 'tag-orange' },
  failed: { label: '向量化失败', cls: 'tag-red' },
  skipped: { label: '未入库', cls: '' },
}
const indexTag = (s?: string) => INDEX_TAG[s || ''] || { label: s || '-', cls: '' }

async function load() {
  loading.value = true
  failed.value = false
  try {
    const r = await mcpApi.tables({ serverId: serverId.value, q: q.value.trim(), page: page.value, size })
    rows.value = r?.records || []
    total.value = r?.total || 0
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
function search() {
  page.value = 1
  load()
}
function goPage(p: number) {
  page.value = p
  load()
}
watch(serverId, search)
defineExpose({ reload: load })

// ---------------- 行内启停 ----------------
const toggling = reactive<Record<number, boolean>>({})
async function toggle(t: TableMeta, v: boolean) {
  toggling[t.id] = true
  try {
    const saved = await mcpApi.updateTable(t.id, { enabled: v })
    t.enabled = v
    if (saved?.indexStatus) t.indexStatus = saved.indexStatus
    toast.success(v ? `已允许问数使用 ${t.tableName}` : `已禁止问数使用 ${t.tableName}`)
  } catch {
    /* 错误已提示 */
  } finally {
    toggling[t.id] = false
  }
}

// ---------------- 详情抽屉 ----------------
const open = ref(false)
const cur = ref<TableMeta | null>(null)
const detailLoading = ref(false)
const saving = ref(false)
const form = reactive({ tableComment: '', timeColumn: null as string | null, enabled: true })

const columns = computed(() => (Array.isArray(cur.value?.columnsJson) ? cur.value!.columnsJson! : []))
const columnOptions = computed(() => columns.value.map((c) => ({ label: c.name, value: c.name as string | null, sub: [c.type, c.comment].filter(Boolean).join(' · ') })))
const columnRows = computed(() => columns.value.map((c) => [c.name, c.type || '', c.comment || '', c.key || '']))
const dirty = computed(() => !!cur.value && (
  form.tableComment !== (cur.value.tableComment || '') || (form.timeColumn || '') !== (cur.value.timeColumn || '') || form.enabled !== !!cur.value.enabled
))

function fill(t: TableMeta) {
  cur.value = t
  form.tableComment = t.tableComment || ''
  form.timeColumn = t.timeColumn || null
  form.enabled = !!t.enabled
}
async function openDetail(t: TableMeta) {
  fill(t)
  open.value = true
  detailLoading.value = true
  try {
    const full = await mcpApi.table(t.id)
    if (full && cur.value?.id === t.id) fill(full)
  } catch {
    /* 列表数据已足够展示 */
  } finally {
    detailLoading.value = false
  }
}
async function save() {
  if (!cur.value) return
  saving.value = true
  try {
    const saved = await mcpApi.updateTable(cur.value.id, {
      tableComment: form.tableComment.trim(),
      timeColumn: form.timeColumn || '',
      enabled: form.enabled,
    })
    toast.success('已保存，向量索引已更新')
    if (saved && saved.id) fill({ ...cur.value, ...saved })
    await load()
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}

onMounted(load)
</script>

<template>
  <div>
    <div class="toolbar">
      <div style="width: 220px"><Select v-model="serverId" :options="serverOptions" /></div>
      <SearchInput v-model="q" placeholder="搜索表名 / 注释" width="260px" @search="search" />
      <span class="spacer" />
      <button class="btn btn-sm btn-ghost" :disabled="loading" @click="load"><RefreshCw :class="{ spin: loading }" /> 刷新</button>
    </div>

    <div v-if="loading && !rows.length" class="card card-pad">
      <div v-for="i in 5" :key="i" class="skeleton" style="height: 30px; margin-bottom: 10px" />
    </div>
    <div v-else-if="failed" class="card">
      <div class="empty">
        <div class="empty-icon"><AlertTriangle /></div>
        <div class="empty-title">数据表加载失败</div>
        <button class="btn btn-sm" style="margin-top: 8px" @click="load"><RefreshCw /> 重试</button>
      </div>
    </div>
    <div v-else-if="!rows.length" class="card">
      <Empty :icon="Table2" :title="q || serverId ? '没有匹配的数据表' : '还没有同步数据表'" description="在「MCP 服务」里对数据源点「同步表结构」，表与字段会同步到这里并向量化，问数时用来选表。" />
    </div>
    <template v-else>
      <div class="table-wrap" :style="{ opacity: loading ? 0.6 : 1 }">
        <table class="table">
          <thead>
            <tr>
              <th>库.表</th><th>注释</th><th class="num">字段数</th><th>时间字段</th><th class="num">行数</th><th>索引状态</th><th>允许问数</th><th>同步时间</th>
            </tr>
          </thead>
          <tbody>
            <tr v-for="t in rows" :key="t.id" class="clickable" @click="openDetail(t)">
              <td>
                <div class="cell-main mono">{{ t.dbName }}.{{ t.tableName }}</div>
                <div class="cell-sub" style="font-family: var(--font)">{{ serverName(t.pluginId) }}</div>
              </td>
              <td class="muted" style="max-width: 320px"><div class="clamp-2">{{ t.tableComment || '—' }}</div></td>
              <td class="num">{{ Array.isArray(t.columnsJson) ? t.columnsJson.length : '—' }}</td>
              <td><span v-if="t.timeColumn" class="code-inline">{{ t.timeColumn }}</span><span v-else class="faint">未设置</span></td>
              <td class="num">{{ t.rowCount === null || t.rowCount === undefined ? '—' : thousands(t.rowCount) }}</td>
              <td><span class="tag" :class="indexTag(t.indexStatus).cls">{{ indexTag(t.indexStatus).label }}</span></td>
              <td @click.stop>
                <Switch :model-value="!!t.enabled" :disabled="!canEdit || toggling[t.id]" :label="'允许问数使用 ' + t.tableName" @change="toggle(t, $event)" />
              </td>
              <td class="muted nowrap">{{ fmtTime(t.syncedAt) }}</td>
            </tr>
          </tbody>
        </table>
      </div>
      <Pagination :page="page" :size="size" :total="total" @change="goPage" />
    </template>

    <Drawer :open="open" :title="cur ? cur.dbName + '.' + cur.tableName : ''" :subtitle="cur ? serverName(cur.pluginId) : ''" width="640px" @close="open = false">
      <template v-if="cur">
        <div class="field">
          <label for="tb-comment">表注释</label>
          <textarea id="tb-comment" v-model="form.tableComment" class="textarea" rows="2" maxlength="1024" :disabled="!canEdit" placeholder="用一句话说明这张表存什么数据；写得越清楚，问数时选表越准" />
        </div>
        <div class="form-row">
          <div class="field">
            <label>时间字段</label>
            <Select v-model="form.timeColumn" :options="columnOptions" placeholder="未设置" searchable clearable :disabled="!canEdit" />
            <span class="hint">用于时间过滤；时间范围超过 1 天的指标会按这个字段按天汇总。</span>
          </div>
          <div class="field">
            <label>允许问数使用</label>
            <div class="row" style="height: 34px">
              <Switch v-model="form.enabled" :disabled="!canEdit" label="允许问数使用" />
              <span class="small muted">{{ form.enabled ? '问数时可以选到这张表' : '问数时不会使用这张表' }}</span>
            </div>
          </div>
        </div>
        <div v-if="canEdit" class="row" style="margin-bottom: 16px">
          <button class="btn btn-primary btn-sm" :disabled="saving || !dirty" @click="save"><LoaderCircle v-if="saving" class="spin" /><Save v-else /> 保存</button>
          <span v-if="dirty" class="small muted">有未保存的修改</span>
        </div>

        <div class="row" style="margin-bottom: 8px">
          <span class="section-title">字段</span>
          <span class="tag tag-round">{{ columns.length }}</span>
          <LoaderCircle v-if="detailLoading" class="spin" style="width: 14px; height: 14px; color: var(--text-4)" />
          <span class="spacer" />
          <span class="tiny muted">行数 {{ cur.rowCount === null || cur.rowCount === undefined ? '—' : thousands(cur.rowCount) }} · 同步于 {{ fmtTime(cur.syncedAt) }}</span>
        </div>
        <DataTable v-if="columns.length" :columns="['字段', '类型', '注释', '键']" :rows="columnRows" :max-height="520" />
        <div v-else class="empty-box">没有字段信息，请重新同步表结构</div>
      </template>
    </Drawer>
  </div>
</template>
