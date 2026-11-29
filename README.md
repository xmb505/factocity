# Factocity · 物流看板

> 现在的工厂太胡闹了。精益改善做成了折磨人、乱花钱。
> 所以我想了一套**对抗现实混乱**的模型:**物流看板**。

![物流看板](docs/images/kanban.jpg)

*物流看板:无人物流面市 · BOM 流向与账面。看板只看得到 IoT 设备上报的数据,看不到人在哪、在干嘛。*

## 这是什么

这个项目由三样东西组成:

| 组件 | 说明 | 状态 |
|---|---|---|
| **物流看板** `backend/` + `kanban-ui/` | 用**最少的 IoT 设备**实现物流监控:只靠扫码上报,还原库存、在制品、丢件、异常与追溯。模拟器模拟的是一家路由器厂,但 IoT 基座来自某世界五百强的实战思路。 | 可运行 |
| **幻想乡河童智造株式会社** `simulator/` + `sim-ui/` | **混乱模拟器**。一群东方 Project 角色在工厂里摸鱼、漏扫、借卡、丢件、甩锅,用来检验看板能不能在混乱中守住真相。 | 可运行 |
| **点检看板** | 纸质点检又傻又费人费时。做成电子版就是**打卡**:能提醒、能追溯到人。 | 规划中(模拟器已产出 `daily_inspect` 事件,独立看板未做) |

<!-- TODO: sim-ui 截图放 docs/images/sim.png 后取消注释
![混乱模拟器](docs/images/sim.png)
-->

### 核心铁律

- **看板与模拟器物理隔离**:看板只通过 API 看世界,不知道坐标,不知道模拟速度。
- **接口纯净**:`scan/out` 只收扫码枪真能知道的 4 个字段(`station_id` / `worker_id` / `item_type` / `sim_unix`),不开上帝视角。
- **时间只有一个整数**:`sim_unix`。

## 快速开始

```bash
./scripts/dev_all.sh        # 启动 backend:8000 / simulator:8787 / sim-ui:5173 / kanban-ui:5174
```

- 物流看板:http://localhost:5174
- 混乱模拟器:http://localhost:5173

文档见 `docs/`(契约在 `docs/AI/联动契约_v1.md`,设计共识在 `docs/Human-AI/index.html`)。

## 原作与致谢

- **原作**:上海爱丽丝幻乐团(东方 Project)
- **灵感来源**:作者在湖南呆过的某个路由器小厂;某个世界五百强的胡闹工厂
- **参与人员**:DeepSeek / Gemini / MiniMax / Qwen / Claude

## 声明与协议

- 本项目为**非商用**的东方 Project 二次创作,角色与素材版权归原作者所有。
- 想法与文档(物流看板模型)以 [CC BY-NC-SA 4.0](https://creativecommons.org/licenses/by-nc-sa/4.0/deed.zh-hans) 知识共享协议发布:可署名转载、改编,须非商用、相同方式共享。
- 涉及东方 Project 的素材不在此授权范围内。
- 人物与情节纯属虚构,如有雷同,说明你们厂也很胡闹。
