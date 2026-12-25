import { describe, expect, it } from 'vitest'
import { guardDecision } from '@/router'

describe('路由守卫', () => {
  it('未登录访问受保护页跳登录并带 redirect', () => {
    const decision = guardDecision(
      { name: 'knowledge', fullPath: '/knowledge', meta: { requiresAuth: true } },
      { isLoggedIn: false, role: null },
    )
    expect(decision).toEqual({ name: 'login', query: { redirect: '/knowledge' } })
  })

  it('已登录访问登录页跳问答主页', () => {
    const decision = guardDecision(
      { name: 'login', fullPath: '/login', meta: {} },
      { isLoggedIn: true, role: 'EMPLOYEE' },
    )
    expect(decision).toEqual({ name: 'chat' })
  })

  it('非管理员访问管理端跳 403，管理员放行', () => {
    const to = {
      name: 'admin',
      fullPath: '/admin',
      meta: { requiresAuth: true, roles: ['SYS_ADMIN' as const] },
    }
    expect(guardDecision(to, { isLoggedIn: true, role: 'EMPLOYEE' })).toEqual({ name: 'forbidden' })
    expect(guardDecision(to, { isLoggedIn: true, role: 'DEPT_ADMIN' })).toEqual({ name: 'forbidden' })
    expect(guardDecision(to, { isLoggedIn: true, role: 'SYS_ADMIN' })).toBeNull()
  })

  it('普通受保护页已登录放行，公开页未登录放行', () => {
    expect(
      guardDecision(
        { name: 'chat', fullPath: '/', meta: { requiresAuth: true } },
        { isLoggedIn: true, role: 'EMPLOYEE' },
      ),
    ).toBeNull()
    expect(
      guardDecision({ name: 'login', fullPath: '/login', meta: {} }, { isLoggedIn: false, role: null }),
    ).toBeNull()
  })
})
