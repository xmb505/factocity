"""Factocity 物流看板后端 · FastAPI 入口（契约 v1）。

默认监听 8000（``PORT`` 可覆盖）。启动时读取 ``../config/factory.json`` 与
``../config/cast.json``，缺失时降级为内置默认值并打 warning 日志。

启动：
    ./run.sh                      # exec .venv/bin/uvicorn app:app --port ${PORT:-8000}
    .venv/bin/python app.py       # 等价，直接跑
"""

from __future__ import annotations

import asyncio
import json
import logging
import os
import time
from contextlib import asynccontextmanager
from pathlib import Path
from typing import Any, Optional

from fastapi import FastAPI, Request
from fastapi.exceptions import RequestValidationError
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import JSONResponse, StreamingResponse
from pydantic import BaseModel, Field

from db import Database
from engine import CONTRACT, DEFAULT_DB_PATH, Engine, FactoryConfig, KanbanError

logging.basicConfig(
    level=os.environ.get("LOG_LEVEL", "INFO"),
    format="%(asctime)s %(levelname)s [%(name)s] %(message)s",
)
log = logging.getLogger("factocity.app")

API_PREFIX = "/api/v1"


# ---------------------------------------------------------------- 请求模型
# WP-6：所有带时钟的接口统一接受 sim_unix（主字段）；sim_sec 仅作 v1 兼容别名。
# 两者都给时以 sim_unix 为准；都不给 → resolve_sim() 抛 400 INVALID_PARAM。
def resolve_sim(sim_unix: Optional[int], sim_sec: Optional[int]) -> int:
    if sim_unix is not None:
        return int(sim_unix)
    if sim_sec is not None:
        return int(sim_sec)
    raise KanbanError("缺少 sim_unix（sim_sec 兼容别名也未给）", 400, field="sim_unix")


class ClockIn(BaseModel):
    # 看板是真实工厂：只接受外部时钟与在/停线状态。
    # 未知字段（含外部倍速之类）一律忽略：多传不报错、不存、不返回。
    sim_unix: Optional[int] = Field(None, ge=0)
    sim_sec: Optional[int] = Field(None, ge=0)
    sim_time: str = ""
    line_active: bool = False


class ScanOutIn(BaseModel):
    """C10 纯净度铁律：出库只带真实扫码枪终端能读到的 4 个字段。

    ``station_id`` / ``worker_id``（刷上去那张牌的主人，看板唯一可知的操作人）/
    ``item_type`` / ``sim_unix``。

    ``nfc_id``（双身份）、``is_phantom``（自爆空气件）、``defect`` /
    ``defect_cause``（自爆隐蔽次品）都是上帝视角，契约 §7.1 已删除；外部多传
    这些字段按契约 §0.8「未知字段忽略」处理——不报错、不存、不生效。
    """

    station_id: str = Field(..., min_length=1)
    worker_id: str = Field(..., min_length=1)
    item_type: str = Field(..., min_length=1)
    sim_unix: Optional[int] = Field(None, ge=0)
    # 契约 v1 兼容别名：老模拟器仍只发 sim_sec；与 sim_unix 同值时以 sim_unix 为准
    sim_sec: Optional[int] = Field(None, ge=0)


class ScanInIn(BaseModel):
    station_id: str = Field(..., min_length=1)
    worker_id: str = Field(..., min_length=1)
    serial_no: str = Field(..., min_length=1)
    sim_unix: Optional[int] = Field(None, ge=0)
    sim_sec: Optional[int] = Field(None, ge=0)


class ReviveIn(BaseModel):
    serial_no: str = Field(..., min_length=1)
    mode: str
    from_station: Optional[str] = None
    operator_id: str = "W01"
    sim_unix: Optional[int] = Field(None, ge=0)
    sim_sec: Optional[int] = Field(None, ge=0)


class ConfirmLostIn(BaseModel):
    serial_no: str = Field(..., min_length=1)
    # 可选：留空默认班长 W01（与看板「默认 W01 / 允许留空」口径一致）
    operator_id: str = Field("W01", min_length=1)
    report: Optional[str] = None
    sim_unix: Optional[int] = Field(None, ge=0)
    sim_sec: Optional[int] = Field(None, ge=0)


class SpotCheckIn(BaseModel):
    station_id: str = Field(..., min_length=1)
    item_type: str = Field(..., min_length=1)
    # 契约 v1.7 §10.1：非零整数，-1 消死库存 / +1 平负账；0 或缺失 → 400
    delta: int = Field(...)
    accountable_worker_id: Optional[str] = None
    report: str = ""
    operator_id: Optional[str] = None
    sim_unix: Optional[int] = Field(None, ge=0)
    sim_sec: Optional[int] = Field(None, ge=0)


class QaResolveIn(BaseModel):
    serial_no: str = Field(..., min_length=1)
    result: str
    fault_type: Optional[str] = None
    sim_unix: Optional[int] = Field(None, ge=0)
    sim_sec: Optional[int] = Field(None, ge=0)


# ------------------------------------------------------------------- 工厂
def create_app(
    factory_path: Optional[str | Path] = None,
    cast_path: Optional[str | Path] = None,
    db_path: Optional[str | Path] = None,
    seed_wip: Optional[bool] = None,
) -> FastAPI:
    config = FactoryConfig.load(factory_path, cast_path)
    resolved_db = Path(db_path or os.environ.get("KANBAN_DB") or DEFAULT_DB_PATH)
    if seed_wip is None:
        seed_wip = os.environ.get("KANBAN_SEED_WIP", "1") != "0"
    database = Database(resolved_db)
    engine = Engine(database, config, seed_wip=seed_wip)

    log.info(
        "看板后端就绪：工站 %s 个，人物 %s 名，DB=%s，预置输入缓存=%s，契约=%s",
        len(config.stations),
        len(config.people),
        resolved_db,
        seed_wip,
        CONTRACT,
    )

    @asynccontextmanager
    async def lifespan(_: FastAPI):
        yield
        database.close()

    app = FastAPI(
        title="Factocity 物流看板后端",
        version="1.0.0",
        description="河童一厂物流看板 · 无内部时钟（一切时间来自请求 sim_unix，sim_sec 兼容）· 契约 v1",
        lifespan=lifespan,
    )
    app.add_middleware(
        CORSMiddleware,
        allow_origins=["*"],
        allow_methods=["*"],
        allow_headers=["*"],
    )
    app.state.engine = engine
    app.state.db = database
    app.state.config = config

    # ------------------------------------------------------ 统一错误信封
    def error_body(code: str, message: str, field: Optional[str] = None) -> dict:
        body: dict = {"ok": False, "error": {"code": code, "message": message}}
        if field:
            body["error"]["field"] = field
        body["sim_sec"] = engine.sim_sec
        return body

    @app.exception_handler(RequestValidationError)
    async def _validation_error(_: Request, exc: RequestValidationError):
        # 契约 v1：FastAPI 默认的 422 必须统一改写成 400 INVALID_PARAM
        field = None
        try:
            loc = exc.errors()[0].get("loc") or ()
            field = ".".join(str(x) for x in loc[1:]) or None
        except Exception:
            pass
        return JSONResponse(
            status_code=400,
            content={"ok": False, "error": {"code": "INVALID_PARAM",
                     "message": "请求参数非法", "field": field}},
        )

    @app.exception_handler(KanbanError)
    async def _kanban_error(_: Request, exc: KanbanError):
        return JSONResponse(
            status_code=exc.status_code,
            content=error_body(exc.code, exc.message, exc.field),
        )

    @app.exception_handler(Exception)
    async def _unhandled(_: Request, exc: Exception):  # pragma: no cover
        log.exception("未处理异常: %s", exc)
        return JSONResponse(
            status_code=500, content=error_body("INTERNAL", "后端内部错误")
        )

    # ---------------------------------------------------------- 端点
    @app.get("/")
    def root():
        return {
            "ok": True,
            "service": "factocity-kanban",
            "version": "1.0.0",
            "contract": CONTRACT,
            "api": API_PREFIX,
            "endpoints": [
                f"{API_PREFIX}/clock",
                f"{API_PREFIX}/scan/out",
                f"{API_PREFIX}/scan/in",
                f"{API_PREFIX}/supervisor/revive",
                f"{API_PREFIX}/supervisor/confirm_lost",
                f"{API_PREFIX}/supervisor/spot_check",
                f"{API_PREFIX}/qa/resolve",
                f"{API_PREFIX}/kanban/state",
                f"{API_PREFIX}/kanban/stream",
                f"{API_PREFIX}/workers",
                f"{API_PREFIX}/items/{{serial_no}}",
                f"{API_PREFIX}/health",
            ],
        }

    @app.get(f"{API_PREFIX}/health")
    def health():
        return engine.health()

    # 契约 §14.1 的无前缀别名，供 scripts/dev_all.sh 就绪探测
    @app.get("/health")
    def health_alias():
        return engine.health()

    @app.post(f"{API_PREFIX}/clock")
    def clock(body: ClockIn):
        return engine.clock(
            resolve_sim(body.sim_unix, body.sim_sec),
            body.sim_time,
            body.line_active,
        )

    @app.post(f"{API_PREFIX}/scan/out")
    def scan_out(body: ScanOutIn):
        return engine.scan_out(
            body.station_id,
            body.worker_id,
            body.item_type,
            resolve_sim(body.sim_unix, body.sim_sec),
        )

    @app.post(f"{API_PREFIX}/scan/in")
    def scan_in(body: ScanInIn):
        return engine.scan_in(
            body.station_id,
            body.worker_id,
            body.serial_no,
            resolve_sim(body.sim_unix, body.sim_sec),
        )

    @app.post(f"{API_PREFIX}/supervisor/revive")
    def revive(body: ReviveIn):
        return engine.revive(
            body.serial_no,
            body.mode,
            body.operator_id,
            resolve_sim(body.sim_unix, body.sim_sec),
            from_station=body.from_station,
        )

    @app.post(f"{API_PREFIX}/supervisor/confirm_lost")
    def confirm_lost(body: ConfirmLostIn):
        return engine.confirm_lost(
            body.serial_no,
            body.operator_id,
            resolve_sim(body.sim_unix, body.sim_sec),
            report=body.report,
        )

    @app.post(f"{API_PREFIX}/supervisor/spot_check")
    def spot_check(body: SpotCheckIn):
        return engine.spot_check(
            body.station_id,
            body.item_type,
            body.report,
            resolve_sim(body.sim_unix, body.sim_sec),
            delta=body.delta,
            accountable_worker_id=body.accountable_worker_id,
            operator_id=body.operator_id,
        )

    @app.post(f"{API_PREFIX}/qa/resolve")
    def qa_resolve(body: QaResolveIn):
        return engine.qa_resolve(
            body.serial_no,
            body.result,
            body.fault_type,
            resolve_sim(body.sim_unix, body.sim_sec),
        )

    @app.get(f"{API_PREFIX}/kanban/state")
    def kanban_state():
        return engine.state()

    @app.get(f"{API_PREFIX}/workers")
    def workers():
        """纯人事档案，与 /kanban/state 的 workers_meta 同结构。"""
        return {"ok": True, "workers": engine.workers_meta()}

    @app.get(f"{API_PREFIX}/items/{{serial_no}}")
    def item_detail(serial_no: str):
        return engine.item_detail(serial_no)

    @app.get(f"{API_PREFIX}/kanban/stream")
    async def kanban_stream(request: Request):
        """SSE：先发 hello，再在有变化时推送（≤1 帧/秒），空闲 15s 发 keep-alive。"""

        async def event_source():
            yield (
                'event: hello\ndata: '
                + json.dumps(
                    {"server": "factocity-kanban", "contract": CONTRACT},
                    ensure_ascii=False,
                )
                + "\n\n"
            )
            last_version = engine.version
            last_push = 0.0
            last_any = time.monotonic()
            while True:
                if await request.is_disconnected():
                    break
                now = time.monotonic()
                if engine.version != last_version and now - last_push >= 1.0:
                    payload = json.dumps(engine.state(), ensure_ascii=False)
                    last_version = engine.version
                    last_push = now
                    last_any = now
                    yield f"event: state\ndata: {payload}\n\n"
                elif now - last_push >= 2.0:
                    payload = json.dumps(engine.state(), ensure_ascii=False)
                    last_version = engine.version
                    last_push = now
                    last_any = now
                    yield f"event: state\ndata: {payload}\n\n"
                elif now - last_any >= 15.0:
                    last_any = now
                    yield ": keep-alive\n\n"
                await asyncio.sleep(0.25)

        return StreamingResponse(
            event_source(),
            media_type="text/event-stream; charset=utf-8",
            headers={
                "Cache-Control": "no-cache",
                "Connection": "keep-alive",
                "X-Accel-Buffering": "no",
            },
        )

    return app


app = create_app()


if __name__ == "__main__":
    import uvicorn

    port = int(os.environ.get("PORT", "8000"))
    uvicorn.run(app, host="0.0.0.0", port=port, log_level="info")
