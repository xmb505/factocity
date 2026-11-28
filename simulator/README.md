# kappa-sim · 河童一厂 引擎 Phase A

Kotlin 2.1 / JVM 21 / Ktor 3.0.3 / coroutines / Jackson。10 Hz tick，1 tick = 1 模拟秒（`speed` 1/4/10 表示每 tick 推进几模拟秒）。
契约以 `docs/AI/事件契约_v0.md`（v0）为准，本目录只读 `config/`，所有产出落在 `simulator/` 内。

## 跑起来

```bash
cd /home/xmb505/coding/factocity/simulator
JAVA_HOME=/usr/lib/jvm/temurin-21-jdk-amd64 ~/.local/opt/gradle-8.10.2/bin/gradle installDist
KAPPA_PORT=8787 build/install/kappa-sim/bin/kappa-sim --port 8787
```

- 端口：`--port` / 环境变量 `KAPPA_PORT`，默认 8787。
- 配置目录：`--config <dir>` / `FACTOCITY_CONFIG`，默认依次找 `../config`、`../../config`、`config`。
- `--speed 4`（1/4/10）、`--seed N`（随机种子，默认 20261127 ⇒ 同种子同一班次可复现）、`--no-jsonl`。
- `--headless --until 17:31`：不启 HTTP，直接把一整班跑完（毫秒级），自检用。
- `--list`：打印排班/工站初始化，不跑仿真。
- `KAPPA_DEBUG=1`：headless 每 200 tick dump 一次工站/人员状态。

产物：`runs/<yyyyMMdd-HHmmss>.jsonl`（每 10 模拟秒一条 slim `keyframe`，其余为 `event`）。

## 端点

| 方法 | 路径 | 说明 |
| :-- | :-- | :-- |
| GET | `/health` | `{"ok":true,"tick":..,"paused":..,"speed":..,"rss_kb":..}` |
| GET | `/state` | 最新全量快照（与 SSE 帧同构） |
| GET | `/events` | SSE：先 `event: hello`，之后每 tick 一帧 `event: tick` |
| POST | `/control` | `{"action":"pause\|resume\|speed\|seek","value":1\|4\|10\|"17:00"}` |

SSE 用 `MutableStateFlow` 承载最新帧 ⇒ 慢客户端天然丢旧帧、只拿最新帧（StateFlow 合并），不堆积。
`/control` 同时接受 query 参数形式 `?action=speed&value=4`。

## 快照字段（对齐契约 v0）

`tick / sim_time / speed / paused / workers[] / stations[] / stats{} / feed[]`

- worker：`id name role job pos[2] facing intent exec station bubble avatar tags[] fov`
  - `intent`：`work | slack | toilet | smoke | meeting | lunch | off_shift | absent`
  - `exec`：`walking | waiting | busy`
  - `fov`：班组长/安全员为 `{dir, range, cone}`，其余为 `null`（Phase B 抓摸鱼用，字段已留）
- station：`id name kind auto state in out in_cap in_cap_per_part out_cap progress operator cycle_ticks rect work_pos`
  - `state`：`RUNNING | STARVED | BLOCKED | UNATTENDED | IDLE`（`FAULT` 未实现）
  - **`in_cap` 的口径**：配置里的 `in_cap` 是**每个料号**的上限（否则多料号工站会被单一料号占满仓位，永久 `STARVED` 死锁，实测踩过）。快照里 `in_cap = in_cap_per_part × requires.size`，`in` 是所有料号合计，前端画进度条用这两个即可。

## 班次（全部由 `config/factory.json.shift` 驱动）

07:55 开机（人从西侧过道进厂）→ 08:00 打卡 `shift_start` → 08:00–08:10 早会（Z_MEET）→ 上工 →
12:00–13:30 午休（Z_REST）→ 13:30 上工 → 16:00–16:10 吸烟窗 + 0–20 min 个人漂移（Z_SMOKE，`smoke_drift` 事件带计划/实际时刻）→
17:00–17:30 打扫（工站效率 ×0.5，`cleanup`）→ 17:30 `shift_end`。
摸鱼/上厕所按人设概率随机触发（W10 因幡帝最高），进入 `slack`/`toilet` 临时意图并走到休息区/饮水机/厕所。

## 物流

- 网格可走性 = 障碍物占格；`blocks_sight` 只进视野遮挡表（`Grid.sightOk`），不影响走路。
- A* 8 邻接、斜走不切墙角；**其他人不是障碍**（可擦肩，`test`目标是格子不是人）。
- 巡逻点若落在货架格上（`lead_route` 的 `[22,8]`/`[12,8]` 正好压在 RACK_A/B 上），自动 BFS 吸附到最近可走格。
- 工站按 `requires → produces` 流转：下游从上游 `outBuf` 拉料，每料号独立上限；`cycle_ticks` 秒完成一件。
- `kind=warehouse`（ST01）是无限库存：每 `cycle_ticks` 补 `produces.size` 件、按最少料号轮转，只受 `out_cap` 限制 ⇒ 不会因为仓库没人而全厂永久饿死。
- `kind=finished`（ST09）`produces` 为空：一个周期 ⇒ `stats.produced + 1`。
- `kind=scrap`（ST10）`requires/produces` 皆空 ⇒ Phase A 恒 `IDLE`。
- 开班热启动：`hot_start.wip` 按 `requires` 塞进下游工站 `inBuf`（受每料号上限约束），并落一条 `wip_partial` 事件。

## 人员

16 人（2 班组长/安全员 + 12 工人 + 2 实习生）。排班硬编码在 `World.init` 的 `staffing` 表：

| 工站 | 人 | 备注 |
| :-- | :-- | :-- |
| ST01 来料仓 | W08, W06 | |
| ST02 外壳注塑 | — | auto |
| ST03 去毛刺 | W03 | |
| ST04 主板入壳 | W05 | |
| ST05 刷 OpenWRT | — | auto |
| ST06 功能测试 | W07 | |
| ST07 装电源 | W10, W11 | |
| ST08 包装装箱 | W09, W13(师傅), W15(实习生) | |
| ST09 成品仓/OQC | W14(师傅), W16(实习生), W12 | W12 今日缺勤 ⇒ `absent` |
| ST10 返修 | — | 恒 `UNATTENDED`，用来验证无人值守事件 |
| 巡逻 | W01 `lead_route` / W02 `safety_route` | |

## 事件（JSONL）

已发：`shift_start / meeting / cleanup / shift_end / wip_partial / station_run / station_starved / station_blocked / station_unattended / smoke_drift`。
工站状态事件是**边沿触发**（状态变化才发），避免每 tick 刷屏。

## Phase A 明确没做（交给 Phase B）

1. **抓摸鱼/吵架/冲突**：`fov` 只算存在（朝向+视锥+距离），没有锥体命中判定、没有 `slack_spotted / scold / conflict_*` 事件；`stats.caught/conflicts` 恒 0。
2. **实习生/师徒行为**：W15/W16 只是普通工人被排到师傅所在工站，没有跟人、没有 `intern_solo / intern_caught`，没有「师傅不在就发呆」。
3. **`FAULT` 设备故障**：状态机里没有故障树，ST10 也没有返修流程（`scrapped` 恒 0）。
4. **工件血缘/节拍统计**：没有 `unit_id`，没有 Cycle Time / Lead Time / 良率，`produced` 只是 ST09 计数。
5. **换线/派工/重新分配**：`/control` 只有 pause/resume/speed/seek，没有 reassign；排班是硬编码不是配置。
6. **物料搬运实物化**：拉料是瞬时转移，W06「搬运/线边配送」没有真的推车往返；没有 AGV/叉车。
7. **多班次/跨零点**：只模拟一班白班，时间在 24h 内取模，没有夜班/交接班。
8. **`/control seek` 的副作用**：直接改时钟，不会重放中间状态（工站进度/事件不回填），只适合「跳着看」。
9. **`FAULT`/`IDLE` 之外的状态**（`meeting/lunch` 时工站集体 `UNATTENDED` 是真实后果，但没有「停线」聚合状态）。
10. **鉴权/CORS/压缩**：没做，假定只在本机/Vite 代理后面。
11. **测试框架**：没有 JUnit；自检靠 `--headless --until HH:MM` + `KAPPA_DEBUG=1`。
12. **JSONL 体积**：整班约 8–15 MB（每 10 模拟秒一条 slim keyframe），没做压缩/分段。

## 已知坑（写下来省得 Phase B 再踩）

- 入料容量若按「总容量」限流 ⇒ 多料号工站死锁（见上）。
- 巡逻路线点可能落在不可走格，A* 会返回 null，必须吸附。
- `World.init` 里发事件时 `onLine` 还没挂上 ⇒ 首条 `wip_partial` 会丢；现在改成 `emitBootEvents()` 在挂 sink 后调用。
- 关掉 stdout 重定向后 Netty 绑定失败只报栈，不退出码非零（Phase B 可加端口探测/重试）。
