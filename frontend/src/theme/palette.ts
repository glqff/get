/**
 * 配色方案（两色）。
 *
 * 一组配色 = 两个颜色：主色（main，大面积铺底的那个）和搭配色（second，压在主色上的那个）。
 * 界面用到的全部颜色变量都由这两个颜色推导（deriveTokens），所以六组预置配色和用户自己选的两个颜色走的是同一套规则。
 * 预置配色取自一组网站配色案例，每组只取前两个颜色，色名和色号按色卡原样记录。
 * 例外：橙色这组原色卡是橙红 #F42902，用户觉得太重，改成了常见的标准橙 #FF6A00（导航栏上白字仍能到 3:1）。
 *
 * 用法上：导航栏用主色铺底、文字和选中项用搭配色（也可以选浅色导航栏）；内容区保持浅底，按钮、链接、选中态用主色。
 * 需要「第二种色块」的地方（首页海报、登录页）用主色深一档 / 浅一档，不引入第三个颜色。
 *
 * 这里只管界面色。图表的分类色是另一套经过色盲校验的固定色（styles/base.css 的 --viz-*），不随配色变化。
 */
export type Mode = 'light' | 'dark'
/** 导航栏样式：color = 主色铺底；light = 浅底、主色只用在选中项 */
export type NavStyle = 'color' | 'light'
export type Role = 'main' | 'second'
export interface Duo { main: string; second: string }
export interface Swatch { role: Role; name: string; hex: string }
export interface Palette { value: string; label: string; swatches: Swatch[] }

export const ROLE_LABEL: Record<Role, string> = { main: '主色', second: '搭配色' }
export const ROLES: Role[] = ['main', 'second']

const s = (role: Role, name: string, hex: string): Swatch => ({ role, name, hex })

export const PALETTES: Palette[] = [
  { value: 'sky-white', label: '天蓝 · 白', swatches: [s('main', '天蓝', '#0593C6'), s('second', '白色', '#FCFFFF')] },
  { value: 'black-electric', label: '午夜黑 · 电蓝', swatches: [s('main', '午夜黑', '#02070A'), s('second', '电蓝', '#0297DE')] },
  { value: 'deep-white', label: '深蓝 · 白', swatches: [s('main', '深蓝', '#09318D'), s('second', '纯白', '#FFFFFF')] },
  { value: 'azure-cloud', label: '晴空蓝 · 云白', swatches: [s('main', '天蓝', '#0099FF'), s('second', '云白', '#FDFDFE')] },
  { value: 'orange-snow', label: '橙色 · 雪白', swatches: [s('main', '橙色', '#FF6A00'), s('second', '雪白', '#FDFDFF')] },
  { value: 'sapphire-ocean', label: '宝石蓝 · 海蓝', swatches: [s('main', '宝石蓝', '#0042AC'), s('second', '海蓝', '#00D3FB')] },
]

export const DEFAULT_PALETTE = 'deep-white'
export const CUSTOM = 'custom'

export function findPalette(value: string): Palette | undefined {
  return PALETTES.find((p) => p.value === value)
}
export function duoOf(p: Palette): Duo {
  const hex = (r: Role) => p.swatches.find((x) => x.role === r)!.hex
  return { main: hex('main'), second: hex('second') }
}

// ---------------- 颜色运算 ----------------
type RGB = [number, number, number]
const WHITE = '#ffffff'
const INK = '#14171c'

export function isHex(v: unknown): boolean {
  return typeof v === 'string' && /^#?([0-9a-fA-F]{3}|[0-9a-fA-F]{6})$/.test(v.trim())
}
/** 规整成 #rrggbb；不是合法色号时返回 fallback */
export function normHex(v: unknown, fallback = '#000000'): string {
  if (!isHex(v)) return fallback
  let x = String(v).trim().replace(/^#/, '')
  if (x.length === 3) x = x.split('').map((c) => c + c).join('')
  return '#' + x.toLowerCase()
}
function rgb(hex: string): RGB {
  const x = normHex(hex).slice(1)
  return [parseInt(x.slice(0, 2), 16), parseInt(x.slice(2, 4), 16), parseInt(x.slice(4, 6), 16)]
}
function hex(c: RGB): string {
  return '#' + c.map((v) => Math.max(0, Math.min(255, Math.round(v))).toString(16).padStart(2, '0')).join('')
}
/** 从 a 向 b 混入 t（0 = a，1 = b） */
export function mix(a: string, b: string, t: number): string {
  const x = rgb(a)
  const y = rgb(b)
  return hex([x[0] + (y[0] - x[0]) * t, x[1] + (y[1] - x[1]) * t, x[2] + (y[2] - x[2]) * t])
}
export function luminance(c: string): number {
  const [r, g, b] = rgb(c).map((v) => {
    const x = v / 255
    return x <= 0.04045 ? x / 12.92 : Math.pow((x + 0.055) / 1.055, 2.4)
  })
  return 0.2126 * r + 0.7152 * g + 0.0722 * b
}
/** WCAG 对比度 */
export function contrast(a: string, b: string): number {
  const x = luminance(a)
  const y = luminance(b)
  return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05)
}
/** 压在这个颜色上的正文用白还是用墨色（按 4.5:1 的正文标准挑） */
export function onColor(bg: string): string {
  const w = contrast(WHITE, bg)
  if (w >= 4.5) return WHITE
  if (contrast(INK, bg) >= 4.5) return INK
  return w >= contrast('#000000', bg) ? WHITE : '#000000'
}
/**
 * 压在品牌色块上的字（按钮、导航栏、海报标题）：白字只要到 3:1 就用白字。
 * 天蓝、橙色这类中等亮度的主色配白字正是这套配色的样子；这些地方是加粗的短标签或大字，3:1 是对应的标准。
 */
export function onBrand(bg: string): string {
  return contrast(WHITE, bg) >= 3 ? WHITE : onColor(bg)
}
function chroma(c: string): number {
  const v = rgb(c)
  return (Math.max(...v) - Math.min(...v)) / 255
}
/** 有没有颜色（黑白灰不算） */
function chromatic(c: string): boolean {
  return chroma(c) >= 0.12
}
/** 把 fg 一点点朝 toward 混，直到和 bg 的对比度达到 min */
function ensureContrast(fg: string, bg: string, min: number, toward: string): string {
  for (let t = 0; t <= 1.0001; t += 0.04) {
    const c = mix(fg, toward, t)
    if (contrast(c, bg) >= min) return c
  }
  return toward
}

/**
 * 两个颜色 → 界面颜色变量。
 * 内容区：浅色模式用搭配色（是白色系时）或白色做纸，带一点主色；深色模式的背景由主色压暗得到。
 * 品牌色（按钮、链接、选中态）：主色；主色是黑白灰而搭配色有颜色时改用搭配色。
 * 导航栏：nav = color 时主色铺底，文字和选中项用搭配色；nav = light 时浅底，选中项用品牌色。
 */
export function deriveTokens(duo: Duo, mode: Mode, nav: NavStyle = 'color'): Record<string, string> {
  const A0 = normHex(duo.main, '#09318d')
  const B = normHex(duo.second, '#ffffff')
  const t: Record<string, string> = {}
  const lightB = luminance(B) >= 0.8
  // 搭配色是白色系时，它要直接压在主色上当文字：主色差一点不到 3:1 就压深一点点（晴空蓝这类，肉眼基本看不出）
  const A = lightB ? ensureContrast(A0, B, 3, '#000000') : A0
  const brand = chromatic(A) || !chromatic(B) ? A : B
  t['--tint'] = '0%'

  // ---- 海报（首页横幅、登录页）：主色铺底，搭配色做线条；色块是主色往搭配色靠一档、两档，不引入第三个颜色 ----
  const onA = onBrand(A)
  const posterInk = contrast(B, A) >= 2.2 ? B : onA
  const field = luminance(posterInk) >= 0.8 ? posterInk : WHITE
  const shade = mix(A, luminance(A) < 0.06 ? WHITE : '#000000', 0.3)
  const btn = luminance(posterInk) < 0.8 && contrast(posterInk, field) >= 1.5 ? posterInk : shade
  t['--poster-a'] = A
  t['--on-poster-a'] = onA
  t['--poster-ink'] = posterInk
  t['--on-poster-ink'] = onColor(posterInk)
  t['--poster-b'] = mix(A, posterInk, 0.22)
  t['--poster-c'] = mix(A, posterInk, 0.11)
  t['--poster-field'] = field
  t['--on-poster-field'] = onColor(field)
  t['--poster-btn'] = btn
  t['--on-poster-btn'] = onBrand(btn)

  // ---- 内容区 ----
  let primary: string
  let elev: string
  let ink: string
  if (mode === 'light') {
    const paper = lightB ? B : WHITE
    ink = mix(INK, A, luminance(A) < 0.25 ? 0.2 : 0.06)
    elev = paper
    t['--n-bg'] = mix(paper, A, 0.035)
    t['--n-sidebar'] = mix(paper, A, 0.06)
    t['--n-elev'] = elev
    t['--n-muted'] = mix(mix(paper, A, 0.05), ink, 0.02)
    t['--n-hover'] = mix(mix(paper, A, 0.07), ink, 0.04)
    t['--n-border'] = mix(mix(paper, A, 0.06), ink, 0.1)
    t['--n-border-strong'] = mix(mix(paper, A, 0.06), ink, 0.2)
    t['--n-divider'] = mix(mix(paper, A, 0.04), ink, 0.06)
    t['--text'] = ink
    t['--text-2'] = mix('#3d4450', A, 0.12)
    t['--text-3'] = ensureContrast(mix('#68707d', A, 0.08), t['--n-sidebar'], 4.6, ink)
    t['--text-4'] = ensureContrast(mix('#98a0ad', A, 0.06), t['--n-bg'], 2.3, ink)
    primary = ensureContrast(brand, elev, 3, ink)
    t['--primary-hover'] = luminance(primary) < 0.03 ? mix(primary, WHITE, 0.22) : mix(primary, '#000000', 0.12)
  } else {
    // 主色越深，往背景里染得越多（深蓝配色的背景就是深蓝）；主色很亮时背景基本保持中性
    const lm = luminance(A)
    const d = mix('#0e1014', A, lm < 0.08 ? 0.3 : 0.14 * (1 - lm))
    ink = WHITE
    elev = mix(d, WHITE, 0.055)
    t['--n-bg'] = d
    t['--n-sidebar'] = mix(d, '#000000', 0.16)
    t['--n-elev'] = elev
    t['--n-muted'] = mix(d, WHITE, 0.085)
    t['--n-hover'] = mix(d, WHITE, 0.12)
    t['--n-border'] = mix(d, WHITE, 0.15)
    t['--n-border-strong'] = mix(d, WHITE, 0.23)
    t['--n-divider'] = mix(d, WHITE, 0.1)
    t['--text'] = mix('#eef0f3', lightB ? B : WHITE, 0.35)
    t['--text-2'] = '#c5cad2'
    t['--text-3'] = ensureContrast('#949ba7', elev, 4.6, WHITE)
    t['--text-4'] = ensureContrast('#6f7683', d, 3, WHITE)
    // 主色太深、搭配色有颜色：深色模式下用搭配色当品牌色
    const pick = contrast(brand, elev) < 2.4 && chromatic(B) ? B : brand
    primary = ensureContrast(pick, elev, 4, WHITE)
    t['--primary-hover'] = mix(primary, WHITE, 0.14)
  }
  const accent = !lightB && chromatic(B) ? ensureContrast(B, elev, 1.6, ink) : primary
  t['--primary'] = primary
  t['--on-primary'] = onBrand(primary)
  // 当文字用的品牌色（链接、选中的标签）：放在浅品牌底上也要到 4.5:1
  t['--primary-text'] = ensureContrast(primary, mix(elev, primary, mode === 'light' ? 0.18 : 0.28), 4.5, ink)
  t['--accent'] = accent
  t['--on-accent'] = onBrand(accent)
  t['--accent-text'] = ensureContrast(accent, elev, 4.5, ink)

  // ---- 导航栏 ----
  if (nav === 'color') {
    const bg = mode === 'light' ? A : mix(A, '#05070a', 0.55)
    // 文字：搭配色是浅色且够清楚就用它，否则退回黑 / 白
    const on = lightB && contrast(B, bg) >= 3 ? B : onBrand(bg)
    const act = contrast(B, bg) >= 1.8 ? B : on
    const actText = ensureContrast(bg, act, 4.5, luminance(act) >= 0.4 ? INK : WHITE)
    t['--side-bg'] = bg
    t['--side-text'] = ensureContrast(mix(bg, on, 0.9), bg, 3, on)
    t['--side-strong'] = on
    t['--side-dim'] = ensureContrast(mix(bg, on, 0.62), bg, 3, on)
    t['--side-hover'] = mix(bg, on, 0.12)
    t['--side-border'] = mix(bg, on, 0.16)
    t['--side-card'] = mix(bg, on, 0.1)
    t['--side-card-border'] = mix(bg, on, 0.24)
    t['--side-active-bg'] = act
    t['--side-active-text'] = actText
    t['--logo-ink'] = on
    t['--logo-star'] = act
  } else {
    const bg = t['--n-sidebar']
    t['--side-bg'] = bg
    t['--side-text'] = t['--text-2']
    t['--side-strong'] = t['--text']
    t['--side-dim'] = t['--text-3']
    t['--side-hover'] = t['--n-hover']
    t['--side-border'] = t['--n-border']
    t['--side-card'] = elev
    t['--side-card-border'] = t['--n-border']
    t['--side-active-bg'] = primary
    t['--side-active-text'] = onBrand(primary)
    t['--logo-ink'] = mode === 'light' ? (contrast(primary, bg) >= 3 ? primary : ink) : t['--text']
    t['--logo-star'] = ensureContrast(accent, bg, 1.9, mode === 'light' ? INK : WHITE)
  }
  return t
}
