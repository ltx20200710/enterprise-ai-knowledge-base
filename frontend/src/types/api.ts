/** 与后端接口契约一一对应的类型定义。统一响应 { code, message, data }，code=0 成功。 */

export interface ApiResponse<T> {
  code: number
  message: string
  data: T
}

export type Role = 'SYS_ADMIN' | 'DEPT_ADMIN' | 'EMPLOYEE'

export interface UserInfo {
  id: number
  username: string
  displayName: string
  role: Role
  departmentId: number | null
  departmentName: string
}

export interface LoginResult {
  token: string
  user: UserInfo
}

export interface Department {
  id: number
  name: string
  code: string
  description: string
}

export type KbVisibility = 'PUBLIC' | 'DEPARTMENT' | 'PRIVATE' | string

export interface KnowledgeBase {
  id: number
  name: string
  departmentId: number | null
  departmentName: string
  description: string
  docCount: number
  chunkCount: number
  visibility: KbVisibility
}

export type DocStatus = 'PENDING' | 'PARSING' | 'EMBEDDING' | 'READY' | 'FAILED' | string

export interface KbDocument {
  id: number
  kbId: number
  kbName: string
  title: string
  fileName: string
  fileType: string
  sizeBytes: number
  status: DocStatus
  progress: number
  chunkCount: number
  uploaderName: string
  createdAt: string
  errorMessage: string | null
}

export interface DocChunk {
  id: number
  chunkIndex: number
  section: string
  content: string
  tokenCount: number
}

export interface Citation {
  docId: number
  docTitle: string
  section: string
  chunkId: number
  snippet: string
  score: number
}

export interface TokenUsage {
  promptTokens: number
  completionTokens: number
  totalTokens: number
}

export interface ChatSession {
  id: number
  title: string
  createdAt: string
  messageCount: number
}

export interface ChatMessageRecord {
  id: number
  role: 'USER' | 'ASSISTANT' | string
  content: string
  citations: Citation[] | null
  createdAt: string
  refused: boolean
  /** 历史消息的耗时/用量/缓存（后端返回时映射展示，旧数据可缺省）。 */
  latencyMs?: number | null
  tokenUsage?: TokenUsage | null
  promptTokens?: number | null
  completionTokens?: number | null
  totalTokens?: number | null
  cached?: boolean | null
}

/** POST /api/chat/ask 非流式备用接口的返回（字段与 SSE done 事件对齐）。 */
export interface AskResult {
  sessionId: number
  messageId?: number
  answer: string
  citations: Citation[]
  refused: boolean
  latencyMs: number
  ttftMs?: number
  tokenUsage: TokenUsage
  cached: boolean
  generationMode?: string
}

/** SSE 事件（POST /api/chat/stream，fetch ReadableStream 解析）。 */
export type ChatStreamEvent =
  | { type: 'meta'; sessionId: number }
  | { type: 'token'; text: string }
  | { type: 'citations'; citations: Citation[] }
  | {
      type: 'done'
      messageId?: number
      refused: boolean
      latencyMs: number
      ttftMs?: number
      tokenUsage: TokenUsage
      cached: boolean
      generationMode?: string
    }
  | { type: 'error'; message: string }

export interface McpTool {
  name: string
  description: string
  inputSchema: Record<string, unknown> | string
  permission: string
  callCount: number
}

export interface McpAudit {
  id: number
  toolName: string
  username: string
  departmentName: string
  status: string
  latencyMs: number
  createdAt: string
  detail: string
}

export interface McpKey {
  id: number
  name: string
  maskedKey?: string
  keyPrefix?: string
  createdAt: string
  lastUsedAt?: string | null
  /** 密钥过期时间；null/缺省表示未设置过期。 */
  expiresAt?: string | null
}

export interface McpKeyCreated extends McpKey {
  apiKey: string
}

export interface Dashboard {
  questionCount: number
  todayQuestions: number
  hitRate: number
  refusedCount: number
  totalTokens: number
  docCount: number
  chunkCount: number
  kbCount: number
  userCount: number
  mcpCallCount: number
  tokenByKb: { kbName: string; tokens: number }[]
  questionsByDay: { date: string; count: number }[]
  topQuestions: { question: string; count: number }[]
}

export interface AdminUser {
  id: number
  username: string
  displayName: string
  role: Role
  departmentId: number | null
  departmentName: string
  enabled: boolean
  createdAt?: string
}

export interface EvalCase {
  id: number
  question: string
  expectedDocTitle: string
  expectedKeywords: string[] | string
  shouldRefuse: boolean
  departmentCode: string
}

export interface EvalResultItem {
  caseId: number
  question: string
  hit: boolean
  refused: boolean
  citationOk: boolean
  topDocTitle: string | null
  latencyMs: number
  shouldRefuse?: boolean
  expectedDocTitle?: string | null
  top1?: boolean
  reciprocalRank?: number
  skipped?: boolean
}

export interface EvalRun {
  id: number
  total: number
  hitCount: number
  hitRate: number
  citationAccuracy: number
  refusalAccuracy: number
  /** 新指标（旧运行记录可缺省，存在才展示）。 */
  top1Accuracy?: number | null
  mrr?: number | null
  refusalPrecision?: number | null
  refusalRecall?: number | null
  results: EvalResultItem[]
  createdAt: string
}

export interface UsageMe {
  totalTokens: number
  questionCount: number
  quota: number
  byKb: { kbName: string; tokens: number }[]
}

export interface AuditLog {
  id: number
  username: string
  action: string
  detail: string
  createdAt: string
}
