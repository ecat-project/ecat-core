# ecat-core supervisor（守护进程）设计

> 本包的设计总览：原理 → 结构 → 协议 → 流程 → 形态 → 边界。随代码一起版本管理；实现与本文件不一致时，以本文件为准并当即修正本文件。
>
> 状态（2026-12-06）：P0「守护与契约」与 P2「升级切换链」均已实现。类级契约细则、决策台账与 PoC 证据不属仓内资产，本文件自成一体。

## 0. 目标

ecat-core 自带守护进程，支撑三件事：①系统组件升级 ②core 自身升级 ③core 异常退出后存活。
守护 JVM（supervisor）由服务管理器或脚本启动，它启动并看护 core JVM。P0 只做守护与契约，独立发版、独立于自升级；P2（自升级切换）在这里只定契约与流程。

## 1. 原理（每条都是被实测逼出来的）

**1.1 两层监护，各管一件事。** 服务管理器（systemd / NSSM）是「哑壳」：只会「进程没了就拉起」，读不到退出原因、看不出卡死、不会换 jar。supervisor 是「聪明守护」：知道 core 为什么退、该不该拉、要不要换。所以 supervisor 必须是服务管理器盯住的那个长活进程——早先让壳盯 core 第一进程、core 再自生守护的方案（托孤），在 systemd 与 NSSM 下都是无限重启。

**1.2 通信走管道，不落盘。** 需要活过进程的东西只有一样：「当前该起哪个 jar」（P2）。心跳、boot-ok、退出原因、停机指令都是「说完就没」的信号，没有理由写闪存（周期性 fsync 心跳对工业闪存是写放大）。supervisor 与 core 之间现成就有管道——`ProcessBuilder` 起子进程时给的 stdin / stdout / stderr。

**1.3 stdout 不能挪用，只能透明转发。** core 的 logback 有控制台 appender 写 `System.out`，`ShutdownLog` 直写 stdout，启动打印、集成和第三方库也往 stdout / stderr 写，这些目的地一个都不能变。所以协议行混在 stdout 里，靠「换行 + 行首控制字符 `\u0001`」区分，其余行原样转发。字符集契约：服务形态（stdout/stderr 被重定向或接管道；判据 `System.console()==null` ⇔ stdin 或 stdout 任一非交互终端）下 supervisor 入口把两条流按 UTF-8 钉住（`SupervisorBootstrap.pinRedirectedStdStreamsToUtf8`，挂在单参 bootstrap 生产入口），事件行与转发行落点恒为 UTF-8；「与 core 侧一致」以行内容为准（readLine 归一换行），core 侧 UTF-8 依赖部署配方 `-Dfile.encoding=UTF-8`（logback 控制台 appender 未设 charset）。core 继承的 stderr 是 core 自己写出的字节，原样透传，不在本契约内。控制台前台运行保持控制台编码显示；stdout 是终端而 stdin 不是的少数形态也按 UTF-8，936 控制台仅显示乱码（JDK 22 起 `System.console()` 恒非 null，届时该钉失效）。

**1.4 退出靠宣告，不靠退出码。** 退出码只有 8 位，且 JVM 只在 `System.exit(n)` 时能控制它——SIGTERM 触发的停机固定退 143，hook 里改不了。core 退出前先在管道里宣告 `EXIT reason=… code=… message=…`，首写胜出；进程实际退出码只进日志。

**1.5 意图优先于宣告。** supervisor 主动去杀 core（卡死）时，core 的 hook 可能来得及写出 25「请停机」——那是被打出来的，不是运维要停。supervisor 只在「core 自己退出」时采信宣告；自己动手的按自己的意图解释。

**1.6 优雅停机写 STOP，绝不 destroy。** JDK 8 下 `Process.destroy()` 立刻关闭双向管道，core 停机日志全丢、宣告读不到。优雅路径是往 core 的 stdin 写一行 `STOP`，由 core 自己走 hook 退出；`destroy` / `destroyForcibly` 只留给卡死和超时强杀。

**1.7 一个 jar 两种角色，入口必须是薄壳。** `EcatCore` 有静态 logger，类静态初始化先于 `main()`，分流写在它里面就已经把 logback 带进 supervisor JVM。所以 jar 的 Main-Class 换成零依赖的 `EcatLauncher`，按参数分流，用到 `EcatCore` 时反射加载（取方法不触发初始化，invoke 才触发）。

**1.8 supervisor 换代靠引导层，不靠热换。** 运行中的 JVM 换不了自己的代码；壳从固定路径启动 supervisor（Windows 上运行中的 jar 连覆盖都不行）；旧 supervisor 想「交棒」会被壳清整组、管道句柄也传不过去。可行解：安装件里几十行「引导层」永不升级，每次 supervisor 启动时从「当前 jar」加载 supervisor 实现——core 升级翻转指针后，下次重启自然用上新实现；新 core 需要新 supervisor 行为时，旧 supervisor 切换成功后自请求壳重拉（多一次 core 重启）；新实现连续快速失败则引导层翻回旧 jar。

## 2. 结构

```
systemd / NSSM / 脚本
  └─ java -Xmx16m -jar ecat-core.jar --supervisor      ← 壳盯这个（长活）
       │  EcatLauncher.main → SupervisorBootstrap（父置空类加载器按名加载实现）→ SupervisorMain → SupervisorLoop
       │
       │   stdin  ──── STOP ───────────────────────▶│
       │   stdout ◀─── 协议行（RUN/HB/BOOT_OK/EXIT/SWITCH）──│  其余行原样转发
       │   stderr（直通，不经 supervisor）────────────────▶│  日志照旧
       └─ java <core JVM 选项> -jar ecat-core.jar        ← core，ECAT_SUPERVISOR=1
            EcatLauncher.main → 反射 EcatCore.main
            CoreSidecar：HB 线程 · stdin 读线程 · 宣告 · markBootOk
```

| 角色 | 类 | 干什么 |
|---|---|---|
| 通道 | `CoreProcess` `CoreChannel` `ProtocolReader` | 起子进程、持有三条流、泵线程切行转发 |
| 协议 | `Protocol/ProtocolCodec` `Protocol/ExitReason` `Protocol/ControlLine` | 两侧共用的编解码与契约类型，只依赖 `java.*` |
| 判定 | `ExitDeclaration` `TerminationCause` `HeartbeatWatchdog` `BootOkAwait` | 宣告是什么、是否 supervisor 主动终止、心跳停没停、启动完成没 |
| 决策 | `SupervisorPolicy` `BackoffSchedule` `UpgradeSwitch` | **纯函数**：(宣告, 连续失败数) → 重起 / 停 / 切换；1s / 5s / 15s。`UpgradeSwitch` = 切换状态机（翻转 / 回退结果 `RollbackResult` / 启动续验判定 `ResumeDecision`） |
| 主体 | `SupervisorMain` `SupervisorLoop` `SupervisorShutdownHook` `SupervisorLog` | 入口、状态机（唯一持状态的线程）、收信号后停 core 再退、`[supervisor]` 事件行；起核前打一行 JVM 选项来源 |
| 规格 | `CoreLaunchSpec` | core 启动规格装配：解析选项文件并判定来源（文件 / 默认），解析失败显式炸带路径 |
| 入口 / 引导（冻结） | `EcatLauncher` `SupervisorBootstrap`（包根） | 分流；`--supervisor` 时从当前 jar 加载 supervisor 实现 |
| core 端 | `Supervision/CoreSidecar` | 受护模式下报 RUN、发心跳、读 STOP、宣告退出 |

**目录与依赖**（一级包对齐仓内 PascalCase 惯例）

```
src/main/java/com/ecat/core/
├─ EcatLauncher.java                   jar 入口薄壳（与 EcatCore 同级）
├─ SupervisorBootstrap.java            冻结引导层：从当前 jar 加载 supervisor 实现
├─ Supervisor/                         supervisor 进程代码（零 core 依赖）
│  └─ Protocol/                        两侧共享的纯协议，只依赖 java.*
└─ Supervision/                        core 端受护代理：CoreSidecar
```

依赖方向是一个 V：`Supervision → Supervisor.Protocol ← Supervisor`——core 进程与 supervisor 进程只通过协议类型耦合。由 ArchUnit 四条锁死：

1. `Supervisor..`（`Supervisor.Protocol..` 除外）不依赖 `com.ecat.core..` 其他包，不依赖 slf4j / logback / fastjson / Spring
2. `Supervisor.Protocol..` 只依赖 `java.*`
3. `Supervision..` 只依赖 `Supervisor.Protocol..` 与包根的 `EcatCore`
4. `EcatLauncher` 不直接引用 `EcatCore`（只依赖 `SupervisorMain` 与反射）

不拆 Maven 模块：单一制品是既定部署前提，隔离靠规则而不是编译边界。supervisor 端常驻约 25–26MB。

## 3. 协议（契约，冻结）

```
core → supervisor（stdout，行首 \u0001）              supervisor → core（stdin）
  RUN     runId pid jar version         启动时一次      STOP        请你优雅退出
  HB      ts                            每 10 秒       （EOF）      supervisor 死了 → core 自己退
  BOOT_OK runId jar version bootMs      启动完成
  EXIT    reason code message           退出前一次（首写胜出）
  SWITCH  targetJar sha256 version planId supervisorAbiRequired   P2 升级请求
```

- 宣告与码固定配对：RESTART_REQUESTED=21 · SWITCH_CORE=22 · UPGRADE_ROLLBACK=23 · STARTUP_FAILED=24 · SHUTDOWN_REQUESTED=25 · FATAL_UNRECOVERABLE=27；无宣告 = UNCLASSIFIED。
- `SWITCH.version` 三方一致才算切换成功：core-api 发起前核「下载坐标版本 == 新 jar manifest 版本」；supervisor 翻指针前自己开 jar 核 manifest；新核 `BOOT_OK.version` 与之相等且 `jar == targetJar`。版本真相源 = fat jar manifest 的 `Implementation-Version`。
- `SWITCH.supervisorAbiRequired` 与目标 manifest 的 `Ecat-Supervisor-Abi` 必须一致；manifest **缺失或非正整数在校验期即拒绝**（对 supervisor 的兼容性无从判定/声明值非法的包不进切换链）。目标要求的 ABI **≤ 运行中 supervisor = 兼容，照常切换**（低不是拒绝理由）；高于运行中 → 切换成功后退 75 让壳重拉换代。
- 演进规则：只增不改不复用；未知消息忽略、未知 reason 名按 UNCLASSIFIED（新 core 遇旧 supervisor 的安全默认）。

## 4. 流程

**① 开机**：壳 → `EcatLauncher` → `SupervisorMain` 先装 shutdown hook（任何耗时动作之前）→ 读 core JVM 选项并打一行来源（每轮都做，`RUN` 行之前；取参规则见 §5「core JVM 选项取参规则」）→ `runId=UUID` → 起 core（stdin / stdout = PIPE，stderr = INHERIT）→ 启泵。core 的 `CoreSidecar` 报 RUN、起心跳线程与 stdin 读线程 → preflight → 装配 → 加载集成 → `runPostLoadPhase` → BOOT_OK → 装 hook → 常驻。supervisor 收到 BOOT_OK（runId 对得上）→ RUNNING；180s 没等到按 STARTUP_FAILED。

**② 运行中**：core 每 10 秒一行 HB；supervisor 只记「最近一条心跳何时到」。core 的日志经泵原样转发，`core-api.log` 只多出 `[supervisor]` 事件行。

**③ 运维 stop**（`systemctl stop` / `nssm stop` / `kill -15 supervisor`）：信号到 supervisor → hook 置 `stopping=true`（此后一切评估停止）→ 往 core stdin 写 STOP → 等 core 退出 → 超时才 `destroyForcibly` → supervisor 退出。SIGTERM 落在 loop 不可中断的起进程调用里也不怕：hook 有界等主循环结束再重读句柄（这段等待与等 core 退出共用同一份预算，见下），刚拉起的 core 照样收到 STOP。服务管理器形态下 core 会同时收到壳的信号（SIGTERM / Ctrl+C）和 STOP，两路幂等只停一次。时间账（单一预算）：hook 入口取一个截止时刻，「有界等主循环收尾」与「等 core 退出」共用同一份 ≤110s（core 停机预算 100s + 余量），先等用掉多少、后等只剩多少；+ kill 宽限 5s + 强杀等待 5s + 泵收尾 2s = 122s，加 JVM 退出余量 = `TimeoutStopSec=130`；JVM 退 143 由 `SuccessExitStatus=143` 算正常停。

**④ core 崩溃**：`kill -9` core → 没有宣告 → supervisor 等到进程退出 → UNCLASSIFIED → 稳定运行满 10 分钟则失败数清零 → 失败数 +1 → 退避 1s → 新 runId 重起。壳全程不知道（主 PID 一直活着）。

**⑤ 三振等人工**：失败 → 1s → 重起 → 失败 → 5s → 重起 → 失败 → 15s → 重起 → 第 4 次失败 → supervisor 打 `CORE_FAILED` 日志行 → `exit(0)`。壳不重拉（退 0 = 有意停）；原因看服务日志，不设文件。清零只认「BOOT_OK 后连续运行 ≥10 分钟」。

**⑥ 卡死**：60 秒没收到 HB → 判 HUNG → `destroy()` → 5s → `destroyForcibly()` → 不读宣告（core 若写 25 也按 HUNG）→ 计失败 → 退避重起。抓不到「停机 hook 卡死」（hook 跑着时心跳线程照跳）——core 已宣告退出却在停机预算（110s）内不死时，loop 强杀并**按已宣告评估**（宣告先于 supervisor 动手，是 core 自己的意思；如宣告 21 则照常立即重起）；运维 stop 场景同账由 ③ 的 hook 超时强杀兜底。

**⑦ supervisor 自己崩了**：Linux（`KillMode=control-group`）systemd 给孤儿 core 发 SIGTERM → core 优雅停机，同时 core 读到 stdin EOF 也自退（双保险）→ cgroup 清空后 5 秒 → 新 supervisor → 起新 core。Windows（NSSM）`AppKillProcessTree` 直接树杀孤儿（硬杀，没有优雅窗，接受）。脚本 / 终端形态没人管 supervisor（脚本可 `while true` 包一层）；core 靠 EOF 自退，不留孤儿。这就是不设锁、不做排水的底气。

**⑧ 升级 core 本体（P2，已实现）**：core-api 下载新核暂存 → 核「坐标版本 == jar manifest 版本」→ 发 `SWITCH targetJar sha256 version planId` → `restartSystem(SWITCH_CORE)`；core 宣告 `EXIT reason=SWITCH_CORE code=22` → 退出；supervisor 校验 sha256 与 manifest 版本 → 翻「当前 jar」指针（原子，留 previous，目标摘要一并落指针 `switchTargetSha256`）→ 起新核 → BOOT_OK 的 jar、version 都与 SWITCH 一致 ≤180s 即成功；失败则翻回 previous 起旧核，经 stdin 告知「上次切换失败」，旧核作废计划。升级其他集成不走这条：core-api 自己换好集成 jar，`restartSystem(RESTART_REQUESTED)` → 宣告 21 → supervisor 用同一个 core jar 重起。

**入队门（B1 与 switchToCore 的双面把关）**：平台计划（core 坐标）走队列 B0→B1 时，B1 校验受护形态、禁降级/同版本空操作、暂存核 jar 落盘完整性、manifest 必须声明正整数 ABI；core-api 入队后**直接发起切换**（`switchToCore`，计划从 PENDING 直达 LOADING）同样必须过这套校验（core 侧准入门，与 B1 同判据）——不过则计划作废（CANCELLED，原因进台账与 state.yml），不进切换。**B1 拒绝混批**：同一计划既含平台件又含集成件 → 整计划拒绝，原因「平台件须单独成批」（两套校验面互相不可达，同批必有一面失守）。

**验证期目标完整性复核**：指针 `switchTargetSha256` 记录翻指针时的目标摘要；VERIFYING 期间**每次起核前**（验证轮 + supervisor 重启后的启动续验）重算目标 jar 摘要比对——「校验通过到进程启动之间目标被同版本异内容替换」走回退路径（含 CONTEXT 失败告知），绝不把被替换过的字节码拉起来验证。

**台账改判（回退告知对账）**：旧核判定窗收到 `CONTEXT lastSwitch=FAILED planId=X`——X 是 LOADING 中的计划（常规失败路径）或 X 是已 COMPLETE 的平台计划（新核先标 COMPLETE、之后才回退）→ 都按 ROLLED_BACK 收场；计划号对不上/未知 → 忽略不抛（告知一次性消费，防陈旧告知误伤后续计划）。

**人工回退与作废**：平台计划的回退执行体只有 supervisor（新核启动失败自动翻回 previous 并告知旧核，自动安全网不由人工触发）；队列页人工回退按「切换是否在途」分流——在途（发起段置位的进程内标记在）显式拒绝，人工「快照还原」触不到换核面，受理会造成「计划记回退终态而排定重启照常执行」的账实分裂；悬挂（停在 LOADING 但切换未实际发生：发起段中途进程死亡重启后标记自然消失、队列链直推）则作废放行（CANCELLED 留台账，零已提交变更，升级可重新发起）。切换发起失败由系统当场自动作废（原因「平台切换发起失败，计划作废：<原因>」入台账与 state.yml，异常原文回传发起方），无需人工。

**回退的显式三态**：切换失败回退的结果是显式结果类型（`UpgradeSwitch.RollbackResult`），loop 按态行动——①翻回 previous（起旧核 + CONTEXT）；②无可用 previous（为空或文件已不在）→ 退到**安装件自身**（引导层经系统属性 `ecat.supervisor.installer` 注入的引导层所在 jar，指针 current ← 安装件 + CONTEXT）；③指针落盘失败/安装件不可定位 → 按 1s/5s/15s 重试三次（装配期同口径），仍失败打 `ROLLBACK_BLOCKED` 日志行后退 **0 等人工**——退 1 会被壳无限重拉（NSSM 无启动限流），绝不在「指针仍指向坏目标」的盘面上静默重起。两条回退路径都写「翻回形态」（档案保留、VERIFYING），档案等旧核 BOOT_OK 后清。

切换成功后，若新 jar 要求的 supervisor ABI 高于运行中的 supervisor，旧 supervisor 退专用码 75 让壳重拉自己，引导层从新 jar 加载新实现后再起一次 core；新实现若连续 3 次快速失败（起来没到 BOOT_OK 就退），引导层把指针翻回 previous，旧实现与旧 core 回来。

**引导层容错底线**：①坏指针（Properties 解析失败——含手改路径撞上 UTF-16 转义、路径字符串文件系统收不下（Linux 的 NUL / Windows 保留字符）、必填键缺失、验证态五键不齐）一律在指针读取期按「指针损坏」处理、回退安装件自身，坏文件**改名留痕**（`<原文件名>.corrupt-<epochMillis>`）防下次记账覆盖现场，改名失败只 stderr 留痕不拒起；`.corrupt-*` 由运维按需清理，引导层不做删除。②引导层快速失败翻回**只翻 current/previous**，切换档案三键（目标版本/计划号/目标摘要）齐才置回 VERIFYING——下代实现启动续验先核对「运行实现就是指针 current 所指」：不等 = 目标在位但它的 supervisor 实现加载不了（目标未经本代校验），先做完整性复核再按验证失败回退；相等再看版本：manifest 版本 ≠ 留存目标版本 = 目标已被翻回，给将起的核补发 `CONTEXT lastSwitch=FAILED planId=<留存计划号>`，**档案等旧核 BOOT_OK 后才清**（告知写入与核读到之间崩溃时，重启续验再补发一次，重复无害；普通回退路径与续验补发路径同一套档案语义）。**档案未清前每一颗起的核都带告知重发**（重发幂等），只认收到告知的那颗核（= 走到 BOOT_OK 的那颗）的 BOOT_OK 清理——SWITCH 校验拒绝置的启动上下文同样由 BOOT_OK 收口，不会变成存活期内的永久陈旧告知。③回退没有可用 previous（为空或文件已不在）→ 退到安装件自身（指针直接改写 current，不经翻回逻辑），照样告知旧核「切换失败」；回退落盘失败按 1s/5s/15s 重试三次（装配期同口径），仍失败打 `ROLLBACK_BLOCKED` 日志行后退 0 等人工。④边界：翻回到的旧实现若早于 4.1.0（不认识 P2 指针键），它不会做续验补发，台账不会自动回写，需人工按升级页面状态处置；supervisor 实现只在 jar 形态下运行（核启动规格只认 `.jar`），续验的版本判定以 jar manifest 为真相源。

**回退重试节拍**：回退落盘失败的退避默认 1s/5s/15s（首次 + 3 次重试），可经 `ecat.supervisor.rollbackRetryBackoffMs` 覆盖（恰 3 项逗号分隔毫秒；测试置 `0,0,0` 取消真实等待）。

**指针文件编码提醒**：指针按 `Properties` 规范以 ISO-8859-1 读写——程序自己写的指针会把非 ASCII 路径转义成 `\uXXXX`（往返无损）；手改指针时直接写 UTF-8 非 ASCII 字符会被读成乱码（按悬空/损坏处理并覆盖指针），手改请用纯 ASCII 或 `\uXXXX` 转义。

**指针演进纪律**：指针键集是引导层与实现层共享的冻结契约——**键只增不改名、语义永不变更**；`store()` 只回写本实现认识的键，从文件里读到的不认识的键**原样保留**（新实现加的键不被旧实现抹掉，反之亦然）；验证态的五键（switchState/目标版本/计划号/ABI/目标摘要）是一个整体，状态在而键缺 = 指针损坏。

## 5. 启动形态

| 形态 | 命令 | 守护 |
|---|---|---|
| 生产 | systemd / NSSM → `--supervisor` | 有，supervisor 自崩也有人拉 |
| 脚本后台 | `nohup setsid … --supervisor &` / `start "ECAT" /min …` | 有，supervisor 自崩无人拉 |
| 终端前台 | `java -jar ecat-core.jar --supervisor` | 有，关终端全退 |
| 纯 core | `java -jar ecat-core.jar` | **无**，与今天一字不差 |

systemd unit 要点：`Type=simple`、`WorkingDirectory=部署根`、`ExecStart=java -Xmx16m -Xss256k -jar ecat-core.jar --supervisor`、`KillMode=control-group`、`TimeoutStopSec=130`、`StartLimitIntervalSec=300` + `StartLimitBurst=5`（supervisor 自身配置非法退 1 重拉到限流停机等人，不做无限循环；core 启动规格解析失败不在此列——按启动失败计数、三振退 0 等人工）、`SuccessExitStatus=143 75`、`RestartForceExitStatus=75`、`Restart=on-failure`、`RestartSec=5`。NSSM 要点：启动参数改 `--supervisor`，`AppExit 0 Exit`（不设则 NSSM 对退出码 0 同样重拉，「三振等人工」失效）+ `AppExit Default Restart` 管 1/75，`AppStopMethodConsole 110000`，其余不动。core 的 JVM 选项放部署根 `core-java.opts`（每行一个，路径由 `ECAT_CORE_JAVA_OPTS_FILE` 指定）。

**core JVM 选项取参规则**：环境变量 `ECAT_CORE_JAVA_OPTS_FILE` 非空白 = 显式指定（值裁首尾空白后使用）；否则缺省 = 部署根 `core-java.opts`。部署根有可读普通文件 → 逐行读取（UTF-8，一行一个完整选项；UTF-16 记号在字节层拒起、UTF-8 BOM 只在文件开头剥一次）并在每轮 `RUN` 行之前打一行来源：有内容 = INFO（值打码——`-X` 开头且不含空白的原样，其余含 `=` 的只留 `=` 前键名、值换 `***`；打码只作用于 supervisor 行与本规格的文本表示——例外：core 的 JVM 拒绝某个选项时会把原串回显到 stderr（继承到 supervisor 的 stderr），与来源行同落一个日志）；文件为空或只有注释 = WARN「文件为空」。部署根没有该文件（且未显式指定）→ 来源 = 默认，core 以 JVM 默认参数启动（WARN 一行提醒，不算失败、不计失败数）。显式指定而路径字符串非法（同样按启动失败处理，不放任 `InvalidPathException` 逃出规格源）或文件缺失，或缺省位置该路径上是目录 / 断链，或文件是 UTF-16 编码 → 拒起：与起不了进程同罪，按启动失败计数（退避 1s/5s/15s，第 4 次 `CORE_FAILED` 后退 0 等人工），不存在「退 1 被壳重拉」。

## 6. 不做与边界

- 不做：托孤、子进程脱离会话、双实例锁（服务管理器保证单实例）、supervisor 随 core 换代（P0）、应用级卡死判据。
- 边界：supervisor 先死时 core 的 stdout 停机日志会丢（读者没了，stderr 不受影响）；Windows 实机（匿名管道、Ctrl+C 双达、树杀）未测；supervisor 自身修复随 core 升级下发、下次 supervisor 重启生效，只有引导层签名变更才需整包重装；显式类名 `-cp … com.ecat.core.EcatCore` 的入口（kiosk）不会自动获得 supervisor。

## 7. 决策记录

- 2026-12-05 用户定：通信介质 = stdio 管道，零控制面文件（P2 唯一持久化 = core jar 指针）；`SWITCH` 显式带 `version` + 三方校验；包结构 `Supervisor` / `Supervisor.Protocol` / `Supervision` + ArchUnit 四条；Linux unit 用 `control-group` + `SuccessExitStatus=143`。
- 2026-12-05 用户批（全部按建议）：前台形态不保留托孤；退出原因以宣告为准、`exit(3)` 并入 24；supervisor 主动终止时意图优先于宣告；三振 = 三次重起、稳定窗 10 分钟；阈值经系统属性可配；孤儿核靠 stdin EOF 自退、不收养；双实例锁为非目标；优雅停机只写 STOP；supervisor 先死时 core stdout 停机日志丢失可接受；boot-ok 以启动序列走完为准；stderr 直接继承；D4「不能用 systemd」= 守护逻辑不外委。
- 2026-12-05 用户复议改定：supervisor 随 core 升级换代 = 引导层方案（安装件作冻结引导、实现每次启动从当前 jar 加载）。P0 仍不换代；P2 随切换链带上；新 core 需要新 supervisor 时立即生效、多一次 core 重启；坏的新 supervisor 回退安全网与机制同期做（P2）。
