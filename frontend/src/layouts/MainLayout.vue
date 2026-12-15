<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  Home, MessagesSquare, Star, LayoutDashboard, Gauge, PlugZap, Database, ScanSearch, Sparkles, ShieldCheck, ClipboardCheck,
  Tags, RefreshCcw, Radio, FileText, LineChart, Settings, PanelLeftClose, PanelLeftOpen, Moon, Sun, Palette, ChevronsUpDown, Check, Plus, LogOut, Lock,
  ArrowUpRight, ChevronDown, ChevronLeft, Compass, KeyRound, Eye, EyeOff, LoaderCircle,
} from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import { prefs, resolvedTheme, sidebarCollapsed, toggleTheme } from '@/stores/ui'
import Popover from '@/components/ui/Popover.vue'
import Modal from '@/components/ui/Modal.vue'
import UserAvatar from '@/components/ui/UserAvatar.vue'
import BrandMark from '@/components/ui/BrandMark.vue'
import ThemeSettings from '@/components/settings/ThemeSettings.vue'
import { http } from '@/api/http'
import { toast } from '@/components/ui/toast'

const auth = useAuth()
const route = useRoute()
const router = useRouter()

/** 菜单。desc 是一句话说明，只在上下导航的下拉里显示 */
const nav = [
  {
    group: '问数',
    items: [
      { to: '/home', label: '首页', desc: '提问入口、最近会话和报表', icon: Home, perm: '' },
      { to: '/chat', label: '智能问数', desc: '一句话提问，取数、出图', icon: MessagesSquare, perm: 'chat:use' },
      { to: '/favorites', label: '收藏夹', desc: '收藏的图表、明细和 SQL', icon: Star, perm: 'favorite:use' },
      { to: '/reports', label: '我的报表', desc: '把收藏的内容拼成报表', icon: LayoutDashboard, perm: 'favorite:use' },
      { to: '/report-plaza', label: '报表广场', desc: '大家发布的报表，按关键词搜索', icon: Compass, perm: 'favorite:use' },
    ],
  },
  {
    group: '指标与数据',
    items: [
      { to: '/metrics', label: '指标管理', desc: '登记口径，或让 AI 自动登记', icon: Gauge, perm: 'metric:view' },
      { to: '/mcp', label: '数据源 · MCP', desc: '接入数据库、MCP 和命令行工具', icon: PlugZap, perm: 'datasource:view' },
    ],
  },
  {
    group: '知识',
    items: [
      { to: '/memory', label: '记忆库', desc: '业务知识和用户偏好', icon: Database, perm: 'memory:view' },
      { to: '/vector-search', label: '向量库查询', desc: '看一句话会命中哪些知识', icon: ScanSearch, perm: 'memory:view' },
      { to: '/skills', label: 'Skills', desc: '分析方法的操作手册', icon: Sparkles, perm: 'skill:view' },
      { to: '/harness', label: '数据过滤 Harness', desc: '行级权限、时间范围、敏感字段', icon: ShieldCheck, perm: 'harness:view' },
    ],
  },
  {
    group: '评测',
    items: [
      { to: '/evals', label: '问数评测', desc: '给问数结果打分', icon: ClipboardCheck, perm: 'eval:view' },
      { to: '/annotations', label: '人工打标', desc: '复核评测、打分、写修正', icon: Tags, perm: 'eval:view' },
      { to: '/rsi', label: 'RSI 自迭代', desc: '记忆库按评测结果自我改进', icon: RefreshCcw, perm: 'eval:view' },
    ],
  },
  {
    group: '运营',
    items: [
      { to: '/channels', label: '消息通道', desc: '在群里问数、推送报表', icon: Radio, perm: 'channel:view' },
      { to: '/files', label: '文件中心', desc: '上传的和问数产生的文件', icon: FileText, perm: 'file:view' },
      { to: '/usage', label: '用量', desc: '模型调用与花费', icon: LineChart, perm: 'usage:view' },
    ],
  },
]

function isActive(to: string) {
  return route.path === to || route.path.startsWith(to + '/')
}
/** 没有权限的菜单项照样显示，只是变淡 */
function noPerm(perm: string) {
  return auth.ready && !!perm && !auth.can(perm)
}
/** 当前页面所在的分组 */
const activeGroup = computed(() => nav.find((g) => g.items.some((it) => isActive(it.to)))?.group || '')

// ---------------- 布局：左右导航（菜单在左边的侧栏）/ 上下导航（菜单在顶栏），在主题设置里选 ----------------
const top = computed(() => prefs.layout === 'top')

// ================================ 左右导航 ================================
// ---------------- 侧栏的收起 / 展开 ----------------
// 宽屏：收起 = 收缩成只剩图标的一条（rail）；窄屏（手机）侧栏是浮层：收起 = 整个藏起来
const WIDE = window.matchMedia('(min-width: 761px)')
const wide = ref(WIDE.matches)
const onWide = (e: MediaQueryListEvent) => { wide.value = e.matches }
const rail = computed(() => !top.value && sidebarCollapsed.value && wide.value)
function toggleSidebar() {
  sidebarCollapsed.value = !sidebarCollapsed.value
}
// 图标栏里没有文字：鼠标停在图标上（或键盘聚焦）时，在右边浮出名字
const sideEl = ref<HTMLElement | null>(null)
const tip = reactive({ text: '', x: 0, y: 0, on: false })
function showTip(e: Event, text?: string | null, gap = 8) {
  if (!rail.value || !text) return
  const r = (e.currentTarget as HTMLElement).getBoundingClientRect()
  const s = sideEl.value?.getBoundingClientRect()
  tip.text = text
  tip.x = (s ? s.right : r.right) + gap
  tip.y = r.top + r.height / 2
  tip.on = true
}
function hideTip() {
  tip.on = false
}

// ---------------- 侧栏菜单：分组折叠 + 会滑动的选中高亮 ----------------
const NAV_KEY = 'get.nav.closed'
function loadClosed(): string[] {
  try {
    const v = JSON.parse(localStorage.getItem(NAV_KEY) || '[]')
    return Array.isArray(v) ? v.filter((x) => typeof x === 'string') : []
  } catch {
    return []
  }
}
const closed = ref<string[]>(loadClosed())
/** 这个分组现在是不是收着。图标栏里看不到分组标题、没法再点开，所以一律按展开显示（记下来的收起状态不动） */
const isClosed = (g: string) => !rail.value && closed.value.includes(g)
function saveClosed(list: string[]) {
  closed.value = list
  localStorage.setItem(NAV_KEY, JSON.stringify(list))
}

const navInner = ref<HTMLElement | null>(null)
/** 选中高亮（一块药丸）的位置；anim 为 false 时直接到位，不做滑动 */
const glide = reactive({ y: 0, h: 0, on: false, anim: false })
function placeGlide() {
  const box = navInner.value
  const el = box?.querySelector<HTMLElement>('.nav-item.active')
  if (!box || !el || isClosed(activeGroup.value)) {
    glide.on = false
    return
  }
  const a = el.getBoundingClientRect()
  const b = box.getBoundingClientRect()
  glide.y = Math.round((a.top - b.top) * 10) / 10
  glide.h = a.height
  glide.on = true
}
let animTimer = 0
/** 位置是被动变化的（分组展开 / 收起、字号变化）：这段时间高亮跟着走，不做滑动 */
function followFor(ms: number) {
  glide.anim = false
  clearTimeout(animTimer)
  animTimer = window.setTimeout(() => { glide.anim = true }, ms)
}
/** 窗口矮、菜单要滚动时：把当前项滚进可见范围，免得选中的那一项藏在下面看不到 */
function revealActive(smooth = true) {
  const box = navInner.value?.parentElement
  const el = navInner.value?.querySelector<HTMLElement>('.nav-item.active')
  if (!box || !el || isClosed(activeGroup.value)) return
  const a = el.getBoundingClientRect()
  const b = box.getBoundingClientRect()
  const pad = 8
  let delta = 0
  if (a.top < b.top + pad) {
    // 要往上滚的时候，当前项如果是分组里的第一项，把分组标题也一起露出来
    const head = el.previousElementSibling ? el : el.closest<HTMLElement>('.nav-group') || el
    delta = head.getBoundingClientRect().top - (b.top + pad)
  } else if (a.bottom > b.bottom - pad) {
    delta = a.bottom - (b.bottom - pad)
  }
  if (!delta) return
  const calm = window.matchMedia('(prefers-reduced-motion: reduce)').matches
  box.scrollBy({ top: delta, behavior: smooth && !calm ? 'smooth' : 'auto' })
}
let revealTimer = 0
function toggleGroup(g: string) {
  followFor(300)
  saveClosed(closed.value.includes(g) ? closed.value.filter((x) => x !== g) : [...closed.value, g])
  nextTick(placeGlide)
}
// 导航栏收起 / 展开时菜单项的位置跟着变：这段时间高亮直接跟到位，不做滑动
watch(rail, () => {
  hideTip()
  followFor(320)
  nextTick(placeGlide)
  // 展开后分组标题回来了、菜单变高：动画走完再确认一次当前项看得见
  clearTimeout(revealTimer)
  revealTimer = window.setTimeout(() => revealActive(), 340)
})
// 进到某个分组里的页面时，这个分组如果收着就自动展开，保证能看到自己在哪
watch(activeGroup, (g) => {
  if (g && closed.value.includes(g)) {
    followFor(300)
    saveClosed(closed.value.filter((x) => x !== g))
    // 展开的动画走完、菜单高度定下来之后，再确认一次当前项看得见
    clearTimeout(revealTimer)
    revealTimer = window.setTimeout(() => revealActive(), 320)
  }
}, { immediate: true })
// 菜单尺寸变化（分组展开 / 收起的过程、换字号、权限加载完）时，让高亮跟到新位置。
// 切换布局时侧栏会重新挂载，所以跟着元素走，而不是只在 onMounted 里绑一次
const navObserver = new ResizeObserver(() => placeGlide())
watch(navInner, (el, old) => {
  if (old) navObserver.unobserve(old)
  if (!el) return
  navObserver.observe(el)
  placeGlide()
  revealActive(false)
  followFor(120)
}, { flush: 'post' })

// ================================ 上下导航 ================================
// 顶栏里一排分组标签（当前分组垫一块会横着滑的药丸），点开 / 悬停展开该分组的下拉
const headEl = ref<HTMLElement | null>(null)
const tabsEl = ref<HTMLElement | null>(null)
const menuEl = ref<HTMLElement | null>(null)
const spaceBtnTop = ref<HTMLElement | null>(null)
const userBtnTop = ref<HTMLElement | null>(null)

const tabGlide = reactive({ x: 0, w: 0, on: false, anim: false })
function tabList() {
  return [...(tabsEl.value?.querySelectorAll<HTMLElement>('.tn-tab') || [])]
}
function tabOf(g: string) {
  return tabList().find((t) => t.dataset.group === g) || null
}
function placeTabGlide() {
  const box = tabsEl.value
  const el = activeGroup.value ? tabOf(activeGroup.value) : null
  if (!box || !el) {
    tabGlide.on = false
    return
  }
  const a = el.getBoundingClientRect()
  const b = box.getBoundingClientRect()
  tabGlide.x = Math.round((a.left - b.left - box.clientLeft) * 10) / 10
  tabGlide.w = a.width
  tabGlide.on = true
}
let tabAnimTimer = 0
function tabFollowFor(ms: number) {
  tabGlide.anim = false
  clearTimeout(tabAnimTimer)
  tabAnimTimer = window.setTimeout(() => { tabGlide.anim = true }, ms)
}
/** 窗口窄、分组标签要横向滚动时：把当前分组滚进可见范围 */
function revealTab() {
  const sc = tabsEl.value?.parentElement
  const el = activeGroup.value ? tabOf(activeGroup.value) : null
  if (!sc || !el || sc.scrollWidth <= sc.clientWidth) return
  const a = el.getBoundingClientRect()
  const b = sc.getBoundingClientRect()
  if (a.left < b.left + 8) sc.scrollLeft += a.left - b.left - 8
  else if (a.right > b.right - 8) sc.scrollLeft += a.right - b.right + 8
}
const tabObserver = new ResizeObserver(() => placeTabGlide())
watch(tabsEl, (el, old) => {
  if (old) tabObserver.unobserve(old)
  if (!el) return
  tabObserver.observe(el)
  placeTabGlide()
  revealTab()
  tabFollowFor(120)
}, { flush: 'post' })

/** 能悬停的设备（鼠标）：停在分组上就展开下拉；触屏只认点按 */
const canHover = window.matchMedia('(hover: hover) and (pointer: fine)').matches
/** by：hover = 悬停打开的，移开就收；click = 点开 / 键盘打开的，点别处或按 Esc 才收 */
const menu = reactive({ group: '', by: '' as '' | 'hover' | 'click', x: 0, moving: false })
const menuGroup = computed(() => nav.find((g) => g.group === menu.group) || null)
let openTimer = 0
let closeTimer = 0
/** 下拉左边对齐分组标签，超出窗口时往回收 */
function placeMenu() {
  const tab = tabOf(menu.group)
  const head = headEl.value
  const panel = menuEl.value
  if (!tab || !head || !panel) return
  const t = tab.getBoundingClientRect()
  const h = head.getBoundingClientRect()
  menu.x = Math.round(Math.max(8, Math.min(t.left - h.left - 6, h.width - panel.offsetWidth - 8)))
}
function openMenu(g: string, by: 'hover' | 'click') {
  clearTimeout(openTimer)
  clearTimeout(closeTimer)
  // 已经开着一个、换到另一个分组：下拉横着滑过去；从关着到打开：直接出现在位
  menu.moving = !!menu.group && menu.group !== g
  menu.group = g
  menu.by = by
  nextTick(placeMenu)
}
function closeMenu() {
  clearTimeout(openTimer)
  clearTimeout(closeTimer)
  if (!menu.group) return
  menu.group = ''
  menu.by = ''
  menu.moving = false
}
function closeSoon() {
  clearTimeout(closeTimer)
  closeTimer = window.setTimeout(closeMenu, 220)
}
function onTabEnter(g: string) {
  if (!canHover) return
  clearTimeout(closeTimer)
  if (menu.group) {
    if (menu.group !== g) openMenu(g, menu.by || 'hover')
    return
  }
  clearTimeout(openTimer)
  openTimer = window.setTimeout(() => openMenu(g, 'hover'), 120)
}
function onTabLeave() {
  clearTimeout(openTimer)
  if (menu.by === 'hover') closeSoon()
}
function onMenuEnter() {
  clearTimeout(closeTimer)
}
function onMenuLeave() {
  if (menu.by === 'hover') closeSoon()
}
function onTabClick(g: string) {
  // 悬停打开的再点一下：留着（变成点开的）；点开的再点一下：收起
  if (menu.group === g && menu.by === 'click') closeMenu()
  else openMenu(g, 'click')
}

// 键盘：分组上 ↓ / ↑ 打开并进入下拉，← / → 换分组；下拉里 ↑ / ↓ 移动，Esc 收起回到分组
function menuItems() {
  return [...(menuEl.value?.querySelectorAll<HTMLElement>('.tn-item') || [])]
}
function focusItem(i: number) {
  nextTick(() => {
    const list = menuItems()
    if (list.length) list[((i % list.length) + list.length) % list.length].focus()
  })
}
function onTabKey(e: KeyboardEvent, g: string) {
  const tabs = tabList()
  const i = tabs.findIndex((t) => t.dataset.group === g)
  if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
    e.preventDefault()
    openMenu(g, 'click')
    focusItem(e.key === 'ArrowDown' ? 0 : -1)
  } else if (e.key === 'ArrowRight' || e.key === 'ArrowLeft') {
    e.preventDefault()
    const next = tabs[(i + (e.key === 'ArrowRight' ? 1 : -1) + tabs.length) % tabs.length]
    next?.focus()
    if (menu.group && next?.dataset.group) openMenu(next.dataset.group, menu.by || 'click')
  } else if (e.key === 'Escape' && menu.group) {
    e.preventDefault()
    closeMenu()
  }
}
function onMenuKey(e: KeyboardEvent) {
  const list = menuItems()
  const i = list.indexOf(document.activeElement as HTMLElement)
  const owner = tabOf(menu.group)
  if (e.key === 'ArrowDown' || e.key === 'ArrowUp') {
    e.preventDefault()
    focusItem(i < 0 ? 0 : i + (e.key === 'ArrowDown' ? 1 : -1))
  } else if (e.key === 'Home' || e.key === 'End') {
    e.preventDefault()
    focusItem(e.key === 'Home' ? 0 : -1)
  } else if (e.key === 'Escape') {
    e.preventDefault()
    closeMenu()
    owner?.focus()
  } else if (e.key === 'Tab') {
    // 下拉挂在顶栏最后面：按 Tab 不往页面里跳，回到顶栏——Shift+Tab 回到这个分组，Tab 去下一个分组
    e.preventDefault()
    const tabs = tabList()
    const next = e.shiftKey ? owner : tabs[(owner ? tabs.indexOf(owner) : -1) + 1] || spaceBtnTop.value
    closeMenu()
    next?.focus()
  }
}
// 点在分组和下拉以外的地方：收起
function onDocDown(e: Event) {
  const t = e.target as Node
  if (tabsEl.value?.contains(t) || menuEl.value?.contains(t)) return
  closeMenu()
}
watch(() => !!menu.group, (on) => {
  if (on) document.addEventListener('pointerdown', onDocDown, true)
  else document.removeEventListener('pointerdown', onDocDown, true)
})

// 换页面：收起下拉，两种布局的高亮都跟到新的当前项
watch(() => route.path, () => {
  closeMenu()
  nextTick(() => {
    placeGlide()
    revealActive()
    placeTabGlide()
    revealTab()
  })
})

const denied = computed(() => !!route.meta.perm && auth.ready && !auth.can(route.meta.perm))

// ---------------- 空间切换 / 用户菜单 / 主题 ----------------
const spaceOpen = ref(false)
const spaceBtn = ref<HTMLElement | null>(null)
const userOpen = ref(false)
const userBtn = ref<HTMLElement | null>(null)
const createOpen = ref(false)
const themeOpen = ref(false)
const newSpace = ref({ name: '', description: '' })
const viewKey = ref(0)

// 切换布局：按钮换了地方，开着的弹层、提示、下拉都收起来
watch(top, () => {
  spaceOpen.value = false
  userOpen.value = false
  hideTip()
  closeMenu()
})

async function switchSpace(id: string) {
  spaceOpen.value = false
  if (id === auth.spaceId) return
  await auth.switchSpace(id)
  viewKey.value++
  // 详情页切空间后回到列表
  const listPath = '/' + (route.path.split('/')[1] || 'chat')
  if (route.params.id) router.push(listPath)
}

async function createSpace() {
  if (!newSpace.value.name.trim()) return toast.warning('请输入空间名称')
  const s = await http.post<{ id: string }>('/spaces', newSpace.value)
  await auth.loadSpaces()
  createOpen.value = false
  newSpace.value = { name: '', description: '' }
  await switchSpace(s.id)
  toast.success('空间已创建')
}

// ---------------- 修改密码 ----------------
const pwdOpen = ref(false)
const pwdBusy = ref(false)
const pwdShow = ref(false)
const pwd = reactive({ old: '', next: '', again: '' })
function resetPwd() {
  pwd.old = ''
  pwd.next = ''
  pwd.again = ''
  pwdShow.value = false
}
function openPwd() {
  userOpen.value = false
  resetPwd()
  pwdOpen.value = true
}
function closePwd() {
  pwdOpen.value = false
  resetPwd()
}
async function savePwd() {
  if (pwdBusy.value) return
  if (!pwd.old) return toast.warning('请输入原密码')
  if (pwd.next.length < 6 || pwd.next.length > 64) return toast.warning('新密码长度为 6～64 位')
  if (pwd.next === pwd.old) return toast.warning('新密码不能和原密码相同')
  if (pwd.next !== pwd.again) return toast.warning('两次输入的新密码不一致')
  pwdBusy.value = true
  try {
    await http.put('/auth/me', { oldPassword: pwd.old, newPassword: pwd.next })
    closePwd()
    toast.success('密码已修改，下次登录请用新密码')
  } catch {
    /* 错误已提示（比如「原密码错误」） */
  } finally {
    pwdBusy.value = false
  }
}
function onPwdEnter(e: KeyboardEvent) {
  // 输入法正在组字时的回车是确认候选词，不是提交
  if (e.isComposing) return
  e.preventDefault()
  savePwd()
}

function logout() {
  auth.logout()
  router.replace('/login')
}

onMounted(async () => {
  WIDE.addEventListener('change', onWide)
  window.addEventListener('resize', closeMenu)
  if (!auth.ready) {
    try {
      await auth.bootstrap()
    } catch {
      /* 401 已处理 */
    }
  }
})
onBeforeUnmount(() => {
  WIDE.removeEventListener('change', onWide)
  window.removeEventListener('resize', closeMenu)
  document.removeEventListener('pointerdown', onDocDown, true)
  navObserver.disconnect()
  tabObserver.disconnect()
  for (const t of [animTimer, revealTimer, tabAnimTimer, openTimer, closeTimer]) clearTimeout(t)
})

watch(() => auth.spaceId, () => auth.loadSpaces())
</script>

<template>
  <div class="shell" :class="{ top, rail, collapsed: !top && sidebarCollapsed && !wide }">
    <!-- ======== 左右导航：左边的侧栏 ======== -->
    <aside v-if="!top" ref="sideEl" class="sidebar">
      <div class="brand">
        <BrandMark :size="rail ? 20 : 46" tone="nav" />
        <div class="brand-sub">智能问数平台</div>
      </div>

      <button
        ref="spaceBtn" class="space-switch" @click="hideTip(); spaceOpen = !spaceOpen"
        @mouseenter="showTip($event, auth.space?.name)" @mouseleave="hideTip" @focus="showTip($event, auth.space?.name)" @blur="hideTip"
      >
        <span class="space-badge">{{ (auth.space?.name || '空').slice(0, 1) }}</span>
        <span class="side-text ellipsis">{{ auth.space?.name || '选择空间' }}</span>
        <ChevronsUpDown class="ss-arrow" />
      </button>

      <nav class="nav" aria-label="主菜单">
        <div ref="navInner" class="nav-inner" :class="{ gliding: glide.on }">
          <!-- 选中高亮：一块药丸，点哪一项就滑到哪一项 -->
          <span class="nav-glide" :class="{ on: glide.on, anim: glide.anim }" :style="{ transform: `translateY(${glide.y}px)`, height: glide.h + 'px' }" aria-hidden="true" />
          <div v-for="g in nav" :key="g.group" class="nav-group" :class="{ closed: isClosed(g.group) }">
            <button class="nav-label" :class="{ current: g.group === activeGroup }" :inert="rail" :aria-expanded="!isClosed(g.group)" :title="isClosed(g.group) ? '展开' : '收起'" @click="toggleGroup(g.group)">
              <span>{{ g.group }}</span>
              <ChevronDown class="nav-caret" />
            </button>
            <div class="nav-fold" :inert="isClosed(g.group)">
              <div class="nav-clip">
                <div class="nav-list">
                  <RouterLink
                    v-for="it in g.items" :key="it.to" :to="it.to" class="nav-item"
                    :class="{ active: isActive(it.to), dim: noPerm(it.perm) }"
                    @mouseenter="showTip($event, it.label)" @mouseleave="hideTip" @focus="showTip($event, it.label)" @blur="hideTip"
                  >
                    <span class="nav-chip"><component :is="it.icon" /></span>
                    <span class="nav-text ellipsis">{{ it.label }}</span>
                    <ArrowUpRight class="nav-go" />
                  </RouterLink>
                </div>
              </div>
            </div>
          </div>
        </div>
      </nav>

      <div class="side-foot">
        <!-- 图标栏里这一行的提示往右多让一点，给压在边线上的收起 / 展开按钮留位置 -->
        <RouterLink
          to="/settings/basic" class="nav-item solo" :class="{ active: route.path.startsWith('/settings') }"
          @mouseenter="showTip($event, '空间配置', 22)" @mouseleave="hideTip" @focus="showTip($event, '空间配置', 22)" @blur="hideTip"
        >
          <span class="nav-chip"><Settings /></span><span class="nav-text ellipsis">空间配置</span><ArrowUpRight class="nav-go" />
        </RouterLink>
        <button
          ref="userBtn" class="user-row" @click="hideTip(); userOpen = !userOpen"
          @mouseenter="showTip($event, auth.user?.displayName)" @mouseleave="hideTip" @focus="showTip($event, auth.user?.displayName)" @blur="hideTip"
        >
          <UserAvatar :name="auth.user?.displayName" :avatar="auth.user?.avatar" :size="24" tone="nav" />
          <span class="side-text ellipsis">{{ auth.user?.displayName }}</span>
          <ChevronsUpDown class="ss-arrow" />
        </button>
        <!-- 收起 / 展开导航栏：压在导航栏右边线上的小圆钮 -->
        <button
          class="side-toggle" :title="rail ? '展开导航栏' : '收起导航栏'" :aria-label="rail ? '展开导航栏' : '收起导航栏'" :aria-expanded="!rail"
          @click="toggleSidebar"
        ><ChevronLeft /></button>
      </div>
      <div class="rail-tip" :class="{ on: tip.on && rail }" :style="{ left: tip.x + 'px', top: tip.y + 'px' }" aria-hidden="true">{{ tip.text }}</div>
    </aside>

    <main class="main">
      <!-- ======== 上下导航：一条顶栏放下标志、菜单分组、空间、主题和账号 ======== -->
      <header v-if="top" ref="headEl" class="topnav">
        <RouterLink to="/home" class="tn-brand" title="首页" aria-label="GET 首页">
          <BrandMark :size="28" tone="nav" />
          <span class="tn-brand-sub">智能问数平台</span>
        </RouterLink>

        <nav class="tn-scroll" aria-label="主菜单" @scroll.passive="closeMenu">
          <div ref="tabsEl" class="tn-tabs" :class="{ gliding: tabGlide.on }">
            <span class="tn-glide" :class="{ on: tabGlide.on, anim: tabGlide.anim }" :style="{ transform: `translateX(${tabGlide.x}px)`, width: tabGlide.w + 'px' }" aria-hidden="true" />
            <button
              v-for="g in nav" :key="g.group" class="tn-tab" :data-group="g.group"
              :class="{ current: g.group === activeGroup, open: menu.group === g.group }"
              aria-haspopup="true" :aria-expanded="menu.group === g.group" :aria-controls="menu.group === g.group ? 'tn-menu' : undefined"
              @click="onTabClick(g.group)" @mouseenter="onTabEnter(g.group)" @mouseleave="onTabLeave" @keydown="onTabKey($event, g.group)"
            >
              <span>{{ g.group }}</span>
              <ChevronDown class="tn-caret" />
            </button>
          </div>
        </nav>

        <div class="tn-right">
          <button ref="spaceBtnTop" class="space-switch" :title="auth.space?.name || '选择空间'" @click="spaceOpen = !spaceOpen">
            <span class="space-badge">{{ (auth.space?.name || '空').slice(0, 1) }}</span>
            <span class="side-text ellipsis">{{ auth.space?.name || '选择空间' }}</span>
            <ChevronsUpDown class="ss-arrow" />
          </button>
          <RouterLink to="/settings/basic" class="tn-icon" :class="{ active: route.path.startsWith('/settings') }" title="空间配置" aria-label="空间配置"><Settings /></RouterLink>
          <button
            class="tn-icon tn-theme" :title="resolvedTheme === 'light' ? '切换到深色' : '切换到浅色'" :aria-label="resolvedTheme === 'light' ? '切换到深色' : '切换到浅色'"
            @click="toggleTheme"
          ><Moon v-if="resolvedTheme === 'light'" /><Sun v-else /></button>
          <button class="tn-icon tn-theme" title="主题设置" aria-label="主题设置" @click="themeOpen = true"><Palette /></button>
          <button ref="userBtnTop" class="user-row" :title="auth.user?.displayName" @click="userOpen = !userOpen">
            <UserAvatar :name="auth.user?.displayName" :avatar="auth.user?.avatar" :size="24" tone="nav" />
            <span class="side-text ellipsis">{{ auth.user?.displayName }}</span>
            <ChevronsUpDown class="ss-arrow" />
          </button>
        </div>

        <!-- 分组的下拉：挂在顶栏上（不放进会横向滚动的标签条，免得被裁掉），位置按分组标签算 -->
        <Transition name="tn-menu">
          <div
            v-if="menuGroup" id="tn-menu" ref="menuEl" class="tn-menu" :class="{ moving: menu.moving }" :style="{ left: menu.x + 'px' }"
            role="group" :aria-label="menuGroup.group" @mouseenter="onMenuEnter" @mouseleave="onMenuLeave" @keydown="onMenuKey"
          >
            <RouterLink
              v-for="it in menuGroup.items" :key="it.to" :to="it.to" class="tn-item"
              :class="{ active: isActive(it.to), dim: noPerm(it.perm) }" @click="closeMenu"
            >
              <span class="tn-chip"><component :is="it.icon" /></span>
              <span class="tn-item-text">
                <span class="tn-item-label ellipsis">{{ it.label }}</span>
                <span class="tn-item-desc ellipsis">{{ it.desc }}</span>
              </span>
              <ArrowUpRight class="tn-go" />
            </RouterLink>
          </div>
        </Transition>
      </header>

      <!-- 左右导航时内容区上方的细顶栏：收起侧栏、面包屑、主题 -->
      <header v-else class="topbar">
        <button class="icon-btn" :title="sidebarCollapsed ? '展开导航栏' : '收起导航栏'" @click="toggleSidebar">
          <PanelLeftOpen v-if="sidebarCollapsed" /><PanelLeftClose v-else />
        </button>
        <span class="v-divider" />
        <span class="crumb">{{ auth.space?.name }}</span>
        <span v-if="route.meta.title" class="crumb-sep">/</span>
        <span v-if="route.meta.title" class="crumb strong">{{ route.meta.title }}</span>
        <div class="spacer" />
        <button class="icon-btn" :title="resolvedTheme === 'light' ? '切换到深色' : '切换到浅色'" @click="toggleTheme">
          <Moon v-if="resolvedTheme === 'light'" /><Sun v-else />
        </button>
        <button class="icon-btn" title="主题设置" @click="themeOpen = true"><Palette /></button>
      </header>

      <section class="content" :class="{ full: route.meta.full }">
        <div v-if="!auth.ready" class="boot"><div class="skeleton" style="width: 220px; height: 14px" /></div>
        <div v-else-if="!auth.spaceId" class="boot">请先创建或加入一个空间</div>
        <div v-else-if="denied" class="boot">
          <div class="empty">
            <div class="empty-icon"><Lock /></div>
            <div class="empty-title">没有访问权限</div>
            <div class="small">当前角色没有「{{ route.meta.title }}」的访问权限，请联系空间管理员</div>
          </div>
        </div>
        <RouterView v-else :key="viewKey + ':' + auth.spaceId" />
      </section>
    </main>

    <!-- 空间列表和用户菜单：两种布局共用，挂在当前布局的按钮上 -->
    <Popover
      :open="spaceOpen" :anchor="top ? spaceBtnTop : spaceBtn" :match-width="!top" :min-width="top ? 220 : 200" :align="top ? 'end' : 'start'"
      @close="spaceOpen = false"
    >
      <div class="pop-label">切换空间</div>
      <div v-for="s in auth.spaces" :key="s.id" class="pop-item" @click="switchSpace(s.id)">
        <span class="space-badge">{{ s.name.slice(0, 1) }}</span>
        <span class="ellipsis" style="flex: 1">{{ s.name }}</span>
        <span class="tiny faint">{{ s.memberCount }} 人</span>
        <Check v-if="s.id === auth.spaceId" class="pop-check" />
      </div>
      <div class="pop-divider" />
      <div class="pop-item" @click="spaceOpen = false; createOpen = true"><Plus class="pop-ico" /> 新建空间</div>
    </Popover>
    <Popover :open="userOpen" :anchor="top ? userBtnTop : userBtn" :min-width="210" :align="top ? 'end' : 'start'" @close="userOpen = false">
      <div class="user-card">
        <UserAvatar :name="auth.user?.displayName" :avatar="auth.user?.avatar" :size="32" show-name :sub="auth.user?.email" />
      </div>
      <div class="pop-divider" />
      <div class="pop-item" @click="themeOpen = true; userOpen = false"><Palette class="pop-ico" /> 主题设置</div>
      <div class="pop-item" @click="openPwd"><KeyRound class="pop-ico" /> 修改密码</div>
      <div class="pop-item danger" @click="logout"><LogOut class="pop-ico" /> 退出登录</div>
    </Popover>

    <ThemeSettings :open="themeOpen" @close="themeOpen = false" />

    <Modal :open="pwdOpen" title="修改密码" subtitle="改完后这次登录不受影响，下次登录用新密码。" width="420px" @close="closePwd">
      <div @keydown.enter="onPwdEnter">
        <div class="field">
          <label for="pwd-old">原密码 <span class="req">*</span></label>
          <input id="pwd-old" v-model="pwd.old" class="input" :type="pwdShow ? 'text' : 'password'" autocomplete="current-password" placeholder="现在登录用的密码" maxlength="64" autocapitalize="off" autocorrect="off" spellcheck="false" />
        </div>
        <div class="field">
          <label for="pwd-new">新密码 <span class="req">*</span></label>
          <input id="pwd-new" v-model="pwd.next" class="input" :type="pwdShow ? 'text' : 'password'" autocomplete="new-password" placeholder="6～64 位" maxlength="64" autocapitalize="off" autocorrect="off" spellcheck="false" />
        </div>
        <div class="field">
          <label for="pwd-again">再输一次新密码 <span class="req">*</span></label>
          <input id="pwd-again" v-model="pwd.again" class="input" :type="pwdShow ? 'text' : 'password'" autocomplete="new-password" placeholder="和上面一致" maxlength="64" autocapitalize="off" autocorrect="off" spellcheck="false" />
        </div>
        <button type="button" class="btn btn-ghost btn-sm" :aria-pressed="pwdShow" @click="pwdShow = !pwdShow">
          <EyeOff v-if="pwdShow" /><Eye v-else /> {{ pwdShow ? '隐藏密码' : '显示密码' }}
        </button>
      </div>
      <template #footer>
        <button class="btn" @click="closePwd">取消</button>
        <button class="btn btn-primary" :disabled="pwdBusy" @click="savePwd"><LoaderCircle v-if="pwdBusy" class="spin" /> 保存</button>
      </template>
    </Modal>

    <Modal :open="createOpen" title="新建空间" subtitle="空间之间相互隔离：数据源、指标、记忆库、会话都按空间划分。" width="440px" @close="createOpen = false">
      <div class="field"><label>空间名称 <span class="req">*</span></label><input v-model="newSpace.name" class="input" placeholder="例如：商家运营分析" maxlength="64" /></div>
      <div class="field"><label>描述</label><textarea v-model="newSpace.description" class="textarea" placeholder="可选" /></div>
      <template #footer>
        <button class="btn" @click="createOpen = false">取消</button>
        <button class="btn btn-primary" @click="createSpace">创建</button>
      </template>
    </Modal>
  </div>
</template>

<style scoped>
.shell {
  display: flex; height: 100vh; overflow: hidden;
  /* 菜单里的药丸、圆形图标、半透明容器都从导航栏的文字色按比例透出来：主色铺底和浅色两种导航栏、左右和上下两种布局通用 */
  --side-chip: color-mix(in srgb, var(--side-strong) 13%, transparent);
  --side-chip-hover: color-mix(in srgb, var(--side-strong) 22%, transparent);
  --side-glass: color-mix(in srgb, var(--side-strong) 5.5%, transparent);
  --side-glass-border: color-mix(in srgb, var(--side-strong) 12%, transparent);
  --nav-h: calc(30px * var(--scale));
  /* 图标栏的宽度：正好放下一个圆形菜单项（两边各 8px 内边距 + 容器的 4px + 1px 边线） */
  --rail-w: calc(var(--nav-h) + 25px);
  --topnav-h: calc(56px * var(--scale));
}
/* 上下导航时顶栏更高：页面里按顶栏高度算尺寸的地方（如报表编辑的侧面板）跟着变 */
.shell.top { --topbar-h: var(--topnav-h); }

/* ================= 左右导航：侧栏 ================= */
.sidebar {
  width: var(--sidebar-w); flex-shrink: 0; background: var(--side-bg); border-right: 1px solid var(--side-border); color: var(--side-text);
  display: flex; flex-direction: column; padding: 8px; transition: width .22s ease, margin-left .2s ease;
}
/* 窄屏（侧栏是浮层）：收起 = 整个藏到屏幕外 */
.collapsed .sidebar { margin-left: calc(-1 * var(--sidebar-w)); }
/* 宽屏：收起 = 收缩成只剩图标的一条 */
.rail .sidebar { width: var(--rail-w); }
.brand { display: flex; align-items: center; gap: 8px; min-height: 54px; padding: 4px 8px 4px 4px; border-radius: var(--radius-md); overflow: hidden; }
.brand-sub { font-size: calc(var(--fs) - 2px); color: var(--side-dim); padding-top: 4px; white-space: nowrap; }
.rail .brand { justify-content: center; gap: 0; padding: 4px 0; }
.rail .brand-sub { display: none; }
.space-switch, .user-row {
  display: flex; align-items: center; gap: 8px; height: calc(36px * var(--scale)); padding: 0 10px 0 5px; border-radius: 999px; overflow: hidden;
  border: 1px solid var(--side-glass-border); background: var(--side-glass); color: var(--side-strong); cursor: pointer; font-size: var(--fs); font-weight: 500;
  transition: background .15s, border-color .15s, transform .12s;
}
/* 侧栏里跟在图标 / 徽标后面的文字：展开时稍等一下再淡入，收成图标栏时直接收掉 */
.side-text, .nav-text { flex: 1; text-align: left; transition: opacity .2s ease .1s; }
.rail .side-text, .rail .nav-text { flex: 0 0 0; width: 0; opacity: 0; transition: none; }
.rail .ss-arrow, .rail .nav-go { display: none; }
.rail .space-switch, .rail .user-row { padding: 0; gap: 0; justify-content: center; }
.sidebar .space-switch { margin-top: 6px; }
.space-switch:hover, .user-row:hover { background: var(--side-chip); border-color: var(--side-chip-hover); }
.space-switch:active, .user-row:active { transform: scale(.985); }
.space-switch:focus-visible, .user-row:focus-visible { outline: 2px solid var(--side-active-bg); outline-offset: 1px; }
/* 空间徽标和用户头像：同样大小的圆、同一组颜色 */
.space-badge { width: calc(24px * var(--scale)); height: calc(24px * var(--scale)); border-radius: 50%; background: var(--side-active-bg); color: var(--side-active-text); font-size: 11px; font-weight: 700; display: inline-flex; align-items: center; justify-content: center; flex-shrink: 0; }
/* 弹出的空间列表在浅底上：徽标用品牌色 */
.pop-item .space-badge { width: 20px; height: 20px; font-size: 10.5px; background: var(--primary); color: var(--on-primary); }
.ss-arrow { width: 13px; height: 13px; color: var(--side-dim); flex-shrink: 0; }

.nav { flex: 1; overflow-x: hidden; overflow-y: auto; margin-top: 6px; padding-right: 2px; }
.nav::-webkit-scrollbar-thumb { background: var(--side-border); background-clip: padding-box; }
/* 图标栏太窄，放不下滚动条：照样能滚，只是不显示 */
.rail .nav { padding-right: 0; scrollbar-width: none; }
.rail .nav::-webkit-scrollbar { display: none; }
.nav-inner { position: relative; }
/* 选中高亮：一块会滑动的药丸。位置由脚本量出来（当前项相对菜单顶部的偏移） */
.nav-glide { position: absolute; left: 4px; right: 4px; top: 0; border-radius: 999px; background: var(--side-active-bg); opacity: 0; pointer-events: none; box-shadow: 0 1px 3px rgba(0, 0, 0, .14); }
.nav-glide.on { opacity: 1; }
.nav-glide.anim { transition: transform .36s cubic-bezier(.22, 1, .36, 1), height .2s ease, opacity .18s ease; }

.nav-group { margin-bottom: 4px; }
.rail .nav-group { margin-bottom: 6px; }
.nav-label {
  display: flex; align-items: center; gap: 6px; width: 100%; border: none; background: transparent; cursor: pointer; max-height: 40px; overflow: hidden; white-space: nowrap;
  font-size: calc(var(--fs) - 1.5px); color: var(--side-dim); padding: 5px 10px 3px; letter-spacing: .04em; border-radius: 999px;
  transition: color .15s, max-height .22s ease, padding .22s ease, opacity .15s ease;
}
/* 图标栏里不显示分组标题：每组图标各自装在一个小容器里，靠间距分开 */
.rail .nav-label { max-height: 0; padding-top: 0; padding-bottom: 0; opacity: 0; pointer-events: none; }
.nav-label:hover { color: var(--side-strong); }
.nav-label:focus-visible { outline: 2px solid var(--side-active-bg); outline-offset: -2px; }
.nav-caret { width: 12px; height: 12px; margin-left: auto; opacity: .75; transition: transform .22s ease; }
.nav-group.closed .nav-caret { transform: rotate(-90deg); }
/* 收起的分组里正好有当前页面：标题前亮一个小圆点，收起来也知道自己在哪 */
.nav-label::before {
  content: ''; width: 6px; height: 6px; border-radius: 50%; background: var(--side-active-bg); flex-shrink: 0;
  margin-right: -12px; opacity: 0; transform: scale(0); transition: margin-right .2s ease, opacity .18s ease, transform .2s ease;
}
.nav-group.closed .nav-label.current { color: var(--side-strong); }
.nav-group.closed .nav-label.current::before { margin-right: 0; opacity: 1; transform: none; }
/* 收起 / 展开：用 grid 行高从 1fr 到 0fr 做动画。中间垫一层不带边距的 .nav-clip，行高才能真正收到 0 */
.nav-fold { display: grid; grid-template-rows: 1fr; transition: grid-template-rows .24s ease; }
.nav-group.closed .nav-fold { grid-template-rows: 0fr; }
.nav-clip { min-height: 0; overflow: hidden; }
/* 一组菜单装在一块半透明的容器里 */
.nav-list { display: flex; flex-direction: column; gap: 1px; padding: 3px; border-radius: calc((var(--nav-h) + 8px) / 2); background: var(--side-glass); border: 1px solid var(--side-glass-border); }

.nav-item {
  position: relative; z-index: 1; display: flex; align-items: center; gap: 8px; height: var(--nav-h); padding: 0 9px 0 4px; border-radius: 999px;
  color: var(--side-text); font-size: var(--fs); font-weight: 500; text-decoration: none !important; transition: background .15s, color .15s, transform .12s;
}
.nav-item:hover { background: var(--side-chip); color: var(--side-strong); }
.nav-item:active { transform: scale(.98); }
.nav-item:focus-visible { outline: 2px solid var(--side-active-bg); outline-offset: -2px; }
.nav-item.dim { opacity: .5; }
/* 图标放在一个小圆里 */
.nav-chip {
  width: calc(22px * var(--scale)); height: calc(22px * var(--scale)); border-radius: 50%; display: grid; place-items: center; flex-shrink: 0;
  background: var(--side-chip); color: var(--side-strong); transition: background .15s, color .15s, transform .15s;
}
.nav-chip svg { width: 12.5px; height: 12.5px; stroke-width: 2.1; }
.nav-item:hover .nav-chip { background: var(--side-chip-hover); }
.nav-item:active .nav-chip { transform: scale(.9); }
/* 图标栏：菜单项只剩那个小圆，正好是一个圆 */
.rail .nav-item { padding: 0 4px; gap: 0; }
/* 悬停时右边滑出一个小箭头 */
.nav-go { width: 12px; height: 12px; flex-shrink: 0; opacity: 0; transform: translate(-4px, 3px); transition: opacity .15s, transform .2s; }
.nav-item:hover .nav-go { opacity: .8; transform: none; }
/* 当前项：文字和小圆反过来用选中色。底下那块高亮由 .nav-glide 画；高亮还没就位时（刚加载）自己垫一层底色 */
.nav-item.active, .nav-item.active:hover { color: var(--side-active-text); font-weight: 600; background: transparent; }
.nav-item.active .nav-chip { background: var(--side-active-text); color: var(--side-active-bg); }
.nav-item.active .nav-go { display: none; }
.nav-item.solo.active, .nav-inner:not(.gliding) .nav-item.active { background: var(--side-active-bg); }

.side-foot { position: relative; padding-top: 8px; display: flex; flex-direction: column; gap: 6px; }
.side-foot .nav-item { margin: 0 4px; }
.side-foot .user-row { height: calc(40px * var(--scale)); }
/* 收起 / 展开导航栏的小圆钮：圆心压在导航栏的右边线上，和「空间配置」那一行齐平 */
.side-toggle {
  position: absolute; right: -20px; top: calc(8px + (var(--nav-h) - 24px) / 2); z-index: 20; width: 24px; height: 24px; padding: 0; border-radius: 50%;
  display: grid; place-items: center; cursor: pointer; background: var(--bg-elev); color: var(--text-2); border: 1px solid var(--border-strong); box-shadow: var(--shadow-sm);
  transition: background .15s, color .15s, border-color .15s, transform .12s;
}
.side-toggle:hover { background: var(--primary); border-color: var(--primary); color: var(--on-primary); }
.side-toggle:active { transform: scale(.9); }
.side-toggle:focus-visible { outline: 2px solid var(--primary); outline-offset: 2px; }
.side-toggle svg { width: 14px; height: 14px; transition: transform .22s ease; }
.rail .side-toggle svg { transform: rotate(180deg); }
/* 图标栏里的名字提示：浮在导航栏右边，位置由脚本给 */
.rail-tip {
  position: fixed; z-index: 850; padding: 4px 10px; border-radius: 999px; white-space: nowrap; pointer-events: none;
  background: var(--text); color: var(--bg); font-size: calc(var(--fs) - 1px); font-weight: 500; box-shadow: var(--shadow-md);
  opacity: 0; transform: translate(-4px, -50%); transition: opacity .12s ease, transform .15s ease;
}
.rail-tip.on { opacity: 1; transform: translate(0, -50%); }

/* ================= 上下导航：顶栏 ================= */
/* 三栏：标志靠左、菜单分组居中、空间和账号靠右；放不下时中间的分组条先让出位置（横向滚动） */
.topnav {
  position: relative; z-index: 60; flex-shrink: 0; height: var(--topnav-h); padding: 0 14px 0 18px;
  display: grid; grid-template-columns: minmax(max-content, 1fr) minmax(0, auto) minmax(max-content, 1fr); align-items: center; gap: 16px;
  background: var(--side-bg); color: var(--side-text); border-bottom: 1px solid var(--side-border);
}
.tn-brand { justify-self: start; display: flex; align-items: center; gap: 8px; text-decoration: none !important; border-radius: var(--radius-md); }
.tn-brand-sub { font-size: calc(var(--fs) - 2px); color: var(--side-dim); white-space: nowrap; padding-top: 3px; }
.tn-brand:focus-visible { outline: 2px solid var(--side-active-bg); outline-offset: 4px; }
.tn-scroll { min-width: 0; overflow-x: auto; overflow-y: hidden; scrollbar-width: none; }
.tn-scroll::-webkit-scrollbar { display: none; }
/* 分组标签装在一条半透明的药丸里，和侧栏的分组容器同一种做法 */
.tn-tabs { position: relative; display: flex; gap: 2px; width: max-content; padding: 3px; border-radius: 999px; background: var(--side-glass); border: 1px solid var(--side-glass-border); }
.tn-glide { position: absolute; left: 0; top: 3px; bottom: 3px; border-radius: 999px; background: var(--side-active-bg); opacity: 0; pointer-events: none; box-shadow: 0 1px 3px rgba(0, 0, 0, .14); }
.tn-glide.on { opacity: 1; }
.tn-glide.anim { transition: transform .36s cubic-bezier(.22, 1, .36, 1), width .36s cubic-bezier(.22, 1, .36, 1), opacity .18s ease; }
.tn-tab {
  position: relative; z-index: 1; display: inline-flex; align-items: center; gap: 4px; height: var(--nav-h); padding: 0 10px 0 14px; border: none; border-radius: 999px;
  background: transparent; color: var(--side-text); font-size: var(--fs); font-weight: 500; white-space: nowrap; cursor: pointer;
  transition: background .15s, color .15s, transform .12s;
}
.tn-tab:hover, .tn-tab.open { background: var(--side-chip); color: var(--side-strong); }
.tn-tab:active { transform: scale(.97); }
.tn-tab:focus-visible { outline: 2px solid var(--side-active-bg); outline-offset: 1px; }
.tn-caret { width: 13px; height: 13px; opacity: .7; transition: transform .22s ease; }
.tn-tab.open .tn-caret { transform: rotate(180deg); }
/* 当前页面所在的分组：底下垫着会滑动的药丸，文字用选中色；药丸还没就位时（刚加载）自己垫一层底色 */
.tn-tab.current, .tn-tab.current:hover, .tn-tab.current.open { background: transparent; color: var(--side-active-text); font-weight: 600; }
.tn-tabs:not(.gliding) .tn-tab.current { background: var(--side-active-bg); }

.tn-right { justify-self: end; display: flex; align-items: center; gap: 6px; }
.topnav .space-switch, .topnav .user-row { height: calc(36px * var(--scale)); }
.topnav .space-switch { max-width: 210px; }
.topnav .user-row { max-width: 170px; }
.topnav .side-text { flex: 0 1 auto; }
.tn-icon {
  width: calc(34px * var(--scale)); height: calc(34px * var(--scale)); border-radius: 50%; display: grid; place-items: center; flex-shrink: 0; padding: 0; border: none;
  background: transparent; color: var(--side-text); cursor: pointer; text-decoration: none !important; transition: background .15s, color .15s, transform .12s;
}
.tn-icon svg { width: 16px; height: 16px; }
.tn-icon:hover { background: var(--side-chip); color: var(--side-strong); }
.tn-icon:active { transform: scale(.92); }
.tn-icon.active { background: var(--side-active-bg); color: var(--side-active-text); }
.tn-icon:focus-visible { outline: 2px solid var(--side-active-bg); outline-offset: 1px; }

/* 分组下拉：浅底卡片，每一项是 圆形图标 + 名称 + 一句话说明，悬停滑出小箭头 */
.tn-menu {
  position: absolute; top: calc(100% + 6px); z-index: 70; width: calc(280px * var(--scale)); padding: 6px; display: flex; flex-direction: column; gap: 2px;
  background: var(--bg-elev); color: var(--text); border: 1px solid var(--border); border-radius: calc(var(--radius-lg) + 2px); box-shadow: var(--shadow-lg);
}
.tn-menu.moving { transition: left .28s cubic-bezier(.22, 1, .36, 1); }
.tn-menu-enter-active { transition: opacity .16s ease, transform .18s cubic-bezier(.22, 1, .36, 1); }
.tn-menu-leave-active { transition: opacity .12s ease, transform .12s ease; }
.tn-menu-enter-from, .tn-menu-leave-to { opacity: 0; transform: translateY(-6px); }
.tn-item {
  display: flex; align-items: center; gap: 10px; padding: 7px 10px 7px 7px; border-radius: var(--radius-lg); color: var(--text); text-decoration: none !important; outline: none;
  transition: background .12s;
}
.tn-item:hover { background: var(--bg-hover); }
.tn-item:focus-visible { background: var(--bg-hover); box-shadow: inset 0 0 0 2px var(--primary); }
.tn-chip {
  width: calc(32px * var(--scale)); height: calc(32px * var(--scale)); border-radius: 50%; display: grid; place-items: center; flex-shrink: 0;
  background: var(--primary-soft); color: var(--primary-text); transition: background .12s, color .12s, transform .15s;
}
.tn-chip svg { width: 15px; height: 15px; }
.tn-item:hover .tn-chip { background: var(--primary-soft-2); }
.tn-item:active .tn-chip { transform: scale(.92); }
.tn-item-text { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 1px; }
.tn-item-label { font-size: var(--fs); font-weight: 550; line-height: 1.35; }
.tn-item-desc { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); line-height: 1.35; }
.tn-go { width: 13px; height: 13px; flex-shrink: 0; color: var(--text-3); opacity: 0; transform: translate(-4px, 3px); transition: opacity .15s, transform .2s; }
.tn-item:hover .tn-go, .tn-item:focus-visible .tn-go { opacity: 1; transform: none; }
/* 当前页面：底色、名称和小圆都换成品牌色 */
.tn-item.active { background: var(--primary-soft); }
.tn-item.active .tn-chip { background: var(--primary); color: var(--on-primary); }
.tn-item.active .tn-item-label { color: var(--primary-text); font-weight: 650; }
.tn-item.active .tn-go { display: none; }
.tn-item.dim { opacity: .5; }

/* ================= 弹层、内容区 ================= */
.user-card { padding: 8px 8px 6px; }
.pop-label { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); padding: 6px 8px 4px; }
.pop-item { display: flex; align-items: center; gap: 8px; padding: 7px 8px; border-radius: var(--radius-sm); cursor: pointer; font-size: var(--fs); }
.pop-item:hover { background: var(--bg-hover); }
.pop-item.danger { color: var(--red-text); }
.pop-ico { width: 15px; height: 15px; color: var(--text-3); }
.pop-item.danger .pop-ico { color: var(--red-text); }
.pop-check { width: 14px; height: 14px; color: var(--primary-text); }
.pop-divider { height: 1px; background: var(--divider); margin: 4px 2px; }

.main { flex: 1; min-width: 0; display: flex; flex-direction: column; }
.topbar { height: var(--topbar-h); flex-shrink: 0; display: flex; align-items: center; gap: 8px; padding: 0 12px; border-bottom: 1px solid var(--border); background: var(--bg); }
.crumb { font-size: var(--fs); color: var(--text-3); font-weight: 500; }
.crumb.strong { color: var(--text); }
.crumb-sep { color: var(--text-4); }
.content { flex: 1; min-height: 0; overflow: auto; position: relative; }
.content.full { overflow: hidden; }
.boot { height: 100%; display: flex; align-items: center; justify-content: center; color: var(--text-3); }

/* 顶栏随窗口变窄依次让位：先藏副标题，再把账号收成头像、空间名变短，手机上空间只留徽标、主题按钮收进账号菜单 */
@media (max-width: 1180px) {
  .tn-brand-sub { display: none; }
}
@media (max-width: 980px) {
  .topnav .user-row .side-text, .topnav .user-row .ss-arrow { display: none; }
  .topnav .user-row { padding: 0 5px; }
  .topnav .space-switch { max-width: 150px; }
}
@media (max-width: 760px) {
  .sidebar { position: fixed; z-index: 800; height: 100%; box-shadow: var(--shadow-lg); }
  /* 窄屏用顶栏的按钮收起 / 展开，边线上的小圆钮不出现 */
  .side-toggle { display: none; }
  .topnav { gap: 8px; padding: 0 8px 0 12px; }
  .topnav .space-switch .side-text, .topnav .space-switch .ss-arrow { display: none; }
  .topnav .space-switch { padding: 0 5px; }
  .tn-theme { display: none; }
}
</style>
