<script setup lang="ts">
/** 把回合里的图表 / 表格 / SQL / 分析建议 / 总结放进收藏夹，之后可以在「我的报表」里自由组合 */
import { reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import Modal from '@/components/ui/Modal.vue'
import TagsInput from '@/components/ui/TagsInput.vue'
import { favoriteApi, favType } from '@/api/favorite'
import { toast } from '@/components/ui/toast'
import type { FavoriteDraft } from './ResultWorkbench.vue'

const props = defineProps<{ open: boolean; draft: FavoriteDraft | null; turnId?: number | null }>()
const emit = defineEmits<{ close: []; saved: [] }>()
const router = useRouter()

const form = reactive({ title: '', folder: '', tags: [] as string[] })
const folders = ref<string[]>([])
const saving = ref(false)

watch(() => props.open, async (v) => {
  if (!v || !props.draft) return
  form.title = (props.draft.title || '').slice(0, 120)
  form.tags = []
  try { folders.value = await favoriteApi.folders() } catch { folders.value = [] }
})

async function save(go = false) {
  if (!props.draft) return
  if (!form.title.trim()) return toast.warning('请填写标题')
  saving.value = true
  try {
    await favoriteApi.create({
      turnId: props.turnId ?? null, itemType: props.draft.itemType, title: form.title.trim(),
      payload: props.draft.payload, folder: form.folder.trim() || null, tags: form.tags,
    })
    toast.success('已加入收藏夹')
    emit('saved')
    emit('close')
    if (go) router.push('/favorites')
  } finally {
    saving.value = false
  }
}
</script>

<template>
  <Modal :open="open" title="加入收藏夹" subtitle="收藏的图表、表格和结论可以在「我的报表」里自由组合成报表。" width="480px" @close="emit('close')">
    <div class="field">
      <label>类型</label>
      <div><span class="tag" :class="favType(draft?.itemType).tag">{{ favType(draft?.itemType).label }}</span></div>
    </div>
    <div class="field">
      <label>标题 <span class="req">*</span></label>
      <input v-model="form.title" class="input" maxlength="120" @keydown.enter="save()" />
    </div>
    <div class="field">
      <label>文件夹</label>
      <input v-model="form.folder" class="input" list="fav-folders" placeholder="可选，输入新名称即可新建" maxlength="64" />
      <datalist id="fav-folders"><option v-for="f in folders" :key="f" :value="f" /></datalist>
    </div>
    <div class="field" style="margin-bottom: 0">
      <label>标签</label>
      <TagsInput v-model="form.tags" />
    </div>
    <template #footer>
      <button class="btn" @click="emit('close')">取消</button>
      <button class="btn" :disabled="saving" @click="save(true)">保存并去收藏夹</button>
      <button class="btn btn-primary" :disabled="saving" @click="save()">保存</button>
    </template>
  </Modal>
</template>
