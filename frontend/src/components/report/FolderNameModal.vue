<script setup lang="ts">
/** 报表广场：新建 / 重命名文件夹 */
import { nextTick, ref, watch } from 'vue'
import Modal from '@/components/ui/Modal.vue'
import { reportApi, type ReportFolder } from '@/api/report'

const props = defineProps<{
  open: boolean
  /** 传了就是重命名这个文件夹，不传是新建 */
  folder?: ReportFolder | null
}>()
const emit = defineEmits<{ close: []; saved: [folder: ReportFolder] }>()

const name = ref('')
const saving = ref(false)
const input = ref<HTMLInputElement | null>(null)

watch(() => props.open, async (v) => {
  if (!v) return
  name.value = props.folder?.name || ''
  saving.value = false
  await nextTick()
  input.value?.focus()
  input.value?.select()
})

const clean = () => name.value.trim().replace(/\s+/g, ' ')

async function save() {
  const n = clean()
  if (!n || saving.value) return
  if (props.folder && n === props.folder.name) {
    emit('close')
    return
  }
  saving.value = true
  try {
    const f = props.folder ? await reportApi.renameFolder(props.folder.id, n) : await reportApi.createFolder(n)
    emit('saved', f)
  } catch {
    // 出错时 http 层已经提示（比如重名）
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal
    :open="open" :title="folder ? '重命名文件夹' : '新建文件夹'" width="420px"
    :subtitle="folder ? '' : '文件夹在空间里共享，大家都能看到；报表作者或空间管理员可以把报表放进来。'"
    @close="emit('close')"
  >
    <label class="fn-label small" for="folder-name">文件夹名称</label>
    <input
      id="folder-name" ref="input" v-model="name" class="input" maxlength="40" autocomplete="off"
      placeholder="比如：客服周报、财务月报" @keydown.enter.prevent="save"
    />
    <p class="tiny muted fn-hint">最多 40 个字，同一个空间里不能重名。</p>
    <template #footer>
      <button class="btn" @click="emit('close')">取消</button>
      <button class="btn btn-primary" :disabled="!clean() || saving" @click="save">{{ saving ? '保存中…' : folder ? '保存' : '新建' }}</button>
    </template>
  </Modal>
</template>

<style scoped>
.fn-label { display: block; margin-bottom: 6px; color: var(--text-2); font-weight: 600; }
.fn-hint { margin: 6px 0 0; }
.input { width: 100%; }
</style>
