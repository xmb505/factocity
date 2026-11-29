"""WP-1 验收用例：按 `docs/AI/联动契约_v1.md` 冻结字段覆盖 13 条规则。"""

from __future__ import annotations

import json
import re

from db import Database
from engine import Engine, FactoryConfig

API = "/api/v1"
SERIAL_RE = re.compile(r"^[A-Z][A-Z0-9_]*_[0-9A-F]{8}$")
ALERT_KEYS = {"level", "code", "serial_no", "station_id", "msg",
              "item_type", "worker_id"}
# 契约 v1.7 §2.1：告警只**追加**这两个可选键（仅 DISHONESTY 有值，其余为 None），
# 既有的 7/9 键结构不变——这里断言「必含键 + 额外键只允许这两个」。
ALERT_V17_OPTIONAL = {"deficit_qty", "first_negative_sim_unix"}


def assert_alert_keys(alert, required=ALERT_KEYS):
    """告警键结构：required 必含，额外键只允许 v1.7 的两个可选键。"""
    assert required <= set(alert)
    assert set(alert) - set(required) <= ALERT_V17_OPTIONAL
WORKER_META_KEYS = {"id", "name", "job", "role", "avatar"}


# ------------------------------------------------------------------ helpers
def clock(client, sim_sec: int, line_active: bool = True):
    r = client.post(
        f"{API}/clock",
        json={
            "sim_sec": sim_sec,
            "sim_time": f"08:00:{sim_sec % 60:02d}",
            "line_active": line_active,
        },
    )
    assert r.status_code == 200, r.text
    return r.json()


def scan_out(client, station, worker, item_type, sim_sec, nfc=None, **kw):
    """C10：出库只发 4 个真实可知字段；nfc / **kw 是「多传的上帝视角字段」，必须被忽略。"""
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


def scan_in(client, station, worker, serial_no, sim_sec=0):
    r = client.post(
        f"{API}/scan/in",
        json={
            "station_id": station,
            "worker_id": worker,
            "serial_no": serial_no,
            "sim_sec": sim_sec,
        },
    )
    assert r.status_code == 200, r.text
    return r.json()


def feed(client, station="ST02", item_type="shell_raw", worker="W17", sim_sec=0):
    """ST01 出库拿码 → 搬到目标站扫入库。"""
    out = scan_out(client, "ST01", "W01", item_type, sim_sec)
    inn = scan_in(client, station, worker, out["serial_no"], sim_sec)
    return out, inn


def make_lost_item(client, sim=0, timeout=301):
    """造一个在途超时被系统判 LOST 的件，返回工件号。"""
    clock(client, sim, True)
    serial = scan_out(client, "ST01", "W01", "shell_raw", sim)["serial_no"]
    clock(client, sim + timeout, True)
    assert detail(client, serial)["state"] == "lost"
    return serial


def confirm_lost(client, serial_no, sim, operator="W01", report=None):
    r = client.post(
        f"{API}/supervisor/confirm_lost",
        json={"serial_no": serial_no, "operator_id": operator,
              "sim_unix": sim, "report": report},
    )
    assert r.status_code == 200, r.text
    return r.json()


def state(client):
    r = client.get(f"{API}/kanban/state")
    assert r.status_code == 200, r.text
    return r.json()


def station(state_json, station_id):
    for st in state_json["stations"]:
        if st["station_id"] == station_id:
            return st
    raise AssertionError(f"state 里没有 {station_id}")


def detail(client, serial_no):
    r = client.get(f"{API}/items/{serial_no}")
    assert r.status_code == 200, r.text
    return r.json()


def make_qa_defect(client, sim):
    """ST02 造一个次品 → 班长送 ST10 质检，返回工件号。

    C10：出库不再能自爆次品（不传 defect），次品身份只能靠 ST10 质检结案认定。
    """
    feed(client, sim_sec=sim)
    made = scan_out(client, "ST02", "W12", "shell", sim)
    r = client.post(
        f"{API}/supervisor/revive",
        json={"serial_no": made["serial_no"], "mode": "qa",
              "from_station": "ST02", "operator_id": "W01", "sim_sec": sim},
    )
    assert r.status_code == 200, r.text
    return made["serial_no"]


def codes(alerts):
    return [a["code"] for a in alerts]


def error_of(resp):
    body = resp.json()
    assert body["ok"] is False, body
    return body["error"]


# -------------------------------------------------------------------- tests
def test_health_contract_shape(client):
    r = client.get(f"{API}/health")
    assert r.status_code == 200
    body = r.json()
    assert body["ok"] is True
    assert body["items"] == 0 and body["alerts"] == 0
    assert body["service"] == "factocity-kanban"
    assert body["contract"] == "v1"
    # 契约 §14.1 的无前缀别名（dev_all.sh 就绪探测用）
    assert client.get("/health").json() == body


def test_scan_out_deducts_bom_and_global_serial(client):
    feed(client)
    assert station(state(client), "ST02")["in_buf"]["shell_raw"] == 1

    r = scan_out(client, "ST02", "W12", "shell", sim_sec=1)
    # 契约 §3：全局递增，第 2 个号是 SHELL_00000002
    assert r["serial_no"] == "SHELL_00000002"
    assert SERIAL_RE.fullmatch(r["serial_no"])
    assert r["ok"] is True
    # C10：出库响应不再有 phantom 之类的上帝视角字段（契约 §7.4 也没有）
    assert "phantom" not in r
    assert r["consumed"] == [{"item_type": "shell_raw", "qty": 1}]
    assert r["in_buf"]["shell_raw"] == 0
    assert r["out_buf"] == {"shell": 1}
    assert r["tainted_by"] == ["W01", "W17", "W12"]
    assert codes(r["alerts"]) == []
    st = station(state(client), "ST02")
    assert st["in_buf"].get("shell_raw") is None  # 归零的品类不列出
    assert st["out_buf"]["shell"] == 1


def test_scan_out_rejects_bad_type_station_and_missing_field(client):
    bad_type = client.post(
        f"{API}/scan/out",
        json={"station_id": "ST02", "worker_id": "W12",
              "item_type": "pcb", "sim_sec": 0},
    )
    assert bad_type.status_code == 400
    assert error_of(bad_type)["code"] == "INVALID_PARAM"
    assert error_of(bad_type)["field"] == "item_type"

    bad_station = client.post(
        f"{API}/scan/out",
        json={"station_id": "ST99", "worker_id": "W12",
              "item_type": "shell", "sim_sec": 0},
    )
    assert bad_station.status_code == 404
    assert error_of(bad_station)["code"] == "NOT_FOUND"

    # C10：nfc_id 已不是必填字段；缺的只能是 4 个真实字段之一
    missing = client.post(
        f"{API}/scan/out",
        json={"station_id": "ST02", "item_type": "shell", "sim_sec": 0},
    )
    assert missing.status_code == 400
    assert error_of(missing)["code"] == "INVALID_PARAM"
    assert error_of(missing)["field"] == "worker_id"

    # 时钟字段仍必填（sim_unix 主字段 / sim_sec 兼容别名都给不出 → 400）
    no_clock = client.post(
        f"{API}/scan/out",
        json={"station_id": "ST02", "worker_id": "W12", "item_type": "shell"},
    )
    assert no_clock.status_code == 400
    assert error_of(no_clock)["field"] == "sim_unix"


def test_negative_inventory_triggers_dishonesty(client):
    r = scan_out(client, "ST02", "W12", "shell", sim_sec=0)
    dishonesty = [a for a in r["alerts"] if a["code"] == "DISHONESTY"]
    assert len(dishonesty) == 1
    alert = dishonesty[0]
    assert_alert_keys(alert)
    # v1.7：首次转负，亏空 1 件
    assert alert["deficit_qty"] == 1
    assert alert["first_negative_sim_unix"] == 0
    assert alert["level"] == "error"
    # 告警正文中文化：中文站名 + 中文物料名 + 员工姓名（工件号保留在结构化字段）
    for token in ("外壳注塑", "外壳毛坯", "-1", "芙兰朵露"):
        assert token in alert["msg"]
    for old in ("ST02", "shell_raw", "W12"):
        assert old not in alert["msg"]
    assert alert["serial_no"] == r["serial_no"]
    assert r["in_buf"]["shell_raw"] == -1


def test_air_item_scan_is_uniform_and_invisible_before_spot_check(client):
    """C10：空气件在出库瞬间与真件完全一致——照常扣料、占号、计件，且不即时告警。

    改写自旧的 ``test_phantom_takes_serial_no_material_no_immediate_alert``：
    旧实现靠 ``is_phantom=True`` 走「不扣料 + 打标记」的分支（自爆），现在出库
    API 收不到这个标记，只能表现为一次普通的 4 字段扫码。
    """
    feed(client)
    feed(client, sim_sec=0)
    # 即使外部硬塞 is_phantom，也必须按正常件处理（忽略上帝视角字段）
    r = scan_out(client, "ST02", "W19", "shell", sim_sec=2, is_phantom=True)
    assert "phantom" not in r
    assert r["consumed"] == [{"item_type": "shell_raw", "qty": 1}]  # 照常扣料
    assert r["in_buf"]["shell_raw"] == 1
    assert r["out_buf"] == {"shell": 1}
    assert "PHANTOM" not in codes(r["alerts"])  # 契约 §7.3.5：出库不即时告警
    assert {"HSE"} == set(codes(r["alerts"]))   # 只剩 W19 无证操作
    it = detail(client, r["serial_no"])
    assert it["phantom"] is False and it["enable"] == 1  # 出库瞬间不可见
    assert it["defect"] is False
    # 全站台账里也没有任何 PHANTOM 告警
    assert [a for a in state(client)["alerts"] if a["code"] == "PHANTOM"] == []


def test_scan_in_archives_upstream_and_keeps_short_buffer(client):
    out, inn = feed(client)
    assert inn["archived_upstream"] is True
    assert inn["from_station"] == "ST01"
    it = detail(client, out["serial_no"])
    assert it["enable"] == 0 and it["state"] == "archived"
    assert station(state(client), "ST02")["in_buf"]["shell_raw"] == 1
    # 归档件不能再扫入
    again = client.post(
        f"{API}/scan/in",
        json={"station_id": "ST02", "worker_id": "W17",
              "serial_no": out["serial_no"], "sim_sec": 1},
    )
    assert again.status_code == 409

    shell = scan_out(client, "ST02", "W12", "shell", sim_sec=2)
    inn2 = scan_in(client, "ST03", "W17", shell["serial_no"], sim_sec=3)
    assert inn2["archived_upstream"] is False
    it2 = detail(client, shell["serial_no"])
    assert it2["enable"] == 1 and it2["state"] == "in_buffer"
    assert station(state(client), "ST03")["in_buf"]["shell"] == 1


def test_lost_timeout_only_while_line_active(client):
    clock(client, 0, True)
    serial = scan_out(client, "ST01", "W01", "shell_raw", 0)["serial_no"]

    # 停线 500 模拟秒：滞留计时冻结，不累加、不新报 LOST
    clock(client, 500, False)
    assert detail(client, serial)["state"] == "in_transit"
    assert station(state(client), "ST01")["lost"] == []

    # 复工这一拍：旧滞留清零、LOST 计时从当前 sim_unix 重新起算
    r = clock(client, 900, True)
    assert [a for a in r["alerts"] if a["code"] == "LOST"] == []
    assert detail(client, serial)["state"] == "in_transit"

    # 线在跑时照样 300 秒报丢件：开工后再过 400s
    r = clock(client, 1300, True)
    assert r["lost_checked"] == 1
    lost = [a for a in r["alerts"] if a["code"] == "LOST"]
    assert len(lost) == 1 and lost[0]["level"] == "warn"
    assert lost[0]["serial_no"] == serial
    assert detail(client, serial)["state"] == "lost"
    st = station(state(client), "ST01")
    assert st["lost"][0]["serial_no"] == serial
    assert st["lost"][0]["overdue_sec"] == 400


def test_overnight_rollover_no_false_lost(client):
    """Day1 17:30 下班 → Day2 08:00 开工：14.5 小时停机不算有效工时，不许假丢件。"""
    off_shift = 17 * 3600 + 30 * 60  # Day1 17:30 → 63000
    next_shift = 86400 + 8 * 3600  # Day2 08:00 → 115200（与 114600 同量级）
    assert (off_shift, next_shift) == (63000, 115200)
    assert next_shift - off_shift == 52200  # 过夜跨度 14.5h，远超 300s 阈值

    # Day1 17:29 线在跑：制造一个在途件
    clock(client, off_shift - 60, True)
    serial = scan_out(client, "ST01", "W01", "shell_raw", off_shift - 60)["serial_no"]

    # 17:30 下班
    r = clock(client, off_shift, False)
    assert r["alerts"] == []
    assert detail(client, serial)["state"] == "in_transit"
    lost_before = state(client)["stats"]["lost_active"]
    assert lost_before == 0

    # 过夜 15.5 小时 → Day2 08:00 复工
    r = clock(client, next_shift, True)
    assert r["sim_unix"] == 115200
    assert [a for a in r["alerts"] if a["code"] == "LOST"] == []

    item = client.app.state.db.get_item(serial)
    assert item["state"] == "in_transit"  # 未被判丢
    assert item["stagnant_sec"] == 0  # 过夜不累计滞留
    assert item["stagnant_mark_sim_sec"] == 115200  # 基准已推进到复工时刻
    assert state(client)["stats"]["lost_active"] == lost_before
    assert [a for a in state(client)["alerts"] if a["code"] == "LOST"] == []


def test_revive_three_times_escalates_and_relost_is_error(client):
    clock(client, 0, True)
    serial = scan_out(client, "ST01", "W01", "shell_raw", 0)["serial_no"]

    revived = []
    for i in range(3):
        sim = 400 * (i + 1)
        clock(client, sim, True)
        r = client.post(
            f"{API}/supervisor/revive",
            json={"serial_no": serial, "mode": "lost", "from_station": "ST01",
                  "operator_id": "W01", "sim_sec": sim + 10},
        )
        assert r.status_code == 200, r.text
        revived.append(r.json())

    assert [x["revive_count"] for x in revived] == [1, 2, 3]
    assert [x["escalated"] for x in revived] == [False, False, True]
    escalations = [a for a in revived[-1]["alerts"] if a["code"] == "LOST"]
    assert escalations and escalations[0]["level"] == "error"
    assert "限时亲自入库" in escalations[0]["msg"]
    # 第 3 次复活后再丢 → LOST(error) 升级管理层
    r = clock(client, 1600, True)
    relost = [a for a in r["alerts"] if a["code"] == "LOST"]
    assert relost and relost[0]["level"] == "error"
    assert "升级管理层" in relost[0]["msg"]


def test_spot_check_detects_phantom_and_deducts(client):
    """C10：空气件不带任何标记，靠「点检 -1 → 账面缺口」坐实。"""
    feed(client)                                   # ST02 入壳 1 件
    phantom = scan_out(client, "ST02", "W19", "shell", 1)  # 照常扣料，无人看得出是空气件
    assert detail(client, phantom["serial_no"])["phantom"] is False

    body = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST02", "item_type": "shell", "delta": -1,
              "report": "点检发现空气件，账实不符", "sim_sec": 2},
    )
    assert body.status_code == 200, body.text
    res = body.json()
    assert res["phantom_detected"] is True
    assert res["in_buf"] == {"shell": -1}
    assert res["accountable_worker_id"] == "W01"  # 缺省扣班长
    assert res["report_id"] > 0
    phantom_alerts = [a for a in res["alerts"] if a["code"] == "PHANTOM"]
    assert phantom_alerts[0]["level"] == "error"
    assert phantom_alerts[0]["serial_no"] == phantom["serial_no"]

    stats = state(client)["stats"]
    assert stats["phantom_detected_total"] == 1
    assert stats["deductions"][0]["amount_yuan"] == 50.0
    assert stats["deductions"][0]["worker_id"] == "W01"

    # 参数校验（v1.7）：delta 放开为非零整数，0/缺失 → 400；report 非空
    bad_delta = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST02", "item_type": "shell", "delta": 0,
              "report": "x", "sim_sec": 3},
    )
    assert bad_delta.status_code == 400
    assert error_of(bad_delta)["field"] == "delta"
    missing_delta = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST02", "item_type": "shell",
              "report": "x", "sim_sec": 3},
    )
    assert missing_delta.status_code == 400
    assert error_of(missing_delta)["field"] == "delta"
    empty_report = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST02", "item_type": "shell", "delta": -1,
              "report": "   ", "sim_sec": 3},
    )
    assert empty_report.status_code == 400
    assert error_of(empty_report)["field"] == "report"


def test_scan_out_ignores_extra_god_fields(client):
    """C10：出库多塞 nfc_id / is_phantom / defect / defect_cause 一律忽略（400？否，忽略）。

    契约 §0.8「未知字段必须忽略」：不报错、不落库、不影响账。这里把「忽略」这一
    口径测死——响应 200、照常扣料发号、件上没有任何空气件/次品痕迹。
    """
    feed(client)
    r = client.post(
        f"{API}/scan/out",
        json={
            "station_id": "ST02",
            "worker_id": "W12",
            "item_type": "shell",
            "sim_unix": 1,
            # 以下全是上帝视角字段，必须被丢弃
            "nfc_id": "W17-别人的牌",
            "is_phantom": True,
            "defect": True,
            "defect_cause": "隐蔽来料缺陷",
        },
    )
    assert r.status_code == 200, r.text
    res = r.json()
    assert SERIAL_RE.fullmatch(res["serial_no"])
    assert "phantom" not in res and "defect" not in res
    # 一视同仁：照常按 BOM 扣料、照常计件
    assert res["consumed"] == [{"item_type": "shell_raw", "qty": 1}]
    assert res["in_buf"]["shell_raw"] == 0
    assert res["out_buf"] == {"shell": 1}

    it = detail(client, res["serial_no"])
    assert it["phantom"] is False
    assert it["defect"] is False
    assert it["defect_cause"] is None
    # 出库不产生 PHANTOM / DEFECT 告警
    assert [a for a in state(client)["alerts"]
            if a["code"] in ("PHANTOM", "DEFECT")] == []
    # is_phantom 未被写进库，件也没被当成空气件
    assert state(client)["stats"]["phantom_detected_total"] == 0


def test_piece_without_phantom_flag_can_be_revealed_by_spot_check(client):
    """C10：出库侧零标记，班长点检仍能按缺口坐实空气件（且只坐实最老的一件）。"""
    feed(client)                                     # in_buf shell_raw = 1
    feed(client)                                     # in_buf shell_raw = 2
    older = scan_out(client, "ST02", "W12", "shell", 1)
    newer = scan_out(client, "ST02", "W19", "shell", 2)
    assert older["in_buf"]["shell_raw"] == 1
    assert newer["in_buf"]["shell_raw"] == 0
    for serial in (older["serial_no"], newer["serial_no"]):
        assert detail(client, serial)["phantom"] is False   # 点检前完全不可见

    body = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST02", "item_type": "shell", "delta": -1,
              "report": "账实不符，实物少 1 件，查为空气码", "sim_sec": 3},
    )
    assert body.status_code == 200, body.text
    res = body.json()
    assert res["in_buf"] == {"shell": -1}            # 缺口来自账面扣成负值
    assert res["phantom_detected"] is True
    picked = [a for a in res["alerts"] if a["code"] == "PHANTOM"][0]
    assert picked["serial_no"] == older["serial_no"]  # 最老的未解释件
    assert picked["item_type"] == "shell" and picked["worker_id"] == "W12"
    revealed = detail(client, older["serial_no"])
    assert revealed["phantom"] is True and revealed["state"] == "in_transit"
    assert detail(client, newer["serial_no"])["phantom"] is False  # 其它件不受牵连

    # 第二件只在第二次缺口时才被坐实，同一件不会重复揭发
    again = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST02", "item_type": "shell", "delta": -1,
              "report": "再核一遍，仍差 1 件", "sim_sec": 4},
    )
    assert again.status_code == 200, again.text
    second = [a for a in again.json()["alerts"] if a["code"] == "PHANTOM"]
    assert second and second[0]["serial_no"] == newer["serial_no"]
    assert state(client)["stats"]["phantom_detected_total"] == 2

    # 账面扣完仍 ≥ 0（没有缺口）时不许乱扣空气件帽子
    feed(client)
    feed(client)                                     # shell_raw 回到 2 件
    body = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST02", "item_type": "shell_raw", "delta": -1,
              "report": "壳毛坯点检，账面本来够", "sim_sec": 6},
    )
    assert body.status_code == 200, body.text
    assert body.json()["in_buf"] == {"shell_raw": 1}
    assert body.json()["phantom_detected"] is False
    assert [a for a in body.json()["alerts"] if a["code"] == "PHANTOM"] == []
    assert state(client)["stats"]["phantom_detected_total"] == 2


def test_defect_only_from_qa_resolve(client):
    """C10：DEFECT 唯一来源是 ST10 qa_resolve 结案，出库塞 defect 也不认。"""
    feed(client)
    made = scan_out(client, "ST02", "W12", "shell", 1, defect=True,
                    defect_cause="隐蔽来料缺陷")
    serial = made["serial_no"]
    assert "DEFECT" not in codes(made["alerts"])
    it = detail(client, serial)
    assert it["defect"] is False and it["defect_cause"] is None
    assert [a for a in state(client)["alerts"] if a["code"] == "DEFECT"] == []

    # 送 ST10 质检 → 报废结案，此刻才出现 DEFECT
    r = client.post(
        f"{API}/supervisor/revive",
        json={"serial_no": serial, "mode": "qa", "from_station": "ST02",
              "operator_id": "W01", "sim_sec": 2},
    )
    assert r.status_code == 200, r.text
    assert [a for a in state(client)["alerts"] if a["code"] == "DEFECT"] == []

    body = client.post(
        f"{API}/qa/resolve",
        json={"serial_no": serial, "result": "scrapped", "fault_type": "skill",
              "sim_sec": 3},
    )
    assert body.status_code == 200, body.text
    defect_alerts = [a for a in body.json()["alerts"] if a["code"] == "DEFECT"]
    assert len(defect_alerts) == 1
    assert defect_alerts[0]["serial_no"] == serial
    # 全站只有这一条 DEFECT，且来自 qa_resolve
    all_defects = [a for a in state(client)["alerts"] if a["code"] == "DEFECT"]
    assert [a["serial_no"] for a in all_defects] == [serial]
    assert detail(client, serial)["defect"] is True


def test_qa_repaired_reflows_to_finish_station(client):
    feed(client)
    made = scan_out(client, "ST02", "W12", "shell", 1)  # C10：出库不能自爆次品
    serial = made["serial_no"]

    missing_from = client.post(
        f"{API}/supervisor/revive",
        json={"serial_no": serial, "mode": "qa", "operator_id": "W01", "sim_sec": 2},
    )
    assert missing_from.status_code == 400
    assert error_of(missing_from)["field"] == "from_station"

    body = client.post(
        f"{API}/supervisor/revive",
        json={"serial_no": serial, "mode": "qa", "from_station": "ST02",
              "operator_id": "W01", "sim_sec": 2},
    )
    assert body.status_code == 200, body.text
    res = body.json()
    assert res["to_station"] == "ST10" and res["revive_count"] == 0
    # 口径（2026-11-29 定）：只扣工件自身 item_type（shell），不退化扣 BOM 首项
    assert res["in_buf"]["ST02"]["shell"] == -1
    assert "shell_raw" not in res["in_buf"]["ST02"]
    codes = {a["code"] for a in res["alerts"]}
    assert {"DISHONESTY", "WRONG_MATERIAL"} <= codes
    qa_alert = [a for a in res["alerts"] if a["code"] == "DISHONESTY"]
    assert qa_alert and qa_alert[0]["msg"].startswith("QA 复活扣减")
    assert detail(client, serial)["state"] == "qa_pending"
    # 次品离开原站输出缓存 → 该站 out_buf 归零
    assert station(state(client), "ST02")["out_buf"].get("shell", 0) == 0

    body = client.post(
        f"{API}/qa/resolve",
        json={"serial_no": serial, "result": "repaired", "sim_sec": 3},
    )
    assert body.status_code == 200, body.text
    res = body.json()
    assert res["repair_count"] == 1
    assert res["to_station"] == "ST09" and res["enable"] == 1
    assert res["alerts"] == []
    it = detail(client, serial)
    assert it["state"] == "in_buffer" and it["station_id"] == "ST09"
    assert it["repair_count"] == 1 and it["defect"] is False
    assert station(state(client), "ST09")["in_buf"]["shell"] == 1

    # 结案后不能再送检
    again = client.post(
        f"{API}/supervisor/revive",
        json={"serial_no": serial, "mode": "qa", "from_station": "ST02",
              "operator_id": "W01", "sim_sec": 4},
    )
    assert again.status_code == 409


def test_qa_scrap_labor_no_deduction(client):
    """labor=隐蔽来料损坏、工人已付出劳动 → 不扣工资、不生成申诉单。"""
    # 先落一条基线扣款（点检），证明 labor 不会新增 deductions
    base = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST02", "item_type": "shell_raw", "delta": -1,
              "report": "基线点检", "sim_sec": 0},
    )
    assert base.status_code == 200, base.text
    serial = make_qa_defect(client, 0)
    before = state(client)["stats"]["deductions"]
    assert before  # 非空基线

    r = client.post(
        f"{API}/qa/resolve",
        json={"serial_no": serial, "result": "scrapped", "fault_type": "labor",
              "sim_sec": 2},
    )
    assert r.status_code == 200, r.text
    res = r.json()
    assert res["enable"] == 0 and res["to_station"] is None
    assert res["accountable_worker_id"] == "W12"  # tainted_by 最后一位经手人
    alert = [a for a in res["alerts"] if a["code"] == "DEFECT"][0]
    assert alert["level"] == "warn" and alert["serial_no"] == serial
    assert "labor" in alert["msg"] and "不扣" in alert["msg"]
    assert "供应商索赔" in alert["msg"] and "芙兰朵露" in alert["msg"]
    assert state(client)["stats"]["deductions"] == before
    assert client.app.state.db.audits("appeal") == []
    it = detail(client, serial)
    assert it["state"] == "scrapped" and it["enable"] == 0


def test_qa_scrap_skill_deducts_and_appeals(client):
    """skill=技术/分心疏忽致损 → 扣 100 元并生成申诉单。"""
    serial = make_qa_defect(client, 0)
    before = state(client)["stats"]["deductions"]

    r = client.post(
        f"{API}/qa/resolve",
        json={"serial_no": serial, "result": "scrapped", "fault_type": "skill",
              "sim_sec": 1},
    )
    assert r.status_code == 200, r.text
    res = r.json()
    assert res["accountable_worker_id"] == "W12"
    alert = [a for a in res["alerts"] if a["code"] == "DEFECT"][0]
    assert "skill" in alert["msg"] and "100" in alert["msg"]
    assert "申诉" in alert["msg"] and "芙兰朵露" in alert["msg"]

    after = state(client)["stats"]["deductions"]
    assert len(after) == len(before) + 1
    assert after[0] == {
        "worker_id": "W12", "amount_yuan": 100.0,
        "reason": "qa_scrap_skill", "sim_sec": 1,
    }
    appeals = client.app.state.db.audits("appeal")
    assert len(appeals) == 1
    assert appeals[0]["payload"]["fault_type"] == "skill"
    assert appeals[0]["payload"]["status"] == "pending"
    assert appeals[0]["payload"]["amount"] == 100.0


def test_qa_scrap_requires_fault_type(client):
    serial = make_qa_defect(client, 0)
    bad = client.post(
        f"{API}/qa/resolve",
        json={"serial_no": serial, "result": "scrapped", "sim_sec": 1},
    )
    assert bad.status_code == 400
    assert error_of(bad)["field"] == "fault_type"


def test_taint_pool_per_type_spreads_then_clears(client):
    feed(client)
    pool = station(state(client), "ST02")["taint"]
    assert pool == [{"item_type": "shell_raw", "workers": ["W01", "W17"]}]

    shell = scan_out(client, "ST02", "W12", "shell", 1)
    assert shell["tainted_by"] == ["W01", "W17", "W12"]
    # 该品类输入缓存归零 → 清空该品类污染池
    assert station(state(client), "ST02")["taint"] == []

    scan_in(client, "ST03", "W19", shell["serial_no"], 2)
    st03 = station(state(client), "ST03")["taint"]
    assert st03 == [{"item_type": "shell", "workers": ["W01", "W17", "W12", "W19"]}]


def test_hse_uncertified_operator(client):
    """HSE 只按上报牌主判无证；借卡代扫不在看板侧判定（上帝视角）。

    C10：外部若硬塞 nfc_id（旧协议残留），必须被忽略——告警仍只认 worker_id。
    """
    feed(client)
    r = scan_out(client, "ST02", "W19", "shell", 1, nfc="W17")
    hse = [a for a in r["alerts"] if a["code"] == "HSE"]
    assert len(hse) == 1
    assert hse[0]["level"] == "warn"
    assert hse[0]["worker_id"] == "W19"
    assert "无证操作" in hse[0]["msg"] and "借卡" not in hse[0]["msg"]
    assert state(client)["stats"]["hse_alert_total"] == 1


def test_state_frame_and_item_trace(client):
    out, _ = feed(client)
    shell = scan_out(client, "ST02", "W12", "shell", 1)
    scan_in(client, "ST03", "W17", shell["serial_no"], 2)

    st = state(client)
    assert st["contract"] == "v1"
    assert st["ok"] is True
    assert st["sim_sec"] == 2 and st["line_active"] is False
    assert st["updated_at_sim_sec"] == 2
    for key in ("stations", "alerts", "stats", "archives"):
        assert key in st
    st02 = station(st, "ST02")
    for key in ("station_id", "name", "kind", "deactivate_on_in", "in_cap",
                "out_cap", "in_buf", "out_buf", "lost", "taint"):
        assert key in st02
    for alert in st["alerts"]:
        assert_alert_keys(alert)
    for key in ("issued_total", "scanned_in_total", "lost_active", "repaired_total",
                "scrapped_total", "phantom_detected_total", "hse_alert_total",
                "piecework", "deductions"):
        assert key in st["stats"]
    assert st["stats"]["issued_total"] == 2
    assert st["stats"]["scanned_in_total"] == 2
    assert {"worker_id": "W01", "qty": 1} in st["stats"]["piecework"]
    assert any(a["serial_no"] == out["serial_no"] for a in st["archives"])

    trace = detail(client, shell["serial_no"])
    assert trace["tainted_by"] == ["W01", "W17", "W12"]
    events = [(h["event"], h["station_id"]) for h in trace["history"]]
    assert ("scan_out", "ST02") in events
    assert ("scan_in", "ST03") in events


def test_workers_endpoint_matches_state_workers_meta(client):
    r = client.get(f"{API}/workers")
    assert r.status_code == 200, r.text
    body = r.json()
    assert set(body) == {"ok", "workers"} and body["ok"] is True
    workers = body["workers"]
    assert len(workers) == 5  # 测试名册 5 人，字段原样
    assert workers["W12"] == {
        "id": "W12", "name": "芙兰朵露", "job": "装配",
        "role": "worker", "avatar": None,
    }
    assert workers["W01"]["role"] == "lead"
    assert state(client)["workers_meta"] == workers


def test_workers_meta_is_pure_hr_without_location_or_live_fields(client):
    workers = client.get(f"{API}/workers").json()["workers"]
    for wid, meta in workers.items():
        assert set(meta) == WORKER_META_KEYS, wid
    blob = json.dumps(
        {"workers": workers, "workers_meta": state(client)["workers_meta"]},
        ensure_ascii=False,
    )
    # 位置 / 实时状态 / 排班资质等一律不得出现
    for token in ('"pos"', '"state"', '"exec"', '"coord"', '"station_id"',
                  '"certified_stations"', '"smoker"', '"in_transit"'):
        assert token not in blob, token


def test_alert_msg_localizes_station_item_and_worker(client):
    r = scan_out(client, "ST02", "W12", "shell", sim_sec=0)
    msg = [a for a in r["alerts"] if a["code"] == "DISHONESTY"][0]["msg"]
    assert "外壳注塑" in msg and "外壳毛坯" in msg and "芙兰朵露" in msg
    for old in ("ST02", "shell_raw", "W12"):
        assert old not in msg

    # 未知 id 不在名册：原样保留，不编造姓名（HSE 无证操作告警）
    r2 = scan_out(client, "ST02", "W99", "shell", sim_sec=1)
    hse = [a for a in r2["alerts"]
           if a["code"] == "HSE" and a["msg"].startswith("无证操作")]
    assert hse and "W99" in hse[0]["msg"] and "外壳注塑" in hse[0]["msg"]


def test_lost_alert_uses_station_name_and_keeps_serial(client):
    clock(client, 0, True)
    serial = scan_out(client, "ST01", "W01", "shell_raw", 0)["serial_no"]
    r = clock(client, 301, True)
    lost = [a for a in r["alerts"]
            if a["code"] == "LOST" and a["serial_no"] == serial]
    assert lost
    assert serial in lost[0]["msg"]  # 工件号必须保留
    assert "香霖堂批发市场" in lost[0]["msg"] and "ST01" not in lost[0]["msg"]


def test_clock_rejects_backward_jump(client):
    clock(client, 1000, True)
    r = client.post(
        f"{API}/clock",
        json={"sim_sec": 500, "sim_time": "08:08:20", "line_active": True},
    )
    assert r.status_code == 400
    err = error_of(r)
    # WP-6：契约 v1.2 主字段改名为 sim_unix（sim_sec 仅兼容别名）
    assert err["code"] == "INVALID_PARAM" and err["field"] == "sim_unix"
    # 允许 ≤5 秒抖动
    assert clock(client, 995, True)["ok"] is True


def test_error_envelope_and_conflicts(client):
    missing = client.get(f"{API}/items/SHELL_99999999")
    assert missing.status_code == 404
    assert error_of(missing)["code"] == "NOT_FOUND"

    bad_serial = client.post(
        f"{API}/scan/in",
        json={"station_id": "ST02", "worker_id": "W17", "serial_no": "not-a-serial",
              "sim_sec": 0},
    )
    assert bad_serial.status_code == 400
    assert error_of(bad_serial)["field"] == "serial_no"

    unknown_serial = client.post(
        f"{API}/scan/in",
        json={"station_id": "ST02", "worker_id": "W17", "serial_no": "PCB_00000001",
              "sim_sec": 0},
    )
    assert unknown_serial.status_code == 404

    bad_mode = client.post(
        f"{API}/supervisor/revive",
        json={"serial_no": "SHELL_00000001", "mode": "zombie", "operator_id": "W01",
              "sim_sec": 0},
    )
    assert bad_mode.status_code == 400
    assert error_of(bad_mode)["field"] == "mode"

    # 未知字段必须忽略（契约 §0.8）
    feed(client)
    r = client.post(
        f"{API}/scan/out",
        json={"station_id": "ST02", "worker_id": "W12", "nfc_id": "W12",
              "item_type": "shell", "sim_sec": 1, "future_field": {"a": 1}},
    )
    assert r.status_code == 200, r.text


def test_origin_and_producer_are_immutable(client):
    """拆机溯源：origin_station_id / producer_worker_id 一经写入不随流动改变。"""
    feed(client)
    made = scan_out(client, "ST02", "W12", "shell", 1)
    serial = made["serial_no"]
    first = detail(client, serial)
    assert first["origin_station_id"] == "ST02"
    assert first["producer_worker_id"] == "W12"

    scan_in(client, "ST03", "W17", serial, 2)
    moved = detail(client, serial)
    assert moved["current_station_id"] == "ST03"
    assert moved["origin_station_id"] == "ST02"
    assert moved["producer_worker_id"] == "W12"


def test_seed_wip_taint_pool_is_prev_shift(client_with_seed):
    """热启动预置缓存的污染池初始化为 __PREV_SHIFT__，归零后被清空。"""
    st = station(state(client_with_seed), "ST02")
    pools = {t["item_type"]: t["workers"] for t in st["taint"]}
    assert pools.get("shell_raw") == ["__PREV_SHIFT__"]
    # 预置的输入缓存数量也在
    assert st["in_buf"].get("shell_raw") == 5


def test_seed_wip_is_idempotent_across_engine_restart(tmp_path):
    """同一 SQLite 文件实例化两次 Engine：WIP 只能预置一次，12 不能变 24。"""
    cfg = FactoryConfig.load()
    db_path = tmp_path / "restart.db"

    db1 = Database(db_path)
    Engine(db1, cfg, seed_wip=True)
    assert db1.ledger_in("ST04", "pcb") == 12
    db1.close()

    db2 = Database(db_path)
    Engine(db2, cfg, seed_wip=True)
    assert db2.ledger_in("ST04", "pcb") == 12
    db2.close()


def test_seed_wip_applies_on_empty_db(tmp_path):
    """全新空库仍按 hot_start.wip 预置一次（并打上幂等标记）。"""
    cfg = FactoryConfig.load()
    db = Database(tmp_path / "empty.db")
    Engine(db, cfg, seed_wip=True)
    assert db.ledger_in("ST04", "pcb") == 12
    assert db.meta_get("wip_seeded") == "1"
    db.close()


def test_seed_wip_skips_legacy_db_already_provisioned(tmp_path):
    """老库（旧版本预置过、无 meta 标记）升级后重启不能再叠加。"""
    cfg = FactoryConfig.load()
    path = tmp_path / "legacy.db"
    legacy = Database(path)
    legacy.ledger_add("ST04", "pcb", din=12)  # 旧版本只留下账本，没有 wip_seeded
    legacy.close()

    db = Database(path)
    Engine(db, cfg, seed_wip=True)
    assert db.ledger_in("ST04", "pcb") == 12
    assert db.meta_get("wip_seeded") == "1"
    db.close()


# ------------------------------------------------- WP-6：sim_unix 单调时钟
def test_clock_accepts_sim_unix_across_midnight(client):
    r1 = client.post(
        f"{API}/clock",
        json={"sim_unix": 86390, "sim_time": "23:59:50", "line_active": True},
    )
    assert r1.status_code == 200, r1.text
    assert r1.json()["sim_unix"] == 86390
    assert r1.json()["sim_date"] == "幻想乡 1年1月1日 23:59:50"

    # 跨零点：86390 → 90000 是单调递增，不再按「当天秒倒流」报 400
    r2 = client.post(
        f"{API}/clock",
        json={"sim_unix": 90000, "sim_time": "01:00:00", "line_active": True},
    )
    assert r2.status_code == 200, r2.text
    assert r2.json()["sim_unix"] == 90000

    st = client.get(f"{API}/kanban/state").json()
    assert st["sim_unix"] == 90000
    assert st["sim_date"] == "幻想乡 1年1月2日 01:00:00"
    # v1 兼容别名仍与 sim_unix 同值
    assert st["sim_sec"] == 90000


def test_clock_prefers_sim_unix_over_sim_sec(client):
    r = client.post(
        f"{API}/clock",
        json={"sim_unix": 73000, "sim_sec": 100, "line_active": True},
    )
    assert r.status_code == 200, r.text
    assert r.json()["sim_unix"] == 73000


def test_clock_requires_sim_unix_or_alias(client):
    r = client.post(f"{API}/clock", json={"line_active": True})
    assert r.status_code == 400
    err = error_of(r)
    assert err["code"] == "INVALID_PARAM" and err["field"] == "sim_unix"


def test_scan_out_accepts_sim_unix(client):
    # C10：只带 4 个真实字段（sim_unix 主字段）
    r = client.post(
        f"{API}/scan/out",
        json={
            "station_id": "ST01",
            "worker_id": "W01",
            "item_type": "shell_raw",
            "sim_unix": 64200,
        },
    )
    assert r.status_code == 200, r.text
    assert SERIAL_RE.match(r.json()["serial_no"])
    assert r.json()["sim_unix"] == 64200


# ------------------------------- C9：确认丢失扣款 + 下游扫中自动冲正补发
def test_confirm_lost_requires_lost_state(client):
    """只有系统判 LOST 的件才能确认丢失；在途 / 已归档一律 409 field=state。"""
    clock(client, 0, True)
    serial = scan_out(client, "ST01", "W01", "shell_raw", 0)["serial_no"]

    in_transit = client.post(
        f"{API}/supervisor/confirm_lost",
        json={"serial_no": serial, "operator_id": "W01",
              "sim_unix": 1, "report": "还没超时"},
    )
    assert in_transit.status_code == 409, in_transit.text
    err = error_of(in_transit)
    assert err["code"] == "CONFLICT" and err["field"] == "state"
    assert detail(client, serial)["state"] == "in_transit"

    # 已扫入归档的件也不能再确认丢失
    scan_in(client, "ST02", "W17", serial, 2)
    archived = client.post(
        f"{API}/supervisor/confirm_lost",
        json={"serial_no": serial, "operator_id": "W01", "sim_unix": 3},
    )
    assert archived.status_code == 409, archived.text
    assert error_of(archived)["field"] == "state"


def test_confirm_lost_deducts_producer_and_keeps_enable(client):
    serial = make_lost_item(client)
    before = state(client)["stats"]["deductions"]
    assert before == []

    res = confirm_lost(client, serial, 400, report="货架/监控复核未找到")
    assert res["ok"] is True
    assert res["serial_no"] == serial
    assert res["state"] == "confirmed_lost"
    assert res["deducted_worker_id"] == "W01"          # 当初扫出库的人
    assert res["deducted_worker_name"] == "星熊勇仪"
    assert res["amount"] == 100.0
    assert res["sim_unix"] == 400

    item = detail(client, serial)
    assert item["state"] == "confirmed_lost"
    assert item["enable"] == 1                          # 保留活跃，等下游扫中冲正
    # 上游 out_buf 按件扣回（scan_out +1 → confirm -1 → 0）
    assert station(state(client), "ST01")["out_buf"].get("shell_raw", 0) == 0

    after = state(client)["stats"]["deductions"]
    assert len(after) == 1
    assert after[0] == {
        "worker_id": "W01", "amount_yuan": 100.0,
        "reason": "lost_confirmed", "sim_sec": 400,
    }

    # 中文 error 告警，物料/工件号/姓名/金额都要有
    alerts = [a for a in state(client)["alerts"]
              if a["code"] == "LOST" and a["serial_no"] == serial]
    confirmed = [a for a in alerts if "确认丢失" in a["msg"]]
    assert confirmed and confirmed[0]["level"] == "error"
    msg = confirmed[0]["msg"]
    assert "外壳毛坯" in msg and serial in msg
    assert "星熊勇仪" in msg and "100" in msg

    history = [h for h in item["history"] if h["event"] == "lost_confirmed"]
    assert len(history) == 1
    assert history[0]["reason"] == "lost_confirmed"
    assert history[0]["worker_id"] == "W01"
    assert history[0]["amount"] == 100.0
    assert history[0]["sim_unix"] == 400


def test_confirmed_lost_scan_in_refunds_and_nets_zero(client):
    """完整链路：出库 → 超时 LOST → 班长确认丢失扣 100 → 下游扫中 → 净扣款 0。"""
    serial = make_lost_item(client)
    confirm_lost(client, serial, 400)
    deducted = state(client)["stats"]["deductions"]
    assert len(deducted) == 1
    assert sum(d["amount_yuan"] for d in deducted) == 100.0

    res = scan_in(client, "ST02", "W17", serial, 500)
    assert res["previous_state"] == "confirmed_lost"
    assert res["refund"] == {"worker_id": "W01", "amount": -100.0}

    # 冲正是历史喜报（REFUND/info），绝不能再发一条未处理的 LOST
    refund_alerts = [a for a in res["alerts"] if a["code"] == "REFUND"]
    assert len(refund_alerts) == 1
    assert refund_alerts[0]["level"] == "info"
    assert f"虚惊一场：{serial} 已在外壳注塑扫入，撤销对星熊勇仪的丢件扣款并补发工资" == (
        refund_alerts[0]["msg"]
    )
    assert [a for a in res["alerts"] if a["code"] == "LOST"] == []

    # 净额归零
    ledger = state(client)["stats"]["deductions"]
    assert sum(d["amount_yuan"] for d in ledger) == 0
    refund = [d for d in ledger if d["reason"] == "deduction_refund"]
    assert refund == [{
        "worker_id": "W01", "amount_yuan": -100.0,
        "reason": "deduction_refund", "sim_sec": 500,
    }]

    # 件按普通 scan/in 正常入库
    item = detail(client, serial)
    assert item["state"] == "archived" and item["enable"] == 0
    assert item["current_station_id"] == "ST02"

    # 追溯两条：扣款 + 补发
    events = {h["event"]: h for h in item["history"]}
    assert events["lost_confirmed"]["amount"] == 100.0
    assert events["lost_confirmed"]["reason"] == "lost_confirmed"
    assert events["lost_confirmed"]["worker_id"] == "W01"
    assert events["lost_confirmed"]["sim_unix"] == 400
    assert events["deduction_refund"]["amount"] == -100.0
    assert events["deduction_refund"]["reason"] == "deduction_refund"
    assert events["deduction_refund"]["worker_id"] == "W01"
    assert events["deduction_refund"]["sim_unix"] == 500


def test_confirmed_lost_refund_emits_refund_not_lost(client, db):
    """冲正只能发 REFUND/info 喜报（落库即 ack），不能发新的未处理 LOST。"""
    serial = make_lost_item(client)
    confirm_lost(client, serial, 400)

    active_lost_before = [
        a for a in state(client)["alerts"]
        if a["code"] == "LOST" and a["serial_no"] == serial
    ]
    assert len(active_lost_before) >= 1  # 超时 + 确认丢失留下的活跃 LOST

    res = scan_in(client, "ST02", "W17", serial, 500)
    assert [a["code"] for a in res["alerts"]] == ["REFUND"]
    alert = res["alerts"][0]
    assert alert["level"] == "info"
    assert "虚惊一场" in alert["msg"] and "补发工资" in alert["msg"]

    # 旧 LOST 已 ack，冲正本身也不进活跃告警：该 serial 无任何未处理告警
    active_after = state(client)["alerts"]
    assert [a for a in active_after if a["serial_no"] == serial] == []
    assert [a for a in active_after if a["code"] == "REFUND"] == []
    row = db.query_one(
        "SELECT level, code, acked FROM alerts WHERE serial_no=? AND code='REFUND'",
        (serial,),
    )
    assert row == {"level": "info", "code": "REFUND", "acked": 1}

    # public_alert 的 9 键结构对 REFUND 一样成立（历史喜报在物件详情里可查）
    refund_rows = [a for a in detail(client, serial)["alerts"] if a["code"] == "REFUND"]
    assert len(refund_rows) == 1
    assert_alert_keys(
        refund_rows[0],
        {
            "level", "code", "serial_no", "station_id", "msg",
            "sim_unix", "sim_date", "item_type", "worker_id",
        },
    )
    assert refund_rows[0]["deficit_qty"] is None
    assert refund_rows[0]["first_negative_sim_unix"] is None
    assert refund_rows[0]["level"] == "info"
    assert refund_rows[0]["serial_no"] == serial

    # 净扣款仍然归零
    ledger = state(client)["stats"]["deductions"]
    assert sum(d["amount_yuan"] for d in ledger) == 0


def test_confirmed_lost_scan_in_does_not_double_deduct_out_buf(client):
    serial = make_lost_item(client)
    confirm_lost(client, serial, 400)
    assert station(state(client), "ST01")["out_buf"].get("shell_raw", 0) == 0

    scan_in(client, "ST02", "W17", serial, 500)
    # 冲正时不再扣上游 dout：仍是 0，不能变成 -1
    assert station(state(client), "ST01")["out_buf"].get("shell_raw", 0) == 0
    assert station(state(client), "ST02")["in_buf"]["shell_raw"] == 1


def test_lost_scan_in_acks_alert_without_deduction(client):
    """未确认丢失的 lost 件被直接扫中：正常入库、消警、不产生任何扣款。"""
    serial = make_lost_item(client)
    assert [a for a in state(client)["alerts"]
            if a["code"] == "LOST" and a["serial_no"] == serial]

    res = scan_in(client, "ST02", "W17", serial, 400)
    assert res["previous_state"] == "lost"
    assert res["refund"] is None and res["alerts"] == []
    assert state(client)["stats"]["deductions"] == []
    assert [a for a in state(client)["alerts"]
            if a["code"] == "LOST" and a["serial_no"] == serial] == []


# ------------------------------------------------- 契约 v1.7 新增：负库存去重
def test_dishonesty_dedupes_first_dip_and_deepening_only(client, db):
    """§7.3：只在首次转负/缺口加深各报 1 条；震荡静默；回正重置 + 自动 ack。

    1 次空气件扣到 -1 → 1 条；50 轮 -1→0→-1 震荡 → 仍 1 条；再扣到 -2 → 2 条；
    回正后再扣到 -1 → 允许第 3 条（新一轮）。
    """
    # 1) 首次转负：shell_raw 0 → -1，发 1 条，deficit_qty=1
    first = scan_out(client, "ST02", "W12", "shell", sim_sec=0)
    assert first["in_buf"]["shell_raw"] == -1
    first_alerts = [a for a in first["alerts"] if a["code"] == "DISHONESTY"]
    assert len(first_alerts) == 1
    assert first_alerts[0]["deficit_qty"] == 1
    assert first_alerts[0]["first_negative_sim_unix"] == 0
    assert db.alert_count("DISHONESTY") == 1

    # 2) 50 轮「扫入 +1 再扫出 -1」在 -1 → 0 → -1 震荡：一次都不许再报
    for i in range(50):
        feed(client, sim_sec=100 + i * 2)
        osc = scan_out(client, "ST02", "W12", "shell", 101 + i * 2)
        assert osc["in_buf"]["shell_raw"] == -1
        assert [a for a in osc["alerts"] if a["code"] == "DISHONESTY"] == []
    assert db.alert_count("DISHONESTY") == 1
    assert len([a for a in state(client)["alerts"]
                if a["code"] == "DISHONESTY"]) == 1

    # 3) 缺口加深 -1 → -2：第 2 条，deficit_qty 递增
    deeper = scan_out(client, "ST02", "W12", "shell", 300)
    assert deeper["in_buf"]["shell_raw"] == -2
    deeper_alerts = [a for a in deeper["alerts"] if a["code"] == "DISHONESTY"]
    assert len(deeper_alerts) == 1
    assert deeper_alerts[0]["deficit_qty"] == 2
    assert db.alert_count("DISHONESTY") == 2

    # 4) 回正（出库后 after>=0）：重置去重状态 + 自动 ack 该站该品类全部活跃 DISHONESTY
    for i in range(3):
        feed(client, sim_sec=310 + i * 2)
    back = scan_out(client, "ST02", "W12", "shell", 320)   # before=1 → after=0
    assert back["in_buf"]["shell_raw"] == 0
    assert [a for a in back["alerts"] if a["code"] == "DISHONESTY"] == []
    assert db.negative_state_get("ST02", "shell_raw") == {
        "min_in_seen": 0, "first_negative_sim_unix": None,
    }
    assert [a for a in state(client)["alerts"] if a["code"] == "DISHONESTY"] == []

    # 5) 新一轮再转负 → 允许第 3 条，deficit_qty 重新从 1 开始
    again = scan_out(client, "ST02", "W12", "shell", 321)
    assert again["in_buf"]["shell_raw"] == -1
    again_alerts = [a for a in again["alerts"] if a["code"] == "DISHONESTY"]
    assert len(again_alerts) == 1
    assert again_alerts[0]["deficit_qty"] == 1
    assert db.alert_count("DISHONESTY") == 3


def test_spot_check_positive_delta_settles_negative_and_acks(client, db):
    """§10：delta=+1 平负账 → 回正、自动 ack DISHONESTY、坐实 1 条 PHANTOM、扣款 1 条。

    负账来源：ST01 出一件 shell_raw（真件）后被 QA 复活误扣原站，账面 -1 并留下
    活跃 DISHONESTY；班长点检 +1 平账时把它一次结清并坐实空气码。
    """
    made = scan_out(client, "ST01", "W01", "shell_raw", 0)
    revive = client.post(
        f"{API}/supervisor/revive",
        json={"serial_no": made["serial_no"], "mode": "qa",
              "from_station": "ST01", "operator_id": "W01", "sim_sec": 1},
    )
    assert revive.status_code == 200, revive.text
    assert revive.json()["in_buf"]["ST01"]["shell_raw"] == -1
    qa_alerts = [a for a in revive.json()["alerts"] if a["code"] == "DISHONESTY"]
    assert len(qa_alerts) == 1
    # §2.1：QA 复活扣减造成的负库存也必须带这两个字段（正整数 + 本轮首次转负时刻）
    assert qa_alerts[0]["deficit_qty"] == 1
    assert qa_alerts[0]["first_negative_sim_unix"] == 1
    active = [a for a in state(client)["alerts"] if a["code"] == "DISHONESTY"]
    assert len(active) == 1
    assert active[0]["station_id"] == "ST01" and active[0]["item_type"] == "shell_raw"
    deductions_before = state(client)["stats"]["deductions"]

    body = client.post(
        f"{API}/supervisor/spot_check",
        json={"station_id": "ST01", "item_type": "shell_raw", "delta": 1,
              "report": "ST01 壳毛坯账面 -1，查为空气码，班长平账", "sim_sec": 3},
    )
    assert body.status_code == 200, body.text
    res = body.json()
    assert res["delta"] == 1
    assert res["in_buf"] == {"shell_raw": 0}            # 平负账后回到 0
    assert res["phantom_detected"] is True
    phantom_alerts = [a for a in res["alerts"] if a["code"] == "PHANTOM"]
    assert len(phantom_alerts) == 1
    assert phantom_alerts[0]["serial_no"] == made["serial_no"]   # 最老的未解释件

    # 该 DISHONESTY 已被自动 ack（state 只列活跃，直接查库确认）
    row = db.query_one(
        "SELECT acked FROM alerts WHERE code='DISHONESTY' AND station_id='ST01' "
        "AND item_type='shell_raw'"
    )
    assert row == {"acked": 1}
    # 扣款流水 +1（reason=spot_check）
    deductions = state(client)["stats"]["deductions"]
    assert len(deductions) == len(deductions_before) + 1
    assert deductions[0]["reason"] == "spot_check"
    assert deductions[0]["worker_id"] == "W01"
    # 去重状态重置（下一轮从 0 重新开始）
    assert db.negative_state_get("ST01", "shell_raw") == {
        "min_in_seen": 0, "first_negative_sim_unix": None,
    }
