#!/usr/bin/env bash
# Factocity 一键起停：看板后端 :8000 → 模拟器 :8787 → 物理白布 :5173 → 物流看板 :5174
#
# 用法：
#   ./scripts/dev_all.sh start [--offline] [--no-frontend]
#   ./scripts/dev_all.sh stop
#   ./scripts/dev_all.sh status
#   ./scripts/dev_all.sh restart [--offline] [--no-frontend]
#
# 约定：
#   - 已在运行且健康的服务直接复用，日志里标 [reuse]；复用进程不写 pid 文件。
#   - stop 只停本脚本自己起的进程（.run/<name>.pid），绝不 pkill/按名字杀。
#   - 端口可用环境变量覆盖：BACKEND_PORT / SIM_PORT / FRONTEND_PORT（默认 8000/8787/5173）。
#   - 默认 KANBAN_FRESH_DB=0：restart/stop+start 保留看板库与模拟器时钟（C12），时间续跑、账不清零。
#   - KANBAN_FRESH_DB=1 才清库：自起后端前把旧库归档到 /tmp，并给模拟器加 --reset-clock 同时归档 sim_unix.txt，
#     保证「新库配 Day1 07:55」严格同起点（清库要显式要，避免“重启=清库”的误会）。
set -euo pipefail
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

BACKEND_PORT="${BACKEND_PORT:-8000}"
SIM_PORT="${SIM_PORT:-8787}"
FRONTEND_PORT="${FRONTEND_PORT:-5173}"
KANBAN_PORT="${KANBAN_PORT:-5174}"
# 1=启动前归档旧库（默认）；0=续用旧库
# 默认保留（0）；要清库请显式 KANBAN_FRESH_DB=1
KANBAN_FRESH_DB="${KANBAN_FRESH_DB:-0}"
KANBAN_DB_PATH="${KANBAN_DB:-$ROOT/backend/kanban.db}"
SIM_BIN="$ROOT/simulator/build/install/kappa-sim/bin/kappa-sim"
JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/temurin-21-jdk-amd64}"
export JAVA_HOME

ACTION="${1:-}"
[[ -n $ACTION ]] || { sed -n '2,14p' "$0"; exit 2; }
shift || true

OFFLINE=0
FRONTEND=1
KANBAN=1
while (( $# )); do
  case "$1" in
    --offline) OFFLINE=1 ;;
    --no-frontend) FRONTEND=0 ;;
    --no-kanban) KANBAN=0 ;;
    *) die "未知参数：$1" ;;
  esac
  shift
done

marker_backend() { printf 'app:app --host 0.0.0.0 --port %s' "$BACKEND_PORT"; }
marker_sim()     { printf 'MainKt --port %s' "$SIM_PORT"; }
marker_frontend(){ printf 'dev --host 0.0.0.0 --port %s' "$FRONTEND_PORT"; }
marker_kanban(){ printf 'dev --host 0.0.0.0 --port %s' "$KANBAN_PORT"; }

LOG_BACKEND="$LOG_DIR/backend.log"
LOG_SIM="$LOG_DIR/simulator.log"
LOG_FRONTEND="$LOG_DIR/frontend.log"
LOG_KANBAN="$LOG_DIR/kanban.log"

backend_health() { curl -fsS -m 2 "http://127.0.0.1:$BACKEND_PORT/api/v1/health" 2>/dev/null; }
sim_state()     { curl -fsS -m 2 "http://127.0.0.1:$SIM_PORT/state" 2>/dev/null; }

check_backend_health() {
  local body; body=$(backend_health) || return 1
  [[ $body == *'"ok":true'* || $body == *'"ok": true'* ]]
}

check_sim_state() {
  local body; body=$(sim_state) || return 1
  [[ $body == *'"tick"'* ]]
}

# ---------------------------------------------------------------- start

# 只在本脚本自己拉起后端时调用：把上一轮残留的看板库（连同 -wal/-shm）整体挪到 /tmp，
# 防止多轮重跑模拟器后旧 in_buf 滚雪球（ST02 121/8、ST09 458/12 之类）。
# KANBAN_FRESH_DB=0 时完全不碰库；复用外部后端时也不会走到这里。
archive_kanban_db() {
  [[ -e $KANBAN_DB_PATH ]] || return 0
  local stamp dest base n
  stamp="$(now_stamp)"
  dest="/tmp/kanban.db.$stamp"
  base=$dest
  n=1
  while [[ -e $dest || -e $dest-wal || -e $dest-shm ]]; do
    dest="$base.$n"
    n=$((n + 1))
  done
  mv "$KANBAN_DB_PATH" "$dest"
  if [[ -e $KANBAN_DB_PATH-wal ]]; then mv "$KANBAN_DB_PATH-wal" "$dest-wal"; fi
  if [[ -e $KANBAN_DB_PATH-shm ]]; then mv "$KANBAN_DB_PATH-shm" "$dest-shm"; fi
  info "旧库已归档 → $dest（KANBAN_FRESH_DB=0 可保留）"
}

start_one_backend() {
  if check_backend_health; then
    info "backend   [reuse] :$BACKEND_PORT 已有健康看板后端（pid=$(listener_pid "$BACKEND_PORT")），不纳入 stop 管理"
    if [[ $KANBAN_FRESH_DB == 1 ]]; then
      info "外部后端复用：不动库 $KANBAN_DB_PATH（KANBAN_FRESH_DB 只在本脚本自起后端时生效）"
    fi
    return 0
  fi
  if port_open "$BACKEND_PORT"; then
    tail_log "$LOG_BACKEND" 40
    die "backend :$BACKEND_PORT 被占用但不是看板后端（/api/v1/health 不通）"
  fi
  if [[ $KANBAN_FRESH_DB == 1 ]]; then
    archive_kanban_db
  fi
  : >"$LOG_BACKEND"
  info "backend   启动 :$BACKEND_PORT 日志=.run/logs/backend.log"
  ( cd "$ROOT/backend" && PORT="$BACKEND_PORT" start_bg backend "$LOG_BACKEND" ./run.sh ) \
    || { tail_log "$LOG_BACKEND" 40; die "backend 进程启动即退出"; }
  wait_http backend "http://127.0.0.1:$BACKEND_PORT/api/v1/health" 40 "$LOG_BACKEND" \
    || return 1
  ok "backend   :$BACKEND_PORT 就绪 pid=$(read_pid backend)"
}

start_one_sim() {
  local -a args=(--port "$SIM_PORT" --hz 20)
  if (( ! OFFLINE )); then
    args+=(--kanban-url "http://127.0.0.1:$BACKEND_PORT")
  fi
  # C12：清库时时钟必须同起点，否则“新库配旧时间”/“旧库配 Day1”两种错配都会出现
  if [[ $KANBAN_FRESH_DB == 1 ]]; then
    args+=(--reset-clock)
    if [[ -f $ROOT/simulator/sim_unix.txt ]]; then
      local clk_bak="/tmp/sim_unix.txt.$(date +%Y%m%d-%H%M%S)"
      mv "$ROOT/simulator/sim_unix.txt" "$clk_bak" 2>/dev/null && info "模拟器时钟已归档 → $clk_bak（KANBAN_FRESH_DB=1 配 --reset-clock）"
    fi
  fi
  if check_sim_state; then
    info "simulator [reuse] :$SIM_PORT 已有模拟器（pid=$(listener_pid "$SIM_PORT")），不纳入 stop 管理"
    return 0
  fi
  if port_open "$SIM_PORT"; then
    tail_log "$LOG_SIM" 40
    die "simulator :$SIM_PORT 被占用但不是 kappa-sim（/state 不通）"
  fi
  [[ -x $SIM_BIN ]] || die "找不到模拟器产物：$SIM_BIN（先跑 gradle installDist）"
  : >"$LOG_SIM"
  info "simulator 启动 :$SIM_PORT $([ "$OFFLINE" -eq 1 ] && echo '（offline，不接看板）' || echo "（kanban=$BACKEND_PORT）") 日志=.run/logs/simulator.log"
  ( cd "$ROOT/simulator" && start_bg simulator "$LOG_SIM" "$SIM_BIN" "${args[@]}" ) \
    || { tail_log "$LOG_SIM" 40; die "simulator 进程启动即退出"; }
  wait_http simulator "http://127.0.0.1:$SIM_PORT/state" 40 "$LOG_SIM" \
    || return 1
  ok "simulator :$SIM_PORT 就绪 pid=$(read_pid simulator)"
}

start_one_frontend() {
  command -v pnpm >/dev/null 2>&1 || die "找不到 pnpm（前端需要）"
  if port_open "$FRONTEND_PORT"; then
    info "frontend  [reuse] :$FRONTEND_PORT 已有服务（pid=$(listener_pid "$FRONTEND_PORT")），不纳入 stop 管理"
    return 0
  fi
  : >"$LOG_FRONTEND"
  info "frontend  启动 :$FRONTEND_PORT 日志=.run/logs/frontend.log"
  ( cd "$ROOT/sim-ui" && start_bg frontend "$LOG_FRONTEND" pnpm dev --host 0.0.0.0 --port "$FRONTEND_PORT" ) \
    || { tail_log "$LOG_FRONTEND" 40; die "frontend 进程启动即退出"; }
  wait_tcp frontend "$FRONTEND_PORT" 40 "$LOG_FRONTEND" || return 1
  ok "frontend  :$FRONTEND_PORT 就绪 pid=$(read_pid frontend)"
}

start_one_kanban() {
  if [ "$KANBAN" -eq 0 ]; then skip "kanban-ui 已禁用"; return 0; fi
  if port_open "$KANBAN_PORT"; then
    info "kanban-ui [reuse] :$KANBAN_PORT 已有服务（pid=$(listener_pid "$KANBAN_PORT")），不纳入 stop 管理"
    return 0
  fi
  : >"$LOG_KANBAN"
  info "kanban-ui 启动 :$KANBAN_PORT 日志=.run/logs/kanban.log"
  ( cd "$ROOT/kanban-ui" && start_bg kanban "$LOG_KANBAN" pnpm dev --host 0.0.0.0 --port "$KANBAN_PORT" ) \
    || { tail_log "$LOG_KANBAN" 40; die "kanban-ui 进程启动即退出"; }
  wait_tcp kanban-ui "$KANBAN_PORT" 40 "$LOG_KANBAN" || return 1
  ok "kanban-ui :$KANBAN_PORT 就绪 pid=$(read_pid kanban)"
}

start_all() {
  ensure_dirs
  info "start（$([ "$OFFLINE" -eq 1 ] && echo offline || echo "online→:$BACKEND_PORT")，frontend=$([ "$FRONTEND" -eq 1 ] && echo on || echo off)）"
  if ! start_one_backend; then
    stop_own simulator "$(marker_sim)" || true
    exit 1
  fi
  if ! start_one_sim; then
    stop_own backend "$(marker_backend)" || true
    stop_own frontend "$(marker_frontend)" || true
    stop_own kanban "$(marker_kanban)" || true
    exit 1
  fi
  if (( FRONTEND )); then
    if ! start_one_kanban; then
      fail_started
      die "kanban-ui 未能就绪"
    fi
    if ! start_one_frontend; then
      stop_own simulator "$(marker_sim)" || true
      stop_own backend "$(marker_backend)" || true
      exit 1
    fi
  fi
  say ""
  ok "全部就绪：backend=:$BACKEND_PORT simulator=:$SIM_PORT$([ "$KANBAN" -eq 1 ] && echo " kanban=:$KANBAN_PORT")$([ "$FRONTEND" -eq 1 ] && echo " sim=:$FRONTEND_PORT")"
  say ""
  say "  物理世界模拟器（上帝视角）：http://127.0.0.1:$FRONTEND_PORT"
  say "  Factocity 物流看板（盲区对抗）：http://127.0.0.1:$KANBAN_PORT"
  info "停止：./scripts/dev_all.sh stop（只停本次脚本起的进程）"
}

# ---------------------------------------------------------------- stop

stop_all() {
  local rc=0
  stop_own kanban "$(marker_kanban)" || rc=1
  stop_own frontend "$(marker_frontend)" || rc=1
  stop_own simulator "$(marker_sim)" || rc=1
  stop_own backend "$(marker_backend)" || rc=1
  if (( rc == 0 )); then ok "stop 完成"; else warn "stop 有异常，请检查上面的告警"; fi
  return $rc
}

# ---------------------------------------------------------------- status

service_line() { # name port health_fn
  local name=$1 port=$2 health=$3 pid src state
  local rec
  pid=$(listener_pid "$port")
  if [[ -n $pid ]]; then
    rec=$(read_pid "$name" 2>/dev/null || true)
    if [[ -n $rec ]] && { [[ $rec == "$pid" ]] || is_descendant_of "$pid" "$rec"; }; then
      src="own"
    else
      src="external"
    fi
    if "$health" >/dev/null 2>&1; then state="UP"; else state="PORT-OPEN(未就绪)"; fi
  elif pid=$(read_pid "$name" 2>/dev/null); then
    src="own"; state="DOWN(pid 存活但未监听)"
  else
    pid="-"; src="-"; state="DOWN"
  fi
  printf '%-10s %-16s port=%-5s pid=%-8s %s\n' "$name" "$state" "$port" "$pid" "$src"
}

status_all() {
  service_line backend "$BACKEND_PORT" check_backend_health
  service_line simulator "$SIM_PORT" check_sim_state
  service_line kanban "$KANBAN_PORT" true
  service_line frontend "$FRONTEND_PORT" true
  port_open "$BACKEND_PORT" && port_open "$SIM_PORT" && port_open "$FRONTEND_PORT"
}

case "$ACTION" in
  start)   start_all ;;
  stop)    stop_all ;;
  status)  status_all ;;
  restart) stop_all || true; start_all ;;
  *)       die "用法：dev_all.sh {start|stop|status|restart} [--offline] [--no-frontend]" ;;
esac
