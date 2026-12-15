<script setup lang="ts">
/** 空间配置：基础信息 / 成员管理（角色权限）/ 模型管理 / Agent 配置。路由 /settings/:tab */
import { computed, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { Bot, Building2, Cpu, Users } from 'lucide-vue-next'
import BasicSettings from '@/components/settings/BasicSettings.vue'
import MembersSettings from '@/components/settings/MembersSettings.vue'
import ModelsSettings from '@/components/settings/ModelsSettings.vue'
import AgentsSettings from '@/components/settings/AgentsSettings.vue'

const route = useRoute()
const router = useRouter()

const TABS = [
  { key: 'basic', label: '基础信息', icon: Building2 },
  { key: 'members', label: '成员管理', icon: Users },
  { key: 'models', label: '模型管理', icon: Cpu },
  { key: 'agents', label: 'Agent 配置', icon: Bot },
]

const tab = computed(() => String(route.params.tab || 'basic'))

watch(tab, (t) => {
  if (!TABS.some((x) => x.key === t)) router.replace('/settings/basic')
}, { immediate: true })

function go(key: string) {
  if (key !== tab.value) router.replace('/settings/' + key)
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <div class="page-title">空间配置</div>
        <div class="page-sub">空间之间相互隔离：成员与权限、模型、Agent、数据源、指标、记忆库都按空间划分。</div>
      </div>
    </div>

    <div class="tabs" role="tablist" aria-label="空间配置">
      <button v-for="t in TABS" :key="t.key" role="tab" :aria-selected="tab === t.key" :class="{ active: tab === t.key }" @click="go(t.key)">
        <component :is="t.icon" />{{ t.label }}
      </button>
    </div>

    <BasicSettings v-if="tab === 'basic'" />
    <MembersSettings v-else-if="tab === 'members'" />
    <ModelsSettings v-else-if="tab === 'models'" />
    <AgentsSettings v-else-if="tab === 'agents'" />
  </div>
</template>
