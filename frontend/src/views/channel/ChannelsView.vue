<script setup lang="ts">
/**
 * 消息通道：飞书（默认）/ 企业微信 / 钉钉 / Webhook。通道是可插拔的适配器，
 * 表单字段由执行器的 /channels/types 声明；发送消息必须由用户显式确认。
 */
import { computed, onBeforeUnmount, onMounted, reactive, ref } from 'vue'
import { Bell, Building2, Copy, Info, LoaderCircle, Pencil, Play, Plus, Radio, RefreshCw, Search, Send, ShieldCheck, Square, Trash2, Webhook } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import { CHANNEL_TYPE_NAME, FALLBACK_TYPES, channelApi, type Channel, type ChannelField, type ChannelInput, type ChannelType } from '@/api/channel'
import Modal from '@/components/ui/Modal.vue'
import Switch from '@/components/ui/Switch.vue'
import Empty from '@/components/ui/Empty.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, copyText, markWords, matchWords } from '@/utils/format'

const auth = useAuth()
const canEdit = computed(() => auth.can('channel:edit'))

const ICONS: Record<string, any> = { feishu: Send, wecom: Building2, dingtalk: Bell, webhook: Webhook }
const STATUS: Record<string, { label: string; tag: string }> = {
  active: { label: '正常', tag: 'tag-green' },
  disabled: { label: '停用', tag: '' },
  error: { label: '异常', tag: 'tag-red' },
}
const INBOUND: Record<string, { label: string; tag: string }> = {
  running: { label: '接收中', tag: 'tag-green' },
  starting: { label: '启动中', tag: 'tag-blue' },
  stopped: { label: '未接收', tag: '' },
  error: { label: '接收异常', tag: 'tag-red' },
}

const types = ref<ChannelType[]>(FALLBACK_TYPES)
const usingFallback = ref(false)
const channels = ref<Channel[]>([])
const loading = ref(true)
const failed = ref(false)
const inbound = ref<Awaited<ReturnType<typeof channelApi.status>>>({})
const busy = reactive<Record<string, string>>({})
let timers: any[] = []

const typeOf = (t: string): ChannelType =>
  types.value.find((x) => x.type === t) || FALLBACK_TYPES.find((x) => x.type === t) || { type: t, name: CHANNEL_TYPE_NAME[t] || t, fields: [], inbound: false }
const statusOf = (v?: string) => STATUS[v || ''] || { label: v || '-', tag: '' }
const inboundOf = (id: string) => INBOUND[inbound.value[id]?.state || 'stopped'] || { label: inbound.value[id]?.state || '-', tag: '' }
const isRunning = (id: string) => ['running', 'starting'].includes(inbound.value[id]?.state || '')

/** 通道模糊搜索：名称、类型、机器人、App ID、默认会话、状态（不搜入站地址，里面带访问令牌） */
const cq = ref('')
function channelText(ch: Channel): string {
  return [ch.name, typeOf(ch.type).name, ch.type, ch.botName, ch.appId, ch.settings?.defaultChatId, statusOf(ch.status).label, ch.isDefault ? '默认' : '']
    .filter(Boolean).join(' ')
}
const shownChannels = computed(() => (cq.value.trim() ? channels.value.filter((ch) => matchWords(channelText(ch), cq.value)) : channels.value))

async function load() {
  loading.value = true
  failed.value = false
  try {
    channels.value = (await channelApi.list()) || []
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}
async function loadTypes() {
  const t = await channelApi.types()
  if (t.length) {
    types.value = t
    usingFallback.value = false
  } else {
    types.value = FALLBACK_TYPES
    usingFallback.value = true
  }
}
async function loadStatus() {
  inbound.value = await channelApi.status()
}
function refreshStatusLater() {
  timers.push(setTimeout(loadStatus, 1500), setTimeout(loadStatus, 5000))
}

/** 入站地址由后端拼好（按 GET_PUBLIC_URL），只发给能管理通道的人 */
function webhookUrl(ch: Channel): string {
  return ch.inboundWebhook || ''
}
/** 卡片上只露出令牌的前 4 位：地址里的令牌就是凭证，完整地址用旁边的复制按钮拿 */
function webhookShown(ch: Channel): string {
  const u = webhookUrl(ch)
  const i = u.lastIndexOf('/')
  return i < 0 ? u : u.slice(0, i + 5) + '••••'
}

// ---------------- 新建 / 编辑 ----------------
const editor = reactive({
  open: false, id: '', type: 'feishu', name: '', isDefault: false, inbound: false, requireMention: true,
  values: {} as Record<string, string>, saving: false,
})
const editorType = computed(() => typeOf(editor.type))
let editing: Channel | null = null

/** 字段写到哪里：appId / appSecret 写通道顶层，其余写 settings[key] */
function targetOf(f: ChannelField): string {
  if (f.target === 'appId' || f.target === 'appSecret') return f.target
  if (f.key === 'appId' || f.key === 'app_id') return 'appId'
  if (f.key === 'appSecret' || f.key === 'app_secret') return 'appSecret'
  return ''
}
function fillValues(t: ChannelType, ch: Channel | null) {
  const v: Record<string, string> = {}
  t.fields.forEach((f) => {
    if (f.secret) v[f.key] = ''
    else if (targetOf(f) === 'appId') v[f.key] = ch?.appId || ''
    else v[f.key] = ch?.settings?.[f.key] !== undefined && ch?.settings?.[f.key] !== null ? String(ch.settings[f.key]) : ''
  })
  editor.values = v
}
function openCreate() {
  editing = null
  Object.assign(editor, { open: true, id: '', type: 'feishu', name: '', isDefault: channels.value.length === 0, inbound: false, requireMention: true, saving: false })
  fillValues(typeOf('feishu'), null)
}
function pickType(t: string) {
  if (editor.id) return
  editor.type = t
  editor.inbound = false
  fillValues(typeOf(t), null)
}
function openEdit(ch: Channel) {
  editing = ch
  Object.assign(editor, {
    open: true, id: ch.id, type: ch.type, name: ch.name, isDefault: !!ch.isDefault,
    inbound: !!ch.settings?.inbound, requireMention: ch.settings?.requireMention !== false, saving: false,
  })
  fillValues(typeOf(ch.type), ch)
}
function secretHint(f: ChannelField): string {
  if (!editor.id) return ''
  const s = editing?.settings || {}
  const masked = s[f.key + 'Masked']
  return masked ? `已保存（${masked}），留空表示不修改` : '留空表示不修改'
}
async function save() {
  if (!editor.name.trim()) return toast.warning('请输入通道名称')
  const t = editorType.value
  for (const f of t.fields) {
    const v = (editor.values[f.key] || '').trim()
    if (f.required && !v && !(f.secret && editor.id)) return toast.warning(`请填写「${f.label}」`)
  }
  // 编辑时保留已有的非敏感设置；掩码等派生字段不回传
  const settings: Record<string, any> = {}
  if (editing) {
    Object.entries(editing.settings || {}).forEach(([k, v]) => {
      if (!/Masked$|Enc$/.test(k) && !/^has[A-Z]/.test(k)) settings[k] = v
    })
  }
  const body: ChannelInput = { type: editor.type, name: editor.name.trim(), settings, isDefault: editor.isDefault }
  t.fields.forEach((f) => {
    const v = (editor.values[f.key] || '').trim()
    const target = targetOf(f)
    if (target === 'appId') body.appId = v
    else if (target === 'appSecret') { if (v) body.appSecret = v }
    else if (f.secret) { if (v) settings[f.key] = v }
    else settings[f.key] = v
  })
  if (t.inbound) {
    settings.inbound = editor.inbound
    settings.requireMention = editor.requireMention
  }
  editor.saving = true
  try {
    if (editor.id) await channelApi.update(editor.id, body)
    else await channelApi.create(body)
    toast.success(editor.id ? '通道已保存' : '通道已创建，建议先「校验凭据」')
    editor.open = false
    await load()
    loadStatus()
  } catch {
    /* 错误已提示 */
  } finally {
    editor.saving = false
  }
}
async function remove(ch: Channel) {
  const ok = await confirm({ title: '删除消息通道', message: `将删除「${ch.name}」，使用它的推送与群内问数都会失效。`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await channelApi.remove(ch.id)
    toast.success('已删除')
    await load()
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 校验 / 启停接收 ----------------
async function test(ch: Channel) {
  if (busy[ch.id]) return
  busy[ch.id] = 'test'
  try {
    const r = await channelApi.test(ch.id)
    if (r && r.ok === false) toast.error('凭据校验失败：' + (r.error || r.message || '未知错误'))
    else {
      const bot = r?.botName || r?.bot_name
      const chat = r?.chat
      // 配了默认群：顺便告诉用户机器人在不在群里（不在群里既发不了消息，也收不到 @）
      const where = chat?.in_chat === true ? `，已在群「${chat.name || chat.id}」里` : ''
      if (chat && chat.in_chat === false) toast.warning(`凭据有效，但机器人还不在默认群里：请先把机器人${bot ? '「' + bot + '」' : ''}拉进群`)
      else toast.success('凭据有效' + (bot ? `，机器人：${bot}` : '') + where)
    }
    await load()
  } catch {
    /* 错误已提示 */
  } finally {
    delete busy[ch.id]
  }
}
async function toggleInbound(ch: Channel) {
  if (busy[ch.id]) return
  const running = isRunning(ch.id)
  busy[ch.id] = 'inbound'
  try {
    if (running) await channelApi.stop(ch.id)
    else await channelApi.start(ch.id)
    toast.success(running ? '已停止接收消息' : '正在建立连接，稍后状态会变为「接收中」')
    await loadStatus()
    refreshStatusLater()
  } catch {
    /* 错误已提示 */
  } finally {
    delete busy[ch.id]
  }
}

// ---------------- 发送测试消息（必须显式确认） ----------------
const sender = reactive({ open: false, channel: null as Channel | null, title: '', text: '', chatId: '', sending: false })
function openSend(ch: Channel) {
  Object.assign(sender, { open: true, channel: ch, title: 'GET 测试消息', text: '这是一条来自 GET 的测试消息，收到说明消息通道配置正确。', chatId: '', sending: false })
}
async function send() {
  const ch = sender.channel
  if (!ch) return
  if (!sender.text.trim()) return toast.warning('请输入消息内容')
  const target = sender.chatId.trim() || ch.settings?.defaultChatId || ''
  const ok = await confirm({
    title: '发送消息',
    message: `将通过「${ch.name}」${target ? '向会话 ' + target + ' ' : ''}真实发送一条消息，群成员会收到。确认发送？`,
    okText: '发送',
  })
  if (!ok) return
  sender.sending = true
  try {
    const r = await channelApi.send(ch.id, { title: sender.title.trim() || undefined, text: sender.text.trim(), chatId: sender.chatId.trim() || undefined })
    if (r && r.ok === false) toast.error('发送失败：' + (r.error || r.message || '未知错误'))
    else {
      toast.success('消息已发送')
      sender.open = false
    }
  } catch {
    /* 错误已提示 */
  } finally {
    sender.sending = false
  }
}

onMounted(() => {
  load()
  loadTypes()
  loadStatus()
})
onBeforeUnmount(() => timers.forEach(clearTimeout))
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1 class="page-title">消息通道</h1>
        <p class="page-sub">把问数结论和报表推送到群里，或者在群里 @机器人 直接问数。通道是可插拔的适配器：飞书（默认）、企业微信、钉钉、通用 Webhook，各自的表单由适配器声明。</p>
      </div>
      <div class="page-actions">
        <button class="btn" :disabled="loading" @click="load(); loadStatus()"><RefreshCw :class="{ spin: loading }" /> 刷新</button>
        <button v-if="canEdit" class="btn btn-primary" @click="openCreate"><Plus /> 新建通道</button>
      </div>
    </div>

    <div v-if="usingFallback" class="notice notice-warn">
      <Info />
      <span>暂时无法从执行器读取通道适配器列表，新建/编辑表单使用内置的默认字段。</span>
    </div>

    <div v-if="channels.length" class="toolbar">
      <SearchInput v-model="cq" placeholder="搜索通道：名称、类型、机器人、App ID" width="300px" />
      <span v-if="cq.trim()" class="small muted" aria-live="polite">匹配 {{ shownChannels.length }} / {{ channels.length }} 个</span>
    </div>

    <div v-if="loading && !channels.length" class="grid-3">
      <div v-for="i in 2" :key="i" class="card card-pad"><div class="skeleton" style="height: 120px" /></div>
    </div>
    <Empty v-else-if="failed" title="消息通道加载失败"><button class="btn" @click="load"><RefreshCw /> 重试</button></Empty>
    <Empty v-else-if="!channels.length" :icon="Radio" title="还没有消息通道" description="添加飞书应用机器人后，可以把问数结论一键推送到群，也可以让机器人在群里回答数据问题。">
      <button v-if="canEdit" class="btn btn-primary" @click="openCreate"><Plus /> 新建通道</button>
    </Empty>

    <Empty v-else-if="!shownChannels.length" :icon="Search" title="没有匹配的消息通道" :description="`名称、类型、机器人、App ID、默认会话和状态里都没有「${cq.trim()}」。`">
      <button class="btn" @click="cq = ''">清空搜索</button>
    </Empty>

    <div v-else class="grid-3" :class="{ dim: loading }">
      <article v-for="ch in shownChannels" :key="ch.id" class="card channel">
        <header class="row" style="align-items: flex-start">
          <span class="ch-ico" aria-hidden="true"><component :is="ICONS[ch.type] || Radio" /></span>
          <div style="min-width: 0; flex: 1">
            <div class="row" style="min-width: 0">
              <span class="ch-name ellipsis"><template v-for="(s, i) in markWords(ch.name, cq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template></span>
              <span v-if="ch.isDefault" class="tag tag-blue">默认</span>
            </div>
            <div class="tiny faint">{{ typeOf(ch.type).name }}<template v-if="ch.botName"> · 机器人 {{ ch.botName }}</template></div>
          </div>
          <span class="tag" :class="statusOf(ch.status).tag" :title="ch.statusMessage || ''">{{ statusOf(ch.status).label }}</span>
        </header>

        <dl class="ch-meta">
          <div v-if="ch.appId"><dt>App ID</dt><dd class="mono ellipsis">{{ ch.appId }}</dd></div>
          <div v-if="ch.settings?.defaultChatId"><dt>默认会话</dt><dd class="mono ellipsis">{{ ch.settings.defaultChatId }}</dd></div>
          <div v-if="ch.settings?.webhookUrlMasked"><dt>Webhook</dt><dd class="mono ellipsis">{{ ch.settings.webhookUrlMasked }}</dd></div>
          <div v-if="typeOf(ch.type).inbound">
            <dt>接收消息</dt>
            <dd>
              <span class="tag" :class="inboundOf(ch.id).tag" :title="inbound[ch.id]?.error || ''">{{ inboundOf(ch.id).label }}</span>
              <span v-if="ch.settings?.requireMention !== false" class="tiny faint">需 @机器人</span>
              <span v-if="inbound[ch.id]?.stats?.received" class="tiny faint" :title="inbound[ch.id]?.stats?.last_error || ''">
                · 已收 {{ inbound[ch.id]?.stats?.received }} 条，已回复 {{ inbound[ch.id]?.stats?.replied || 0 }} 条<template v-if="inbound[ch.id]?.stats?.failed">，失败 {{ inbound[ch.id]?.stats?.failed }} 条</template><template v-if="inbound[ch.id]?.stats?.last_at">，最近 {{ ago(new Date((inbound[ch.id]?.stats?.last_at || 0) * 1000)) }}</template>
              </span>
            </dd>
          </div>
          <div v-if="webhookUrl(ch)">
            <dt>入站地址</dt>
            <dd class="mono ellipsis" title="外部系统向这个地址发 POST（正文 {&quot;text&quot;: &quot;问题&quot;}）就能向本空间提问。地址里带访问令牌，这里只显示前几位，完整地址点右边复制；不要贴到公开的地方。">
              <span class="ellipsis">{{ webhookShown(ch) }}</span>
              <button class="icon-btn sm" title="复制完整的入站地址" @click="copyText(webhookUrl(ch), '入站地址已复制')"><Copy /></button>
            </dd>
          </div>
        </dl>
        <div v-if="ch.status === 'error' && ch.statusMessage" class="tiny danger-text clamp-2">{{ ch.statusMessage }}</div>
        <div v-if="inbound[ch.id]?.state === 'error' && inbound[ch.id]?.error" class="tiny danger-text clamp-2">{{ inbound[ch.id]?.error }}</div>

        <footer class="row wrap">
          <template v-if="canEdit">
            <button class="btn btn-sm" :disabled="!!busy[ch.id]" title="只校验凭据，不会发送消息" @click="test(ch)">
              <LoaderCircle v-if="busy[ch.id] === 'test'" class="spin" /><ShieldCheck v-else /> 校验凭据
            </button>
            <button class="btn btn-sm" :disabled="!!busy[ch.id]" @click="openSend(ch)"><Send /> 发送测试消息</button>
            <button v-if="typeOf(ch.type).inbound" class="btn btn-sm" :disabled="!!busy[ch.id]" @click="toggleInbound(ch)">
              <LoaderCircle v-if="busy[ch.id] === 'inbound'" class="spin" /><Square v-else-if="isRunning(ch.id)" /><Play v-else />
              {{ isRunning(ch.id) ? '停止接收' : '启动接收' }}
            </button>
            <span class="spacer" />
            <button class="icon-btn" title="编辑" @click="openEdit(ch)"><Pencil /></button>
            <button class="icon-btn danger" title="删除" @click="remove(ch)"><Trash2 /></button>
          </template>
          <span v-else class="tiny faint">更新于 {{ ago(ch.updatedAt) }}</span>
        </footer>
      </article>
    </div>

    <!-- 新建 / 编辑 -->
    <Modal :open="editor.open" :title="editor.id ? '编辑消息通道' : '新建消息通道'" subtitle="密钥加密保存，界面只显示掩码；编辑时密钥留空表示不修改。" width="640px" @close="editor.open = false">
      <div class="field">
        <label>通道类型</label>
        <div class="type-grid" role="radiogroup" aria-label="通道类型">
          <button
            v-for="t in types" :key="t.type" type="button" class="type-card" :class="{ on: editor.type === t.type, locked: !!editor.id && editor.type !== t.type }"
            role="radio" :aria-checked="editor.type === t.type" :disabled="!!editor.id && editor.type !== t.type" @click="pickType(t.type)"
          >
            <component :is="ICONS[t.type] || Radio" />
            <span>{{ t.name }}</span>
          </button>
        </div>
        <span v-if="editorType.description" class="hint">{{ editorType.description }}</span>
      </div>

      <div class="field">
        <label for="ch-name">名称 <span class="req">*</span></label>
        <input id="ch-name" v-model="editor.name" class="input" maxlength="120" :placeholder="editorType.name + ' · 数据播报群'" />
      </div>

      <div v-for="f in editorType.fields" :key="f.key" class="field">
        <label :for="'ch-f-' + f.key">{{ f.label }} <span v-if="f.required && !(f.secret && editor.id)" class="req">*</span></label>
        <input
          :id="'ch-f-' + f.key" v-model="editor.values[f.key]" class="input" :class="{ mono: !f.secret }"
          :type="f.secret ? 'password' : 'text'" :placeholder="f.secret && editor.id ? '留空不修改' : f.placeholder || ''" autocomplete="off"
        />
        <span v-if="f.help || (f.secret && editor.id)" class="hint">{{ [f.help, f.secret ? secretHint(f) : ''].filter(Boolean).join('；') }}</span>
      </div>

      <div class="switch-row">
        <div>
          <div class="bold">设为默认通道</div>
          <div class="hint">问数结论、报表推送时未指定通道就用它</div>
        </div>
        <Switch v-model="editor.isDefault" label="设为默认通道" />
      </div>
      <template v-if="editorType.inbound">
        <div class="switch-row">
          <div>
            <div class="bold">接收消息</div>
            <div class="hint">开启后可在群里向机器人提问，由问数主 Agent 回答（保存后还需点「启动接收」建立连接）</div>
          </div>
          <Switch v-model="editor.inbound" label="接收消息" />
        </div>
        <div v-if="editor.inbound" class="switch-row">
          <div>
            <div class="bold">群聊中需要 @机器人</div>
            <div class="hint">关闭后机器人会响应群里的每一条消息</div>
          </div>
          <Switch v-model="editor.requireMention" label="群聊中需要 @机器人" />
        </div>
      </template>

      <template #footer>
        <button class="btn" @click="editor.open = false">取消</button>
        <button class="btn btn-primary" :disabled="editor.saving" @click="save"><LoaderCircle v-if="editor.saving" class="spin" />保存</button>
      </template>
    </Modal>

    <!-- 发送测试消息 -->
    <Modal :open="sender.open" title="发送测试消息" :subtitle="sender.channel ? '通过「' + sender.channel.name + '」发送，消息会真实送达' : ''" width="520px" @close="sender.open = false">
      <div class="field">
        <label for="sd-title">标题</label>
        <input id="sd-title" v-model="sender.title" class="input" maxlength="100" />
      </div>
      <div class="field">
        <label for="sd-text">内容 <span class="req">*</span></label>
        <textarea id="sd-text" v-model="sender.text" class="textarea" rows="5" placeholder="支持 Markdown" />
      </div>
      <div class="field" style="margin-bottom: 0">
        <label for="sd-chat">会话 ID</label>
        <input id="sd-chat" v-model="sender.chatId" class="input mono" :placeholder="sender.channel?.settings?.defaultChatId ? '留空使用默认会话 ' + sender.channel.settings.defaultChatId : '留空使用通道的默认会话'" />
      </div>
      <template #footer>
        <button class="btn" @click="sender.open = false">取消</button>
        <button class="btn btn-primary" :disabled="sender.sending" @click="send"><LoaderCircle v-if="sender.sending" class="spin" /><Send v-else /> 发送到群</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
.dim { opacity: .55; transition: opacity .15s; }
.channel { padding: 14px 16px; display: flex; flex-direction: column; gap: 10px; }
.ch-ico { width: 34px; height: 34px; border-radius: var(--radius); background: var(--primary-soft); color: var(--primary-text); display: flex; align-items: center; justify-content: center; flex-shrink: 0; }
.ch-ico svg { width: 17px; height: 17px; }
.ch-name { font-weight: 650; font-size: calc(var(--fs) + 1px); }
.ch-meta { margin: 0; display: flex; flex-direction: column; gap: 5px; }
.ch-meta > div { display: flex; align-items: center; gap: 10px; min-width: 0; }
.ch-meta dt { width: 64px; flex-shrink: 0; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.ch-meta dd { margin: 0; min-width: 0; flex: 1; display: flex; align-items: center; gap: 6px; font-size: calc(var(--fs) - 0.5px); }
.ch-meta dd.mono { font-family: var(--mono); font-size: calc(var(--fs) - 1.5px); color: var(--text-2); }
.channel footer { margin-top: auto; padding-top: 4px; }
.type-grid { display: grid; grid-template-columns: repeat(4, 1fr); gap: 8px; }
.type-card {
  display: flex; flex-direction: column; align-items: center; gap: 6px; padding: 12px 6px; border-radius: var(--radius-md);
  border: 1.5px solid var(--border); background: var(--bg-elev); cursor: pointer; font-size: calc(var(--fs) - 0.5px); color: var(--text-2);
  transition: border-color .15s, box-shadow .15s, color .15s;
}
.type-card svg { width: 18px; height: 18px; }
.type-card:hover:not(:disabled) { border-color: var(--border-strong); }
.type-card.on { border-color: var(--primary); color: var(--primary-text); box-shadow: var(--ring); font-weight: 600; }
.type-card.locked { opacity: .45; cursor: not-allowed; }
.type-card:focus-visible { outline: none; box-shadow: var(--ring); }
.switch-row { display: flex; align-items: center; justify-content: space-between; gap: 14px; padding: 10px 0; border-top: 1px solid var(--divider); }
@media (max-width: 760px) {
  .type-grid { grid-template-columns: repeat(2, 1fr); }
}
</style>
