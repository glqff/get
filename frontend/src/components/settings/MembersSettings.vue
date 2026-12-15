<script setup lang="ts">
/**
 * 成员管理 + 角色权限（按权限点分组勾选）。系统内置角色也能改、能删：只影响当前空间（其他空间不变），可以恢复默认；
 * 所有者角色不能删，只能由所有者改名称和说明。
 */
import { computed, onMounted, reactive, ref } from 'vue'
import { AlertTriangle, Braces, Eye, LoaderCircle, Pencil, Plus, RefreshCw, RotateCcw, Search, Trash2, UserPlus } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import { settingsApi, type HiddenRole, type Member, type PermPoint, type Role, type UserBrief } from '@/api/settings'
import Modal from '@/components/ui/Modal.vue'
import Select from '@/components/ui/Select.vue'
import SearchInput from '@/components/ui/SearchInput.vue'
import JsonEditor from '@/components/ui/JsonEditor.vue'
import UserAvatar from '@/components/ui/UserAvatar.vue'
import Empty from '@/components/ui/Empty.vue'
import { confirm, toast } from '@/components/ui/toast'
import { fmtTime, markWords, matchWords } from '@/utils/format'

const auth = useAuth()
const canManage = computed(() => auth.can('member:manage'))
/** 所有者角色只有所有者（或平台系统管理员）能改 */
const canEditOwner = computed(() => auth.roleCode === 'owner' || auth.isSystemAdmin)

const loading = ref(true)
const failed = ref(false)
const members = ref<Member[]>([])
const roles = ref<Role[]>([])
const hiddenRoles = ref<HiddenRole[]>([])
const perms = ref<PermPoint[]>([])

const normRoles = (r: Role[] | null | undefined) => (r || []).map((x) => ({ ...x, permissions: Array.isArray(x.permissions) ? x.permissions : [] }))
async function reloadRoles() {
  try {
    const [r, h] = await Promise.all([settingsApi.roles(), settingsApi.hiddenRoles()])
    roles.value = normRoles(r)
    hiddenRoles.value = h || []
  } catch { /* 已提示 */ }
}

const roleOptions = computed(() => roles.value.map((r) => ({ label: r.name, value: r.code, sub: r.code + (r.isSystem ? ' · 系统角色' : ' · 自定义') })))
const roleName = (code: string) => roles.value.find((r) => r.code === code)?.name || code
const memberCount = (code: string) => members.value.filter((m) => m.roleCode === code).length

async function load() {
  loading.value = true
  failed.value = false
  try {
    const [m, r, p, h] = await Promise.all([settingsApi.members(), settingsApi.roles(), settingsApi.perms(), settingsApi.hiddenRoles().catch(() => [] as HiddenRole[])])
    members.value = m || []
    roles.value = normRoles(r)
    perms.value = p || []
    hiddenRoles.value = h || []
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

async function reloadMembers() {
  try { members.value = (await settingsApi.members()) || [] } catch { /* 已提示 */ }
}

// ---------------- 成员搜索 ----------------
/** 成员模糊搜索：姓名、账号、邮箱、角色、数据属性 */
const mq = ref('')
function memberText(m: Member): string {
  const attrs = Object.entries(m.attrs || {}).map(([k, v]) => k + ' ' + (typeof v === 'string' ? v : JSON.stringify(v))).join(' ')
  return [m.displayName, m.username, m.email, roleName(m.roleCode), attrs].filter(Boolean).join(' ')
}
const shownMembers = computed(() => (mq.value.trim() ? members.value.filter((m) => matchWords(memberText(m), mq.value)) : members.value))

// ---------------- 成员：改角色 / 移除 ----------------
const busyMember = ref<number | null>(null)

async function changeRole(m: Member, code: string) {
  if (!code || code === m.roleCode) return
  busyMember.value = m.id
  try {
    await settingsApi.updateMember(m.id, { roleCode: code })
    m.roleCode = code
    toast.success(`已将 ${m.displayName} 设为「${roleName(code)}」`)
    if (m.userId === auth.user?.id) await auth.loadPerms()
  } catch {
    await reloadMembers()
  } finally {
    busyMember.value = null
  }
}

async function removeMember(m: Member) {
  const self = m.userId === auth.user?.id
  const ok = await confirm({
    title: self ? '退出空间' : '移除成员',
    message: self ? '退出后你将无法再访问这个空间的数据。' : `确定把 ${m.displayName}（@${m.username}）移出当前空间吗？`,
    danger: true,
    okText: self ? '退出' : '移除',
  })
  if (!ok) return
  try {
    await settingsApi.removeMember(m.id)
    toast.success(self ? '已退出空间' : '已移除')
    if (self) await auth.leaveCurrentSpace()
    else await reloadMembers()
  } catch {
    /* 错误已提示 */
  }
}

// ---------------- 成员：数据属性 attrs ----------------
const attrsOpen = ref(false)
const attrsMember = ref<Member | null>(null)
const attrsText = ref('')
const attrsSaving = ref(false)

function attrEntries(m: Member): [string, any][] {
  return m.attrs && typeof m.attrs === 'object' ? Object.entries(m.attrs) : []
}
function showAttr(v: any) {
  const s = typeof v === 'object' ? JSON.stringify(v) : String(v)
  return s.length > 18 ? s.slice(0, 18) + '…' : s
}
function openAttrs(m: Member) {
  attrsMember.value = m
  attrsText.value = attrEntries(m).length ? JSON.stringify(m.attrs, null, 2) : ''
  attrsOpen.value = true
}
async function saveAttrs() {
  if (!attrsMember.value) return
  let attrs: Record<string, any> = {}
  const text = attrsText.value.trim()
  if (text) {
    try {
      attrs = JSON.parse(text)
    } catch {
      return toast.warning('数据属性不是合法的 JSON')
    }
    if (!attrs || typeof attrs !== 'object' || Array.isArray(attrs)) return toast.warning('数据属性必须是一个 JSON 对象，例如 {"seller_id":"10023"}')
  }
  attrsSaving.value = true
  try {
    await settingsApi.updateMember(attrsMember.value.id, { attrs })
    toast.success('数据属性已保存')
    attrsOpen.value = false
    await reloadMembers()
  } catch {
    /* 错误已提示 */
  } finally {
    attrsSaving.value = false
  }
}

// ---------------- 添加成员 ----------------
const addOpen = ref(false)
const userQuery = ref('')
const userResults = ref<UserBrief[]>([])
const searching = ref(false)
const picked = ref<UserBrief | null>(null)
const addRole = ref('member')
const adding = ref(false)
const isMember = (u: UserBrief) => members.value.some((m) => m.userId === u.id)

async function searchUsers(q: string) {
  searching.value = true
  try {
    userResults.value = (await settingsApi.searchUsers(q.trim())) || []
  } catch {
    userResults.value = []
  } finally {
    searching.value = false
  }
}
function openAdd() {
  userQuery.value = ''
  picked.value = null
  // 默认给「成员」；成员角色在本空间删掉了就给「访客」，再不行给第一个不是所有者的角色
  const has = (c: string) => roles.value.some((r) => r.code === c)
  addRole.value = has('member') ? 'member' : has('guest') ? 'guest' : roles.value.find((r) => r.code !== 'owner')?.code || roles.value[0]?.code || ''
  addOpen.value = true
  searchUsers('')
}
async function addMember() {
  if (!picked.value) return toast.warning('请先选择要添加的用户')
  if (!addRole.value) return toast.warning('请选择角色')
  adding.value = true
  try {
    await settingsApi.addMember({ userId: picked.value.id, roleCode: addRole.value })
    toast.success(`已添加 ${picked.value.displayName}`)
    addOpen.value = false
    await Promise.all([reloadMembers(), auth.loadSpaces()])
  } catch {
    /* 错误已提示 */
  } finally {
    adding.value = false
  }
}

// ---------------- 角色 ----------------
const roleOpen = ref(false)
const roleReadonly = ref(false)
const roleSaving = ref(false)
/** 正在编辑的是系统内置角色（改动只影响当前空间） */
const roleSys = ref(false)
const roleForm = reactive({ id: null as number | null, code: '', name: '', description: '', permissions: [] as string[] })
/** 所有者角色：始终拥有全部权限，只能改名称和说明 */
const roleIsOwner = computed(() => !!roleForm.id && roleForm.code === 'owner')
const permsLocked = computed(() => roleReadonly.value || roleIsOwner.value)
const roleSubtitle = computed(() => {
  if (roleReadonly.value) return roleForm.code === 'owner' && canManage.value ? '所有者角色只有空间所有者能修改。' : '需要「成员管理」权限才能修改角色。'
  if (roleIsOwner.value) return '所有者始终拥有全部权限，这里只能改名称和说明；改动只在当前空间生效。'
  if (roleSys.value) return '系统内置角色：改动只在当前空间生效，其他空间不受影响；随时可以恢复默认。'
  return '按权限点组合出适合团队分工的角色。'
})

const permGroups = computed(() => {
  const groups: { name: string; items: PermPoint[] }[] = []
  perms.value.forEach((p) => {
    let g = groups.find((x) => x.name === p.group)
    if (!g) {
      g = { name: p.group, items: [] }
      groups.push(g)
    }
    g.items.push(p)
  })
  return groups
})

function openRole(r: Role | null, readonly = false) {
  roleReadonly.value = readonly
  roleSys.value = !!r?.isSystem
  roleForm.id = r?.id ?? null
  roleForm.code = r?.code || ''
  roleForm.name = r?.name || ''
  roleForm.description = r?.description || ''
  roleForm.permissions = r ? [...r.permissions] : []
  roleOpen.value = true
}
function togglePerm(key: string) {
  if (permsLocked.value) return
  const i = roleForm.permissions.indexOf(key)
  if (i >= 0) roleForm.permissions.splice(i, 1)
  else roleForm.permissions.push(key)
}
const groupAll = (items: PermPoint[]) => items.every((p) => roleForm.permissions.includes(p.key))
const groupSome = (items: PermPoint[]) => items.some((p) => roleForm.permissions.includes(p.key))
function toggleGroup(items: PermPoint[]) {
  if (permsLocked.value) return
  if (groupAll(items)) roleForm.permissions = roleForm.permissions.filter((k) => !items.some((p) => p.key === k))
  else items.forEach((p) => { if (!roleForm.permissions.includes(p.key)) roleForm.permissions.push(p.key) })
}
async function saveRole() {
  const code = roleForm.code.trim()
  if (!roleForm.id && !/^[a-z][a-z0-9_-]{1,62}$/.test(code)) return toast.warning('角色标识须以小写字母开头，只能包含小写字母、数字、下划线和短横线')
  if (!roleForm.name.trim()) return toast.warning('请填写角色名称')
  if (!roleIsOwner.value && !roleForm.permissions.length) return toast.warning('至少勾选一个权限点')
  roleSaving.value = true
  try {
    const body = { code, name: roleForm.name.trim(), description: roleForm.description.trim(), permissions: [...roleForm.permissions] }
    if (roleForm.id) await settingsApi.updateRole(roleForm.id, body)
    else await settingsApi.createRole(body)
    toast.success(roleSys.value ? '角色已保存（只影响当前空间）' : '角色已保存')
    roleOpen.value = false
    await reloadRoles()
    await auth.loadPerms()
  } catch {
    /* 错误已提示 */
  } finally {
    roleSaving.value = false
  }
}
async function removeRole(r: Role) {
  if (r.code === 'owner') return toast.warning('所有者角色不能删除：空间至少要有一位所有者')
  const used = memberCount(r.code)
  if (used > 0) return toast.warning(`还有 ${used} 位成员在使用角色「${r.name}」，请先调整他们的角色`)
  const message = r.isSystem
    ? `删除后，当前空间不再显示「${r.name}」，也不能再把成员设为这个角色；其他空间不受影响，之后可以在本页恢复。`
      + (r.code === 'guest' ? '飞书等消息通道里的提问仍按系统默认的访客权限处理。' : '')
    : `确定删除自定义角色「${r.name}」吗？`
  const ok = await confirm({ title: '删除角色', message, danger: true, okText: '删除' })
  if (!ok) return
  try {
    await settingsApi.deleteRole(r.id)
    toast.success(r.isSystem ? `已在当前空间删除「${r.name}」` : '角色已删除')
    await reloadRoles()
  } catch {
    /* 错误已提示 */
  }
}
/** 改过的系统角色恢复成系统默认 */
async function resetRole(r: Role) {
  const ok = await confirm({
    title: '恢复默认',
    message: `把「${r.name}」恢复成系统默认的名称、说明和权限点吗？当前空间里对它的修改会丢掉，用这个角色的成员权限会跟着变。`,
    okText: '恢复默认',
  })
  if (!ok) return
  try {
    await settingsApi.resetRole(r.code)
    toast.success('已恢复默认')
    await reloadRoles()
    await auth.loadPerms()
  } catch {
    /* 错误已提示 */
  }
}
/** 在当前空间删掉的系统角色恢复回来（系统默认的权限） */
async function restoreRole(h: HiddenRole) {
  try {
    await settingsApi.resetRole(h.code)
    toast.success(`已恢复「${h.name}」`)
    await reloadRoles()
  } catch {
    /* 错误已提示 */
  }
}

onMounted(load)
</script>

<template>
  <div class="members">
    <div v-if="!canManage" class="notice notice-info">当前角色没有「成员与角色管理」权限，以下内容只读。</div>

    <div v-if="loading" class="card card-pad">
      <div v-for="i in 4" :key="i" class="skeleton" style="height: 34px; margin-bottom: 10px" />
    </div>
    <div v-else-if="failed" class="card">
      <div class="empty">
        <div class="empty-icon"><AlertTriangle /></div>
        <div class="empty-title">成员信息加载失败</div>
        <button class="btn btn-sm" style="margin-top: 8px" @click="load"><RefreshCw /> 重试</button>
      </div>
    </div>

    <template v-else>
      <!-- 成员 -->
      <section>
        <div class="sec-head">
          <div>
            <div class="section-title">成员 <span class="tag tag-round">{{ members.length }}</span></div>
            <div class="section-sub">数据属性供「数据过滤 Harness」的行级过滤模板引用，例如 <span class="code-inline" v-pre>{{user.attrs.seller_id}}</span>。</div>
          </div>
          <div class="sec-tools">
            <span v-if="mq.trim()" class="small muted nowrap" aria-live="polite">匹配 {{ shownMembers.length }} / {{ members.length }} 位</span>
            <SearchInput v-model="mq" placeholder="搜索成员：姓名、账号、邮箱、角色" width="260px" />
            <button v-if="canManage" class="btn btn-primary btn-sm" @click="openAdd"><UserPlus /> 添加成员</button>
          </div>
        </div>
        <div class="table-wrap">
          <table class="table">
            <thead>
              <tr><th>成员</th><th>邮箱</th><th>角色</th><th>数据属性</th><th>加入时间</th><th class="actions">操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="m in shownMembers" :key="m.id">
                <td><UserAvatar :name="m.displayName" :avatar="m.avatar" :size="28" show-name :sub="'@' + m.username" /></td>
                <td class="muted"><template v-for="(s, i) in markWords(m.email, mq)" :key="i"><mark v-if="s.hit">{{ s.text }}</mark><template v-else>{{ s.text }}</template></template></td>
                <td>
                  <div v-if="canManage" style="width: 150px">
                    <Select :model-value="m.roleCode" :options="roleOptions" size="sm" :disabled="busyMember === m.id" @update:model-value="changeRole(m, $event)" />
                  </div>
                  <span v-else class="tag">{{ roleName(m.roleCode) }}</span>
                </td>
                <td>
                  <div class="row wrap" style="gap: 4px">
                    <span v-for="[k, v] in attrEntries(m).slice(0, 2)" :key="k" class="code-inline" :title="k + ' = ' + JSON.stringify(v)">{{ k }}={{ showAttr(v) }}</span>
                    <span v-if="attrEntries(m).length > 2" class="tiny muted">+{{ attrEntries(m).length - 2 }}</span>
                    <span v-if="!attrEntries(m).length" class="faint">—</span>
                    <button v-if="canManage" class="icon-btn sm" title="编辑数据属性" @click="openAttrs(m)"><Braces /></button>
                  </div>
                </td>
                <td class="muted nowrap">{{ fmtTime(m.joinedAt) }}</td>
                <td class="actions">
                  <button v-if="canManage || m.userId === auth.user?.id" class="icon-btn danger" :title="m.userId === auth.user?.id ? '退出空间' : '移除成员'" @click="removeMember(m)"><Trash2 /></button>
                </td>
              </tr>
              <tr v-if="members.length && !shownMembers.length">
                <td colspan="6">
                  <Empty :icon="Search" title="没有匹配的成员" :description="`姓名、账号、邮箱、角色和数据属性里都没有「${mq.trim()}」。`">
                    <button class="btn" @click="mq = ''">清空搜索</button>
                  </Empty>
                </td>
              </tr>
              <tr v-if="!members.length"><td colspan="6"><Empty title="还没有成员" /></td></tr>
            </tbody>
          </table>
        </div>
      </section>

      <!-- 角色权限 -->
      <section>
        <div class="sec-head">
          <div>
            <div class="section-title">角色权限</div>
            <div class="section-sub">系统内置 owner / admin / member / guest 四个角色，可以在当前空间里修改或删除（只影响当前空间，可恢复默认；所有者角色不能删）；也可以按权限点组合出自定义角色。</div>
          </div>
          <button v-if="canManage" class="btn btn-sm" @click="openRole(null)"><Plus /> 新建角色</button>
        </div>
        <div class="table-wrap">
          <table class="table">
            <thead>
              <tr><th>角色</th><th>说明</th><th>权限点</th><th>成员数</th><th>类型</th><th class="actions">操作</th></tr>
            </thead>
            <tbody>
              <tr v-for="r in roles" :key="r.id">
                <td>
                  <div class="cell-main">{{ r.name }}</div>
                  <div class="cell-sub">{{ r.code }}</div>
                </td>
                <td class="muted" style="max-width: 360px">{{ r.description || '—' }}</td>
                <td class="nowrap">{{ r.permissions.length }}<span class="muted"> / {{ perms.length }}</span></td>
                <td>{{ memberCount(r.code) }}</td>
                <td>
                  <span class="tag" :class="r.isSystem ? (r.customized ? 'tag-orange' : '') : 'tag-blue'" :title="r.customized ? '在当前空间里改过，其他空间仍是系统默认' : undefined">
                    {{ r.isSystem ? (r.customized ? '系统内置 · 已修改' : '系统内置') : '自定义' }}
                  </span>
                </td>
                <td class="actions">
                  <template v-if="canManage">
                    <button v-if="r.code !== 'owner' || canEditOwner" class="icon-btn" :title="r.code === 'owner' ? '编辑名称和说明' : '编辑角色'" :aria-label="`编辑角色「${r.name}」`" @click="openRole(r)"><Pencil /></button>
                    <button v-else class="icon-btn" title="查看权限（所有者角色只有所有者能改）" :aria-label="`查看角色「${r.name}」`" @click="openRole(r, true)"><Eye /></button>
                    <button v-if="r.customized && (r.code !== 'owner' || canEditOwner)" class="icon-btn" title="恢复默认" :aria-label="`把角色「${r.name}」恢复默认`" @click="resetRole(r)"><RotateCcw /></button>
                    <button
                      class="icon-btn danger" :disabled="r.code === 'owner'" :title="r.code === 'owner' ? '所有者角色不能删除' : '删除角色'"
                      :aria-label="`删除角色「${r.name}」`" @click="removeRole(r)"
                    ><Trash2 /></button>
                  </template>
                  <button v-else class="icon-btn" title="查看权限" :aria-label="`查看角色「${r.name}」`" @click="openRole(r, true)"><Eye /></button>
                </td>
              </tr>
            </tbody>
          </table>
        </div>
        <div v-if="hiddenRoles.length" class="hidden-roles small muted">
          <span>已在当前空间删除的系统角色：</span>
          <span v-for="h in hiddenRoles" :key="h.code" class="hidden-role">
            {{ h.name }}<span class="mono faint">（{{ h.code }}）</span>
            <button v-if="canManage" class="link-btn" :aria-label="`恢复系统角色「${h.name}」`" @click="restoreRole(h)"><RotateCcw /> 恢复</button>
          </span>
        </div>
      </section>
    </template>

    <!-- 添加成员 -->
    <Modal :open="addOpen" title="添加成员" subtitle="只能添加已经注册的用户；对方登录后即可在空间列表里看到这个空间。" width="520px" @close="addOpen = false">
      <div class="field">
        <label>搜索用户</label>
        <SearchInput v-model="userQuery" placeholder="用户名 / 显示名 / 邮箱" width="100%" @search="searchUsers" />
      </div>
      <div class="user-list" role="listbox" aria-label="用户搜索结果">
        <div v-if="searching" class="small muted" style="padding: 14px; text-align: center"><LoaderCircle class="spin" style="width: 14px; height: 14px; vertical-align: -2px" /> 搜索中…</div>
        <template v-else>
          <button
            v-for="u in userResults" :key="u.id" type="button" class="user-item" role="option"
            :class="{ on: picked?.id === u.id }" :aria-selected="picked?.id === u.id" :disabled="isMember(u)" @click="picked = u"
          >
            <UserAvatar :name="u.displayName" :avatar="u.avatar" :size="26" show-name :sub="u.email" />
            <span class="spacer" />
            <span v-if="isMember(u)" class="tag">已是成员</span>
            <span v-else class="tiny muted">@{{ u.username }}</span>
          </button>
          <div v-if="!userResults.length" class="small muted" style="padding: 14px; text-align: center">没有找到匹配的用户</div>
        </template>
      </div>
      <div class="field" style="margin: 14px 0 0">
        <label>角色</label>
        <Select v-model="addRole" :options="roleOptions" />
      </div>
      <template #footer>
        <button class="btn" @click="addOpen = false">取消</button>
        <button class="btn btn-primary" :disabled="adding || !picked" @click="addMember"><LoaderCircle v-if="adding" class="spin" /> 添加</button>
      </template>
    </Modal>

    <!-- 数据属性 -->
    <Modal :open="attrsOpen" :title="'数据属性 · ' + (attrsMember?.displayName || '')" subtitle="一个 JSON 对象，描述这位成员的数据范围。" width="520px" @close="attrsOpen = false">
      <div class="notice notice-info">
        例如 <span class="code-inline">{"seller_id":"10023"}</span>。在「数据过滤 Harness」里新建行级过滤规则时，把取值写成
        <span class="code-inline" v-pre>{{user.attrs.seller_id}}</span>，这位成员问数时就只能看到自己商家的数据。
      </div>
      <div class="field" style="margin-bottom: 0">
        <label>attrs（JSON）</label>
        <JsonEditor v-model="attrsText" :rows="8" placeholder='{"seller_id": "10023"}' />
      </div>
      <template #footer>
        <button class="btn" @click="attrsOpen = false">取消</button>
        <button class="btn btn-primary" :disabled="attrsSaving" @click="saveAttrs"><LoaderCircle v-if="attrsSaving" class="spin" /> 保存</button>
      </template>
    </Modal>

    <!-- 角色编辑 / 查看 -->
    <Modal
      :open="roleOpen" :title="roleReadonly ? '查看角色 · ' + roleForm.name : roleForm.id ? '编辑角色 · ' + roleForm.name : '新建角色'"
      :subtitle="roleSubtitle" width="760px" @close="roleOpen = false"
    >
      <div class="form-row">
        <div class="field">
          <label for="role-code">角色标识 <span class="req">*</span></label>
          <input id="role-code" v-model="roleForm.code" class="input mono" placeholder="例如：analyst" :disabled="roleReadonly || !!roleForm.id" />
        </div>
        <div class="field">
          <label for="role-name">角色名称 <span class="req">*</span></label>
          <input id="role-name" v-model="roleForm.name" class="input" placeholder="例如：数据分析师" maxlength="64" :disabled="roleReadonly" />
        </div>
      </div>
      <div class="field">
        <label for="role-desc">说明</label>
        <input id="role-desc" v-model="roleForm.description" class="input" placeholder="这个角色能做什么" maxlength="256" :disabled="roleReadonly" />
      </div>
      <div class="label" style="margin-bottom: 8px">权限点 <span class="muted" style="font-weight: 400">已选 {{ roleForm.permissions.length }} / {{ perms.length }}</span></div>
      <div class="perm-groups">
        <fieldset v-for="g in permGroups" :key="g.name" class="perm-group">
          <legend>
            <label class="check">
              <input type="checkbox" :checked="groupAll(g.items)" :indeterminate.prop="!groupAll(g.items) && groupSome(g.items)" :disabled="permsLocked" @change="toggleGroup(g.items)" />
              <span>{{ g.name }}</span>
            </label>
          </legend>
          <label v-for="p in g.items" :key="p.key" class="check perm">
            <input type="checkbox" :checked="roleForm.permissions.includes(p.key)" :disabled="permsLocked" @change="togglePerm(p.key)" />
            <span>{{ p.label }}</span>
            <span class="tiny faint mono">{{ p.key }}</span>
          </label>
        </fieldset>
      </div>
      <template #footer>
        <button class="btn" @click="roleOpen = false">{{ roleReadonly ? '关闭' : '取消' }}</button>
        <button v-if="!roleReadonly" class="btn btn-primary" :disabled="roleSaving" @click="saveRole"><LoaderCircle v-if="roleSaving" class="spin" /> 保存</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.members { display: flex; flex-direction: column; gap: 22px; }
.sec-head { display: flex; align-items: flex-end; justify-content: space-between; gap: 12px; margin-bottom: 10px; }
.sec-tools { display: flex; align-items: center; gap: 8px; flex-shrink: 0; }
mark { background: var(--yellow-soft, #fff3bf); color: inherit; border-radius: 2px; padding: 0 1px; }
.user-list { border: 1px solid var(--border); border-radius: var(--radius-md); max-height: 240px; overflow: auto; padding: 4px; }
.user-item { display: flex; align-items: center; gap: 8px; width: 100%; padding: 7px 9px; border: none; background: transparent; border-radius: var(--radius-sm); cursor: pointer; text-align: left; }
.user-item:hover:not(:disabled) { background: var(--bg-hover); }
.user-item.on { background: var(--primary-soft); }
.user-item:disabled { opacity: .55; cursor: not-allowed; }
.user-item:focus-visible { outline: none; box-shadow: var(--ring); }
.perm-groups { display: grid; grid-template-columns: 1fr 1fr; gap: 12px; }
.perm-group { border: 1px solid var(--border); border-radius: var(--radius-md); padding: 8px 12px 10px; margin: 0; min-width: 0; display: flex; flex-direction: column; gap: 6px; }
.perm-group legend { padding: 0 6px; margin-left: -6px; font-weight: 600; font-size: calc(var(--fs) - 0.5px); }
.perm { gap: 7px; }
.hidden-roles { margin-top: 8px; display: flex; flex-wrap: wrap; align-items: center; gap: 6px 14px; }
.hidden-role { display: inline-flex; align-items: center; gap: 6px; }
@media (max-width: 760px) {
  .perm-groups { grid-template-columns: 1fr; }
}
</style>
