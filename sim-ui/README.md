# Factocity 前端 · 白布

React 18 + Vite + TypeScript + Canvas2D，单页看板。只做「白布」，不做别的页面、不做登录。

## 跑起来

```bash
cd frontend
pnpm install
pnpm dev      # http://127.0.0.1:5173
pnpm build    # tsc --noEmit && vite build → dist/
```

## 数据来源

- Vite `server.proxy` 把 `/state`、`/events`、`/control` 代理到 `http://127.0.0.1:8787`（契约见 `docs/AI/事件契约_v0.md`）。
- `EventSource('/events')` 收 `hello` / `tick` 事件；每帧带到达时间戳，画布按相邻两帧间隔（默认 100ms）做线性插值，坐标不跳。
- **mock 回退**：2.5s 内没收到任何一帧，就断开 SSE、拉 `public/mock/snapshot.json`（16 工人 / 10 工站 / 40×24），并起一个 100ms 的本地小引擎：微动坐标、推进时钟、偶尔吐事件，保证画面一直是活的。后端起来后再刷页面即回到 LIVE。

> 注意：`publicDir` 被让给了立绘（`../assets/thpdp`），`frontend/public` 不会被 Vite 默认提供。
> 所以 `vite.config.ts` 里有个 `factocity-mock-dir` 小插件：dev 用中间件喂 `/mock/*`，build 时把文件 emit 进 `dist/mock/`。

## 立绘

`publicDir: resolve(__dirname, '../assets/thpdp')`，页面里写 `/raw/083_00.png`。
画布上只画 28–36px 的圆形头像（屏幕像素恒定）+ 状态色环；全身立绘只在右侧焦点卡里用。

## 布局几何

后端快照里没有工站矩形，只有 id/名字/状态。所以 `src/layout.ts` 是 `config/factory.json` 的只读复制（40×24 网格、10 个工站 rect、5 个区域）。
**改布局只改 `config/factory.json` 后重新导出 `src/layout.ts`**，别在代码里硬塞坐标。

## 文件

| 文件 | 作用 |
| :-- | :-- |
| `src/useSim.ts` | SSE 连接 + 10Hz 帧缓冲 + mock 引擎回退 |
| `src/draw.ts` | 全部 Canvas2D 绘制（网格 / 工站 / 视野扇形 / 头像 / 气泡 / 标签避让） |
| `src/components/Board.tsx` | 画布容器：rAF 渲染循环、滚轮缩放 0.5×–4×、拖拽平移、点选命中 |
| `src/components/StatsBar.tsx` | 顶部统计条 |
| `src/components/FocusCard.tsx` | 右侧焦点卡（立绘 + 名字/岗位/状态/所在站） |
| `src/components/Feed.tsx` | 事件播报流（最多 8 条） |
| `src/layout.ts` | 厂区静态几何（factory.json 的只读复制） |
| `public/mock/snapshot.json` | 一帧合法快照，后端没起时的底稿 |
