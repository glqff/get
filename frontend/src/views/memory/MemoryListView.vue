<script setup lang="ts">
/**
 * 记忆库列表：用户记忆库（人工维护）与大模型记忆库（记忆 Agent 维护）分区展示，
 * 下方是记忆 Agent 的执行记录（反思 / 同步 / RSI 提案），可展开看每次提出的改动。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { BrainCircuit, ChevronDown, ChevronRight, LoaderCircle, Pencil, Plus, RefreshCw, Trash2, User } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import { categoryOf, memoryApi, type MemoryStore } from '@/api/memory'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import Empty from '@/components/ui/Empty.vue'
import Pagination from '@/components/ui/Pagination.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, duration, fmtTime, kfmt } from '@/utils/format'

const auth = useAuth()
const router = useRouter()
const canEdit = computed(() => auth.can('memory:edit'))

const stores = ref<MemoryStore[]>([])
const loading = ref(true)
const failed = ref(false)
const syncing = ref(false)
const reflecting = ref(false)

const userStores = computed(() => stores.value.filter((s) => s.kind !== 'llm'))
const llmStores = computed(() => stores.value.filter((s) => s.kind === 'llm'))

async function load() {
  loading.value = true
  failed.value = false
  try {
    stores.value = (await memoryApi.stores()) || []
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

function open(s: MemoryStore) {
  router.push('/memory/' + s.id)
}

// ---------------- 记忆 Agent：同步 / 反思 ----------------
async function sync() {
  if (syncing.value) return
  syncing.value = true
  try {
    const r = await memoryApi.sync()
    const parts = [`拷贝 ${r?.copied ?? 0} 条`, `刷新 ${r?.refreshed ?? 0} 条`, `合并 ${r?.merged ?? 0} 条`]
    if (r?.archived) parts.push(`归档 ${r.archived} 条`)
    toast.success('已同步到大模型记忆库：' + parts.join('、'))
    await Promise.all([load(), loadRuns()])
  } catch {
    /* 错误已提示 */
  } finally {
    syncing.value = false
  }
}

async function reflect() {
  if (reflecting.value) return
  reflecting.value = true
  try {
    const r = await memoryApi.reflect()
    if (!r?.turns) toast.info('没有待反思的问数回合')
    else toast.success(`记忆 Agent 已反思 ${r.turns} 个回合，写入 ${r.ops ?? 0} 条记忆`)
    await Promise.all([load(), loadRuns()])
  } catch {
    /* 错误已提示 */
  } finally {
    reflecting.value = false
  }
}

// ---------------- 新建 / 编辑 / 删除记忆库 ----------------
const form = reactive({ open: false, id: '', name: '', description: '', kind: 'user', saving: false })
const kindOptions = [
  { label: '用户记忆库', value: 'user', sub: '人工维护' },
  { label: '大模型记忆库', value: 'llm', sub: '只有记忆 Agent 能写入' },
]

function openCreate(kind = 'user') {
  Object.assign(form, { open: true, id: '', name: '', description: '', kind, saving: false })
}
function openEdit(s: MemoryStore) {
  Object.assign(form, { open: true, id: s.id, name: s.name, description: s.description || '', kind: s.kind, saving: false })
}
async function saveStore() {
  if (!form.name.trim()) return toast.warning('请输入记忆库名称')
  form.saving = true
  try {
    if (form.id) await memoryApi.updateStore(form.id, { name: form.name.trim(), description: form.description })
    else await memoryApi.createStore({ name: form.name.trim(), description: form.description, kind: form.kind })
    toast.success(form.id ? '已保存' : '记忆库已创建')
    form.open = false
    await load()
  } catch {
    /* 错误已提示 */
  } finally {
    form.saving = false
  }
}
async function removeStore(s: MemoryStore) {
  const ok = await confirm({
    title: '删除记忆库',
    message: `将删除「${s.name}」及其中全部 ${s.docCount ?? 0} 条记忆，向量索引一并清除，无法恢复。`,
    danger: true,
    okText: '删除',
    requireText: s.name,
  })
  if (!ok) return
  try {
    await memoryApi.deleteStore(s.id)
    toast.success('已删除')
    await load()
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 记忆 Agent 执行记录 ----------------
const runs = reactive({ records: [] as any[], total: 0, page: 1, size: 10, loading: false })
const expanded = reactive<Record<number, boolean>>({})

const PURPOSE: Record<string, { label: string; tag: string }> = {
  reflect: { label: '反思', tag: 'tag-purple' },
  sync: { label: '同步', tag: 'tag-blue' },
  propose: { label: 'RSI 提案', tag: 'tag-orange' },
}
const RUN_STATUS: Record<string, { label: string; tag: string }> = {
  success: { label: '成功', tag: 'tag-green' },
  failed: { label: '失败', tag: 'tag-red' },
  running: { label: '执行中', tag: 'tag-blue' },
  stopped: { label: '已停止', tag: '' },
}
const OP: Record<string, { label: string; tag: string }> = {
  add: { label: '新增', tag: 'tag-green' },
  update: { label: '更新', tag: 'tag-blue' },
  merge: { label: '合并', tag: 'tag-purple' },
  noop: { label: '跳过', tag: '' },
}
const purposeOf = (v: string) => PURPOSE[v] || { label: v || '-', tag: '' }
const runStatusOf = (v: string) => RUN_STATUS[v] || { label: v || '-', tag: '' }
const opOf = (v: string) => OP[v] || { label: v || '-', tag: '' }

function opsOf(r: any): any[] {
  const ops = r?.detail?.ops
  return Array.isArray(ops) ? ops : []
}
function appliedOf(r: any): string {
  const d = r?.detail || {}
  if (d.applied !== undefined && d.applied !== null) return `写入 ${d.applied} 条`
  if (d.candidates !== undefined && d.candidates !== null) return `候选 ${d.candidates} 条`
  if (d.userDocId) return '合并 1 条'
  return '-'
}
function hasDetail(r: any) {
  return opsOf(r).length > 0 || !!r?.error || !!r?.detail?.sourceRef || !!r?.detail?.userDocId
}

async function loadRuns(page = runs.page) {
  runs.loading = true
  try {
    const r = await memoryApi.agentRuns(page, runs.size)
    runs.records = r?.records || []
    runs.total = r?.total || 0
    runs.page = page
  } catch {
    /* 错误已提示 */
  } finally {
    runs.loading = false
  }
}

onMounted(() => {
  load()
  loadRuns(1)
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">记忆库</h1>
        <p class="page-sub">
          知识分两类库：<b>用户记忆库</b>由人工维护；<b>大模型记忆库</b>由记忆 Agent 维护——先拷贝用户记忆库，再根据每轮问数的反思与 RSI 评测自迭代。
          问数时两类库一起检索，内容冲突以人工为准。
        </p>
      </div>
      <div v-if="canEdit" class="page-actions">
        <button class="btn" :disabled="syncing" title="把用户记忆库拷贝/合并到大模型记忆库" @click="sync">
          <LoaderCircle v-if="syncing" class="spin" /><RefreshCw v-else /> 同步到大模型库
        </button>
        <button class="btn" :disabled="reflecting" title="让记忆 Agent 对最近尚未处理的问数回合做一次反思" @click="reflect">
          <LoaderCircle v-if="reflecting" class="spin" /><BrainCircuit v-else /> 立即反思
        </button>
        <button class="btn btn-primary" @click="openCreate('user')"><Plus /> 新建记忆库</button>
      </div>
    </div>

    <div v-if="loading && !stores.length" class="grid-3">
      <div v-for="i in 3" :key="i" class="card card-pad"><div class="skeleton" style="height: 86px" /></div>
    </div>
    <Empty v-else-if="failed" title="记忆库加载失败" description="请确认后端服务可用后重试。">
      <button class="btn" @click="load"><RefreshCw /> 重试</button>
    </Empty>

    <template v-else>
      <section class="sec">
        <div class="sec-head">
          <User class="sec-ico" />
          <div>
            <div class="section-title">用户记忆库</div>
            <div class="section-sub">人工录入、上传的文档，以及人工打标时沉淀的修正。这里的内容是事实标准。</div>
          </div>
        </div>
        <div v-if="userStores.length" class="grid-3">
          <article v-for="s in userStores" :key="s.id" class="card store" tabindex="0" role="link" :aria-label="'打开 ' + s.name" @click="open(s)" @keydown.enter="open(s)">
            <header class="store-head">
              <span class="store-name ellipsis">{{ s.name }}</span>
              <span class="tag tag-blue">用户</span>
              <span v-if="s.isDefault" class="tag">默认</span>
              <span class="spacer" />
              <template v-if="canEdit">
                <button class="icon-btn sm" title="编辑" @click.stop="openEdit(s)"><Pencil /></button>
                <button v-if="!s.isDefault" class="icon-btn sm danger" title="删除" @click.stop="removeStore(s)"><Trash2 /></button>
              </template>
            </header>
            <p class="store-desc clamp-2">{{ s.description || '暂无描述' }}</p>
            <dl class="store-stats">
              <div><dt>条目</dt><dd>{{ s.docCount ?? 0 }}</dd></div>
              <div><dt>生效</dt><dd>{{ s.activeCount ?? 0 }}</dd></div>
              <div><dt>候选</dt><dd>{{ s.candidateCount ?? 0 }}</dd></div>
            </dl>
            <footer class="tiny faint">更新于 {{ ago(s.updatedAt) }}</footer>
          </article>
        </div>
        <div v-else class="empty-box">还没有用户记忆库</div>
      </section>

      <section class="sec">
        <div class="sec-head">
          <BrainCircuit class="sec-ico" />
          <div>
            <div class="section-title">大模型记忆库</div>
            <div class="section-sub">只有记忆 Agent 能写入，与问数主链路分开执行；每次改动都有版本记录，可以回滚或归档。「候选」是 RSI 正在验证、尚未采纳的条目。</div>
          </div>
        </div>
        <div v-if="llmStores.length" class="grid-3">
          <article v-for="s in llmStores" :key="s.id" class="card store" tabindex="0" role="link" :aria-label="'打开 ' + s.name" @click="open(s)" @keydown.enter="open(s)">
            <header class="store-head">
              <span class="store-name ellipsis">{{ s.name }}</span>
              <span class="tag tag-purple">大模型</span>
              <span v-if="s.isDefault" class="tag">默认</span>
              <span class="spacer" />
              <template v-if="canEdit">
                <button class="icon-btn sm" title="编辑" @click.stop="openEdit(s)"><Pencil /></button>
                <button v-if="!s.isDefault" class="icon-btn sm danger" title="删除" @click.stop="removeStore(s)"><Trash2 /></button>
              </template>
            </header>
            <p class="store-desc clamp-2">{{ s.description || '暂无描述' }}</p>
            <dl class="store-stats">
              <div><dt>条目</dt><dd>{{ s.docCount ?? 0 }}</dd></div>
              <div><dt>生效</dt><dd>{{ s.activeCount ?? 0 }}</dd></div>
              <div><dt>候选</dt><dd>{{ s.candidateCount ?? 0 }}</dd></div>
            </dl>
            <footer class="tiny faint">更新于 {{ ago(s.updatedAt) }}</footer>
          </article>
        </div>
        <div v-else class="empty-box">还没有大模型记忆库</div>
      </section>
    </template>

    <section class="sec">
      <div class="sec-head">
        <div style="flex: 1">
          <div class="section-title">记忆 Agent 执行记录</div>
          <div class="section-sub">反思（每轮问数后）、同步（拷贝/合并用户库）、RSI 提案（依据评测失败用例提出候选记忆）。展开可查看每次提出的改动与理由。</div>
        </div>
        <button class="btn btn-sm" :disabled="runs.loading" @click="loadRuns(runs.page)"><RefreshCw :class="{ spin: runs.loading }" /> 刷新</button>
      </div>
      <div class="table-wrap" :class="{ dim: runs.loading && runs.records.length }">
        <table class="table">
          <thead>
            <tr>
              <th style="width: 32px" />
              <th>时间</th>
              <th>用途</th>
              <th>状态</th>
              <th>结果</th>
              <th class="num">输入 tokens</th>
              <th class="num">输出 tokens</th>
              <th class="num">耗时</th>
            </tr>
          </thead>
          <tbody>
            <template v-for="r in runs.records" :key="r.id">
              <tr :class="{ clickable: hasDetail(r) }" @click="hasDetail(r) && (expanded[r.id] = !expanded[r.id])">
                <td>
                  <button v-if="hasDetail(r)" class="icon-btn sm" :title="expanded[r.id] ? '收起' : '展开'" :aria-expanded="!!expanded[r.id]" @click.stop="expanded[r.id] = !expanded[r.id]">
                    <ChevronDown v-if="expanded[r.id]" /><ChevronRight v-else />
                  </button>
                </td>
                <td class="nowrap">{{ fmtTime(r.startedAt) }}</td>
                <td><span class="tag" :class="purposeOf(r.purpose).tag">{{ purposeOf(r.purpose).label }}</span></td>
                <td><span class="tag" :class="runStatusOf(r.status).tag">{{ runStatusOf(r.status).label }}</span></td>
                <td>{{ appliedOf(r) }}</td>
                <td class="num">{{ kfmt(r.inputTokens) }}</td>
                <td class="num">{{ kfmt(r.outputTokens) }}</td>
                <td class="num">{{ duration(r.durationMs) }}</td>
              </tr>
              <tr v-if="expanded[r.id]" class="detail-row">
                <td />
                <td colspan="7">
                  <div v-if="r.error" class="notice notice-danger" style="margin-bottom: 8px">{{ r.error }}</div>
                  <div v-if="r.detail?.sourceRef" class="tiny muted" style="margin-bottom: 6px">来源：<span class="code-inline">{{ r.detail.sourceRef }}</span></div>
                  <div v-if="r.detail?.userDocId" class="small muted">合并用户条目 #{{ r.detail.userDocId }} 到大模型条目 #{{ r.detail.llmDocId }}</div>
                  <ul v-if="opsOf(r).length" class="ops">
                    <li v-for="(op, i) in opsOf(r)" :key="i">
                      <div class="row wrap">
                        <span class="tag" :class="opOf(op.op).tag">{{ opOf(op.op).label }}</span>
                        <span class="bold">{{ op.title || '（无标题）' }}</span>
                        <span v-if="op.category" class="tag" :class="categoryOf(op.category).tag">{{ categoryOf(op.category).label }}</span>
                        <span v-if="op.confidence !== undefined && op.confidence !== null" class="tiny muted">置信度 {{ Math.round(Number(op.confidence) * 100) }}%</span>
                        <span v-if="op.target_id" class="tiny muted">目标条目 #{{ op.target_id }}</span>
                      </div>
                      <div v-if="op.reason" class="small muted" style="margin-top: 3px">理由：{{ op.reason }}</div>
                      <div v-if="op.content" class="code-soft op-content">{{ op.content }}</div>
                    </li>
                  </ul>
                  <div v-else-if="!r.error && !r.detail?.userDocId" class="small faint">本次没有提出改动</div>
                </td>
              </tr>
            </template>
            <tr v-if="!runs.records.length">
              <td colspan="8">
                <div v-if="runs.loading" class="skeleton" style="height: 18px; margin: 10px 0" />
                <Empty v-else title="还没有执行记录" description="问数成功后记忆 Agent 会自动反思；也可以点右上角「立即反思」或「同步到大模型库」。" />
              </td>
            </tr>
          </tbody>
        </table>
      </div>
      <Pagination v-if="runs.total > runs.size" :page="runs.page" :size="runs.size" :total="runs.total" @change="loadRuns" />
    </section>

    <Modal :open="form.open" :title="form.id ? '编辑记忆库' : '新建记忆库'" width="460px" @close="form.open = false">
      <div class="field">
        <label for="ms-name">名称 <span class="req">*</span></label>
        <input id="ms-name" v-model="form.name" class="input" maxlength="128" placeholder="例如：客服域业务知识" />
      </div>
      <div class="field">
        <label>类型</label>
        <Select v-model="form.kind" :options="kindOptions" :disabled="!!form.id" />
        <span class="hint">{{ form.kind === 'llm' ? '大模型记忆库只读：内容由记忆 Agent 写入。' : '用户记忆库：人工录入或上传文档，保存后自动向量化并拷贝到大模型记忆库。' }}</span>
      </div>
      <div class="field">
        <label for="ms-desc">描述</label>
        <textarea id="ms-desc" v-model="form.description" class="textarea" maxlength="1000" placeholder="这个库存放什么知识" />
      </div>
      <template #footer>
        <button class="btn" @click="form.open = false">取消</button>
        <button class="btn btn-primary" :disabled="form.saving" @click="saveStore"><LoaderCircle v-if="form.saving" class="spin" />保存</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.sec { margin-bottom: 26px; }
.sec-head { display: flex; align-items: flex-start; gap: 10px; margin-bottom: 12px; }
.sec-ico { width: 18px; height: 18px; color: var(--text-3); margin-top: 2px; flex-shrink: 0; }
.store { padding: 14px 16px; cursor: pointer; transition: border-color .15s, box-shadow .15s; display: flex; flex-direction: column; gap: 8px; }
.store:hover { border-color: var(--border-strong); box-shadow: var(--shadow); }
.store:focus-visible { outline: none; box-shadow: var(--ring); }
.store-head { display: flex; align-items: center; gap: 6px; min-width: 0; }
.store-name { font-weight: 650; font-size: calc(var(--fs) + 1px); }
.store-desc { color: var(--text-3); font-size: calc(var(--fs) - 0.5px); min-height: 2.9em; }
.store-stats { display: flex; gap: 22px; margin: 0; }
.store-stats dt { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.store-stats dd { margin: 0; font-size: calc(var(--fs) + 5px); font-weight: 650; }
.dim { opacity: .55; transition: opacity .15s; }
.detail-row > td { background: var(--bg-muted); }
.detail-row:hover > td { background: var(--bg-muted) !important; }
.ops { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 12px; }
.op-content { margin-top: 6px; max-height: 180px; }
</style>
