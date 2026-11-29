#!/usr/bin/env bash
# Factocity 整班回归（7 项硬指标）
#
# 用法：
#   ./scripts/regress.sh              # 默认离线整班（不依赖后端）
#   ./scripts/regress.sh --online     # 额外跑看板对账（隔离后端，不碰 :8000）
#   ./scripts/regress.sh --skip-build # 跳过 gradle installDist（复用现有产物）
#   ./scripts/regress.sh --seed N     # 换随机种子（默认 20261127）
#
# 产物：
#   .run/regress-<时间戳>.log          完整原始输出
#   .run/regress-<时间戳>/{offline,online,degrade}/  每次跑班的 runs/*.jsonl
#   docs/AI/验收_整班回归.md            追加一节结果摘要
#
# 退出码：0=全 PASS（SKIP 不算 FAIL），1=有 FAIL。
set -euo pipefail
source "$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)/lib/common.sh"

# ---------------------------------------------------------------- 阈值 / 基线
BASELINE_PRODUCED="${BASELINE_PRODUCED:-455}"   # 2026-11-29 首测基线，seed=20261127
SEED="${SEED:-20261127}"
PRODUCED_MIN=400
WIP_MAX=120
RHYTHM_TOL_PCT=15
UNATTENDED_MAX=40
ONLINE_ISSUED_SYNC_PCT=5
ONLINE_HSE_MAX=40
LABEL_WAIT_MIN=1
LABEL_WAIT_MAX=20
SHIFT_UNTIL="17:31"
DEGRADE_UNTIL="08:35"        # 开班后 40 分钟
DEGRADE_URL="http://127.0.0.1:9"
ONLINE_ALT_PORT="${ONLINE_ALT_PORT:-8010}"
ONLINE_PORT=""

GRADLE="${GRADLE:-$HOME/.local/opt/gradle-8.10.2/bin/gradle}"
SIM_DIR="$ROOT/simulator"
SIM_BIN="$SIM_DIR/build/install/kappa-sim/bin/kappa-sim"
REPORT="$ROOT/docs/AI/验收_整班回归.md"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/temurin-21-jdk-amd64}"

ONLINE=0
SKIP_BUILD=0
ORIG_ARGS="$*"
while (( $# )); do
  case "$1" in
    --online) ONLINE=1 ;;
    --skip-build) SKIP_BUILD=1 ;;
    --seed) shift; SEED="${1:?--seed 需要参数}" ;;
    -h|--help) sed -n '2,17p' "$0"; exit 0 ;;
    *) die "未知参数：$1" ;;
  esac
  shift
done

ensure_dirs
STAMP="$(now_stamp)"
LOG="$RUN_DIR/regress-$STAMP.log"
WORK="$RUN_DIR/regress-$STAMP"
mkdir -p "$WORK" "$LOG_DIR"
exec > >(tee -a "$LOG") 2>&1

MODE="$([ "$ONLINE" -eq 1 ] && echo online || echo offline)"
say "=============================================================="
say " Factocity 整班回归   $(date '+%F %T %Z')"
say " 模式=$MODE  seed=$SEED  基线 produced=$BASELINE_PRODUCED  日志=.run/regress-$STAMP.log"
say "=============================================================="

# ---------------------------------------------------------------- 结果容器
declare -A M_RESULT M_DETAIL
OVERALL="PASS"
metric() { # metric <idx> <PASS|FAIL|SKIP> <name> <detail>
  M_RESULT["$1"]="$2"; M_DETAIL["$1"]="$4"
}

# ---------------------------------------------------------------- 跑班
LAST_DIR=""; LAST_JSONL=""; LAST_PRODUCED=0; LAST_WIP=0; LAST_LABEL_WAITS=0; LAST_WALL=""
run_shift() { # run_shift <dir> <until> [额外参数...]
  local dir=$1 until=$2; shift 2
  LAST_DIR="$dir"; LAST_JSONL=""; LAST_PRODUCED=-1; LAST_WIP=-1; LAST_LABEL_WAITS=-1
  mkdir -p "$dir"
  : >"$dir/stdout.log"
  local t0=$SECONDS
  if ! ( cd "$dir" && "$SIM_BIN" --headless --until "$until" --seed "$SEED" \
           --config "$ROOT/config" "$@" >>stdout.log 2>&1 ); then
    LAST_WALL=$((SECONDS - t0))
    err "模拟器跑班失败：$dir（见 $dir/stdout.log）"
    tail_log "$dir/stdout.log" 40
    return 1
  fi
  LAST_WALL=$((SECONDS - t0))
  local rel; rel=$(sed -n 's/^jsonl=//p' "$dir/stdout.log" | tail -1)
  [[ -n $rel && -f "$dir/$rel" ]] || { err "没找到 JSONL（$dir/stdout.log）"; tail_log "$dir/stdout.log" 40; return 1; }
  LAST_JSONL="$dir/$rel"
  LAST_PRODUCED=$(grep -oE 'produced=[0-9]+' "$dir/stdout.log" | tail -1 | cut -d= -f2)
  LAST_WIP=$(grep -oE '(^| )wip=[0-9]+' "$dir/stdout.log" | tail -1 | tr -d ' ' | cut -d= -f2)
  LAST_LABEL_WAITS=$(grep -oE 'label_waits=[0-9]+' "$dir/stdout.log" | tail -1 | cut -d= -f2)
  LAST_PRODUCED=${LAST_PRODUCED:--1}; LAST_WIP=${LAST_WIP:--1}; LAST_LABEL_WAITS=${LAST_LABEL_WAITS:--1}
  ok "跑班完成 wall=${LAST_WALL}s produced=$LAST_PRODUCED wip=$LAST_WIP label_waits=$LAST_LABEL_WAITS"
  say "     JSONL: ${LAST_JSONL#"$ROOT"/}"
}

load_metrics() { # load_metrics <jsonl> <envfile>
  python3 "$ROOT/scripts/lib/jsonl_metrics.py" "$1" > "$2" || return 1
  # shellcheck disable=SC1090
  source "$2"
}

# ---------------------------------------------------------------- 7 编译
say ""
say "---- [7/7] 编译 gradle installDist ----"
BUILD_RESULT="FAIL"; BUILD_DETAIL=""
if (( SKIP_BUILD )); then
  BUILD_RESULT="SKIP"; BUILD_DETAIL="--skip-build，复用现有产物"
elif [[ ! -x $GRADLE ]]; then
  BUILD_DETAIL="找不到 gradle：$GRADLE"
elif ! ( cd "$SIM_DIR" && timeout 900 "$GRADLE" --no-daemon -q installDist ); then
  BUILD_DETAIL="gradle installDist 退出码非 0"
else
  BUILD_RESULT="PASS"; BUILD_DETAIL="gradle installDist exit 0"
fi
if [[ $BUILD_RESULT == PASS ]]; then ok "编译通过"; elif [[ $BUILD_RESULT == SKIP ]]; then warn "编译跳过：$BUILD_DETAIL"; else warn "编译失败：$BUILD_DETAIL"; fi
metric 7 "$BUILD_RESULT" "编译" "$BUILD_DETAIL"

# ---------------------------------------------------------------- 1-4 离线整班
say ""
say "---- [1-4/7] 离线整班 08:00–17:30 ----"
SHIFT_OK=0
if [[ ! -x $SIM_BIN ]]; then
  for i in 1 2 3 4; do metric "$i" SKIP "$([ $i -eq 1 ] && echo 不死锁 || ([ $i -eq 2 ] && echo 产出节奏 || ([ $i -eq 3 ] && echo 离岗不失控 || echo 混乱事件齐全)))" "模拟器产物不存在（先编译）"; done
  warn "模拟器产物不存在，1-4 标记 SKIP"
else
  if run_shift "$WORK/offline" "$SHIFT_UNTIL"; then
    SHIFT_OK=1
    P=$LAST_PRODUCED; W=$LAST_WIP

    if (( P >= PRODUCED_MIN && W <= WIP_MAX )); then
      metric 1 PASS "不死锁" "实测 produced=$P wip=$W / 阈值 produced>=$PRODUCED_MIN 且 wip<=$WIP_MAX"
    else
      metric 1 FAIL "不死锁" "实测 produced=$P wip=$W / 阈值 produced>=$PRODUCED_MIN 且 wip<=$WIP_MAX"
    fi

    DEV=$(awk -v p="$P" -v b="$BASELINE_PRODUCED" 'BEGIN{d=p-b; if(d<0)d=-d; printf "%.1f", (b>0? d*100/b : 999)}')
    if awk -v d="$DEV" -v tol="$RHYTHM_TOL_PCT" 'BEGIN{exit !(d <= tol)}'; then
      metric 2 PASS "产出节奏" "实测 produced=$P 基线=$BASELINE_PRODUCED 偏差=${DEV}% / 阈值 <=${RHYTHM_TOL_PCT}%"
    else
      metric 2 FAIL "产出节奏" "实测 produced=$P 基线=$BASELINE_PRODUCED 偏差=${DEV}% / 阈值 <=${RHYTHM_TOL_PCT}%"
    fi

    if load_metrics "$LAST_JSONL" "$WORK/offline/metrics.env"; then
      if (( m_unattended_single <= UNATTENDED_MAX )); then
        metric 3 PASS "离岗不失控" "实测 单点无人值守=$m_unattended_single / 阈值 <=$UNATTENDED_MAX（原始 $m_unattended_total，其中集体离岗 $m_unattended_collective 条已剔除）"
      else
        metric 3 FAIL "离岗不失控" "实测 单点无人值守=$m_unattended_single / 阈值 <=$UNATTENDED_MAX（原始 $m_unattended_total，其中集体离岗 $m_unattended_collective 条已剔除）"
      fi
      chaos=(batch_scan_start part_dropped skip_scan_in phantom_scan borrow_card defect_found repair_done)
      chaos_detail=""; chaos_missing=""
      for t in "${chaos[@]}"; do
        varname="m_$t"; v=${!varname}
        chaos_detail+="$t=$v "
        (( v >= 1 )) || chaos_missing+="$t "
      done
      if [[ -z $chaos_missing ]]; then
        metric 4 PASS "混乱事件齐全" "实测 $chaos_detail/ 阈值 每类>=1"
      else
        metric 4 FAIL "混乱事件齐全" "实测 $chaos_detail/ 阈值 每类>=1；缺失：$chaos_missing"
      fi
    else
      metric 3 FAIL "离岗不失控" "JSONL 解析失败：${LAST_JSONL#"$ROOT"/}"
      metric 4 FAIL "混乱事件齐全" "JSONL 解析失败：${LAST_JSONL#"$ROOT"/}"
    fi
  else
    for i in 1 2 3 4; do
      n="不死锁"; (( i == 2 )) && n="产出节奏"; (( i == 3 )) && n="离岗不失控"; (( i == 4 )) && n="混乱事件齐全"
      metric "$i" FAIL "$n" "整班跑失败，见 ${WORK#"$ROOT"/}/offline/stdout.log"
    done
  fi
fi

# ---------------------------------------------------------------- 5 看板对账（--online）
say ""
say "---- [5/7] 看板对账 $([ "$ONLINE" -eq 1 ] && echo '（online）' || echo '（跳过）') ----"
ONLINE_BACKEND_PID=""
cleanup_online() {
  if [[ -n ${ONLINE_BACKEND_PID:-} ]]; then
    stop_own regress-backend "app:app --host 127.0.0.1 --port ${ONLINE_PORT:-0}" >/dev/null 2>&1 || true
    ONLINE_BACKEND_PID=""
  fi
}
trap cleanup_online EXIT

if (( ! ONLINE )); then
  metric 5 SKIP "看板对账" "离线模式未接后端（加 --online 启用）"
else
  BACKUP="/tmp/factocity-kanban-backup-$STAMP"
  if [[ -f "$ROOT/backend/kanban.db" ]]; then
    mkdir -p "$BACKUP"
    cp -a "$ROOT/backend/kanban.db" "$BACKUP/" 2>/dev/null || true
    cp -a "$ROOT/backend/kanban.db-wal" "$BACKUP/" 2>/dev/null || true
    cp -a "$ROOT/backend/kanban.db-shm" "$BACKUP/" 2>/dev/null || true
    say "   已把 backend/kanban.db 快照到 $BACKUP（不换库，隔离后端用自己的 DB）"
  fi
  PORT="$ONLINE_ALT_PORT"
  if ! port_open 8000; then PORT=8000; fi
  ONLINE_PORT="$PORT"
  if port_open "$PORT"; then
    metric 5 FAIL "看板对账" "端口 $PORT 已被占用，无法启动隔离后端"
  else
    DB="$WORK/online/kanban.db"; mkdir -p "$WORK/online"
    ( cd "$ROOT/backend" && PORT="$PORT" KANBAN_DB="$DB" KANBAN_ALLOW_CLOCK_RESET=1 KANBAN_SEED_WIP=1 \
        start_bg regress-backend "$WORK/online/backend.log" .venv/bin/uvicorn app:app --host 127.0.0.1 --port "$PORT" ) \
      || true
    ONLINE_BACKEND_PID=$(read_pid regress-backend 2>/dev/null || true)
    if wait_http "regress-backend" "http://127.0.0.1:$PORT/api/v1/health" 40 "$WORK/online/backend.log"; then
      say "   隔离后端就绪 :$PORT（DB=.run/regress-$STAMP/online/kanban.db）"
      if run_shift "$WORK/online/shift" "$SHIFT_UNTIL" --kanban-url "http://127.0.0.1:$PORT"; then
        STATE="$WORK/online/state.json"
        curl -fsS -m 10 "http://127.0.0.1:$PORT/api/v1/kanban/state" -o "$STATE" || true
        read -r ISSUED SCANNED HSE < <(python3 - "$STATE" <<'PY'
import json,sys
try:
    d=json.load(open(sys.argv[1]))
    s=d.get("stats") or {}
    print(int(s.get("issued_total") or 0), int(s.get("scanned_in_total") or 0), int(s.get("hse_alert_total") or 0))
except Exception:
    print(0,0,0)
PY
)
        DIFF=$(( ISSUED > SCANNED ? ISSUED - SCANNED : SCANNED - ISSUED ))
        if (( ISSUED > 0 )) && awk -v d="$DIFF" -v i="$ISSUED" -v tol="$ONLINE_ISSUED_SYNC_PCT" 'BEGIN{exit !(d <= i*tol/100)}' && (( HSE <= ONLINE_HSE_MAX )); then
          metric 5 PASS "看板对账" "实测 issued=$ISSUED scanned_in=$SCANNED 绝对差=$DIFF hse=$HSE / 阈值 issued>0、|差|<=issued*${ONLINE_ISSUED_SYNC_PCT}%、hse<=$ONLINE_HSE_MAX"
        else
          metric 5 FAIL "看板对账" "实测 issued=$ISSUED scanned_in=$SCANNED 绝对差=$DIFF hse=$HSE / 阈值 issued>0、|差|<=issued*${ONLINE_ISSUED_SYNC_PCT}%、hse<=$ONLINE_HSE_MAX"
        fi
      else
        metric 5 FAIL "看板对账" "联机整班跑失败，见 ${WORK#"$ROOT"/}/online/shift/stdout.log"
      fi
    else
      metric 5 FAIL "看板对账" "隔离后端 :$PORT 未就绪"
    fi
    cleanup_online
  fi
fi

# ---------------------------------------------------------------- 6 断网降级
say ""
say "---- [6/7] 断网降级（$DEGRADE_URL，开班后 40 分钟）----"
if [[ ! -x $SIM_BIN ]]; then
  metric 6 SKIP "断网降级" "模拟器产物不存在（先编译）"
elif run_shift "$WORK/degrade" "$DEGRADE_UNTIL" --kanban-url "$DEGRADE_URL"; then
  LW=$LAST_LABEL_WAITS
  OFF=0
  if load_metrics "$LAST_JSONL" "$WORK/degrade/metrics.env"; then OFF=$m_offline_serials; fi
  if (( LW >= LABEL_WAIT_MIN && LW <= LABEL_WAIT_MAX && OFF >= 1 )); then
    metric 6 PASS "断网降级" "实测 label_waits=$LW OFFLINE_件数=$OFF / 阈值 $LABEL_WAIT_MIN<=label_waits<=$LABEL_WAIT_MAX 且出现 OFFLINE_ 序列号"
  else
    metric 6 FAIL "断网降级" "实测 label_waits=$LW OFFLINE_件数=$OFF / 阈值 $LABEL_WAIT_MIN<=label_waits<=$LABEL_WAIT_MAX 且出现 OFFLINE_ 序列号"
  fi
else
  metric 6 FAIL "断网降级" "降级跑班失败，见 ${WORK#"$ROOT"/}/degrade/stdout.log"
fi

# ---------------------------------------------------------------- 汇总
NAMES=([1]=不死锁 [2]=产出节奏 [3]=离岗不失控 [4]=混乱事件齐全 [5]=看板对账 [6]=断网降级 [7]=编译)
say ""
say "================ 整班回归结果（$MODE）================"
for i in 1 2 3 4 5 6 7; do
  r=${M_RESULT[$i]:-FAIL}; n=${NAMES[$i]}; d=${M_DETAIL[$i]:-未执行}
  case "$r" in
    PASS) say "[PASS] $n  $d" ;;
    SKIP) say "[SKIP] $n  $d" ;;
    *)    say "[FAIL] $n  $d" ;;
  esac
  [[ $r == FAIL ]] && OVERALL="FAIL"
done
say "RESULT: $OVERALL"
say "日志：${LOG#"$ROOT"/}"
say "报告：docs/AI/验收_整班回归.md"

# ---------------------------------------------------------------- 追加报告
append_report() {
  local rows="" i
  for i in 1 2 3 4 5 6 7; do
    rows+="| $i | ${NAMES[$i]} | ${M_DETAIL[$i]} | ${M_RESULT[$i]} |"$'\n'
  done
  {
    echo ""
    echo "## $STAMP · 整班回归（$MODE）"
    echo ""
    echo "- 时间：$(date '+%F %T %Z')"
    echo "- 命令：\`./scripts/regress.sh${ORIG_ARGS:+ $ORIG_ARGS}\`"
    echo "- seed：$SEED；基线 produced=$BASELINE_PRODUCED；耗时：${SECONDS}s"
    echo "- 结论：**RESULT: $OVERALL**"
    echo "- 原始日志：\`.run/regress-$STAMP.log\`"
    echo ""
    echo "| # | 指标 | 实测 / 阈值 | 结论 |"
    echo "| --- | --- | --- | --- |"
    printf '%s' "$rows"
  } >> "$REPORT"
}
if [[ -f $REPORT ]]; then
  append_report
  ok "结果已追加到 docs/AI/验收_整班回归.md"
else
  warn "报告模板不存在，跳过追加：$REPORT"
fi

[[ $OVERALL == PASS ]]
