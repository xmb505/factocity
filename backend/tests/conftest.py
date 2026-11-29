"""pytest 夹具：每个用例一套临时 DB + 最小工站配置，完全不碰真实 kanban.db。"""

from __future__ import annotations

import json
import sys
from pathlib import Path

import pytest

BACKEND_DIR = Path(__file__).resolve().parents[1]
if str(BACKEND_DIR) not in sys.path:
    sys.path.insert(0, str(BACKEND_DIR))

from fastapi.testclient import TestClient  # noqa: E402

from app import create_app  # noqa: E402

FACTORY = {
    "meta": {"name": "测试厂"},
    "money": {"spot_check_fine": 50, "qa_scrap_fine": 100},
    "stations": [
        {
            "id": "ST01",
            "name": "香霖堂批发市场",
            "kind": "warehouse",
            "in_cap": 99,
            "out_cap": 99,
            "requires": [],
            "produces": ["shell_raw", "pcb"],
            "deactivate_on_in": False,
            "lost_timeout_sec": 300,
        },
        {
            "id": "ST02",
            "name": "外壳注塑",
            "kind": "process",
            "in_cap": 8,
            "out_cap": 8,
            "requires": ["shell_raw"],
            "produces": ["shell"],
            "deactivate_on_in": True,
            "lost_timeout_sec": 300,
        },
        {
            "id": "ST03",
            "name": "总装",
            "kind": "process",
            "in_cap": 6,
            "out_cap": 6,
            "requires": ["shell"],
            "produces": ["router"],
            "deactivate_on_in": False,
            "lost_timeout_sec": 600,
        },
        {
            "id": "ST09",
            "name": "成品仓/OQC",
            "kind": "finished",
            "in_cap": 12,
            "out_cap": 99,
            "requires": ["router"],
            "produces": [],
            "deactivate_on_in": True,
            "lost_timeout_sec": 300,
        },
        {
            "id": "ST10",
            "name": "是非曲直厅",
            "kind": "scrap",
            "in_cap": 4,
            "out_cap": 4,
            "requires": [],
            "produces": [],
            "deactivate_on_in": False,
            "lost_timeout_sec": 300,
        },
    ],
    "hot_start": {"wip": {}},
}

CAST = {
    "meta": {"name": "测试名册"},
    "people": [
        {"id": "W01", "name": "星熊勇仪", "role": "lead", "job": "班组长",
         "certified_stations": ["ST01", "ST09", "ST10"]},
        {"id": "W12", "name": "芙兰朵露", "role": "worker", "job": "装配",
         "certified_stations": ["ST02", "ST03"]},
        {"id": "W17", "name": "橙", "role": "worker", "job": "搬运",
         "certified_stations": ["ST02", "ST03", "ST09"]},
        {"id": "W19", "name": "因幡帝", "role": "worker", "job": "装配（摸鱼）",
         "certified_stations": []},
        {"id": "W22", "name": "藤原妹红", "role": "worker", "job": "返修",
         "certified_stations": ["ST10"]},
    ],
}


@pytest.fixture()
def app(tmp_path):
    factory_path = tmp_path / "factory.json"
    cast_path = tmp_path / "cast.json"
    factory_path.write_text(json.dumps(FACTORY, ensure_ascii=False), encoding="utf-8")
    cast_path.write_text(json.dumps(CAST, ensure_ascii=False), encoding="utf-8")
    return create_app(
        factory_path=factory_path,
        cast_path=cast_path,
        db_path=tmp_path / "kanban.db",
        seed_wip=False,
    )


@pytest.fixture()
def client(app):
    with TestClient(app) as c:
        yield c


@pytest.fixture()
def db(app):
    return app.state.db


@pytest.fixture()
def client_with_seed(tmp_path):
    """热启动预置 WIP 的客户端（污染池应为 __PREV_SHIFT__）。"""
    factory_path = tmp_path / "factory_seed.json"
    cast_path = tmp_path / "cast_seed.json"
    seeded = json.loads(json.dumps(FACTORY))
    seeded["hot_start"]["wip"] = {"shell_raw": 5}
    factory_path.write_text(json.dumps(seeded, ensure_ascii=False), encoding="utf-8")
    cast_path.write_text(json.dumps(CAST, ensure_ascii=False), encoding="utf-8")
    app = create_app(
        factory_path=factory_path,
        cast_path=cast_path,
        db_path=tmp_path / "kanban_seed.db",
        seed_wip=True,
    )
    with TestClient(app) as c:
        yield c
