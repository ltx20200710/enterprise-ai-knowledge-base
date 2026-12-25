import { describe, expect, it } from 'vitest'
import {
  docStatusLabel,
  formatBytes,
  formatCompact,
  formatDateTime,
  formatDayLabel,
  formatLatency,
  formatNumber,
  formatPercent,
  maskedKeyLabel,
  relevanceLabel,
  roleLabel,
  visibilityLabel,
} from '@/utils/format'

describe('format', () => {
  it('formatNumber 千分位与空值', () => {
    expect(formatNumber(1234567)).toBe('1,234,567')
    expect(formatNumber(0)).toBe('0')
    expect(formatNumber(null)).toBe('—')
    expect(formatNumber(undefined)).toBe('—')
  })

  it('formatCompact 万/亿缩写', () => {
    expect(formatCompact(9999)).toBe('9,999')
    expect(formatCompact(12345)).toBe('1.2万')
    expect(formatCompact(10000)).toBe('1万')
    expect(formatCompact(250000000)).toBe('2.5亿')
  })

  it('formatBytes 单位换算', () => {
    expect(formatBytes(512)).toBe('512 B')
    expect(formatBytes(2048)).toBe('2 KB')
    expect(formatBytes(5 * 1024 * 1024)).toBe('5 MB')
    expect(formatBytes(-1)).toBe('—')
  })

  it('formatPercent 小数与百分数两种输入', () => {
    expect(formatPercent(0.923)).toBe('92.3%')
    expect(formatPercent(1)).toBe('100%')
    expect(formatPercent(85)).toBe('85%')
    expect(formatPercent(null)).toBe('—')
  })

  it('formatLatency 毫秒与秒', () => {
    expect(formatLatency(320)).toBe('320 ms')
    expect(formatLatency(2400)).toBe('2.4 s')
    expect(formatLatency(3000)).toBe('3 s')
  })

  it('formatDateTime 与非法输入', () => {
    expect(formatDateTime('2026-12-25T04:30:00')).toBe('2026-12-25 04:30')
    expect(formatDateTime('not-a-date')).toBe('not-a-date')
    expect(formatDateTime(null)).toBe('—')
  })

  it('formatDayLabel 今天/昨天/日期', () => {
    const now = new Date('2026-12-25T12:00:00')
    expect(formatDayLabel('2026-12-25', now)).toBe('今天')
    expect(formatDayLabel('2026-12-24', now)).toBe('昨天')
    expect(formatDayLabel('2026-12-20', now)).toBe('12-20')
  })

  it('枚举中文标签', () => {
    expect(roleLabel('SYS_ADMIN')).toBe('系统管理员')
    expect(roleLabel('DEPT_ADMIN')).toBe('部门管理员')
    expect(roleLabel('EMPLOYEE')).toBe('员工')
    expect(docStatusLabel('DONE')).toBe('已完成')
    expect(docStatusLabel('FAILED')).toBe('处理失败')
    expect(visibilityLabel('DEPARTMENT')).toBe('本部门可见')
  })

  it('maskedKeyLabel 脱敏展示', () => {
    expect(maskedKeyLabel({ maskedKey: 'sk-****1234' })).toBe('sk-****1234')
    expect(maskedKeyLabel({ keyPrefix: 'sk-abcd' })).toBe('sk-abcd••••••••')
    expect(maskedKeyLabel({})).toBe('••••••••')
  })
  it('relevanceLabel 分档不冒充百分比', () => {
    expect(relevanceLabel(0.91)).toBe('高')
    expect(relevanceLabel(0.6)).toBe('较高')
    expect(relevanceLabel(0.4)).toBe('中等')
    expect(relevanceLabel(0.1)).toBe('较低')
    expect(relevanceLabel(91)).toBe('高')
    expect(relevanceLabel(null)).toBe('—')
  })
})
