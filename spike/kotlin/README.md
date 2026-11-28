# Factocity × Kotlin/coroutines spike

**结论：可行（SPIKE PASS）** —— 14 个 coroutine actor + 10 Hz 世界时钟 + Ktor 3 SSE 全链路在本机 30 分钟内跑通，
冷启动构建 31 s、进程常驻 ~108–120 MB、SSE 实测 10.2 条/秒、暂停/倍速语义正确。

只做可行性验证，不是产品实现：没有渲染、没有物流规则、没有持久化、JSON 手搓（没引 kotlinx-serialization）。

## 结构

```
spike/kotlin/
├── gradlew, gradle/wrapper/           # Gradle 8.10.2 wrapper
├── build.gradle.kts                   # Kotlin 2.1.0 + Ktor 3.0.3, application 插件
├── gradle.properties                  # toolchain 钉在 temurin-21
└── src/main/kotlin/io/factocity/spike/Main.kt   # 全部仿真 + HTTP，~250 行
```

* 每个 worker = 1 个 `Channel<Tick>(64)` + 1 个 `launch(Dispatchers.Default)` 消费循环；
  worker 之间没有任何共享可变状态，只往汇总通道 `Channel<WorkerReport>` 发答复。
* 世界时钟：单调基准（`next += 100ms`，按 `System.nanoTime()` 补偿）10 Hz；每拍向 14 个 inbox 发 Tick，
  再收 14 条 WorkerReport（500 ms 超时兜底）→ 组 `Snapshot` → `MutableSharedFlow(replay=1)`
  同时喂 `/state`（`MutableStateFlow`）和 `/events`（SSE）。
* 暂停/倍速写进 Tick 的 `dtMs`（暂停 = dt 0），worker 不需要读到任何全局开关。

## 原始回执

### 下载 / 构建

| 步骤 | 实测 |
|---|---|
| services.gradle.org 下 Gradle 8.10.2 (136.7 MB) | **300 s 只拿到 21.5 MB（≈71 KB/s）超时** |
| 腾讯镜像 `mirrors.cloud.tencent.com/gradle/` 同文件 | **136,715,430 B / 5.10 s / 26.8 MB/s**，sha256 `31c55713…1524c26` |
| 冷构建（空 `GRADLE_USER_HOME=/tmp/gh-cold`，含全部依赖下载 + installDist） | **30.97 s**，下载后 gradle home 376 MB |
| 热构建 `installDist --no-daemon`（首次依赖解析那一轮） | BUILD SUCCESSFUL in 25 s，墙钟 26.0 s |
| `compileKotlin --rerun-tasks --no-daemon`（含配置阶段） | **8.83 s** |
| 依赖仓库 | repo1.maven.org ≈ **82 KB/s**（1 MB jar 平均）；`maven.aliyun.com/repository/public` 同文件 ≈ 966 KB/s，分段测速 14.9 MB/s → **全部走阿里云** |

> 网络是这次唯一的真实风险点：默认 repo1 / services.gradle.org 在这个网段基本不可用，换镜像后构建总耗时压到 31 s。

### 运行

| 指标 | 实测 |
|---|---|
| 启动到 `/health` 可访问（`bin/factocity-spike`，temurin-21） | **0.577 s** |
| `curl -N /events` 抓 2.05 s | **21 条 `data:` / 21 条 `event:`**（10.2 Hz），tick 5→25 连续无跳号 |
| 同上 5.0 s × 2 个并发客户端 | **各 51 条**，tick 7→57 连续无跳号 |
| RSS | `ps -o rss=` **108,064 kB**；`VmHWM` 108,064 kB；两个 SSE 客户端挂着时 119,908 kB |
| 线程数 | 空闲 40 → 2 个 SSE 客户端 52 |
| 暂停 | tick 63→73（时钟照走）但 `simMs` 冻结在 5800，`paused:true` |
| 倍速 3× | 300 ms 墙钟内 `simMs` 2600→3500（+900 ms） |

`/state` 样例（截断）：

```json
{"tick":4,"simMs":400,"simSec":0.4,"paused":false,"speed":1.0,"rssKb":92604,"buildMs":401,
 "workers":[{"id":0,"name":"Nitori","role":"engineering","status":"working","progress":0.333,"done":0,"msgs":4},
            {"id":1,"name":"Marisa","role":"assembly","status":"working","progress":0.258,"done":0,"msgs":4}, … 共 14 个]}
```

`/events` 首帧：

```
event: snapshot
data: {"tick":5,"simMs":500,"simSec":0.5,"paused":false,"speed":1.0,"rssKb":101116,…}
```

## 怎么再跑一遍

```bash
cd spike/kotlin
export JAVA_HOME=/usr/lib/jvm/temurin-21-jdk-amd64
GRADLE_HOME=~/.local/opt/gradle-8.10.2   # 本机解压的发行版；或 ./gradlew（会自己下 136MB）
$GRADLE_HOME/bin/gradle installDist --no-daemon
build/install/factocity-spike/bin/factocity-spike 18080 &
curl -s localhost:18080/state
timeout 2 curl -sN localhost:18080/events | grep -c '^data:'
curl -X POST -d '{"action":"pause"}' localhost:18080/control
curl -X POST -d '{"speed":3.0}'      localhost:18080/control
```

## 踩到的坑（都已绕过）

1. `services.gradle.org` 与 `repo1.maven.org` 在这个网段 ≈70–80 KB/s → 换腾讯/阿里云镜像。**必须换，否则这次 spike 下不来。**
2. 没有 `kotlinc`/`gradle`：下 136 MB 发行版解压到 `~/.local/opt/gradle-8.10.2`（仓库外，`rm -rf` 即可回滚），
   项目里同时留了 `./gradlew`。
3. Kotlin DSL + `apply(plugin="application")` 拿不到 `implementation` / `mainClass` 的 type-safe accessor，
   必须写 `add("implementation", …)` 和 `configure<JavaApplication> { … }`；用 `plugins {}` 块就没有这个麻烦
   （这里为了避开 `plugins.gradle.org` 的 marker 解析才用 buildscript + apply）。
4. JDK 21 + Kotlin 2.1.0 无告警；没试 25（按要求）。
5. Ktor 3.0 起 SSE 是独立 artifact `io.ktor:ktor-server-sse`，路由必须写 `sse("/events"){}`，
   不能塞在 `get(){}` 里。
6. 线程数随 SSE 连接增长（40→52/2 客户端），意味着居高并发时线程不是常数；100 个面板连接前需要压测
   （本 spike 未测，属**未验证项**）。

## 判据

能。Kotlin + coroutines 表达「每个工人一个 actor、彼此只发消息」比 Python asyncio 更直白，
10 Hz 快照 + SSE 的 CPU/内存代价可以忽略（108 MB 里绝大部分是 JVM 自身）；真正的成本在**构建链路**
（第一次 31 s 冷构建、136 MB Gradle 发行版、依赖得挂镜像），不在运行时。
