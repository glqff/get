<script setup lang="ts">
/** 报表广场：把一张报表移到某个文件夹（或移回广场首页）；也可以在这里顺手新建文件夹 */
import { computed, ref, watch } from 'vue'
import { Check, Compass, Folder, FolderPlus } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import { toast } from '@/components/ui/toast'
import { reportApi, type ReportFolder } from '@/api/report'

const props = defineProps<{
  open: boolean
  reportId: number | null
  reportTitle?: string
  /** 报表现在所在的文件夹；null = 广场首页 */
  current: number | null
  folders: ReportFolder[]
}>()
const emit = defineEmits<{
  close: []
  /** 移动完成：目标文件夹（null = 广场首页） */
  moved: [folder: { id: number; name: string } | null]
  /** 在弹窗里新建了文件夹（关掉弹窗后广场要刷新） */
  created: []
}>()

/** 0 = 广场首页 */
const pick = ref(0)
const list = ref<ReportFolder[]>([])
const newName = ref('')
const creating = ref(false)
const saving = ref(false)

watch(() => props.open, (v) => {
  if (!v) return
  pick.value = props.current || 0
  list.value = [...props.folders]
  newName.value = ''
  saving.value = false
})

const unchanged = computed(() => pick.value === (props.current || 0))

async function create() {
  const n = newName.value.trim().replace(/\s+/g, ' ')
  if (!n || creating.value) return
  creating.value = true
  try {
    const f = await reportApi.createFolder(n)
    list.value = [...list.value, f].sort((a, b) => a.name.localeCompare(b.name, 'zh-CN'))
    pick.value = f.id
    newName.value = ''
    emit('created')
  } catch {
    // http 层已提示
  } finally {
    creating.value = false
  }
}

async function save() {
  if (!props.reportId || saving.value) return
  if (unchanged.value) {
    emit('close')
    return
  }
  saving.value = true
  try {
    await reportApi.moveToFolder(props.reportId, pick.value || null)
    const f = list.value.find((x) => x.id === pick.value)
    toast.success(f ? `已移到「${f.name}」` : '已移出文件夹，回到广场首页')
    emit('moved', f ? { id: f.id, name: f.name } : null)
  } catch {
    // http 层已提示
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal :open="open" title="移动到文件夹" :subtitle="reportTitle ? `报表：${reportTitle}` : ''" width="460px" flush @close="emit('close')">
    <div class="mv-list" role="radiogroup" aria-label="目标文件夹">
      <button type="button" role="radio" class="mv-opt" :class="{ active: pick === 0 }" :aria-checked="pick === 0" aria-label="不放在文件夹里（广场首页）" @click="pick = 0">
        <span class="mv-ico home"><Compass /></span>
        <span class="mv-text"><b>不放在文件夹里</b><i>直接放在报表广场首页</i></span>
        <span v-if="current === null || current === 0" class="tag">现在在这里</span>
        <Check v-if="pick === 0" class="mv-check" />
      </button>
      <button
        v-for="f in list" :key="f.id" type="button" role="radio" class="mv-opt" :class="{ active: pick === f.id }" :aria-checked="pick === f.id"
        :aria-label="`${f.name}（${f.count} 张报表）`" @click="pick = f.id"
      >
        <span class="mv-ico"><Folder /></span>
        <span class="mv-text"><b class="ellipsis">{{ f.name }}</b><i>{{ f.count }} 张报表</i></span>
        <span v-if="current === f.id" class="tag">现在在这里</span>
        <Check v-if="pick === f.id" class="mv-check" />
      </button>
      <p v-if="!list.length" class="small muted mv-none">还没有文件夹，在下面新建一个。</p>
    </div>
    <div class="mv-new">
      <FolderPlus class="mv-new-ico" />
      <input v-model="newName" class="input input-sm" maxlength="40" placeholder="新文件夹名称" aria-label="新文件夹名称" @keydown.enter.prevent="create" />
      <button class="btn btn-sm" :disabled="!newName.trim() || creating" @click="create">{{ creating ? '新建中…' : '新建' }}</button>
    </div>
    <template #footer>
      <button class="btn" @click="emit('close')">取消</button>
      <button class="btn btn-primary" :disabled="unchanged || saving" @click="save">{{ saving ? '移动中…' : '移动' }}</button>
    </template>
  </Modal>
</template>

<style scoped>
.mv-list { display: flex; flex-direction: column; gap: 2px; padding: 8px; max-height: 360px; overflow: auto; }
.mv-opt {
  display: flex; align-items: center; gap: 10px; width: 100%; padding: 8px 10px; border: 1px solid transparent; border-radius: var(--radius-md);
  background: transparent; color: var(--text); text-align: left; cursor: pointer; min-width: 0;
}
.mv-opt:hover { background: var(--bg-hover); }
.mv-opt.active { background: var(--primary-soft); border-color: var(--primary-border, var(--primary)); }
.mv-opt:focus-visible { outline: none; box-shadow: var(--ring); }
.mv-ico { display: inline-flex; align-items: center; justify-content: center; width: 30px; height: 30px; border-radius: 8px; background: var(--bg-muted); color: var(--primary-text); flex-shrink: 0; }
.mv-ico.home { color: var(--text-3); }
.mv-ico svg { width: 16px; height: 16px; }
.mv-text { display: flex; flex-direction: column; flex: 1; min-width: 0; line-height: 1.4; }
.mv-text b { font-weight: 600; }
.mv-text i { font-style: normal; font-size: calc(var(--fs) - 1.5px); color: var(--text-3); }
.mv-check { width: 16px; height: 16px; color: var(--primary-text); flex-shrink: 0; }
.mv-none { margin: 6px 10px; }
.mv-new { display: flex; align-items: center; gap: 8px; padding: 10px 16px 14px; border-top: 1px solid var(--divider); }
.mv-new-ico { width: 16px; height: 16px; color: var(--text-3); flex-shrink: 0; }
.mv-new .input { flex: 1; min-width: 0; }
</style>
