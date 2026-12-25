import type { ChatStreamEvent, Citation, TokenUsage } from '@/types/api'

/**
 * SSE 增量解析器：喂入任意切分的文本块，吐出完整事件。
 * 兼容 `event: token\ndata: {...}\n\n` 与仅 data 行；data 可跨多行拼接。
 */
export class SseParser {
  private buffer = ''

  feed(chunk: string): ChatStreamEvent[] {
    this.buffer += chunk
    const events: ChatStreamEvent[] = []
    let sep = this.buffer.indexOf('\n\n')
    while (sep !== -1) {
      const raw = this.buffer.slice(0, sep)
      this.buffer = this.buffer.slice(sep + 2)
      const ev = parseSseBlock(raw)
      if (ev) events.push(ev)
      sep = this.buffer.indexOf('\n\n')
    }
    return events
  }

  /** 流结束时冲刷残余缓冲（服务端未以空行结尾的兜底）。 */
  flush(): ChatStreamEvent[] {
    const raw = this.buffer.trim()
    this.buffer = ''
    if (!raw) return []
    const ev = parseSseBlock(raw)
    return ev ? [ev] : []
  }
}

function parseSseBlock(raw: string): ChatStreamEvent | null {
  let eventName = ''
  const dataLines: string[] = []
  for (const line of raw.split('\n')) {
    const trimmed = line.replace(/\r$/, '')
    if (trimmed.startsWith('event:')) eventName = trimmed.slice(6).trim()
    else if (trimmed.startsWith('data:')) dataLines.push(trimmed.slice(5).trim())
    // 注释行（: ping）与未知字段忽略
  }
  if (!dataLines.length) return null
  const dataText = dataLines.join('\n')
  if (dataText === '[DONE]') return null
  let data: unknown
  try {
    data = JSON.parse(dataText)
  } catch {
    // token 事件偶发纯文本时按文本兜底，其余丢弃畸形块。
    return eventName === 'token' ? { type: 'token', text: dataText } : null
  }
  return toChatEvent(eventName, data)
}

function asRecord(v: unknown): Record<string, unknown> {
  return v && typeof v === 'object' ? (v as Record<string, unknown>) : {}
}

function toChatEvent(eventName: string, data: unknown): ChatStreamEvent | null {
  switch (eventName) {
    case 'meta': {
      const sessionId = Number(asRecord(data).sessionId)
      return Number.isFinite(sessionId) ? { type: 'meta', sessionId } : null
    }
    case 'token': {
      const text = asRecord(data).text
      return typeof text === 'string' ? { type: 'token', text } : null
    }
    case 'citations': {
      const list = Array.isArray(data) ? data : asRecord(data).citations
      return { type: 'citations', citations: Array.isArray(list) ? (list as Citation[]) : [] }
    }
    case 'done': {
      const d = asRecord(data)
      const usage = asRecord(d.tokenUsage)
      const tokenUsage: TokenUsage = {
        promptTokens: Number(usage.promptTokens) || 0,
        completionTokens: Number(usage.completionTokens) || 0,
        totalTokens: Number(usage.totalTokens) || 0,
      }
      return {
        type: 'done',
        ...(typeof d.messageId === 'number' ? { messageId: d.messageId } : {}),
        refused: d.refused === true,
        latencyMs: Number(d.latencyMs) || 0,
        ...(typeof d.ttftMs === 'number' ? { ttftMs: d.ttftMs } : {}),
        tokenUsage,
        cached: d.cached === true,
        ...(typeof d.generationMode === 'string' ? { generationMode: d.generationMode } : {}),
      }
    }
    case 'error': {
      const message = asRecord(data).message
      return { type: 'error', message: typeof message === 'string' ? message : '问答服务暂时不可用' }
    }
    default:
      return null
  }
}
