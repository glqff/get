<script setup lang="ts">
/**
 * 登录 / 注册（两个路由共用这一页）。
 * 左栏不放宣传图，而是把产品演一遍：一句提问被敲出来 → 取数 → 给出答案，指标 / 明细 / 分析三个示例轮着来。
 * 示例都是写在页面里的假数据（卡片上标着「示例数据」），不查后端。
 * 画法沿用海报那一套：主色平铺，色块是主色往搭配色靠的两档，不用渐变。底上两道弧线和答案角上的四角星取自标志，
 * 左栏右边缘切成一道斜线，倾斜方向和标志里斜体的 GET 一致。
 */
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ArrowRight, Eye, EyeOff, LoaderCircle } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import BrandMark from '@/components/ui/BrandMark.vue'
import { toast } from '@/components/ui/toast'

const auth = useAuth()
const route = useRoute()
const router = useRouter()
const isRegister = computed(() => !!route.meta.register)
const busy = ref(false)
const form = reactive({ account: '', username: '', email: '', displayName: '', password: '' })

/** 和首页海报同一套问候语 */
const hello = computed(() => {
  if (isRegister.value) return '欢迎加入'
  const h = new Date().getHours()
  const g = h < 5 ? '夜深了' : h < 11 ? '早上好' : h < 13 ? '中午好' : h < 18 ? '下午好' : '晚上好'
  return g + '，欢迎回来'
})

// ---------------- 密码：可以点开看自己输了什么 ----------------
const showPw = ref(false)
const pwEl = ref<HTMLInputElement | null>(null)
/** 给读屏用：只在点了按钮之后才有内容 */
const pwSaid = ref('')
const caps = ref(false)

async function togglePw() {
  const el = pwEl.value
  const from = el ? el.selectionStart : null
  const to = el ? el.selectionEnd : null
  showPw.value = !showPw.value
  pwSaid.value = showPw.value ? '密码已显示' : '密码已隐藏'
  await nextTick()
  if (!el) return
  el.focus()
  // 输入框换类型后，有的浏览器会把光标丢回开头：放回原来的位置，接着输不受影响
  try {
    if (from !== null && to !== null) el.setSelectionRange(from, to)
  } catch {
    /* 个别浏览器刚换完类型时不让设光标，不影响使用 */
  }
}
/** 浏览器自动填充时也会派发 keydown，但那不是真的键盘事件，没有 getModifierState */
function onCaps(e: KeyboardEvent) {
  caps.value = typeof e.getModifierState === 'function' && e.getModifierState('CapsLock')
}
watch(isRegister, () => {
  showPw.value = false
  pwSaid.value = ''
  caps.value = false
})

async function submit() {
  if (busy.value) return
  if (isRegister.value) {
    if (!form.username || !form.email || !form.displayName || !form.password) return toast.warning('请把注册信息填写完整')
    if (form.password.length < 6) return toast.warning('密码至少 6 位')
  } else if (!form.account || !form.password) {
    return toast.warning('请输入账号和密码')
  }
  // 真要提交了就把密码收起来：明文不留在屏幕上，浏览器也按密码框来记住它
  showPw.value = false
  busy.value = true
  try {
    if (isRegister.value) await auth.register({ username: form.username.trim(), email: form.email.trim(), displayName: form.displayName.trim(), password: form.password })
    else await auth.login(form.account.trim(), form.password)
    router.replace((route.query.redirect as string) || '/')
  } catch {
    /* 错误已由 http 层提示 */
  } finally {
    busy.value = false
  }
}

// ---------------- 左栏的演示 ----------------
interface Demo {
  key: 'metric' | 'detail' | 'analysis'
  /** 卡片左上角的意图 */
  label: string
  /** 下面切换按钮上的字 */
  chip: string
  q: string
  /** 卡片底部左边：口径 / 排序 / 依据 */
  note: string
  /** 接着可以问的问题 */
  next: string
  /** 给读屏的整段说明 */
  alt: string
}
const DEMOS: Demo[] = [
  {
    key: 'metric', label: '指标', chip: '问指标', q: '最近 7 天的工单量是多少？',
    note: '口径：按创建时间统计，工单号去重', next: '按渠道拆开看',
    alt: '示例：提问「最近 7 天的工单量是多少？」，回答 12,846 单，较前 7 天多 6.3%，附一张按天的柱状图、统计口径和接着可以问的问题。数字是示例数据。',
  },
  {
    key: 'detail', label: '明细', chip: '要明细', q: '昨天退款金额最高的 3 笔订单',
    note: '排序：按退款金额从高到低', next: '这几笔的退款原因',
    alt: '示例：提问「昨天退款金额最高的 3 笔订单」，回答一张三行的明细表，附排序方式和接着可以问的问题。内容是示例数据。',
  },
  {
    key: 'analysis', label: '分析', chip: '做分析', q: '为什么上周退款率升高了？',
    note: '依据：按退款原因拆解后的贡献', next: '按仓库看发货时效',
    alt: '示例：提问「为什么上周退款率升高了？」，回答一张趋势图和两条结论，附分析依据和接着可以问的问题。内容是示例数据。',
  },
]
const METRIC = { value: 12846, unit: '单', delta: '较前 7 天 +6.3%', bars: [62, 71, 58, 80, 74, 66, 100] }
const DETAIL = {
  cols: ['订单', '商家', '退款金额'],
  rows: [['示例订单 A', '示例商家甲', '¥ 1,280.00'], ['示例订单 B', '示例商家乙', '¥ 960.50'], ['示例订单 C', '示例商家丙', '¥ 745.00']],
}
const FINDINGS = ['退款率从 2.1% 升到 2.9%', '六成来自「物流超时」']

const idx = ref(0)
const demo = computed(() => DEMOS[idx.value])
const typed = ref('')
const phase = ref<'typing' | 'thinking' | 'answer'>('typing')
const count = ref(0)
/** 鼠标停在示例上、或正在用键盘选示例时先不换下一个，免得看到一半被切走 */
const paused = ref(false)
/** 系统设了「减少动态效果」：不打字、不轮播，直接摆出答案 */
const still = ref(false)

// 用定时器而不是 requestAnimationFrame：页面在后台时也能把这一轮走完，不会停在半截
let timers: number[] = []
let ticker = 0
function later(fn: () => void, ms: number) {
  timers.push(window.setTimeout(fn, ms))
}
function stop() {
  timers.forEach((t) => clearTimeout(t))
  timers = []
  clearInterval(ticker)
}
function play(i: number) {
  stop()
  idx.value = i
  const d = DEMOS[i]
  if (still.value) {
    typed.value = d.q
    phase.value = 'answer'
    count.value = METRIC.value
    return
  }
  typed.value = ''
  phase.value = 'typing'
  count.value = 0
  const chars = Array.from(d.q)
  let n = 0
  later(() => {
    ticker = window.setInterval(() => {
      typed.value = chars.slice(0, ++n).join('')
      if (n < chars.length) return
      clearInterval(ticker)
      later(() => {
        phase.value = 'thinking'
        later(showAnswer, 700)
      }, 320)
    }, 64)
  }, 380)
}
function showAnswer() {
  phase.value = 'answer'
  if (demo.value.key === 'metric') countUp()
  later(advance, 5200)
}
function countUp() {
  const t0 = Date.now()
  ticker = window.setInterval(() => {
    const p = Math.min(1, (Date.now() - t0) / 900)
    count.value = Math.round(METRIC.value * (1 - Math.pow(1 - p, 3)))
    if (p >= 1) clearInterval(ticker)
  }, 32)
}
function advance() {
  if (paused.value) {
    later(advance, 500)
    return
  }
  play((idx.value + 1) % DEMOS.length)
}

// 窄屏不显示左栏，定时器也就不用跑；这两个条件变了（拖窗口、改系统设置）就重新来
const wide = window.matchMedia('(min-width: 961px)')
const calm = window.matchMedia('(prefers-reduced-motion: reduce)')
function restart() {
  still.value = calm.matches
  if (wide.matches) play(idx.value)
  else stop()
}
onMounted(() => {
  restart()
  wide.addEventListener('change', restart)
  calm.addEventListener('change', restart)
})
onBeforeUnmount(() => {
  stop()
  wide.removeEventListener('change', restart)
  calm.removeEventListener('change', restart)
})
</script>

<template>
  <div class="login">
    <section class="hero">
      <!-- 标志里的两道轨道弧线，放大铺在底上：内容落在两道弧线之间，也就是标志里 GET 三个字母的位置 -->
      <svg class="orbits" viewBox="170 340 955 515" preserveAspectRatio="xMidYMid slice" aria-hidden="true">
        <path d="M458 471C560 420 700 372 820 356C890 347 938 362 948 398C952 420 940 446 915 470C916 440 900 412 860 398C780 372 640 398 458 471Z" />
        <path d="M458 471C560 420 700 372 820 356C890 347 938 362 948 398C952 420 940 446 915 470C916 440 900 412 860 398C780 372 640 398 458 471Z" transform="rotate(180 592 598)" />
      </svg>
      <div class="hero-in">
        <BrandMark :size="52" tone="poster" class="logo" />
        <div class="hero-mid">
          <h1 class="slogan">用一句话问数据</h1>
          <p class="lead">指标、明细、分析，一次给到图表、口径、建议和下一个该问的问题。</p>
          <div class="demo" :class="{ still }" @mouseenter="paused = true" @mouseleave="paused = false" @focusin="paused = true" @focusout="paused = false">
            <!-- 整块当一张图念给读屏：里面的字一直在变，逐字播报反而吵 -->
            <div class="stage" role="img" :aria-label="demo.alt">
              <div class="ask">
                <span class="ask-text">{{ typed }}<i v-if="phase === 'typing'" class="caret" /></span>
                <span class="ask-btn">提问 <ArrowRight /></span>
              </div>
              <div class="answer" :class="'is-' + phase">
                <svg class="spark" viewBox="998 366 117 120"><path d="M1057 366C1066 400 1082 416 1115 425C1082 434 1066 450 1057 486C1048 450 1032 434 998 425C1032 416 1048 400 1057 366Z" /></svg>
                <div class="answer-head"><span class="intent">{{ demo.label }}</span><span class="sample">示例数据</span></div>
                <div v-if="phase !== 'answer'" class="wait">
                  <span class="bone" style="width: 46%" /><span class="bone" style="width: 78%" /><span class="bone" style="width: 62%" />
                  <span class="wait-tip">{{ phase === 'thinking' ? '正在取数…' : '' }}</span>
                </div>
                <template v-else>
                  <div v-if="demo.key === 'metric'" class="body body-metric">
                    <div class="big">
                      <strong class="num">{{ count.toLocaleString('en-US') }}</strong><span class="unit">{{ METRIC.unit }}</span>
                      <span class="delta">{{ METRIC.delta }}</span>
                    </div>
                    <div class="bars"><i v-for="(h, i) in METRIC.bars" :key="i" :class="{ last: i === METRIC.bars.length - 1 }" :style="`height: ${h}%; --i: ${i}`" /></div>
                  </div>
                  <div v-else-if="demo.key === 'detail'" class="body body-detail">
                    <div class="tr th"><span v-for="c in DETAIL.cols" :key="c">{{ c }}</span></div>
                    <div v-for="(r, i) in DETAIL.rows" :key="i" class="tr" :style="`--i: ${i}`"><span v-for="(c, j) in r" :key="j">{{ c }}</span></div>
                  </div>
                  <div v-else class="body body-analysis">
                    <!-- 浅的一条是前一周，亮的一条是上周：后半段翘起来 -->
                    <svg class="trend" viewBox="0 0 204 80">
                      <path class="prev" pathLength="1" d="M4 54L36 52L68 55L100 51L132 54L164 52L196 53" />
                      <path class="cur" pathLength="1" d="M4 52L36 50L68 46L100 42L132 32L164 24L196 14" />
                      <rect class="dot" x="191" y="9" width="10" height="10" />
                    </svg>
                    <ul class="finds"><li v-for="(n, i) in FINDINGS" :key="n" :style="`--i: ${i}`">{{ n }}</li></ul>
                  </div>
                  <div class="answer-foot"><span class="note">{{ demo.note }}</span><span class="next">接着问：{{ demo.next }}</span></div>
                </template>
              </div>
            </div>
            <div class="chips" role="group" aria-label="换一个示例">
              <span class="chips-label">换个问法</span>
              <button v-for="(d, i) in DEMOS" :key="d.key" type="button" class="chip" :class="{ on: i === idx }" :aria-pressed="i === idx" @click="play(i)">{{ d.chip }}</button>
            </div>
          </div>
        </div>
        <p class="hero-foot">
          <span title="数据源以 MCP 方式接入：Doris、StarRocks、ClickHouse、MySQL、Hive，以及用 JDBC 连接的各类数据库">MCP 接入数据源</span>
          <span title="指标元数据可登记、可由 AI 读取 SQL 自动登记，缺失时自动生成">指标口径可登记</span>
          <span title="用户记忆库 + 大模型记忆库，评测驱动的自迭代">记忆与自迭代</span>
          <span title="先过滤再生成 SQL：行级权限、时间范围、敏感字段都有 Harness 把关">先过滤再生成 SQL</span>
        </p>
      </div>
    </section>

    <main class="panel">
      <form class="form" @submit.prevent="submit">
        <!-- 窄屏不显示左栏，这里补一个标志 -->
        <BrandMark :size="40" class="form-logo" />
        <p class="hello">{{ hello }}</p>
        <h2 class="form-title">{{ isRegister ? '注册账号' : '登录 GET' }}</h2>
        <p class="form-sub">{{ isRegister ? '第一个注册的账号会成为系统管理员，并获得一个个人空间。' : '使用用户名或邮箱登录。' }}</p>
        <template v-if="isRegister">
          <div class="field"><label for="u">用户名</label><input id="u" v-model="form.username" class="input" placeholder="字母开头，3-32 位" autocomplete="username" autocapitalize="off" autocorrect="off" spellcheck="false" /></div>
          <div class="field"><label for="e">邮箱</label><input id="e" v-model="form.email" class="input" type="email" placeholder="name@company.com" autocomplete="email" /></div>
          <div class="field"><label for="d">显示名</label><input id="d" v-model="form.displayName" class="input" placeholder="例如：张三" /></div>
        </template>
        <div v-else class="field"><label for="a">账号</label><input id="a" v-model="form.account" class="input" placeholder="用户名或邮箱" autocomplete="username" autocapitalize="off" autocorrect="off" spellcheck="false" /></div>
        <div class="field">
          <!-- 大写锁定的提示放在标签这一行的右边：出现、消失都不会把下面的输入框和按钮顶动 -->
          <div class="pw-label"><label class="label" for="p">密码</label><span class="caps" aria-live="polite">{{ caps ? '大写锁定已开启' : '' }}</span></div>
          <!-- 「显示密码」按钮排在输入框右边、不盖在输入框上：浏览器自己的钥匙图标（自动填充）在输入框里，两者不会叠在一起 -->
          <div class="pw">
            <input
              id="p" ref="pwEl" v-model="form.password" :type="showPw ? 'text' : 'password'" :placeholder="isRegister ? '至少 6 位' : '请输入密码'"
              :autocomplete="isRegister ? 'new-password' : 'current-password'" autocapitalize="off" autocorrect="off" spellcheck="false"
              @keydown="onCaps" @keyup="onCaps" @blur="caps = false"
            />
            <button type="button" class="pw-eye" :aria-label="showPw ? '隐藏密码' : '显示密码'" :title="showPw ? '隐藏密码' : '显示密码'" :aria-pressed="showPw" @click="togglePw">
              <EyeOff v-if="showPw" /><Eye v-else />
            </button>
          </div>
          <span class="sr-only" aria-live="polite">{{ pwSaid }}</span>
        </div>
        <button class="btn btn-primary btn-block go" type="submit" :disabled="busy">
          <LoaderCircle v-if="busy" class="spin" />{{ isRegister ? '注册并进入' : '登录' }}<ArrowRight v-if="!busy" />
        </button>
        <p class="switch">
          <template v-if="isRegister">已有账号？<RouterLink to="/login">去登录</RouterLink></template>
          <template v-else>还没有账号？<RouterLink to="/register">注册</RouterLink></template>
        </p>
      </form>
    </main>
  </div>
</template>

<style scoped>
/* --slant：左栏右边缘那道斜线，上端比下端多伸出去的宽度 */
.login {
  --slant: clamp(60px, min(20vh, 11vw), 200px);
  display: grid; grid-template-columns: minmax(0, 1.2fr) minmax(0, 1fr); grid-template-rows: minmax(0, 1fr);
  height: 100vh; min-height: 560px; overflow: hidden; background: var(--bg);
}

/* ---------------- 左栏 ---------------- */
.hero {
  position: relative; z-index: 1; display: flex; flex-direction: column; min-width: 0; overflow: hidden;
  margin-right: calc(var(--slant) * -1); background: var(--poster-a); color: var(--on-poster-a);
  clip-path: polygon(0 0, 100% 0, calc(100% - var(--slant)) 100%, 0 100%);
}
.orbits { position: absolute; inset: 0; width: 100%; height: 100%; fill: var(--poster-c); }
/* 右边多留一个 --slant：内容不会跑到斜线外面去 */
.hero-in {
  position: relative; flex: 1; min-height: 0; display: flex; flex-direction: column;
  padding: clamp(22px, 5vh, 52px) calc(var(--slant) + 24px) clamp(18px, 4vh, 40px) clamp(28px, 5vw, 76px);
}
.logo { margin-left: -4px; }
.hero-mid { flex: 1; min-height: 0; display: flex; flex-direction: column; justify-content: center; padding: 14px 0; }
.slogan { font-size: clamp(30px, min(3.8vw, 6vh), 62px); line-height: 1.12; font-weight: 800; letter-spacing: -0.02em; }
.lead { margin-top: clamp(8px, 1.6vh, 14px); max-width: 31em; font-size: clamp(13.5px, 1.05vw, 17px); line-height: 1.75; opacity: .92; }
/*
 * 演示区整块跟着窗口等比例放大缩小：这里定一个字号（窗口越大越大，矮窗口按高度收），
 * 里面的尺寸全用 em，大屏上不会缩在角落里，小屏上也放得下。
 */
.demo { margin-top: clamp(16px, 3.4vh, 34px); font-size: clamp(12.5px, min(0.98vw, 1.72vh), 20px); width: min(100%, 38em); }

/* 提问框：和首页海报里那个同一个样子，只是这里的字是自己敲出来的 */
.ask { display: flex; height: 3.3em; border-radius: var(--radius); overflow: hidden; background: var(--poster-field); color: var(--on-poster-field); }
.ask-text { flex: 1; min-width: 0; display: flex; align-items: center; padding: 0 1.1em; font-size: 1.04em; white-space: nowrap; overflow: hidden; }
.caret { flex-shrink: 0; width: 2px; height: 1.2em; margin-left: 2px; background: currentColor; animation: lg-blink 1s steps(1) infinite; }
.ask-btn { flex-shrink: 0; display: inline-flex; align-items: center; gap: .43em; padding: 0 1.3em; background: var(--poster-btn); color: var(--on-poster-btn); font-weight: 700; }
.ask-btn svg { width: 1.07em; height: 1.07em; }

/* 答案卡片：高度固定，三个示例切换时下面的东西不跳 */
.answer { position: relative; display: flex; flex-direction: column; height: 15em; margin-top: .72em; padding: 1em 1.15em .86em; border-radius: var(--radius-lg); background: var(--poster-b); }
/* 卡片右上角的四角星：标志里那颗；答案出来时闪一下 */
.spark { position: absolute; top: -1.07em; right: -1.07em; width: 2.14em; height: 2.14em; fill: var(--poster-ink); }
.is-answer .spark { animation: lg-twinkle .8s cubic-bezier(.2, .8, .2, 1); }
.answer-head { display: flex; align-items: center; justify-content: space-between; font-size: .86em; }
.intent { padding: .17em .75em; border-radius: var(--radius-sm); background: var(--poster-ink); color: var(--on-poster-ink); font-weight: 700; }
.sample { opacity: .78; }
.wait { flex: 1; display: flex; flex-direction: column; justify-content: center; gap: .8em; }
.bone { height: .72em; border-radius: .36em; background: color-mix(in srgb, var(--poster-ink) 22%, var(--poster-b)); }
.is-thinking .bone { animation: lg-pulse 1s ease-in-out infinite; }
.wait-tip { height: 1.5em; font-size: .86em; opacity: .88; }

.body { flex: 1; min-height: 0; display: flex; align-items: center; gap: 1.3em; padding: .57em 0; }
/* 指标：大数字 + 按天的柱子，最后一根（最近一天）用线条色点出来 */
.big { flex: 1; min-width: 0; }
.num { font-size: 2.86em; line-height: 1; font-weight: 800; letter-spacing: -0.02em; font-variant-numeric: tabular-nums; }
.unit { margin-left: .43em; opacity: .88; }
.delta { display: block; margin-top: .7em; font-size: .9em; opacity: .92; }
.bars { flex: 0 0 44%; height: 6.1em; display: flex; align-items: flex-end; gap: .43em; }
.bars i { flex: 1; border-radius: 4px 4px 0 0; background: color-mix(in srgb, var(--poster-ink) 42%, var(--poster-b)); transform-origin: bottom; animation: lg-grow .55s cubic-bezier(.2, .8, .2, 1) both; animation-delay: calc(var(--i) * 50ms); }
.bars i.last { background: var(--poster-ink); }
/* 明细：三行小表。三列的宽度写死成比例：每一行各是一个网格，按内容定宽的话表头和数据会对不齐 */
.body-detail { flex-direction: column; align-items: stretch; justify-content: center; gap: 0; padding: .3em 0; }
.tr { display: grid; grid-template-columns: 1.15fr 1.15fr 1fr; gap: .86em; padding: .38em 0; font-size: .9em; border-top: 1px solid color-mix(in srgb, var(--poster-ink) 24%, transparent); animation: lg-rise .4s ease-out both; animation-delay: calc(var(--i) * 110ms + 80ms); }
.tr span { min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
.tr span:last-child { text-align: right; font-weight: 600; font-variant-numeric: tabular-nums; }
.tr.th { border-top: none; padding-top: 0; font-size: .86em; opacity: .78; animation: none; }
.tr.th span:last-child { font-weight: 400; }
/* 分析：趋势线自己画出来，旁边两条结论 */
.trend { flex: 0 0 46%; min-width: 0; height: auto; overflow: visible; }
.trend path { fill: none; stroke-width: 2; stroke-linejoin: round; stroke-dasharray: 1; animation: lg-draw .9s ease-out both; }
.trend .prev { stroke: color-mix(in srgb, var(--poster-ink) 42%, var(--poster-b)); }
.trend .cur { stroke: var(--poster-ink); animation-delay: .15s; }
.trend .dot { fill: var(--poster-ink); transform-box: fill-box; transform-origin: center; animation: lg-pop .25s 1s ease-out both; }
.finds { flex: 1; min-width: 0; margin: 0; padding: 0; list-style: none; font-size: .9em; line-height: 1.5; }
.finds li { position: relative; padding-left: 1.1em; animation: lg-rise .4s ease-out both; animation-delay: calc(var(--i) * 140ms + 500ms); }
.finds li + li { margin-top: .6em; }
.finds li::before { content: ''; position: absolute; left: 0; top: .52em; width: .46em; height: .46em; background: var(--poster-ink); }
.answer-foot { display: flex; align-items: center; gap: .7em; padding-top: .72em; border-top: 1px solid color-mix(in srgb, var(--poster-ink) 24%, transparent); font-size: .86em; animation: lg-rise .4s .45s ease-out both; }
.note { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; opacity: .88; }
.next { flex-shrink: 0; padding: .25em .85em; border: 1px solid color-mix(in srgb, var(--on-poster-a) 45%, transparent); border-radius: var(--radius-pill); white-space: nowrap; }

.chips { display: flex; align-items: center; flex-wrap: wrap; gap: .6em; margin-top: 1em; font-size: .9em; }
.chips-label { margin-right: .15em; opacity: .82; }
.chip { border: 1px solid color-mix(in srgb, var(--on-poster-a) 38%, transparent); background: transparent; color: var(--on-poster-a); border-radius: var(--radius-pill); padding: .4em 1.05em; font-size: inherit; cursor: pointer; transition: background .15s, color .15s, border-color .15s; }
.chip:hover, .chip:focus-visible, .chip.on { outline: none; background: var(--poster-field); color: var(--on-poster-field); border-color: var(--poster-field); }
.chip:focus-visible { box-shadow: 0 0 0 3px color-mix(in srgb, var(--on-poster-a) 45%, transparent); }
.hero-foot { display: flex; flex-wrap: wrap; row-gap: 4px; font-size: 12.5px; opacity: .86; }
.hero-foot span + span::before { content: '·'; margin: 0 9px; opacity: .6; }

/* 系统设了「减少动态效果」：所有元素直接停在画完的样子 */
.still * { animation: none !important; }

/* 关键帧只写起点：终点就是元素本来的样子，动画关掉时也是完整的 */
@keyframes lg-blink { 50% { opacity: 0; } }
@keyframes lg-pulse { 50% { opacity: .45; } }
@keyframes lg-grow { from { transform: scaleY(0); } }
@keyframes lg-rise { from { opacity: 0; transform: translateY(6px); } }
@keyframes lg-draw { from { stroke-dashoffset: 1; } }
@keyframes lg-pop { from { opacity: 0; transform: scale(0); } }
@keyframes lg-twinkle { 0% { transform: scale(.4) rotate(-90deg); } 60% { transform: scale(1.3) rotate(0deg); } 100% { transform: scale(1) rotate(0deg); } }

/* ---------------- 右栏：表单直接落在页面底色上，不再套一层卡片 ---------------- */
/* 表单用 margin: auto 居中：内容比窗口高时（窗口很矮、注册字段多）能滚到最上面 */
.panel { display: flex; min-width: 0; overflow-y: auto; padding: 32px 32px 32px calc(var(--slant) + 32px); }
.form { margin: auto; width: clamp(340px, 26vw, 400px); max-width: 100%; }
.form-logo { display: none; margin: 0 0 22px -4px; }
.hello { color: var(--text-3); font-size: calc(var(--fs) + 0.5px); }
.form-title { margin-top: 4px; font-size: calc(26px * var(--scale)); line-height: 1.2; font-weight: 800; }
.form-sub { margin: 8px 0 24px; color: var(--text-3); font-size: calc(var(--fs) + 0.5px); line-height: 1.6; }
.form .field { margin-bottom: 16px; }
.form .input { height: calc(42px * var(--scale)); font-size: calc(var(--fs) + 1px); }

.pw-label { display: flex; align-items: baseline; justify-content: space-between; gap: 10px; }
.caps { color: var(--orange-text); font-size: calc(var(--fs) - 1px); white-space: nowrap; }
/* 密码框和「显示密码」按钮拼成一个控件：外框、焦点环画在外层 */
.pw { display: flex; height: calc(42px * var(--scale)); border: 1px solid var(--border); border-radius: var(--radius); background: var(--bg-input); transition: border-color .15s, box-shadow .15s; }
.pw:focus-within { border-color: var(--primary); box-shadow: var(--ring); }
.pw input { flex: 1; min-width: 0; height: 100%; padding: 0 11px; border: none; outline: none; background: transparent; color: var(--text); font-size: calc(var(--fs) + 1px); border-radius: var(--radius) 0 0 var(--radius); }
.pw input::placeholder { color: var(--text-4); }
/* Edge 自带一个显示密码的按钮，和这里的重复了 */
.pw input::-ms-reveal, .pw input::-ms-clear { display: none; }
.pw-eye { flex-shrink: 0; display: inline-flex; align-items: center; justify-content: center; width: calc(42px * var(--scale)); border: none; border-left: 1px solid var(--divider); border-radius: 0 var(--radius) var(--radius) 0; background: transparent; color: var(--text-3); cursor: pointer; transition: background .15s, color .15s; }
.pw-eye:hover { background: var(--bg-hover); color: var(--text); }
.pw-eye:focus-visible { outline: none; box-shadow: inset 0 0 0 2px var(--primary); }
.pw-eye[aria-pressed="true"] { color: var(--primary-text); }
.pw-eye svg { width: 17px; height: 17px; }
.sr-only { position: absolute; width: 1px; height: 1px; margin: -1px; padding: 0; overflow: hidden; clip: rect(0 0 0 0); white-space: nowrap; border: 0; }

.go { height: calc(44px * var(--scale)); margin-top: 8px; font-size: calc(var(--fs) + 2px); font-weight: 700; }
.switch { margin-top: 18px; text-align: center; color: var(--text-3); }

/* ---------------- 跟着窗口变 ---------------- */
/* 窗口矮：先收掉底下那行关键词，再收掉说明文字 */
@media (max-height: 720px) { .hero-foot { display: none; } }
@media (max-height: 640px) { .lead { display: none; } }
/* 窗口不够宽：两栏对半分，斜线收窄，给表单留够地方 */
@media (max-width: 1200px) {
  .login { --slant: clamp(40px, 7vw, 84px); grid-template-columns: minmax(0, 1fr) minmax(0, 1fr); }
  .panel { padding: 24px 24px 24px calc(var(--slant) + 24px); }
}
/* 再窄就只留表单，上面补一个标志 */
@media (max-width: 960px) {
  .login { grid-template-columns: minmax(0, 1fr); height: auto; min-height: 100vh; overflow: visible; }
  .hero { display: none; }
  .panel { padding: 24px; }
  .form-logo { display: block; }
}
</style>
