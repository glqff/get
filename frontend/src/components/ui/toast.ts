import { reactive } from 'vue'

export interface ToastItem { id: number; type: 'success' | 'error' | 'warning' | 'info'; text: string }
export const toasts = reactive<ToastItem[]>([])
let seq = 0

function push(type: ToastItem['type'], text: string, ms = 3200) {
  const id = ++seq
  toasts.push({ id, type, text })
  setTimeout(() => {
    const i = toasts.findIndex((t) => t.id === id)
    if (i >= 0) toasts.splice(i, 1)
  }, type === 'error' ? Math.max(ms, 5000) : ms)
}

export const toast = {
  success: (t: string) => push('success', t),
  error: (t: string) => push('error', t),
  warning: (t: string) => push('warning', t),
  info: (t: string) => push('info', t),
}

export interface ConfirmOpts {
  title: string
  message?: string
  danger?: boolean
  okText?: string
  cancelText?: string
  /** 需要用户输入这段文字才能确认（危险操作） */
  requireText?: string
}

export const confirmState = reactive({
  open: false,
  opts: { title: '' } as ConfirmOpts,
  input: '',
  resolve: null as null | ((v: boolean) => void),
})

/** const ok = await confirm({ title: '删除指标', message: '删除后不可恢复', danger: true }) */
export function confirm(opts: ConfirmOpts): Promise<boolean> {
  return new Promise((resolve) => {
    confirmState.opts = opts
    confirmState.input = ''
    confirmState.resolve = resolve
    confirmState.open = true
  })
}

export function settleConfirm(v: boolean) {
  confirmState.open = false
  confirmState.resolve?.(v)
  confirmState.resolve = null
}
