import { defineConfig } from 'vite'
import react from '@vitejs/plugin-react'
import { resolve, join, extname } from 'node:path'
import { readFileSync, existsSync } from 'node:fs'
import type { Plugin } from 'vite'

const here = __dirname
const MOCK_DIR = resolve(here, 'public/mock')

/**
 * publicDir 被占用给立绘资源（../assets/thpdp → /raw/*.png），
 * 所以 frontend/public 不会自动被 Vite 提供。这个小插件补上 /mock/*：
 * dev 走中间件，build 时把文件 emit 进 dist。
 */
function mockDirPlugin(): Plugin {
  const mime: Record<string, string> = { '.json': 'application/json; charset=utf-8' }
  return {
    name: 'factocity-mock-dir',
    configureServer(server) {
      server.middlewares.use((req, res, next) => {
        const url = (req.url || '').split('?')[0]
        if (!url.startsWith('/mock/')) return next()
        const file = join(MOCK_DIR, url.slice('/mock/'.length))
        if (!file.startsWith(MOCK_DIR) || !existsSync(file)) return next()
        res.setHeader('Content-Type', mime[extname(file)] || 'application/octet-stream')
        res.setHeader('Cache-Control', 'no-cache')
        res.end(readFileSync(file))
      })
    },
    generateBundle() {
      const file = join(MOCK_DIR, 'snapshot.json')
      if (!existsSync(file)) return
      this.emitFile({
        type: 'asset',
        fileName: 'mock/snapshot.json',
        source: readFileSync(file),
      })
    },
  }
}

export default defineConfig({
  plugins: [react(), mockDirPlugin()],
  // 立绘直接用仓库里的 assets 目录，页面里写 /raw/083_00.png
  publicDir: resolve(__dirname, '../assets/thpdp'),
  // 单一数据源：全部代理到模拟器 :8787（白布只吃模拟器快照）
  server: {
    port: 5173,
    strictPort: true,
    proxy: {
      '/state': 'http://127.0.0.1:8787',
      '/events': 'http://127.0.0.1:8787',
      '/control': 'http://127.0.0.1:8787',
    },
  },
  // preview 不复用 server.proxy，单独配一份；端口同为 5173（与 dev 不同时跑）
  preview: {
    port: 5173,
    strictPort: true,
    proxy: {
      '/state': 'http://127.0.0.1:8787',
      '/events': 'http://127.0.0.1:8787',
      '/control': 'http://127.0.0.1:8787',
    },
  },
  build: {
    outDir: 'dist',
    emptyOutDir: true,
  },
})
