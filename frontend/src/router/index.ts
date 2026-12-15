import { createRouter, createWebHistory, RouteRecordRaw } from 'vue-router'
import { session } from '@/api/http'
import MainLayout from '@/layouts/MainLayout.vue'

/** meta.perm：进入页面所需权限点；meta.title：顶栏面包屑；meta.full：页面自己管理滚动 */
const routes: RouteRecordRaw[] = [
  { path: '/login', component: () => import('@/views/auth/LoginView.vue'), meta: { public: true } },
  { path: '/register', component: () => import('@/views/auth/LoginView.vue'), meta: { public: true, register: true } },
  {
    path: '/',
    component: MainLayout,
    children: [
      { path: '', redirect: '/home' },
      { path: 'home', component: () => import('@/views/home/HomeView.vue'), meta: { title: '首页' } },
      // 问数
      { path: 'chat', component: () => import('@/views/chat/ChatView.vue'), meta: { title: '智能问数', perm: 'chat:use', full: true } },
      { path: 'chat/:id', component: () => import('@/views/chat/ChatView.vue'), meta: { title: '智能问数', perm: 'chat:use', full: true } },
      { path: 'favorites', component: () => import('@/views/favorite/FavoritesView.vue'), meta: { title: '收藏夹', perm: 'favorite:use' } },
      { path: 'reports', component: () => import('@/views/report/ReportsView.vue'), meta: { title: '我的报表', perm: 'favorite:use' } },
      { path: 'reports/:id', component: () => import('@/views/report/ReportDetailView.vue'), meta: { title: '我的报表', perm: 'favorite:use' } },
      // 报表广场：空间里所有人发布的报表；从广场打开的报表走 /report-plaza/:id，返回时回到广场
      { path: 'report-plaza', component: () => import('@/views/report/ReportPlazaView.vue'), meta: { title: '报表广场', perm: 'favorite:use' } },
      { path: 'report-plaza/:id', component: () => import('@/views/report/ReportDetailView.vue'), meta: { title: '报表广场', perm: 'favorite:use' } },
      // 指标与数据
      { path: 'metrics', component: () => import('@/views/metric/MetricsView.vue'), meta: { title: '指标管理', perm: 'metric:view' } },
      { path: 'mcp', component: () => import('@/views/mcp/McpView.vue'), meta: { title: '数据源 · MCP', perm: 'datasource:view' } },
      // 知识
      { path: 'memory', component: () => import('@/views/memory/MemoryListView.vue'), meta: { title: '记忆库', perm: 'memory:view' } },
      { path: 'memory/:id', component: () => import('@/views/memory/MemoryDetailView.vue'), meta: { title: '记忆库', perm: 'memory:view' } },
      { path: 'vector-search', component: () => import('@/views/memory/VectorSearchView.vue'), meta: { title: '向量库查询', perm: 'memory:view' } },
      { path: 'skills', component: () => import('@/views/skill/SkillsView.vue'), meta: { title: 'Skills', perm: 'skill:view' } },
      { path: 'harness', component: () => import('@/views/harness/HarnessView.vue'), meta: { title: '数据过滤 Harness', perm: 'harness:view' } },
      // 评测
      { path: 'evals', component: () => import('@/views/eval/EvalTaskListView.vue'), meta: { title: '问数评测', perm: 'eval:view' } },
      { path: 'evals/:id', component: () => import('@/views/eval/EvalTaskDetailView.vue'), meta: { title: '问数评测', perm: 'eval:view' } },
      { path: 'annotations', component: () => import('@/views/eval/AnnotationView.vue'), meta: { title: '人工打标', perm: 'eval:view' } },
      { path: 'rsi', component: () => import('@/views/rsi/RsiView.vue'), meta: { title: 'RSI 自迭代', perm: 'eval:view' } },
      // 运营
      { path: 'channels', component: () => import('@/views/channel/ChannelsView.vue'), meta: { title: '消息通道', perm: 'channel:view' } },
      { path: 'files', component: () => import('@/views/file/FilesView.vue'), meta: { title: '文件中心', perm: 'file:view' } },
      { path: 'usage', component: () => import('@/views/usage/UsageView.vue'), meta: { title: '用量', perm: 'usage:view' } },
      // 空间配置：basic / members / models / agents
      { path: 'settings', redirect: '/settings/basic' },
      { path: 'settings/:tab', component: () => import('@/views/settings/SettingsView.vue'), meta: { title: '空间配置' } },
    ],
  },
  { path: '/:pathMatch(.*)*', redirect: '/' },
]

const router = createRouter({ history: createWebHistory(), routes })

router.beforeEach((to) => {
  if (!to.meta.public && !session.token) return { path: '/login', query: { redirect: to.fullPath } }
  if (to.meta.public && session.token) return '/'
  return true
})

export default router
