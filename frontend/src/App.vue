<script setup lang="ts">
import { computed } from 'vue'
import { RouterLink, RouterView, useRoute, useRouter } from 'vue-router'
import { ElConfigProvider, ElDropdown, ElDropdownItem, ElDropdownMenu } from 'element-plus'
import zhCn from 'element-plus/es/locale/lang/zh-cn'
import 'element-plus/es/components/config-provider/style/css'
import 'element-plus/es/components/dropdown/style/css'
import 'element-plus/es/components/dropdown-menu/style/css'
import 'element-plus/es/components/dropdown-item/style/css'
import { useAuthStore } from '@/stores/auth'
import { authApi } from '@/api'
import { roleLabel } from '@/utils/format'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const bare = computed(() => route.meta.bare === true)
const initial = computed(() => (auth.user?.displayName || auth.user?.username || '员').slice(0, 1))

async function onCommand(cmd: string): Promise<void> {
  if (cmd === 'profile') {
    await router.push({ name: 'profile' })
  } else if (cmd === 'logout') {
    try {
      await authApi.logout()
    } catch {
      // 登出接口失败也清本地态
    }
    auth.clear()
    await router.push({ name: 'login' })
  }
}
</script>

<template>
  <ElConfigProvider :locale="zhCn">
    <RouterView v-if="bare" />
    <div v-else class="shell">
      <header class="topbar">
        <div class="topbar-inner">
          <RouterLink class="brand" to="/">
            <span class="mark">智</span>
            <span>智库</span>
            <span class="brand-sub">企业知识问答</span>
          </RouterLink>
          <nav class="main-nav">
            <RouterLink to="/">知识问答</RouterLink>
            <RouterLink to="/knowledge">知识库</RouterLink>
            <RouterLink to="/mcp">MCP 工具</RouterLink>
            <RouterLink v-if="auth.isAdmin" to="/admin">管理端</RouterLink>
          </nav>
          <ElDropdown v-if="auth.user" trigger="click" @command="onCommand">
            <button class="user-chip" type="button">
              <span class="avatar">{{ initial }}</span>
              <span class="u-meta">
                <span>{{ auth.user.displayName }}</span>
                <br />
                <span class="u-dept">{{ auth.user.departmentName }} · {{ roleLabel(auth.user.role) }}</span>
              </span>
            </button>
            <template #dropdown>
              <ElDropdownMenu>
                <ElDropdownItem command="profile">个人中心</ElDropdownItem>
                <ElDropdownItem command="logout" divided>退出登录</ElDropdownItem>
              </ElDropdownMenu>
            </template>
          </ElDropdown>
        </div>
      </header>
      <main class="shell-main">
        <RouterView />
      </main>
    </div>
  </ElConfigProvider>
</template>
