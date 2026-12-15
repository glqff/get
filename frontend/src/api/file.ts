import { authedUrl, http, type Page } from '@/api/http'

export interface FileInfo {
  id: string
  name: string
  fileName: string
  /** upload=上传文件 / artifact=问数产物 */
  category: string
  /** manual / chat / agent */
  source?: string
  size?: number
  mimeType?: string | null
  sessionId?: string | null
  turnId?: number | null
  metadata?: Record<string, any> | null
  uploaderId?: number | null
  uploader?: { displayName?: string; username?: string } | null
  createdAt?: string
}

export interface FileText { name: string; mimeType?: string; content: string }

export const FILE_CATEGORY: Record<string, { label: string; tag: string }> = {
  upload: { label: '上传文件', tag: 'tag-blue' },
  artifact: { label: '问数产物', tag: 'tag-purple' },
}
export const FILE_SOURCE: Record<string, string> = { manual: '手动上传', chat: '会话上传', agent: '问数生成' }

/** 可以在线预览的文本类文件 */
export function previewable(f: FileInfo): boolean {
  const n = (f.fileName || f.name || '').toLowerCase()
  const m = (f.mimeType || '').toLowerCase()
  return /\.(md|txt|log|csv|json|sql|ya?ml|html?)$/.test(n) || m.startsWith('text/') || m === 'application/json' || m === 'application/yaml'
}

export const fileApi = {
  list: (query: { category?: string; q?: string; page: number; size: number }) => http.get<Page<FileInfo>>('/files', query),
  upload: (file: File) => {
    const fd = new FormData()
    fd.append('file', file)
    return http.upload<FileInfo>('/files', fd)
  },
  text: (id: string) => http.get<FileText>(`/files/${id}/text`),
  remove: (id: string) => http.del(`/files/${id}`),
  downloadUrl: (id: string, inline = false) => authedUrl(`/files/${id}/download`, inline ? { inline: 1 } : undefined),
}
