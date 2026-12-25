<script setup lang="ts">
import { useRouter } from 'vue-router'
import { ElButton } from 'element-plus'
import 'element-plus/es/components/button/style/css'

const router = useRouter()
</script>

<template>
  <div class="page empty-state">
    <p class="code">404</p>
    <h1>页面不存在</h1>
    <p class="mut">你访问的地址可能已变更，或链接有误。</p>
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
