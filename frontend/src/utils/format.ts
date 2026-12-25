/** 展示格式化工具：纯函数，可单测。 */

export function newRequestId(): string {
  if (typeof crypto !== 'undefined' && 'randomUUID' in crypto) return crypto.randomUUID()
  return `req-${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 10)}`
}

/** 1234567 → 1,234,567；大数缩写 1.2万 / 3.4亿（统计卡用）。 */
export function formatNumber(n: number | null | undefined): string {
  if (n === null || n === undefined || Number.isNaN(n)) return '—'
  return Math.round(n).toLocaleString('zh-CN')
}

export function formatCompact(n: number | null | undefined): string {
  if (n === null || n === undefined || Number.isNaN(n)) return '—'
  const abs = Math.abs(n)
  if (abs >= 1e8) return `${trimZero(n / 1e8)}亿`
  if (abs >= 1e4) return `${trimZero(n / 1e4)}万`
  return formatNumber(n)
}

function trimZero(v: number): string {
  return v.toFixed(1).replace(/\.0$/, '')
}

export function formatBytes(bytes: number | null | undefined): string {
  if (bytes === null || bytes === undefined || Number.isNaN(bytes) || bytes < 0) return '—'
  if (bytes < 1024) return `${bytes} B`
  if (bytes < 1024 * 1024) return `${trimZero(bytes / 1024)} KB`
  if (bytes < 1024 * 1024 * 1024) return `${trimZero(bytes / (1024 * 1024))} MB`
  return `${trimZero(bytes / (1024 * 1024 * 1024))} GB`
}

/** 0.923 → 92.3%；已是百分数（>1）则直接加 %。 */
export function formatPercent(v: number | null | undefined): string {
  if (v === null || v === undefined || Number.isNaN(v)) return '—'
  const pct = v <= 1 ? v * 100 : v
  return `${pct.toFixed(1).replace(/\.0$/, '')}%`
}

export function formatLatency(ms: number | null | undefined): string {
  if (ms === null || ms === undefined || Number.isNaN(ms)) return '—'
  if (ms < 1000) return `${Math.round(ms)} ms`
  return `${(ms / 1000).toFixed(1).replace(/\.0$/, '')} s`
}

/** ISO 时间 → 2026-12-25 12:30；无法解析时原样返回。 */
export function formatDateTime(iso: string | null | undefined): string {
  if (!iso) return '—'
  const d = new Date(iso)
  if (Number.isNaN(d.getTime())) return iso
  const pad = (v: number) => String(v).padStart(2, '0')
  return `${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`
}

/** 相对日期短标签：今天 / 昨天 / MM-DD（趋势图轴用）。 */
export function formatDayLabel(dateStr: string, now: Date = new Date()): string {
  const d = new Date(`${dateStr}T00:00:00`)
  if (Number.isNaN(d.getTime())) return dateStr
  const startOf = (x: Date) => new Date(x.getFullYear(), x.getMonth(), x.getDate()).getTime()
  const diffDays = Math.round((startOf(now) - startOf(d)) / 86400000)
  if (diffDays === 0) return '今天'
  if (diffDays === 1) return '昨天'
  const pad = (v: number) => String(v).padStart(2, '0')
  return `${pad(d.getMonth() + 1)}-${pad(d.getDate())}`
}

export function roleLabel(role: string | null | undefined): string {
  switch (role) {
    case 'SYS_ADMIN':
      return '系统管理员'
    case 'DEPT_ADMIN':
      return '部门管理员'
    case 'EMPLOYEE':
      return '员工'
    default:
      return role || '—'
  }
}

export function docStatusLabel(status: string): string {
  switch (status) {
    case 'QUEUED':
    case 'PENDING':
      return '排队中'
    case 'PARSING':
      return '解析中'
    case 'SPLITTING':
      return '切分中'
    case 'EMBEDDING':
      return '向量化中'
    case 'DONE':
    case 'READY':
      return '已完成'
    case 'FAILED':
      return '处理失败'
    default:
      return status
  }
}

export function visibilityLabel(v: string): string {
  switch (v) {
    case 'PUBLIC':
      return '全员可见'
    case 'DEPARTMENT':
      return '本部门可见'
    case 'PRIVATE':
      return '仅管理员'
    default:
      return v
  }
}

/** API Key 脱敏展示：优先用后端 maskedKey，其次拼前缀。 */
export function maskedKeyLabel(key: { maskedKey?: string; keyPrefix?: string }): string {
  if (key.maskedKey) return key.maskedKey
  if (key.keyPrefix) return `${key.keyPrefix}••••••••`
  return '••••••••'
}

/**
 * 相关度分档：检索分数是混合排序分、不是概率，禁止冒充百分比展示。
 * 入参可为 0–1 或 0–100，统一归一后分档。
 */
export function relevanceLabel(score: number | null | undefined): string {
  if (score === null || score === undefined || Number.isNaN(score)) return '—'
  const v = score > 1 ? score / 100 : score
  if (v >= 0.75) return '高'
  if (v >= 0.5) return '较高'
  if (v >= 0.3) return '中等'
  return '较低'
}
