<script setup lang="ts">
/** 空间基础信息：名称、描述；危险区删除空间 */
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { AlertTriangle, Copy, LoaderCircle, RefreshCw, Save, Trash2 } from 'lucide-vue-next'
import { useAuth } from '@/stores/auth'
import { settingsApi, type SpaceInfo } from '@/api/settings'
import { confirm, toast } from '@/components/ui/toast'
import { copyText, fmtTime } from '@/utils/format'

const auth = useAuth()
const router = useRouter()

const loading = ref(true)
const failed = ref(false)
const saving = ref(false)
const deleting = ref(false)
const space = ref<SpaceInfo | null>(null)
const form = reactive({ name: '', description: '' })

const canEdit = computed(() => auth.can('space:edit'))
const canDelete = computed(() => auth.can('space:delete'))
const dirty = computed(() => !!space.value && (form.name !== space.value.name || form.description !== (space.value.description || '')))
const TYPE_LABEL: Record<string, string> = { team: '团队空间', personal: '个人空间' }

async function load() {
  loading.value = true
  failed.value = false
  try {
    const r = await settingsApi.space()
    space.value = r.space
    form.name = r.space?.name || ''
    form.description = r.space?.description || ''
  } catch {
    failed.value = true
  } finally {
    loading.value = false
  }
}

async function save() {
  if (!form.name.trim()) return toast.warning('空间名称不能为空')
  saving.value = true
  try {
    await settingsApi.updateSpace({ name: form.name.trim(), description: form.description.trim() })
    toast.success('已保存')
    await Promise.all([load(), auth.loadSpaces()])
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}

async function removeSpace() {
  if (!space.value) return
  const name = space.value.name
  const ok = await confirm({
    title: '删除空间',
    message: `将永久删除空间「${name}」以及其中的数据源配置、指标、记忆库、会话、收藏与报表，且无法恢复。`,
    danger: true,
    okText: '永久删除',
    requireText: name,
  })
  if (!ok) return
  deleting.value = true
  try {
    await settingsApi.deleteSpace()
    toast.success('空间已删除')
    await auth.leaveCurrentSpace()
    router.replace('/chat')
  } catch {
    /* 错误已提示 */
  } finally {
    deleting.value = false
  }
}

onMounted(load)
</script>

<template>
  <div class="basic">
    <div v-if="loading" class="card card-pad">
      <div class="skeleton" style="height: 16px; width: 180px; margin-bottom: 14px" />
      <div class="skeleton" style="height: 34px; margin-bottom: 12px" />
      <div class="skeleton" style="height: 76px" />
    </div>

    <div v-else-if="failed" class="card">
      <div class="empty">
        <div class="empty-icon"><AlertTriangle /></div>
        <div class="empty-title">空间信息加载失败</div>
        <button class="btn btn-sm" style="margin-top: 8px" @click="load"><RefreshCw /> 重试</button>
      </div>
    </div>

    <template v-else>
      <div class="card">
        <div class="card-head">
          <span>基础信息</span>
          <span class="tag">{{ TYPE_LABEL[space?.type || ''] || space?.type || '空间' }}</span>
        </div>
        <div class="card-body">
          <div v-if="!canEdit" class="notice notice-info">当前角色没有「修改空间基础信息」权限，以下内容只读。</div>
          <div class="field">
            <label for="space-name">空间名称 <span class="req">*</span></label>
            <input id="space-name" v-model="form.name" class="input" maxlength="64" placeholder="例如：商家运营分析" :disabled="!canEdit" />
          </div>
          <div class="field">
            <label for="space-desc">描述</label>
            <textarea id="space-desc" v-model="form.description" class="textarea" maxlength="512" placeholder="这个空间用来做什么、面向哪些人" :disabled="!canEdit" />
          </div>
          <div class="meta">
            <div>
              <div class="meta-label">空间 ID</div>
              <div class="row">
                <span class="mono small">{{ space?.id }}</span>
                <button class="icon-btn sm" title="复制空间 ID" @click="copyText(space?.id || '')"><Copy /></button>
              </div>
            </div>
            <div>
              <div class="meta-label">我的角色</div>
              <div class="small">{{ auth.roleCode || '-' }}<span v-if="auth.isSystemAdmin" class="tag tag-purple" style="margin-left: 6px">系统管理员</span></div>
            </div>
            <div>
              <div class="meta-label">创建时间</div>
              <div class="small">{{ fmtTime(space?.createdAt) }}</div>
            </div>
          </div>
          <div v-if="canEdit" class="row" style="margin-top: 16px">
            <button class="btn btn-primary" :disabled="saving || !dirty" @click="save">
              <LoaderCircle v-if="saving" class="spin" /><Save v-else /> 保存
            </button>
            <span v-if="dirty" class="small muted">有未保存的修改</span>
          </div>
        </div>
      </div>

      <div v-if="canDelete" class="card danger-zone">
        <div class="card-head"><span class="danger-text">危险区</span></div>
        <div class="card-body row" style="justify-content: space-between; gap: 16px">
          <div>
            <div class="bold">删除空间</div>
            <div class="small muted" style="margin-top: 2px">删除后，空间内的数据源配置、指标、记忆库、会话、收藏与报表都会被清除，且无法恢复。</div>
          </div>
          <button class="btn btn-danger-ghost" :disabled="deleting" @click="removeSpace">
            <LoaderCircle v-if="deleting" class="spin" /><Trash2 v-else /> 删除空间
          </button>
        </div>
      </div>
    </template>
  </div>
</template>

<style scoped>
.basic { max-width: 860px; display: flex; flex-direction: column; gap: 16px; }
.meta { display: grid; grid-template-columns: 1.6fr 1fr 1fr; gap: 14px; padding-top: 4px; }
.meta-label { font-size: calc(var(--fs) - 1.5px); color: var(--text-3); margin-bottom: 2px; }
.danger-zone { border-color: var(--red-soft); }
@media (max-width: 760px) {
  .meta { grid-template-columns: 1fr; }
}
</style>
