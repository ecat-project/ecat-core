#!/usr/bin/env bash
# supervisor 的 systemd --user 主机自测：用真 jar 在瞬态单元里验证生产壳语义（U1–U6）。
# 用法: deploy/selftest-supervisor-systemd.sh <ecat-core.jar 绝对路径>
# 场景语义与生产依据见 deploy/README.md「主机自测」一节；
# unit 属性照 deploy/ecat-core.service（RestartSec=2 / TimeoutStopSec=40 为测试缩短值）。
#
# 进程纪律：本机跑着别人的服务——绝不 pkill / killall / 按名字杀。只对两类对象动手：
#   1) 自己起的 systemd --user 瞬态单元（systemctl --user stop / reset-failed）；
#   2) 从单元进程树核实过命令行的具体 PID（动手前打印 PID 与命令行）。
# 采样器是有界自终循环（marker 文件消失即停），不用 kill 收。
set -euo pipefail

# ---------- 入参与环境 ----------

if [ $# -lt 1 ] || [ ! -f "$1" ]; then
  echo "用法: $0 <ecat-core.jar 绝对路径>" >&2
  exit 2
fi
JAR_SRC=$(readlink -f "$1")

export XDG_RUNTIME_DIR="${XDG_RUNTIME_DIR:-/run/user/$(id -u)}"
export DBUS_SESSION_BUS_ADDRESS="${DBUS_SESSION_BUS_ADDRESS:-unix:path=$XDG_RUNTIME_DIR/bus}"

if ! command -v systemd-run >/dev/null 2>&1; then
  echo "缺 systemd-run（需要 Linux + systemd --user）" >&2
  exit 2
fi
JAVA_BIN=$(command -v java) || { echo "缺 java（JDK 8）" >&2; exit 2; }

# supervisor 阈值测试缩短值（生产默认见 SupervisorConfig.defaults()：60s/180s/110s/5s/1s-5s-15s/3 振）。
# backoffMs 保持生产 1s/5s/15s 不缩——U5 的断言对象就是这张表。
# core 侧心跳节拍经 core-java.opts 的 ecat.sidecar.hbIntervalMs=2000 同步缩短（生产 10s），
# 使 hbStaleMs=5000 仍是心跳周期的 2.5 倍余量，U1 不会误判 HUNG。
SUP_JVM_OPTS="-Xmx16m -Xss256k -Dfile.encoding=UTF-8"
SUP_JVM_OPTS="$SUP_JVM_OPTS -Decat.supervisor.hbStaleMs=5000"
SUP_JVM_OPTS="$SUP_JVM_OPTS -Decat.supervisor.bootOkTimeoutMs=60000"
SUP_JVM_OPTS="$SUP_JVM_OPTS -Decat.supervisor.stopTimeoutMs=15000"
SUP_JVM_OPTS="$SUP_JVM_OPTS -Decat.supervisor.killGraceMs=1000"
SUP_JVM_OPTS="$SUP_JVM_OPTS -Decat.supervisor.backoffMs=1000,5000,15000"

UNIT_TAG="ecat-supv-selftest-$$"
ROOT=$(mktemp -d /tmp/ecat-supv-selftest.XXXXXX)
EVID="/tmp/ecat-supv-selftest-logs-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$EVID"
cp "$JAR_SRC" "$ROOT/ecat-core.jar"

FAIL_COUNT=0
UNITS=()
SAMPLER_PID=''
SAMPLER_MARKER="$ROOT/sampler.on"

cleanup() {
  local u
  for u in "${UNITS[@]:-}"; do
    [ -n "$u" ] || continue
    systemctl --user stop "$u" >/dev/null 2>&1 || true
    systemctl --user reset-failed "$u" >/dev/null 2>&1 || true
  done
  # 采样器不 kill：撤 marker 让它自终（有界 ≤120s，通常当拍就停）
  rm -f "$SAMPLER_MARKER" 2>/dev/null || true
  rm -rf "$ROOT" 2>/dev/null || true
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

# ---------- 工具函数 ----------

now_ms() { date +%s%3N; }
elapsed_s() { awk -v a="$1" -v b="$2" 'BEGIN { printf "%.1f", (b - a) / 1000 }'; }

# unit_start <name> <root>：按 deploy/ecat-core.service 的属性起瞬态单元（stdout 追加到 unit.log）
unit_start() {
  local name=$1 root=$2
  systemctl --user reset-failed "$name" >/dev/null 2>&1 || true
  systemd-run --user --unit="$name" \
    -p Type=simple \
    -p WorkingDirectory="$root" \
    -p "Environment=ECAT_CORE_JAVA_OPTS_FILE=$root/core-java.opts" \
    -p Environment=LANG=C.UTF-8 \
    -p KillMode=control-group \
    -p Restart=on-failure \
    -p RestartSec=2 \
    -p 'SuccessExitStatus=143 75' \
    -p RestartForceExitStatus=75 \
    -p TimeoutStopSec=40s \
    -- /bin/sh -c "exec '$JAVA_BIN' $SUP_JVM_OPTS -jar '$root/ecat-core.jar' --supervisor >> '$root/unit.log' 2>&1"
}

# unit_prop <unit> <property>
unit_prop() { systemctl --user show -p "$2" --value "$1" 2>/dev/null; }

# sup_pid <unit>：supervisor java = 单元主 PID
sup_pid() { unit_prop "$1" MainPID; }

# core_pid_of <sup_pid>：core java = supervisor 的子进程中「含 -jar 且不含 --supervisor」者，必须恰一个
core_pid_of() {
  local sup=$1 pid args found=''
  for pid in $(ps -o pid= --ppid "$sup" 2>/dev/null); do
    args=$(ps -o args= -p "$pid" 2>/dev/null) || continue
    case "$args" in
      *--supervisor*) continue ;;
      *"-jar "*)
        found="$pid"
        ;;
    esac
  done
  [ -n "$found" ] && echo "$found"
}

# pid_args <pid>：命令行（核对与留痕用）
pid_args() { ps -o args= -p "$1" 2>/dev/null || echo "(已退出)"; }

# wait_log <file> <offset> <pattern(ERE)> <timeout_s>：只认 offset 之后出现的新行，避免旧行假 PASS
wait_log() {
  local file=$1 off=$2 pat=$3 timeout=$4 seg
  local deadline=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    if [ -f "$file" ]; then
      seg=$(tail -c +"$((off + 1))" "$file" 2>/dev/null || true)
      if grep -qE -- "$pat" <<<"$seg"; then return 0; fi
    fi
    sleep 0.25
  done
  return 1
}

# count_log <file> <offset> <pattern(ERE)>：offset 之后的匹配行数
count_log() {
  local seg
  seg=$(tail -c +"$(( $2 + 1 ))" "$1" 2>/dev/null || true)
  grep -cE -- "$3" <<<"$seg" || true
}

# wait_unit_state <unit> <ActiveState> <timeout_s>
wait_unit_state() {
  local unit=$1 want=$2 timeout=$3
  local deadline=$(( $(date +%s) + timeout ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    [ "$(unit_prop "$unit" ActiveState)" = "$want" ] && return 0
    sleep 0.25
  done
  return 1
}

# sampler_start <outfile>：有界自终采样（0.2s 间隔、≤120s 或 marker 撤销即停），只观察不动手
sampler_start() {
  local out=$1
  : > "$out"
  touch "$SAMPLER_MARKER"
  (
    local end=$(( SECONDS + 120 ))
    local ts
    while [ -f "$SAMPLER_MARKER" ] && [ "$SECONDS" -lt "$end" ]; do
      ts=$(date +%H:%M:%S.%3N)
      # 每进程一行（<ts> <pid> <cmdline>）：pid 锚定行首，时间线断言靠它
      pgrep -af "$ROOT" 2>/dev/null | sed "s/^/$ts /" >> "$out" || true
      sleep 0.2
    done
  ) &
  SAMPLER_PID=$!
  # 就绪门：等第一行落盘再让场景动手（子 shell 调度偶发延迟会掏空时间线证据，U4 实测踩过）；
  # 5s 不就绪返回非零，由调用方记 FAIL，不让断言吃空数据
  local waited=0
  while [ ! -s "$out" ] && [ "$waited" -lt 20 ]; do
    sleep 0.25
    waited=$((waited + 1))
  done
  [ -s "$out" ]
}

sampler_stop() {
  rm -f "$SAMPLER_MARKER" 2>/dev/null || true
  [ -n "$SAMPLER_PID" ] && wait "$SAMPLER_PID" 2>/dev/null || true
  SAMPLER_PID=''
}

# 场景结果簿记：SCEN_CHECKS 存本场景明细行
SCEN_CHECKS=()
SCEN_FAILS=0
scen_begin() { SCEN_CHECKS=(); SCEN_FAILS=0; }

check() { # <描述> <退出码>
  if [ "$2" -eq 0 ]; then
    SCEN_CHECKS+=("  [PASS] $1")
  else
    SCEN_CHECKS+=("  [FAIL] $1")
    SCEN_FAILS=$((SCEN_FAILS + 1))
  fi
}
scen_report() { # <id> <预期> <实测> <t0_ms>
  local id=$1 expect=$2 actual=$3 t0=$4 rc
  local t1; t1=$(now_ms)
  if [ "$SCEN_FAILS" -eq 0 ]; then rc=PASS; else rc=FAIL; FAIL_COUNT=$((FAIL_COUNT + 1)); fi
  printf '===== %s =====\n预期: %s\n实测: %s\n耗时: %ss\n%s\n' \
    "$id" "$expect" "$actual" "$(elapsed_s "$t0" "$t1")" "$(printf '%s\n' "${SCEN_CHECKS[@]}")"
  [ "$rc" = PASS ] || echo "（原始日志: $EVID）"
}

# 部署根装配：<root>/core-java.opts + logs/
setup_root() { # <root> [额外 opts 行...]
  local root=$1; shift
  mkdir -p "$root/logs"
  {
    echo "# selftest 生成的 core JVM 选项（生产配方见 deploy/core-java.opts）"
    echo "-Xmx256m"
    echo "-Dfile.encoding=UTF-8"
    echo "-DLOG_DIR=$root/logs"
    echo "-Decat.sidecar.hbIntervalMs=2000"
    local extra
    for extra in "$@"; do echo "$extra"; done
  } > "$root/core-java.opts"
}

# ---------- 场景 ----------

# U1 启动：supervisor 启动行 → RUN → BOOT_OK → unit active；进程树两个 java
scen_u1() {
  scen_begin
  local u="$UNIT_TAG-u1" t0 off sup core
  local log="$ROOT/unit.log"
  UNITS+=("$u"); setup_root "$ROOT"; rm -f "$log"
  t0=$(now_ms)
  unit_start "$u" "$ROOT" || { check "systemd-run 起单元" 1; scen_report U1 "..." "..." "$t0"; return; }
  off=0
  wait_log "$log" 0 'supervisor 启动 pid=' 30; check "supervisor 启动行出现" $?
  wait_log "$log" 0 'INFO RUN runId=' 30; check "RUN 宣告行出现" $?
  wait_log "$log" 0 'INFO BOOT_OK runId=' 60; check "BOOT_OK 行出现（≤60s）" $?
  wait_unit_state "$u" active 15; check "unit active" $?
  sup=$(sup_pid "$u")
  [ -n "$sup" ] && [ "$sup" != 0 ] && kill -0 "$sup" 2>/dev/null; check "supervisor 主 PID 存活（$sup）" $?
  core=$(core_pid_of "$sup")
  [ -n "$core" ]; check "core 子进程恰一个（$core）" $?
  local cargs; cargs=$(pid_args "$core")
  case "$cargs" in *-jar*ecat-core.jar*) check "core 命令行含 -jar 且无 --supervisor: $cargs" 0 ;; *) check "core 命令行异常: $cargs" 1 ;; esac
  local njava; njava=$(pgrep -cf "$ROOT" 2>/dev/null || true)
  [ "$njava" -eq 2 ]; check "进程树两个 java（实测 $njava）" $?
  scen_report U1 "启动行→RUN→BOOT_OK→unit active，两个 java" \
    "sup=$sup core=$core unit=$(unit_prop "$u" ActiveState)/$(unit_prop "$u" SubState)" "$t0"
}

# U2 崩溃自愈：kill -9 core → 决策行 + 新 core BOOT_OK；NRestarts 不变；unit 仍 active
scen_u2() {
  scen_begin
  local u="$UNIT_TAG-u1" t0 off c1 c2 nr_before nr_after
  local log="$ROOT/unit.log"
  t0=$(now_ms)
  [ "$(unit_prop "$u" ActiveState)" = active ] || { check "前置：U1 单元仍 active" 1; scen_report U2 "..." "..." "$t0"; return; }
  c1=$(core_pid_of "$(sup_pid "$u")")
  check "取到旧 core PID（$c1）" $([ -n "$c1" ] && echo 0 || echo 1)
  nr_before=$(unit_prop "$u" NRestarts)
  off=$(stat -c %s "$log" 2>/dev/null || echo 0)
  sampler_start "$ROOT/sampler-u2.log"; check "采样器就绪（首行落盘）" $?
  echo "  动作: kill -9 core pid=$c1 ($(pid_args "$c1" | cut -c1-120)...)"
  kill -9 "$c1"
  wait_log "$log" "$off" '决策 cause=PROCESS_EXIT' 20; check "决策行出现（cause=PROCESS_EXIT）" $?
  wait_log "$log" "$off" 'INFO BOOT_OK runId=' 60; check "新 core BOOT_OK（≤60s）" $?
  c2=$(core_pid_of "$(sup_pid "$u")")
  sampler_stop
  nr_after=$(unit_prop "$u" NRestarts)
  [ -n "$c2" ] && [ "$c2" != "$c1" ]; check "新 core PID 更替（$c1 → $c2）" $?
  [ "$nr_before" = "$nr_after" ]; check "NRestarts 不变（$nr_before → $nr_after）" $?
  [ "$(unit_prop "$u" ActiveState)" = active ]; check "unit 仍 active（壳全程不知情）" $?
  scen_report U2 "决策行+新 core+BOOT_OK，NRestarts 不变" \
    "core $c1→$c2, NRestarts=$nr_after, 决策行=$(count_log "$log" "$off" '决策 cause=PROCESS_EXIT')条" "$t0"
}

# U3 优雅停机：systemctl stop → hook 发 STOP → core SHUTDOWN_SEQUENCE_COMPLETE，无强杀；终态 inactive(success,143)
scen_u3() {
  scen_begin
  local u="$UNIT_TAG-u1" t0 off rcode st_result st_code
  local log="$ROOT/unit.log"
  t0=$(now_ms)
  [ "$(unit_prop "$u" ActiveState)" = active ] || { check "前置：单元仍 active" 1; scen_report U3 "..." "..." "$t0"; return; }
  off=$(stat -c %s "$log" 2>/dev/null || echo 0)
  systemctl --user stop "$u"
  wait_log "$log" "$off" '停机 hook：发送 STOP' 20; check "hook「发送 STOP」行出现" $?
  wait_log "$log" "$off" 'SHUTDOWN_SEQUENCE_COMPLETE' 25; check "core SHUTDOWN_SEQUENCE_COMPLETE 经管道转发到达" $?
  wait_log "$log" "$off" '停机 hook 完成：core 已退出' 10; check "supervisor hook 收尾行出现" $?
  [ "$(count_log "$log" "$off" '未退出，强杀|强杀完成')" -eq 0 ]; check "无强杀记号" $?
  wait_unit_state "$u" inactive 45; check "unit inactive" $?
  st_result=$(unit_prop "$u" Result)
  st_code=$(unit_prop "$u" ExecMainStatus)
  [ "$st_result" = success ]; check "Result=success（非 failed，壳按正常停止处置）" $?
  # 本机（Temurin 8 × systemd 255 --user）systemctl stop 下 JVM 以 CLD_EXITED(0) 收场、手动
  # kill -15 为 CLD_KILLED(143)——最小 JVM（无 ecat 代码）独立复现，属平台层收场形态差异；
  # 两者对壳同为「正常停止」，生产语义（inactive+success+优雅链）不受影响，详见 deploy/README.md
  case "$st_code" in
    0|143) check "ExecMainStatus=$st_code ∈ {0,143}（0=core 请求停机评估 / 143=SIGTERM 正常停，壳语义相同）" 0 ;;
    *) check "ExecMainStatus 异常: $st_code（应为 0 或 143）" 1 ;;
  esac
  pgrep -f "$ROOT" >/dev/null 2>&1; [ $? -ne 0 ]; check "该部署根零残留进程" $?
  scen_report U3 "STOP→core 优雅停机，inactive(success,143) 无强杀" \
    "Result=$st_result ExecMainStatus=$st_code" "$t0"
}

# U4 supervisor 被杀：SIGKILL supervisor → cgroup 余下 core 收 SIGTERM 优雅停 → RestartSec 后新 supervisor+core；
#    采样器时间线证明无重叠；NRestarts +1
scen_u4() {
  scen_begin
  local u="$UNIT_TAG-u4" t0 off s1 c1 s2 c2 nr_before nr_after last_c1 first_new
  local log="$ROOT/unit.log" smp="$ROOT/sampler-u4.log"
  UNITS+=("$u")
  rm -f "$log"
  t0=$(now_ms)
  unit_start "$u" "$ROOT" || { check "systemd-run 起单元" 1; scen_report U4 "..." "..." "$t0"; return; }
  wait_log "$log" 0 'INFO BOOT_OK runId=' 60; check "前置：BOOT_OK" $?
  s1=$(sup_pid "$u"); c1=$(core_pid_of "$s1")
  check "取到 supervisor=$s1 / core=$c1" $([ -n "$s1" ] && [ -n "$c1" ] && echo 0 || echo 1)
  local sargs; sargs=$(pid_args "$s1")
  case "$sargs" in *--supervisor*) check "supervisor 命令行含 --supervisor" 0 ;; *) check "supervisor 命令行异常: $sargs" 1 ;; esac
  nr_before=$(unit_prop "$u" NRestarts)
  off=$(stat -c %s "$log" 2>/dev/null || echo 0)
  sampler_start "$smp"; check "采样器就绪（首行落盘）" $?
  echo "  动作: kill -9 supervisor pid=$s1 ($(echo "$sargs" | cut -c1-120)...)"
  kill -9 "$s1"
  wait_log "$log" "$off" 'supervisor 启动 pid=' 60; check "新 supervisor 启动行（RestartSec 后重拉）" $?
  wait_log "$log" "$off" 'INFO BOOT_OK runId=' 90; check "新 core BOOT_OK" $?
  sleep 1
  sampler_stop
  s2=$(sup_pid "$u"); c2=$(core_pid_of "$s2")
  nr_after=$(unit_prop "$u" NRestarts)
  [ -n "$s2" ] && [ "$s2" != "$s1" ]; check "新 supervisor PID 更替（$s1 → $s2）" $?
  [ -n "$c2" ] && [ "$c2" != "$c1" ]; check "新 core PID 更替（$c1 → $c2）" $?
  [ "$((nr_after - nr_before))" -eq 1 ]; check "NRestarts +1（$nr_before → $nr_after）" $?
  # 采样行格式：<HH:MM:SS.mmm> <pid> <cmdline...>（多进程以 ~ 连接）——pid 必须紧跟时间戳，防子串误配
  last_c1=$(grep -E "^[0-9:.]+ $c1 " "$smp" 2>/dev/null | tail -1 | cut -d' ' -f1)
  first_new=$(grep -E "^[0-9:.]+ ($s2|$c2) " "$smp" 2>/dev/null | head -1 | cut -d' ' -f1)
  if [ -n "$last_c1" ] && [ -n "$first_new" ] && [ "$last_c1" \< "$first_new" ]; then
    check "时间线无重叠：旧 core 末见 $last_c1 < 新进程首见 $first_new（采样粒度 0.2s）" 0
  else
    check "时间线无重叠（旧 core 末见=[$last_c1] 新进程首见=[$first_new]）" 1
  fi
  systemctl --user stop "$u" >/dev/null 2>&1 || true
  systemctl --user reset-failed "$u" >/dev/null 2>&1 || true
  pgrep -f "$ROOT" >/dev/null 2>&1; [ $? -ne 0 ]; check "U4 收尾后零残留" $?
  scen_report U4 "余 core 收 SIGTERM 优雅停→RestartSec 后新 supervisor+core，无重叠，NRestarts+1" \
    "sup $s1→$s2, core $c1→$c2, 旧core末见=$last_c1 新进程首见=$first_new, NRestarts=$nr_after" "$t0"
}

# U5 三振不重拉：core JVM 必败（-Xmx1k）→ 4 次失败评估（退避 1s/5s/15s）→ CORE_FAILED 退 0 → 单元 inactive 且不被重拉
scen_u5() {
  scen_begin
  local u="$UNIT_TAG-u5" root2="$ROOT/u5" t0 off n decisions backoffs
  local log="$root2/unit.log"
  UNITS+=("$u")
  setup_root "$root2"
  cp "$JAR_SRC" "$root2/ecat-core.jar"
  # 让 JVM 必然启动失败：-Xmx1k 低于 JVM 最小堆，初始化即退（实测 "Too small initial heap"）。
  # 替换而非追加——JVM 对重复 -Xmx 取后者，追加会让 256m 胜出、失败注入失效
  sed -i 's/^-Xmx256m$/-Xmx1k/' "$root2/core-java.opts"
  rm -f "$log"
  t0=$(now_ms)
  unit_start "$u" "$root2" || { check "systemd-run 起单元" 1; scen_report U5 "..." "..." "$t0"; return; }
  off=0
  # 4 次失败评估：fail#1→退1s→fail#2→退5s→fail#3→退15s→fail#4→CORE_FAILED；每轮 waitFor 轮询 ≤1s
  local deadline=$(( $(date +%s) + 90 ))
  while [ "$(date +%s)" -lt "$deadline" ]; do
    n=$(count_log "$log" 0 '决策 cause=PROCESS_EXIT')
    [ "$n" -ge 4 ] && break
    sleep 0.5
  done
  n=$(count_log "$log" 0 '决策 cause=PROCESS_EXIT')
  [ "$n" -eq 4 ]; check "恰 4 次启动失败评估（实测 $n）" $?
  decisions=$(tail -c +1 "$log" 2>/dev/null | grep -oE '退避=[0-9]+ms' | tr '\n' ' ')
  [ "$decisions" = "退避=1000ms 退避=5000ms 退避=15000ms " ]; check "退避序列=1s/5s/15s（实测: $decisions）" $?
  wait_log "$log" 0 'CORE_FAILED' 20; check "CORE_FAILED 摘要行出现" $?
  wait_unit_state "$u" inactive 30; check "unit inactive（supervisor 退 0 有意停）" $?
  [ "$(unit_prop "$u" Result)" = success ]; check "Result=success（退 0 非 failed）" $?
  [ "$(unit_prop "$u" ExecMainStatus)" = 0 ]; check "ExecMainStatus=0（三振等人工专用码）" $?
  [ "$(unit_prop "$u" NRestarts)" = 0 ]; check "NRestarts=0（壳未重拉）实测=$(unit_prop "$u" NRestarts)" $?
  sleep 3
  pgrep -f "$root2" >/dev/null 2>&1; [ $? -ne 0 ]; check "3s 后仍无新进程（没有被重拉）" $?
  scen_report U5 "4 次失败评估+退避1/5/15s+CORE_FAILED 退0，单元 inactive 不重拉" \
    "决策=$n 条, NRestarts=$(unit_prop "$u" NRestarts), Result=$(unit_prop "$u" Result)" "$t0"
}

# U6 卡死：kill -STOP core → hbStaleMs(5s) 后 HUNG 决策 → 强杀重起（前五项全过才跑）
scen_u6() {
  scen_begin
  local u="$UNIT_TAG-u6" t0 off c1 c2
  local log="$ROOT/unit.log"
  UNITS+=("$u")
  rm -f "$log"
  t0=$(now_ms)
  unit_start "$u" "$ROOT" || { check "systemd-run 起单元" 1; scen_report U6 "..." "..." "$t0"; return; }
  wait_log "$log" 0 'INFO BOOT_OK runId=' 60; check "前置：BOOT_OK" $?
  c1=$(core_pid_of "$(sup_pid "$u")")
  check "取到 core PID（$c1）" $([ -n "$c1" ] && echo 0 || echo 1)
  off=$(stat -c %s "$log" 2>/dev/null || echo 0)
  echo "  动作: kill -STOP core pid=$c1 ($(pid_args "$c1" | cut -c1-120)...)"
  kill -STOP "$c1"
  wait_log "$log" "$off" '判 HUNG 强杀' 30; check "hbStaleMs(5s) 后 HUNG 决策行" $?
  wait_log "$log" "$off" 'INFO BOOT_OK runId=' 60; check "强杀后新 core BOOT_OK" $?
  c2=$(core_pid_of "$(sup_pid "$u")")
  [ -n "$c2" ] && [ "$c2" != "$c1" ]; check "新 core PID 更替（$c1 → $c2）" $?
  kill -0 "$c1" 2>/dev/null; [ $? -ne 0 ]; check "旧 core（SIGSTOP 态）已被 SIGKILL 收走" $?
  [ "$(unit_prop "$u" ActiveState)" = active ]; check "unit 仍 active" $?
  systemctl --user stop "$u" >/dev/null 2>&1 || true
  systemctl --user reset-failed "$u" >/dev/null 2>&1 || true
  scen_report U6 "STOP 后心跳停滞→HUNG 强杀→退避重起新 core" \
    "core $c1→$c2" "$t0"
}

# ---------- 主流程 ----------

echo "T0 $(date '+%F %T') | jar=$JAR_SRC | 部署根=$ROOT | 证据目录=$EVID"
echo "unit 前缀=$UNIT_TAG | supervisor 阈值: hbStale=5s bootOk=60s stop=15s killGrace=1s backoff=1/5/15s"

# 场景经 || 调用：set -e 在场景体内挂起（失败的断言记 FAIL 而不是中止脚本），
# 部署根装配等顶层步骤仍受 set -e 保护
scen_u1 || true
scen_u2 || true
scen_u3 || true
scen_u4 || true
scen_u5 || true

if [ "$FAIL_COUNT" -eq 0 ]; then
  scen_u6 || true
else
  echo "===== U6 卡死 ====="
  echo "跳过：U1–U5 存在 FAIL（本场景为可选项，仅前五项全过才做）"
fi

# 原始日志归档（unit.log / sampler / 逐场景输出由外层重定向一并落 EVID）
cp -f "$ROOT"/unit.log "$EVID"/ 2>/dev/null || true
cp -f "$ROOT"/sampler-*.log "$EVID"/ 2>/dev/null || true
cp -f "$ROOT"/u5/unit.log "$EVID"/u5-unit.log 2>/dev/null || true

echo
echo "==================== 汇总 ===================="
echo "FAIL 数: $FAIL_COUNT（退出码=$FAIL_COUNT）"
echo "原始日志: $EVID"
pgrep -af "$ROOT" >/dev/null 2>&1 && echo "警告：仍见残留进程：" && pgrep -af "$ROOT" || echo "零残留：pgrep -af '$ROOT' 无命中"
exit "$FAIL_COUNT"
