<script setup lang="ts">
/**
 * 向量库查询：用与问数主 Agent 相同的检索，查看一句话会命中哪些知识（记忆 / 指标 / 数据表 / Skill），
 * 用来调试知识是否写得好、阈值是否合适。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { ArrowRight, ChevronDown, ChevronUp, LoaderCircle, ScanSearch, Search } from 'lucide-vue-next'
import { docStatusOf, memoryApi, type MemoryStore, type SearchHit } from '@/api/memory'
import Empty from '@/components/ui/Empty.vue'
import { toast } from '@/components/ui/toast'

const KINDS = [
  { value: 'memory', label: '记忆', tag: 'tag-blue' },
  { value: 'metric', label: '指标', tag: 'tag-purple' },
  { value: 'table', label: '数据表', tag: 'tag-cyan' },
  { value: 'skill', label: 'Skill', tag: 'tag-orange' },
]
const OWNERS: Record<string, { label: string; tag: string }> = {
  user: { label: '人工', tag: 'tag-blue' },
  llm: { label: '大模型', tag: 'tag-purple' },
  system: { label: '系统', tag: '' },
}
const EXAMPLES = ['工单量的统计口径是什么', '订单明细表有哪些字段', '帕累托分析怎么做']

const query = ref('')
const kinds = ref<string[]>(KINDS.map((k) => k.value))
const storeIds = ref<string[]>([])
const statuses = ref<string[]>(['active'])
const topK = ref(8)
const stores = ref<MemoryStore[]>([])

const loading = ref(false)
const searched = ref(false)
const failed = ref(false)
const results = ref<SearchHit[]>([])
const meta = reactive({ model: '', dim: 0, elapsed: 0, provider: '', rows: null as number | null, milvusOk: null as boolean | null })
const usedTerms = ref<string[]>([])
const expanded = reactive<Record<number, boolean>>({})

const kindOf = (v: string) => KINDS.find((k) => k.value === v) || { value: v, label: v || '-', tag: '' }
const ownerOf = (v: string) => OWNERS[v] || { label: v || '-', tag: '' }
const memorySelected = computed(() => kinds.value.includes('memory'))

function toggle(list: string[], v: string) {
  const i = list.indexOf(v)
  if (i >= 0) list.splice(i, 1)
  else list.push(v)
}

function termsOf(q: string): string[] {
  const raw = q.trim().split(/[\s,，。；;、？?！!：:（）()"'“”]+/).filter((s) => s.length >= 2)
  return [...new Set(raw)].sort((a, b) => b.length - a.length).slice(0, 8)
}
function escapeRe(s: string) {
  return s.replace(/[.*+?^${}()|[\]\\]/g, '\\$&')
}
/** 把文本切成 [{t, hit}]，命中查询词的片段高亮；全程按纯文本渲染 */
function segments(text?: string): { t: string; hit: boolean }[] {
  if (!text) return []
  const terms = usedTerms.value
  if (!terms.length) return [{ t: text, hit: false }]
  const re = new RegExp('(' + terms.map(escapeRe).join('|') + ')', 'gi')
  const lower = terms.map((k) => k.toLowerCase())
  return text.split(re).filter((s) => s !== '').map((s) => ({ t: s, hit: lower.includes(s.toLowerCase()) }))
}

function linkOf(h: SearchHit): string {
  if (h.kind === 'memory' && h.storeId) return `/memory/${h.storeId}` + (h.refId ? `?doc=${h.refId}` : '')
  if (h.kind === 'metric') return '/metrics'
  if (h.kind === 'table') return '/mcp'
  if (h.kind === 'skill') return '/skills'
  return ''
}
function scoreWidth(s: any): string {
  const n = Number(s)
  return Math.round(Math.max(0, Math.min(1, isFinite(n) ? n : 0)) * 100) + '%'
}

async function search() {
  const q = query.value.trim()
  if (!q) return toast.warning('请输入查询内容')
  if (!kinds.value.length) return toast.warning('请至少选择一个检索范围')
  if (!statuses.value.length) return toast.warning('请至少选择一个状态')
  const k = Math.max(1, Math.min(50, Number(topK.value) || 8))
  topK.value = k
  loading.value = true
  failed.value = false
  const t0 = performance.now()
  try {
    const r = await memoryApi.search({
      query: q,
      kinds: kinds.value.length === KINDS.length ? undefined : [...kinds.value],
      storeIds: memorySelected.value && storeIds.value.length ? [...storeIds.value] : undefined,
      statuses: [...statuses.value],
      topK: k,
    })
    results.value = r?.results || []
    if (r?.model) meta.model = r.model
    if (r?.dim) meta.dim = r.dim
    meta.elapsed = Math.round(performance.now() - t0)
    usedTerms.value = termsOf(q)
    Object.keys(expanded).forEach((key) => delete expanded[Number(key)])
  } catch {
    failed.value = true
    results.value = []
  } finally {
    searched.value = true
    loading.value = false
  }
}

function useExample(e: string) {
  query.value = e
  search()
}

onMounted(async () => {
  try {
    stores.value = (await memoryApi.storeOptions()) || []
  } catch {
    stores.value = []
  }
  try {
    const r = await memoryApi.embedding()
    const emb = r?.embedding || {}
    if (emb.model) meta.model = emb.model
    if (emb.dim) meta.dim = emb.dim
    meta.provider = emb.provider || ''
    if (r?.milvus) {
      meta.milvusOk = r.milvus.ok !== false
      meta.rows = r.milvus.rows ?? null
    }
  } catch {
    /* 没有权限或执行器不可用时不显示 */
  }
})
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">向量库查询</h1>
        <p class="page-sub">用与问数相同的检索方式，看一句话会命中哪些知识。指标、数据表、Skill 和两类记忆库都存放在同一个 Milvus 集合里。</p>
      </div>
      <div v-if="meta.model" class="embed-info">
        <span class="tag tag-mono" title="向量模型">{{ meta.model }}</span>
        <span v-if="meta.dim" class="tag">{{ meta.dim }} 维</span>
        <span v-if="meta.rows !== null" class="tag">{{ meta.rows }} 条向量</span>
        <span v-if="meta.milvusOk === false" class="tag tag-red">Milvus 不可用</span>
      </div>
    </div>

    <form class="card card-pad" style="margin-bottom: 16px" @submit.prevent="search">
      <div class="field">
        <label for="vs-q">查询内容</label>
        <div class="row">
          <div class="input-group" style="flex: 1">
            <Search />
            <input id="vs-q" v-model="query" class="input" placeholder="输入一句话，例如：咨询工单量的口径" maxlength="500" />
          </div>
          <button class="btn btn-primary" type="submit" :disabled="loading">
            <LoaderCircle v-if="loading" class="spin" /><ScanSearch v-else /> 检索
          </button>
        </div>
      </div>
      <div class="opts">
        <div class="opt" role="group" aria-labelledby="vs-kinds">
          <div id="vs-kinds" class="opt-title">范围</div>
          <div class="opt-items">
            <label v-for="k in KINDS" :key="k.value" class="check">
              <input type="checkbox" :checked="kinds.includes(k.value)" @change="toggle(kinds, k.value)" /> {{ k.label }}
            </label>
          </div>
        </div>
        <div v-if="memorySelected && stores.length" class="opt" role="group" aria-labelledby="vs-stores">
          <div id="vs-stores" class="opt-title">记忆库（不选 = 全部）</div>
          <div class="opt-items">
            <label v-for="s in stores" :key="s.id" class="check">
              <input type="checkbox" :checked="storeIds.includes(s.id)" @change="toggle(storeIds, s.id)" />
              {{ s.name }}
              <span class="tag" :class="s.kind === 'llm' ? 'tag-purple' : 'tag-blue'">{{ s.kind === 'llm' ? '大模型' : '用户' }}</span>
            </label>
          </div>
        </div>
        <div class="opt" role="group" aria-labelledby="vs-status">
          <div id="vs-status" class="opt-title">状态</div>
          <div class="opt-items">
            <label class="check"><input type="checkbox" :checked="statuses.includes('active')" @change="toggle(statuses, 'active')" /> 生效</label>
            <label class="check" title="RSI 正在验证、尚未采纳的候选记忆"><input type="checkbox" :checked="statuses.includes('candidate')" @change="toggle(statuses, 'candidate')" /> 候选</label>
          </div>
        </div>
        <div class="opt">
          <label for="vs-k" class="opt-title">TopK</label>
          <div class="opt-items">
            <input id="vs-k" v-model.number="topK" class="input input-sm" type="number" min="1" max="50" style="width: 84px" />
          </div>
        </div>
      </div>
    </form>

    <Empty v-if="!searched && !loading" :icon="ScanSearch" title="输入一句话开始检索" description="分数越接近 1 越相似。问数时低于「记忆过滤」阈值的记忆不会进入提示词，可以在这里验证知识写得是否容易被命中。">
      <div class="row wrap" style="justify-content: center">
        <button v-for="e in EXAMPLES" :key="e" class="btn btn-sm btn-soft" @click="useExample(e)">{{ e }}</button>
      </div>
    </Empty>

    <template v-else>
      <div class="row small muted" style="margin-bottom: 10px">
        <span v-if="loading">检索中…</span>
        <span v-else-if="!failed">命中 {{ results.length }} 条 · 耗时 {{ meta.elapsed }} ms</span>
      </div>

      <Empty v-if="failed && !loading" title="检索失败" description="请确认执行器、向量模型与 Milvus 可用。">
        <button class="btn" @click="search">重试</button>
      </Empty>
      <Empty v-else-if="!results.length && !loading" title="没有命中" description="换一种说法，扩大检索范围，或者把「候选」状态也勾上试试。" />

      <ul v-else class="hits" :class="{ dim: loading }">
        <li v-for="(h, i) in results" :key="i" class="card hit">
          <div class="score" :title="'相似度 ' + h.score">
            <div class="score-num">{{ Number(h.score).toFixed(3) }}</div>
            <div class="score-track" role="meter" aria-label="相似度" aria-valuemin="0" aria-valuemax="1" :aria-valuenow="Number(h.score)">
              <div class="score-fill" :style="{ width: scoreWidth(h.score) }" />
            </div>
            <div class="tiny faint">#{{ i + 1 }}</div>
          </div>
          <div class="hit-main">
            <div class="row wrap">
              <span class="tag" :class="kindOf(h.kind).tag">{{ kindOf(h.kind).label }}</span>
              <span class="tag" :class="ownerOf(h.owner).tag">{{ ownerOf(h.owner).label }}</span>
              <span v-if="h.status && h.status !== 'active'" class="tag" :class="docStatusOf(h.status).tag">{{ docStatusOf(h.status).label }}</span>
              <span v-if="h.storeName" class="small muted">{{ h.storeName }}</span>
              <span class="spacer" />
              <RouterLink v-if="linkOf(h)" :to="linkOf(h)" class="link-btn small">查看 <ArrowRight /></RouterLink>
            </div>
            <div class="hit-title">{{ h.title || '（无标题）' }}</div>
            <div v-if="h.path && h.path !== h.title" class="hit-path ellipsis">{{ h.path }}</div>
            <p class="hit-text" :class="{ clamp: !expanded[i] }">
              <template v-for="(s, si) in segments(h.text)" :key="si"><mark v-if="s.hit">{{ s.t }}</mark><template v-else>{{ s.t }}</template></template>
            </p>
            <button v-if="(h.text || '').length > 220" class="link-btn tiny" :aria-expanded="!!expanded[i]" @click="expanded[i] = !expanded[i]">
              <ChevronUp v-if="expanded[i]" /><ChevronDown v-else /> {{ expanded[i] ? '收起' : '展开全文' }}
            </button>
          </div>
        </li>
      </ul>
    </template>
  </div>
</template>

<style scoped>
.embed-info { display: flex; gap: 6px; flex-wrap: wrap; justify-content: flex-end; flex-shrink: 0; }
.opts { display: flex; flex-wrap: wrap; gap: 14px 28px; align-items: flex-start; }
.opt { min-width: 0; }
.opt-title { display: block; font-size: calc(var(--fs) - 0.5px); font-weight: 600; color: var(--text-2); margin-bottom: 6px; }
.opt-items { display: flex; flex-wrap: wrap; align-items: center; gap: 6px 14px; min-height: calc(28px * var(--scale)); }
.hits { list-style: none; margin: 0; padding: 0; display: flex; flex-direction: column; gap: 10px; transition: opacity .15s; }
.hits.dim { opacity: .55; }
.hit { display: flex; gap: 16px; padding: 14px 16px; }
.score { width: 86px; flex-shrink: 0; display: flex; flex-direction: column; gap: 5px; }
.score-num { font-size: calc(var(--fs) + 5px); font-weight: 650; letter-spacing: -0.01em; }
.score-track { height: 6px; border-radius: 999px; background: var(--primary-soft-2); overflow: hidden; }
.score-fill { height: 100%; border-radius: 999px; background: var(--primary); }
.hit-main { flex: 1; min-width: 0; }
.hit-title { font-weight: 650; font-size: calc(var(--fs) + 1px); margin-top: 6px; }
.hit-path { font-family: var(--mono); font-size: calc(var(--fs) - 1.5px); color: var(--text-3); margin-top: 1px; }
.hit-text { margin-top: 6px; color: var(--text-2); white-space: pre-wrap; word-break: break-word; line-height: 1.65; }
.hit-text.clamp { display: -webkit-box; -webkit-line-clamp: 4; -webkit-box-orient: vertical; overflow: hidden; }
.hit-text mark { background: var(--yellow-soft); color: inherit; border-bottom: 2px solid var(--orange); padding: 0 1px; border-radius: 2px; }
@media (max-width: 760px) {
  .hit { flex-direction: column; gap: 8px; }
  .score { width: 100%; flex-direction: row; align-items: center; }
  .score-track { flex: 1; }
}
</style>
