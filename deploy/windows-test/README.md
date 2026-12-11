# Windows 测试包 · supervisor 守护实测（Win7+）

> 目的：在 Windows 7 SP1 及以上实机验证 ecat-core supervisor 守护形态（`--supervisor` + NSSM 2.24）。
> Linux 车道已实测通过的六条行为（杀 core 自愈 / 页内重启 / 优雅停机 / 心跳 HUNG 强杀 / 三振 / supervisor 退出码语义）作为预期基线；本包目标是**逐场景按表执行、按表取证**，把「Linux 已证、Windows 待证」的清单关掉。
> 设计：`src/main/java/com/ecat/core/Supervisor/README.md`（随代码版本管理）；类级契约细则 `docs/core-platform-upgrade/03-solution/supervisor-class-design.md` §4/§6/§8/§12.3。

## 1. 前置条件

| 项 | 要求 |
|---|---|
| 操作系统 | Windows 7 SP1 及以上（Win10/Server 2016+ 亦可）；以**管理员身份**运行 PowerShell（nssm/sc 需要管理员权限） |
| JDK | JDK 8（Temurin/Zulu 任意发行版，32/64 位按系统）；**不要用 JDK 9+**（未验证） |
| NSSM | 2.24（官网 nssm.cc/release/nssm-2.24.zip）；32 位系统取 `win32\nssm.exe`，64 位取 `win64\nssm.exe`（Win2003 32 位锁定 win32 是那一形态的门禁结论，Win7+ 按本机位数选即可） |
| 部署件 | 部署根含 `ecat-core-<版本>.jar`（4.1.0 及以上，带 supervisor）+ `deploy\`（含 `win2003\nssm-install.bat` 与 `core-java.opts` 样例）+ `logs\` |

## 2. 安装步骤（直接复用 `deploy\win2003\nssm-install.bat`，不另造安装脚本）

1. 部署根布局确认（bat 的 `DEPLOY_ROOT` 自动取 bat 所在上两级）：

   ```
   <部署根>\
   ├── ecat-core-<版本>.jar          ← 以实际 jar 文件名为准
   ├── core-java.opts               ← 必须在部署根（见第 3 步）
   ├── deploy\win2003\nssm-install.bat
   ├── logs\                        ← 预先建好（LOG_DIR）
   └── .ecat-data\                  ← 首次启动生成
   ```

2. 用记事本改**部署目录里那份** `nssm-install.bat`（仓库内的不动）的三个变量：
   - `NSSM_EXE` → 本机 nssm.exe 完整路径（64 位系统取 zip 里 `win64\` 目录）；
   - `JAVA_EXE` → 本机 `java.exe` 完整路径；
   - `ECAT_JAR` → 默认值为部署根下的 `ecat-core-<版本>.jar`，按本机实际 jar 文件名核对，不一致就改。
   `SERVICE_NAME`（默认 `ECATCore`）与 `LOG_DIR`（默认 `<部署根>\logs`）一般不动。
3. 检查部署根 `core-java.opts`（每行一个完整选项，`#` 为注释）：
   - **必须含 `-Dfile.encoding=UTF-8`**（缺了它 supervisor 拒绝判定为配置完整的启动，且日志编码不受控）；
   - **必须把样例里的 `-DLOG_DIR=/opt/ecat/logs` 改成 Windows 路径**（如 `-DLOG_DIR=C:\ecat\logs`，与 LOG_DIR 一致）——样例是 Linux 路径，不改会导致日志落错盘；
   - 堆数值（`-Xms512m -Xmx512m`）按机器内存调整；经 bat 安装后路径属显式指定（`AppEnvironmentExtra`），文件缺失或不是普通文件时 supervisor 拒起：按启动失败计数（退避 1s/5s/15s），三振后退 0、服务停住等人（NSSM `AppExit 0 Exit` 不重拉）。
4. 管理员 PowerShell 执行：`<部署根>\deploy\win2003\nssm-install.bat`，末尾 `nssm status ECATCore` 应输出 `SERVICE_RUNNING`。
5. 验收三要点（bat 末尾也有提示）：`<部署根>\.ecat-data\` 已生成（不在 system32 下）；`nssm status ECATCore` = `SERVICE_RUNNING`；`logs\core-api.log` 有 `[supervisor]` 行。

## 3. 日志在哪、行长什么样

- 服务形态下 supervisor 的 stdout（= `[supervisor]` 事件行 + core 的 stdout 原样转发 + core 六段停机编排行）全部落在 NSSM `AppStdout` = `logs\core-api.log`；core 的 stderr 落 `logs\core-stderr.log`；logback 三通道（`app.log`/`error.log`）也在 `logs\`。**排障主战场 = `core-api.log`，本包所有场景都 grep 它**。
- `[supervisor]` 事件行格式（`SupervisorLog.java`）：`[supervisor] <ISO本地时间> <INFO|WARN|ERROR> <消息>`，与 core 日志行一眼可分。
- 用支持 UTF-8 的编辑器看（VS Code/Notepad++）；中文 Windows 控制台（代码页 936）里 `type` 出来乱码只是显示问题，文件本身是 UTF-8（见 §5 待证点③）。命令行查看：PowerShell 用 `Get-Content -Encoding UTF8`，`cmd` 的 `type` 前先 `chcp 65001`；PowerShell 5.1 的管道/重定向（`2>&1 | Tee-Object`、`| Out-File`、`>`）按 `[Console]::OutputEncoding`（936）解码原生命令输出，须先 `[Console]::OutputEncoding=[Text.Encoding]::UTF8`（或 `chcp 65001`）再起 java；直接在控制台前台运行（不经服务/重定向）时输出按控制台代码页显示，属预期。

## 4. 场景表

> 「预期」列给出**确切日志文案**（摘自实现源码，path 见 §8）。每场景执行后把实测行原文、耗时、PASS/FAIL/阻塞 填入 `result-template.md`。所有场景都可由 `scenarios.ps1 -Scenario <编号>` 半自动执行（自动识别进程树、自动核对日志行、自动追加结果文件），人工部分脚本会明确提示。

### W-d 服务启动（先做，其余场景的前提）

| | |
|---|---|
| 操作 | `nssm start ECATCore`（或重启机器后 `sc query ECATCore`，见 W-f） |
| 预期 | `core-api.log` 依次出现（**五行**，runId/pid 为实际值，version = jar 实际版本）：① `[supervisor] … INFO supervisor 启动 pid=… java=1.8.0_… 启动命令=<jar路径> --supervisor`；② `[supervisor] … INFO core JVM 选项来源=文件 <路径>，共 N 项：[<打码后的选项列表>]`（部署根无文件时本行为 WARN `未找到 core JVM 选项文件 <路径>：core 以 JVM 默认参数启动…`）；③ `[supervisor] … INFO RUN runId=<uuid> pid=<core的pid> jar=<jar路径> version=<版本>`；④ `[supervisor] … INFO BOOT_OK runId=<uuid> bootMs=<毫秒> version=<版本>`；⑤ `[supervisor] … INFO core BOOT_OK（runId=<uuid>），进入 RUNNING` |
| 再证 | `GET /core-api/integrations` 答 401 或 200（401 = 服务活着待鉴权，都算存活）；`nssm status` = `SERVICE_RUNNING` |
| 取证 | 五行日志原文截图 + curl/浏览器响应状态码 + 服务状态 |

### W-a 杀 core 子进程自愈

| | |
|---|---|
| 操作 | 从 RUN 行或脚本输出拿到 **core 的 java 进程 PID**（CommandLine 含 `-jar` 且不含 `--supervisor`），`taskkill /PID <corePid> /F`。**只按核实过的 PID 杀，绝不按进程名杀**（机器上可能有别人的 java） |
| 预期 | ① core 退出后数秒内出现决策行：`[supervisor] … INFO 决策 cause=PROCESS_EXIT 进程退出码=<Windows下预期为1，Linux上是137> 宣告=无 失败数=1 动作=RESTART_AFTER 退避=1000ms`；② 退避 1s 后新 `RUN runId=<新uuid> pid=<新pid>` + `BOOT_OK` + `进入 RUNNING`；③ API 恢复（401/200）；④ 服务与 NSSM 全程 `SERVICE_RUNNING` 不介入 |
| 说明 | `宣告=无` 是判据核心：taskkill 硬杀下 core 来不及写 EXIT 宣告（Linux kill -9 同）。`失败数=1` 以「距上次 BOOT_OK ≥ 10 分钟」为前提（稳定窗清零逻辑，`SupervisorPolicy.java:33`）；若短时间连续杀，失败数递增、退避依次 5000ms/15000ms，第 4 次失败会 `CORE_FAILED … 连续失败 4 次超过三振上限 3` 后 supervisor 退 0、NSSM 不再拉——**连续自愈测试间隔 10 分钟以上**，或记录到三振也照实取证（那条路径同样有价值） |
| 取证 | 决策行 + 新 RUN/BOOT_OK 行 + API 恢复时刻 + 服务状态 |

### W-b 页内重启

| | |
|---|---|
| 操作 | 管理页面登录后点「重启」；或按部署的鉴权方式调 `POST /core-api/system/restart`（body `{"delaySeconds":2}`，需先 `POST /core-api/auth/login` 拿 token，端点实现在 ecat-core-api `EcatCoreApiController.java:429` / `AuthController.java:129`）。`scenarios.ps1 -Scenario B` 传 `-AdminUser/-AdminPass` 可自动完成 |
| 预期 | ① `[supervisor] … INFO EXIT reason=RESTART_REQUESTED code=21`；② `[supervisor] … INFO 决策 cause=PROCESS_EXIT 进程退出码=21 宣告=RESTART_REQUESTED 失败数=<原值不变> 动作=RESTART_AFTER 退避=0ms`（页内重启是业务动作：立即重起且不计失败，`SupervisorPolicy.java:62-64`）；③ 新 `RUN`（新 runId/pid）+ `BOOT_OK` + `进入 RUNNING` |
| 取证 | 三段日志原文 + 重启前后 core PID 变化 + API 恢复时刻 |

### W-c 服务停止（优雅停机）

| | |
|---|---|
| 操作 | `nssm stop ECATCore`（等效 `net stop`） |
| 预期 | ① `[supervisor] … INFO 停机 hook：发送 STOP（优雅停机唯一通道），等待 core 退出 ≤ 110000ms`；② `[supervisor] … INFO EXIT reason=SHUTDOWN_REQUESTED code=25`；③ core 六段停机编排逐段推进，末行 `[stdout] SHUTDOWN_SEQUENCE_START stages=… totalBudgetMs=…` 之后 `SHUTDOWN_SEQUENCE_COMPLETE totalElapsedMs=… stages=…`（**不是** `SHUTDOWN_SEQUENCE_INCOMPLETE`）；④ `[supervisor] … INFO 停机 hook 完成：core 已退出，通道收尾完毕`；⑤ **无强杀**：全程无 `强杀完成` / `超过停机预算` 的 ERROR 行；⑥ 两个 java 进程（supervisor+core）都退出，`nssm status` = `SERVICE_STOPPED` 且不再被拉起 |
| 取证 | ①-④ 行原文 + 完整停机时间段日志片段 + 服务状态。**④ 号待证点：顺手记录 supervisor JVM 的实际退出码**（`sc query ECATCore` 看 WIN32_EXIT_CODE，或事件查看器）——Windows 下 Ctrl+C 触发的 hook 链退出码待证（Linux 语义 = 143），仅记录不设 PASS/FAIL |

### W-e supervisor 自身被杀

| | |
|---|---|
| 操作 | 从 `[supervisor] … INFO supervisor 启动 pid=…` 行或脚本识别拿到 **supervisor 的 java 进程 PID**（CommandLine 含 `--supervisor`），`taskkill /PID <supervisorPid> /F`。**只按核实过的 PID** |
| 预期 | ① NSSM 检测到应用退出（`AppExit Default Restart`），数秒内重新拉起：日志出现**新的** `[supervisor] … INFO supervisor 启动 pid=<新pid> …`；② 孤儿 core 消失：旧 core PID 不复存在——Windows 侧预期由 NSSM `AppKillProcessTree`（默认 1）树杀硬清，属**已接受的设计边界：硬杀没有优雅窗**（设计文档 §8；也可能 core 先因 supervisor 死后 stdin EOF 自退走优雅停机，哪个先到都算，如实记录走了哪条，见 §7 待证点②）；③ 最终**恰好 1 个** core java 进程（CommandLine 含 `-jar` 不含 `--supervisor`）；④ 新 supervisor 起新 core：新 `RUN` + `BOOT_OK` + `进入 RUNNING` |
| 取证 | 杀前杀后进程清单（脚本自动打印）+ 新 supervisor 启动行 + 最终 core 进程树 |

### W-f 重启机器后服务自启（可选）

| | |
|---|---|
| 操作 | 确认 bat 已设 `Start SERVICE_AUTO_START`，重启机器，登录后不做任何操作 |
| 预期 | `nssm status` = `SERVICE_RUNNING`；日志有登录前时刻的新 `supervisor 启动` 五行（同 W-d）；API 存活 |
| 取证 | 服务状态 + 时间戳早于登录时刻的启动日志 |

### W-g 非 ASCII 路径（可选）

| | |
|---|---|
| 操作 | 把部署根挪到含中文的目录（如 `C:\易控测试\`，**不含空格**），重装服务（改 bat 后重跑），重复 W-d |
| 预期 | 同 W-d 五行；且 `RUN` 行 `jar=` 里的中文路径**完整无截断无乱码**（用 UTF-8 编辑器看文件）；`BOOT_OK version` 正常 |
| 说明 | Windows 文件 API 走 UTF-16，无 Linux 侧 `sun.jnu.encoding` 那类路径编码坑（`deploy/README.md` §0）；**带空格的路径是另一回事，见 §7 待证点⑤**（旧版「`sun.java.command` 截断 → 显式报错」机制已不存在，能否跑通以壳层实测为准） |
| 取证 | 新部署根下的 W-d 五行 + `jar=` 行原文 |

### W-h 升级期间人工回退被拒（可选，需升级链环境）

> 前置：守护形态服务在跑，且管理台发起过一个**平台件单独成批**的升级计划、切换已在途
> （`[supervisor]` 行出现 `SWITCH` / 新核拉起之间）。本场景不在 `scenarios.ps1` 覆盖范围
> （升级链走管理台），纯人工按表执行。

| | |
|---|---|
| 操作 | 切换在途窗口内，在升级队列页对该计划点「回退」 |
| 预期 | 回退被**显式拒绝**（REJECTED 回执，原因点名在途计划）；计划台账与 state.yml 不出现回退终态记录；升级链自身按其结果正常收场（成功 = 新核 BOOT_OK + 三方校验过，失败 = 自动回退旧行） |
| 取证 | 拒绝回执原文（页面/接口响应）+ 计划最终态 + `[supervisor]` 行时间线 |

### W-i 悬挂计划作废（可选，需升级链环境）

> 前置：人为制造一处悬挂——升级计划已发起（计划进 LOADING）但切换尚未实际发生时，强杀
> 整棵进程树（supervisor + core，先核 PID）并重启服务；重启后发起段标记自然消失，计划
> 停在 LOADING 而无切换在途 = 悬挂。本场景同样不在 `scenarios.ps1` 覆盖范围。

| | |
|---|---|
| 操作 | 队列页对该悬挂计划点「作废」 |
| 预期 | 作废受理（VOIDED → CANCELLED 留台账，reason=作废说明页面原文展示）；**零已提交变更**（无集成被动过）；随后重新发起平台升级可正常受理 |
| 取证 | 作废回执原文 + 台账行（CANCELLED + reason）+ 重新发起的受理回执 |

### W-j 缺省无文件启动（4.1.1 新行为；控制台手敲）

> 拓扑：经 `nssm-install.bat` 安装后 `ECAT_CORE_JAVA_OPTS_FILE` 必为显式，「部署根无文件」
> 只能在控制台手敲验证。W-j/K/L/M 四条均不在 `scenarios.ps1` 覆盖范围（脚本逐行等待逻辑
> 不受影响，免改），纯人工按表执行。

| | |
|---|---|
| 操作 | `nssm stop ECATCore`；部署根把 `core-java.opts` 改名为 `core-java.opts.bak`（确认控制台没有 `ECAT_CORE_JAVA_OPTS_FILE`：`echo %ECAT_CORE_JAVA_OPTS_FILE%` 为空即可）；部署根控制台手敲 `java -jar ecat-core-<版本>.jar --supervisor`；测完 Ctrl+C 停、把文件名改回 |
| 预期 | 依次出现：① `[supervisor] … WARN 未找到 core JVM 选项文件 <部署根>\core-java.opts：core 以 JVM 默认参数启动（等价于不带任何 JVM 参数）。…`；② `RUN`；③ `BOOT_OK`；④ `core BOOT_OK（runId=…），进入 RUNNING`。WARN 不是失败：无 `CORE_FAILED`、进程不退出 |
| 取证 | WARN + RUN + BOOT_OK 行原文（对照 W-d 五行：第 ② 行由 INFO 来源行换成 WARN 提醒行） |

### W-k 带 BOM 的选项文件（控制台手敲）

| | |
|---|---|
| 操作 | 部署根把 `core-java.opts` 暂换成**带 UTF-8 BOM** 的版本（内容含 `-Dfile.encoding=UTF-8` 与一行 `-Dstub.marker=<随机串>`；VS Code 存为「UTF-8 with BOM」）；控制台手敲 `java -jar … --supervisor`；测完还原原文件 |
| 预期 | `[supervisor] … INFO core JVM 选项来源=文件 <路径>，共 2 项：[-Dfile.encoding=UTF-8, -Dstub.marker=***]`（BOM 被剥、打码生效）→ `RUN` → `BOOT_OK` |
| 取证 | INFO 行原文（打码后的选项列表逐项核对）+ `BOOT_OK` |

### W-l NSSM 形态下选项文件被删 / 换目录 / 断链（拒起三振退 0）

| | |
|---|---|
| 操作 | 服务正常后 `nssm stop ECATCore`；对 bat `AppEnvironmentExtra` 指向的路径做三变体（每个变体测完还原）：a) 删除 `core-java.opts`；b) 原位换成同名**目录**；c) 换成**断链**（`New-Item -ItemType SymbolicLink` 指向不存在目标；无符号链接权限则用 junction 指向已删目录）；每个变体 `nssm start ECATCore` 观察一轮 |
| 预期 | error 行（a=`core JVM 选项文件不存在: <路径>（已由 ECAT_CORE_JAVA_OPTS_FILE 指定，须存在）`；b/c=`core JVM 选项文件不是普通文件: <路径>`）→ 退避 1s/5s/15s 计失败 → 第 4 次 `CORE_FAILED … 连续失败 4 次超过三振上限 3` → supervisor 退 0，`nssm status` = `SERVICE_STOPPED` **不再被重拉**（`AppExit 0 Exit` 生效） |
| 取证 | 每变体的报错行 + `CORE_FAILED` 行原文 + 服务终态（三组各自取证） |

### W-m UTF-16 选项文件（PowerShell 5.1 `>` 生成形态；控制台手敲）

| | |
|---|---|
| 操作 | PowerShell 5.1 在部署根执行 `'a' > core-java.opts`（PS 5.1 的 `>` 缺省即 UTF-16——生产易踩形态；先备份原文件，测完还原）；控制台手敲 `java -jar … --supervisor` |
| 预期 | `[supervisor] … ERROR core JVM 选项文件不是 UTF-8 编码（疑似 UTF-16），请存为 UTF-8: <路径>`（字节层判定、解码前拒绝）→ 按启动失败计数三振（退避 1s/5s/15s，全程约 30s）→ supervisor 退 0，控制台形态无人重拉、进程自己退出 |
| 取证 | 报错行原文 + 退出前最后一条 `CORE_FAILED` 摘要行 | |

## 5. Windows 特有待证点（Linux 已证、Windows 待证——本包重点）

| # | 待证点 | 背景 | 取证方法 |
|---|---|---|---|
| ① | `nssm stop` 的 Ctrl+C 是否同时到达两个 JVM | NSSM 经 GenerateConsoleCtrlEvent 发控制台事件，supervisor 与 core 同挂一个控制台，两边应各自触发停机链：supervisor 走「停机 hook：发送 STOP」、core 同时走自身 hook——两边的停机日志都在，supervisor 的 STOP 为冗余（两路幂等只停一次） | W-c 的日志里**同时**有 supervisor hook 行与 core 自身停机编排行即证；若只有单边行，记录缺哪边 |
| ② | supervisor 被杀后 `AppKillProcessTree` 是否把 core 一并清掉 | Windows 侧预期是**硬杀、没有优雅窗**（设计 §8 已接受边界）；但也可能 core 先因 stdin EOF 自退（优雅）。两条路径最终态都对，要记录实际走了哪条 | W-e：观察旧 core 进程消失时刻与消失前最后日志（有无完整 `SHUTDOWN_SEQUENCE_COMPLETE`）；记录「树杀 / EOF 自退」结论 |
| ③ | 中文 Windows（代码页 936）下协议行是否仍正确 | 协议按 UTF-8 字节走管道，两端显式 UTF-8（stdin/stdout 编解码均 `StandardCharsets.UTF_8`，与系统代码页无关）；`-Dfile.encoding=UTF-8` 在服务启动行与 `core-java.opts` 两边都有 | W-a/W-b 的决策行、W-g 的中文路径在 UTF-8 编辑器下读 `core-api.log` 是否逐字正确；控制台 `type` 乱码仅是显示问题，不算失败 |
| ④ | 服务停止时 JVM 实际退出码 | Windows 无 systemd `SuccessExitStatus` 机制，退出码只进记录 | W-c：`sc query ECATCore` 的 WIN32_EXIT_CODE / 事件查看器，仅记录 |
| ⑤ | 带空格的部署根路径 | 旧版「`sun.java.command` 空格截断 → supervisor 启动即显式报错」机制已不存在：supervisor 侧 jar 定位走指针 current / 自身 CodeSource（URL→URI→Path 规范解码，带空格路径原样还原），`sun.java.command` 只用于收集 `--supervisor` 后透传参数（有损，不承载路径）。带空格路径能否跑通取决于壳层（NSSM 启动行参数拼接），实测以记录为准 | 建一个带空格目录装一份，观察能否正常起核、`RUN` 行 `jar=` 路径是否完整，取证后卸掉 |
| ⑥ | 开机自启 | bat 的 `Start SERVICE_AUTO_START` | W-f |
| ⑦ | 无钉服务形态下 supervisor 输出恒 UTF-8 | 4.1.1 起进程入口按 UTF-8 钉 stdout/stderr（重定向/管道判据 `System.console()==null`）；Linux 上以 `-Dfile.encoding=GBK` 模拟已证，**Windows 侧证据为零** | W-d 起各场景：UTF-8 编辑器读 `core-api.log` 中文逐字正确；`type`/`Get-Content` 乱码仅显示问题 |
| ⑧ | 控制台前台运行分支 | stdout 接终端时入口不钉（console 非 null），输出按控制台代码页（936 下中文显示正常）；stdout 是终端而 stdin 不是的少数形态会按 UTF-8 钉（936 控制台仅显示乱码，文件面正确） | W-j 等控制台手敲场景：记录输出显示是否正常中文并与当前代码页对照 |
| ⑨ | PowerShell 管道/重定向合流 | PS 5.1 管道按 `[Console]::OutputEncoding`（936）解码原生命令输出，java 写出的 UTF-8 字节会先被解成乱码再落盘 | `.\scenarios.ps1 … 2>&1 \| Tee-Object` 类用法前先设 `[Console]::OutputEncoding=[Text.Encoding]::UTF8`，对比设与不设的落盘差异 |

## 6. 结果回传方式

1. 每场景填 `result-template.md` 一行/一节：场景编号、**实测日志行原文**（复制粘贴，不要转述）、耗时（操作时刻→预期行出现时刻）、截图或日志片段文件名、结论 PASS/FAIL/阻塞、备注。
2. `scenarios.ps1` 每场景自动输出「预期 vs 实测」并追加写 `results-<时间戳>.txt`——跑完把这个文件连同 `result-template.md` 一起回传。
3. FAIL 或阻塞时**必须附**：完整场景时间段 `core-api.log` 片段（前后各多带 10 行）+ 当时进程清单（脚本输出里有）。不要凭记忆写「没看到那行」。
4. 判定纪律：执行不报错 ≠ 通过；每个场景的每一行预期都要逐行对上原文才算 PASS。

## 7. 结果判定注意（易踩的坑）

- **进程退出码数字**：W-a 预期里的 `进程退出码=1` 是 Windows `taskkill /F` 的典型值（Linux 上 `kill -9` 是 137）。判据是「**非 0 且非 21/25**」，具体数字以实测记录为准——这是待证点家族的一员，不是失败。
- **失败数与退避**：决策行的 `失败数=N 退避=Xms` 取决于此前 10 分钟内的失败史（稳定窗清零，`SupervisorPolicy.java:33`）。W-a 的 `失败数=1 退避=1000ms` 只在「干净跑满 10 分钟后首次杀」时成立。
- **BOOT_OK 可能要等 1-3 分钟**（集成加载），脚本默认等 240s；期间日志会滚动大量 core 正常输出，grep `[supervisor]` 前缀即可。
- **不要用 `taskkill /IM java.exe`**——机器上可能有其他 java 进程。一切 kill 前核对 CommandLine。
- **连续自愈测试要隔 10 分钟**，否则会撞上三振停机（那本身是正确行为，见 W-a 说明）。

## 8. Win7+ 兼容审查（逐 API）

结论先行：**supervisor 全部用 JDK 8 及以下 API，无 JDK 9+ API、无 JNI、无外部命令依赖**（唯一外部进程 = `java.home\bin\java.exe` 本身），Win7 SP1 + JDK8 上无已知不可用项。逐项：

| # | API / 能力 | 用途 | 依据（path:line） | Win7 判定 | 注意点 |
|---|---|---|---|---|---|
| 1 | `ProcessBuilder.Redirect.INHERIT`（stderr） | core 的 stderr 直通不经 supervisor | `Supervisor/CoreProcess.java:63` | 可用（JDK 7+） | NSSM 形态下「继承」落到 nssm 的重定向句柄 → core stderr 应汇入 `core-stderr.log`；Windows 实测待证（W-c 顺带看） |
| 2 | `Process.waitFor(long, TimeUnit)` | 限时等 core 退出（1s 轮询 / 110s 停机窗） | `Supervisor/CoreProcess.java:80-81`、`SupervisorShutdownHook.java:80` | 可用（JDK 8） | Windows 底层 WaitForSingleObject，Win7 原生 |
| 3 | `Process.destroy()` / `destroyForcibly()` | 卡死/超时强杀 | `Supervisor/CoreProcess.java:106-110` | 可用（JDK 8） | **Windows 上两者都 = TerminateProcess**（JDK8 on Windows 无 SIGTERM 语义）：kill() 的 destroy→5s 宽限在 Windows 实际是立即硬杀，HUNG/BOOT_TIMEOUT 场景预期 core 立即死、无优雅窗——与 W-a 的 taskkill 行为同构，属预期 |
| 4 | `URLClassLoader`（parent=null） | 引导层从当前 jar 加载 supervisor 实现 | `SupervisorBootstrap.java:199-200` | 可用（JDK 1.2+） | 无扩展依赖 |
| 5 | `ManagementFactory.getRuntimeMXBean().getName()` | 取自身 PID（"pid@host" 格式） | `Supervisor/SupervisorMain.java:168-172`、`Supervision/CoreSidecar.java:399-403` | 可用（JDK 1.5+） | HotSpot 系（含 Zulu 8）恒为 `pid@host`；解析失败会显式炸，不会静默错 |
| 6 | `java.home + bin\java.exe` | 用同一套 JDK 起 core | `Supervisor/CoreLaunchSpec.java:245-253`（`File.separator` + `os.name` 含 `win` 判定 → `java.exe`） | 可用 | java.exe 不存在显式报错 `java 可执行文件不存在: …` |
| 7 | 系统属性 `sun.java.command` / `java.class.path` | supervisor 收集 `--supervisor` 后的透传参数；core 端报自身 jar / 身份 | `Supervisor/CoreLaunchSpec.java:286-306`、`Supervision/CoreSidecar.java:399-416` | 可用（HotSpot 系属性，Zulu 8 具备） | 空格拼接的展示串、有损：supervisor **不再用它定位 core jar**（jar 走指针 current / 自身 CodeSource，URL→URI→Path 规范解码，带空格路径原样还原，见待证点⑤）；core 端 `-jar` 形态首段 = jar 路径，仅作上报 |
| 8 | 文件读取（仅 `core-java.opts`） | core JVM 选项（来源 = 文件 / 默认） | `Supervisor/CoreLaunchSpec.java:139-156`（取参规则）、`:209-242`（显式 UTF-8 解码，逐行，不按空白切分；BOM / UTF-16 字节层判定） | 可用 | 部署根无文件 = JVM 默认参数启动（WARN，不算失败）；显式指定缺失 / 非普通文件 / UTF-16 拒起并带路径，不静默 |
| 9 | `java.time.LocalDateTime` + `DateTimeFormatter.ISO_LOCAL_DATE_TIME` | 事件行时间戳 | `Supervisor/SupervisorLog.java:39` | 可用（JDK 8） | 本地时区 |
| 10 | 反射 + 线程上下文类加载器 | 薄壳分流（不引 logback 进 supervisor JVM） | `EcatLauncher.java:40-42`、`SupervisorBootstrap.java:199-206` | 可用 | — |
| 11 | `Runtime.addShutdownHook` / `Runtime.halt(int)` | 停机链 / 崩溃缝 | `Supervisor/SupervisorMain.java:102`、`:50-51` | 可用 | Windows 控制台事件（CTRL_C/CTRL_CLOSE）触发 hook——正是待证点① |
| 12 | `ProcessBuilder.environment().put` | 注入 `ECAT_SUPERVISOR=1` / `ECAT_RUN_ID` | `Supervisor/CoreProcess.java:64` | 可用 | — |
| 13 | 管道显式 UTF-8 编解码 | 协议行与 STOP 控制行 | `Supervisor/CoreChannel.java:91`（stdin 写）、`Supervisor/ProtocolReader.java:55`（stdout 读）、`Supervision/CoreSidecar.java:357`（控制行读） | 可用 | 与系统代码页无关——待证点③的机制依据 |
| 14 | 心跳 10s / 阈值默认 | HB 每 10s；60s 判 HUNG、180s boot、110s 停机、1s/5s/15s 退避、三振 | `EcatCore.java:276-279`、`Supervisor/SupervisorConfig.java:91-97` | 可用 | 阈值可经 `ecat.supervisor.*` 系统属性覆盖（本测试包不改） |

## 9. 脚本用法

```powershell
# 管理员 PowerShell（脚本只做识别/核对/HTTP 探测/按已核实 PID 终止，全部动作有打印）
powershell -ExecutionPolicy Bypass -File .\scenarios.ps1 `
    -ServiceName ECATCore `
    -ApiBase http://127.0.0.1:9999 `
    -SupervisorLog C:\ecat\logs\core-api.log `
    -NssmExe C:\ecat\tools\nssm-2.24\win64\nssm.exe `
    -Scenario A          # 单场景：A/B/C/D/E/F/G；-All 顺序跑 A→E（F/G 需人工配合，不在 -All 里）

# W-b 想全自动（免手工点页面）：
powershell -ExecutionPolicy Bypass -File .\scenarios.ps1 -Scenario B -AdminUser <用户> -AdminPass <密码> -SupervisorLog C:\ecat\logs\core-api.log
```

- 脚本兼容 Windows PowerShell 2.0+（无 CIM 时自动回退 WMI；HTTP 探测用 `HttpWebRequest`，401 视为存活）；兼容 PS5.1/7.x。
- 安全纪律（脚本内强制）：识别进程树靠「服务 PID → 子进程 `--supervisor` → 子进程 `-jar` 且非 `--supervisor`」；**任何 kill 之前打印目标 PID + 完整 CommandLine 并做二次核对**，核对不过即中止该场景；绝不按映像名杀。
- 结果文件：脚本目录下 `results-<时间戳>.txt`（追加式，场景级 PASS/FAIL + 预期/实测行）。
