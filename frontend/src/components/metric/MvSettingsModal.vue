<script setup lang="ts">
/** 物化加速设置（按空间）：自动建、默认刷新方式、挑维度的规则；以及「为全部 OLAP 指标建物化视图」 */
import { computed, reactive, ref, watch } from 'vue'
import { LoaderCircle, Zap } from 'lucide-vue-next'
import Modal from '@/components/ui/Modal.vue'
import Switch from '@/components/ui/Switch.vue'
import { toast } from '@/components/ui/toast'
import { metricMvApi, type MvConfig } from '@/api/metricMv'

const props = defineProps<{ open: boolean; config: MvConfig | null; canEdit: boolean; olapCount: number }>()
const emit = defineEmits<{ close: []; saved: [c: MvConfig]; built: [] }>()

const draft = reactive({ autoCreate: true, mode: 'hourly' as 'hourly' | 'daily' | 'manual', time: '02:00', maxDims: 4, ndvLimit: 200, skipLowGain: false })
const saving = ref(false)
const building = ref(false)

watch(() => [props.open, props.config] as const, ([open]) => {
  if (!open || !props.config) return
  const c = props.config
  draft.autoCreate = c.autoCreate
  draft.mode = c.refresh?.startsWith('daily@') ? 'daily' : c.refresh === 'manual' ? 'manual' : 'hourly'
  draft.time = c.refresh?.startsWith('daily@') ? c.refresh.slice(6) : '02:00'
  draft.maxDims = c.maxDims
  draft.ndvLimit = c.ndvLimit
  draft.skipLowGain = c.skipLowGain
}, { immediate: true })

const refresh = computed(() => (draft.mode === 'daily' ? `daily@${draft.time || '02:00'}` : draft.mode))

async function save() {
  saving.value = true
  try {
    const c = await metricMvApi.saveConfig({
      autoCreate: draft.autoCreate, refresh: refresh.value, maxDims: Number(draft.maxDims) || 0,
      ndvLimit: Number(draft.ndvLimit) || 200, skipLowGain: draft.skipLowGain,
    })
    toast.success(draft.autoCreate ? '已保存：读 OLAP 表的指标会自动建物化视图' : '已保存')
    emit('saved', c)
    emit('close')
  } catch {
    /* 错误已提示 */
  } finally {
    saving.value = false
  }
}

async function buildAll() {
  building.value = true
  try {
    const r = await metricMvApi.buildAll()
    toast.success(r.queued ? `已排队给 ${r.queued} 个指标建物化视图，在后台逐个执行` : '没有需要建的指标：能加速的都已经建好了（手动关闭的除外）')
    emit('built')
  } catch {
    /* 错误已提示 */
  } finally {
    building.value = false
  }
}
</script>

<template>
  <Modal :open="open" title="物化加速设置" subtitle="读 OLAP 表（Doris / StarRocks）的指标用异步物化视图加速；查询由引擎自动改写到视图上，问数和试跑都不用改 SQL。" width="600px" @close="emit('close')">
    <div class="ms-row">
      <div>
        <div class="bold">登记 / 修改指标时自动建</div>
        <div class="hint">口径变了会自动重建，指标删除、停用或换成非 OLAP 数据源时自动删掉视图。非 OLAP 数据源（MySQL、Hive 等）不提供物化加速。</div>
      </div>
      <Switch :model-value="draft.autoCreate" :disabled="!canEdit" label="自动建" @update:model-value="draft.autoCreate = $event" />
    </div>

    <div class="field">
      <label>默认刷新方式</label>
      <div class="row wrap" style="gap: 10px">
        <div class="segmented">
          <button :class="{ active: draft.mode === 'hourly' }" :disabled="!canEdit" @click="draft.mode = 'hourly'">每小时</button>
          <button :class="{ active: draft.mode === 'daily' }" :disabled="!canEdit" @click="draft.mode = 'daily'">每天定时</button>
          <button :class="{ active: draft.mode === 'manual' }" :disabled="!canEdit" @click="draft.mode = 'manual'">只手动</button>
        </div>
        <input v-if="draft.mode === 'daily'" v-model="draft.time" type="time" class="input input-sm" style="width: 120px" aria-label="每天几点刷新" :disabled="!canEdit" />
      </div>
      <div class="hint">底表按天分区时只重算有变化的分区。只对之后新建 / 重建的视图生效。</div>
    </div>

    <div class="ms-grid">
      <div class="field">
        <label for="ms-dims">最多放几个维度</label>
        <input id="ms-dims" v-model.number="draft.maxDims" type="number" min="0" max="8" class="input" :disabled="!canEdit" />
        <div class="hint">0 = 只按日期汇总</div>
      </div>
      <div class="field">
        <label for="ms-ndv">维度基数上限</label>
        <input id="ms-ndv" v-model.number="draft.ndvLimit" type="number" min="1" class="input" :disabled="!canEdit" />
        <div class="hint">最近 30 天不同取值超过这个数的维度不放进视图</div>
      </div>
    </div>

    <div class="ms-row">
      <div>
        <div class="bold">收益低时不自动建</div>
        <div class="hint">视图估算行数超过底表 80%（比如对每行都不同的单号去重计数）时，建了也快不了多少，自动建时跳过；手动建不受影响。</div>
      </div>
      <Switch :model-value="draft.skipLowGain" :disabled="!canEdit" label="收益低时不自动建" @update:model-value="draft.skipLowGain = $event" />
    </div>

    <div v-if="canEdit" class="ms-all">
      <div>
        <div class="bold">为全部 OLAP 指标建物化视图</div>
        <div class="hint">当前空间有 {{ olapCount }} 个指标读 OLAP 表；已经建好的和手动关闭的不动，其余在后台逐个建。</div>
      </div>
      <button class="btn" :disabled="building" @click="buildAll"><LoaderCircle v-if="building" class="spin" /><Zap v-else /> 全部建</button>
    </div>

    <template #footer>
      <button class="btn" @click="emit('close')">取消</button>
      <button v-if="canEdit" class="btn btn-primary" :disabled="saving" @click="save"><LoaderCircle v-if="saving" class="spin" /> 保存设置</button>
    </template>
  </Modal>
</template>

<style scoped>
.ms-row { display: flex; align-items: flex-start; gap: 16px; justify-content: space-between; margin-bottom: 16px; }
.ms-row .hint { margin-top: 2px; }
.ms-grid { display: grid; grid-template-columns: 1fr 1fr; gap: 0 16px; }
.ms-all { display: flex; align-items: center; gap: 16px; justify-content: space-between; padding: 12px 14px; border: 1px solid var(--border); border-radius: var(--radius-md); margin-top: 4px; }
</style>
