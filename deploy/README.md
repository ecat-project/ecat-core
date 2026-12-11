# deploy/ · 部署形态与启动脚本

ECAT 三种部署形态的 JVM 配方、启动脚本与 Win2003 32 位服务化方案。
数字依据：部署形态资源评估（workspace `arch-review-20260815/16-deployment-profiles-and-win2003-32bit.md`，含修订四内存预算——2026-08-16 用户拍板：部署形态 = Edge+ADM 采集单机 2.5GB 方案）。

## 0 · 运行环境要求：UTF-8 locale（启动守护强制）

Java 把文件路径转成字节用的编码由进程 locale 在 JVM 启动时定死（`sun.jnu.encoding`）。非 UTF-8 时任何含中文等非 ASCII 字符的文件路径——安装目录、数据目录、用户上传的文件名——都会在运行期抛 `InvalidPathException`，代码无法规避（`-Dsun.jnu.encoding=UTF-8` 只救 java.nio 一半，`java.io.File` 的原生调用仍按真实 locale 编码）。Linux 容器默认 POSIX locale 即 ASCII，是最常见的踩坑点；Windows 不受影响（文件 API 走 UTF-16）。

因此 core 启动第一句跑启动前置检查（`com.ecat.core.Startup.StartupPreflight`，检查项在其中登记，后续新增环境要求只加检查不改 main）：路径编码非 UTF-8 **拒绝启动**，stderr 打印全部不合格项、各自的实际值与修法，**退出码 24**（STARTUP_FAILED 专指启动失败，受护形态下 supervisor 计入失败退避）。

| 部署方式 | 怎么保证 UTF-8 |
|---|---|
| 容器 | Dockerfile `ENV LANG=C.UTF-8`，或 `docker run -e LANG=C.UTF-8`（compose 里 `environment: LANG=C.UTF-8`）。不要依赖基础镜像"恰好"带了 LANG |
| systemd | 单元文件加 `Environment=LANG=C.UTF-8`；systemd 不读 `~/.bashrc`/`/etc/profile`，用户终端是 UTF-8 不代表服务是 |
| 裸 shell / 边缘脚本 | `export LANG=C.UTF-8`（本目录 `start-edge*.sh` 启动前确认；`locale` 命令可查当前值） |
| Windows | 无需处理 |

## 1 · 形态矩阵

| | Edge（纯采集） | Edge+ADM 采集单机 | Full（全量） |
|---|---|---|---|
| 定位 | 2c/1G 采集机 | 一台机同时采集 + ADM 落库 | 开发机/服务器全量 |
| 组成 | core + 通信（serial/modbus/tcp/http…）+ 设备集成 + logicdevice + ecat-core-api | 左者 + **ruoyi（ADM 硬依赖，不装 ruoyi 则 ADM 采集链整体失效）** + env-air-device-manager + 本地 PG + Redis | 全部集成（含 media / env-* 等） |
| 不装 | ruoyi、ADM、media、env-*；无本地数据库/Redis 依赖 | media、env-*（除 ADM） | — |
| 启动脚本 | `start-edge.sh` | `start-edge-adm.sh`（Win2003 服务化：`win2003/nssm-install.bat`） | 无脚本约束（开发机自然形态） |
| JVM 参数 | `-Xms512m -Xmx512m -XX:+UseG1GC -XX:MaxMetaspaceSize=96m -XX:ReservedCodeCacheSize=64m -XX:MaxDirectMemorySize=32m -Xss512k` | `-Xms768m -Xmx768m -XX:+UseG1GC -XX:MaxMetaspaceSize=128m -XX:ReservedCodeCacheSize=96m -XX:MaxDirectMemorySize=64m -Xss512k` | 堆 ≤1024m（32 位含 UI 上限），非堆配额同 Edge+ADM |
| 内存预算（32 位口径） | 整机 1GB 目标（堆 512m + 下调非堆配额 + OS） | OS 250 + PG 350 + Redis 80 + 堆 768 + 非堆 ~430 ≈ **1.88GB** → **2.5GB 可行 / 3GB 稳 / 2GB 不可行**（2GB 的正解是 UI 分机） | ≥3GB（32 位含 UI 单机的推荐最小值） |

> 预算表口径为修订四原文（瘦身 = 关 swagger + lazy init + Druid 收缩 + 线程省 ~100 后）；
> 若 ruoyi 侧数据库与 ADM 的 PG 分开部署，按评估文档 §2.1 另计 MySQL 最小配置 ~300MB。
> UI 分机方案（更优解）：Edge 采集机（本方案主角）+ 任意规格 UI 机装 ruoyi/ADM/media，两机经
> 既有 9999 core-api/SSE 通信，架构零改动——采集侧满足 1GB 目标的同时 UI 侧不受旧机约束。

## 2 · 怎么选形态

- **现场只有一台旧机且要 ADM 本地落库** → Edge+ADM（2.5GB 起，3GB 稳）。
- **纯采集 / 已有 UI 机或云侧** → Edge（1GB），UI 走分机方案。
- **内存只有 2GB** → 不要压参数硬塞（评估结论：必进 swap 拖死），改 UI 分机方案。
- **32 位 Win2003 目标机** → Edge+ADM 配方 + `win2003/`（三条实机门禁过后才算兼容成立）。

## 3 · 启动脚本怎么用

两脚本结构相同（差异只在 JVM 配方与形态注释）：

```
<部署根>/
├── ecat-core-<版本>.jar
├── deploy/                  # 本目录（脚本随仓库分发）
├── logs/                    # 日志（LOG_DIR 默认，可覆盖）
└── .ecat-data/              # core 运行数据（首次启动生成）
```

```bash
./deploy/start-edge-adm.sh                       # 前台参数全默认
ECAT_JAR=/path/to/ecat-core-<版本>.jar ./deploy/start-edge.sh   # jar 路径覆盖
JAVA_BIN=/opt/jre/bin/java LOG_DIR=/data/logs ./deploy/start-edge.sh
```

- 可配项（环境变量）：`JAVA_BIN`（默认 `java`）、`ECAT_JAR`（默认部署根下 jar）、`LOG_DIR`（logback 经 `-DLOG_DIR` 识别）、`PID_FILE`。
- **工作目录硬约束**：`.ecat-data` 是相对路径常量，core 按 JVM cwd 解析；脚本已 `cd` 部署根（脚本位于 `<部署根>/deploy/`，根 = 上一级）。手敲 `java -jar` 时同理，必须在部署根执行。
- 幂等：已有活实例（PID 文件命中）拒绝二次启动；残留 PID 文件自动清理。
- **停机**：`kill -15 $(cat ecat-core.pid)`——SIGTERM → shutdown hook → 状态持久化 + 任务收尾；勿 `kill -9`（丢状态）。编排层（systemd 等）直接发 SIGTERM 即可，其等待窗须 ≥ 停机编排总预算 100s（`CoreShutdown.TOTAL_BUDGET_MS`）+ ~10s JVM 退出余量，即 ≥110s（systemd `TimeoutStopSec`；Win2003 形态见 `win2003/nssm-install.bat` 的 `AppStopMethodConsole 110000`）——低于此值会在病态停机（多阶段同时卡死）时截断编排丢尾批。

## 4 · 安装集怎么改（integrations.yml）

安装集 = `<部署根>/.ecat-data/core/integrations.yml`，每集成一条 `groupId:artifactId` 记录：

```yaml
integrations:
  com.ecat:integration-ecat-common:
    enabled: true
    groupId: com.ecat
    artifactId: integration-ecat-common
    version: 3.0.0
    state: RUNNING
```

- **收安装集（做 Edge）**：把 ruoyi / media / env-* 条目删除或 `enabled: false`，对应 jar 从 `.ecat-data/integrations/` 移除；改完重启 core 生效。
- **注意 ADM 的连带关系**：装 env-air-device-manager 必装 ruoyi（ADM 启动期 fail-fast 硬依赖），且需要本地 PG + Redis。
- media 集成带 JavaCPP/FFmpeg native，32 位/小内存机一律不装。
- 集成的新增/升级走 core 的集成安装流程（UI/API），比手编 yml 可靠；yml 手改适用于裁剪。

## 5 · 日志目录结构（三通道 + 兜底）

`LOG_DIR`（默认 `<部署根>/logs`）下，logback 三通道预算（合计 cap 400MB，1GB 兜底）：

| 文件 | 内容 | 保留 / cap |
|---|---|---|
| `error.log` | 错误通道（WARN+，同签名 3s 窗口限频去重） | 90 天 / 100MB |
| `app.log` | 应用主通道（INFO+ 常规输出） | 30 天 / 300MB |
| *（诊断 DEBUG）* | 默认不落盘；临时排障 `-Decat.log.level=debug` 进 app.log，用完即关 | — |
| `core-api.log` | **启动脚本重定向的 stdout/stderr**：承接 logback 初始化前的启动输出、System.out 与 OOM 栈（其余通道看不到的兜底；追加模式，无自动轮转，必要时人工清） | — |

日志文件恒为 UTF-8：supervisor 入口在 stdout/stderr 被重定向时按 UTF-8 钉住（中文 Windows 服务形态下不再被转码成 GBK）。Windows 命令行查看：PowerShell 用 `Get-Content -Encoding UTF8`，`cmd` 的 `type` 前先 `chcp 65001`；PowerShell 5.1 的管道/重定向（`2>&1 | Tee-Object`、`| Out-File`、`>`）按 `[Console]::OutputEncoding`（936）解码原生命令输出，须先 `[Console]::OutputEncoding=[Text.Encoding]::UTF8`（或 `chcp 65001`）再起 java；直接在控制台前台运行（不经重定向）则按控制台代码页显示，属预期。

> 历史注记：原 `lifecycle.log` / `comm-health.log` 两通道随执行引擎退役（2026-08-28）删除，
> 断连可见性由各传输 SDK 的断连状态转移行承载；部署机上的旧文件可人工清理。

## 6 · 32 位注意（Win2003 目标，详见 `win2003/README.md`）

- **堆 ≤768m 的地址空间理由**：32 位进程用户地址空间默认 2GB，堆 + Metaspace + CodeCache +
  线程栈 + Direct + native 全挤在内，安全天花板 ~1.2-1.4GB。Edge+ADM 配方 768+128+96+64 + 栈/native
  之外已无多少余量；物理内存层面 32 位 Windows 也只见 ~3.3-3.5GB，整机投入 4GB 封顶。
- **线程 ≤100 纪律（生死项，非优化项）**：每线程栈 reserved 512k-1M 同样吃地址空间——
  32 位下硬上限 **100**、Edge 目标 **≤60**。现状参照：全量开发机实测 基线 482 → A 阶段后 328；
  B 阶段已落地的收敛项（调度 v2 表轮引擎万级任务零线程增长、serial 超时合并表轮 25→0、
  无名/池线程归因减半）尚未出整机复测快照——**Win2003/Edge 上线前以目标安装集的
  system_health 实测线程数 ≤100（Edge ≤60）为准**，超了先查安装集是否混入 media/env-*。
- G1 在 32 位 client VM 的可用性属实机门禁项（T1.2），过门禁前不视为已验证。

## 7 · supervisor 形态（`--supervisor`，带守护）

`java -jar ecat-core.jar --supervisor` = **supervisor 形态**：一个 `-Xmx16m` 薄壳 JVM（supervisor）
拉起并看护真正的 core JVM——core 崩溃自动重起、卡死强杀、三振等人工；jar 本身不变，不带标记
（`java -jar ecat-core.jar`）= 纯 core 形态，与今天一字不差。守护机制、协议与边界详见
`src/main/java/com/ecat/core/Supervisor/README.md`（随代码版本管理）。

**三种壳**（守护逻辑不依赖任何壳，模板都在本目录）：

| 壳 | 文件 | 要点 |
|---|---|---|
| systemd | `ecat-core.service` | `KillMode=control-group`（supervisor 崩溃时孤儿 core 可优雅停）+ `TimeoutStopSec=130` + `StartLimitIntervalSec=300`/`StartLimitBurst=5` + `SuccessExitStatus=143 75` + `Restart=on-failure` |
| NSSM（Win2003） | `win2003/nssm-install.bat` | 启动行 `--supervisor`；`AppExit 0 Exit`（不设则 NSSM 对退出码 0 同样重拉，「等人工」失效）+ `AppExit Default Restart` + `AppStopMethodConsole 110000`；`AppEnvironmentExtra` 指向 `core-java.opts`；树杀保持默认 |
| 脚本后台 | `start-supervisor.sh` | `nohup setsid`；PID 文件记 supervisor；无人替 core 发信号，优雅停机全靠 supervisor 的 STOP |

**core JVM 选项**：放部署根 `core-java.opts`（每行一个完整选项，`#` 注释），路径由环境变量
`ECAT_CORE_JAVA_OPTS_FILE` 指定（缺省 = 部署根下的 `core-java.opts`，全空白视同未设置）。示例
文件 = Edge 配方；其他形态按 §1 矩阵改数值（Win2003 = Edge+ADM 768m 配方并补 `-DLOG_DIR`）。
部署根有可读普通文件 → supervisor 每轮逐行读取（UTF-8）并在 `RUN` 行之前打一行来源（选项值
打码；例外：core 的 JVM 拒绝某个选项时会把该选项原样回显到同一日志，带口令的参数写错会在这里
露出——选项文件里不要放明文口令）；部署根没有该文件 → core 以 JVM 默认参数启动，打一行 WARN 提醒（不算失败，生产部署
请提供该文件）。显式指定了路径而路径字符串非法、文件不存在或不是普通文件（目录 / 断链）、或文件是 UTF-16
编码 → 拒起：解析失败一律按启动失败计数，退避 1s/5s/15s 后第 4 次 `CORE_FAILED` 退 0 等人工
——不存在「退 1 被壳重拉」（NSSM 对 0 不重拉；systemd `Restart=on-failure` 同样不拉、
StartLimit 不消耗）。绝不静默裸起。supervisor 形态停机时间账（单一预算）：hook 入口取一个截止时刻，「有界等主循环
收尾」与「等 core 退出」共用同一份 ≤110s——先等用掉多少、后等只剩多少，上界不翻倍；
+ kill 宽限 5s + 强杀等待 5s + 泵收尾 2s = 122s，加 JVM 退出余量 → `TimeoutStopSec=130`。
部署前在目标机 `systemd-analyze verify deploy/ecat-core.service` 核一次——`StartLimit*` 位于
`[Unit]` 段，旧 systemd 的兼容性未在本次验证范围内。

**停机语义**：停机入口只对 supervisor 发信号（`kill -15` / `systemctl stop` / NSSM stop）→
supervisor 停机 hook 向 core 的 stdin 写一行 `STOP` → core 走自身停机编排（预算 100s）退出 →
supervisor 收尾退出。等不到才强杀（丢日志换活性）。绝不用 `kill -9` 打 supervisor——丢整条
优雅停机链。

**supervisor 退出码**（壳据此决定拉不拉）：

| 码 | 语义 | 壳行为 |
|---|---|---|
| 0 | 有意停止（三振等人工 / core 请求停机 / core 自判不可恢复） | systemd `Restart=on-failure` 不拉；NSSM 必须显式 `AppExit 0 Exit` 才不拉（默认对 0 同样重拉，「等人工」会失效）。原因看 core-api.log 的 `[supervisor]` 行 |
| 1 | supervisor 自身故障（配置非法 / 杀不动的 core 无法处置） | `Restart=on-failure` / NSSM `AppExit Default Restart` 重拉；反复失败由 systemd StartLimit 收口 |
| 75 | 换代让位（切换成功且新核要求的 supervisor ABI 高于本实现：本实现退 75 让壳强制重拉，引导层从新 jar 加载新实现） | 强制重拉（`RestartForceExitStatus=75`），从新 jar 加载新实现 |
| 143 | SIGTERM 正常停（JVM 默认码） | 算正常停止 |

**排障**：`[supervisor]` 事件行与 core 日志共写 `core-api.log`（脚本 / NSSM）或 journal
（systemd），一行一事件（启动、RUN、BOOT_OK、EXIT 宣告、决策、强杀、三振），一眼可分。

### 7.0 · 升级与回退（core 本体，须守护形态）

core 本体经管理台成组升级：**平台件必须单独成批**（B1 拒绝混批），且只有 supervisor 形态
受理（纯 core 形态 exit 后无人换核）。流程：core-api 下载新核校验 → 发 `SWITCH` → core
宣告退出 → supervisor 翻「当前 jar」指针起新核 → BOOT_OK 三方校验（jar / 版本 / 摘要）
一致即成功；新 supervisor 实现随新 jar 下次重启生效，目标要求更高 ABI 时切换成功后退 75
让壳换代。

**失败路径**（对使用者的行为面）：

| 情形 | 行为 |
|---|---|
| 新核起不来（验证失败 / 新核启动失败） | 自动回退：翻回 previous 起旧核，经 stdin 告知「上次切换失败」，旧核作废该计划——自动安全网不经人工 |
| previous 不可用（为空或文件已不在） | 退到**安装件自身**（指针 current ← 安装件） |
| 指针落盘反复失败（重试退避 1s/5s/15s ×3 仍失败） | 打 `ROLLBACK_BLOCKED` 日志行后 supervisor 退 **0** 等人工——退 1 会被壳无限重拉，绝不带坏指针静默重起 |
| 切换发起失败（校验不过 / 无法发起） | core-api 当场自动作废计划（原因入台账与 state.yml），无需人工 |
| 切换在途时人工回退 | 队列页**显式拒绝**（REJECTED，原因点名在途计划）——避免「计划记回退终态而排定重启照常执行」的账实分裂 |
| 计划悬挂（停在 LOADING 但切换未实际发生，如发起后进程死亡重启） | 队列页**作废放行**（VOIDED → CANCELLED 留台账，零已提交变更），升级可重新发起 |

**坏指针留痕**：指针损坏时引导层把原文件改名为 `<原文件名>.corrupt-<epochMillis>` 后重写
指针——`.corrupt-*` 文件由运维按需清理，引导层不做删除。

**指针文件**：默认 `<部署根>/.ecat-data/supervisor-pointer.properties`，`-Decat.supervisor.pointer=<路径>`
可改。使用面只读认知即可，**不要手改**（编码按 `Properties` 规范 ISO-8859-1，手写 UTF-8
非 ASCII 会被读成乱码按损坏处理）：`current`/`previous` = 当前与上一版 jar 路径（+
`currentVersion`/`previousVersion`）；`startSeq`/`bootOkSeq`/`startedAt`/`fastFails` = 引导层
换代记账；`switchState`（NONE/VERIFYING）+ `switchTargetVersion`/`switchPlanId`/`switchRequiredAbi`/`switchTargetSha256`
= 切换验证态五键（一个整体，状态在而键缺 = 指针损坏）。

**`ecat.supervisor.*` 可配项一览**（系统属性，默认即生产值；非法值启动即抛
IllegalArgumentException，不静默回退；键名只增不改名——`-D` 留在 drop-in / AppEnvironmentExtra
里不随 jar 换代）：

| 属性 | 默认 | 含义 |
|---|---|---|
| `hbStaleMs` | 60000 | 心跳停滞阈值：超时判 HUNG 强杀 |
| `bootOkTimeoutMs` | 180000 | 等 BOOT_OK 超时：超时按 STARTUP_FAILED |
| `stopTimeoutMs` | 110000 | 优雅停机等 core 退出上限（core 预算 100s + 余量） |
| `killGraceMs` | 5000 | destroy 后宽限，到点 destroyForcibly |
| `backoffMs` | 1000,5000,15000 | 崩溃重起退避表（长度必须 = maxRestarts） |
| `maxRestarts` | 3 | 三振上限（≥1） |
| `stableUptimeMs` | 600000 | 稳定窗：BOOT_OK 后连续运行满此时长失败数清零 |
| `rollbackRetryBackoffMs` | 1000,5000,15000 | 回退落盘失败重试退避（恰 3 项） |
| `pollIntervalMs` | 1000 | 退出轮询节拍（≥100ms，测试缝） |
| `haltAt` | —（空） | 崩溃缝测试钩子（INIT 时 halt(70)），生产勿用 |
| `pointer` | 部署根 `.ecat-data/supervisor-pointer.properties` | 指针文件路径（引导层消费） |
| `installer` | — | 安装件 jar 位置（引导层注入，无 previous 回退的底座） |

core 侧配套：`ecat.sidecar.hbIntervalMs`（心跳节拍，默认 10000，停滞阈值应保持其 2.5 倍
以上余量）。测试缩节拍配方见 §7.1。

### 7.1 · 主机自测（systemd --user）

`selftest-supervisor-systemd.sh <jar 路径>` 用**真 jar** 在本机 `systemd --user` 瞬态单元里验证
supervisor 的生产壳语义：部署根为 `mktemp -d` 临时目录（含 jar 拷贝与按需缩阈值的
`core-java.opts`），unit 属性照本目录 `ecat-core.service`（`RestartSec=2`、`TimeoutStopSec=40s`
为测试缩短值，生产 5s/130s）。前置：Linux + `systemd --user` 可用 + JDK 8。

```bash
./deploy/selftest-supervisor-systemd.sh /path/to/ecat-core-<版本>.jar
```

| 场景 | 生产语义 |
|---|---|
| U1 启动 | `[supervisor]` 启动行 → RUN → BOOT_OK → unit active；进程树恰两个 java（supervisor 主 PID + core 子进程） |
| U2 崩溃自愈 | `kill -9` core → 决策行（UNCLASSIFIED 计失败）→ 退避后新 core BOOT_OK；壳全程不知情（NRestarts 不变、unit 仍 active） |
| U3 优雅停机 | `systemctl stop` → hook「发送 STOP」→ core `SHUTDOWN_SEQUENCE_COMPLETE` 经管道转发到达，无强杀记号；单元终态 inactive + Result=success（正常停，非 failed） |
| U4 supervisor 被杀 | `kill -9` supervisor → `KillMode=control-group` 对 cgroup 余下 core 发 SIGTERM 优雅停 → `Restart=on-failure` 在 RestartSec 后重拉 → 新 core；采样器时间线证明新旧 core 无重叠；NRestarts +1 |
| U5 三振不重拉 | core JVM 必败（`-Xmx1k`）→ 恰 4 次失败评估、退避 1s/5s/15s 逐项核对 → `CORE_FAILED` 摘要 → supervisor 退 0 → 单元 inactive、NRestarts=0（等人工，壳不重拉） |
| U6 卡死 | `kill -STOP` core → hbStaleMs 后判 HUNG 强杀（不读宣告）→ 退避重起新 core（可选项，前五项全过才跑） |

细节约定：supervisor 阈值经 `ecat.supervisor.*` 缩短（hbStaleMs=5s / bootOk=60s / stop=15s /
killGrace=1s，退避表保持生产 1s/5s/15s 不缩——U5 的断言对象就是这张表）；core 侧心跳节拍经
`ecat.sidecar.hbIntervalMs=2000` 同步缩短（生产 10s），保持 hbStaleMs 为心跳周期 2.5 倍余量。
每次动作前记日志偏移量，断言只认其后新行（防旧行假 PASS）；进程识别 = 单元主 PID（supervisor）
+ 其子进程中「含 `-jar` 且不含 `--supervisor`」者（core），动手前打印并核对命令行。原始日志
（unit.log / 采样器时间线）留存于脚本打印的证据目录；退出码 = FAIL 数。

**已知平台收场形态（非 ecat 缺陷，Temurin 8 × systemd 255 --user 实测）**：`systemctl stop`
下 supervisor JVM 以 `CLD_EXITED(0)` 收场（0 = 决策层按 core 请求停机评估的合法退出码表条目），
手动 `kill -15` 则为 `CLD_KILLED(143)`；无 ecat 代码的最小 JVM 同机同形复现，故 U3 对退出码收
`{0,143}` 两值——两者对壳同为「正常停止」，`Result=success`、单元 inactive 的生产语义不受影响。
本机未复现出 `SuccessExitStatus=143` 的收编路径（143 形态只在手动 kill 下出现，且那是
CLD_KILLED，本就不经 SuccessExitStatus）。

**没覆盖的**：NSSM / Windows Ctrl+C 双达形态；退出码 75 的换代重拉；生产 130s 停机窗（测试缩为 40s + stopTimeoutMs=15s，长预算下的强杀兜底路径
只有 U6 的 HUNG 变体）；`StartLimit*` 启动限流。
