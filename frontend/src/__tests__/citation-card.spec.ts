import { describe, expect, it } from 'vitest'
import { mount } from '@vue/test-utils'
import CitationCard from '@/components/CitationCard.vue'
import AnswerText from '@/components/AnswerText.vue'
import type { Citation } from '@/types/api'

const citation: Citation = {
  docId: 1,
  docTitle: '差旅费报销制度',
  section: '住宿标准',
  chunkId: 9,
  snippet: '一线城市住宿上限为每晚 500 元。',
  score: 0.91,
}

describe('引用渲染', () => {
  it('CitationCard 默认折叠，点击展开原文片段', async () => {
    const wrapper = mount(CitationCard, { props: { citation, index: 1 } })
    expect(wrapper.text()).toContain('差旅费报销制度')
    expect(wrapper.text()).toContain('相关度 高')
    expect(wrapper.text()).not.toContain('%')
    expect(wrapper.find('.cite-head').attributes('aria-expanded')).toBe('false')
    expect(wrapper.text()).not.toContain('上限为每晚')
    await wrapper.find('.cite-head').trigger('click')
    expect(wrapper.find('.cite-head').attributes('aria-expanded')).toBe('true')
    expect(wrapper.text()).toContain('上限为每晚 500 元')
  })

  it('AnswerText 引用上标可点击并转义 HTML', async () => {
    const wrapper = mount(AnswerText, {
      props: { content: '上限 500 元[1]。<img src=x onerror=alert(1)>' },
    })
    expect(wrapper.find('img').exists()).toBe(false)
    expect(wrapper.text()).toContain('<img')
    expect(wrapper.find('.cite-mark').element.tagName).toBe('BUTTON')
    await wrapper.find('.cite-mark').trigger('click')
    expect(wrapper.emitted('cite')).toEqual([[1]])
  })
  it('AnswerText 渲染表格/代码块/有序序号/安全链接', () => {
    const wrapper = mount(AnswerText, {
      props: {
        content:
          '1. 第一步\n| 城市 | 上限 |\n| --- | --- |\n| 北京 | 500 |\n```\ncode [9]\n```\n[制度](https://example.com) [坏](javascript:alert(1))',
      },
    })
    expect(wrapper.find('.list-index').text()).toBe('1.')
    expect(wrapper.find('table').exists()).toBe(true)
    expect(wrapper.find('pre code').text()).toContain('code [9]')
    const links = wrapper.findAll('a')
    expect(links).toHaveLength(1)
    expect(links[0].attributes('rel')).toContain('noopener')
  })
})
