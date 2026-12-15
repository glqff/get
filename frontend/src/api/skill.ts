import { http } from '@/api/http'

export interface Skill {
  id: string
  name: string
  description?: string | null
  category?: string | null
  tags?: string[] | null
  triggerWords?: string[] | null
  currentVersion?: string
  callCount?: number
  enabled?: boolean
  builtin?: boolean
  status?: string
  indexStatus?: string
  createdAt?: string
  updatedAt?: string
}

export interface SkillVersion {
  id?: number
  version: string
  content?: string | null
  fileCount?: number
  totalSize?: number
  createdAt?: string
}

export interface SkillDetail { skill: Skill; content: string; versions: SkillVersion[] }

export interface SkillInput {
  name: string
  description: string
  category: string
  tags: string[]
  triggerWords: string[]
  content: string
}

export const skillApi = {
  list: () => http.get<Skill[]>('/skills'),
  /** 详情：兼容 {skill, content, versions} 与「Skill 字段平铺 + content + versions」两种形态 */
  detail: async (id: string): Promise<SkillDetail> => {
    const r = await http.get<any>(`/skills/${id}`)
    const skill: Skill = r && r.skill ? r.skill : r
    const versions: SkillVersion[] = (r && r.versions) || []
    let content: string = (r && r.content) ?? (skill as any)?.content ?? ''
    if (!content && versions.length) {
      const cur = versions.find((v) => v.version === skill.currentVersion) || versions[0]
      content = cur?.content || ''
    }
    return { skill, content: content || '', versions }
  },
  create: (body: SkillInput) => http.post<Skill>('/skills', body),
  update: (id: string, body: SkillInput) => http.put<Skill>(`/skills/${id}`, body),
  remove: (id: string) => http.del(`/skills/${id}`),
  setEnabled: (id: string, enabled: boolean) => http.put<any>(`/skills/${id}/enabled`, { enabled }),
  upload: (file: File) => {
    const fd = new FormData()
    fd.append('file', file)
    return http.upload<Skill>('/skills/upload', fd)
  },
}
