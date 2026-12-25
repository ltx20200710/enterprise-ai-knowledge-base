<script setup lang="ts">
import { reactive, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import {
  ElButton,
  ElForm,
  ElFormItem,
  ElInput,
  ElMessage,
  type FormInstance,
  type FormRules,
} from 'element-plus'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/form/style/css'
import 'element-plus/es/components/form-item/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/es/components/message/style/css'
import { authApi } from '@/api'
import { errorMessage } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import type { UserInfo } from '@/types/api'

const route = useRoute()
const router = useRouter()
const auth = useAuthStore()

const mode = ref<'login' | 'register'>('login')
const submitting = ref(false)
const formRef = ref<FormInstance>()

const form = reactive({
  username: '',
  password: '',
  displayName: '',
})

const rules: FormRules = {
  username: [
    { required: true, message: '请输入账号', trigger: 'blur' },
    { min: 3, max: 32, message: '账号长度 3–32 个字符', trigger: 'blur' },
  ],
  password: [
    { required: true, message: '请输入密码', trigger: 'blur' },
    { min: 6, max: 64, message: '密码长度 6–64 个字符', trigger: 'blur' },
  ],
  displayName: [{ required: true, message: '请输入姓名', trigger: 'blur' }],
}

function switchMode(next: 'login' | 'register'): void {
  mode.value = next
  formRef.value?.clearValidate()
}

async function submit(): Promise<void> {
  if (!formRef.value || submitting.value) return
  const valid = await formRef.value.validate().catch(() => false)
  if (!valid) return
  submitting.value = true
  try {
    let result: { token?: string; user: UserInfo }
    if (mode.value === 'login') {
      result = await authApi.login({ username: form.username.trim(), password: form.password })
    } else {
      result = await authApi.register({
        username: form.username.trim(),
        password: form.password,
        displayName: form.displayName.trim(),
      })
      // 注册接口若不直接返回 token，则用刚注册的账号自动登录
      if (!result.token) {
        result = await authApi.login({ username: form.username.trim(), password: form.password })
      }
    }
    auth.setSession(result.token as string, result.user)
    ElMessage.success(mode.value === 'login' ? '登录成功' : '注册成功，已自动登录')
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : '/'
    await router.push(redirect.startsWith('/') && !redirect.startsWith('//') ? redirect : '/')
  } catch (err) {
    ElMessage.error(errorMessage(err, mode.value === 'login' ? '登录失败' : '注册失败'))
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <section class="login-intro">
      <div class="brand brand-lg">
        <span class="mark">智</span>
        <span>智库</span>
        <span class="brand-sub">企业知识问答</span>
      </div>
      <h1>让企业知识<br />随问随答，有据可查</h1>
      <p>
        制度、流程、产品与技术文档统一入库，回答附引用原文；按部门权限隔离检索范围， 知识库同时通过 MCP
        协议开放给内部智能体工具调用。
      </p>
      <ul>
        <li>引用溯源：每条回答标注来源文档与章节</li>
        <li>权限隔离：仅检索本人有权访问的知识库</li>
        <li>拒答机制：知识库无依据时明确说明，不编造</li>
      </ul>
    </section>
    <section class="login-panel card">
      <div class="mode-tabs" role="tablist" aria-label="登录或注册">
        <button
          type="button"
          role="tab"
          :aria-selected="mode === 'login'"
          :class="{ active: mode === 'login' }"
          @click="switchMode('login')"
        >
          登录
        </button>
        <button
          type="button"
          role="tab"
          :aria-selected="mode === 'register'"
          :class="{ active: mode === 'register' }"
          @click="switchMode('register')"
        >
          注册
        </button>
      </div>
      <ElForm ref="formRef" :model="form" :rules="rules" label-position="top" @submit.prevent="submit">
        <ElFormItem label="账号" prop="username">
          <ElInput v-model="form.username" placeholder="请输入账号" autocomplete="username" />
        </ElFormItem>
        <template v-if="mode === 'register'">
          <ElFormItem label="姓名" prop="displayName">
            <ElInput v-model="form.displayName" placeholder="请输入姓名" autocomplete="name" />
          </ElFormItem>
          <p class="register-note">注册后由管理员分配部门，未分配前可访问公开知识库。</p>
        </template>
        <ElFormItem label="密码" prop="password">
          <ElInput
            v-model="form.password"
            type="password"
            show-password
            placeholder="请输入密码"
            :autocomplete="mode === 'login' ? 'current-password' : 'new-password'"
            @keyup.enter="submit"
          />
        </ElFormItem>
        <ElButton type="primary" size="large" class="submit-btn" :loading="submitting" @click="submit">
          {{ mode === 'login' ? '登 录' : '注 册' }}
        </ElButton>
      </ElForm>
      <p class="login-foot">
        {{ mode === 'login' ? '还没有账号？' : '已有账号？' }}
        <button type="button" class="link-btn" @click="switchMode(mode === 'login' ? 'register' : 'login')">
          {{ mode === 'login' ? '注册新账号' : '直接登录' }}
        </button>
      </p>
    </section>
  </div>
</template>

<style scoped>
.login-page {
  min-height: 100vh;
  display: grid;
  grid-template-columns: 1.15fr 1fr;
  background: linear-gradient(135deg, #0b1e36 0%, var(--navy) 55%, #14456b 100%);
}
.login-intro {
  color: #dbe7f3;
  padding: 56px 64px;
  display: flex;
  flex-direction: column;
  justify-content: center;
  gap: 22px;
}
.brand-lg {
  font-size: 20px;
}
.brand-lg .mark {
  width: 38px;
  height: 38px;
  font-size: 18px;
}
.login-intro h1 {
  font-size: 38px;
  line-height: 1.3;
  font-weight: 650;
  color: #fff;
  letter-spacing: 0.01em;
}
.login-intro p {
  font-size: 15px;
  line-height: 1.8;
  color: #a9c0d8;
  max-width: 520px;
}
.login-intro ul {
  list-style: none;
  display: grid;
  gap: 10px;
  font-size: 14px;
  color: #c3d2e3;
}
.login-intro li::before {
  content: '';
  display: inline-block;
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--accent-bright);
  margin-right: 10px;
  vertical-align: 2px;
}
.login-panel {
  align-self: center;
  justify-self: center;
  width: min(400px, calc(100vw - 32px));
  padding: 32px 32px 24px;
}
.mode-tabs {
  display: flex;
  gap: 24px;
  border-bottom: 1px solid var(--line);
  margin-bottom: 22px;
}
.mode-tabs button {
  font-size: 16px;
  font-weight: 600;
  color: var(--muted);
  padding: 0 2px 10px;
  border-bottom: 2px solid transparent;
  margin-bottom: -1px;
}
.mode-tabs button.active {
  color: var(--navy);
  border-bottom-color: var(--accent);
}
.submit-btn {
  width: 100%;
  margin-top: 6px;
}
.register-note {
  background: var(--accent-soft);
  color: #33465c;
  border-radius: 8px;
  padding: 10px 12px;
  font-size: 13px;
  line-height: 1.6;
  margin-bottom: 18px;
}
.link-btn {
  color: var(--accent);
  font-size: inherit;
  padding: 2px 4px;
}
.link-btn:hover {
  text-decoration: underline;
}
.login-foot {
  text-align: center;
  color: var(--muted);
  font-size: 13.5px;
  margin-top: 18px;
}
@media (max-width: 900px) {
  .login-page {
    grid-template-columns: 1fr;
    padding: 28px 0 40px;
    align-content: start;
  }
  .login-intro {
    padding: 12px 28px 24px;
    gap: 14px;
  }
  .login-intro h1 {
    font-size: 26px;
  }
  .login-intro ul {
    display: none;
  }
}
</style>
