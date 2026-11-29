#!/usr/bin/env bash
# Factocity 脚本公共库：路径、日志、端口探测、受管子进程启停
# 被 scripts/dev_all.sh / scripts/regress.sh source，本身不单独执行。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
RUN_DIR="$ROOT/.run"
LOG_DIR="$RUN_DIR/logs"

# 颜色：只在终端里开，重定向到日志时保持纯文本
if [[ -t 1 ]]; then
  C_RED=$'\033[31m'; C_GRN=$'\033[32m'; C_YEL=$'\033[33m'; C_BLU=$'\033[36m'; C_DIM=$'\033[2m'; C_END=$'\033[0m'
else
  C_RED=''; C_GRN=''; C_YEL=''; C_BLU=''; C_DIM=''; C_END=''
fi

now_stamp() { date +%Y%m%d-%H%M%S; }

say()  { printf '%s\n' "$*"; }
info() { printf '%s[dev]%s %s\n' "$C_BLU" "$C_END" "$*"; }
ok()   { printf '%s[ ok]%s %s\n' "$C_GRN" "$C_END" "$*"; }
warn() { printf '%s[warn]%s %s\n' "$C_YEL" "$C_END" "$*" >&2; }
err()  { printf '%s[fail]%s %s\n' "$C_RED" "$C_END" "$*" >&2; }

die() { err "$*"; exit 1; }

require_cmd() {
  local c
  for c in "$@"; do
    command -v "$c" >/dev/null 2>&1 || die "缺少命令：$c"
  done
}

ensure_dirs() { mkdir -p "$RUN_DIR" "$LOG_DIR"; }

port_open() {
  local port=$1
  (exec 3<>"/dev/tcp/127.0.0.1/$port") >/dev/null 2>&1
}

# 监听该端口的进程 pid（只读，用于 status 展示；绝不据此 kill）
listener_pid() {
  local port=$1 pid
  pid=$(ss -lptnH "sport = :$port" 2>/dev/null \
        | sed -n 's/.*pid=\([0-9][0-9]*\).*/\1/p' | head -1 || true)
  printf '%s' "${pid:-}"
}

http_ok() {
  curl -fsS -m 2 -o /dev/null "$1" 2>/dev/null
}

wait_http() { # wait_http <name> <url> <timeout_sec> <logfile>
  local name=$1 url=$2 timeout=$3 logf=$4 waited=0
  while (( waited < timeout * 10 )); do
    if http_ok "$url"; then return 0; fi
    sleep 0.1
    waited=$((waited + 1))
  done
  err "$name 就绪超时（${timeout}s）：$url"
  tail_log "$logf" 40
  return 1
}

wait_tcp() { # wait_tcp <name> <port> <timeout_sec> <logfile>
  local name=$1 port=$2 timeout=$3 logf=$4 waited=0
  while (( waited < timeout * 10 )); do
    if port_open "$port"; then return 0; fi
    sleep 0.1
    waited=$((waited + 1))
  done
  err "$name 就绪超时（${timeout}s）：127.0.0.1:$port"
  tail_log "$logf" 40
  return 1
}

tail_log() {
  local logf=$1 n=${2:-40}
  if [[ -f $logf ]]; then
    say "----- 最后 $n 行日志：$logf -----"
    tail -n "$n" "$logf" || true
    say "----- 日志结束 -----"
  else
    say "（无日志文件：$logf）"
  fi
}

pidfile_for() { printf '%s/%s.pid' "$RUN_DIR" "$1"; }

record_pid() { printf '%s\n' "$2" > "$(pidfile_for "$1")"; }

read_pid() {
  local pf; pf="$(pidfile_for "$1")"
  [[ -f $pf ]] || return 1
  local pid; pid=$(tr -d '[:space:]' < "$pf")
  [[ $pid =~ ^[0-9]+$ ]] || return 1
  printf '%s' "$pid"
}

# setsid 让子进程成为会话/进程组首领：pid == pgid，stop 时可以整组回收
start_bg() { # start_bg <name> <logfile> <cmd...>
  local name=$1 logf=$2; shift 2
  local pid
  setsid nohup "$@" >>"$logf" 2>&1 < /dev/null &
  pid=$!
  record_pid "$name" "$pid"
  sleep 0.3
  if ! kill -0 "$pid" 2>/dev/null; then
    rm -f "$(pidfile_for "$name")"
    return 1
  fi
  START_BG_PID=$pid
}

cmdline_of() { tr '\0' ' ' < "/proc/$1/cmdline" 2>/dev/null || true; }

# listener 可能是 pnpm 的孙进程（vite），按父链判断是否属于本脚本的进程组首领
is_descendant_of() { # is_descendant_of <pid> <ancestor_pid>
  local p=$1 a=$2 i=0 stat rest ppid
  while (( i < 12 )) && [[ -n $p && $p != 0 && $p != 1 ]]; do
    [[ $p == "$a" ]] && return 0
    stat=$(cat "/proc/$p/stat" 2>/dev/null) || return 1
    rest=${stat##*) }
    set -- $rest
    ppid=${2:-0}
    p=$ppid
    i=$((i + 1))
  done
  return 1
}

# 只停本脚本记录的进程：pid 活着 + 命令行含预期标记 + 是进程组首领
stop_own() { # stop_own <name> <marker> ; 返回 0=已停/无需停 1=异常
  local name=$1 marker=$2 pid pgid waited=0
  if ! pid=$(read_pid "$name"); then
    info "$name 不是本脚本启动的（无 pid 文件），跳过"
    return 0
  fi
  if ! kill -0 "$pid" 2>/dev/null; then
    info "$name pid=$pid 已退出，清理 pid 文件"
    rm -f "$(pidfile_for "$name")"
    return 0
  fi
  local cl; cl=$(cmdline_of "$pid")
  if [[ $cl != *"$marker"* ]]; then
    warn "$name pid=$pid 命令行不含标记 '$marker'，为防误杀不动它：$cl"
    rm -f "$(pidfile_for "$name")"
    return 1
  fi
  pgid=$(ps -o pgid= -p "$pid" 2>/dev/null | tr -d '[:space:]' || true)
  if [[ ${pgid:-} == "$pid" ]]; then
    kill -TERM -- "-$pid" 2>/dev/null || true
  else
    kill -TERM "$pid" 2>/dev/null || true
  fi
  while kill -0 "$pid" 2>/dev/null && (( waited < 100 )); do
    sleep 0.1
    waited=$((waited + 1))
  done
  if kill -0 "$pid" 2>/dev/null; then
    warn "$name pid=$pid 未响应 TERM，10s 后强制 KILL 进程组"
    if [[ ${pgid:-} == "$pid" ]]; then kill -KILL -- "-$pid" 2>/dev/null || true; else kill -KILL "$pid" 2>/dev/null || true; fi
    sleep 0.3
  fi
  rm -f "$(pidfile_for "$name")"
  ok "$name 已停止（pid=$pid）"
}

# 供 status/start 判断“这个端口上是不是我们自己的进程”
is_own() {
  local name=$1 pid
  pid=$(read_pid "$name" 2>/dev/null) || return 1
  kill -0 "$pid" 2>/dev/null || return 1
  [[ "$(listener_pid "${2:-}")" == "$pid" ]]
}
