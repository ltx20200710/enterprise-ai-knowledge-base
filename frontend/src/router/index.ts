import { createRouter, createWebHistory, type RouteLocationNormalized } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import type { Role } from '@/types/api'

declare module 'vue-router' {
  interface RouteMeta {
    title?: string
    requiresAuth?: boolean
    roles?: Role[]
    /** 登录页等全屏页不套应用框架 */
    bare?: boolean
  }
}

export const router = createRouter({
  history: createWebHistory(),
  routes: [
    {
      path: '/login',
      name: 'login',
      component: () => import('@/views/LoginView.vue'),
      meta: { title: '登录', bare: true },
    },
    {
      path: '/',
      name: 'chat',
      component: () => import('@/views/ChatView.vue'),
      meta: { title: '知识问答', requiresAuth: true },
    },
    {
      path: '/knowledge',
      name: 'knowledge',
      component: () => import('@/views/KnowledgeView.vue'),
      meta: { title: '知识库', requiresAuth: true },
    },
    {
      path: '/mcp',
      name: 'mcp',
      component: () => import('@/views/McpView.vue'),
      meta: { title: 'MCP 工具', requiresAuth: true },
    },
    {
      path: '/profile',
      name: 'profile',
      component: () => import('@/views/ProfileView.vue'),
      meta: { title: '个人中心', requiresAuth: true },
    },
    {
      path: '/admin',
      name: 'admin',
      component: () => import('@/views/AdminView.vue'),
      meta: { title: '管理端', requiresAuth: true, roles: ['SYS_ADMIN'] },
    },
    {
      path: '/403',
      name: 'forbidden',
      component: () => import('@/views/ForbiddenView.vue'),
      meta: { title: '无权访问', requiresAuth: true },
    },
    {
      path: '/:pathMatch(.*)*',
      name: 'not-found',
      component: () => import('@/views/NotFoundView.vue'),
      meta: { title: '页面不存在' },
    },
  ],
})

/** 守卫判定（纯函数便于单测）：返回重定向目标或 null（放行）。 */
export function guardDecision(
  to: Pick<RouteLocationNormalized, 'name' | 'fullPath' | 'meta'>,
  state: { isLoggedIn: boolean; role: Role | null },
): { name: string; query?: Record<string, string> } | null {
  if (to.meta.requiresAuth && !state.isLoggedIn) {
    return { name: 'login', query: { redirect: to.fullPath } }
  }
  if (to.name === 'login' && state.isLoggedIn) {
    return { name: 'chat' }
  }
  if (to.meta.roles?.length && (!state.role || !to.meta.roles.includes(state.role))) {
    return { name: 'forbidden' }
  }
  return null
}

router.beforeEach((to) => {
  const auth = useAuthStore()
  const decision = guardDecision(to, { isLoggedIn: auth.isLoggedIn, role: auth.user?.role ?? null })
  if (decision) return decision
  document.title = to.meta.title ? `${to.meta.title} · 智库 · 企业知识问答` : '智库 · 企业知识问答'
  return true
})
