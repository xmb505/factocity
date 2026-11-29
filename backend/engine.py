"""Factocity 物流看板后端 · 规则引擎（对齐 联动契约 v1）。

核心约束
--------
后端没有内部时钟：所有时间都来自请求里的 ``sim_unix``（``sim_sec`` 仅作兼容别名）；
只有 ``POST /clock`` 且
``line_active=true`` 时才累加输出缓存滞留时长、判定丢件超时。

``Engine`` 不依赖 FastAPI；业务错误抛 ``KanbanError``，由 app 层转成契约 §1.2
的统一错误信封（INVALID_PARAM / NOT_FOUND / CONFLICT / UNAVAILABLE）。
"""

from __future__ import annotations

import json
import logging
import os
import re
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional

from db import (DEFAULT_EPOCH_LABEL, UNIX_DAY_SECONDS, Database, ordered_union,
                public_alert, sim_date_str)

log = logging.getLogger("factocity.kanban")

BASE_DIR = Path(__file__).resolve().parent
DEFAULT_FACTORY_PATH = BASE_DIR.parent / "config" / "factory.json"
DEFAULT_CAST_PATH = BASE_DIR.parent / "config" / "cast.json"
DEFAULT_DB_PATH = BASE_DIR / "kanban.db"

CONTRACT = "v1"
MAX_CLOCK_SKEW = 5  # 契约 §0.5：允许 ≤5 模拟秒抖动
DEFAULT_LOST_TIMEOUT_SEC = 300
# 单次 clock() 可计入「有效工时」的上限（秒）。
# 超过这个跨度视为手动 seek / 大跨度跳时：只推进计时基准，不把时长算成在途滞留，
# 否则一次 15.5 小时的过夜间隔就能把整条线在途件全判成 LOST（假丢件）。
MAX_ACTIVE_GAP_SEC = 3600
SERIAL_RE = re.compile(r"^[A-Z][A-Z0-9_]*_[0-9A-F]{8}$")

STATUS_CODES = {400: "INVALID_PARAM", 404: "NOT_FOUND", 409: "CONFLICT", 503: "UNAVAILABLE"}

# 告警码 → 默认 level（契约 §2.1）
ALERT_LEVELS = {
    "LOST": "warn",
    "DISHONESTY": "error",
    "PHANTOM": "error",
    "HSE": "warn",
    "DEFECT": "warn",
    "WRONG_MATERIAL": "error",
    # 冲正喜报：只作历史记录，落库即 acked，不计入活跃未处理
    "REFUND": "info",
}

# 内置默认工站表：config 缺失时降级使用
DEFAULT_STATIONS = [
    {"id": "ST01", "name": "香霖堂批发市场", "kind": "warehouse", "in_cap": 99, "out_cap": 24,
     "requires": [], "produces": ["pcb", "shell_raw", "adapter", "box"]},
    {"id": "ST02", "name": "外壳注塑", "kind": "process", "in_cap": 8, "out_cap": 8,
     "requires": ["shell_raw"], "produces": ["shell"]},
    {"id": "ST03", "name": "去毛刺/试装", "kind": "process", "in_cap": 6, "out_cap": 6,
     "requires": ["shell"], "produces": ["shell_ok"]},
    {"id": "ST04", "name": "主板入壳+天线", "kind": "process", "in_cap": 6, "out_cap": 6,
     "requires": ["shell_ok", "pcb"], "produces": ["router_bare"]},
    {"id": "ST05", "name": "刷 OpenWRT", "kind": "process", "in_cap": 6, "out_cap": 6,
     "requires": ["router_bare"], "produces": ["router_fw"]},
    {"id": "ST06", "name": "功能测试", "kind": "process", "in_cap": 6, "out_cap": 6,
     "requires": ["router_fw"], "produces": ["router_tested"]},
    {"id": "ST07", "name": "装电源/配件", "kind": "process", "in_cap": 6, "out_cap": 6,
     "requires": ["router_tested", "adapter"], "produces": ["router_kit"]},
    {"id": "ST08", "name": "包装装箱", "kind": "process", "in_cap": 6, "out_cap": 6,
     "requires": ["router_kit", "box"], "produces": ["router_packed"]},
    {"id": "ST09", "name": "成品仓/OQC", "kind": "finished", "in_cap": 12, "out_cap": 99,
     "requires": ["router_packed"], "produces": []},
    {"id": "ST10", "name": "是非曲直厅", "kind": "scrap", "in_cap": 4, "out_cap": 4,
     "requires": [], "produces": []},
]

DEFAULT_MONEY = {"spot_check_fine": 50.0, "qa_scrap_fine": 100.0, "lost_fine": 100.0}
DEFAULT_DEACTIVATE_OFF = {"ST01", "ST10"}

# 物料中文名（只用于告警正文，不参与账本/接口字段）。
# 与 kanban-ui 的 ITEM_LABEL 同源；factory.json 若提供 item_labels 则逐键覆盖。
DEFAULT_ITEM_LABELS = {
    "pcb": "主板",
    "shell_raw": "外壳毛坯",
    "shell": "外壳",
    "shell_ok": "合格外壳",
    "router_bare": "裸机",
    "router_fw": "刷机件",
    "router_tested": "测试机",
    "router_kit": "整机套件",
    "router_packed": "已装箱",
    "adapter": "电源",
    "box": "包装箱",
}

DEFAULT_CAST = {
    "meta": {"name": "幻想乡河童智造株式会社"},
    "people": [
        {"id": "W01", "name": "星熊勇仪", "role": "lead", "job": "班组长"},
        {"id": "W02", "name": "四季映姬", "role": "safety", "job": "安全员"},
        {"id": "W12", "name": "芙兰朵露", "role": "worker", "job": "装配"},
        {"id": "W19", "name": "因幡帝", "role": "worker", "job": "装配（摸鱼头子）"},
        {"id": "W22", "name": "藤原妹红", "role": "worker", "job": "返修/维修"},
        {"id": "W25", "name": "琪露诺", "role": "intern", "job": "实习生①"},
        {"id": "W26", "name": "大妖精", "role": "intern", "job": "实习生②"},
    ],
}


class KanbanError(Exception):
    """业务错误：status_code + 契约 error.code。"""

    def __init__(
        self,
        message: str,
        status_code: int = 400,
        code: Optional[str] = None,
        field: Optional[str] = None,
    ):
        super().__init__(message)
        self.message = message
        self.status_code = status_code
        self.code = code or STATUS_CODES.get(status_code, "INVALID_PARAM")
        self.field = field


@dataclass
class Station:
    id: str
    name: str
    kind: str = "process"
    requires: List[str] = field(default_factory=list)
    produces: List[str] = field(default_factory=list)
    in_cap: int = 8
    out_cap: int = 8
    deactivate_on_in: bool = True
    lost_timeout_sec: int = DEFAULT_LOST_TIMEOUT_SEC
    batch_scan_min: int = 2
    batch_scan_max: int = 5

    @property
    def types(self) -> List[str]:
        return ordered_union(self.requires, self.produces)


class FactoryConfig:
    """factory.json + cast.json 的只读视图，加载失败时降级为内置默认值。"""

    def __init__(
        self,
        factory_raw: Optional[dict] = None,
        cast_raw: Optional[dict] = None,
        factory_path: Optional[Path | str] = None,
        cast_path: Optional[Path | str] = None,
    ):
        factory_raw = factory_raw or {}
        cast_raw = cast_raw or {}

        self.stations: Dict[str, Station] = {}
        for raw in factory_raw.get("stations") or DEFAULT_STATIONS:
            sid = str(raw.get("id") or "").strip()
            if not sid:
                continue
            deactivate = raw.get("deactivate_on_in")
            if deactivate is None:
                deactivate = sid not in DEFAULT_DEACTIVATE_OFF
            self.stations[sid] = Station(
                id=sid,
                name=str(raw.get("name") or sid),
                kind=str(raw.get("kind") or "process"),
                requires=[str(x) for x in (raw.get("requires") or [])],
                produces=[str(x) for x in (raw.get("produces") or [])],
                in_cap=int(raw.get("in_cap") or 8),
                out_cap=int(raw.get("out_cap") or 8),
                deactivate_on_in=bool(deactivate),
                lost_timeout_sec=int(raw.get("lost_timeout_sec") or DEFAULT_LOST_TIMEOUT_SEC),
                batch_scan_min=int(raw.get("batch_scan_min") or 2),
                batch_scan_max=int(raw.get("batch_scan_max") or 5),
            )
        if not self.stations:
            self.stations = {s["id"]: Station(**s) for s in DEFAULT_STATIONS}

        people = cast_raw.get("people") or DEFAULT_CAST["people"]
        self.people: Dict[str, dict] = {str(p.get("id")): p for p in people if p.get("id")}
        self.lead_id = next(
            (pid for pid, p in self.people.items() if p.get("role") == "lead"), "W01"
        )
        self.qa_station_id = self._pick_by_kind("scrap", "ST10")
        self.repair_station_id = self._pick_by_kind("finished", "ST09")
        money = factory_raw.get("money") or {}
        self.money = {
            "spot_check_fine": float(
                money.get("spot_check_fine", DEFAULT_MONEY["spot_check_fine"])
            ),
            "qa_scrap_fine": float(money.get("qa_scrap_fine", DEFAULT_MONEY["qa_scrap_fine"])),
            "lost_fine": float(money.get("lost_fine", DEFAULT_MONEY["lost_fine"])),
        }
        # 告警正文用的物料人话：config 可覆盖，缺省用内置 BOM 中文名；未知 key 原样保留。
        self.item_labels: Dict[str, str] = dict(DEFAULT_ITEM_LABELS)
        self.item_labels.update(
            {str(k): str(v) for k, v in (factory_raw.get("item_labels") or {}).items()}
        )
        self.hot_start_wip: Dict[str, int] = dict(
            ((factory_raw.get("hot_start") or {}).get("wip") or {})
        )
        calendar = factory_raw.get("calendar") or {}
        self.epoch_label = str(calendar.get("epoch_label") or DEFAULT_EPOCH_LABEL)
        self.factory_path = str(factory_path) if factory_path else None
        self.cast_path = str(cast_path) if cast_path else None

    def _pick_by_kind(self, kind: str, preferred: str) -> str:
        if preferred in self.stations:
            return preferred
        for sid, st in self.stations.items():
            if st.kind == kind:
                return sid
        return next(iter(self.stations))

    def certified(self, worker_id: str) -> List[str]:
        """契约 §15.2：字段缺失时缺省 []（= 无任何工站资质）。"""
        person = self.people.get(worker_id) or {}
        return list(person.get("certified_stations") or [])

    @classmethod
    def load(
        cls,
        factory_path: Optional[Path | str] = None,
        cast_path: Optional[Path | str] = None,
    ) -> "FactoryConfig":
        factory_path = Path(
            factory_path or os.environ.get("FACTORY_CONFIG") or DEFAULT_FACTORY_PATH
        )
        cast_path = Path(cast_path or os.environ.get("CAST_CONFIG") or DEFAULT_CAST_PATH)
        return cls(
            cls._read_json(factory_path, "factory"),
            cls._read_json(cast_path, "cast"),
            factory_path,
            cast_path,
        )

    @staticmethod
    def _read_json(path: Path, label: str) -> dict:
        try:
            with open(path, encoding="utf-8") as fh:
                data = json.load(fh)
            if not isinstance(data, dict):
                raise ValueError("top-level json is not an object")
            log.info("已加载 %s 配置: %s", label, path)
            return data
        except FileNotFoundError:
            log.warning("缺少 %s 配置 %s，降级为内置默认值", label, path)
        except (OSError, ValueError) as exc:
            log.warning("读取 %s 配置 %s 失败(%s)，降级为内置默认值", label, path, exc)
        return {}


class Engine:
    def __init__(self, db: Database, config: FactoryConfig, seed_wip: bool = True):
        self.db = db
        self.config = config
        # 唯一时钟：UNIX 式单调秒（0 = 纪元第 1 年 1 月 1 日 00:00:00）
        self.sim_unix = 0
        self.sim_time = "08:00:00"
        self.line_active = False
        self.max_sim_unix = 0
        self.last_clock_sim_unix: Optional[int] = None
        self.version = 0
        if seed_wip:
            self._seed_wip()

    @property
    def sim_sec(self) -> int:
        """契约 v1 兼容别名：与 sim_unix 同值（新代码一律用 sim_unix）。"""
        return self.sim_unix

    @property
    def sim_date(self) -> str:
        """展示用纪年（由 sim_unix + factory.calendar.epoch_label 格式化）。"""
        return sim_date_str(self.sim_unix, self.config.epoch_label)

    # ------------------------------------------------------------- helpers
    def _station(self, station_id: str) -> Station:
        st = self.config.stations.get(station_id)
        if st is None:
            raise KanbanError(f"工站 {station_id} 不在 factory.json 中", 404)
        return st

    def _advance(self, sim_unix: int) -> int:
        """契约 §0.5：基于单调 sim_unix 不减，真回拨 >5 秒报 400；跨天不再 400。

        ``KANBAN_ALLOW_CLOCK_RESET=1`` 保留为「显式回拨调试开关」：只有需要重放/对齐
        历史数据时才打开；正常跨零点因为 sim_unix 单调递增，永远不会走到这里。
        """
        if sim_unix < self.max_sim_unix - MAX_CLOCK_SKEW:
            if os.environ.get("KANBAN_ALLOW_CLOCK_RESET") == "1":
                log.info("时钟回拨被允许（调试开关）：%s → %s（重置基准）", self.max_sim_unix, sim_unix)
                self.max_sim_unix = sim_unix
                self.last_clock_sim_unix = sim_unix
                self.sim_unix = sim_unix
                self.version += 1
                return sim_unix
            raise KanbanError(
                f"sim_unix 回拨超过 {MAX_CLOCK_SKEW} 秒：已见 {self.max_sim_unix}，"
                f"收到 {sim_unix}",
                400,
                field="sim_unix",
            )
        effective = max(self.max_sim_unix, sim_unix)
        if effective != self.max_sim_unix:
            self.max_sim_unix = effective
            self.version += 1
        self.sim_unix = effective
        return effective

    def _alert(
        self,
        code: str,
        msg: str,
        sim_sec: int,
        serial_no: Optional[str] = None,
        station_id: Optional[str] = None,
        level: Optional[str] = None,
        item_type: Optional[str] = None,
        worker_id: Optional[str] = None,
        acked: bool = False,
        deficit_qty: Optional[int] = None,
        first_negative_sim_unix: Optional[int] = None,
    ) -> Dict[str, Any]:
        self.version += 1
        return self.db.add_alert(
            level or ALERT_LEVELS.get(code, "warn"),
            code,
            msg,
            sim_sec,
            serial_no,
            station_id,
            item_type=item_type,
            worker_id=worker_id,
            acked=acked,
            deficit_qty=deficit_qty,
            first_negative_sim_unix=first_negative_sim_unix,
        )

    # ------------------------------------------------- 负库存去重（契约 v1.7 §7.3）
    def _reset_negative_state(self, station_id: str, item_type: str, sim: int) -> int:
        """回正分支：重置本轮去重状态，并自动 ack 该站该品类所有活跃 DISHONESTY。"""
        self.db.negative_state_reset(station_id, item_type, sim)
        acked = self.db.ack_dishonesty(station_id, item_type)
        if acked:
            self.db.add_audit(
                "dishonesty_acked",
                {"station_id": station_id, "item_type": item_type,
                 "acked": acked, "reason": "in_buf_recovered"},
                sim,
            )
        return acked

    def _negative_stock_alert(
        self,
        station_id: str,
        item_type: str,
        before: int,
        after: int,
        sim: int,
        serial_no: Optional[str],
        worker_id: Optional[str],
        msg: str,
    ) -> Optional[dict]:
        """按 v1.7 去重规则决定「扣成负数」时是否发 DISHONESTY。

        - 首次转负（before>=0 and after<0）：发 1 条，记 min_in_seen / first_negative。
        - 缺口加深（after < min_in_seen）：发 1 条，更新 min_in_seen。
        - 震荡（min_in_seen <= after < 0）：静默，不发。
        状态落库（negative_stock_state），重启后仍生效。
        """
        state = self.db.negative_state_get(station_id, item_type)
        min_seen = int(state["min_in_seen"])
        first_neg = state["first_negative_sim_unix"]
        # 「首次转负」只在本轮状态还没被写过时成立；状态里已有更深/相等的负值时，
        # 即便这次扣减前账面 >= 0（振荡回到 0）也不算新一轮，不许重新报。
        pristine = min_seen == 0 and first_neg is None
        first_dip = pristine and before >= 0 and after < 0
        deepening = after < min_seen
        if not (first_dip or deepening):
            return None  # 震荡区间：静默
        deficit_qty = -after          # 本轮最深负值就是本次扣后的值
        if first_neg is None:
            first_neg = sim
        self.db.negative_state_set(station_id, item_type, after, first_neg, sim)
        alert = self._alert(
            "DISHONESTY",
            msg,
            sim,
            serial_no,
            station_id,
            item_type=item_type,
            worker_id=worker_id,
            deficit_qty=deficit_qty,
            first_negative_sim_unix=first_neg,
        )
        self.db.add_audit(
            "negative_stock",
            {"station_id": station_id, "item_type": item_type, "after": after,
             "before": before, "min_in_seen": -deficit_qty,
             "first_negative_sim_unix": first_neg,
             "worker_id": worker_id, "serial_no": serial_no,
             "notified": "first_dip" if first_dip else "deepening"},
            sim,
        )
        return alert

    def _note_negative(
        self, station_id: str, item_type: str, after: int, sim: int
    ) -> tuple[int, int]:
        """把本轮最深负值/首次转负落库，返回 (deficit_qty, first_negative_sim_unix)。

        §2.1 要求 DISHONESTY 的 ``deficit_qty`` 恒为正整数、``first_negative`` 有值，
        所以「QA 复活扣减」这条不走 §7.3 扫描去重的 DISHONESTY 也用它补齐字段。
        """
        state = self.db.negative_state_get(station_id, item_type)
        min_seen = min(int(state["min_in_seen"]), after)
        first_neg = state["first_negative_sim_unix"]
        if first_neg is None:
            first_neg = sim
        self.db.negative_state_set(station_id, item_type, min_seen, first_neg, sim)
        return -min_seen, first_neg

    # ------------------------------------------------- 告警正文的人话（只影响 msg）
    def _station_label(self, station_id: Optional[str]) -> str:
        st = self.config.stations.get(station_id or "")
        return st.name if st and st.name else (station_id or "")

    def _person_label(self, worker_id: Optional[str]) -> str:
        """未知 id（`__PREV_SHIFT__` 等）原样返回，绝不编造姓名。"""
        person = self.config.people.get(worker_id or "") or {}
        return str(person.get("name") or worker_id or "")

    def _item_label(self, item_type: str) -> str:
        return self.config.item_labels.get(item_type, item_type)

    def workers_meta(self) -> Dict[str, dict]:
        """纯人事档案（id/name/job/role/avatar），不含任何实时状态或位置字段。"""
        return {
            pid: {key: person.get(key) for key in ("id", "name", "job", "role", "avatar")}
            for pid, person in self.config.people.items()
        }

    def _seed_wip(self) -> None:
        """把 hot_start.wip 折成各工站的期初输入缓存（纯计数，无实物行）。

        幂等：meta.wip_seeded 只允许写一次；老库没有该标记时，若已有账本/物件
        则视为已在产（历史版本预置过），只补标记、不再叠加。
        """
        if not self.db.meta_claim("wip_seeded"):
            return
        if self.db.has_work_state():
            log.info("检测到已有产线数据，跳过 hot_start.wip 预置（仅补 wip_seeded 标记）")
            return
        total = 0
        with self.db.tx():
            for st in self.config.stations.values():
                for req in st.requires:
                    qty = int(self.config.hot_start_wip.get(req) or 0)
                    if qty:
                        self.db.ledger_add(st.id, req, din=qty)
                        self.db.pool_add(st.id, req, ["__PREV_SHIFT__"], 0)
                        total += qty
        if total:
            log.info("按 hot_start.wip 预置输入缓存 %s 件", total)

    @staticmethod
    def _prefix(item_type: str) -> str:
        return re.sub(r"[^A-Z0-9_]", "_", item_type.upper()) or "ITEM"

    @staticmethod
    def _in_buf(station_id: str, types: Iterable[str], engine_db: Database) -> Dict[str, int]:
        return {t: engine_db.ledger_in(station_id, t) for t in ordered_union(types)}

    # --------------------------------------------------------------- clock
    def clock(self, sim_unix: int, sim_time: str, line_active: bool) -> dict:
        """推进外部时钟：只在「连续两拍都在跑」的区间累计在途滞留。

        看板只认 ``sim_unix`` / ``line_active``，不关心外部是模拟器还是真实产线，
        也不接受任何「倍速」概念：外部多传的字段一律忽略，不存、不返回。
        """
        sim = self._advance(sim_unix)
        with self.db.tx():
            prev_clock = self.last_clock_sim_unix
            was_active = self.line_active
            self.sim_time = sim_time or self.sim_time
            self.line_active = bool(line_active)
            line_active = self.line_active
            self.last_clock_sim_unix = sim

            # 有效工时只存在于「上一拍在跑 且 这一拍也在跑」的区间。
            # 下班 / 停线 / 刚复工的跨度（例如过夜 15.5 小时）绝不算工时，inc 恒为 0。
            inc = 0
            if was_active and line_active and prev_clock is not None:
                inc = sim - prev_clock
                if inc < 0:
                    inc = 0
                elif inc > MAX_ACTIVE_GAP_SEC:
                    inc = 0  # 手动 seek / 大跨度跳时防呆：只重置基准，不计滞留

            # 复工（停线 → 开工）：旧滞留数清零，LOST 计时从当前 sim_unix 重新起算
            resumed = line_active and not was_active

            alerts: List[dict] = []
            in_transit = self.db.items_in_state(None, "in_transit", limit=100000)
            for item in in_transit:
                st = self.config.stations.get(item["station_id"])
                if st is None:
                    continue
                if resumed:
                    stagnant = 0
                else:
                    # 单件基准取「上一拍时刻」与「建件时刻」较大者：
                    # 建件前的时长不能算进这一件，且增长永远不超过本次 inc。
                    base = max(int(item["stagnant_mark_sim_sec"]), prev_clock or 0)
                    stagnant = int(item["stagnant_sec"]) + min(inc, max(0, sim - base))
                fields: Dict[str, Any] = {
                    "stagnant_sec": stagnant,
                    "stagnant_mark_sim_sec": sim,
                }
                if line_active and stagnant >= st.lost_timeout_sec:
                    fields.update(state="lost", updated_sim_sec=sim)
                    escalated = int(item["revive_count"]) >= 3
                    alerts.append(
                        self._alert(
                            "LOST",
                            (
                                f"{item['serial_no']} 第 {int(item['revive_count']) + 1} 次丢件："
                                f"{self._station_label(st.id)} 升级管理层处理"
                                if escalated
                                else f"{item['serial_no']} 在 {self._station_label(st.id)} "
                                f"滞留 {stagnant} 秒未扫入，疑似丢件"
                            ),
                            sim,
                            item["serial_no"],
                            st.id,
                            level="error" if escalated else "warn",
                        )
                    )
                self.db.update_item(item["serial_no"], **fields)
            self.version += 1
            return {
                "ok": True,
                "sim_unix": sim,
                "sim_date": self.sim_date,
                "sim_sec": sim,
                "line_active": bool(line_active),
                "lost_checked": len(in_transit),
                "alerts": alerts,
            }

    # ------------------------------------------------------------ scan/out
    def scan_out(
        self, station_id: str, worker_id: str, item_type: str, sim_unix: int
    ) -> dict:
        """出库：C10 纯净度铁律，只认终端真实可知的 4 个字段。

        空气件 / 隐蔽次品 / 借卡代扫在出库瞬间与正常件**完全一致**——照常发号、
        照常按 BOM 扣料、照常写 ``out_buf``、照常计件。本方法不读任何上帝视角
        标记：``PHANTOM`` 只能由班长 ``spot_check`` 按账面缺口坐实，``DEFECT``
        只能由 ST10 ``qa_resolve`` 结案给出。
        """
        st = self._station(station_id)
        if item_type not in st.produces:
            raise KanbanError(
                f"item_type {item_type!r} 不在 {st.id} 的 produces 中", 400, field="item_type"
            )
        sim = self._advance(sim_unix)
        alerts: List[dict] = []
        with self.db.tx():
            # 污染池：按 BOM 品类并集 + 操作人（空气件也走同一公式，保持外观一致）
            pool_groups = [self.db.pool_get(station_id, req) for req in st.requires]
            tainted_by = ordered_union(*pool_groups, [worker_id])
            serial = self.db.next_serial(self._prefix(item_type))

            consumed: List[dict] = []
            for req in st.requires:
                before = self.db.ledger_in(station_id, req)
                self.db.ledger_add(station_id, req, din=-1)
                consumed.append({"item_type": req, "qty": 1})
                after = self.db.ledger_in(station_id, req)
                if after < 0:
                    alert = self._negative_stock_alert(
                        station_id,
                        req,
                        before,
                        after,
                        sim,
                        serial,
                        worker_id,
                        f"{self._station_label(st.id)} 输入缓存 "
                        f"{self._item_label(req)} 扣至 {after}"
                        f"（操作人 {self._person_label(worker_id)}），"
                        f"疑似漏扫入库/顺手抓料",
                    )
                    if alert is not None:
                        alerts.append(alert)
                else:
                    # 回正：重置去重状态并自动 ack 本轮活跃 DISHONESTY
                    self._reset_negative_state(station_id, req, sim)
                    consumed_item = self.db.oldest_in_item(station_id, req)
                    if consumed_item:
                        self.db.update_item(
                            consumed_item["serial_no"],
                            state="consumed",
                            updated_sim_sec=sim,
                        )

            # 一视同仁落库：不写 is_phantom / defect / defect_cause / nfc_id
            self.db.insert_item(
                serial_no=serial,
                station_id=station_id,
                item_type=item_type,
                state="in_transit",
                enable=1,
                taint=tainted_by,
                repair_count=0,
                created_sim_sec=sim,
                updated_sim_sec=sim,
                origin_station=station_id,
                origin_station_id=station_id,
                producer_worker_id=worker_id,
                owner_id=worker_id,
                stagnant_sec=0,
                stagnant_mark_sim_sec=sim,
            )
            self.db.ledger_add(station_id, item_type, dout=1)
            self.db.add_audit(
                "scan_out",
                {"serial_no": serial, "station_id": station_id, "worker_id": worker_id,
                 "item_type": item_type, "tainted_by": tainted_by},
                sim,
            )

            # 某品类输入缓存归零 → 清空该品类污染池
            for req in st.requires:
                if self.db.ledger_in(station_id, req) <= 0:
                    cleared = self.db.pool_get(station_id, req)
                    if cleared:
                        self.db.pool_clear(station_id, req, sim)
                        self.db.add_audit(
                            "taint_clear",
                            {"station_id": station_id, "item_type": req,
                             "cleared": cleared},
                            sim,
                        )

            alerts.extend(self._hse_alerts(station_id, worker_id, sim, serial))
            in_buf = self._in_buf(station_id, st.requires, self.db)
            self.version += 1
            return {
                "ok": True,
                "serial_no": serial,
                "station_id": station_id,
                "worker_id": worker_id,
                "item_type": item_type,
                "sim_unix": sim,
                "sim_sec": sim,
                "consumed": consumed,
                "in_buf": in_buf,
                "out_buf": {item_type: self.db.ledger_for_station(station_id)
                            .get(item_type, {}).get("out", 0)},
                "tainted_by": tainted_by,
                "alerts": alerts,
            }

    def _hse_alerts(
        self, station_id: str, worker_id: str, sim_sec: int, serial: str
    ) -> List[dict]:
        """契约 §2.1/§7.3：无证操作，每次 scan/out 独立判定。

        ``worker_id`` 是上报的牌主（现实终端只读得到刷上去的工牌，牌主即唯一可知的
        实操人），结构化 ``worker_id`` 就记他，``item_type`` 恒为 ``null``。

        **借卡代扫不在看板侧判定**：``nfc_id`` 与 ``worker_id`` 在现实里永远同源
        （借卡时代扫者对外就是牌主），再拿两者做差判「借卡」是上帝视角泄露。
        这类行为由物理世界的安全员 W02 肉眼抓，或靠「同一张牌短时间跨站分身」
        这类真实终端可观测的信号。
        """
        alerts: List[dict] = []
        if station_id not in self.config.certified(worker_id):
            alerts.append(
                self._alert(
                    "HSE",
                    f"无证操作：{self._person_label(worker_id)} "
                    f"未获授权操作 {self._station_label(station_id)}",
                    sim_sec,
                    serial,
                    station_id,
                    worker_id=worker_id,
                )
            )
            self.db.add_audit(
                "hse",
                {"station_id": station_id, "worker_id": worker_id, "rule": "uncertified"},
                sim_sec,
            )
        return alerts

    # ------------------------------------------------------------- scan/in
    def scan_in(self, station_id: str, worker_id: str, serial_no: str, sim_sec: int) -> dict:
        arrival = self._station(station_id)
        if not SERIAL_RE.match(serial_no or ""):
            raise KanbanError(f"serial_no {serial_no!r} 格式非法", 400, field="serial_no")
        item = self.db.get_item(serial_no)
        if item is None:
            raise KanbanError(f"未找到工件 {serial_no}", 404)
        previous_state = item["state"]
        # 丢件（含班长确认丢失）允许被下游扫中：奇迹找回，不再 409。
        if not item["enable"] or previous_state not in (
            "in_transit", "lost", "confirmed_lost"
        ):
            raise KanbanError(
                f"工件 {serial_no} 当前 state={item['state']} enable={item['enable']}，"
                "不能扫入库",
                409,
            )
        sim = self._advance(sim_sec)
        alerts: List[dict] = []
        refund: Optional[Dict[str, Any]] = None
        with self.db.tx():
            from_station = item["station_id"]
            was_confirmed_lost = previous_state == "confirmed_lost"
            # confirmed_lost 的 out_buf 已在 confirm_lost 扣过，找回时不重复扣
            if from_station and not was_confirmed_lost:
                self.db.ledger_add(from_station, item["item_type"], dout=-1)
            self.db.ledger_add(station_id, item["item_type"], din=1)

            tainted_by = ordered_union(item["taint"], [worker_id])
            pool = self.db.pool_add(station_id, item["item_type"], tainted_by, sim)

            archive = arrival.deactivate_on_in
            self.db.update_item(
                serial_no,
                station_id=station_id,
                state="archived" if archive else "in_buffer",
                enable=0 if archive else 1,
                taint=tainted_by,
                stagnant_sec=0,
                stagnant_mark_sim_sec=sim,
                updated_sim_sec=sim,
            )
            self.db.add_audit(
                "archive" if archive else "scan_in",
                {"serial_no": serial_no, "station_id": station_id,
                 "from_station": from_station, "worker_id": worker_id,
                 "item_type": item["item_type"]},
                sim,
            )

            # 丢件被扫中：消掉该件的 LOST 告警
            if previous_state in ("lost", "confirmed_lost"):
                self.db.ack_alerts(serial_no, code="LOST")

            # 确认丢失后找回：全额退还 lost_confirmed 扣款（负数流水，净额归零）
            if was_confirmed_lost:
                original = next(
                    (
                        a for a in sorted(
                            self.db.audits_for_item(serial_no), key=lambda x: x["id"]
                        )
                        if a["kind"] == "deduction"
                        and (a["payload"] or {}).get("reason") == "lost_confirmed"
                    ),
                    None,
                )
                if original is not None:
                    payload = original["payload"]
                    amount = round(float(payload.get("amount", 0) or 0), 2)
                    refund_worker = (
                        payload.get("worker_id") or item["producer_worker_id"]
                        or item["owner_id"]
                    )
                    self.db.add_audit(
                        "deduction_refund",
                        {"serial_no": serial_no, "worker_id": refund_worker,
                         "amount": -amount, "reason": "deduction_refund",
                         "station_id": station_id, "refund_of_audit_id": original["id"],
                         "sim_sec": sim},
                        sim,
                    )
                    refund = {"worker_id": refund_worker, "amount": -amount}
                    alerts.append(
                        self._alert(
                            "REFUND",
                            f"虚惊一场：{serial_no} 已在{arrival.name}扫入，"
                            f"撤销对{self._person_label(refund_worker)}的丢件扣款并补发工资",
                            sim,
                            serial_no,
                            station_id,
                            level="info",
                            acked=True,
                        )
                    )

            self.version += 1
            return {
                "ok": True,
                "serial_no": serial_no,
                "station_id": station_id,
                "worker_id": worker_id,
                "from_station": from_station,
                "item_type": item["item_type"],
                "archived_upstream": bool(archive),
                "in_buf": {item["item_type"]: self.db.ledger_in(station_id, item["item_type"])},
                "tainted_by": tainted_by,
                "previous_state": previous_state,
                "refund": refund,
                "alerts": alerts,
            }

    # ------------------------------------------------------- supervisor ops
    def revive(
        self,
        serial_no: str,
        mode: str,
        operator_id: str,
        sim_sec: int,
        from_station: Optional[str] = None,
    ) -> dict:
        if mode not in ("lost", "qa"):
            raise KanbanError(f"mode 必须是 lost/qa，收到 {mode!r}", 400, field="mode")
        item = self.db.get_item(serial_no)
        if item is None:
            raise KanbanError(f"未找到工件 {serial_no}", 404)
        sim = self._advance(sim_sec)
        with self.db.tx():
            if mode == "lost":
                if item["state"] != "lost":
                    raise KanbanError(
                        f"工件 {serial_no} 当前 state={item['state']}，不是丢件", 409
                    )
                station_id = from_station or item["station_id"]
                self._station(station_id)
                revive_count = int(item["revive_count"]) + 1
                escalated = revive_count >= 3
                self.db.update_item(
                    serial_no,
                    station_id=station_id,
                    state="in_transit",
                    enable=1,
                    revive_count=revive_count,
                    escort_required=1 if escalated else 0,
                    stagnant_sec=0,
                    stagnant_mark_sim_sec=sim,
                    updated_sim_sec=sim,
                )
                self.db.add_audit(
                    "revive",
                    {"serial_no": serial_no, "mode": mode, "operator_id": operator_id,
                     "station_id": station_id, "revive_count": revive_count},
                    sim,
                )
                alerts: List[dict] = []
                if escalated:
                    alerts.append(
                        self._alert(
                            "LOST",
                            f"第 {revive_count} 次复活：{serial_no} 由班长限时亲自入库",
                            sim,
                            serial_no,
                            station_id,
                            level="error",
                        )
                    )
                self.version += 1
                return {
                    "ok": True,
                    "serial_no": serial_no,
                    "mode": mode,
                    "station_id": station_id,
                    "to_station": None,
                    "revive_count": revive_count,
                    "escalated": escalated,
                    "in_buf": {},
                    "alerts": alerts,
                }

            # mode = qa
            if not from_station:
                raise KanbanError("qa 模式必须提供 from_station", 400, field="from_station")
            origin = self._station(from_station)
            if item["state"] == "scrapped":
                raise KanbanError(f"工件 {serial_no} 已结案报废", 409)
            if int(item["repair_count"]) > 0:
                raise KanbanError(f"工件 {serial_no} 已返修结案，不能再送检", 409)
            # 用户口径：不退化扣原站首个品类（会污染正常物料账），只扣工件自身 item_type
            deduct_type = item["item_type"]
            wrong_material = bool(origin.requires) and deduct_type not in origin.requires
            # 次品离开原站输出缓存（送 ST10），输出账本同步 -1
            if item["state"] == "in_transit" and item["station_id"] == from_station:
                self.db.ledger_add(from_station, item["item_type"], dout=-1)
            self.db.ledger_add(from_station, deduct_type, din=-1)
            after = self.db.ledger_in(from_station, deduct_type)
            alerts = []
            if wrong_material:
                alerts.append(
                    self._alert(
                        "WRONG_MATERIAL",
                        f"{self._station_label(from_station)} 收到不属于本工序的料 "
                        f"{self._item_label(deduct_type)}（BOM 里没有它）",
                        sim,
                        serial_no,
                        from_station,
                        item_type=deduct_type,
                        worker_id=operator_id,
                    )
                )
            if after < 0:
                # §2.1：DISHONESTY 必须带 deficit_qty / first_negative_sim_unix；
                # QA 复活扣减只补字段，不做 §7.3 的扫描去重（保持原有的每次必报）。
                deficit_qty, first_neg = self._note_negative(
                    from_station, deduct_type, after, sim
                )
                alerts.append(
                    self._alert(
                        "DISHONESTY",
                        f"QA 复活扣减：{self._station_label(from_station)} "
                        f"{self._item_label(deduct_type)} 扣至 {after}",
                        sim,
                        serial_no,
                        from_station,
                        item_type=deduct_type,
                        worker_id=operator_id,
                        deficit_qty=deficit_qty,
                        first_negative_sim_unix=first_neg,
                    )
                )
            qa_id = self.config.qa_station_id
            self._station(qa_id)
            self.db.ledger_add(qa_id, item["item_type"], din=1)
            self.db.update_item(
                serial_no,
                station_id=qa_id,
                state="qa_pending",
                enable=1,
                stagnant_sec=0,
                stagnant_mark_sim_sec=sim,
                updated_sim_sec=sim,
            )
            self.db.add_audit(
                "revive",
                {"serial_no": serial_no, "mode": mode, "operator_id": operator_id,
                 "from_station": from_station, "qa_station": qa_id,
                 "deduct_type": deduct_type},
                sim,
            )
            self.version += 1
            return {
                "ok": True,
                "serial_no": serial_no,
                "mode": mode,
                "station_id": qa_id,
                "to_station": qa_id,
                "revive_count": int(item["revive_count"]),
                "escalated": bool(item["escort_required"]),
                "in_buf": {
                    from_station: {deduct_type: after},
                    qa_id: {item["item_type"]: self.db.ledger_in(qa_id, item["item_type"])},
                },
                "alerts": alerts,
            }

    def confirm_lost(
        self,
        serial_no: str,
        operator_id: str,
        sim_sec: int,
        report: Optional[str] = None,
    ) -> dict:
        """班长复核未找到 → 确认丢失：只扣件真正产出人（producer），enable 保持 1。

        保留 enable=1 是刻意的：件可能只是放错区域，下游扫中时由 ``scan_in``
        自动冲正并把工资补发回去（见 scan_in 的 deduction_refund 分支）。
        """
        item = self.db.get_item(serial_no)
        if item is None:
            raise KanbanError(f"未找到工件 {serial_no}", 404)
        if item["state"] != "lost":
            raise KanbanError(
                f"工件 {serial_no} 当前 state={item['state']}，不是待确认的丢件",
                409,
                field="state",
            )
        sim = self._advance(sim_sec)
        worker_id = item["producer_worker_id"] or item["owner_id"] or self.config.lead_id
        amount = round(self.config.money["lost_fine"], 2)
        with self.db.tx():
            station_id = item["station_id"]
            # 该件当初扫出库时 out_buf 记了 +1，确认丢失按件扣回
            if station_id:
                self.db.ledger_add(station_id, item["item_type"], dout=-1)
            self.db.update_item(
                serial_no,
                state="confirmed_lost",
                enable=1,
                updated_sim_sec=sim,
            )
            self.db.add_audit(
                "deduction",
                {"worker_id": worker_id, "amount": amount, "reason": "lost_confirmed",
                 "station_id": station_id, "serial_no": serial_no,
                 "operator_id": operator_id, "report": report, "sim_sec": sim},
                sim,
            )
            alert = self._alert(
                "LOST",
                f"{self._item_label(item['item_type'])} {serial_no} 班长复核未找到，"
                f"确认丢失，扣 {self._person_label(worker_id)} 工资 {amount:g} 元",
                sim,
                serial_no,
                station_id,
                level="error",
            )
            self.version += 1
            return {
                "ok": True,
                "serial_no": serial_no,
                "state": "confirmed_lost",
                "deducted_worker_id": worker_id,
                "deducted_worker_name": self._person_label(worker_id),
                "amount": amount,
                "sim_unix": sim,
                "alerts": [alert],
            }

    def spot_check(
        self,
        station_id: str,
        item_type: str,
        report: str,
        sim_sec: int,
        delta: int = -1,
        accountable_worker_id: Optional[str] = None,
        operator_id: Optional[str] = None,
    ) -> dict:
        # 契约 v1.7 §10.1：delta 放开为非零整数（-1 消死库存 / +1 平负账）
        if isinstance(delta, bool) or not isinstance(delta, int) or delta == 0:
            raise KanbanError(f"delta 必须是非零整数，收到 {delta!r}", 400, field="delta")
        if not (report or "").strip():
            raise KanbanError("report 不能为空", 400, field="report")
        st = self._station(station_id)
        if item_type not in st.types:
            raise KanbanError(
                f"{station_id} 不存在品类 {item_type}", 404, field="item_type"
            )
        sim = self._advance(sim_sec)
        accountable = accountable_worker_id or self.config.lead_id
        operator = operator_id or self.config.lead_id
        with self.db.tx():
            before = self.db.ledger_in(station_id, item_type)
            self.db.ledger_add(station_id, item_type, din=delta)
            after = self.db.ledger_in(station_id, item_type)
            amount = round(self.config.money["spot_check_fine"], 2)
            report_id = self.db.add_audit(
                "spot_check",
                {"station_id": station_id, "item_type": item_type, "delta": delta,
                 "before": before, "after": after,
                 "accountable_worker_id": accountable, "operator_id": operator,
                 "report": report},
                sim,
            )
            self.db.add_audit(
                "deduction",
                {"worker_id": accountable, "amount": amount, "reason": "spot_check",
                 "station_id": station_id, "serial_no": None, "sim_sec": sim},
                sim,
            )
            # 契约 v1.7 §10.3：本次让该站该品类回正（>=0）→ 重置去重状态 + 自动 ack
            if after >= 0:
                self._reset_negative_state(station_id, item_type, sim)
            alerts: List[dict] = []
            # C10：PHANTOM 的唯一来源。出库不再写任何空气件标记，只能靠账实矛盾
            # 反推：点检造成/关闭账面缺口（before 或 after < 0）说明该站该品类有
            # 产出没有物料基础 → 按缺口坐实该站该品类「最老的、仍未揭发的活件」。
            # -1 制造缺口（after<0），+1 平负账（before<0 即被关闭的缺口），两种
            # 方向都要坐实；无缺口（before/after 都 >= 0）不揭发。
            # 坐实前空气件与真件完全不可见；phantom_revealed=1 保证同一件只揭发一次。
            phantom = None
            if after < 0 or before < 0:
                phantom = self.db.oldest_unrevealed_out_item(station_id, item_type)
            if phantom is not None:
                self.db.update_item(
                    phantom["serial_no"],
                    phantom_revealed=1,
                    updated_sim_sec=sim,
                )
                alerts.append(
                    self._alert(
                        "PHANTOM",
                        f"点检坐实空气件 {phantom['serial_no']}，"
                        f"扣款 {self._person_label(accountable)}",
                        sim,
                        phantom["serial_no"],
                        station_id,
                        item_type=phantom["item_type"],
                        worker_id=phantom.get("producer_worker_id") or None,
                    )
                )
                self.db.add_audit(
                    "phantom_detected",
                    {"serial_no": phantom["serial_no"], "station_id": station_id,
                     "item_type": item_type, "gap": max(-after, -before, 0),
                     "delta": delta, "accountable_worker_id": accountable},
                    sim,
                )
            self.version += 1
            return {
                "ok": True,
                "station_id": station_id,
                "item_type": item_type,
                "delta": delta,
                "in_buf": {item_type: after},
                "accountable_worker_id": accountable,
                "report_id": report_id,
                "phantom_detected": phantom is not None,
                "alerts": alerts,
            }

    # ------------------------------------------------------------------ QA
    def qa_resolve(
        self, serial_no: str, result: str, fault_type: Optional[str], sim_sec: int
    ) -> dict:
        if result not in ("repaired", "scrapped"):
            raise KanbanError(f"result 必须是 repaired/scrapped，收到 {result!r}", 400,
                              field="result")
        if fault_type is None and result == "scrapped":
            raise KanbanError("scrapped 必须提供 fault_type", 400, field="fault_type")
        if fault_type is not None and fault_type not in ("labor", "skill"):
            raise KanbanError(f"fault_type 必须是 labor/skill，收到 {fault_type!r}", 400,
                              field="fault_type")
        item = self.db.get_item(serial_no)
        if item is None:
            raise KanbanError(f"未找到工件 {serial_no}", 404)
        qa_id = self.config.qa_station_id
        if item["state"] == "scrapped":
            raise KanbanError(f"工件 {serial_no} 已结案报废", 409)
        if item["station_id"] != qa_id or item["state"] != "qa_pending":
            raise KanbanError(
                f"工件 {serial_no} 不在 {qa_id} 质检缓存，当前 {item['station_id']}/"
                f"{item['state']}",
                409,
            )
        sim = self._advance(sim_sec)
        with self.db.tx():
            self.db.ledger_add(qa_id, item["item_type"], din=-1)
            if result == "repaired":
                repair_count = int(item["repair_count"]) + 1
                target = self.config.repair_station_id
                self._station(target)
                self.db.ledger_add(target, item["item_type"], din=1)
                self.db.update_item(
                    serial_no,
                    station_id=target,
                    state="in_buffer",
                    enable=1,
                    repair_count=repair_count,
                    defect=0,
                    notes=f"修复x{repair_count}",
                    stagnant_sec=0,
                    stagnant_mark_sim_sec=sim,
                    updated_sim_sec=sim,
                )
                self.db.add_audit(
                    "qa_repaired",
                    {"serial_no": serial_no, "repair_count": repair_count,
                     "to_station": target},
                    sim,
                )
                self.version += 1
                return {
                    "ok": True,
                    "serial_no": serial_no,
                    "result": result,
                    "repair_count": repair_count,
                    "enable": 1,
                    "to_station": target,
                    "fault_type": fault_type,
                    "accountable_worker_id": None,
                    "alerts": [],
                }

            # scrapped
            # scrapped：labor=隐蔽来料损坏（工人已付出劳动）→ 不扣款、转供应商索赔；
            # skill=技术/分心疏忽致损 → 扣款并生成申诉单（可找班组长上诉）。
            taint = item["taint"] or []
            accountable = taint[-1] if taint else self.config.lead_id
            amount = 0.0
            if fault_type == "skill":
                amount = round(self.config.money["qa_scrap_fine"], 2)
                self.db.add_audit(
                    "deduction",
                    {"worker_id": accountable, "amount": amount,
                     "reason": "qa_scrap_skill", "station_id": qa_id,
                     "serial_no": serial_no, "sim_sec": sim},
                    sim,
                )
                self.db.add_audit(
                    "appeal",
                    {"serial_no": serial_no, "fault_type": fault_type,
                     "amount": amount, "status": "pending", "worker_id": accountable},
                    sim,
                )
            self.db.update_item(
                serial_no,
                state="scrapped",
                enable=0,
                defect=1,
                fault_type=fault_type,
                updated_sim_sec=sim,
            )
            self.db.add_audit(
                "qa_scrapped",
                {"serial_no": serial_no, "fault_type": fault_type,
                 "accountable_worker_id": accountable, "amount": amount},
                sim,
            )
            alerts = [
                self._alert(
                    "DEFECT",
                    (
                        f"{serial_no} 报废定责：labor（隐蔽来料损坏，工人已付出劳动），"
                        f"不扣 {self._person_label(accountable)} 工资，转供应商索赔"
                        if fault_type == "labor"
                        else f"{serial_no} 报废定责：skill（技术/分心疏忽），"
                        f"扣 {self._person_label(accountable)} {amount:g} 元并生成申诉单"
                    ),
                    sim,
                    serial_no,
                    qa_id,
                    item_type=item["item_type"],
                    worker_id=accountable,
                )
            ]
            self.version += 1
            return {
                "ok": True,
                "serial_no": serial_no,
                "result": result,
                "repair_count": int(item["repair_count"]),
                "enable": 0,
                "to_station": None,
                "fault_type": fault_type,
                "accountable_worker_id": accountable,
                "alerts": alerts,
            }

    # --------------------------------------------------------------- state
    def state(self) -> dict:
        stations = []
        with self.db.tx():
            for st in self.config.stations.values():
                ledger = self.db.ledger_for_station(st.id)
                in_buf = {k: v["in"] for k, v in ledger.items() if v["in"] != 0}
                out_buf = {k: v["out"] for k, v in ledger.items() if v["out"] != 0}
                lost = [
                    {
                        "serial_no": it["serial_no"],
                        "item_type": it["item_type"],
                        "overdue_sec": int(it["stagnant_sec"]),
                        "revive_count": int(it["revive_count"]),
                    }
                    for it in sorted(
                        self.db.items_in_state(st.id, "lost", limit=50),
                        key=lambda x: int(x["stagnant_sec"]),
                        reverse=True,
                    )
                ]
                taint = [
                    {"item_type": itype, "workers": workers}
                    for itype, workers in self.db.pool_for_station(st.id).items()
                    if workers
                ]
                stations.append(
                    {
                        "station_id": st.id,
                        "name": st.name,
                        "kind": st.kind,
                        "deactivate_on_in": st.deactivate_on_in,
                        # 与模拟器同口径：factory.json 的 in_cap 是每料号上限，
                        # 工站总入容 = in_cap × max(1, len(requires))，避免双料号工站（ST04/07/08）误报爆容。
                        "in_cap": st.in_cap * max(1, len(st.requires)),
                        "in_cap_per_part": st.in_cap,
                        "out_cap": st.out_cap,
                        "in_buf": in_buf,
                        "out_buf": out_buf,
                        "lost": lost,
                        "taint": taint,
                    }
                )
            archives = [
                {
                    "serial_no": it["serial_no"],
                    "station_id": it["station_id"],
                    "item_type": it["item_type"],
                    "archived_at_sim_sec": int(it["updated_sim_sec"]),
                }
                for it in self.db.archived_items(limit=50)
            ]
            return {
                "ok": True,
                "contract": CONTRACT,
                "sim_unix": self.sim_unix,
                "sim_date": self.sim_date,
                "sim_sec": self.sim_sec,
                "sim_time": self.sim_time,
                "line_active": self.line_active,
                "stations": stations,
                "workers_meta": self.workers_meta(),
                "alerts": self.db.active_alerts(limit=200),
                "stats": {
                    "issued_total": self.db.stats_issued_total(),
                    "scanned_in_total": self.db.stats_scanned_in_total(),
                    "lost_active": self.db.stats_lost_active(),
                    "repaired_total": self.db.stats_repaired_total(),
                    "scrapped_total": self.db.stats_scrapped_total(),
                    "phantom_detected_total": self.db.stats_phantom_detected_total(),
                    "hse_alert_total": self.db.alert_count("HSE"),
                    "piecework": self.db.stats_piecework(),
                    "deductions": self.db.stats_deductions(),
                },
                "archives": archives,
                "updated_at_sim_sec": self.sim_sec,
            }

    def item_detail(self, serial_no: str) -> dict:
        item = self.db.get_item(serial_no)
        if item is None:
            raise KanbanError(f"未找到工件 {serial_no}", 404)
        event_map = {
            "scan_out": "scan_out",
            "scan_in": "scan_in",
            "archive": "scan_in",
            "revive": "revive",
            "qa_repaired": "qa_resolve",
            "qa_scrapped": "qa_resolve",
        }
        history = []
        for audit in sorted(self.db.audits_for_item(serial_no), key=lambda x: x["id"]):
            payload = audit["payload"] or {}
            kind = audit["kind"]
            if kind == "deduction":
                # 追溯只收丢件确认扣款；点检/报废扣款与件无关（payload 里也没 serial_no）
                if payload.get("reason") != "lost_confirmed":
                    continue
                event = "lost_confirmed"
            elif kind == "deduction_refund":
                event = "deduction_refund"
            else:
                event = event_map.get(kind)
            if not event:
                continue
            entry = {
                "station_id": payload.get("station_id")
                or payload.get("from_station")
                or payload.get("to_station"),
                "event": event,
                "worker_id": payload.get("worker_id") or payload.get("operator_id"),
                "sim_sec": audit["sim_sec"],
            }
            if kind in ("deduction", "deduction_refund"):
                entry["reason"] = payload.get("reason") or kind
                entry["amount"] = float(payload.get("amount", 0) or 0)
                entry["sim_unix"] = audit["sim_sec"]
            history.append(entry)
        return {
            "ok": True,
            "serial_no": item["serial_no"],
            "item_type": item["item_type"],
            # 不可变溯源（拆机定责用）：origin/producer 一经写入不随流动改变
            "origin_station_id": item.get("origin_station_id") or item.get("origin_station"),
            "producer_worker_id": item.get("producer_worker_id") or item.get("owner_id"),
            "current_station_id": item.get("station_id"),
            # 出库瞬间恒为 False；只有班长点检坐实（phantom_revealed=1）后才为 True
            "phantom": bool(item["is_phantom"] or item["phantom_revealed"]),
            "enable": item["enable"],
            "repair_count": int(item["repair_count"]),
            "defect": item["defect"],
            "defect_cause": item["defect_cause"],
            "tainted_by": item["taint"],
            "history": history,
            "alerts": self.db.alerts_for_item(serial_no),
            # 额外追溯信息（不影响契约字段）
            "state": item["state"],
            "station_id": item["station_id"],
            "revive_count": int(item["revive_count"]),
        }

    def health(self) -> dict:
        return {
            "ok": True,
            "service": "factocity-kanban",
            "contract": CONTRACT,
            "db": "ok",
            "items": self.db.count_items(),
            "alerts": self.db.alert_count(),
        }
