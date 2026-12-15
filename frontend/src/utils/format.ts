import { toast } from '@/components/ui/toast'

function pad(n: number) { return n < 10 ? '0' + n : '' + n }

function toDate(v: any): Date | null {
  if (!v) return null
  if (v instanceof Date) return v
  const d = new Date(typeof v === 'string' ? v.replace(' ', 'T') : v)
  return isNaN(d.getTime()) ? null : d
}

/** 2026-11-30 14:05 */
export function fmtTime(v: any): string {
  const d = toDate(v)
  if (!d) return '-'
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

export function fmtDate(v: any): string {
  const d = toDate(v)
  if (!d) return '-'
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
}

/** 3 分钟前 / 2 小时前 / 昨天 / 日期 */
export function ago(v: any): string {
  const d = toDate(v)
  if (!d) return '-'
  const s = Math.floor((Date.now() - d.getTime()) / 1000)
  if (s < 60) return '刚刚'
  if (s < 3600) return `${Math.floor(s / 60)} 分钟前`
  if (s < 86400) return `${Math.floor(s / 3600)} 小时前`
  if (s < 86400 * 2) return '昨天'
  if (s < 86400 * 30) return `${Math.floor(s / 86400)} 天前`
  return fmtDate(d)
}

export function bytes(n: any): string {
  const v = Number(n) || 0
  if (v < 1024) return `${v} B`
  if (v < 1024 * 1024) return `${(v / 1024).toFixed(1)} KB`
  if (v < 1024 * 1024 * 1024) return `${(v / 1024 / 1024).toFixed(1)} MB`
  return `${(v / 1024 / 1024 / 1024).toFixed(2)} GB`
}

/** 12.9K / 4.2M，用于 token 数等 */
export function kfmt(n: any): string {
  const v = Number(n) || 0
  const a = Math.abs(v)
  if (a < 1000) return String(v)
  if (a < 10000) return (v / 1000).toFixed(1).replace(/\.0$/, '') + 'K'
  if (a < 1e6) return Math.round(v / 1000) + 'K'
  if (a < 1e9) return (v / 1e6).toFixed(1).replace(/\.0$/, '') + 'M'
  return (v / 1e9).toFixed(2) + 'B'
}

/** 1,234,567（保留原有小数，最多 4 位） */
export function thousands(n: any, digits?: number): string {
  if (n === null || n === undefined || n === '') return '-'
  const v = Number(n)
  if (isNaN(v)) return String(n)
  return v.toLocaleString('zh-CN', { maximumFractionDigits: digits ?? 4 })
}

/** 1.2s / 35ms / 2m 5s */
export function duration(ms: any): string {
  const v = Number(ms) || 0
  if (v < 1000) return `${v}ms`
  if (v < 60000) return `${(v / 1000).toFixed(1)}s`
  return `${Math.floor(v / 60000)}m ${Math.round((v % 60000) / 1000)}s`
}

export function shortId(id: any, n = 8): string {
  return String(id ?? '').slice(0, n)
}

export async function copyText(text: string, tip = '已复制') {
  try {
    await navigator.clipboard.writeText(text)
    toast.success(tip)
  } catch {
    const ta = document.createElement('textarea')
    ta.value = text
    ta.style.position = 'fixed'
    ta.style.opacity = '0'
    document.body.appendChild(ta)
    ta.select()
    try { document.execCommand('copy'); toast.success(tip) } catch { toast.error('复制失败') }
    document.body.removeChild(ta)
  }
}

/** 关键词按空格分成几个词（最多 8 个），不分大小写 */
function searchWords(q: string): string[] {
  return String(q || '').trim().toLowerCase().split(/\s+/).filter(Boolean).slice(0, 8)
}

/** 关键词搜索：每个词都要出现在文本里；没有关键词时都算命中 */
export function matchWords(text: string, q: string): boolean {
  const words = searchWords(q)
  if (!words.length) return true
  const t = String(text || '').toLowerCase()
  return words.every((w) => t.includes(w))
}

/** 关键词高亮：把文本切成「命中 / 没命中」的几段，交给模板逐段渲染（纯文本分段，不拼 HTML） */
export function markWords(text: string | null | undefined, q: string): { text: string; hit: boolean }[] {
  const s = text || ''
  const words = searchWords(q)
  const lower = s.toLowerCase()
  // 转小写后长度会变的文字（极少数字符）不标，免得标错位置
  if (!s || !words.length || lower.length !== s.length) return [{ text: s, hit: false }]
  const marks: boolean[] = new Array(s.length).fill(false)
  for (const w of words) {
    let from = 0
    while ((from = lower.indexOf(w, from)) >= 0) {
      for (let i = from; i < from + w.length; i++) marks[i] = true
      from += w.length
    }
  }
  const out: { text: string; hit: boolean }[] = []
  for (let i = 0; i < s.length; i++) {
    const last = out[out.length - 1]
    if (last && last.hit === marks[i]) last.text += s[i]
    else out.push({ text: s[i], hit: marks[i] })
  }
  return out
}

/** 触发浏览器下载一段文本 */
export function downloadText(name: string, text: string, mime = 'text/plain;charset=utf-8') {
  const blob = new Blob([text], { type: mime })
  const a = document.createElement('a')
  a.href = URL.createObjectURL(blob)
  a.download = name
  a.click()
  setTimeout(() => URL.revokeObjectURL(a.href), 1000)
}

/** 行数组 -> CSV（带 BOM，Excel 直接打开不乱码） */
export function toCsv(columns: string[], rows: any[][]): string {
  const esc = (v: any) => {
    const s = v === null || v === undefined ? '' : String(v)
    return /[",\n\r]/.test(s) ? '"' + s.replace(/"/g, '""') + '"' : s
  }
  return '﻿' + [columns.map(esc).join(','), ...rows.map((r) => r.map(esc).join(','))].join('\r\n')
}

export const INTENT_LABEL: Record<string, string> = { metric: '指标', detail: '明细', analysis: '分析', chat: '对话', summary: '总结' }
export const INTENT_TAG: Record<string, string> = { metric: 'tag-blue', detail: 'tag-cyan', analysis: 'tag-purple', chat: '', summary: 'tag-green' }
