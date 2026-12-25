<script setup lang="ts">
import { useRouter } from 'vue-router'
import { ElButton } from 'element-plus'
import 'element-plus/es/components/button/style/css'

const router = useRouter()
</script>

<template>
  <div class="page empty-state">
    <p class="code">403</p>
    <h1>无权访问</h1>
    <p class="mut">该页面仅对系统管理员开放。如需权限，请联系管理员调整你的角色。</p>
    <ElButton type="primary" @click="router.push('/')">返回知识问答</ElButton>
  </div>
</template>

<style scoped>
.empty-state {
  text-align: center;
  padding-top: 96px;
  display: grid;
  gap: 12px;
  justify-items: center;
}
.code {
  font-size: 56px;
  font-weight: 700;
  color: var(--navy);
  letter-spacing: 0.04em;
}
h1 {
  font-size: 20px;
}
</style>
