<script setup lang="ts">
import { CheckCircle2, XCircle, AlertTriangle, Info } from 'lucide-vue-next'
import { toasts, confirmState, settleConfirm } from './toast'
import Modal from './Modal.vue'

const icons = { success: CheckCircle2, error: XCircle, warning: AlertTriangle, info: Info }
</script>

<template>
  <Teleport to="body">
    <div class="toast-host" role="status" aria-live="polite">
      <TransitionGroup name="pop">
        <div v-for="t in toasts" :key="t.id" class="toast" :class="t.type">
          <component :is="icons[t.type]" />
          <span>{{ t.text }}</span>
        </div>
      </TransitionGroup>
    </div>
  </Teleport>
  <Modal :open="confirmState.open" :title="confirmState.opts.title" width="420px" @close="settleConfirm(false)">
    <div v-if="confirmState.opts.message" class="confirm-msg">{{ confirmState.opts.message }}</div>
    <div v-if="confirmState.opts.requireText" class="field" style="margin: 12px 0 0">
      <label>请输入 <span class="code-inline">{{ confirmState.opts.requireText }}</span> 以确认</label>
      <input v-model="confirmState.input" class="input" @keydown.enter="confirmState.input === confirmState.opts.requireText && settleConfirm(true)" />
    </div>
    <template #footer>
      <button class="btn" @click="settleConfirm(false)">{{ confirmState.opts.cancelText || '取消' }}</button>
      <button
        class="btn" :class="confirmState.opts.danger ? 'btn-danger' : 'btn-primary'"
        :disabled="!!confirmState.opts.requireText && confirmState.input !== confirmState.opts.requireText"
        @click="settleConfirm(true)"
      >{{ confirmState.opts.okText || '确定' }}</button>
    </template>
  </Modal>
</template>

<style scoped>
.toast-host { position: fixed; top: 16px; left: 50%; transform: translateX(-50%); z-index: 3000; display: flex; flex-direction: column; align-items: center; gap: 8px; pointer-events: none; }
.toast {
  display: flex; align-items: center; gap: 8px; padding: 9px 14px; border-radius: var(--radius-md); max-width: 560px;
  background: var(--bg-elev); border: 1px solid var(--border); box-shadow: var(--shadow-md); font-size: var(--fs); pointer-events: auto;
}
.toast svg { width: 16px; height: 16px; flex-shrink: 0; }
.toast.success svg { color: var(--green); }
.toast.error svg { color: var(--red); }
.toast.warning svg { color: var(--orange); }
.toast.info svg { color: var(--primary-text); }
.confirm-msg { color: var(--text-2); line-height: 1.7; white-space: pre-wrap; }
</style>
