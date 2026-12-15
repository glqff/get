<script setup lang="ts">
/**
 * 主题设置：外观（系统/浅色/深色）、配色（六组预置 + 自己选两个颜色）、布局（左右 / 上下导航）、导航栏样式、字号、字体、圆角。改动即时生效并保存。
 * 缩略图和色块都用配色本身的颜色来画，选哪组就是哪组的样子；缩略图里导航的位置跟着当前布局走。
 */
import { computed, reactive, watch } from 'vue'
import { Check, Pipette, RotateCcw } from 'lucide-vue-next'
import Drawer from '@/components/ui/Drawer.vue'
import { FONTS, LAYOUTS, NAVS, RADII, SIZES, THEMES, prefs, resetPrefs, resolvedTheme, startCustom, tokensFor, type ThemeMode } from '@/stores/ui'
import { CUSTOM, PALETTES, ROLES, ROLE_LABEL, duoOf, findPalette, isHex, normHex, type Duo, type Mode, type NavStyle, type Role } from '@/theme/palette'
import { copyText } from '@/utils/format'

defineProps<{ open: boolean }>()
const emit = defineEmits<{ close: [] }>()

// ---------------- 缩略图：一个缩小的界面（导航栏 + 柱子 + 圆点 + 卡片） ----------------
function mockVars(mode: Mode, nav: NavStyle = prefs.nav) {
  const t = tokensFor(mode, nav)
  return {
    '--m-bg': t['--n-bg'], '--m-elev': t['--n-elev'], '--m-border': t['--n-border'], '--m-primary': t['--primary'], '--m-accent': t['--accent'],
    '--m-side': t['--side-bg'], '--m-side-line': t['--side-dim'], '--m-side-on': t['--side-active-bg'], '--m-side-border': t['--side-border'],
  }
}
const mock = computed<Record<Mode, Record<string, string>>>(() => ({ light: mockVars('light'), dark: mockVars('dark') }))
const navMock = computed<Record<NavStyle, Record<string, string>>>(() => ({
  color: mockVars(resolvedTheme.value, 'color'), light: mockVars(resolvedTheme.value, 'light'),
}))
function panes(v: ThemeMode): Mode[] {
  return v === 'system' ? ['light', 'dark'] : [v]
}

// ---------------- 配色 ----------------
function palVars(d: Duo) {
  return { '--pa': d.main, '--pb': d.second }
}
const editable = computed(() => prefs.preset === CUSTOM)
/** 当前配色的两张色卡 */
const chips = computed(() => {
  const p = findPalette(prefs.preset)
  return ROLES.map((role) => {
    const sw = p?.swatches.find((x) => x.role === role)
    return { role, roleLabel: ROLE_LABEL[role], name: sw?.name || '', hex: (sw?.hex || prefs.custom[role]).toUpperCase() }
  })
})

/** 自选时色号输入框里正在敲的内容：敲到一半不是合法色号，不能直接写进偏好 */
const draft = reactive<Duo>({ ...prefs.custom })
watch(() => ({ ...prefs.custom }), (c) => {
  for (const r of ROLES) if (normHex(draft[r], '') !== normHex(c[r])) draft[r] = c[r].toUpperCase()
}, { immediate: true })

function setCustom(role: Role, v: string) {
  if (!isHex(v)) return
  prefs.custom[role] = normHex(v)
}
function onHex(role: Role, e: Event) {
  const v = (e.target as HTMLInputElement).value.trim()
  draft[role] = v
  setCustom(role, v.startsWith('#') ? v : '#' + v)
}
function onPick(role: Role, e: Event) {
  setCustom(role, (e.target as HTMLInputElement).value)
}
</script>

<template>
  <Drawer :open="open" title="主题设置" subtitle="外观、配色、布局、导航栏、字号、字体和圆角。改动即时生效，并跟着账号走。" width="460px" @close="emit('close')">
    <section class="ts-sec">
      <div class="ts-label">外观</div>
      <div class="ts-grid three" role="radiogroup" aria-label="外观">
        <button v-for="t in THEMES" :key="t.value" class="ts-card" :class="{ on: prefs.theme === t.value }" role="radio" :aria-label="t.label" :aria-checked="prefs.theme === t.value" @click="prefs.theme = t.value">
          <span class="mock" :class="{ split: t.value === 'system' }">
            <span v-for="m in panes(t.value)" :key="m" class="mock-pane" :class="[m, { top: prefs.layout === 'top' }]" :style="mock[m]">
              <span class="mock-side"><i class="on" /><i /><i /><i /></span>
              <span class="mock-main"><span class="mock-bars"><b /><b /><b /><b /></span><span class="mock-dot" /><span class="mock-block" /></span>
            </span>
          </span>
          <span class="ts-name">{{ t.label }}</span>
          <span v-if="prefs.theme === t.value" class="ts-check"><Check /></span>
        </button>
      </div>
    </section>

    <section class="ts-sec">
      <div class="ts-label">配色 <span class="ts-hint">每组两个颜色：主色和搭配色</span></div>
      <div class="ts-grid three" role="radiogroup" aria-label="配色">
        <button v-for="p in PALETTES" :key="p.value" class="ts-card" :class="{ on: prefs.preset === p.value }" role="radio" :aria-label="p.label" :aria-checked="prefs.preset === p.value" @click="prefs.preset = p.value">
          <span class="pal" :style="palVars(duoOf(p))"><i class="pal-a" /><i class="pal-b" /></span>
          <span class="ts-name">{{ p.label }}</span>
          <span v-if="prefs.preset === p.value" class="ts-check"><Check /></span>
        </button>
        <button class="ts-card" :class="{ on: editable }" role="radio" aria-label="自己选" :aria-checked="editable" @click="startCustom">
          <span class="pal" :style="palVars(prefs.custom)"><i class="pal-a" /><i class="pal-b" /><span class="pal-pen"><Pipette /></span></span>
          <span class="ts-name">自己选</span>
          <span v-if="editable" class="ts-check"><Check /></span>
        </button>
      </div>

      <!-- 当前配色的两张色卡：预置配色点色号可以复制；「自己选」时点色块选颜色，或者直接填色号 -->
      <div class="chips">
        <div v-for="c in chips" :key="c.role" class="chip">
          <label class="chip-color" :class="{ pick: editable }" :style="{ background: c.hex }" :title="editable ? '点击选颜色' : undefined">
            <input v-if="editable" type="color" :value="normHex(c.hex)" :aria-label="'选择' + c.roleLabel" @input="onPick(c.role, $event)" />
          </label>
          <div class="chip-meta">
            <div class="chip-role">{{ c.roleLabel }}</div>
            <div v-if="c.name" class="chip-name ellipsis" :title="c.name">{{ c.name }}</div>
            <input
              v-if="editable" class="input input-sm mono chip-input" :value="draft[c.role]" maxlength="7" spellcheck="false"
              :aria-label="c.roleLabel + '色号'" :class="{ bad: !isHex(draft[c.role]) }" @input="onHex(c.role, $event)" @blur="draft[c.role] = prefs.custom[c.role].toUpperCase()"
            />
            <button v-else class="chip-hex" title="复制色号" @click="copyText(c.hex, '色号已复制')">{{ c.hex }}</button>
          </div>
        </div>
      </div>
      <p v-if="editable" class="ts-tip">主色用在导航栏、按钮和选中项；搭配色是压在主色上的文字和选中项的颜色，通常选白色或一个亮色。颜色太浅或太深时，文字和按钮会自动调到看得清。</p>
    </section>

    <section class="ts-sec">
      <div class="ts-label">布局 <span class="ts-hint">导航放在左边还是顶部</span></div>
      <div class="ts-grid three" role="radiogroup" aria-label="布局">
        <button v-for="l in LAYOUTS" :key="l.value" class="ts-card" :class="{ on: prefs.layout === l.value }" role="radio" :aria-label="l.label" :aria-checked="prefs.layout === l.value" @click="prefs.layout = l.value">
          <span class="mock">
            <span class="mock-pane" :class="{ top: l.value === 'top' }" :style="navMock[prefs.nav]">
              <span class="mock-side"><i class="on" /><i /><i /><i /></span>
              <span class="mock-main"><span class="mock-bars"><b /><b /><b /><b /></span><span class="mock-dot" /><span class="mock-block" /></span>
            </span>
          </span>
          <span class="ts-name">{{ l.label }}</span>
          <span v-if="prefs.layout === l.value" class="ts-check"><Check /></span>
        </button>
      </div>
    </section>

    <section class="ts-sec">
      <div class="ts-label">导航栏</div>
      <div class="ts-grid three" role="radiogroup" aria-label="导航栏">
        <button v-for="n in NAVS" :key="n.value" class="ts-card" :class="{ on: prefs.nav === n.value }" role="radio" :aria-label="'导航栏 ' + n.label" :aria-checked="prefs.nav === n.value" @click="prefs.nav = n.value">
          <span class="mock">
            <span class="mock-pane" :class="{ top: prefs.layout === 'top' }" :style="navMock[n.value]">
              <span class="mock-side"><i class="on" /><i /><i /><i /></span>
              <span class="mock-main"><span class="mock-bars"><b /><b /><b /><b /></span><span class="mock-dot" /><span class="mock-block" /></span>
            </span>
          </span>
          <span class="ts-name">{{ n.label }}</span>
          <span v-if="prefs.nav === n.value" class="ts-check"><Check /></span>
        </button>
      </div>
    </section>

    <section class="ts-sec">
      <div class="ts-label">字号</div>
      <div class="ts-grid three" role="radiogroup" aria-label="字号">
        <button v-for="z in SIZES" :key="z.value" class="ts-card" :class="{ on: prefs.size === z.value }" role="radio" :aria-label="z.label" :aria-checked="prefs.size === z.value" @click="prefs.size = z.value">
          <span class="aa" :style="{ fontSize: z.px + 'px' }">文字 Aa</span>
          <span class="ts-name">{{ z.label }}</span>
          <span v-if="prefs.size === z.value" class="ts-check"><Check /></span>
        </button>
      </div>
    </section>

    <section class="ts-sec">
      <div class="ts-label">字体</div>
      <div class="ts-grid three" role="radiogroup" aria-label="字体">
        <button v-for="f in FONTS" :key="f.value" class="ts-card" :class="{ on: prefs.font === f.value }" role="radio" :aria-label="f.label" :aria-checked="prefs.font === f.value" @click="prefs.font = f.value">
          <span class="aa" :style="{ fontFamily: f.family }">Aa</span>
          <span class="ts-name">{{ f.label }}</span>
          <span v-if="prefs.font === f.value" class="ts-check"><Check /></span>
        </button>
      </div>
    </section>

    <section class="ts-sec">
      <div class="ts-label">圆角</div>
      <div class="ts-grid six" role="radiogroup" aria-label="圆角">
        <button v-for="r in RADII" :key="r.value" class="ts-card" :class="{ on: prefs.radius === r.value }" role="radio" :aria-label="'圆角 ' + r.label" :aria-checked="prefs.radius === r.value" :title="r.label" @click="prefs.radius = r.value">
          <span class="corner"><span :style="{ borderTopLeftRadius: (r.value === 'default' ? 14 : r.px * 1.6) + 'px' }" /></span>
          <span class="ts-name">{{ r.label }}</span>
          <span v-if="prefs.radius === r.value" class="ts-check"><Check /></span>
        </button>
      </div>
    </section>

    <template #footer>
      <button class="btn" @click="resetPrefs"><RotateCcw /> 恢复默认</button>
      <button class="btn btn-primary" @click="emit('close')">完成</button>
    </template>
  </Drawer>
</template>

<style scoped>
/* 面板里的文字全部走全局的字体、字号和文字色变量，换字体、换字号、换配色时一起变 */
.ts-sec { margin-bottom: 22px; }
.ts-label { font-size: calc(var(--fs) + 1px); color: var(--text); font-weight: 650; margin-bottom: 10px; display: flex; align-items: baseline; gap: 8px; }
.ts-hint { font-size: calc(var(--fs) - 1px); color: var(--text-3); font-weight: 400; }
.ts-tip { font-size: calc(var(--fs) - 1px); color: var(--text-3); line-height: 1.6; margin-top: 10px; }
.ts-grid { display: grid; gap: 12px 10px; }
.ts-grid.three { grid-template-columns: repeat(3, 1fr); }
.ts-grid.six { grid-template-columns: repeat(6, 1fr); }
.ts-card { position: relative; display: flex; flex-direction: column; gap: 6px; padding: 0; border: none; background: transparent; cursor: pointer; text-align: left; min-width: 0; }
.ts-card > .mock, .ts-card > .pal, .ts-card > .aa, .ts-card > .corner {
  border: 1.5px solid var(--border); border-radius: var(--radius-md); transition: border-color .15s, box-shadow .15s; display: flex;
}
.ts-card.on > .mock, .ts-card.on > .pal, .ts-card.on > .aa, .ts-card.on > .corner { border-color: var(--primary); box-shadow: var(--ring); }
.ts-card:hover > :first-child { border-color: var(--border-strong); }
.ts-card.on:hover > :first-child { border-color: var(--primary); }
.ts-card:focus-visible { outline: none; }
.ts-card:focus-visible > :first-child { box-shadow: var(--ring); }
.ts-name { font-size: calc(var(--fs) - 0.5px); color: var(--text-2); text-align: center; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.ts-card.on .ts-name { color: var(--text); font-weight: 600; }
.ts-check { position: absolute; top: -6px; right: -6px; width: 18px; height: 18px; border-radius: 50%; background: var(--primary); color: var(--on-primary); display: flex; align-items: center; justify-content: center; border: 2px solid var(--bg-elev); }
.ts-check svg { width: 11px; height: 11px; stroke-width: 3; }
.aa { height: 46px; align-items: center; justify-content: center; font-size: 17px; background: var(--bg-elev); color: var(--text); }
.corner { height: 40px; align-items: flex-end; justify-content: flex-end; padding: 0; overflow: hidden; background: var(--bg-elev); }
.corner > span { width: 58%; height: 58%; border-top: 2px solid var(--text-3); border-left: 2px solid var(--text-3); }

/* 缩略图：颜色就是当前配色在该外观、该导航栏样式下的颜色 */
.mock { position: relative; height: 78px; overflow: hidden; }
.mock-pane { position: absolute; inset: 0; display: flex; background: var(--m-bg); }
.mock.split .mock-pane.dark { clip-path: polygon(100% 0, 100% 100%, 0 100%); }
.mock-side { width: 30%; display: flex; flex-direction: column; gap: 5px; padding: 9px 7px; background: var(--m-side); border-right: 1px solid var(--m-side-border); }
.mock-side i { height: 4px; border-radius: 2px; display: block; background: var(--m-side-line); opacity: .7; }
.mock-side i.on { height: 7px; background: var(--m-side-on); opacity: 1; }
.mock-side i:nth-child(3) { width: 70%; }
.mock-main { flex: 1; display: grid; grid-template-columns: 1fr auto; grid-template-rows: 1fr 1fr; gap: 6px; padding: 9px 8px; }
.mock-bars { display: flex; align-items: flex-end; gap: 3px; }
.mock-bars b { width: 6px; display: block; background: var(--m-primary); }
.mock-bars b:nth-child(1) { height: 45%; } .mock-bars b:nth-child(2) { height: 100%; } .mock-bars b:nth-child(3) { height: 70%; } .mock-bars b:nth-child(4) { height: 85%; }
.mock-dot { width: 15px; height: 15px; border-radius: 50%; background: var(--m-accent); }
.mock-block { grid-column: 1 / 3; border-radius: 2px; background: var(--m-elev); border: 1px solid var(--m-border); }
/* 上下导航：导航是顶上一条，菜单项横着排，选中的那一项是一颗药丸 */
.mock-pane.top { flex-direction: column; }
.mock-pane.top .mock-side { width: auto; height: 24%; flex-direction: row; align-items: center; gap: 4px; padding: 0 7px; border-right: none; border-bottom: 1px solid var(--m-side-border); }
.mock-pane.top .mock-side i { width: 10%; height: 3px; }
.mock-pane.top .mock-side i.on { width: 17%; height: 7px; border-radius: 4px; }

/* 配色色块：左边主色，右边搭配色，平涂 */
.ts-card > .pal { position: relative; height: 58px; display: grid; grid-template-columns: 64% 1fr; overflow: hidden; }
.pal i { display: block; }
.pal-a { background: var(--pa); }
.pal-b { background: var(--pb); }
.pal-pen { position: absolute; left: 6px; bottom: 6px; width: 20px; height: 20px; border-radius: 50%; background: var(--bg-elev); color: var(--text-2); display: flex; align-items: center; justify-content: center; box-shadow: var(--shadow-sm); }
.pal-pen svg { width: 11px; height: 11px; }

/* 色卡：色块 + 用途 + 色名 + 色号 */
.chips { display: grid; grid-template-columns: repeat(2, 1fr); gap: 10px; margin-top: 14px; }
.chip { border: 1px solid var(--border); border-radius: var(--radius-md); overflow: hidden; background: var(--bg-elev); min-width: 0; }
.chip-color { display: block; position: relative; height: 44px; border-bottom: 1px solid var(--border); }
.chip-color.pick { cursor: pointer; }
.chip-color input { position: absolute; inset: 0; width: 100%; height: 100%; opacity: 0; cursor: pointer; padding: 0; border: none; }
.chip-color.pick:focus-within { box-shadow: inset 0 0 0 2px var(--bg-elev), inset 0 0 0 4px var(--primary); }
.chip-meta { padding: 7px 9px 8px; display: flex; flex-direction: column; gap: 1px; min-width: 0; }
.chip-role { font-size: calc(var(--fs) - 2px); color: var(--text-3); }
.chip-name { font-size: calc(var(--fs) - 0.5px); color: var(--text); font-weight: 600; }
.chip-hex { align-self: flex-start; border: none; background: transparent; padding: 0; cursor: pointer; font-family: var(--mono); font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.chip-hex:hover { color: var(--primary-text); text-decoration: underline; }
.chip-input { margin-top: 3px; padding: 0 7px; text-transform: uppercase; }
.chip-input.bad { border-color: var(--red); }
</style>
