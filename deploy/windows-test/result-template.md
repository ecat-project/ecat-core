# Windows supervisor 实测结果回传

- 测试人 / 日期 / 机器：＿＿＿＿
- OS 版本 / 位数：＿＿＿＿（`systeminfo` 或脚本首行自报）
- JDK：＿＿＿＿（`java -version` 输出原文）
- jar 版本：＿＿＿＿（`RUN` 行 `version=` 值）
- 部署根路径：＿＿＿＿
- 附件清单：＿＿＿＿（截图 / results-*.txt / 日志片段文件）

## 汇总表

| 场景 | 结论（PASS/FAIL/阻塞） | 耗时 | 证据（文件名或行号） | 备注 |
|---|---|---|---|---|
| W-d 服务启动 | | | | |
| W-a 杀 core 自愈 | | | | 进程退出码=＿＿（待证） |
| W-b 页内重启 | | | | 触发方式=页面/API脚本 |
| W-c 服务停止 | | | | supervisor 退出码=＿＿（待证点④）；Ctrl+C 双达=是/否（待证点①） |
| W-e 杀 supervisor | | | | 清理路径=树杀/EOF自退（待证点②） |
| W-f 重启自启（可选） | | | | |
| W-g 非 ASCII 路径（可选） | | | | |

## 逐场景明细

> 每场景照抄模板：**实测列贴日志行原文（复制粘贴，不要转述）**。FAIL/阻塞必须附完整时间段日志片段（前后各多 10 行）。

### W-d 服务启动

- 操作时刻：＿＿＿＿
- 实测（四行逐条，缺哪行写「缺」）：
  1. `supervisor 启动 pid=…` 行原文：＿＿＿＿
  2. `RUN runId=… version=…` 行原文：＿＿＿＿
  3. `BOOT_OK runId=… bootMs=… version=…` 行原文：＿＿＿＿
  4. `core BOOT_OK（runId=…），进入 RUNNING` 行原文：＿＿＿＿
- API 探测（`GET /core-api/integrations` 状态码）：＿＿＿＿
- 结论：＿＿＿＿

### W-a 杀 core 子进程自愈

- 杀前 core PID / CommandLine：＿＿＿＿
- 决策行原文：＿＿＿＿（注意记录 `进程退出码=` 实际值，Windows 预期非 137）
- 新 `RUN` 行原文（新 pid）：＿＿＿＿
- API 恢复时刻 / 状态码：＿＿＿＿
- 结论：＿＿＿＿

### W-b 页内重启

- 触发方式：页面 / API（脚本自动）
- `EXIT reason=RESTART_REQUESTED code=21` 行原文：＿＿＿＿
- 决策行原文（`退避=0ms`）：＿＿＿＿
- 新 `RUN` 行原文：＿＿＿＿
- 结论：＿＿＿＿

### W-c 服务停止

- `停机 hook：发送 STOP…` 行原文：＿＿＿＿
- `EXIT reason=SHUTDOWN_REQUESTED code=25` 行原文：＿＿＿＿
- `SHUTDOWN_SEQUENCE_COMPLETE …` 行原文：＿＿＿＿（或 INCOMPLETE 原文）
- `停机 hook 完成：…` 行原文：＿＿＿＿
- 两个 JVM 退出耗时（stop → 进程消失）：＿＿＿＿
- supervisor 实际退出码（待证点④，sc query / 事件查看器）：＿＿＿＿
- Ctrl+C 是否双达（待证点①：supervisor 停机行与 core 停机编排行是否同时在）：是 / 否 / 无法判定
- 结论：＿＿＿＿

### W-e 杀 supervisor

- 杀前 supervisor PID / CommandLine：＿＿＿＿
- 新 supervisor 启动行原文（新 PID）：＿＿＿＿
- 旧 core PID 消失耗时：＿＿＿＿
- 清理路径判定（待证点②）：树杀（无优雅窗）/ EOF 自退（app.log 有编排行：＿＿＿）
- 最终 core 进程数：＿＿＿＿
- 结论：＿＿＿＿

### W-f 重启自启（可选）

- 登录时刻：＿＿＿＿；服务 Running 且启动行时间戳早于登录：是 / 否
- 结论：＿＿＿＿

### W-g 非 ASCII 路径（可选）

- 部署根路径原文：＿＿＿＿
- `RUN` 行 `jar=` 原文（中文路径逐字核对）：＿＿＿＿
- 结论：＿＿＿＿

## 待证点专记（Linux 已证、Windows 待证）

| # | 待证点 | 实测结论 | 证据 |
|---|---|---|---|
| ① | nssm stop Ctrl+C 双达两 JVM | | |
| ② | supervisor 被杀后孤儿 core 的清理路径 | | |
| ③ | cp936 控制台下协议/中文行正确性（UTF-8 文件为准） | | |
| ④ | 服务停止时 JVM 实际退出码 | | |
| ⑤ | 带空格部署根（预期显式报错 `core 启动规格无法解析…`，属已知边界，仅记录） | | |
| ⑥ | 开机自启 | | |

## 其他发现（与本表无关的异常、日志里看不懂的行）

＿＿＿＿
