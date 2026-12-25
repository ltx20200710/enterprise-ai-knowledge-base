<script setup lang="ts">
import { computed, onMounted, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import {
  ElButton,
  ElForm,
  ElFormItem,
  ElInput,
  ElMessage,
  ElProgress,
  type FormInstance,
  type FormRules,
} from 'element-plus'
import 'element-plus/es/components/button/style/css'
import 'element-plus/es/components/form/style/css'
import 'element-plus/es/components/form-item/style/css'
import 'element-plus/es/components/input/style/css'
import 'element-plus/es/components/message/style/css'
import 'element-plus/es/components/progress/style/css'
import { authApi, usageApi } from '@/api'
import { errorMessage } from '@/api/http'
import { useAuthStore } from '@/stores/auth'
import { formatCompact, formatNumber, formatPercent, roleLabel } from '@/utils/format'
import type { UsageMe } from '@/types/api'

const router = useRouter()
const auth = useAuthStore()

const usage = ref<UsageMe | null>(null)
const usageLoading = ref(false)
const usageError = ref('')

const quotaPercent = computed(() => {
  if (!usage.value || usage.value.quota <= 0) return 0
  return Math.min(100, (usage.value.totalTokens / usage.value.quota) * 100)
})
const maxByKb = computed(() => Math.max(1, ...(usage.value?.byKb.map((b) => b.tokens) ?? [1])))

async function load(): Promise<void> {
  usageLoading.value = true
  usageError.value = ''
  try {
    const [me, u] = await Promise.all([authApi.me(), usageApi.me()])
    auth.setUser(me)
    usage.value = u
  } catch (err) {
    usageError.value = errorMessage(err, '个人数据加载失败')
  } finally {
    usageLoading.value = false
  }
}

onMounted(load)

const pwdFormRef = ref<FormInstance>()
const pwdForm = reactive({ oldPassword: '', newPassword: '', confirm: '' })
const pwdSaving = ref(false)
const pwdRules: FormRules = {
  oldPassword: [{ required: true, message: '请输入当前密码', trigger: 'blur' }],
  newPassword: [
    { required: true, message: '请输入新密码', trigger: 'blur' },
    { min: 6, max: 64, message: '密码长度 6–64 个字符', trigger: 'blur' },
  ],
  confirm: [
    { required: true, message: '请再次输入新密码', trigger: 'blur' },
    {
      validator: (_rule, value: string, callback) =>
        value === pwdForm.newPassword ? callback() : callback(new Error('两次输入的新密码不一致')),
      trigger: 'blur',
    },
  ],
}

async function changePassword(): Promise<void> {
  if (!pwdFormRef.value) return
  const valid = await pwdFormRef.value.validate().catch(() => false)
  if (!valid) return
  pwdSaving.value = true
  try {
    await authApi.changePassword({ oldPassword: pwdForm.oldPassword, newPassword: pwdForm.newPassword })
    ElMessage.success('密码已修改，请使用新密码重新登录')
    auth.clear()
    await router.push({ name: 'login' })
  } catch (err) {
    ElMessage.error(errorMessage(err, '修改密码失败'))
  } finally {
    pwdSaving.value = false
  }
}

async function logout(): Promise<void> {
  try {
    await authApi.logout()
  } catch {
    // 接口失败也清本地态
  }
  auth.clear()
  await router.push({ name: 'login' })
}
</script>

<template>
  <div class="page">
    <div class="page-head">
      <div>
        <h1>个人中心</h1>
        <p class="sub">账号信息、用量配额与安全设置。</p>
      </div>
      <ElButton type="danger" plain @click="logout">退出登录</ElButton>
    </div>

    <div class="grid">
      <section class="card card-pad">
        <div class="card-title"><span>用户信息</span></div>
        <dl v-if="auth.user" class="info-list">
          <div>
            <dt>姓名</dt>
            <dd>{{ auth.user.displayName }}</dd>
          </div>
          <div>
            <dt>账号</dt>
            <dd>{{ auth.user.username }}</dd>
          </div>
          <div>
            <dt>部门</dt>
            <dd>{{ auth.user.departmentName || '未分配（仅公开知识库）' }}</dd>
          </div>
          <div>
            <dt>角色</dt>
            <dd>{{ roleLabel(auth.user.role) }}</dd>
          </div>
        </dl>
      </section>

      <section class="card card-pad">
        <div class="card-title"><span>我的用量（当月）</span></div>
        <p v-if="usageLoading" class="mut">用量加载中…</p>
        <div v-else-if="usageError" class="state-box">
          <p class="state-error">{{ usageError }}</p>
          <ElButton size="small" @click="load">重试</ElButton>
        </div>
        <template v-else-if="usage">
          <div class="usage-stats">
            <div>
              <p class="stat-value">{{ formatNumber(usage.questionCount) }}</p>
              <p class="mut">本月问答</p>
            </div>
            <div>
              <p class="stat-value">{{ formatCompact(usage.totalTokens) }}</p>
              <p class="mut">本月 Token</p>
            </div>
            <div>
              <p class="stat-value">{{ formatCompact(usage.quota) }}</p>
              <p class="mut">本月 Token 配额</p>
            </div>
          </div>
          <div class="quota">
            <div class="quota-head">
              <span>当月配额使用</span>
              <span class="mut">
                {{ formatNumber(usage.totalTokens) }} / {{ formatNumber(usage.quota) }}（{{
                  formatPercent(usage.quota > 0 ? usage.totalTokens / usage.quota : 0)
                }}）
              </span>
            </div>
            <ElProgress
              :percentage="quotaPercent"
              :stroke-width="10"
              :status="quotaPercent >= 90 ? 'exception' : quotaPercent >= 70 ? 'warning' : undefined"
            />
          </div>
          <div v-if="usage.byKb.length" class="by-kb">
            <p class="by-kb-title">按知识库分布</p>
            <div v-for="item in usage.byKb" :key="item.kbName" class="bar-row">
              <span class="bar-label">{{ item.kbName }}</span>
              <span class="bar-track">
                <span class="bar-fill" :style="{ width: `${(item.tokens / maxByKb) * 100}%` }"></span>
              </span>
              <span class="bar-value">{{ formatCompact(item.tokens) }}</span>
            </div>
          </div>
        </template>
        <p v-else class="mut">暂无用量数据。</p>
      </section>

      <section class="card card-pad">
        <div class="card-title"><span>修改密码</span></div>
        <ElForm ref="pwdFormRef" :model="pwdForm" :rules="pwdRules" label-position="top">
          <ElFormItem label="当前密码" prop="oldPassword">
            <ElInput
              v-model="pwdForm.oldPassword"
              type="password"
              show-password
              autocomplete="current-password"
            />
          </ElFormItem>
          <ElFormItem label="新密码" prop="newPassword">
            <ElInput
              v-model="pwdForm.newPassword"
              type="password"
              show-password
              autocomplete="new-password"
            />
          </ElFormItem>
          <ElFormItem label="确认新密码" prop="confirm">
            <ElInput v-model="pwdForm.confirm" type="password" show-password autocomplete="new-password" />
          </ElFormItem>
          <ElButton type="primary" :loading="pwdSaving" @click="changePassword">修改密码</ElButton>
          <p class="mut pwd-hint">修改成功后需使用新密码重新登录。</p>
        </ElForm>
      </section>
    </div>
  </div>
</template>

<style scoped>
.grid {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(320px, 1fr));
  gap: 18px;
  align-items: start;
}
.info-list {
  display: grid;
  gap: 14px;
}
.info-list div {
  display: flex;
  gap: 16px;
  font-size: 14px;
}
.info-list dt {
  width: 52px;
  flex: none;
  color: var(--muted);
}
.info-list dd {
  font-weight: 550;
}
.usage-stats {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 12px;
  margin-bottom: 18px;
}
.stat-value {
  font-size: 24px;
  font-weight: 700;
  color: var(--navy);
}
.quota-head {
  display: flex;
  justify-content: space-between;
  font-size: 13.5px;
  font-weight: 600;
  margin-bottom: 8px;
}
.by-kb {
  margin-top: 20px;
  display: grid;
  gap: 9px;
}
.by-kb-title {
  font-size: 13.5px;
  font-weight: 650;
  color: var(--navy);
}
.bar-row {
  display: grid;
  grid-template-columns: 110px 1fr 56px;
  gap: 10px;
  align-items: center;
  font-size: 12.5px;
}
.bar-label {
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
  color: #33465c;
}
.bar-track {
  height: 8px;
  border-radius: 99px;
  background: #eef2f7;
  overflow: hidden;
}
.bar-fill {
  display: block;
  height: 100%;
  border-radius: 99px;
  background: linear-gradient(90deg, var(--accent), var(--accent-bright));
}
.bar-value {
  text-align: right;
  color: var(--muted);
}
.pwd-hint {
  margin-top: 12px;
}
</style>
