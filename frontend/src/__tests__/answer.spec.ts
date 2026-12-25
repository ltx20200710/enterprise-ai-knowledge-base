import { describe, expect, it } from 'vitest'
import { citedIndexes, parseAnswer, parseInline, safeHref } from '@/utils/answer'

describe('answer 安全解析', () => {
  it('引用标记 [1] 解析为 citation 段', () => {
    expect(parseInline('报销上限为 500 元[1]，需提前申请[2]。')).toEqual([
      { kind: 'text', text: '报销上限为 500 元' },
      { kind: 'citation', index: 1 },
      { kind: 'text', text: '，需提前申请' },
      { kind: 'citation', index: 2 },
      { kind: 'text', text: '。' },
    ])
  })

  it('**加粗** 解析为 strong 段', () => {
    expect(parseInline('**年假**为 10 天')).toEqual([
      { kind: 'strong', text: '年假' },
      { kind: 'text', text: '为 10 天' },
    ])
  })

  it('HTML 标签不被解析为标记，保留为纯文本段（模板转义渲染）', () => {
    const segments = parseInline('<script>alert(1)</script>正常文本')
    expect(segments).toEqual([{ kind: 'text', text: '<script>alert(1)</script>正常文本' }])
  })

  it('parseAnswer 分段与列表项', () => {
    const blocks = parseAnswer('第一段[1]。\n\n- 列表一\n- 列表二[2]\n第二段。')
    expect(blocks.map((b) => b.kind)).toEqual(['paragraph', 'list-item', 'list-item', 'paragraph'])
    const third = blocks[2]
    if (third.kind !== 'list-item') throw new Error('expected list-item')
    expect(third.segments).toContainEqual({ kind: 'citation', index: 2 })
  })

  it('parseAnswer 空内容返回空数组，标题符号被剥离', () => {
    expect(parseAnswer('')).toEqual([])
    const heading = parseAnswer('## 报销标准')[0]
    if (heading.kind !== 'paragraph') throw new Error('expected paragraph')
    expect(heading.segments).toEqual([{ kind: 'text', text: '报销标准' }])
  })

  it('有序列表保留序号', () => {
    const blocks = parseAnswer('1. 第一步\n2. 第二步[1]\n10、第十步')
    expect(blocks).toMatchObject([
      { kind: 'list-item', ordered: true, index: 1 },
      { kind: 'list-item', ordered: true, index: 2 },
      { kind: 'list-item', ordered: true, index: 10 },
    ])
  })

  it('Markdown 表格解析表头与数据行，列数对齐', () => {
    const blocks = parseAnswer('| 城市 | 上限 |\n| --- | --- |\n| 北京 | 500 元[1] |\n| 上海 |')
    expect(blocks).toHaveLength(1)
    const table = blocks[0]
    if (table.kind !== 'table') throw new Error('expected table')
    expect(table.headers).toHaveLength(2)
    expect(table.rows).toHaveLength(2)
    expect(table.rows[0][1]).toContainEqual({ kind: 'citation', index: 1 })
    expect(table.rows[1][1]).toEqual([])
  })

  it('代码块原样保留且内部 [n] 不算引用', () => {
    const content = '示例：\n```bash\ncurl x # [1]\n```\n结论[2]'
    const blocks = parseAnswer(content)
    expect(blocks[1]).toEqual({ kind: 'code-block', language: 'bash', text: 'curl x # [1]' })
    expect(citedIndexes(content)).toEqual([2])
  })

  it('安全链接放行 https/站内，危险协议降级为文本', () => {
    expect(parseInline('[制度](https://example.com/a)')).toEqual([
      { kind: 'link', text: '制度', href: 'https://example.com/a' },
    ])
    expect(parseInline('[内部](/knowledge)')).toEqual([{ kind: 'link', text: '内部', href: '/knowledge' }])
    expect(parseInline('[点我](javascript:alert(1))')).toEqual([{ kind: 'text', text: '点我' }])
    expect(safeHref('//evil.example.com')).toBeNull()
    expect(safeHref('data:text/html;base64,x')).toBeNull()
  })

  it('citedIndexes 去重排序', () => {
    expect(citedIndexes('a[3] b[1] c[3] d[10]')).toEqual([1, 3, 10])
    expect(citedIndexes('无引用')).toEqual([])
  })
})
