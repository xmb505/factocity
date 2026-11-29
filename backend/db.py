"""SQLite persistence for the Factocity kanban backend.

对齐 `docs/AI/联动契约_v1.md`（2026-11-29 冻结）：

* 后端没有内部时钟：所有时间字段都来自请求里的 ``sim_sec``。
* 账本按 ``(station_id, item_type)`` 维护 ``in_count`` / ``out_count`` 双计数，
  输入缓存允许为负（漏扫入库）。
* 污染池按 ``(station_id, item_type)`` 维护，归零即清空该品类。
* 序列号计数器全局唯一自增（不按品类分段）。
* 所有 SQL 只出现在本文件；``engine.py`` 只调方法。
"""

from __future__ import annotations

import json
import os
import logging
import sqlite3
import threading
from contextlib import contextmanager
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional

# items 表允许被 update_item 修改的列（白名单）
ITEM_UPDATABLE = {
    "station_id",
    "item_type",
    "state",
    "enable",
    "taint",
    "defect",
    "defect_cause",
    "repair_count",
    "updated_sim_sec",
    "revive_count",
    "escort_required",
    "stagnant_sec",
    "stagnant_mark_sim_sec",
    "owner_id",
    "fault_type",
    "notes",
    "phantom_revealed",
}

GLOBAL_SEQ = "__GLOBAL__"

log = logging.getLogger("factocity.db")


SCHEMA = """
CREATE TABLE IF NOT EXISTS items (
    id                    INTEGER PRIMARY KEY AUTOINCREMENT,
    serial_no             TEXT NOT NULL UNIQUE,
    station_id            TEXT,
    item_type             TEXT NOT NULL,
    -- in_transit / in_buffer / lost / confirmed_lost / qa_pending / consumed /
    -- archived / scrapped
    state                 TEXT NOT NULL DEFAULT 'in_transit',
    enable                INTEGER NOT NULL DEFAULT 1,
    taint                 TEXT NOT NULL DEFAULT '[]',
    defect                INTEGER NOT NULL DEFAULT 0,
    repair_count          INTEGER NOT NULL DEFAULT 0,
    created_sim_sec       INTEGER NOT NULL DEFAULT 0,
    updated_sim_sec       INTEGER NOT NULL DEFAULT 0,
    -- 扩展列：追溯与账实核对需要
    origin_station        TEXT,
    origin_station_id     TEXT NOT NULL DEFAULT '',
    producer_worker_id    TEXT NOT NULL DEFAULT '',
    owner_id              TEXT,
    nfc_id                TEXT,
    is_phantom            INTEGER NOT NULL DEFAULT 0,
    phantom_revealed      INTEGER NOT NULL DEFAULT 0,
    defect_cause          TEXT,
    revive_count          INTEGER NOT NULL DEFAULT 0,
    escort_required       INTEGER NOT NULL DEFAULT 0,
    stagnant_sec          INTEGER NOT NULL DEFAULT 0,
    stagnant_mark_sim_sec INTEGER NOT NULL DEFAULT 0,
    fault_type            TEXT,
    notes                 TEXT
);
CREATE INDEX IF NOT EXISTS idx_items_station ON items(station_id, state, enable);
CREATE INDEX IF NOT EXISTS idx_items_enable  ON items(enable, updated_sim_sec);
CREATE INDEX IF NOT EXISTS idx_items_phantom ON items(is_phantom, phantom_revealed);

CREATE TABLE IF NOT EXISTS taint_pools (
    station_id     TEXT NOT NULL,
    item_type      TEXT NOT NULL,
    worker_ids     TEXT NOT NULL DEFAULT '[]',
    updated_sim_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (station_id, item_type)
);

CREATE TABLE IF NOT EXISTS alerts (
    id          INTEGER PRIMARY KEY AUTOINCREMENT,
    level       TEXT NOT NULL,          -- warn | error
    code        TEXT NOT NULL,          -- LOST | DISHONESTY | PHANTOM | HSE | DEFECT
    serial_no   TEXT,
    station_id  TEXT,
    msg         TEXT NOT NULL,
    sim_sec     INTEGER NOT NULL DEFAULT 0,
    acked       INTEGER NOT NULL DEFAULT 0,
    -- 结构化归因（可为 NULL：无法可靠归因的告警不硬造）
    item_type   TEXT,
    worker_id   TEXT,
    -- v1.7：仅 DISHONESTY 携带（其余告警为 NULL）
    deficit_qty INTEGER,
    first_negative_sim_unix INTEGER
);
CREATE INDEX IF NOT EXISTS idx_alerts_sim ON alerts(sim_sec, id);

CREATE TABLE IF NOT EXISTS audit_logs (
    id       INTEGER PRIMARY KEY AUTOINCREMENT,
    kind     TEXT NOT NULL,
    payload  TEXT NOT NULL DEFAULT '{}',
    sim_sec  INTEGER NOT NULL DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_audit_kind ON audit_logs(kind, id);

CREATE TABLE IF NOT EXISTS station_ledger (
    station_id TEXT NOT NULL,
    item_type  TEXT NOT NULL,
    in_count   INTEGER NOT NULL DEFAULT 0,
    out_count  INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (station_id, item_type)
);

-- v1.7 负库存去重状态（契约 §7.3）：按 (station_id, item_type) 记本轮最深负值
-- 与首次转负时刻。必须落库：进程重启后震荡区间仍要静默，不能重新报一轮。
CREATE TABLE IF NOT EXISTS negative_stock_state (
    station_id   TEXT NOT NULL,
    item_type    TEXT NOT NULL,
    min_in_seen  INTEGER NOT NULL DEFAULT 0,
    first_negative_sim_unix INTEGER,
    updated_sim_sec INTEGER NOT NULL DEFAULT 0,
    PRIMARY KEY (station_id, item_type)
);

CREATE TABLE IF NOT EXISTS serial_seq (
    prefix TEXT PRIMARY KEY,
    last   INTEGER NOT NULL DEFAULT 0
);

-- 一次性动作的幂等标记（如 wip_seeded）：进程重启后不重复执行
CREATE TABLE IF NOT EXISTS meta (
    key   TEXT PRIMARY KEY,
    value TEXT NOT NULL DEFAULT ''
);
"""


def parse_json(text: Optional[str], default: Any) -> Any:
    if not text:
        return default
    try:
        return json.loads(text)
    except (TypeError, ValueError):
        return default


def row_to_item(row: sqlite3.Row) -> Dict[str, Any]:
    d = dict(row)
    d["taint"] = parse_json(d.get("taint"), [])
    d["defect"] = bool(d.get("defect"))
    d["enable"] = int(d.get("enable", 1))
    d["is_phantom"] = bool(d.get("is_phantom"))
    d["phantom_revealed"] = bool(d.get("phantom_revealed"))
    d["escort_required"] = bool(d.get("escort_required"))
    return d


DEFAULT_EPOCH_LABEL = "幻想乡"
UNIX_DAY_SECONDS = 86400


def sim_date_str(sim_unix: int, epoch_label: str = DEFAULT_EPOCH_LABEL) -> str:
    """UNIX 单调计时的展示纪元：第 N 天 → `幻想乡 1年1月{N+1}日 HH:MM:SS`。

    只做展示，不做真实历法换算（与模拟器 Unix.kt 同规则）。
    """
    sim = max(0, int(sim_unix))
    day, tod = divmod(sim, UNIX_DAY_SECONDS)
    return (
        f"{epoch_label} 1年1月{day + 1}日 "
        f"{tod // 3600:02d}:{tod % 3600 // 60:02d}:{tod % 60:02d}"
    )


def public_alert(row: Dict[str, Any]) -> Dict[str, Any]:
    """契约 §2 的 5 键 + sim_unix / sim_date + 结构化 item_type/worker_id。

    v1.7 起再带两个可选键 ``deficit_qty`` / ``first_negative_sim_unix``：只有
    ``DISHONESTY`` 有值，其他告警恒为 ``None``（9 键结构不破坏，只追加）。
    """
    out = {
        "level": row.get("level"),
        "code": row.get("code"),
        "serial_no": row.get("serial_no"),
        "station_id": row.get("station_id"),
        "msg": row.get("msg"),
        "sim_unix": int(row.get("sim_sec") or 0),
        # 无归因时保持 null（不给空串）：消费方靠 None 判断「未归因」
        "item_type": row.get("item_type"),
        "worker_id": row.get("worker_id"),
    }
    out["sim_date"] = sim_date_str(out["sim_unix"])
    deficit = row.get("deficit_qty")
    first_neg = row.get("first_negative_sim_unix")
    out["deficit_qty"] = int(deficit) if deficit is not None else None
    out["first_negative_sim_unix"] = int(first_neg) if first_neg is not None else None
    return out


class Database:
    def __init__(self, path: str | os.PathLike):
        self.path = str(path)
        parent = Path(self.path).parent
        if str(parent):
            parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._in_tx = False
        self._conn = sqlite3.connect(self.path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._exec("PRAGMA journal_mode=WAL")
        self._exec("PRAGMA synchronous=NORMAL")
        self.init_schema()

    # ------------------------------------------------------------------ basics
    def _exec(self, sql: str, params: Iterable[Any] = ()) -> sqlite3.Cursor:
        with self._lock:
            cur = self._conn.execute(sql, tuple(params))
            if not self._in_tx:
                self._conn.commit()
            return cur

    def execute(self, sql: str, params: Iterable[Any] = ()) -> None:
        self._exec(sql, params)

    def query(self, sql: str, params: Iterable[Any] = ()) -> List[Dict[str, Any]]:
        with self._lock:
            return [dict(r) for r in self._conn.execute(sql, tuple(params)).fetchall()]

    def query_one(self, sql: str, params: Iterable[Any] = ()) -> Optional[Dict[str, Any]]:
        with self._lock:
            row = self._conn.execute(sql, tuple(params)).fetchone()
            return dict(row) if row else None

    @contextmanager
    def tx(self):
        """把多条语句合成一个原子事务；嵌套调用复用外层事务。"""
        with self._lock:
            if self._in_tx:
                yield self._conn
                return
            self._in_tx = True
            try:
                yield self._conn
                self._conn.commit()
            except BaseException:
                self._conn.rollback()
                raise
            finally:
                self._in_tx = False

    def close(self) -> None:
        with self._lock:
            self._conn.close()

    # 老库补列：CREATE TABLE IF NOT EXISTS 不会给已存在的表加列，这里做幂等迁移
    _MIGRATIONS = {
        "items": [
            ("origin_station_id", "TEXT NOT NULL DEFAULT ''"),
            ("producer_worker_id", "TEXT NOT NULL DEFAULT ''"),
            ("is_phantom", "INTEGER NOT NULL DEFAULT 0"),
            ("phantom_revealed", "INTEGER NOT NULL DEFAULT 0"),
            ("revive_count", "INTEGER NOT NULL DEFAULT 0"),
            ("escort_required", "INTEGER NOT NULL DEFAULT 0"),
            ("stagnant_sec", "INTEGER NOT NULL DEFAULT 0"),
            ("stagnant_mark_sim_sec", "INTEGER NOT NULL DEFAULT 0"),
            ("defect_cause", "TEXT"),
            ("fault_type", "TEXT"),
            ("notes", "TEXT"),
        ],
        # 旧库自动升级：可为 NULL，历史告警不回填、不硬造归因
        "alerts": [
            ("item_type", "TEXT"),
            ("worker_id", "TEXT"),
            # v1.7：DISHONESTY 亏空绝对值 / 本轮首次转负时刻
            ("deficit_qty", "INTEGER"),
            ("first_negative_sim_unix", "INTEGER"),
        ],
    }

    def init_schema(self) -> None:
        with self.tx() as conn:
            conn.executescript(SCHEMA)
            for table, cols in self._MIGRATIONS.items():
                have = {r["name"] for r in conn.execute(f"PRAGMA table_info({table})")}
                for name, decl in cols:
                    if name not in have:
                        conn.execute(f"ALTER TABLE {table} ADD COLUMN {name} {decl}")
                        log.info("迁移：%s 补列 %s", table, name)

    # ------------------------------------------------------------------ items
    def insert_item(self, **fields: Any) -> int:
        allowed = ITEM_UPDATABLE | {
            "serial_no",
            "created_sim_sec",
            "origin_station",
            "origin_station_id",
            "producer_worker_id",
            "is_phantom",
            "nfc_id",
            "phantom_revealed",
        }
        fields = {k: v for k, v in fields.items() if k in allowed}
        if "taint" in fields and not isinstance(fields["taint"], str):
            fields["taint"] = json.dumps(list(fields["taint"]), ensure_ascii=False)
        cols = ", ".join(fields)
        marks = ", ".join("?" for _ in fields)
        with self.tx() as conn:
            cur = conn.execute(
                f"INSERT INTO items ({cols}) VALUES ({marks})", tuple(fields.values())
            )
            return int(cur.lastrowid or 0)

    def get_item(self, serial_no: str) -> Optional[Dict[str, Any]]:
        row = self.query_one("SELECT * FROM items WHERE serial_no=?", (serial_no,))
        return row_to_item(row) if row else None

    def update_item(self, serial_no: str, **fields: Any) -> None:
        fields = {k: v for k, v in fields.items() if k in ITEM_UPDATABLE}
        if not fields:
            return
        if "taint" in fields and not isinstance(fields["taint"], str):
            fields["taint"] = json.dumps(list(fields["taint"]), ensure_ascii=False)
        sets = ", ".join(f"{k}=?" for k in fields)
        self.execute(
            f"UPDATE items SET {sets} WHERE serial_no=?",
            tuple(fields.values()) + (serial_no,),
        )

    def items_in_state(
        self, station_id: Optional[str], state: str, limit: int = 200
    ) -> List[Dict[str, Any]]:
        if station_id is None:
            rows = self.query(
                "SELECT * FROM items WHERE state=? AND enable=1 ORDER BY id LIMIT ?",
                (state, limit),
            )
        else:
            rows = self.query(
                "SELECT * FROM items WHERE station_id=? AND state=? AND enable=1 "
                "ORDER BY id LIMIT ?",
                (station_id, state, limit),
            )
        return [row_to_item(r) for r in rows]

    def oldest_in_item(self, station_id: str, item_type: str) -> Optional[Dict[str, Any]]:
        row = self.query_one(
            "SELECT * FROM items WHERE station_id=? AND item_type=? AND state='in_buffer' "
            "AND enable=1 ORDER BY id LIMIT 1",
            (station_id, item_type),
        )
        return row_to_item(row) if row else None

    def oldest_unrevealed_out_item(
        self, station_id: str, item_type: str
    ) -> Optional[Dict[str, Any]]:
        """点检坐实空气件的候选：该品类、仍活跃、尚未被揭发的最老一件。

        C10 之后出库不再写 ``is_phantom``，所以这里不按标记找，只看可解释条件。

        **v1.7 修正**：不再要求 ``origin_station == 该站``。负库存发生在工站的
        **输入**品类上，而该站根本不产出这个品类（`requires ∩ produces == ∅`），
        带 origin 过滤会让候选恒为空、`spot_check(+1)` 永远揭不出 PHANTOM。
        契约 §10 的原文是「该站该品类最老的一件」，没有 origin 约束。

        取件顺序：本站在册件优先（``station_id`` 命中）→ 在途件（``in_transit``）
        → 其它活跃件，同类内按 id 升序（最老优先）。
        """
        row = self.query_one(
            "SELECT * FROM items WHERE item_type=? AND enable=1 AND phantom_revealed=0 "
            "ORDER BY (CASE WHEN station_id=? THEN 0 ELSE 1 END), "
            "         (CASE WHEN state='in_transit' THEN 0 ELSE 1 END), id ASC LIMIT 1",
            (item_type, station_id),
        )
        return row_to_item(row) if row else None

    def archived_items(self, limit: int = 50) -> List[Dict[str, Any]]:
        rows = self.query(
            "SELECT * FROM items WHERE enable=0 "
            "ORDER BY updated_sim_sec DESC, id DESC LIMIT ?",
            (limit,),
        )
        return [row_to_item(r) for r in rows]

    # ---------------------------------------------------------------- meta
    def meta_get(self, key: str) -> Optional[str]:
        row = self.query_one("SELECT value FROM meta WHERE key=?", (key,))
        return str(row["value"]) if row else None

    def meta_claim(self, key: str, value: str = "1") -> bool:
        """原子占位：第一次写入返回 True，之后（含重启/多实例）返回 False。"""
        with self.tx() as conn:
            cur = conn.execute(
                "INSERT OR IGNORE INTO meta (key, value) VALUES (?,?)", (key, value)
            )
            return cur.rowcount > 0

    def has_work_state(self) -> bool:
        """库里是否已有任何业务数据（老库判定用：有账本或物件即视为已在产）。"""
        row = self.query_one(
            "SELECT (SELECT COUNT(*) FROM items) + "
            "(SELECT COUNT(*) FROM station_ledger) AS n"
        )
        return bool(row and int(row["n"]) > 0)

    # ----------------------------------------------------------- serial seqs
    def next_serial(self, prefix: str) -> str:
        """契约 §3：全局唯一、全局递增，不按品类分段。"""
        with self.tx() as conn:
            row = conn.execute(
                "SELECT last FROM serial_seq WHERE prefix=?", (GLOBAL_SEQ,)
            ).fetchone()
            nxt = (int(row["last"]) if row else 0) + 1
            if nxt > 0xFFFFFFFF:
                raise RuntimeError("sequence overflow")
            conn.execute(
                "INSERT INTO serial_seq (prefix, last) VALUES (?, ?) "
                "ON CONFLICT(prefix) DO UPDATE SET last=excluded.last",
                (GLOBAL_SEQ, nxt),
            )
        return f"{prefix}_{nxt:08X}"

    # -------------------------------------------------------------- ledger
    def ledger_add(
        self, station_id: str, item_type: str, din: int = 0, dout: int = 0
    ) -> None:
        with self.tx() as conn:
            conn.execute(
                "INSERT INTO station_ledger (station_id, item_type, in_count, out_count) "
                "VALUES (?, ?, ?, ?) "
                "ON CONFLICT(station_id, item_type) DO UPDATE SET "
                "in_count = in_count + excluded.in_count, "
                "out_count = out_count + excluded.out_count",
                (station_id, item_type, int(din), int(dout)),
            )

    def ledger_in(self, station_id: str, item_type: str) -> int:
        row = self.query_one(
            "SELECT in_count FROM station_ledger WHERE station_id=? AND item_type=?",
            (station_id, item_type),
        )
        return int(row["in_count"]) if row else 0

    def ledger_for_station(self, station_id: str) -> Dict[str, Dict[str, int]]:
        rows = self.query(
            "SELECT item_type, in_count, out_count FROM station_ledger WHERE station_id=?",
            (station_id,),
        )
        return {
            r["item_type"]: {"in": int(r["in_count"]), "out": int(r["out_count"])}
            for r in rows
        }

    # --------------------------------------------------- 负库存去重状态 v1.7
    def negative_state_get(
        self, station_id: str, item_type: str
    ) -> Dict[str, Any]:
        """本轮去重状态；从未记录过则返回默认值（min 0 / first NULL）。"""
        row = self.query_one(
            "SELECT min_in_seen, first_negative_sim_unix FROM negative_stock_state "
            "WHERE station_id=? AND item_type=?",
            (station_id, item_type),
        )
        if not row:
            return {"min_in_seen": 0, "first_negative_sim_unix": None}
        first = row["first_negative_sim_unix"]
        return {
            "min_in_seen": int(row["min_in_seen"]),
            "first_negative_sim_unix": int(first) if first is not None else None,
        }

    def negative_state_set(
        self,
        station_id: str,
        item_type: str,
        min_in_seen: int,
        first_negative_sim_unix: Optional[int],
        sim_sec: int = 0,
    ) -> None:
        first = None if first_negative_sim_unix is None else int(first_negative_sim_unix)
        self.execute(
            "INSERT INTO negative_stock_state "
            "(station_id, item_type, min_in_seen, first_negative_sim_unix, updated_sim_sec) "
            "VALUES (?,?,?,?,?) ON CONFLICT(station_id, item_type) DO UPDATE SET "
            "min_in_seen=excluded.min_in_seen, "
            "first_negative_sim_unix=excluded.first_negative_sim_unix, "
            "updated_sim_sec=excluded.updated_sim_sec",
            (station_id, item_type, int(min_in_seen), first, int(sim_sec)),
        )

    def negative_state_reset(self, station_id: str, item_type: str, sim_sec: int = 0) -> None:
        self.negative_state_set(station_id, item_type, 0, None, sim_sec)

    def ack_dishonesty(
        self, station_id: str, item_type: str, code: str = "DISHONESTY"
    ) -> int:
        """回正时自动 ack：该站该品类所有活跃 DISHONESTY，返回处理条数。"""
        rows = self.query(
            "SELECT id FROM alerts WHERE code=? AND station_id=? AND item_type=? "
            "AND acked=0",
            (code, station_id, item_type),
        )
        if not rows:
            return 0
        self.execute(
            "UPDATE alerts SET acked=1 WHERE code=? AND station_id=? AND item_type=? "
            "AND acked=0",
            (code, station_id, item_type),
        )
        return len(rows)

    # ----------------------------------------------------------- taint pools
    def pool_get(self, station_id: str, item_type: str) -> List[str]:
        row = self.query_one(
            "SELECT worker_ids FROM taint_pools WHERE station_id=? AND item_type=?",
            (station_id, item_type),
        )
        return parse_json(row["worker_ids"], []) if row else []

    def pool_add(
        self, station_id: str, item_type: str, worker_ids: Iterable[str], sim_sec: int
    ) -> List[str]:
        merged = ordered_union(self.pool_get(station_id, item_type), worker_ids)
        self._pool_write(station_id, item_type, merged, sim_sec)
        return merged

    def pool_clear(self, station_id: str, item_type: str, sim_sec: int) -> None:
        self._pool_write(station_id, item_type, [], sim_sec)

    def _pool_write(
        self, station_id: str, item_type: str, worker_ids: Iterable[str], sim_sec: int
    ) -> None:
        ids = json.dumps(list(worker_ids), ensure_ascii=False)
        self.execute(
            "INSERT INTO taint_pools (station_id, item_type, worker_ids, updated_sim_sec) "
            "VALUES (?,?,?,?) ON CONFLICT(station_id, item_type) DO UPDATE SET "
            "worker_ids=excluded.worker_ids, updated_sim_sec=excluded.updated_sim_sec",
            (station_id, item_type, ids, int(sim_sec)),
        )

    def pool_for_station(self, station_id: str) -> Dict[str, List[str]]:
        rows = self.query(
            "SELECT item_type, worker_ids FROM taint_pools WHERE station_id=?",
            (station_id,),
        )
        return {r["item_type"]: parse_json(r["worker_ids"], []) for r in rows}

    # --------------------------------------------------------------- alerts
    def add_alert(
        self,
        level: str,
        code: str,
        msg: str,
        sim_sec: int = 0,
        serial_no: Optional[str] = None,
        station_id: Optional[str] = None,
        item_type: Optional[str] = None,
        worker_id: Optional[str] = None,
        acked: bool = False,
        deficit_qty: Optional[int] = None,
        first_negative_sim_unix: Optional[int] = None,
    ) -> Dict[str, Any]:
        msg = msg if len(msg) <= 120 else msg[:117] + "..."
        with self.tx() as conn:
            conn.execute(
                "INSERT INTO alerts (level, code, serial_no, station_id, msg, sim_sec, "
                "acked, item_type, worker_id, deficit_qty, first_negative_sim_unix) "
                "VALUES (?,?,?,?,?,?,?,?,?,?,?)",
                (level, code, serial_no, station_id, msg, int(sim_sec),
                 int(bool(acked)), item_type, worker_id,
                 None if deficit_qty is None else int(deficit_qty),
                 None if first_negative_sim_unix is None
                 else int(first_negative_sim_unix)),
            )
        return {
            "level": level,
            "code": code,
            "serial_no": serial_no,
            "station_id": station_id,
            "msg": msg,
            "item_type": item_type,
            "worker_id": worker_id,
            # v1.7 可选键：非 DISHONESTY 为 None（9 键结构不破坏）
            "deficit_qty": None if deficit_qty is None else int(deficit_qty),
            "first_negative_sim_unix": None if first_negative_sim_unix is None
            else int(first_negative_sim_unix),
        }

    def ack_alerts(self, serial_no: str, code: Optional[str] = None) -> int:
        """把某件的活跃告警置为已处理（找回/冲正后消警），返回处理条数。"""
        if code is None:
            rows = self.query(
                "SELECT id FROM alerts WHERE serial_no=? AND acked=0", (serial_no,)
            )
        else:
            rows = self.query(
                "SELECT id FROM alerts WHERE serial_no=? AND code=? AND acked=0",
                (serial_no, code),
            )
        if not rows:
            return 0
        if code is None:
            self.execute("UPDATE alerts SET acked=1 WHERE serial_no=? AND acked=0",
                         (serial_no,))
        else:
            self.execute(
                "UPDATE alerts SET acked=1 WHERE serial_no=? AND code=? AND acked=0",
                (serial_no, code),
            )
        return len(rows)

    def active_alerts(self, limit: int = 200) -> List[Dict[str, Any]]:
        rows = self.query(
            "SELECT level, code, serial_no, station_id, msg, sim_sec, item_type, "
            "worker_id, deficit_qty, first_negative_sim_unix "
            "FROM alerts WHERE acked=0 ORDER BY sim_sec DESC, id DESC LIMIT ?",
            (limit,),
        )
        return [public_alert(r) for r in rows]

    def alert_count(self, code: Optional[str] = None) -> int:
        if code is None:
            row = self.query_one("SELECT COUNT(*) AS n FROM alerts")
        else:
            row = self.query_one("SELECT COUNT(*) AS n FROM alerts WHERE code=?", (code,))
        return int(row["n"]) if row else 0

    def alerts_for_item(self, serial_no: str, limit: int = 50) -> List[Dict[str, Any]]:
        rows = self.query(
            "SELECT level, code, serial_no, station_id, msg, sim_sec, item_type, "
            "worker_id, deficit_qty, first_negative_sim_unix "
            "FROM alerts WHERE serial_no=? ORDER BY id DESC LIMIT ?",
            (serial_no, limit),
        )
        return [public_alert(r) for r in rows]

    # ----------------------------------------------------------- audit logs
    def add_audit(self, kind: str, payload: Dict[str, Any], sim_sec: int = 0) -> int:
        with self.tx() as conn:
            cur = conn.execute(
                "INSERT INTO audit_logs (kind, payload, sim_sec) VALUES (?,?,?)",
                (kind, json.dumps(payload, ensure_ascii=False, sort_keys=True), int(sim_sec)),
            )
            return int(cur.lastrowid or 0)

    def audits(self, kind: Optional[str] = None, limit: int = 50) -> List[Dict[str, Any]]:
        if kind is None:
            rows = self.query(
                "SELECT id, kind, payload, sim_sec FROM audit_logs ORDER BY id DESC LIMIT ?",
                (limit,),
            )
        else:
            rows = self.query(
                "SELECT id, kind, payload, sim_sec FROM audit_logs WHERE kind=? "
                "ORDER BY id DESC LIMIT ?",
                (kind, limit),
            )
        for r in rows:
            r["payload"] = parse_json(r["payload"], {})
        return rows

    def audits_for_item(self, serial_no: str, limit: int = 100) -> List[Dict[str, Any]]:
        rows = self.query(
            "SELECT id, kind, payload, sim_sec FROM audit_logs "
            "WHERE payload LIKE ? ORDER BY id DESC LIMIT ?",
            (f"%{serial_no}%", limit),
        )
        for r in rows:
            r["payload"] = parse_json(r["payload"], {})
        return rows

    # ---------------------------------------------------------------- stats
    def stats_issued_total(self) -> int:
        row = self.query_one("SELECT COUNT(*) AS n FROM items")
        return int(row["n"]) if row else 0

    def stats_scanned_in_total(self) -> int:
        row = self.query_one(
            "SELECT COUNT(*) AS n FROM audit_logs WHERE kind IN ('scan_in','archive')"
        )
        return int(row["n"]) if row else 0

    def stats_lost_active(self) -> int:
        row = self.query_one("SELECT COUNT(*) AS n FROM items WHERE state='lost'")
        return int(row["n"]) if row else 0

    def stats_repaired_total(self) -> int:
        row = self.query_one("SELECT COUNT(*) AS n FROM audit_logs WHERE kind='qa_repaired'")
        return int(row["n"]) if row else 0

    def stats_scrapped_total(self) -> int:
        row = self.query_one("SELECT COUNT(*) AS n FROM audit_logs WHERE kind='qa_scrapped'")
        return int(row["n"]) if row else 0

    def stats_phantom_detected_total(self) -> int:
        # 出库不再写 is_phantom；空气件只有被班长点检坐实后才 phantom_revealed=1
        row = self.query_one(
            "SELECT COUNT(*) AS n FROM items WHERE phantom_revealed=1"
        )
        return int(row["n"]) if row else 0

    def stats_piecework(self) -> List[Dict[str, Any]]:
        rows = self.query(
            "SELECT owner_id, COUNT(*) AS qty FROM items WHERE owner_id IS NOT NULL "
            "GROUP BY owner_id ORDER BY qty DESC, owner_id"
        )
        return [{"worker_id": r["owner_id"], "qty": int(r["qty"])} for r in rows]

    def stats_deductions(self) -> List[Dict[str, Any]]:
        """扣款与退款流水；退款记负数，净额直接求和即为 0。"""
        rows = self.query(
            "SELECT id, kind, payload, sim_sec FROM audit_logs "
            "WHERE kind IN ('deduction','deduction_refund') "
            "ORDER BY id DESC LIMIT 200"
        )
        out = []
        for r in rows:
            payload = parse_json(r["payload"], {})
            out.append(
                {
                    "worker_id": payload.get("worker_id"),
                    "amount_yuan": float(payload.get("amount", 0) or 0),
                    "reason": payload.get("reason") or r["kind"],
                    "sim_sec": r["sim_sec"],
                }
            )
        return out

    def deductions_total(self) -> float:
        total = 0.0
        for r in self.query(
            "SELECT payload FROM audit_logs WHERE kind IN ('deduction','deduction_refund')"
        ):
            total += float(parse_json(r["payload"], {}).get("amount", 0) or 0)
        return round(total, 2)

    def count_items(self) -> int:
        return self.stats_issued_total()


def ordered_union(*groups: Iterable[str]) -> List[str]:
    """按加入顺序去重合并工人 id（契约要求 tainted_by 保序）。"""
    out: List[str] = []
    seen = set()
    for group in groups:
        for wid in group or []:
            if not wid or wid in seen:
                continue
            seen.add(wid)
            out.append(wid)
    return out
