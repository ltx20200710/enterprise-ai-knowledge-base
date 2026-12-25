import { API_BASE, ApiError, currentToken, del, get, http, notifyUnauthorized, post, put } from './http'
import { SseParser } from '@/utils/sse'
import { newRequestId } from '@/utils/format'
import type {
  AdminUser,
  AskResult,
  AuditLog,
  ChatMessageRecord,
  ChatSession,
  ChatStreamEvent,
  Dashboard,
  Department,
  DocChunk,
  EvalCase,
  EvalRun,
  KbDocument,
  KnowledgeBase,
  LoginResult,
  McpAudit,
  McpKey,
  McpKeyCreated,
  McpTool,
  Role,
  UsageMe,
  UserInfo,
} from '@/types/api'

export const authApi = {
  register: (body: { username: string; password: string; displayName: string }) =>
    post<LoginResult>('/auth/register', body),
  login: (body: { username: string; password: string }) => post<LoginResult>('/auth/login', body),
  logout: () => post<void>('/auth/logout'),
  me: () => get<UserInfo>('/auth/me'),
  changePassword: (body: { oldPassword: string; newPassword: string }) =>
    post<void>('/auth/change-password', body),
}

export const orgApi = {
  departments: () => get<Department[]>('/departments'),
}

export const kbApi = {
  list: () => get<KnowledgeBase[]>('/knowledge-bases'),
  create: (body: { name: string; description: string; departmentId?: number; visibility?: string }) =>
    post<KnowledgeBase>('/knowledge-bases', body),
}

export const docApi = {
  list: (params: { kbId?: number; keyword?: string; status?: string }) =>
    get<KbDocument[]>('/documents', { ...params }),
  upload: (file: File, kbId: number, title: string) => {
    const form = new FormData()
    form.append('file', file)
    form.append('kbId', String(kbId))
    if (title) form.append('title', title)
    return http.post('/documents/upload', form, {
      headers: { 'Content-Type': 'multipart/form-data' },
      timeout: 120000,
    }) as Promise<KbDocument>
  },
  retry: (id: number) => post<KbDocument>(`/documents/${id}/retry`),
  remove: (id: number) => del<void>(`/documents/${id}`),
  chunks: (id: number) => get<DocChunk[]>(`/documents/${id}/chunks`),
}

export const chatApi = {
  sessions: () => get<ChatSession[]>('/chat/sessions'),
  messages: (sessionId: number) => get<ChatMessageRecord[]>(`/chat/sessions/${sessionId}/messages`),
  removeSession: (sessionId: number) => del<void>(`/chat/sessions/${sessionId}`),
  ask: (body: { question: string; sessionId?: number; kbId?: number }) => post<AskResult>('/chat/ask', body),
  feedback: (messageId: number, rating: 'UP' | 'DOWN', comment?: string) =>
    post<{ id: number; messageId: number; rating: string; status: string }>(
      `/chat/messages/${messageId}/feedback`,
      { rating, comment },
    ),
}

/**
 * SSE 流式问答：fetch + ReadableStream（EventSource 无法带 Authorization 头）。
 * onEvent 逐事件回调；断流/HTTP 错误抛 ApiError，调用方做兜底提示。
 */
export async function streamChat(
  body: { question: string; sessionId?: number; kbId?: number },
  onEvent: (ev: ChatStreamEvent) => void,
  signal?: AbortSignal,
): Promise<void> {
  let response: Response
  try {
    response = await fetch(`${API_BASE}/chat/stream`, {
      method: 'POST',
      headers: {
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
        'X-Request-Id': newRequestId(),
        ...(currentToken() ? { Authorization: `Bearer ${currentToken()}` } : {}),
      },
      body: JSON.stringify(body),
      signal,
    })
  } catch (err) {
    if (err instanceof DOMException && err.name === 'AbortError') throw err
    throw new ApiError('网络异常，问答连接中断，请重试', 0, 0, '')
  }
  if (!response.ok || !response.body) {
    if (response.status === 401) notifyUnauthorized()
    let message = `问答请求失败（HTTP ${response.status}）`
    try {
      const data = (await response.json()) as { message?: string }
      if (data.message) message = data.message
    } catch {
      // 非 JSON 错误体保留默认文案
    }
    throw new ApiError(message, response.status, response.status, '')
  }
  const reader = response.body.getReader()
  const decoder = new TextDecoder('utf-8')
  const parser = new SseParser()
  let sawDone = false
  for (;;) {
    const { done, value } = await reader.read()
    if (done) break
    for (const ev of parser.feed(decoder.decode(value, { stream: true }))) {
      if (ev.type === 'done') sawDone = true
      onEvent(ev)
    }
  }
  for (const ev of parser.flush()) {
    if (ev.type === 'done') sawDone = true
    onEvent(ev)
  }
  if (!sawDone) {
    onEvent({ type: 'error', message: '连接已中断，回答可能不完整，请重新提问' })
  }
}

export const mcpApi = {
  tools: () => get<McpTool[]>('/mcp/tools'),
  audit: (limit = 50) => get<McpAudit[]>('/mcp/audit', { limit }),
  keys: () => get<McpKey[]>('/mcp/keys'),
  createKey: (name: string) => post<McpKeyCreated>('/mcp/keys', { name }),
  removeKey: (id: number) => del<void>(`/mcp/keys/${id}`),
}

export const adminApi = {
  dashboard: () => get<Dashboard>('/admin/dashboard'),
  users: () => get<AdminUser[]>('/admin/users'),
  updateUser: (
    id: number,
    body: { role: Role; departmentId?: number | null; clearDepartment?: boolean; enabled: boolean },
  ) => put<AdminUser>(`/admin/users/${id}`, body),
  auditLogs: (limit = 100) => get<AuditLog[]>('/admin/audit-logs', { limit }),
}

export const evalApi = {
  cases: () => get<EvalCase[]>('/eval/cases'),
  run: () => post<EvalRun>('/eval/run'),
  runs: () => get<EvalRun[]>('/eval/runs'),
}

export const usageApi = {
  me: () => get<UsageMe>('/usage/me'),
}
