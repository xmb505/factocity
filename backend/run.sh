#!/usr/bin/env bash
# Factocity 物流看板后端启动脚本（默认 8000，PORT 可覆盖）
set -euo pipefail
cd "$(dirname "$0")"
exec .venv/bin/uvicorn app:app --host 0.0.0.0 --port "${PORT:-8000}"
