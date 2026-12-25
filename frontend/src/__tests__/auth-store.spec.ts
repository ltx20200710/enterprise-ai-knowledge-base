import { beforeEach, describe, expect, it } from 'vitest'
import { createPinia, setActivePinia } from 'pinia'
import { useAuthStore } from '@/stores/auth'
import type { UserInfo } from '@/types/api'

const admin: UserInfo = {
  id: 1,
  username: 'admin',
  displayName: '管理员',
  role: 'SYS_ADMIN',
  departmentId: null,
  departmentName: '',
}
const employee: UserInfo = {
  ...admin,
  id: 2,
  username: 'zhangsan',
  role: 'EMPLOYEE',
  departmentId: 3,
  departmentName: '财务部',
}

describe('auth store', () => {
  beforeEach(() => {
    localStorage.clear()
    setActivePinia(createPinia())
  })

  it('setSession 持久化并计算登录态/角色', () => {
    const auth = useAuthStore()
    expect(auth.isLoggedIn).toBe(false)
    auth.setSession('jwt-token', admin)
    expect(auth.isLoggedIn).toBe(true)
    expect(auth.isAdmin).toBe(true)
    expect(auth.canManageDocs).toBe(true)
    expect(localStorage.getItem('zhiku_token')).toBe('jwt-token')
  })

  it('员工无文档管理权限，部门管理员有', () => {
    const auth = useAuthStore()
    auth.setSession('t', employee)
    expect(auth.isAdmin).toBe(false)
    expect(auth.canManageDocs).toBe(false)
    expect(auth.hasRole('EMPLOYEE', 'SYS_ADMIN')).toBe(true)
    auth.setUser({ ...employee, role: 'DEPT_ADMIN' })
    expect(auth.canManageDocs).toBe(true)
  })

  it('clear 清空内存与持久化', () => {
    const auth = useAuthStore()
    auth.setSession('t', admin)
    auth.clear()
    expect(auth.isLoggedIn).toBe(false)
    expect(auth.user).toBeNull()
    expect(localStorage.getItem('zhiku_token')).toBeNull()
    expect(localStorage.getItem('zhiku_user')).toBeNull()
  })

  it('从 localStorage 恢复登录态', () => {
    localStorage.setItem('zhiku_token', 'saved')
    localStorage.setItem('zhiku_user', JSON.stringify(employee))
    setActivePinia(createPinia())
    const auth = useAuthStore()
    expect(auth.isLoggedIn).toBe(true)
    expect(auth.user?.departmentName).toBe('财务部')
  })
})
