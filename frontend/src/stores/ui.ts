import { nextTick, reactive, ref, watch } from 'vue'
import { CUSTOM, DEFAULT_PALETTE, PALETTES, ROLES, deriveTokens, duoOf, findPalette, normHex, type Duo, type Mode, type NavStyle } from '@/theme/palette'

/**
 * 主题设置：外观（系统/浅色/深色）× 配色（六组预置 + 自选两色）× 布局（左右 / 上下导航）× 导航栏样式 × 字号 × 字体 × 圆角。
 * 配色推导出的颜色变量直接写到 <html> 的行内样式；其余写成 data-theme / data-layout / data-size / data-font / data-radius，样式见 styles/base.css。
 * 本地存 localStorage（首屏无闪烁），登录后同步到 PUT /api/auth/me {prefs}，换设备也跟着走。
 */
export type ThemeMode = 'system' | 'light' | 'dark'
/** 布局：side = 左右导航（菜单在左边的侧栏），top = 上下导航（菜单在顶栏） */
export type Layout = 'side' | 'top'
export interface Prefs {
  theme: ThemeMode
  /** 预置配色的 value，或 'custom' */
  preset: string
  /** 自选的两个颜色（preset = 'custom' 时生效） */
  custom: Duo
  layout: Layout
  /** 导航栏样式：color = 主色铺底，light = 浅底 */
  nav: NavStyle
  size: 'default' | 'large'
  font: 'auto' | 'sans' | 'serif'
  radius: string
}

export const THEMES: { value: ThemeMode; label: string }[] = [
  { value: 'system', label: '系统' },
  { value: 'light', label: '浅色' },
  { value: 'dark', label: '深色' },
]

export const LAYOUTS: { value: Layout; label: string }[] = [
  { value: 'side', label: '左右导航' },
  { value: 'top', label: '上下导航' },
]

export const NAVS: { value: NavStyle; label: string }[] = [
  { value: 'color', label: '主色铺底' },
  { value: 'light', label: '浅色' },
]

export const SIZES: { value: Prefs['size']; label: string; px: number }[] = [
  { value: 'default', label: '标准', px: 15 },
  { value: 'large', label: '大字', px: 20 },
]

export const FONTS: { value: Prefs['font']; label: string; family: string }[] = [
  { value: 'auto', label: 'Auto', family: 'var(--font-sans)' },
  { value: 'sans', label: 'Sans', family: '"Inter", "Helvetica Neue", Arial, "PingFang SC", sans-serif' },
  { value: 'serif', label: 'Serif', family: 'var(--font-serif)' },
]

export const RADII: { value: string; label: string; px: number }[] = [
  { value: 'default', label: '默认', px: 8 },
  { value: '0', label: '直角', px: 0 },
  { value: '4', label: '4', px: 4 },
  { value: '8', label: '8', px: 8 },
  { value: '12', label: '12', px: 12 },
  { value: '16', label: '16', px: 16 },
]

const KEY = 'get.prefs'
const defaultDuo = () => duoOf(findPalette(DEFAULT_PALETTE) || PALETTES[0])
function defaults(): Prefs {
  return { theme: 'system', preset: DEFAULT_PALETTE, custom: defaultDuo(), layout: 'side', nav: 'color', size: 'default', font: 'auto', radius: 'default' }
}

/** 把任意来源（本地缓存、服务端、旧版本）的偏好规整成当前结构；认不出的配色回到默认那组 */
function normalize(raw: any): Prefs {
  const d = defaults()
  const p = raw && typeof raw === 'object' ? raw : {}
  const out: Prefs = { ...d }
  if (THEMES.some((t) => t.value === p.theme)) out.theme = p.theme
  if (FONTS.some((f) => f.value === p.font)) out.font = p.font
  if (RADII.some((r) => r.value === p.radius)) out.radius = p.radius
  if (LAYOUTS.some((l) => l.value === p.layout)) out.layout = p.layout
  if (NAVS.some((n) => n.value === p.nav)) out.nav = p.nav
  if (p.size === 'large' || p.size === 'default') out.size = p.size
  // 更早的版本把「超大字体简易」做成了一种颜色预设，现在是独立的字号选项
  if (p.preset === 'large' && p.size === undefined) out.size = 'large'
  const c = p.custom && typeof p.custom === 'object' ? p.custom : {}
  // 自选配色只有新结构（main + second）才算数；三色时期存的自选颜色不再沿用
  const customOk = typeof c.second === 'string'
  out.preset = (p.preset === CUSTOM && customOk) || findPalette(p.preset) ? p.preset : d.preset
  out.custom = { main: normHex(c.main, d.custom.main), second: normHex(customOk ? c.second : undefined, d.custom.second) }
  return out
}

function load(): Prefs {
  try {
    return normalize(JSON.parse(localStorage.getItem(KEY) || '{}'))
  } catch {
    return defaults()
  }
}

export const prefs = reactive<Prefs>(load())
/** 解析后的实际明暗（system 跟随操作系统） */
export const resolvedTheme = ref<Mode>('light')
/** 主题任何一项变化都会 +1，图表据此重绘 */
export const themeVersion = ref(0)
export const sidebarCollapsed = ref(localStorage.getItem('get.sidebar') === '1')

const media = window.matchMedia('(prefers-color-scheme: dark)')

/** 当前生效的两个颜色 */
export function currentDuo(): Duo {
  const p = findPalette(prefs.preset)
  return p ? duoOf(p) : { ...prefs.custom }
}
/** 当前配色在指定明暗、指定导航栏样式下的颜色变量（主题面板画缩略图用） */
export function tokensFor(mode: Mode, nav: NavStyle = prefs.nav): Record<string, string> {
  return deriveTokens(currentDuo(), mode, nav)
}

let written: string[] = []
function apply() {
  const el = document.documentElement
  resolvedTheme.value = prefs.theme === 'system' ? (media.matches ? 'dark' : 'light') : prefs.theme
  el.setAttribute('data-theme', resolvedTheme.value)
  el.setAttribute('data-preset', prefs.preset)
  el.setAttribute('data-layout', prefs.layout)
  el.setAttribute('data-nav', prefs.nav)
  el.setAttribute('data-size', prefs.size)
  el.setAttribute('data-font', prefs.font)
  el.setAttribute('data-radius', prefs.radius)
  const tokens = tokensFor(resolvedTheme.value)
  for (const k of written) if (!(k in tokens)) el.style.removeProperty(k)
  for (const [k, v] of Object.entries(tokens)) el.style.setProperty(k, v)
  written = Object.keys(tokens)
  themeVersion.value++
}
apply()
media.addEventListener('change', apply)

let remoteSave: ((p: Prefs) => void) | null = null
let timer: any = null
/** 这次变化是服务端给的偏好：只落本地，不再存回服务端 */
let fromServer = false
/** 登录后由 auth store 注册：把偏好保存到服务端 */
export function onPrefsChange(fn: (p: Prefs) => void) { remoteSave = fn }

function snapshot(): Prefs {
  return { ...prefs, custom: { ...prefs.custom } }
}

watch(prefs, () => {
  localStorage.setItem(KEY, JSON.stringify(snapshot()))
  apply()
  clearTimeout(timer)
  if (fromServer) return
  timer = setTimeout(() => remoteSave?.(snapshot()), 600)
}, { deep: true })

watch(sidebarCollapsed, (v) => localStorage.setItem('get.sidebar', v ? '1' : '0'))

/** 用服务端保存的偏好覆盖本地（登录时调用），不会反向触发保存 */
export function applyServerPrefs(p: Partial<Prefs> | null | undefined) {
  if (!p || typeof p !== 'object') return
  fromServer = true
  Object.assign(prefs, normalize({ ...snapshot(), ...p }))
  // 上面的赋值触发的侦听器在本轮刷新里执行，执行完再把标记放下
  nextTick(() => { fromServer = false })
}

export function resetPrefs() {
  Object.assign(prefs, defaults())
}

/** 切到自选配色：还没改过自选颜色时，拿当前配色做起点，免得从一组不相干的颜色开始改 */
export function startCustom() {
  if (prefs.preset === CUSTOM) return
  const from = findPalette(prefs.preset)
  const d = defaultDuo()
  const untouched = ROLES.every((r) => normHex(prefs.custom[r]) === normHex(d[r]))
  if (from && untouched) prefs.custom = duoOf(from)
  prefs.preset = CUSTOM
}

export function toggleTheme() {
  prefs.theme = resolvedTheme.value === 'dark' ? 'light' : 'dark'
}

/** 读取当前生效的 CSS 变量（图表取色用） */
export function cssVar(name: string, el: Element = document.documentElement): string {
  return getComputedStyle(el).getPropertyValue(name).trim()
}
