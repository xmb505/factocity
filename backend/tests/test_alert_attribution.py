"""告警结构化归因：`alerts.item_type` / `alerts.worker_id`（可为 NULL）+ 老库幂等迁移。

模拟器不再从中文 msg 里 `contains("shell")` 抠物料名：物料码与责任人必须能直接读字段。
msg 文案保持不变（前端/播报依赖），本文件只断言新增字段。
"""

from __future__ import annotations

import sqlite3

from db import Database

API = "/api/v1"
STATE_ALERT_KEYS = [
    "code", "item_type", "level", "msg", "serial_no",
    "sim_date", "sim_unix", "station_id", "worker_id",
]
# 契约 v1.7 §2.1：9 键之外只允许追加这两个可选键（仅 DISHONESTY 有值）
ALERT_V17_OPTIONAL_KEYS = {"deficit_qty", "first_negative_sim_unix"}


# ------------------------------------------------------------------ helpers
def clock(client, sim_sec: int, line_active: bool = True):
    r = client.post(
        f"{API}/clock",
        json={"sim_sec": sim_sec, "sim_time": "08:00:00", "line_active": line_active},
    )
    assert r.status_code == 200, r.text
    return r.json()


def scan_out(client, station, worker, item_type, sim_sec, nfc=None, **kw):
    """C10：出库只发 4 个真实可知字段；nfc / **kw 是外部多传的上帝视角字段。"""
    payload = {
        "station_id": station,
        "worker_id": worker,
        "item_type": item_type,
        "sim_sec": sim_sec,
    }
    if nfc is not None:
        payload["nfc_id"] = nfc
    payload.update(kw)
    r = client.post(f"{API}/scan/out", json=payload)
    assert r.status_code == 200, r.text
    return r.json()


def scan_in(client, station, worker, serial_no, sim_sec):
    r = client.post(
        f"{API}/scan/in",
        json={"station_id": station, "worker_id": worker,
              "serial_no": serial_no, "sim_sec": sim_sec},
    )
    assert r.status_code == 200, r.text
    return r.json()


def feed(client, station="ST02", worker="W17", item_type="shell_raw", sim_sec=0):
    out = scan_out(client, "ST01", "W01", item_type, sim_sec)
    scan_in(client, station, worker, out["serial_no"], sim_sec)
    return out


def state_alerts(client, code=None):
    r = client.get(f"{API}/kanban/state")
    assert r.status_code == 200, r.text
    alerts = r.json()["alerts"]
    return [a for a in alerts if code is None or a["code"] == code]


def only(alerts, code):
    picked = [a for a in alerts if a["code"] == code]
    assert picked, f"没有 {code} 告警：{alerts}"
    return picked[0]


# -------------------------------------------------------------------- tests
def test_state_alert_has_nine_keys(client):
    """9 键结构不变；v1.7 只允许追加 deficit_qty / first_negative_sim_unix。"""
    scan_out(client, "ST02", "W12", "shell", 0)
    alerts = state_alerts(client)
    assert alerts
    keys = set(alerts[0])
    assert set(STATE_ALERT_KEYS) <= keys
    assert keys - set(STATE_ALERT_KEYS) <= ALERT_V17_OPTIONAL_KEYS


def test_dishonesty_alert_carries_item_type_and_operator(client):
    r = scan_out(client, "ST02", "W12", "shell", 0)
    alert = only(r["alerts"], "DISHONESTY")
    # 被扣到负的是 BOM 输入物料 shell_raw，操作人是 W12
    assert alert["item_type"] == "shell_raw"
    assert alert["worker_id"] == "W12"
    # msg 文案一个字都没改：中文站名/物料名/姓名，不含英文码
    assert "外壳注塑" in alert["msg"] and "外壳毛坯" in alert["msg"]
    assert "芙兰朵露" in alert["msg"] and "-1" in alert["msg"]
    assert "shell_raw" not in alert["msg"] and "W12" not in alert["msg"]

    # 持久化后（state 走的 public_alert）字段同样在，值一致
    stored = only(state_alerts(client, "DISHONESTY"), "DISHONESTY")
    assert stored["item_type"] == "shell_raw"
    assert stored["worker_id"] == "W12"
    assert stored["msg"] == alert["msg"]


def test_hse_worker_id_is_reported_badge_holder(client):
    """牌主即唯一可知的实操人：结构化 worker_id 就是上报的 worker_id。"""
    feed(client)
    r = scan_out(client, "ST02", "W19", "shell", 1, nfc="W17")
    hse = [a for a in r["alerts"] if a["code"] == "HSE"]
    assert len(hse) == 1  # 只剩无证操作（W19 未获 ST02 资质）
    alert = hse[0]
    assert alert["worker_id"] == "W19"
    assert alert["item_type"] is None  # HSE 不归因到物料
    assert "无证操作" in alert["msg"] and "因幡帝" in alert["msg"]
    # 不再有「刷卡 X，实操 Y」的双人对照
    assert "刷卡" not in alert["msg"] and "橙" not in alert["msg"]

    stored = state_alerts(client, "HSE")
    assert len(stored) == 1
    assert {a["worker_id"] for a in stored} == {"W19"}
    assert "W17" not in {a["worker_id"] for a in stored}


def test_scan_with_mismatched_nfc_does_not_alert_borrow_card(client):
    """nfc_id != worker_id 是上帝视角：看板不得据此判「借卡/代扫」。"""
    feed(client)
    # W12 有 ST02 资质（芙兰朵露），牌却是 W17 的橙 → 唯一差异是 nfc_id
    r = scan_out(client, "ST02", "W12", "shell", 1, nfc="W17")
    assert not [a for a in r["alerts"] if a["code"] == "HSE"], r["alerts"]
    msgs = " ".join(a["msg"] for a in r["alerts"])
    assert "借卡" not in msgs and "代扫" not in msgs
    # 落库/状态帧里同样没有借卡语义的 HSE
    hse = state_alerts(client, "HSE")
    assert not [a for a in hse if "借卡" in a["msg"] or "代扫" in a["msg"]], hse


def test_lost_alert_leaves_attribution_null(client):
    clock(client, 0, True)
    serial = scan_out(client, "ST01", "W01", "shell_raw", 0)["serial_no"]
    r = clock(client, 301, True)
    lost = only([a for a in r["alerts"]
                 if a["code"] == "LOST" and a["serial_no"] == serial], "LOST")
    # 目前无法可靠归因：保持 null，不硬造空串或猜责任人
    assert lost["item_type"] is None
    assert lost["worker_id"] is None
    assert serial in lost["msg"]  # 工件号仍在 msg 里

    stored = only(state_alerts(client, "LOST"), "LOST")
    assert stored["item_type"] is None and stored["worker_id"] is None


def test_phantom_alert_attributes_scanned_item_and_swiper(client):
    """C10：出库零标记，PHANTOM 由点检按缺口坐实，结构化字段仍归因到件与刷码人。"""
    feed(client)
    phantom = scan_out(client, "ST02", "W19", "shell", 1)  # 与真件完全一致的普通扫码
    body = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST02", "item_type": "shell", "delta": -1,
              "report": "点检坐实空气件", "sim_sec": 2},
    )
    assert body.status_code == 200, body.text
    alert = only(body.json()["alerts"], "PHANTOM")
    assert alert["item_type"] == "shell"       # 该件物料码
    assert alert["worker_id"] == "W19"         # 刷码人
    assert alert["serial_no"] == phantom["serial_no"]


def test_wrong_material_and_qa_dishonesty_carry_deducted_type_and_operator(client):
    serial = scan_out(client, "ST02", "W12", "shell", 1)["serial_no"]
    body = client.post(
        f"{API}/supervisor/revive",
        json={"serial_no": serial, "mode": "qa", "from_station": "ST02",
              "operator_id": "W01", "sim_sec": 2},
    )
    assert body.status_code == 200, body.text
    alerts = body.json()["alerts"]
    wrong = only(alerts, "WRONG_MATERIAL")
    assert wrong["item_type"] == "shell"   # 实际扣减的物料码
    assert wrong["worker_id"] == "W01"     # 操作人
    dishonest = only(alerts, "DISHONESTY")
    assert dishonest["item_type"] == "shell"
    assert dishonest["worker_id"] == "W01"


def test_defect_alert_attributes_item_and_responsible_producer(client):
    feed(client)
    serial = scan_out(client, "ST02", "W12", "shell", 1)["serial_no"]
    client.post(
        f"{API}/supervisor/revive",
        json={"serial_no": serial, "mode": "qa", "from_station": "ST02",
              "operator_id": "W01", "sim_sec": 2},
    )
    body = client.post(
        f"{API}/qa/resolve",
        json={"serial_no": serial, "result": "scrapped", "fault_type": "skill",
              "sim_sec": 3},
    )
    assert body.status_code == 200, body.text
    alert = only(body.json()["alerts"], "DEFECT")
    assert alert["item_type"] == "shell"    # 物料码
    assert alert["worker_id"] == "W12"      # 责任产出人（tainted_by 末位）
    assert "芙兰朵露" in alert["msg"]        # msg 未改


def test_old_alerts_table_migrates_columns_without_data_loss(tmp_path):
    db_path = tmp_path / "old_kanban.db"
    old_ddl = """
    CREATE TABLE alerts (
        id          INTEGER PRIMARY KEY AUTOINCREMENT,
        level       TEXT NOT NULL,
        code        TEXT NOT NULL,
        serial_no   TEXT,
        station_id  TEXT,
        msg         TEXT NOT NULL,
        sim_sec     INTEGER NOT NULL DEFAULT 0,
        acked       INTEGER NOT NULL DEFAULT 0
    );
    """
    conn = sqlite3.connect(db_path)
    conn.executescript(old_ddl)
    conn.execute(
        "INSERT INTO alerts (level, code, serial_no, station_id, msg, sim_sec, acked) "
        "VALUES ('warn', 'LOST', 'SHELL_0000ABCD', 'ST01', '旧库历史告警', 123, 0)"
    )
    conn.commit()
    conn.close()

    db = Database(db_path)  # 启动即幂等补列，不删库
    cols = {r["name"] for r in db.query("PRAGMA table_info(alerts)")}
    assert {"item_type", "worker_id"} <= cols
    row = db.query_one("SELECT * FROM alerts")
    assert row["msg"] == "旧库历史告警" and row["code"] == "LOST"
    assert row["sim_sec"] == 123
    assert row["item_type"] is None and row["worker_id"] is None  # 历史不回填
    db.close()

    db2 = Database(db_path)  # 再启动一次仍幂等，不报 duplicate column
    cols2 = {r["name"] for r in db2.query("PRAGMA table_info(alerts)")}
    assert {"item_type", "worker_id"} <= cols2
    assert db2.alert_count("LOST") == 1
    alert = db2.add_alert("warn", "LOST", "迁移后新告警", 456,
                          item_type="shell", worker_id="W12")
    assert alert["item_type"] == "shell" and alert["worker_id"] == "W12"
    newest = db2.active_alerts(limit=1)[0]
    assert newest["item_type"] == "shell" and newest["worker_id"] == "W12"
    db2.close()
