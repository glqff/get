import { http } from '@/api/http'

export interface Channel {
  id: string
  /** feishu / wecom / dingtalk / webhook */
  type: string
  name: string
  appId?: string | null
  botName?: string | null
  /** 敏感项只回传掩码：webhookUrlMasked / hasSignSecret */
  settings?: Record<string, any> | null
  /** 入站 Webhook 的完整地址（带访问令牌）。后端只发给能管理通道的人 */
  inboundWebhook?: string | null
  isDefault?: boolean
  /** active / disabled / error */
  status?: string
  statusMessage?: string | null
  createdAt?: string
  updatedAt?: string
}

/** 通道适配器的一个表单项。target=appId/appSecret 写到通道顶层字段，否则写到 settings[key] */
export interface ChannelField {
  key: string
  label: string
  secret?: boolean
  required?: boolean
  placeholder?: string
  help?: string
  target?: string
}

export interface ChannelType {
  type: string
  name: string
  description?: string
  fields: ChannelField[]
  /** 是否支持接收消息（入站） */
  inbound?: boolean
}

export interface ChannelInput {
  type: string
  name: string
  appId?: string
  appSecret?: string
  settings: Record<string, any>
  isDefault: boolean
}

/** 执行器不可用时的兜底表单（字段以执行器 /channels/types 返回的为准） */
export const FALLBACK_TYPES: ChannelType[] = [
  {
    type: 'feishu', name: '飞书', inbound: true, description: '飞书自建应用机器人：向群发送卡片消息，可用长连接接收群消息',
    fields: [
      { key: 'appId', label: 'App ID', required: true, placeholder: 'cli_xxxxxxxx', target: 'appId' },
      { key: 'appSecret', label: 'App Secret', required: true, secret: true, target: 'appSecret' },
      { key: 'defaultChatId', label: '默认群 chat_id', placeholder: 'oc_xxxxxxxx', help: '推送时未指定会话就发到这里' },
    ],
  },
  {
    type: 'wecom', name: '企业微信', inbound: false, description: '企业微信群机器人 Webhook',
    fields: [{ key: 'webhookUrl', label: '群机器人 Webhook 地址', required: true, secret: true, placeholder: 'https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=...' }],
  },
  {
    type: 'dingtalk', name: '钉钉', inbound: false, description: '钉钉自定义机器人 Webhook（支持加签）',
    fields: [
      { key: 'webhookUrl', label: '机器人 Webhook 地址', required: true, secret: true, placeholder: 'https://oapi.dingtalk.com/robot/send?access_token=...' },
      { key: 'signSecret', label: '加签密钥', secret: true, placeholder: 'SEC...', help: '安全设置选择「加签」时填写' },
    ],
  },
  {
    type: 'webhook', name: 'Webhook', inbound: false, description: '通用 Webhook：以 JSON POST 推送到任意地址',
    fields: [{ key: 'webhookUrl', label: 'Webhook 地址', required: true, secret: true, placeholder: 'https://example.com/hook' }],
  },
]

export const CHANNEL_TYPE_NAME: Record<string, string> = { feishu: '飞书', wecom: '企业微信', dingtalk: '钉钉', webhook: 'Webhook' }

function normalizeTypes(raw: any): ChannelType[] {
  const list: any[] = Array.isArray(raw) ? raw : raw?.types || []
  return list
    .filter((t) => t && t.type)
    .map((t) => ({
      type: t.type,
      name: t.name || CHANNEL_TYPE_NAME[t.type] || t.type,
      description: t.description || t.desc || '',
      inbound: !!t.inbound,
      fields: (t.fields || []).map((f: any) => ({
        key: f.key,
        label: f.label || f.key,
        secret: !!f.secret,
        required: !!f.required,
        placeholder: f.placeholder || '',
        help: f.help || '',
        target: f.target || '',
      })),
    }))
}

export const channelApi = {
  /** 通道适配器描述（可插拔）；失败返回空数组，页面用兜底表单 */
  types: async (): Promise<ChannelType[]> => {
    try {
      return normalizeTypes(await http.get<any>('/channels/types', undefined, { silent: true }))
    } catch {
      return []
    }
  },
  list: () => http.get<Channel[]>('/channels'),
  create: (body: ChannelInput) => http.post<Channel>('/channels', body),
  update: (id: string, body: ChannelInput) => http.put<Channel>(`/channels/${id}`, body),
  remove: (id: string) => http.del(`/channels/${id}`),
  /** 只校验凭据，不发送消息 */
  test: (id: string) => http.post<any>(`/channels/${id}/test`),
  send: (id: string, body: { title?: string; text: string; chatId?: string }) => http.post<any>(`/channels/${id}/send`, body),
  start: (id: string) => http.post<any>(`/channels/${id}/start`),
  stop: (id: string) => http.post<any>(`/channels/${id}/stop`),
  /** 入站长连接状态：{channels: {id: {state, error, stats}}}；stats 为本次连接以来的收发统计 */
  status: async (): Promise<Record<string, { state?: string; error?: string; stats?: { received?: number; replied?: number; failed?: number; last_at?: number | null; last_error?: string } | null }>> => {
    try {
      const r = await http.get<any>('/channels/status', undefined, { silent: true })
      return (r && r.channels) || {}
    } catch {
      return {}
    }
  },
}
