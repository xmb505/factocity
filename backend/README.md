# Factocity 物流看板后端（WP-1）

FastAPI + SQLite，给河童模拟器（:8787）与前端看板（:5173）提供物流账本。
**无内部时钟、无倍速概念**：一切时间来自请求里的 `sim_unix`（`sim_sec` 兼容别名）；
只有连续两拍 `POST /api/v1/clock` 都是 `line_active=true` 才累加在途件滞留、判定丢件，
下班/停线/复工的跨度（例如过夜）不计工时。

实现严格对齐 **`docs/AI/联动契约_v1.md`（2026-11-29 冻结）**。

## 运行

```bash
cd backend
python3 -m venv .venv && .venv/bin/pip install fastapi uvicorn pytest httpx
./run.sh                      # exec uvicorn app:app --port ${PORT:-8000}
# 或
.venv/bin/python app.py       # 等价（PORT 环境变量可覆盖端口）
python3 -m pytest -q          # 验收测试
```

启动时读取 `../config/factory.json` 与 `../config/cast.json`；文件缺失/损坏会打
warning 并降级为内置默认值（10 工站 / 8 名关键角色）。数据库文件 `backend/kanban.db`
（可用 `KANBAN_DB` 覆盖；`KANBAN_SEED_WIP=0` 关闭按 `hot_start.wip` 预置输入缓存）。

## 端点（契约 §5）

| 方法 | 路径 | 说明 |
| --- | --- | --- |
| POST | `/api/v1/clock` | `sim_unix, sim_time, line_active` → `lost_checked` + LOST 告警（未知字段忽略） |
| POST | `/api/v1/scan/out` | 发号 / 扣 BOM / 污染继承 / HSE / 返 `serial_no`、`consumed`、`in_buf`、`out_buf` |
| POST | `/api/v1/scan/in` | 上游 `out_buf-1`、到达站 `in_buf+1`、污染并入、`archived_upstream` |
| POST | `/api/v1/supervisor/revive` | `mode=lost\|qa`；3 次升级、QA 送 ST10 |
| POST | `/api/v1/supervisor/spot_check` | `delta=-1`、强制报告、扣款责任人、空气件坐实 |
| POST | `/api/v1/qa/resolve` | repaired → ST09、`修复xN`；scrapped → 终态 + 定责/申诉 |
| GET | `/api/v1/kanban/state` | 契约 §12 整帧（双缓冲、污染、活跃告警 9 键、统计、归档）+ `workers_meta` 纯人事档案 |
| GET | `/api/v1/workers` | `{"ok":true,"workers":{...}}`，与 `kanban/state.workers_meta` 同结构 |
| GET | `/api/v1/kanban/stream` | SSE：`hello` → `state`（变化时 ≤1 帧/秒，空闲 15s keep-alive） |
| GET | `/api/v1/items/{serial_no}` | 拆机溯源（history / tainted_by / alerts） |
| GET | `/api/v1/health` | `{"ok":true,"service":"factocity-kanban","contract":"v1","db":"ok","items":n,"alerts":n}` |

错误统一信封（契约 §1.2）：`{"ok":false,"error":{"code","message","field"?},"sim_sec":n}`，
`code ∈ INVALID_PARAM / NOT_FOUND / CONFLICT / UNAVAILABLE`；FastAPI 默认 422 已改写为
`400 INVALID_PARAM`。

## 规则实现要点

- **发号**：`<ITEM_TYPE大写>_<8位大写十六进制>`，**全局自增不分品类**（契约 §3），
  phantom 同样占号。
- **BOM 扣料**：按工站 `requires` 每件各扣 1，允许扣负 → `DISHONESTY`（error）；
  扣负时不再消费具体工件行（实物本就没扫进来）。
- **污染池**：按 `(station_id, item_type)` 维护；出库污染名单 = 被消耗品类池并集 +
  操作人；入库并入搬运人；该品类输入缓存归零即清空该品类池。
- **幽灵件**：不扣料、计件照算、**不即时告警**；靠丢件或班长点检揭发（`PHANTOM` error）。
- **丢件**：仅当上一拍与这一拍都 `line_active=true` 时才按 clock 间隔累加滞留，≥ 工站
  `lost_timeout_sec` 判 `LOST`（warn）；单次跨度超过 3600s 视为跳时防呆（只重置基准）。
  停线期间计时冻结、不新报 LOST；复工时在途件滞留清零、计时从当前 `sim_unix` 重新起算。
  复活 3 次升级（error），再丢 → 升级管理层（error）。
- **HSE**：每次 `scan/out` 独立判定——`nfc_id != worker_id`（借卡代扫）与
  `worker_id ∉ certified_stations`（无证操作）可同时出两条 `HSE`（warn）。
- **质检**：repaired → `repair_count+1`、`修复xN`、进 ST09 输入缓存；scrapped → 终态
  `enable=0`。定责口径以 `docs/Human/对于逻辑问题的回应.txt` Q3 为准：
  `labor`（隐蔽来料损坏、工人已付出劳动）**不扣工资**、不出申诉单，文案转「向供应商索赔」；
  `skill`（技术/分心疏忽致损）扣 `qa_scrap_fine`（默认 100 元）并生成申诉单
  （`appeal.status="pending"`，工人可继续找班组长上诉）。
- **点检**：`delta` 固定 -1，落 `spot_check` + `deduction` 审计，责任人缺省 `W01`；
  若该站该品类有未揭发的幽灵件则坐实并出 `PHANTOM`。
- **金额**：`factory.json` 的 `money.spot_check_fine` / `money.qa_scrap_fine` 优先，
  缺省 50 / 100（契约只要求字段存在，费率后端自定）。
- **告警正文**：新产生的 `msg` 用中文站名（`ST07` → 装电源/配件）、员工姓名
  （`W12` → 芙兰朵露）和中文物料名（`shell_ok` → 合格外壳），并保留 `serial_no`；
  `__PREV_SHIFT__` / 未知 id 原样输出，不编造。物料名默认取内置 BOM 中文表
  （与 kanban-ui 同源），`factory.json` 可用 `item_labels` 逐键覆盖。历史告警不追溯改写。
  物料码与责任人另以结构化字段 `item_type` / `worker_id` 给出（见下节），文案本身不变。
- **`workers_meta`**：`{ [id]: {id, name, job, role, avatar} }`，直接来自
  `cast.json` 的 `people`；**纯人事档案**，不含 pos/坐标/state/exec/在岗状态等实时字段。

## 告警结构化字段（`item_type` / `worker_id`）

`alerts` 表新增两个**可为 NULL** 的列，`GET /kanban/state`、各操作响应的
`alerts[]`（以及 `GET /items/{serial_no}.alerts`）统一返回 **9 键**：

`level, code, serial_no, station_id, msg, sim_unix, sim_date, item_type, worker_id`

`item_type` / `worker_id` 无可靠归因时为 `null`（不是空串）；中文 `msg` 文案保持不变，
前端/播报继续用 `msg`，模拟器与核账改用这两个字段，不再从 `msg` 里硬抠物料名。

| code | `item_type` | `worker_id` |
| --- | --- | --- |
| `DISHONESTY` | 被扣到负的物料码 | 操作人（QA 复活场景为 `operator_id`） |
| `PHANTOM` | 该件物料码 | 刷码人 |
| `HSE` | `null` | **实操人**（`worker_id`；刷卡人 `nfc_id` 只留在 `msg`/审计） |
| `DEFECT` | 物料码 | 责任产出人（定责对象，未知时回退班组长） |
| `WRONG_MATERIAL` | 实际扣减的物料码 | 操作人 |
| `LOST` | `null` | `null`（暂无法可靠归因，不硬造） |

老库启动时用 `PRAGMA table_info` 检测并幂等 `ALTER TABLE alerts ADD COLUMN`，不删库重建；
历史告警两列保持 `NULL`，不回填、不改写。

## 与契约的已知偏差（有意，均不影响冻结字段）

1. **归档记录存单行**：契约 §4.4 说"上游记录 `enable=0` + 到达站新建活跃记录"，但
   `items.serial_no` 是 UNIQUE（派工单要求），无法同号两行。实现为一条记录移到到达站并
   `enable=0/archived`；跨站流转历史由 `audit_logs` 提供，`GET /items/{serial_no}`
   的 `history` 仍完整。`archived_upstream` 语义不变。
2. **QA 模式扣减品类**：契约写"扣原站该品类"，若该件品类不在原站 `requires`
   （如 ST02 产出 shell），退化为扣原站首个 BOM 品类（一个次品占一套输入物料）。
   这样 `in_buf` 才可能出现契约描述的"扣后为负 → DISHONESTY"，语义也更接近
   「原站输入缓存 -1」。
3. **`state.stations[].lost`**：按 `stagnant_sec` 降序最多 50 条（契约要求）。
4. **SSE**：除 `state` 心跳外不补发历史帧；慢客户端天然只保留最新帧（生成器阻塞）。

## 表结构

`items`（契约 10 列 + 追溯扩展列）、`taint_pools`（`station_id, item_type` 联合主键，
按品类分池）、`alerts`（含可为 NULL 的 `item_type` / `worker_id` 结构化归因列）、
`audit_logs`，另加 `station_ledger`（按品类的双缓冲计数，允许为负）与
`serial_seq`（全局发号计数）。
