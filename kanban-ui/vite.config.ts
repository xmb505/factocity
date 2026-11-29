import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { dirname, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'

// 花名册大头照与 sim-ui 共用同一套仓库素材（assets/thpdp/raw/*.png），
// 这里直接把 assets/thpdp 挂成静态根，页面用 /raw/<avatar> 引用，不复制图片。
const here = dirname(fileURLToPath(import.meta.url))

// 物流看板只有一个上游：后端 :8000。
// /api/v1 全部经 Vite 代理转发，前端代码里不出现任何上游主机名。
const proxy = {
  '/api/v1': {
    target: 'http://127.0.0.1:8000',
    changeOrigin: true,
  },
}

export default defineConfig({
  plugins: [react()],
  publicDir: resolve(here, '../assets/thpdp'),
  server: {
    port: 5174,
    strictPort: true,
    proxy,
  },
  preview: {
    port: 5174,
    strictPort: true,
    proxy,
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
  },
})
