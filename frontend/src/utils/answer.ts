/**
 * 回答文本安全解析：把纯文本拆成结构化块，模板用文本插值渲染（禁止 v-html）。
 * 支持的轻量 Markdown：空行分段、无序/有序列表（保留序号）、**加粗**、
 * `行内代码`、[文本](链接)（仅 http/https/mailto 与站内相对链接）、
 * 管道表格、``` 代码块、引用标记 [1] [2]。不安全链接降级为纯文本。
 */

export type AnswerSegment =
  | { kind: 'text'; text: string }
  | { kind: 'strong'; text: string }
  | { kind: 'code'; text: string }
  | { kind: 'link'; text: string; href: string }
  | { kind: 'citation'; index: number }

export type AnswerBlock =
  | { kind: 'paragraph'; segments: AnswerSegment[] }
  | { kind: 'list-item'; ordered: boolean; index: number | null; segments: AnswerSegment[] }
  | { kind: 'table'; headers: AnswerSegment[][]; rows: AnswerSegment[][][] }
  | { kind: 'code-block'; language: string; text: string }

const INLINE_RE = /(\*\*[^*]+\*\*|`[^`\n]+`|\[[^\]\n]+\]\((?:[^()\s]|\([^()\s]*\))+\)|\[\d+\])/g

/** 仅放行 http/https/mailto 与站内相对路径，javascript:/data: 等一律拒绝。 */
export function safeHref(raw: string): string | null {
  const href = raw.trim()
  if (/^(https?:\/\/|mailto:)/i.test(href)) return href
  if (/^\/(?!\/)/.test(href) || href.startsWith('#')) return href
  return null
}

export function parseInline(line: string): AnswerSegment[] {
  const segments: AnswerSegment[] = []
  let last = 0
  for (const match of line.matchAll(INLINE_RE)) {
    const idx = match.index ?? 0
    if (idx > last) segments.push({ kind: 'text', text: line.slice(last, idx) })
    const token = match[0]
    if (token.startsWith('**')) {
      segments.push({ kind: 'strong', text: token.slice(2, -2) })
    } else if (token.startsWith('`')) {
      segments.push({ kind: 'code', text: token.slice(1, -1) })
    } else if (/^\[\d+\]$/.test(token)) {
      segments.push({ kind: 'citation', index: Number(token.slice(1, -1)) })
    } else {
      const linkMatch = /^\[([^\]]+)\]\(((?:[^()\s]|\([^()\s]*\))+)\)$/.exec(token)
      const href = linkMatch ? safeHref(linkMatch[2]) : null
      if (linkMatch && href) {
        segments.push({ kind: 'link', text: linkMatch[1], href })
      } else if (linkMatch) {
        // 不安全链接只保留可见文本，不生成可点击地址
        segments.push({ kind: 'text', text: linkMatch[1] })
      } else {
        segments.push({ kind: 'text', text: token })
      }
    }
    last = idx + token.length
  }
  if (last < line.length) segments.push({ kind: 'text', text: line.slice(last) })
  return segments.filter((s) => s.kind === 'citation' || s.text.length > 0)
}

function splitTableRow(line: string): string[] {
  const trimmed = line.trim().replace(/^\|/, '').replace(/\|$/, '')
  return trimmed.split('|').map((cell) => cell.trim().replace(/\\\|/g, '|'))
}

function isTableSeparator(line: string): boolean {
  const cells = splitTableRow(line)
  return cells.length > 0 && cells.every((cell) => /^:?-{3,}:?$/.test(cell))
}

export function parseAnswer(content: string): AnswerBlock[] {
  if (!content) return []
  const lines = content.split('\n')
  const blocks: AnswerBlock[] = []
  let i = 0
  while (i < lines.length) {
    const line = lines[i].trim()
    if (!line) {
      i += 1
      continue
    }
    // 代码块：```lang ... ```（未闭合时取到文末，不丢内容）
    const fence = /^```([\w-]*)\s*$/.exec(line)
    if (fence) {
      const body: string[] = []
      i += 1
      while (i < lines.length && !/^```\s*$/.test(lines[i].trim())) {
        body.push(lines[i])
        i += 1
      }
      i += 1 // 跳过闭合围栏（或越过文末）
      blocks.push({ kind: 'code-block', language: fence[1] ?? '', text: body.join('\n') })
      continue
    }
    // 表格：表头行 + 分隔行 + 数据行
    if (line.includes('|') && i + 1 < lines.length && isTableSeparator(lines[i + 1])) {
      const headers = splitTableRow(line).map((cell) => parseInline(cell))
      const rows: AnswerSegment[][][] = []
      i += 2
      while (i < lines.length && lines[i].trim() && lines[i].includes('|')) {
        const cells = splitTableRow(lines[i])
        // 列数与表头对齐：缺列补空、多列截断，避免渲染错位
        rows.push(headers.map((_, col) => parseInline(cells[col] ?? '')))
        i += 1
      }
      blocks.push({ kind: 'table', headers, rows })
      continue
    }
    const orderedMatch = /^(\d{1,3})(?:[.）)]\s+|、\s*)(.*)$/.exec(line)
    if (orderedMatch) {
      blocks.push({
        kind: 'list-item',
        ordered: true,
        index: Number(orderedMatch[1]),
        segments: parseInline(orderedMatch[2]),
      })
      i += 1
      continue
    }
    const listMatch = /^[-·•*]\s+(.*)$/.exec(line)
    if (listMatch) {
      blocks.push({
        kind: 'list-item',
        ordered: false,
        index: null,
        segments: parseInline(listMatch[1]),
      })
      i += 1
      continue
    }
    blocks.push({
      kind: 'paragraph',
      segments: parseInline(line.replace(/^#{1,6}\s+/, '')),
    })
    i += 1
  }
  return blocks
}

/** 回答中实际引用到的编号集合（1 起），用于高亮对应引用卡片；代码块内的 [n] 不算引用。 */
export function citedIndexes(content: string): number[] {
  const withoutCode = content.replace(/```[\s\S]*?(```|$)/g, '')
  const set = new Set<number>()
  for (const m of withoutCode.matchAll(/\[(\d+)\](?!\()/g)) set.add(Number(m[1]))
  return [...set].sort((a, b) => a - b)
}
