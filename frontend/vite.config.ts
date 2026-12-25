import { fileURLToPath, URL } from 'node:url'
import { defineConfig } from 'vite'
import vue from '@vitejs/plugin-vue'

// 构建产物直接输出到后端静态目录，由 Spring Boot 单端口（8082）托管。
export default defineConfig({
  plugins: [vue()],
  resolve: {
    alias: {
      '@': fileURLToPath(new URL('./src', import.meta.url)),
    },
  },
  server: {
    port: 5173,
    proxy: {
      '/api': 'http://localhost:8082',
      '/mcp': 'http://localhost:8082',
    },
  },
  build: {
    outDir: '../src/main/resources/static',
    // outDir 在项目根目录之外，必须显式开启清空，否则旧分包会残留。
    emptyOutDir: true,
    // 路由懒加载把管理端等视图拆出首屏；框架层单独成包便于长缓存。
    // 注意：不要把 element-plus 整体 manualChunks——会绕过 tree-shaking，
    // 按需引入靠命名导入 + 逐组件样式导入实现（见各视图）。
    rollupOptions: {
      output: {
        manualChunks: {
          vendor: ['vue', 'vue-router', 'pinia', 'axios'],
        },
      },
    },
  },
})
