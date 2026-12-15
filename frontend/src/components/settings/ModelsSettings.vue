<script setup lang="ts">
/** 模型管理：Provider（网关）+ 模型；底部展示向量模型与向量库状态 */
import { computed, onMounted, reactive, ref } from 'vue'
import { AlertTriangle, Check, Database, KeyRound, LoaderCircle, Pencil, Plus, RefreshCw, Trash2, X, Zap } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import { settingsApi, type EmbeddingStatus, type ModelDef, type ModelInput, type Provider, type ProviderTestResult } from '@/api/settings'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import Switch from '@/components/ui/Switch.vue'
import Empty from '@/components/ui/Empty.vue'
import { confirm, toast } from '@/components/ui/toast'
import { duration, kfmt, thousands } from '@/utils/format'

const auth = useAuth()
const canManage = computed(() => auth.can('model:manage'))

const API_TYPES = [
  { value: 'anthropic', label: 'Anthropic', sub: 'Messages 协议（Claude 官方或兼容网关）' },
  { value: 'openai-completions', label: 'OpenAI 兼容', sub: 'Chat Completions：/v1/chat/completions' },
  { value: 'openai-responses', label: 'OpenAI Responses', sub: 'Responses：/v1/responses' },
]
const LEVELS = ['low', 'medium', 'high', 'xhigh', 'max'].map((v) => ({ value: v, label: v }))
const apiTypeLabel = (t: string) => API_TYPES.find((x) => x.value === t)?.label || t

const loading = ref(true)
const failed = ref(false)
const providers = ref<Provider[]>([])

async function load() {
  loading.value = true
  failed.value = false
  try {
    providers.value = ((await settingsApi.providers()) || []).map((p) => ({ ...p, models: p.models || [] }))
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

// ---------------- 测试连接 ----------------
const testing = reactive<Record<number, boolean>>({})
const testResult = reactive<Record<number, ProviderTestResult | undefined>>({})

async function test(p: Provider) {
  testing[p.id] = true
  testResult[p.id] = undefined
  try {
    const def = p.models.find((m) => m.isDefault) || p.models[0]
    testResult[p.id] = await settingsApi.testProvider(p.id, def?.modelId)
  } catch (e: any) {
    testResult[p.id] = { ok: false, error: e?.message || '测试失败' }
  } finally {
    testing[p.id] = false
  }
}
const testMs = (r?: ProviderTestResult) => r?.durationMs ?? r?.duration_ms

// ---------------- Provider 表单 ----------------
const pOpen = ref(false)
const pSaving = ref(false)
const pForm = reactive({ id: null as number | null, providerKey: '', name: '', baseUrl: '', apiType: 'anthropic', apiKey: '', masked: '' })
const baseUrlHint = computed(() => pForm.apiType === 'anthropic'
  ? 'Anthropic 协议填到域名为止，例如 https://www.ydata.space 或 https://api.anthropic.com（不要带 /v1）'
  : 'OpenAI 兼容填到 /v1，例如 https://api.deepseek.com/v1')

function openProvider(p: Provider | null) {
  pForm.id = p?.id ?? null
  pForm.providerKey = p?.providerKey || ''
  pForm.name = p?.name || ''
  pForm.baseUrl = p?.baseUrl || ''
  pForm.apiType = p?.apiType || 'anthropic'
  pForm.apiKey = ''
  pForm.masked = p?.apiKeyMasked || ''
  pOpen.value = true
}
async function saveProvider() {
  const key = pForm.providerKey.trim()
  if (!/^[a-zA-Z][a-zA-Z0-9_-]{1,62}$/.test(key)) return toast.warning('Provider 标识须以字母开头，只能包含字母、数字、下划线和短横线')
  if (!pForm.name.trim()) return toast.warning('请填写名称')
  if (!/^https?:\/\//.test(pForm.baseUrl.trim())) return toast.warning('Base URL 须以 http:// 或 https:// 开头')
  if (!pForm.id && !pForm.apiKey.trim()) return toast.warning('请填写 API Key')
  pSaving.value = true
  try {
    const body = { providerKey: key, name: pForm.name.trim(), baseUrl: pForm.baseUrl.trim().replace(/\/+$/, ''), apiType: pForm.apiType, apiKey: pForm.apiKey.trim() }
    if (pForm.id) await settingsApi.updateProvider(pForm.id, body)
    else await settingsApi.createProvider(body)
    toast.success('Provider 已保存')
    pOpen.value = false
    await load()
  } catch {
    /* 错误已提示 */
  } finally {
    pSaving.value = false
  }
}
async function removeProvider(p: Provider) {
  const ok = await confirm({
    title: '删除 Provider',
    message: `确定删除「${p.name}」以及它下面的 ${p.models.length} 个模型吗？正在使用这些模型的 Agent 将回退到空间默认模型。`,
    danger: true,
    okText: '删除',
  })
  if (!ok) return
  try {
    await settingsApi.deleteProvider(p.id)
    toast.success('已删除')
    await load()
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 模型表单 ----------------
const mOpen = ref(false)
const mSaving = ref(false)
const mProvider = ref<Provider | null>(null)
const mForm = reactive({
  id: null as number | null,
  modelId: '', displayName: '', level: 'medium', contextWindow: 200000, maxTokens: 16000,
  inputPrice: '' as string | number, outputPrice: '' as string | number, cachePrice: '' as string | number,
  isDefault: false, structuredOutput: false, fallbacks: false, extraRest: {} as Record<string, any>,
})

function openModel(p: Provider, m: ModelDef | null) {
  mProvider.value = p
  const extra = (m?.extra && typeof m.extra === 'object' ? m.extra : {}) as Record<string, any>
  const { structuredOutput, fallbacks, ...rest } = extra
  mForm.id = m?.id ?? null
  mForm.modelId = m?.modelId || ''
  mForm.displayName = m?.displayName || ''
  mForm.level = m?.level || 'medium'
  mForm.contextWindow = m?.contextWindow ?? 200000
  mForm.maxTokens = m?.maxTokens ?? 16000
  mForm.inputPrice = m?.inputPrice ?? ''
  mForm.outputPrice = m?.outputPrice ?? ''
  mForm.cachePrice = m?.cachePrice ?? ''
  mForm.isDefault = m ? !!m.isDefault : !providers.value.some((x) => x.models.some((y) => y.isDefault))
  mForm.structuredOutput = !!structuredOutput
  mForm.fallbacks = !!fallbacks
  mForm.extraRest = rest
  mOpen.value = true
}
const price = (v: string | number) => (v === '' || v === null || v === undefined || isNaN(Number(v)) ? null : Number(v))

function modelBody(): ModelInput {
  return {
    modelId: mForm.modelId.trim(),
    displayName: mForm.displayName.trim() || null,
    level: mForm.level,
    contextWindow: Number(mForm.contextWindow) || 200000,
    maxTokens: Number(mForm.maxTokens) || 16000,
    inputPrice: price(mForm.inputPrice),
    outputPrice: price(mForm.outputPrice),
    cachePrice: price(mForm.cachePrice),
    isDefault: mForm.isDefault,
    extra: { ...mForm.extraRest, structuredOutput: mForm.structuredOutput, fallbacks: mForm.fallbacks },
  }
}
async function saveModel() {
  if (!mProvider.value) return
  if (!mForm.modelId.trim()) return toast.warning('请填写模型 ID，例如 claude-opus-5-5')
  mSaving.value = true
  try {
    if (mForm.id) await settingsApi.updateModel(mForm.id, modelBody())
    else await settingsApi.createModel(mProvider.value.id, modelBody())
    toast.success('模型已保存')
    mOpen.value = false
    await load()
  } catch {
    /* 错误已提示 */
  } finally {
    mSaving.value = false
  }
}
async function setDefault(m: ModelDef) {
  if (m.isDefault) return
  try {
    await settingsApi.updateModel(m.id, {
      modelId: m.modelId, displayName: m.displayName ?? null, level: m.level, contextWindow: m.contextWindow, maxTokens: m.maxTokens,
      inputPrice: m.inputPrice ?? null, outputPrice: m.outputPrice ?? null, cachePrice: m.cachePrice ?? null, isDefault: true, extra: m.extra ?? null,
    })
    toast.success(`已将 ${m.displayName || m.modelId} 设为空间默认模型`)
  } catch {
    /* 错误已提示 */
  }
  await load()
}
async function removeModel(m: ModelDef) {
  const ok = await confirm({ title: '删除模型', message: `确定删除模型 ${m.modelId} 吗？`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await settingsApi.deleteModel(m.id)
    toast.success('已删除')
    await load()
  } catch {
    /* 错误已提示 */
  }
}
const showPrice = (v?: number | null) => (v === null || v === undefined ? '—' : '¥' + thousands(v, 4))

// ---------------- 向量模型与向量库 ----------------
const emb = ref<EmbeddingStatus | null>(null)
const embLoading = ref(false)
const embError = ref('')

async function loadEmbedding() {
  embLoading.value = true
  embError.value = ''
  try {
    emb.value = await settingsApi.embedding()
  } catch (e: any) {
    emb.value = null
    embError.value = e?.message || '无法获取执行器状态'
  } finally {
    embLoading.value = false
  }
}

onMounted(() => {
  load()
  loadEmbedding()
})
</script>

<template>
  <div class="models">
    <div class="sec-head">
      <div>
        <div class="section-title">模型 Provider</div>
        <div class="section-sub">问数主 Agent、记忆 Agent、评测都从这里取模型；标记为「默认」的模型是空间默认模型。API Key 加密保存，界面只显示掩码。</div>
      </div>
      <button v-if="canManage" class="btn btn-primary btn-sm" @click="openProvider(null)"><Plus /> 添加 Provider</button>
    </div>

    <div v-if="loading" class="card card-pad">
      <div v-for="i in 3" :key="i" class="skeleton" style="height: 34px; margin-bottom: 10px" />
    </div>
    <div v-else-if="failed" class="card">
      <div class="empty">
        <div class="empty-icon"><AlertTriangle /></div>
        <div class="empty-title">模型配置加载失败</div>
        <button class="btn btn-sm" style="margin-top: 8px" @click="load"><RefreshCw /> 重试</button>
      </div>
    </div>
    <div v-else-if="!providers.length" class="card">
      <Empty title="还没有模型 Provider" description="添加一个模型网关（Anthropic 协议或 OpenAI 兼容），问数、记忆与评测才能调用大模型。">
        <button v-if="canManage" class="btn btn-primary btn-sm" @click="openProvider(null)"><Plus /> 添加 Provider</button>
      </Empty>
    </div>

    <template v-else>
      <div v-for="p in providers" :key="p.id" class="card provider">
        <div class="card-head">
          <div class="row" style="min-width: 0; flex-wrap: wrap">
            <span class="ellipsis">{{ p.name }}</span>
            <span class="tag tag-mono">{{ p.providerKey }}</span>
            <span class="tag tag-blue">{{ apiTypeLabel(p.apiType) }}</span>
            <span v-if="p.status && p.status !== 'available'" class="tag tag-orange">{{ p.status }}</span>
          </div>
          <div class="row" style="flex-shrink: 0">
            <button class="btn btn-sm" :disabled="testing[p.id]" @click="test(p)">
              <LoaderCircle v-if="testing[p.id]" class="spin" /><Zap v-else /> 测试连接
            </button>
            <template v-if="canManage">
              <button class="btn btn-sm" @click="openModel(p, null)"><Plus /> 添加模型</button>
              <button class="icon-btn" title="编辑 Provider" @click="openProvider(p)"><Pencil /></button>
              <button class="icon-btn danger" title="删除 Provider" @click="removeProvider(p)"><Trash2 /></button>
            </template>
          </div>
        </div>
        <div class="card-body">
          <div class="provider-meta">
            <div><span class="muted small">Base URL</span><div class="mono small ellipsis" :title="p.baseUrl">{{ p.baseUrl }}</div></div>
            <div><span class="muted small">API Key</span><div class="mono small row"><KeyRound style="width: 13px; height: 13px; color: var(--text-4)" />{{ p.apiKeyMasked || '未设置' }}</div></div>
          </div>

          <div v-if="testResult[p.id]" class="notice" :class="testResult[p.id]?.ok ? 'notice-info' : 'notice-danger'" style="margin: 12px 0 0">
            <Check v-if="testResult[p.id]?.ok" /><X v-else />
            <div style="min-width: 0">
              <div class="bold">{{ testResult[p.id]?.ok ? '连接成功' : '连接失败' }}<span v-if="testMs(testResult[p.id]) !== undefined" class="muted" style="font-weight: 400"> · 耗时 {{ duration(testMs(testResult[p.id])) }}</span></div>
              <div style="white-space: pre-wrap; word-break: break-word">{{ testResult[p.id]?.ok ? testResult[p.id]?.text : testResult[p.id]?.error }}</div>
            </div>
          </div>

          <div class="table-wrap" style="margin-top: 12px; box-shadow: none">
            <table class="table">
              <thead>
                <tr>
                  <th>模型</th><th>推理强度</th><th class="num">上下文</th><th class="num">Max tokens</th>
                  <th class="num">输入</th><th class="num">输出</th><th class="num">缓存读</th><th>默认</th><th class="actions">操作</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="m in p.models" :key="m.id">
                  <td>
                    <div class="cell-main">{{ m.displayName || m.modelId }}</div>
                    <div class="cell-sub">{{ p.providerKey }}/{{ m.modelId }}</div>
                  </td>
                  <td><span class="tag">{{ m.level }}</span></td>
                  <td class="num">{{ kfmt(m.contextWindow) }}</td>
                  <td class="num">{{ kfmt(m.maxTokens) }}</td>
                  <td class="num">{{ showPrice(m.inputPrice) }}</td>
                  <td class="num">{{ showPrice(m.outputPrice) }}</td>
                  <td class="num">{{ showPrice(m.cachePrice) }}</td>
                  <td>
                    <Switch :model-value="!!m.isDefault" :disabled="!canManage || !!m.isDefault" :label="'设为默认模型 ' + m.modelId" @change="setDefault(m)" />
                  </td>
                  <td class="actions">
                    <template v-if="canManage">
                      <button class="icon-btn" title="编辑模型" @click="openModel(p, m)"><Pencil /></button>
                      <button class="icon-btn danger" title="删除模型" @click="removeModel(m)"><Trash2 /></button>
                    </template>
                  </td>
                </tr>
                <tr v-if="!p.models.length">
                  <td colspan="9" class="muted" style="text-align: center; padding: 18px">这个 Provider 下还没有模型<template v-if="canManage">，点右上角「添加模型」</template></td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="tiny muted" style="margin-top: 6px">单价单位：元 / 百万 token；未填写时用量页不计算费用。</div>
        </div>
      </div>
    </template>

    <!-- 向量模型与向量库 -->
    <div class="card">
      <div class="card-head">
        <span class="row"><Database style="width: 15px; height: 15px" /> 向量模型与向量库</span>
        <button class="btn btn-sm btn-ghost" :disabled="embLoading" @click="loadEmbedding"><RefreshCw :class="{ spin: embLoading }" /> 刷新</button>
      </div>
      <div class="card-body">
        <div v-if="embLoading && !emb" class="skeleton" style="height: 54px" />
        <div v-else-if="embError" class="notice notice-warn" style="margin: 0"><AlertTriangle />{{ embError }}</div>
        <div v-else class="emb-grid">
          <div>
            <div class="emb-title">向量模型（Embedding）
              <span class="tag" :class="emb?.embedding?.loaded ? 'tag-green' : 'tag-orange'">{{ emb?.embedding?.loaded ? '已加载' : '未加载（首次使用时加载）' }}</span>
            </div>
            <dl class="kv">
              <dt>Provider</dt><dd>{{ emb?.embedding?.provider || '—' }}</dd>
              <dt>模型</dt><dd class="mono">{{ emb?.embedding?.model || '—' }}</dd>
              <dt>维度</dt><dd>{{ emb?.embedding?.dim ?? '—' }}</dd>
            </dl>
          </div>
          <div>
            <div class="emb-title">向量库（Milvus）
              <span class="tag" :class="emb?.milvus?.ok ? 'tag-green' : 'tag-red'">{{ emb?.milvus?.ok ? '连接正常' : '不可用' }}</span>
            </div>
            <dl class="kv">
              <dt>地址</dt><dd class="mono">{{ emb?.milvus?.uri || '—' }}</dd>
              <dt>集合</dt><dd class="mono">{{ emb?.milvus?.collection || '—' }}</dd>
              <dt>向量条数</dt><dd>{{ emb?.milvus?.rows === undefined || emb?.milvus?.rows === null ? '—' : thousands(emb?.milvus?.rows) }}</dd>
            </dl>
            <div v-if="emb?.milvus?.error" class="tiny danger-text" style="margin-top: 4px">{{ emb?.milvus?.error }}</div>
          </div>
        </div>
        <div class="tiny muted" style="margin-top: 10px">指标、数据表、Skill 与记忆条目统一向量化后写入同一个集合；向量模型与向量库由执行器的环境变量配置。</div>
      </div>
    </div>

    <!-- Provider 表单 -->
    <Modal :open="pOpen" :title="pForm.id ? '编辑 Provider · ' + pForm.name : '添加 Provider'" subtitle="一个 Provider 对应一个模型网关或官方接口。" width="560px" @close="pOpen = false">
      <div class="form-row">
        <div class="field">
          <label for="p-key">Provider 标识 <span class="req">*</span></label>
          <input id="p-key" v-model="pForm.providerKey" class="input mono" placeholder="例如：ydata" :disabled="!!pForm.id" />
          <span class="hint">模型引用写作 标识/模型ID</span>
        </div>
        <div class="field">
          <label for="p-name">名称 <span class="req">*</span></label>
          <input id="p-name" v-model="pForm.name" class="input" placeholder="例如：YData 网关" maxlength="128" />
        </div>
      </div>
      <div class="field">
        <label>接口协议 <span class="req">*</span></label>
        <div class="api-types" role="radiogroup" aria-label="接口协议">
          <button
            v-for="t in API_TYPES" :key="t.value" type="button" class="api-type" :class="{ on: pForm.apiType === t.value }"
            role="radio" :aria-checked="pForm.apiType === t.value" @click="pForm.apiType = t.value"
          >
            <span class="bold">{{ t.label }}</span>
            <span class="tiny muted">{{ t.sub }}</span>
          </button>
        </div>
      </div>
      <div class="field">
        <label for="p-url">Base URL <span class="req">*</span></label>
        <input id="p-url" v-model="pForm.baseUrl" class="input mono" placeholder="https://" />
        <span class="hint">{{ baseUrlHint }}</span>
      </div>
      <div class="field" style="margin-bottom: 0">
        <label for="p-apikey">API Key <span v-if="!pForm.id" class="req">*</span></label>
        <input id="p-apikey" v-model="pForm.apiKey" class="input mono" type="password" autocomplete="new-password" :placeholder="pForm.id ? '留空表示不修改（当前：' + (pForm.masked || '未设置') + '）' : 'sk-...'" />
        <span class="hint">加密保存，之后不会再回显原值。</span>
      </div>
      <template #footer>
        <button class="btn" @click="pOpen = false">取消</button>
        <button class="btn btn-primary" :disabled="pSaving" @click="saveProvider"><LoaderCircle v-if="pSaving" class="spin" /> 保存</button>
      </template>
    </Modal>

    <!-- 模型表单 -->
    <Modal :open="mOpen" :title="mForm.id ? '编辑模型 · ' + mForm.modelId : '添加模型'" :subtitle="mProvider ? 'Provider：' + mProvider.name : ''" width="620px" @close="mOpen = false">
      <div class="form-row">
        <div class="field">
          <label for="m-id">模型 ID <span class="req">*</span></label>
          <input id="m-id" v-model="mForm.modelId" class="input mono" placeholder="例如：claude-opus-5-5" />
        </div>
        <div class="field">
          <label for="m-name">显示名</label>
          <input id="m-name" v-model="mForm.displayName" class="input" placeholder="留空则显示模型 ID" maxlength="128" />
        </div>
      </div>
      <div class="form-row-3">
        <div class="field">
          <label>推理强度</label>
          <Select v-model="mForm.level" :options="LEVELS" />
        </div>
        <div class="field">
          <label for="m-ctx">上下文窗口</label>
          <input id="m-ctx" v-model.number="mForm.contextWindow" class="input" type="number" min="1000" step="1000" />
        </div>
        <div class="field">
          <label for="m-max">Max tokens</label>
          <input id="m-max" v-model.number="mForm.maxTokens" class="input" type="number" min="256" step="256" />
        </div>
      </div>
      <div class="form-row-3">
        <div class="field">
          <label for="m-in">输入单价</label>
          <input id="m-in" v-model="mForm.inputPrice" class="input" type="number" min="0" step="0.01" placeholder="元 / 百万 token" />
        </div>
        <div class="field">
          <label for="m-out">输出单价</label>
          <input id="m-out" v-model="mForm.outputPrice" class="input" type="number" min="0" step="0.01" placeholder="元 / 百万 token" />
        </div>
        <div class="field">
          <label for="m-cache">缓存读单价</label>
          <input id="m-cache" v-model="mForm.cachePrice" class="input" type="number" min="0" step="0.01" placeholder="留空按输入单价" />
        </div>
      </div>
      <div class="opts">
        <div class="opt-row">
          <div>
            <div class="bold">设为空间默认模型</div>
            <div class="tiny muted">没有单独指定模型的 Agent 与评测任务都会使用它。</div>
          </div>
          <Switch v-model="mForm.isDefault" label="设为空间默认模型" />
        </div>
        <div class="opt-row">
          <div>
            <div class="bold">结构化输出</div>
            <div class="tiny muted">用接口级 JSON Schema 约束输出。只有确认网关支持时再打开；关闭时由提示词约束并在本地校验。</div>
          </div>
          <Switch v-model="mForm.structuredOutput" label="结构化输出" />
        </div>
        <div class="opt-row">
          <div>
            <div class="bold">拒答回退</div>
            <div class="tiny muted">模型因安全策略拒答时由服务端自动换模型重试（仅 Anthropic 官方接口支持）。</div>
          </div>
          <Switch v-model="mForm.fallbacks" label="拒答回退" />
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="mOpen = false">取消</button>
        <button class="btn btn-primary" :disabled="mSaving" @click="saveModel"><LoaderCircle v-if="mSaving" class="spin" /> 保存</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.models { display: flex; flex-direction: column; gap: 16px; }
.sec-head { display: flex; align-items: flex-end; justify-content: space-between; gap: 12px; }
.provider-meta { display: grid; grid-template-columns: 1.4fr 1fr; gap: 14px; }
.provider-meta > div { min-width: 0; }
.api-types { display: grid; grid-template-columns: repeat(3, 1fr); gap: 8px; }
.api-type { display: flex; flex-direction: column; gap: 2px; text-align: left; padding: 9px 11px; border: 1px solid var(--border); border-radius: var(--radius-md); background: var(--bg-elev); cursor: pointer; transition: border-color .15s, box-shadow .15s; }
.api-type:hover { border-color: var(--border-strong); }
.api-type.on { border-color: var(--primary); box-shadow: var(--ring); }
.api-type:focus-visible { outline: none; box-shadow: var(--ring); }
.opts { border: 1px solid var(--border); border-radius: var(--radius-md); }
.opt-row { display: flex; align-items: center; justify-content: space-between; gap: 16px; padding: 10px 12px; }
.opt-row + .opt-row { border-top: 1px solid var(--divider); }
.emb-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 18px; }
.emb-title { font-weight: 600; display: flex; align-items: center; gap: 8px; margin-bottom: 6px; flex-wrap: wrap; }
.kv { display: grid; grid-template-columns: 76px 1fr; gap: 4px 10px; margin: 0; font-size: calc(var(--fs) - 0.5px); }
.kv dt { color: var(--text-3); }
.kv dd { margin: 0; min-width: 0; word-break: break-all; }
@media (max-width: 760px) {
  .provider-meta, .emb-grid, .api-types { grid-template-columns: 1fr; }
}
</style>
