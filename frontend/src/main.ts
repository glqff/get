import { createApp } from 'vue'
import { createPinia } from 'pinia'
import App from './App.vue'
import router from './router'
import { setUnauthorizedHandler, session } from './api/http'
import './styles/base.css'
import './stores/ui'

const app = createApp(App)
app.use(createPinia())
app.use(router)

setUnauthorizedHandler(() => {
  session.token = ''
  if (router.currentRoute.value.path !== '/login') {
    router.replace({ path: '/login', query: { redirect: router.currentRoute.value.fullPath } })
  }
})

// 平台重新部署后，还开着的旧页面去加载已经不存在的分包会失败：自动刷新一次拿到新版本（10 秒内只刷一次，避免反复刷新）
function reloadOnce(target?: string) {
  const key = 'get.reloadAt'
  let last = 0
  try { last = Number(sessionStorage.getItem(key) || 0) } catch { /* 无痕模式等 */ }
  if (Date.now() - last < 10000) return false
  try { sessionStorage.setItem(key, String(Date.now())) } catch { /* 同上 */ }
  if (target) window.location.assign(target)
  else window.location.reload()
  return true
}
window.addEventListener('vite:preloadError', (e) => {
  if (reloadOnce()) e.preventDefault()
})
const STALE_CHUNK = /Failed to fetch dynamically imported module|Importing a module script failed|error loading dynamically imported module/i
router.onError((err, to) => {
  if (STALE_CHUNK.test(String((err as any)?.message || err))) reloadOnce(to.fullPath)
})

app.mount('#app')
