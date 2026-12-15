<script setup lang="ts">
/**
 * CLI 工具：登记可供 AI 调用的命令行程序（预置飞书 CLI；也可以自定义：在线写脚本、上传程序文件、用镜像里已有的程序）。
 * 自定义 CLI 在单独的沙箱容器里运行，看不到平台的数据和密钥。
 * 每条命令执行前先判定风险级别，超过这个工具「允许到」的级别就不执行；这里可以登记、检查连通性、试运行。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { AlertTriangle, Check, CircleHelp, LoaderCircle, Pencil, Play, Plus, Search, ShieldCheck, SquareTerminal, Trash2, Upload, X, Zap } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import Switch from '@/components/ui/Switch.vue'
import Empty from '@/components/ui/Empty.vue'
import { confirm, toast } from '@/components/ui/toast'
import { ago, bytes, duration, fmtTime, matchWords } from '@/utils/format'
import {
  CUSTOM_RISK_DESC, RISKS, RISK_LABEL, RISK_TAG, RUNNERS, SOURCES, SOURCE_LABEL, cliApi, splitArgs,
  type CliPreset, type CliPresets, type CliProgram, type CliRule, type CliRunResult, type CliSource, type CliTestResult, type CliTool, type CliToolInput, type Risk,
} from '@/api/cli'

defineProps<{ canEdit: boolean }>()
const emit = defineEmits<{ count: [n: number] }>()

const loading = ref(true)
const tools = ref<CliTool[]>([])
const presets = ref<CliPresets>({ presets: [], customAllowed: [], feishuChannels: [] })

async function load(silent = false) {
  if (!silent) loading.value = true
  try {
    tools.value = (await cliApi.tools()) || []
    emit('count', tools.value.length)
  } catch {
    /* 错误已提示 */
  } finally {
    loading.value = false
  }
}
async function loadPresets() {
  try { presets.value = await cliApi.presets() } catch { /* 执行器不可用时只是看不到预置项 */ }
}
const presetOf = (key: string): CliPreset | undefined => presets.value.presets.find((p) => p.key === key)
const lark = computed(() => presetOf('lark'))

const STATUS: Record<string, { label: string; cls: string }> = {
  ok: { label: '可用', cls: 'ok' },
  error: { label: '检查未通过', cls: 'err' },
  unknown: { label: '未检查', cls: '' },
}
const statusOf = (t: CliTool) => STATUS[t.status || 'unknown'] || STATUS.unknown
function programText(t: CliTool): string {
  if (t.preset !== 'lark') {
    const c = t.config || {}
    if (c.source === 'script') return `${RUNNERS.find((r) => r.value === c.runner)?.label || c.runner || 'bash'} 脚本`
    if (c.source === 'upload') return `${c.program?.name || t.command}${c.program?.size ? ' · ' + bytes(c.program.size) : ''}`
    return t.command
  }
  const v = presetOf(t.preset)?.version
  return v ? `${t.command} ${v}` : t.command
}
function credText(t: CliTool): string {
  if (t.preset !== 'lark') {
    const n = t.config.rules?.length || 0
    const rest = t.config.defaultRisk ? `其余按「${RISK_LABEL[t.config.defaultRisk]}」` : '其余不执行'
    return `${SOURCE_LABEL[t.config.source || 'system']} · ${n} 条命令规则 · ${rest}`
  }
  if (t.config.channelId) return `应用 ${t.channelAppId || '?'} · 沿用消息通道「${t.channelName || '已不存在'}」`
  return `应用 ${t.config.appId || '?'}`
}

// ---------------- 搜索：名称、键名、程序、类型、凭据 / 规则、说明、允许到的风险级别、状态 ----------------
const q = ref('')
const toolText = (t: CliTool) => [
  t.name, t.toolKey, t.command, programText(t), t.preset === 'lark' ? '飞书 CLI lark' : '自定义', credText(t), t.description || '',
  RISK_LABEL[t.maxRisk] || '', statusOf(t).label, t.enabled ? '已启用' : '已停用',
].join('\n')
const shownTools = computed(() => (q.value.trim() ? tools.value.filter((t) => matchWords(toolText(t), q.value)) : tools.value))

// ---------------- 启停 ----------------
const toggling = reactive<Record<number, boolean>>({})
async function toggle(t: CliTool, v: boolean) {
  toggling[t.id] = true
  try {
    await cliApi.update(t.id, { enabled: v })
    t.enabled = v
    toast.success(v ? `已启用「${t.name}」` : `已停用「${t.name}」，AI 不能再调用它`)
  } catch { /* 错误已提示 */ } finally { toggling[t.id] = false }
}

/** 新建脚本时的示例：演示怎么取参数、怎么输出 JSON */
const TEMPLATES: Record<string, string> = {
  bash: `#!/usr/bin/env bash
# 命令和参数按顺序传进来：$1 $2 …；打印 JSON，AI 读起来最方便
set -euo pipefail
case "\${1:-}" in
  hello) echo "{\\"message\\": \\"你好，\${2:-世界}\\"}" ;;
  *) echo "用法：hello [名字]" >&2; exit 2 ;;
esac
`,
  sh: `#!/bin/sh
# 命令和参数按顺序传进来：$1 $2 …；打印 JSON，AI 读起来最方便
set -eu
case "\${1:-}" in
  hello) echo "{\\"message\\": \\"你好，\${2:-世界}\\"}" ;;
  *) echo "用法：hello [名字]" >&2; exit 2 ;;
esac
`,
  python3: `import json
import sys

# 命令和参数：sys.argv[1:]；打印 JSON，AI 读起来最方便
args = sys.argv[1:]
if args[:1] == ["hello"]:
    name = args[1] if len(args) > 1 else "世界"
    print(json.dumps({"message": f"你好，{name}"}, ensure_ascii=False))
else:
    print("用法：hello [名字]", file=sys.stderr)
    sys.exit(2)
`,
  perl: `use strict;
use warnings;

# 命令和参数：@ARGV；打印 JSON，AI 读起来最方便
my ($cmd, $name) = @ARGV;
if (($cmd // '') eq 'hello') {
    print '{"message": "你好，' . ($name // '世界') . '"}', "\\n";
} else {
    print STDERR "用法：hello [名字]\\n";
    exit 2;
}
`,
}

// ---------------- 新建 / 编辑 ----------------
const form = reactive({
  open: false, id: 0, saving: false,
  preset: 'lark' as 'lark' | 'custom', toolKey: '', name: '', description: '', maxRisk: 'read' as Risk, wasRisk: 'read' as Risk,
  credFrom: 'channel' as 'channel' | 'own', channelId: '', appId: '', appSecret: '', hasSecret: false, brand: 'feishu' as 'feishu' | 'lark',
  command: '', baseArgs: '', rules: [] as CliRule[], env: '', secretEnv: '', secretEnvKeys: [] as string[], timeout: 60,
  source: 'script' as CliSource, runner: 'bash', script: '', program: null as CliProgram | null, uploading: false, defaultRisk: '' as Risk | '',
})
const customOptions = computed(() => presets.value.customAllowed.filter((c) => c.installed))
const custom = computed(() => presets.value.custom)
const allowList = computed(() => custom.value?.allow || null)
const customReady = computed(() => !!custom.value?.enabled && !!custom.value?.sandbox)
const customReason = computed(() => {
  const c = custom.value
  if (!c) return '没有连上执行器，暂时不能登记自定义 CLI。'
  if (!c.enabled) return '部署方关闭了自定义 CLI（环境变量 GET_CLI_CUSTOM=off）。'
  if (!c.sandbox) return c.error || 'CLI 沙箱没有启动（compose 里的 cli-sandbox 服务）。'
  return ''
})
const runners = computed(() => RUNNERS.filter((r) => custom.value?.runners?.[r.value] !== false))
const isTemplate = (s: string) => !s.trim() || Object.values(TEMPLATES).includes(s)

function freeKey(base: string) {
  let k = base
  for (let i = 2; tools.value.some((t) => t.toolKey === k); i++) k = base + i
  return k
}
function setPreset(p: 'lark' | 'custom') {
  form.preset = p
  if (form.id) return
  if (p === 'lark') {
    form.toolKey = freeKey('lark')
    form.name = lark.value?.name || '飞书 CLI'
    form.description = '飞书官方命令行工具：以机器人身份查群、读消息、读文档和表格。'
    form.credFrom = presets.value.feishuChannels.length ? 'channel' : 'own'
    form.channelId = presets.value.feishuChannels[0]?.id || ''
  } else {
    form.toolKey = freeKey('my-cli')
    form.name = ''
    form.description = ''
    setSource('script')
  }
}
/** 切换程序来源。新建时顺带给「清单以外的命令」一个合适的默认：脚本、上传的程序默认按只读执行，镜像里的程序默认不执行 */
function setSource(s: CliSource) {
  form.source = s
  if (s === 'script') {
    if (!RUNNERS.some((r) => r.value === form.runner)) form.runner = 'bash'
    if (isTemplate(form.script)) form.script = TEMPLATES[form.runner] || ''
  }
  if (s === 'system' && !form.command) form.command = customOptions.value[0]?.command || allowList.value?.[0] || ''
  if (!form.id) form.defaultRisk = s === 'system' ? '' : 'read'
}
function onRunner() {
  if (form.source === 'script' && isTemplate(form.script)) form.script = TEMPLATES[form.runner] || ''
}
const fileInput = ref<HTMLInputElement | null>(null)
async function pickProgram(e: Event) {
  const input = e.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return
  if (file.size > 32 * 1024 * 1024) return toast.warning('程序文件不能超过 32 MB')
  form.uploading = true
  try {
    form.program = await cliApi.uploadProgram(file)
    const ext = (file.name.split('.').pop() || '').toLowerCase()
    form.runner = ext === 'py' ? 'python3' : ext === 'sh' || ext === 'bash' ? 'bash' : ext === 'pl' ? 'perl' : ''
    toast.success(`已上传「${form.program.name}」`)
  } catch { /* 错误已提示 */ } finally { form.uploading = false }
}
async function openCreate() {
  if (!presets.value.presets.length) await loadPresets()
  Object.assign(form, {
    open: true, id: 0, saving: false, maxRisk: 'read', wasRisk: 'read', appId: '', appSecret: '', hasSecret: false, brand: 'feishu',
    command: '', baseArgs: '', rules: [], env: '', secretEnv: '', secretEnvKeys: [], timeout: 60,
    source: 'script', runner: 'bash', script: '', program: null, uploading: false, defaultRisk: '',
  })
  setPreset('lark')
}
function openEdit(t: CliTool) {
  const c = t.config || {}
  Object.assign(form, {
    open: true, id: t.id, saving: false, preset: t.preset, toolKey: t.toolKey, name: t.name, description: t.description || '',
    maxRisk: t.maxRisk, wasRisk: t.maxRisk, credFrom: c.channelId ? 'channel' : 'own', channelId: c.channelId || presets.value.feishuChannels[0]?.id || '',
    appId: c.appId || '', appSecret: '', hasSecret: !!t.secretInfo?.appSecret, brand: c.brand || 'feishu',
    command: (c.source || 'system') === 'system' ? t.command : '', baseArgs: (c.baseArgs || []).join(' '), rules: (c.rules || []).map((r) => ({ ...r })),
    env: Object.entries(c.env || {}).map(([k, v]) => `${k}=${v}`).join('\n'), secretEnv: '', secretEnvKeys: t.secretInfo?.env || [], timeout: c.timeout || 60,
    source: c.source || 'system', runner: c.runner ?? (c.source === 'upload' ? '' : 'bash'), script: c.script || '', program: c.program || null,
    uploading: false, defaultRisk: c.defaultRisk || '',
  })
}
/** KEY=VALUE 每行一个 */
function parseEnv(text: string): Record<string, string> {
  const out: Record<string, string> = {}
  for (const line of text.split('\n')) {
    const i = line.indexOf('=')
    if (i > 0) out[line.slice(0, i).trim()] = line.slice(i + 1).trim()
  }
  return out
}
async function save() {
  if (form.saving) return
  if (!form.name.trim()) return toast.warning('请填写名称')
  const body: CliToolInput = { name: form.name.trim(), description: form.description.trim() || null, maxRisk: form.maxRisk }
  if (!form.id) {
    body.toolKey = form.toolKey.trim()
    body.preset = form.preset
  }
  if (form.preset === 'lark') {
    if (form.credFrom === 'channel') {
      if (!form.channelId) return toast.warning('请选择要沿用的飞书消息通道')
      body.config = { channelId: form.channelId, brand: form.brand }
    } else {
      if (!form.appId.trim()) return toast.warning('请填写 App ID')
      if (!form.appSecret && !form.hasSecret) return toast.warning('请填写 App Secret')
      body.config = { appId: form.appId.trim(), brand: form.brand }
      if (form.appSecret) body.secret = { appSecret: form.appSecret }
    }
  } else {
    const cfg: CliToolInput['config'] = {
      baseArgs: splitArgs(form.baseArgs), rules: form.rules.filter((r) => r.prefix.trim()), env: parseEnv(form.env), timeout: form.timeout,
      source: form.source, defaultRisk: form.defaultRisk,
    }
    if (form.source === 'system') {
      if (!/^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$/.test(form.command.trim())) return toast.warning('请填写程序名（不带路径的文件名，例如 curl）')
      body.command = form.command.trim()
    } else if (form.source === 'upload') {
      if (form.uploading) return toast.warning('程序文件还在上传')
      if (!form.program) return toast.warning('请先上传程序文件')
      cfg.program = form.program
      cfg.runner = form.runner
    } else {
      if (!form.script.trim()) return toast.warning('请写好脚本')
      cfg.script = form.script
      cfg.runner = form.runner
    }
    body.config = cfg
    const secretEnv = parseEnv(form.secretEnv)
    if (Object.keys(secretEnv).length) body.secret = { env: secretEnv }
  }
  if (RISKS.findIndex((r) => r.value === form.maxRisk) > RISKS.findIndex((r) => r.value === form.wasRisk)) {
    const ok = await confirm({
      title: `允许到「${RISK_LABEL[form.maxRisk]}」`,
      message: form.maxRisk === 'write'
        ? '打开以后，AI 可以用这个 CLI 执行写操作，比如发消息、建文档、改表格。确定要放开吗？'
        : '打开以后，AI 还可以执行删除、撤回这类高危操作（每次仍需要使用者确认）。确定要放开吗？',
      okText: '放开', danger: true,
    })
    if (!ok) return
  }
  form.saving = true
  try {
    const saved = form.id ? await cliApi.update(form.id, body) : await cliApi.create(body)
    form.open = false
    toast.success(form.id ? '已保存' : '已登记，正在检查连通性…')
    await load(true)
    if (!form.id) test(saved)
  } catch { /* 错误已提示 */ } finally { form.saving = false }
}

async function remove(t: CliTool) {
  const ok = await confirm({ title: '删除 CLI 工具', message: `确定删除「${t.name}」吗？AI 将不能再调用它；它保存在执行器上的本地档案也会清掉。`, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await cliApi.remove(t.id)
    toast.success('已删除')
    await load(true)
  } catch { /* 错误已提示 */ }
}

// ---------------- 连通性检查 ----------------
const testing = reactive<Record<number, boolean>>({})
const testState = reactive({ open: false, tool: null as CliTool | null, result: null as CliTestResult | null })
async function test(t: CliTool) {
  testing[t.id] = true
  testState.tool = t
  try {
    const r = await cliApi.test(t.id)
    testState.result = r.result
  } catch (e: any) {
    testState.result = { ok: false, error: e?.message || '检查失败' }
  } finally {
    testing[t.id] = false
  }
  testState.open = true
  load(true)
}

// ---------------- 试运行 ----------------
const con = reactive({ open: false, tool: null as CliTool | null, line: '', running: false, helping: false, result: null as CliRunResult | null, help: '' })
const examples = computed(() => (con.tool?.preset === 'lark' ? lark.value?.examples || [] : (con.tool?.config.rules || []).slice(0, 6).map((r) => ({ args: r.prefix.split(' '), note: r.note || '' }))))
function openConsole(t: CliTool) {
  const first = t.config.rules?.[0]?.prefix || (t.config.source === 'script' && isTemplate(t.config.script || '') ? 'hello' : '')
  Object.assign(con, { open: true, tool: t, line: t.preset === 'lark' ? 'im +chat-list --page-size 10' : first, running: false, result: null, help: '' })
}
function argsOf(): string[] {
  const a = splitArgs(con.line)
  if (a[0] === con.tool?.command) a.shift()
  return a
}
async function run(confirmed = false) {
  if (!con.tool || con.running) return
  con.running = true
  con.help = ''
  try {
    con.result = await cliApi.run(con.tool.id, argsOf(), confirmed)
  } catch (e: any) {
    con.result = { ok: false, blocked: false, error: e?.message || '执行失败' }
  } finally {
    con.running = false
  }
}
async function runConfirmed() {
  const ok = await confirm({ title: '执行高危写操作', message: `确定执行这条命令吗？它会删除或撤回数据，执行后不能恢复：\n${con.tool?.command} ${con.line}`, danger: true, okText: '确认执行' })
  if (ok) run(true)
}
async function showHelp() {
  if (!con.tool || con.helping) return
  con.helping = true
  con.result = null
  try {
    const head: string[] = []
    for (const a of argsOf()) { if (a.startsWith('-')) break; head.push(a) }
    const r = await cliApi.help(con.tool.id, head)
    con.help = r.text || r.error || '没有取到帮助'
  } catch (e: any) {
    con.help = e?.message || '没有取到帮助'
  } finally {
    con.helping = false
  }
}
const output = computed(() => {
  const r = con.result
  if (!r) return ''
  if (r.data !== null && r.data !== undefined) return JSON.stringify(r.data, null, 2)
  return (r.stdout || '').trim() || (r.stderr || '').trim()
})

defineExpose({ openCreate })
onMounted(() => {
  load()
  loadPresets()
})
</script>

<template>
  <div>
    <div class="notice notice-info">
      <ShieldCheck />
      <div>
        CLI 工具是登记在空间里、可以让 AI 调用的命令行程序。每条命令执行前先判定风险级别（只读 / 写 / 高危写），超过这个工具「允许到」的级别就不会执行；
        命令按参数数组直接运行，不经过 shell。自定义 CLI（在线写的脚本、上传的程序）在单独的沙箱容器里运行，看不到平台的数据和密钥。
        外部 AI 通过「对外 MCP 服务」里的 run_cli 调用，规则相同。
      </div>
    </div>

    <div v-if="!loading && tools.length" class="toolbar">
      <SearchInput v-model="q" placeholder="搜索名称、键名、命令或说明" width="300px" />
      <span v-if="q.trim()" class="small muted" aria-live="polite">匹配 {{ shownTools.length }} / {{ tools.length }} 个</span>
    </div>
    <div v-if="loading" class="cli-grid">
      <div class="card card-pad"><div class="skeleton" style="height: 18px; width: 200px; margin-bottom: 12px" /><div class="skeleton" style="height: 14px; width: 60%" /></div>
    </div>
    <div v-else-if="!tools.length" class="card">
      <Empty :icon="SquareTerminal" title="还没有登记 CLI 工具" description="预置了飞书官方的命令行工具 lark-cli：填上应用凭据（或沿用飞书消息通道的应用）就能用，默认只允许只读命令。也可以自定义：在线写脚本、上传程序文件。">
        <button v-if="canEdit" class="btn btn-primary" @click="openCreate"><Plus /> 添加 CLI</button>
      </Empty>
    </div>
    <div v-else-if="!shownTools.length" class="card">
      <Empty :icon="Search" title="没有匹配的 CLI 工具" :description="`名称、键名、命令和说明里都没有「${q.trim()}」。`">
        <button class="btn btn-sm" @click="q = ''">清空搜索</button>
      </Empty>
    </div>
    <div v-else class="cli-grid">
      <div v-for="t in shownTools" :key="t.id" class="card cli" :class="{ off: !t.enabled }">
        <div class="cli-head">
          <span class="cli-badge" aria-hidden="true"><SquareTerminal /></span>
          <div style="min-width: 0; flex: 1">
            <div class="row">
              <span class="bold ellipsis" style="font-size: calc(var(--fs) + 1px)">{{ t.name }}</span>
              <span class="status" :class="statusOf(t).cls"><span class="dot" />{{ statusOf(t).label }}</span>
            </div>
            <div class="row wrap" style="gap: 6px; margin-top: 4px">
              <span class="tag tag-mono" title="工具键名：AI 调用时用它指代这个 CLI">{{ t.toolKey }}</span>
              <span class="tag tag-blue">{{ t.preset === 'lark' ? '飞书 CLI' : '自定义 · ' + (SOURCE_LABEL[t.config.source || 'system'] || '') }}</span>
              <span class="tag" :class="RISK_TAG[t.maxRisk]" title="AI 最多能执行到这一级的命令">允许到：{{ RISK_LABEL[t.maxRisk] }}</span>
            </div>
          </div>
          <Switch :model-value="!!t.enabled" :disabled="!canEdit || toggling[t.id]" :label="'启用 ' + t.name" @change="toggle(t, $event)" />
        </div>
        <div class="cli-body">
          <div class="mono small ellipsis">{{ programText(t) }} · {{ credText(t) }}</div>
          <div v-if="t.description" class="small muted clamp-2" style="margin-top: 4px">{{ t.description }}</div>
          <div v-if="t.status === 'error' && t.statusMessage" class="notice notice-danger" style="margin: 8px 0 0">
            <AlertTriangle /><span style="word-break: break-word">{{ t.statusMessage }}</span>
          </div>
          <div class="cli-stats"><span :title="fmtTime(t.lastCheckedAt)">最近检查：{{ t.lastCheckedAt ? ago(t.lastCheckedAt) : '从未' }}</span></div>
        </div>
        <div class="cli-foot">
          <button class="btn btn-sm" :disabled="!canEdit || testing[t.id]" @click="test(t)">
            <LoaderCircle v-if="testing[t.id]" class="spin" /><Zap v-else /> 检查
          </button>
          <button class="btn btn-sm" :disabled="!canEdit || !t.enabled" @click="openConsole(t)"><Play /> 试运行</button>
          <div class="spacer" />
          <template v-if="canEdit">
            <button class="icon-btn" title="编辑" @click="openEdit(t)"><Pencil /></button>
            <button class="icon-btn danger" title="删除" @click="remove(t)"><Trash2 /></button>
          </template>
        </div>
      </div>
    </div>

    <!-- 新建 / 编辑 -->
    <Modal :open="form.open" :title="form.id ? '编辑 CLI 工具' : '添加 CLI'" subtitle="登记之后，AI 就可以在允许的级别内调用它。" width="600px" @close="form.open = false">
      <div v-if="!form.id" class="field">
        <label>类型</label>
        <div class="kind-row" role="radiogroup" aria-label="类型">
          <button class="kind" :class="{ on: form.preset === 'lark' }" role="radio" :aria-checked="form.preset === 'lark'" @click="setPreset('lark')">
            <span class="kind-name">飞书 CLI <span class="tag" :class="lark?.installed ? 'tag-green' : 'tag-red'">{{ lark?.installed ? 'lark-cli ' + (lark?.version || '') : '执行器里没有安装' }}</span></span>
            <span class="kind-desc">飞书官方命令行工具：消息与群、文档、表格、多维表格、日历、任务。</span>
          </button>
          <button class="kind" :class="{ on: form.preset === 'custom' }" role="radio" :aria-checked="form.preset === 'custom'" :disabled="!customReady" @click="setPreset('custom')">
            <span class="kind-name">自定义 CLI</span>
            <span class="kind-desc">{{ customReady ? '在线写脚本、上传程序文件，或者用镜像里已有的程序；在隔离的沙箱里运行，按命令前缀设定级别。' : customReason }}</span>
          </button>
        </div>
      </div>

      <div class="form-row">
        <div class="field"><label for="cli-name">名称 <span class="req">*</span></label><input id="cli-name" v-model="form.name" class="input" maxlength="120" /></div>
        <div class="field">
          <label for="cli-key">键名 <span class="req">*</span></label>
          <input id="cli-key" v-model="form.toolKey" class="input mono" :disabled="!!form.id" maxlength="63" />
          <span class="hint">AI 调用时用它指代这个工具，创建后不能改。</span>
        </div>
      </div>
      <div class="field"><label for="cli-desc">说明</label><input id="cli-desc" v-model="form.description" class="input" maxlength="1000" placeholder="告诉 AI 这个工具能做什么" /></div>

      <!-- 飞书 CLI：应用凭据 -->
      <template v-if="form.preset === 'lark'">
        <div class="field">
          <label>应用凭据</label>
          <div class="segmented" role="radiogroup" aria-label="应用凭据来源">
            <button :class="{ active: form.credFrom === 'channel' }" :disabled="!presets.feishuChannels.length" role="radio" :aria-checked="form.credFrom === 'channel'" @click="form.credFrom = 'channel'">沿用飞书消息通道的应用</button>
            <button :class="{ active: form.credFrom === 'own' }" role="radio" :aria-checked="form.credFrom === 'own'" @click="form.credFrom = 'own'">单独填写</button>
          </div>
          <span v-if="!presets.feishuChannels.length" class="hint">当前空间还没有飞书消息通道，只能单独填写。</span>
        </div>
        <div v-if="form.credFrom === 'channel'" class="field">
          <label for="cli-ch">消息通道</label>
          <select id="cli-ch" v-model="form.channelId" class="select-native">
            <option v-for="c in presets.feishuChannels" :key="c.id" :value="c.id">{{ c.name }}（{{ c.appId }}）</option>
          </select>
          <span class="hint">用的是同一个机器人应用：它能看到、能操作什么，取决于这个应用在飞书开放平台上开通的权限。通道那边换了密钥，这里自动跟着变。</span>
        </div>
        <div v-else class="form-row">
          <div class="field"><label for="cli-appid">App ID <span class="req">*</span></label><input id="cli-appid" v-model="form.appId" class="input mono" placeholder="cli_xxxxxxxxxxxx" autocomplete="off" /></div>
          <div class="field">
            <label for="cli-secret">App Secret <span v-if="!form.hasSecret" class="req">*</span></label>
            <input id="cli-secret" v-model="form.appSecret" class="input mono" type="password" autocomplete="new-password" :placeholder="form.hasSecret ? '已保存，留空表示不修改' : ''" />
          </div>
        </div>
        <div class="field" style="max-width: 280px">
          <label for="cli-brand">版本</label>
          <select id="cli-brand" v-model="form.brand" class="select-native"><option value="feishu">飞书（feishu.cn）</option><option value="lark">Lark 国际版（larksuite.com）</option></select>
        </div>
      </template>

      <!-- 自定义 CLI -->
      <template v-else>
        <div class="field">
          <label>程序来源</label>
          <div class="segmented" role="radiogroup" aria-label="程序来源">
            <button v-for="s in SOURCES" :key="s.value" type="button" :class="{ active: form.source === s.value }" role="radio" :aria-checked="form.source === s.value" :title="s.desc" @click="setSource(s.value)">{{ s.label }}</button>
          </div>
          <span class="hint">都在单独的沙箱容器里运行：看不到平台的数据和密钥，每个工具用自己的系统用户，内存、CPU、进程数都有上限。</span>
        </div>

        <!-- 在线写脚本 -->
        <div v-if="form.source === 'script'" class="field">
          <div class="label-row">
            <label for="cli-script">脚本 <span class="req">*</span></label>
            <select v-model="form.runner" class="select-native input-sm runner" aria-label="脚本语言" @change="onRunner">
              <option v-for="r in runners" :key="r.value" :value="r.value">{{ r.label }}</option>
            </select>
          </div>
          <textarea id="cli-script" v-model="form.script" class="textarea mono script" spellcheck="false" wrap="off" />
          <span class="hint">调用时的命令和参数按顺序传给脚本（bash 里是 $1 $2 …，Python 里是 sys.argv[1:]）；打印 JSON，AI 读起来最方便。</span>
        </div>

        <!-- 上传程序文件 -->
        <div v-else-if="form.source === 'upload'" class="form-row">
          <div class="field">
            <label>程序文件 <span class="req">*</span></label>
            <div class="upload-row">
              <button type="button" class="btn btn-sm" :disabled="form.uploading" @click="fileInput?.click()">
                <LoaderCircle v-if="form.uploading" class="spin" /><Upload v-else /> {{ form.program ? '换一个文件' : '选择文件' }}
              </button>
              <input ref="fileInput" type="file" hidden @change="pickProgram" />
              <span v-if="form.program" class="mono small ellipsis" :title="'SHA-256 ' + form.program.sha256">{{ form.program.name }} · {{ bytes(form.program.size) }}</span>
              <span v-else class="small muted">{{ form.uploading ? '正在上传…' : '还没有上传' }}</span>
            </div>
            <span class="hint">Linux 可执行程序要和服务器的 CPU 架构一致{{ custom?.arch ? `（当前沙箱是 ${custom.arch}）` : '' }}；最大 32 MB。</span>
          </div>
          <div class="field">
            <label for="cli-runner">运行方式</label>
            <select id="cli-runner" v-model="form.runner" class="select-native">
              <option value="">直接执行（可执行程序，或 #! 开头的脚本）</option>
              <option v-for="r in runners" :key="r.value" :value="r.value">用 {{ r.label }} 运行</option>
            </select>
          </div>
        </div>

        <!-- 镜像里已有的程序 -->
        <div v-else class="field">
          <label for="cli-cmd">程序名 <span class="req">*</span></label>
          <select v-if="allowList" id="cli-cmd" v-model="form.command" class="select-native">
            <option v-for="c in allowList" :key="c" :value="c">{{ c }}</option>
            <option v-if="form.command && !allowList.includes(form.command)" :value="form.command">{{ form.command }}（不在放行清单里）</option>
          </select>
          <template v-else>
            <input id="cli-cmd" v-model="form.command" class="input mono" list="cli-cmd-list" placeholder="例如 curl" autocomplete="off" spellcheck="false" />
            <datalist id="cli-cmd-list"><option v-for="c in customOptions" :key="c.command" :value="c.command">{{ c.version || '' }}</option></datalist>
          </template>
          <span class="hint">{{ allowList ? '部署方只放行了这几个程序（环境变量 GET_CLI_ALLOW）。' : '沙箱镜像里装了的程序都可以；镜像里没有的，改用「上传程序文件」或「在线写脚本」。' }}</span>
        </div>

        <div class="form-row">
          <div class="field"><label for="cli-base">固定参数</label><input id="cli-base" v-model="form.baseArgs" class="input mono" placeholder="每次都带上的参数，例如 --output json" /></div>
          <div class="field"><label for="cli-timeout">超时（秒）</label><input id="cli-timeout" v-model.number="form.timeout" class="input" type="number" min="5" max="300" /></div>
        </div>
        <div class="field">
          <label>登记的命令</label>
          <span class="hint">以这些前缀开头的命令按标注的风险级别执行；每条前缀标一个级别，越具体的前缀越优先。</span>
          <div v-for="(r, i) in form.rules" :key="i" class="rule">
            <input v-model="r.prefix" class="input input-sm mono" placeholder="命令前缀，例如 repo list" :aria-label="'命令前缀 ' + (i + 1)" />
            <select v-model="r.risk" class="select-native input-sm" style="width: 104px" :aria-label="'风险级别 ' + (i + 1)"><option v-for="x in RISKS" :key="x.value" :value="x.value">{{ x.label }}</option></select>
            <input v-model="r.note" class="input input-sm" placeholder="说明（可选）" :aria-label="'说明 ' + (i + 1)" />
            <button type="button" class="icon-btn sm danger" title="删除这条" @click="form.rules.splice(i, 1)"><X /></button>
          </div>
          <button type="button" class="btn btn-sm" style="align-self: flex-start" @click="form.rules.push({ prefix: '', risk: 'read', note: '' })"><Plus /> 加一条</button>
        </div>
        <div class="field" style="max-width: 360px">
          <label for="cli-default">清单以外的命令</label>
          <select id="cli-default" v-model="form.defaultRisk" class="select-native">
            <option value="">不执行</option>
            <option v-for="x in RISKS" :key="x.value" :value="x.value">按「{{ x.label }}」执行</option>
          </select>
          <span class="hint">自己写的脚本用法不多时，设成「按只读执行」就不用一条条登记。仍然受下面「允许到」的限制。</span>
        </div>
        <div class="form-row">
          <div class="field"><label for="cli-env">环境变量</label><textarea id="cli-env" v-model="form.env" class="textarea mono" placeholder="KEY=VALUE，每行一个" /></div>
          <div class="field">
            <label for="cli-senv">密钥类环境变量</label>
            <textarea id="cli-senv" v-model="form.secretEnv" class="textarea mono" :placeholder="form.secretEnvKeys.length ? '已保存：' + form.secretEnvKeys.join('、') + '。要改就重新填 KEY=VALUE' : 'KEY=VALUE，每行一个；加密保存，不回显'" />
          </div>
        </div>
      </template>

      <div class="field">
        <label>允许 AI 执行到哪一级</label>
        <div class="risk-row" role="radiogroup" aria-label="允许级别">
          <button v-for="r in RISKS" :key="r.value" class="risk" :class="{ on: form.maxRisk === r.value }" role="radio" :aria-checked="form.maxRisk === r.value" @click="form.maxRisk = r.value">
            <span class="risk-name">{{ r.label }}</span><span class="risk-desc">{{ form.preset === 'lark' ? r.desc : CUSTOM_RISK_DESC[r.value] }}</span>
          </button>
        </div>
      </div>
      <template #footer>
        <button class="btn" @click="form.open = false">取消</button>
        <button class="btn btn-primary" :disabled="form.saving" @click="save"><LoaderCircle v-if="form.saving" class="spin" />{{ form.id ? '保存' : '登记' }}</button>
      </template>
    </Modal>

    <!-- 检查结果 -->
    <Modal :open="testState.open" :title="'检查「' + (testState.tool?.name || '') + '」'" width="460px" @close="testState.open = false">
      <template v-if="testState.result">
        <div class="row" style="margin-bottom: 12px">
          <span class="tag" :class="testState.result.ok ? 'tag-green' : 'tag-red'"><Check v-if="testState.result.ok" /><X v-else />{{ testState.result.ok ? '可用' : '不可用' }}</span>
          <span v-if="testState.result.duration_ms != null" class="small muted">{{ duration(testState.result.duration_ms) }}</span>
        </div>
        <div class="kv"><span>程序</span><b>{{ testState.result.installed ? (testState.tool ? programText(testState.tool) : '') + (testState.tool?.config.source === 'system' || !testState.tool?.config.source ? ' ' + (testState.result.version || '') : '') : '没有找到' }}</b></div>
        <div v-if="testState.result.detail?.sandbox" class="kv"><span>运行环境</span><b>CLI 沙箱{{ testState.result.detail.arch ? '（' + testState.result.detail.arch + '）' : '' }}{{ testState.result.detail.runner && testState.result.version ? ' · ' + testState.result.version : '' }}</b></div>
        <div v-if="testState.result.detail?.bot_name" class="kv"><span>机器人</span><b>{{ testState.result.detail.bot_name }}</b></div>
        <div v-if="testState.result.identity" class="kv"><span>身份</span><b>{{ testState.result.identity === 'bot' ? '机器人（应用）' : testState.result.identity }}</b></div>
        <div v-if="testState.result.error" class="notice notice-danger" style="margin: 12px 0 0"><AlertTriangle /><span style="word-break: break-word">{{ testState.result.error }}</span></div>
        <p v-else class="small muted" style="margin-top: 10px">{{ testState.tool?.preset === 'lark' ? '检查只做了只读的事：确认程序可用，并用应用凭据读了一次机器人信息。' : '检查没有执行任何命令：只把程序装进沙箱，确认它可以运行。' }}</p>
      </template>
      <template #footer><button class="btn btn-primary" @click="testState.open = false">知道了</button></template>
    </Modal>

    <!-- 试运行 -->
    <Modal :open="con.open" :title="'试运行 · ' + (con.tool?.name || '')" subtitle="和 AI 调用走的是同一套规则：超过允许级别的命令会被拦下，不会执行。" width="760px" @close="con.open = false">
      <form class="con-line" @submit.prevent="run()">
        <span class="con-cmd mono">{{ con.tool?.command }}</span>
        <input v-model="con.line" class="input mono" placeholder="命令和参数，例如 im +chat-list" aria-label="命令和参数" spellcheck="false" />
        <button type="button" class="btn" :disabled="con.helping" title="看这条命令的参数说明和风险级别" @click="showHelp"><LoaderCircle v-if="con.helping" class="spin" /><CircleHelp v-else /> 帮助</button>
        <button type="submit" class="btn btn-primary" :disabled="con.running"><LoaderCircle v-if="con.running" class="spin" /><Play v-else /> 运行</button>
      </form>
      <div v-if="examples.length" class="con-eg">
        <span class="small muted">试试：</span>
        <button v-for="e in examples" :key="e.args.join(' ')" class="eg" :title="e.note" @click="con.line = e.args.join(' ')">{{ e.args.join(' ') }}</button>
      </div>

      <template v-if="con.result">
        <div v-if="con.result.blocked" class="notice notice-warn" style="margin: 12px 0 0">
          <AlertTriangle />
          <div>
            <b>没有执行。</b>{{ con.result.error }}
            <div v-if="con.result.risk === 'high-risk-write' && con.tool?.maxRisk === 'high-risk-write'" style="margin-top: 8px">
              <button class="btn btn-sm btn-danger-ghost" @click="runConfirmed">我已确认，执行</button>
            </div>
          </div>
        </div>
        <template v-else>
          <div class="con-meta">
            <span class="mono small ellipsis" style="flex: 1" :title="con.result.command">$ {{ con.result.command }}</span>
            <span v-if="con.result.risk" class="tag" :class="RISK_TAG[con.result.risk]">{{ RISK_LABEL[con.result.risk] || con.result.risk }}</span>
            <span class="tag" :class="con.result.ok ? 'tag-green' : 'tag-red'">{{ con.result.ok ? '成功' : '失败' }}<template v-if="con.result.exit_code != null && !con.result.ok"> · 退出码 {{ con.result.exit_code }}</template></span>
            <span v-if="con.result.duration_ms != null" class="small muted">{{ duration(con.result.duration_ms) }}</span>
          </div>
          <div v-if="!con.result.ok && con.result.error" class="notice notice-danger" style="margin: 8px 0 0"><AlertTriangle /><span style="word-break: break-word">{{ con.result.error }}</span></div>
          <pre v-if="output" class="code-block con-out">{{ output }}</pre>
          <div v-if="con.result.truncated" class="small muted" style="margin-top: 6px">输出太长，已截断。</div>
        </template>
      </template>
      <pre v-else-if="con.help" class="code-soft con-out">{{ con.help }}</pre>
      <template #footer><button class="btn" @click="con.open = false">关闭</button></template>
    </Modal>
  </div>
</template>

<style scoped>
.cli-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(440px, 1fr)); gap: 16px; align-items: start; }
.cli { display: flex; flex-direction: column; min-width: 0; }
.cli.off { opacity: .72; }
.cli-head { display: flex; align-items: flex-start; gap: 10px; padding: 14px 16px 10px; }
.cli-badge { width: 34px; height: 34px; border-radius: var(--radius); background: var(--primary); color: var(--on-primary); display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
.cli-badge svg { width: 17px; height: 17px; }
.status { display: inline-flex; align-items: center; gap: 5px; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); white-space: nowrap; flex-shrink: 0; }
.status.ok { color: var(--green-text); }
.status.err { color: var(--red-text); }
.cli-body { padding: 0 16px 12px; min-width: 0; }
.cli-stats { margin-top: 10px; font-size: calc(var(--fs) - 1px); color: var(--text-3); }
.cli-foot { display: flex; align-items: center; flex-wrap: wrap; gap: 6px; padding: 10px 12px; border-top: 1px solid var(--divider); }

.kind-row { display: grid; grid-template-columns: 1fr 1fr; gap: 10px; }
.kind, .risk { display: flex; flex-direction: column; gap: 4px; text-align: left; padding: 10px 12px; border-radius: var(--radius-md); border: 1.5px solid var(--border); background: var(--bg-elev); cursor: pointer; transition: border-color .15s, box-shadow .15s; }
.kind:disabled { cursor: not-allowed; opacity: .6; }
.kind.on, .risk.on { border-color: var(--primary); box-shadow: var(--ring); }
.kind:focus-visible, .risk:focus-visible { outline: none; box-shadow: var(--ring); }
.kind-name, .risk-name { font-weight: 650; display: flex; align-items: center; gap: 6px; flex-wrap: wrap; }
.kind-desc, .risk-desc { font-size: calc(var(--fs) - 1px); color: var(--text-3); line-height: 1.5; }
.risk-row { display: grid; grid-template-columns: repeat(3, 1fr); gap: 10px; }
.rule { display: grid; grid-template-columns: 1.3fr auto 1fr auto; gap: 6px; align-items: center; }
.label-row { display: flex; align-items: center; justify-content: space-between; gap: 8px; }
.label-row .runner { width: auto; min-width: 110px; }
.script { min-height: 240px; font-size: calc(var(--fs) - 1px); line-height: 1.55; tab-size: 4; white-space: pre; overflow: auto; }
.upload-row { display: flex; align-items: center; gap: 10px; min-height: 32px; min-width: 0; }
.kv { display: flex; gap: 12px; padding: 5px 0; font-size: var(--fs); }
.kv span { width: 64px; color: var(--text-3); flex-shrink: 0; }
.kv b { font-weight: 600; word-break: break-all; }

.con-line { display: flex; align-items: center; gap: 8px; }
.con-cmd { color: var(--text-3); flex-shrink: 0; }
.con-eg { display: flex; flex-wrap: wrap; align-items: center; gap: 6px; margin-top: 10px; }
.eg { border: 1px solid var(--border); background: var(--bg-muted); color: var(--text-2); border-radius: var(--radius-pill); padding: 2px 10px; font-family: var(--mono); font-size: calc(var(--fs) - 1.5px); cursor: pointer; }
.eg:hover { border-color: var(--border-strong); color: var(--text); }
.con-meta { display: flex; align-items: center; gap: 8px; margin-top: 14px; }
.con-out { margin: 8px 0 0; max-height: 46vh; white-space: pre-wrap; }
@media (max-width: 760px) {
  .cli-grid, .kind-row, .risk-row { grid-template-columns: 1fr; }
}
</style>
