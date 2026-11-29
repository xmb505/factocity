#!/usr/bin/env python3
"""从 kappa-sim 的 JSONL 里抽回归指标，输出可直接 source 的 key=value。

只依赖标准库。用法：
    python3 scripts/lib/jsonl_metrics.py <runs/xxx.jsonl>

口径：
  - unattended_total       station_unattended 事件总数
  - unattended_collective  同一 tick 内 >=3 个工站同时无人值守（开机前/早会/午休/下班等集体离岗）
  - unattended_single      其余「单点离岗」，指标 3 用这个（离岗不失控）
  - offline_serials        scan_out 事件里 serial 以 OFFLINE_ 开头的件数（熔断降级证据）
"""
import json
import sys
from collections import Counter, defaultdict


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: jsonl_metrics.py <file.jsonl>", file=sys.stderr)
        return 2
    path = sys.argv[1]

    types = Counter()
    unatt_by_tick = defaultdict(int)
    offline_serials = 0
    last_stats = {}
    last_time = ""
    events = 0

    with open(path, "r", encoding="utf-8") as fh:
        for line in fh:
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except json.JSONDecodeError:
                continue
            kind = obj.get("kind")
            if kind == "keyframe":
                snap = obj.get("snapshot") or {}
                if isinstance(snap.get("stats"), dict):
                    last_stats = snap["stats"]
                last_time = str(snap.get("sim_time") or last_time)
                continue
            if kind != "event":
                continue
            events += 1
            etype = obj.get("type") or "?"
            types[etype] += 1
            if etype == "station_unattended":
                unatt_by_tick[obj.get("tick", -1)] += 1
            if etype == "scan_out":
                sn = obj.get("serial") or ""
                if isinstance(sn, str) and sn.startswith("OFFLINE_"):
                    offline_serials += 1

    total = sum(unatt_by_tick.values())
    collective = sum(n for n in unatt_by_tick.values() if n >= 3)
    single = total - collective

    out = {
        "m_events_total": events,
        "m_unattended_total": total,
        "m_unattended_collective": collective,
        "m_unattended_single": single,
        "m_offline_serials": offline_serials,
        "m_last_produced": last_stats.get("produced", -1),
        "m_last_wip": last_stats.get("wip", -1),
        "m_last_time": last_time,
    }
    for t in (
        "batch_scan_start",
        "part_dropped",
        "skip_scan_in",
        "phantom_scan",
        "borrow_card",
        "defect_found",
        "repair_done",
        "kanban_waiting",
    ):
        out[f"m_{t}"] = types.get(t, 0)

    for k, v in out.items():
        print(f"{k}={v}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
