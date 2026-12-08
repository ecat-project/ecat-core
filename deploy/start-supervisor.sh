#!/usr/bin/env bash
#
# supervisor 形态脚本后台启动（无 systemd / NSSM 的机器用）。
#
# 与 start-edge.sh（纯 core 形态）的差异：
#   - 壳盯的进程是 supervisor（java -Xmx16m 薄壳，--supervisor 标记），core 由 supervisor 拉起；
#   - core 的 JVM 选项不在本脚本里，放部署根 core-java.opts（每行一个，路径可经
#     ECAT_CORE_JAVA_OPTS_FILE 覆盖）——改 core JVM 配方不动本脚本；
#   - PID 文件记的是 supervisor：kill -15 它 → supervisor 停机 hook 向 core 送 STOP 优雅停机，
#     全组有序退出（脚本形态没人替 core 发信号，core 只靠 STOP 停）；
#   - supervisor 自身崩溃无人重拉（脚本形态边界，需自愈请用 systemd unit 模板 ecat-core.service）。
#
# 工作目录硬约束：.ecat-data 为相对路径，core 按 JVM cwd 解析——本脚本 cd 到部署根
# （脚本位于 <部署根>/deploy/ 下，部署根 = 本脚本所在目录的上一级），supervisor 子进程继承 cwd。
#
# 停机约定：kill -15 $(cat ecat-core.pid)（勿 kill -9 supervisor——丢优雅停机链）。
# supervisor 退出码语义：0=有意停 / 1=自身故障 / 75=换代让位（可循环重拉）/ 143=SIGTERM 正常停。

set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DEPLOY_ROOT="$(cd "${SCRIPT_DIR}/.." && pwd)"

# ---- 可配置项（环境变量覆盖）----
JAVA_BIN="${JAVA_BIN:-java}"                               # 默认取 PATH；可指向随包 JRE（如解包的 Zulu 8）
ECAT_JAR="${ECAT_JAR:-${DEPLOY_ROOT}/ecat-core-4.1.1.jar}" # 部署根下的 fat jar（安装件 = supervisor 宿主 = core jar）
LOG_DIR="${LOG_DIR:-${DEPLOY_ROOT}/logs}"                  # core-api.log 与 logback 落点
PID_FILE="${PID_FILE:-${DEPLOY_ROOT}/ecat-core.pid}"
export ECAT_CORE_JAVA_OPTS_FILE="${ECAT_CORE_JAVA_OPTS_FILE:-${DEPLOY_ROOT}/core-java.opts}"

cd "${DEPLOY_ROOT}"

# ---- 前置检查 ----
command -v "${JAVA_BIN}" >/dev/null 2>&1 || { echo "错误：找不到 java（JAVA_BIN=${JAVA_BIN}）" >&2; exit 1; }
[[ -f "${ECAT_JAR}" ]] || { echo "错误：jar 不存在：${ECAT_JAR}（可用 ECAT_JAR 覆盖）" >&2; exit 1; }
[[ -f "${ECAT_CORE_JAVA_OPTS_FILE}" ]] || { echo "错误：core JVM 选项文件不存在：${ECAT_CORE_JAVA_OPTS_FILE}" >&2; exit 1; }

# 幂等：已有活实例则拒绝二次启动；残留 PID 文件（上次异常退出）清掉继续
if [[ -f "${PID_FILE}" ]]; then
    old_pid="$(cat "${PID_FILE}")"
    if [[ "${old_pid}" =~ ^[0-9]+$ ]] && kill -0 "${old_pid}" 2>/dev/null; then
        echo "错误：已有实例在运行（PID ${old_pid}，PID 文件 ${PID_FILE}）。先优雅停机：kill -15 ${old_pid}" >&2
        exit 1
    fi
    rm -f "${PID_FILE}"
fi

mkdir -p "${LOG_DIR}"

# ---- supervisor 薄壳 JVM：-Xmx16m -Xss256k（实测 RSS 约 26MB），core 的配方在 core-java.opts ----
# setsid 脱离会话：终端关闭不等价于停机，停机唯一入口 = kill -15 PID 文件里的 supervisor。
# stdout/stderr 追加重定向 core-api.log：[supervisor] 事件行、core 的转发日志与 OOM 栈共用此落点。
nohup setsid "${JAVA_BIN}" -Xmx16m -Xss256k -Dfile.encoding=UTF-8 -jar "${ECAT_JAR}" --supervisor \
    >> "${LOG_DIR}/core-api.log" 2>&1 &

pid=$!
echo "${pid}" > "${PID_FILE}"

echo "已启动：supervisor PID ${pid}（core 由它拉起）"
echo "  工作目录（.ecat-data 所在，须为部署根）：${DEPLOY_ROOT}"
echo "  core JVM 选项：${ECAT_CORE_JAVA_OPTS_FILE}"
echo "  日志目录：${LOG_DIR}（error/app + core-api.log；[supervisor] 行为守护事件）"
echo "  优雅停机：kill -15 ${pid}   （supervisor → STOP → core 优雅退出，勿用 kill -9）"
