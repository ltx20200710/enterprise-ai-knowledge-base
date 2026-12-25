import { computed, ref } from 'vue'
import { defineStore } from 'pinia'
import type { Role, UserInfo } from '@/types/api'

const TOKEN_KEY = 'zhiku_token'
const USER_KEY = 'zhiku_user'

function readStoredUser(): UserInfo | null {
  try {
    const raw = localStorage.getItem(USER_KEY)
    return raw ? (JSON.parse(raw) as UserInfo) : null
  } catch {
    return null
  }
}

export const useAuthStore = defineStore('auth', () => {
  const token = ref(localStorage.getItem(TOKEN_KEY) ?? '')
  const user = ref<UserInfo | null>(readStoredUser())

  const isLoggedIn = computed(() => !!token.value && !!user.value)
  const isAdmin = computed(() => user.value?.role === 'SYS_ADMIN')
  const isDeptAdmin = computed(() => user.value?.role === 'DEPT_ADMIN')
  /** 可管理文档（上传/删除/重试）：系统管理员与部门管理员。 */
  const canManageDocs = computed(() => isAdmin.value || isDeptAdmin.value)

  function setSession(newToken: string, newUser: UserInfo): void {
    token.value = newToken
    user.value = newUser
    localStorage.setItem(TOKEN_KEY, newToken)
    localStorage.setItem(USER_KEY, JSON.stringify(newUser))
  }

  function setUser(newUser: UserInfo): void {
    user.value = newUser
    localStorage.setItem(USER_KEY, JSON.stringify(newUser))
  }

  function clear(): void {
    token.value = ''
    user.value = null
    localStorage.removeItem(TOKEN_KEY)
    localStorage.removeItem(USER_KEY)
  }

  function hasRole(...roles: Role[]): boolean {
    return !!user.value && roles.includes(user.value.role)
  }

  return { token, user, isLoggedIn, isAdmin, isDeptAdmin, canManageDocs, setSession, setUser, clear, hasRole }
})
