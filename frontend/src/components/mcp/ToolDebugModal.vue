<script setup lang="ts">
/** 查看并调试某个 MCP Server 暴露的工具：选工具 → 按 input_schema 填参数 → 调用 → 看结果 */
import { computed, ref, watch } from 'vue'
import { AlertTriangle, Check, Copy, LoaderCircle, Play, Wrench, X } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import JsonEditor from '@/components/ui/JsonEditor.vue'
import Empty from '@/components/ui/Empty.vue'
import { toast } from '@/components/ui/toast'
import { copyText, duration } from '@/utils/format'
import { mcpApi, type McpServer, type ToolInvokeResult, type ToolItem } from '@/api/mcp'

const props = defineProps<{ open: boolean; server: McpServer | null; canEdit: boolean }>()
const emit = defineEmits<{ close: [] }>()

const loading = ref(false)
const failed = ref(false)
const tools = ref<ToolItem[]>([])
const current = ref<ToolItem | null>(null)
const argsText = ref('{}')
const invoking = ref(false)
const result = ref<ToolInvokeResult | null>(null)

const schemaOf = (t: ToolItem | null) => {
  const s = t?.inputSchema ?? t?.input_schema
  return s && typeof s === 'object' ? s : null
}
const params = computed(() => {
  const s = schemaOf(current.value)
  const propsDef = s?.properties && typeof s.properties === 'object' ? s.properties : {}
  const required: string[] = Array.isArray(s?.required) ? s.required : []
  return Object.entries<any>(propsDef).map(([name, def]) => ({
    name,
    type: Array.isArray(def?.type) ? def.type.join(' | ') : def?.type || (def?.enum ? 'enum' : '-'),
    required: required.includes(name),
    description: def?.description || (def?.enum ? '可选值：' + def.enum.join(' / ') : ''),
  }))
})

/** 按 schema 生成参数骨架：必填项与带默认值的项 */
function skeleton(t: ToolItem): string {
  const s = schemaOf(t)
  const propsDef = s?.properties
  if (!propsDef || typeof propsDef !== 'object') return '{}'
  const required: string[] = Array.isArray(s.required) ? s.required : []
  const o: Record<string, any> = {}
  Object.entries<any>(propsDef).forEach(([k, def]) => {
    if (!required.includes(k) && def?.default === undefined) return
    if (def?.default !== undefined) o[k] = def.default
    else if (def?.type === 'number' || def?.type === 'integer') o[k] = 0
    else if (def?.type === 'boolean') o[k] = false
    else if (def?.type === 'array') o[k] = []
    else if (def?.type === 'object') o[k] = {}
    else o[k] = ''
  })
  return JSON.stringify(o, null, 2)
}

function pick(t: ToolItem) {
  current.value = t
  argsText.value = skeleton(t)
  result.value = null
}

async function load() {
  if (!props.server) return
  loading.value = true
  failed.value = false
  tools.value = []
  current.value = null
  result.value = null
  try {
    tools.value = (await mcpApi.tools(props.server.id)) || []
    if (tools.value.length) pick(tools.value[0])
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
watch(() => [props.open, props.server?.id], () => { if (props.open) load() }, { immediate: true })

async function invoke() {
  if (!props.server || !current.value) return
  let args: any
  try {
    args = argsText.value.trim() ? JSON.parse(argsText.value) : {}
  } catch {
    return toast.warning('参数不是合法的 JSON')
  }
  if (!args || typeof args !== 'object' || Array.isArray(args)) return toast.warning('参数必须是一个 JSON 对象')
  invoking.value = true
  result.value = null
  try {
    result.value = await mcpApi.invokeTool(props.server.id, current.value.name, args)
  } catch (e: any) {
    result.value = { ok: false, error: e?.message || '调用失败' }
  } finally {
    invoking.value = false
  }
}

const resultText = computed(() => {
  const r = result.value
  if (!r) return ''
  const v = r.result ?? r.data ?? r.error ?? ''
  if (typeof v === 'string') {
    // 结果常是 JSON 字符串，尽量格式化
    try { return JSON.stringify(JSON.parse(v), null, 2) } catch { return v }
  }
  return JSON.stringify(v, null, 2)
})
const resultMs = computed(() => result.value?.durationMs ?? result.value?.duration_ms)
</script>

<template>
  <Modal :open="open" :title="'工具 · ' + (server?.name || '')" subtitle="MCP Server 暴露的工具清单，可以直接填参数调用，用来确认工具名与参数是否符合预期。" width="900px" flush @close="emit('close')">
    <div v-if="loading" style="padding: 18px">
      <div v-for="i in 4" :key="i" class="skeleton" style="height: 30px; margin-bottom: 10px" />
    </div>
    <div v-else-if="failed" class="empty">
      <div class="empty-icon"><AlertTriangle /></div>
      <div class="empty-title">工具清单加载失败</div>
      <button class="btn btn-sm" style="margin-top: 8px" @click="load">重试</button>
    </div>
    <Empty v-else-if="!tools.length" :icon="Wrench" title="还没有工具清单" description="先在数据源卡片上点「测试连接」，连接成功后会把这个 MCP Server 的工具同步到这里。" />
    <div v-else class="debug">
      <div class="tool-list" role="listbox" aria-label="工具列表">
        <button
          v-for="t in tools" :key="t.name" type="button" class="tool-item" :class="{ on: current?.name === t.name }"
          role="option" :aria-selected="current?.name === t.name" @click="pick(t)"
        >
          <span class="mono bold ellipsis">{{ t.name }}</span>
          <span class="tiny muted clamp-2">{{ t.description || '无描述' }}</span>
        </button>
      </div>
      <div v-if="current" class="tool-main">
        <div class="row" style="margin-bottom: 4px">
          <span class="mono bold" style="font-size: calc(var(--fs) + 1px)">{{ current.name }}</span>
          <span v-if="current.riskLevel && current.riskLevel !== 'low'" class="tag tag-orange">风险 {{ current.riskLevel }}</span>
        </div>
        <p class="small muted" style="white-space: pre-wrap; margin-bottom: 10px">{{ current.description || '这个工具没有提供描述。' }}</p>

        <div v-if="params.length" class="table-wrap" style="box-shadow: none; margin-bottom: 12px">
          <table class="table params">
            <thead><tr><th>参数</th><th>类型</th><th>必填</th><th>说明</th></tr></thead>
            <tbody>
              <tr v-for="p in params" :key="p.name">
                <td class="mono">{{ p.name }}</td>
                <td class="mono muted">{{ p.type }}</td>
                <td><span v-if="p.required" class="tag tag-orange">必填</span><span v-else class="faint">可选</span></td>
                <td class="muted">{{ p.description || '—' }}</td>
              </tr>
            </tbody>
          </table>
        </div>

        <div class="field" style="margin-bottom: 8px">
          <label>调用参数（JSON）</label>
          <JsonEditor v-model="argsText" :rows="6" />
        </div>
        <div class="row" style="margin-bottom: 12px">
          <button class="btn btn-primary btn-sm" :disabled="invoking || !canEdit" :title="canEdit ? '' : '需要「管理 MCP 数据源」权限'" @click="invoke">
            <LoaderCircle v-if="invoking" class="spin" /><Play v-else /> 调用
          </button>
          <span v-if="!canEdit" class="tiny muted">当前角色只能查看工具，不能调用。</span>
        </div>

        <template v-if="result">
          <div class="row" style="margin-bottom: 6px">
            <span class="tag" :class="result.ok ? 'tag-green' : 'tag-red'"><Check v-if="result.ok" /><X v-else />{{ result.ok ? '调用成功' : '调用失败' }}</span>
            <span v-if="resultMs !== undefined" class="tiny muted">耗时 {{ duration(resultMs) }}</span>
            <span class="spacer" />
            <button class="btn btn-sm btn-ghost" @click="copyText(resultText)"><Copy /> 复制结果</button>
          </div>
          <pre class="code-block result">{{ resultText || '（空结果）' }}</pre>
        </template>
      </div>
    </div>
  </Modal>
</template>

<style scoped>
.debug { display: grid; grid-template-columns: 250px 1fr; min-height: 420px; max-height: 68vh; }
.tool-list { border-right: 1px solid var(--divider); overflow: auto; padding: 8px; display: flex; flex-direction: column; gap: 2px; }
.tool-item { display: flex; flex-direction: column; gap: 2px; text-align: left; padding: 8px 10px; border: none; background: transparent; border-radius: var(--radius-sm); cursor: pointer; min-width: 0; }
.tool-item:hover { background: var(--bg-hover); }
.tool-item.on { background: var(--primary-soft); }
.tool-item:focus-visible { outline: none; box-shadow: var(--ring); }
.tool-main { padding: 14px 18px; overflow: auto; min-width: 0; }
.params td, .params th { padding: 7px 10px; }
.result { margin: 0; max-height: 300px; }
@media (max-width: 760px) {
  .debug { grid-template-columns: 1fr; max-height: none; }
  .tool-list { border-right: none; border-bottom: 1px solid var(--divider); max-height: 180px; }
}
</style>
