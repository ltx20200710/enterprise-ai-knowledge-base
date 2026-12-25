import { describe, expect, it } from 'vitest'
import { SseParser } from '@/utils/sse'

describe('SseParser', () => {
  it('解析 meta/token/citations/done 完整事件流', () => {
    const parser = new SseParser()
    const events = parser.feed(
      'event: meta\ndata: {"sessionId": 42}\n\n' +
        'event: token\ndata: {"text": "报销"}\n\n' +
        'event: citations\ndata: [{"docId":1,"docTitle":"差旅制度","section":"住宿","chunkId":9,"snippet":"上限500元","score":0.91}]\n\n' +
        'event: done\ndata: {"refused":false,"latencyMs":1234,"tokenUsage":{"promptTokens":100,"completionTokens":50,"totalTokens":150},"cached":true}\n\n',
    )
    expect(events).toHaveLength(4)
    expect(events[0]).toEqual({ type: 'meta', sessionId: 42 })
    expect(events[1]).toEqual({ type: 'token', text: '报销' })
    expect(events[2].type).toBe('citations')
    expect(events[3]).toEqual({
      type: 'done',
      refused: false,
      latencyMs: 1234,
      tokenUsage: { promptTokens: 100, completionTokens: 50, totalTokens: 150 },
      cached: true,
    })
  })

  it('任意切分的分块输入（半行/半事件）', () => {
    const parser = new SseParser()
    expect(parser.feed('event: tok')).toEqual([])
    expect(parser.feed('en\ndata: {"text": "年')).toEqual([])
    expect(parser.feed('假"}\n')).toEqual([])
    expect(parser.feed('\n')).toEqual([{ type: 'token', text: '年假' }])
  })

  it('error 事件与拒答 done', () => {
    const parser = new SseParser()
    const events = parser.feed(
      'event: error\ndata: {"message": "服务繁忙"}\n\n' +
        'event: done\ndata: {"refused":true,"latencyMs":80,"tokenUsage":{"promptTokens":10,"completionTokens":0,"totalTokens":10},"cached":false}\n\n',
    )
    expect(events[0]).toEqual({ type: 'error', message: '服务繁忙' })
    expect(events[1]).toMatchObject({ type: 'done', refused: true })
  })

  it('心跳注释行、[DONE] 与畸形 JSON 被忽略，flush 冲刷残余', () => {
    const parser = new SseParser()
    expect(parser.feed(': ping\n\n')).toEqual([])
    expect(parser.feed('data: [DONE]\n\n')).toEqual([])
    expect(parser.feed('event: done\ndata: {bad json}\n\n')).toEqual([])
    parser.feed('event: token\ndata: {"text": "尾"}')
    expect(parser.flush()).toEqual([{ type: 'token', text: '尾' }])
  })

  it('citations 兼容 {citations:[...]} 包裹形式，done 缺字段兜底为 0', () => {
    const parser = new SseParser()
    const events = parser.feed('event: citations\ndata: {"citations": []}\n\nevent: done\ndata: {}\n\n')
    expect(events[0]).toEqual({ type: 'citations', citations: [] })
    expect(events[1]).toEqual({
      type: 'done',
      refused: false,
      latencyMs: 0,
      tokenUsage: { promptTokens: 0, completionTokens: 0, totalTokens: 0 },
      cached: false,
    })
  })
})
