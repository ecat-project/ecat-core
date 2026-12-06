package com.ecat.core.Supervisor;

import java.io.IOException;
import java.util.Objects;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import com.ecat.core.Supervisor.Protocol.ControlLine;
import com.ecat.core.Supervisor.Protocol.Message;

/**
 * supervisor 状态机主体（README §4 流程）：启动 core → 等待（1s 轮询）→ 评估（{@link SupervisorPolicy}
 * 纯函数）→ 行动（重起 / 强杀 / 停机）。状态只存在于 run() 所在的单线程——hook 线程只写
 * {@code stopping} 并独占停 core 的动作，不碰任何判定状态，并发状态撕裂因此不存在。
 *
 * <p>每轮：runId=UUID → 起进程（IOException 走 {@link SupervisorPolicy#onLaunchFailure}，与运行期
 * 失败同罪）→ 建 {@link CoreChannel}（泵线程随即排空 stdout）→ 轮询等待：stopping 优先于一切评估
 * （每次轮询开始、waitFor 返回之后都先看它——停机途中把 core 拉起来是最坏的失败形态）；进程退出 →
 * PROCESS_EXIT（宣告只在此时采信，意图优先，README §1.5）；BOOT_OK（runId 匹配）→ RUNNING；心跳停滞 →
 * HUNG；boot 超时 → BOOT_TIMEOUT（两者是 supervisor 主动硬杀，kill 后不读宣告）；已宣告退出却超
 * 停机预算不死（停机 hook 卡死）→ 强杀但按已宣告评估；评估后按决策
 * 行动：RESTART_AFTER 退避后重起 / STOP 打摘要退出 / SWITCH→UpgradeSwitch 校验翻转后进验证轮、
 * ROLLBACK→回退起旧核（验证成功 requiredAbi 更高时退 75 交壳重拉）。
 *
 * <p>测试缝（包内可见）：进程启动器、时钟、可中断睡眠均可替换——SupervisorLoopTest 用脚本化
 * 假进程与注入时钟做到全确定性，不起真 JVM。
 */
public final class SupervisorLoop {

    /** 轮询节拍默认值（生产 = 1s；可经 {@code ecat.supervisor.pollIntervalMs} 覆盖，测试缝）。 */
    static final int POLL_INTERVAL_MS = 1000;

    /** stopping 后 loop 的退出码 = SIGTERM 后 JVM 的默认码（unit SuccessExitStatus=143 记正常停）。 */
    static final int STOPPED_EXIT_CODE = 143;

    /** P0 阶段 SWITCH / ROLLBACK 的退出码：旧 supervisor 让位交壳重拉（README §4⑧ 末段，切换随升级链提供）。 */
    static final int P2_SWITCH_HANDOVER_EXIT_CODE = 75;

    /** 杀不动 core（两轮强杀后仍存活）时的退出码：supervisor 无法处置，退 1 交壳重拉，旧 core 靠 stdin EOF 自退。 */
    static final int UNGOVERNABLE_EXIT_CODE = 1;

    /**
     * 回退被阻断（重试后仍无法落盘/安装件不可定位）时的退出码：退 0 等人工。与「内部错退 1」
     * 的区别在壳侧行为——退 1 会被 systemd/NSSM 无限重拉，坏核挂死时每轮 ≥180s 永远触发不了
     * 启动限流，形成「起坏核→等超时→杀→落盘败→退 1→重拉」的无界循环且全程无核服务；退 0
     * 壳不重拉（有意停），现场与 ROLLBACK_BLOCKED 日志行留给人工处置。
     */
    static final int ROLLBACK_BLOCKED_EXIT_CODE = 0;

    /** 进程启动缝：生产 = {@link CoreProcess#start}；测试注入脚本化假进程。 */
    interface ProcessLauncher {
        CoreProcess start(CoreLaunchSpec spec, String runId) throws IOException;
    }

    /** 可中断睡眠缝（退避等待）：生产 = {@code Thread::sleep}；测试记录退避序列并可注入中断。 */
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * 每轮启动规格源（§4.5：规格取自指针，指针翻转后下一轮自动用新 jar）。生产实现每轮
     * 重读指针 current（SupervisorMain 装配）；固定规格只是「指针缺省」的便捷形态。
     * 解析失败（如指针 current 的 jar 被删）抛 IllegalStateException，由 runCycles 按
     * 启动失败计数处置。
     */
    interface LaunchSpecSource {
        CoreLaunchSpec specForRound();
    }

    /** 一轮的切换验证上下文：prepare 通过后随下一轮生效，验证成功转普通轮，失败走回退。 */
    private static final class SwitchContext {
        final UpgradeSwitch.SwitchPlan plan;
        boolean verified;

        SwitchContext(UpgradeSwitch.SwitchPlan plan) {
            this.plan = Objects.requireNonNull(plan, "plan");
        }
    }

    private final SupervisorConfig config;
    private final LaunchSpecSource specSource;
    private final ProcessLauncher launcher;
    private final LongSupplier clock;
    private final Sleeper sleeper;
    /** 切换状态机：SWITCH / ROLLBACK 决策的执行者（指针翻转 / 回退 / 三方校验）。 */
    private final UpgradeSwitch upgradeSwitch;

    /** stopping：hook 线程置位，loop 在每个判定点先读它（置位后一切评估冻结，README §4③）。 */
    private final AtomicBoolean stopping = new AtomicBoolean(false);

    /** BOOT_OK 回写缝：SupervisorMain 注入（指针 bootOkSeq = startSeq 原子写回，§4.5 记账）。 */
    private volatile Runnable bootOkCallback;

    /**
     * 待执行的切换验证：act() 在 SWITCH 决策里 prepare 成功后置位，随下一轮（从翻转后的
     * current 起）生效；验证成功清位，失败回退清位。非验证轮为 null。
     */
    private SwitchContext switchContext;

    /**
     * 下一轮 core 起来后最先写入其 stdin 的控制行：切换失败回退时给旧核的
     * {@code CONTEXT lastSwitch=FAILED planId=<id>}（旧核作废升级计划，§6.6）。
     */
    private ControlLine pendingStartupContext;

    /**
     * 本进程发过「切换失败告知」且档案尚未清：告知送达的那颗核第一次 BOOT_OK 时清档案并落盘
     * （见 {@link UpgradeSwitch#clearSwitchArchiveAfterNotice}）。装配期预置告知与两条回退路径
     * （切换失败回退 / UPGRADE_ROLLBACK 宣告）都置位——回退落盘写「翻回形态」，档案要等
     * 旧核确认活着才清。仅 loop 单线程读写。
     */
    private boolean noticeArchivePending;

    /** loop 线程：markStopping 中断它，让 waitFor / 退避睡眠立即跳出；run() 进入时捕获。 */
    private volatile Thread loopThread;

    /**
     * 一次启动的句柄（不可变）：进程与通道在同一对象里发布，只经一次 volatile 写。
     * 停机 hook 与 loop 并发读它——若进程、通道分两个字段各写一次，hook 可能拼出「旧通道 + 新进程」，
     * 把 STOP 写进已关闭的旧通道、却去停新进程，空等之后强杀掉一颗健康 core。
     */
    static final class RoundHandle {
        final CoreProcess process;
        final CoreChannel channel;

        RoundHandle(CoreProcess process, CoreChannel channel) {
            this.process = Objects.requireNonNull(process, "process");
            this.channel = Objects.requireNonNull(channel, "channel");
        }
    }

    /** 本轮 core 的句柄（停机 hook 读取）；volatile 保证 hook 线程可见，且发布原子（见 RoundHandle）。 */
    private volatile RoundHandle currentRound;

    /**
     * run() 是否已退出（finally 置位）。停机 hook 以它确认「主循环不会再动 core」：
     * SIGTERM 落在不可中断的起进程调用里时，hook 读到空句柄——必须等 loop 把该轮收完再重读，
     * 否则刚拉起的 core 没人发 STOP、没人等待，成为孤儿。
     */
    private volatile boolean finished;

    /**
     * 当前轮是否已被主循环放弃（两轮强杀仍存活、loop 关通道退 1 交壳重拉）。hook 见此标记
     * 直接跳过 STOP 与等待——对该 core 发 STOP / 等退出 / 再强杀都已被证明无效，重做一遍
     * 只是白耗停机预算。置位后 run() 立即返回、不会再有下一轮，无须复位。
     */
    private volatile boolean roundAbandoned;

    /** hook 有界等待 finished 的监视器；以 {@code wait(100)} 轮询读取 volatile，免除漏通知形态。 */
    private final Object lifecycleMonitor = new Object();

    /** 连续失败数：仅 run()/act() 所在线程读写（同一线程），无须同步。 */
    private int consecutiveFailures;

    public SupervisorLoop(SupervisorConfig config, CoreLaunchSpec launchSpec) {
        this(config, fixedSpec(launchSpec), CoreProcess::start, System::currentTimeMillis, Thread::sleep,
                new UpgradeSwitch(config, null));
    }

    /** 包内装配：每轮规格源 + 全缝注入（测试用）；upgradeSwitch 为 null 时按生产形态自建。 */
    SupervisorLoop(SupervisorConfig config, LaunchSpecSource specSource, ProcessLauncher launcher,
            LongSupplier clock, Sleeper sleeper, UpgradeSwitch upgradeSwitch) {
        this.config = Objects.requireNonNull(config, "config");
        this.specSource = Objects.requireNonNull(specSource, "specSource");
        this.launcher = Objects.requireNonNull(launcher, "launcher");
        this.clock = Objects.requireNonNull(clock, "clock");
        this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
        this.upgradeSwitch = upgradeSwitch != null
                ? upgradeSwitch : new UpgradeSwitch(config, null);
    }

    SupervisorLoop(SupervisorConfig config, CoreLaunchSpec launchSpec, ProcessLauncher launcher,
            LongSupplier clock, Sleeper sleeper) {
        this(config, fixedSpec(launchSpec), launcher, clock, sleeper, null);
    }

    /** 固定规格源：指针缺省形态（P0 兼容入口，规格一次定型不再随轮变化）。 */
    private static LaunchSpecSource fixedSpec(CoreLaunchSpec spec) {
        Objects.requireNonNull(spec, "spec");
        return () -> spec;
    }

    /** 注册 BOOT_OK 回写（§4.5 记账：bootOkSeq = startSeq）；只在启动装配期调用一次。 */
    public void onBootOk(Runnable callback) {
        this.bootOkCallback = Objects.requireNonNull(callback, "callback");
    }

    /** 预置切换验证轮（启动续验 §6.7：指针 VERIFYING 时第一轮即验证轮）；装配期调用。 */
    void presetVerification(UpgradeSwitch.SwitchPlan plan) {
        this.switchContext = new SwitchContext(plan);
    }

    /**
     * 预置启动上下文（启动续验判定「目标已被翻回/目标不可信」时装配期注入）：下一轮 core
     * 起来后最先收到 {@code CONTEXT lastSwitch=FAILED}；切换档案等这颗核 BOOT_OK 后才清
     * （{@link #noticeArchivePending}），保证「告知已写而核未读就崩」时重启能再补发。
     */
    void presetStartupContext(ControlLine context) {
        this.pendingStartupContext = Objects.requireNonNull(context, "context");
        this.noticeArchivePending = true;
    }

    // ---- 停机 hook 的入口（包内可见）----

    /** 置位 stopping 并中断 loop 线程：置位在前，中断的处理路径看到的 stopping 必然已置位。 */
    void markStopping() {
        stopping.set(true);
        Thread thread = loopThread;
        if (thread != null) {
            thread.interrupt();
        }
    }

    boolean isStopping() {
        return stopping.get();
    }

    CoreChannel currentChannel() {
        RoundHandle handle = currentRound;
        return handle == null ? null : handle.channel;
    }

    /** 当前轮是否已被主循环放弃（见 {@link #roundAbandoned}；hook 用，跳过无效的 STOP / 等待）。 */
    boolean isRoundAbandoned() {
        return roundAbandoned;
    }

    /** 当前轮次句柄（hook 专用：进程与通道必须取自同一句柄，禁止分别读两个字段拼装）。 */
    RoundHandle currentRound() {
        return currentRound;
    }

    /**
     * 停机 hook 专用：有界等 run() 结束当前动作，返回主循环是否已收场。loop 从未运行（无孤儿可能）
     * 或已退出则直接返回 true；否则最多等 timeoutMs——起进程调用不可中断，hook 在这里等的是
     * 「loop 把手上这轮收完」。
     */
    boolean awaitFinishedBounded(long timeoutMs) {
        return awaitFinishedUntil(System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs));
    }

    /**
     * 等到主循环收场或截止时刻，返回是否等到收场。截止时刻用 {@code System.nanoTime()}
     * （单调钟）：停机预算不能被 NTP 跳变拉长或缩短。等待超时按真实状态记 error（此刻 loop
     * 可能仍卡在起进程调用里，句柄无从出现）。
     * {@code wait(100)} 轮询读 volatile：停机路径多 100ms 无关紧要，换来无漏通知的简单形态。
     */
    boolean awaitFinishedUntil(long deadlineNanos) {
        if (finished || loopThread == null) {
            return true;
        }
        synchronized (lifecycleMonitor) {
            while (!finished) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    SupervisorLog.error("停机 hook：等待主循环退出超时（起进程调用可能卡死）；"
                            + "按当前句柄继续停机，残余进程由 stdin EOF 自退兜底");
                    return false;
                }
                try {
                    // wait(0) = 无限等：亚毫秒剩余经 toMillis 截断成 0 会把最后 1ms 窗口变成死等，钳到 [1,100]
                    lifecycleMonitor.wait(Math.max(1L,
                            Math.min(TimeUnit.NANOSECONDS.toMillis(remainingNanos), 100L)));
                } catch (InterruptedException ignored) {
                    // hook 是进程最后的代码：等待义务不因中断免除
                }
            }
            return true;
        }
    }

    // ---- 状态机 ----

    /** 跑状态机直到 stopping 或 STOP 决策；返回 supervisor 进程退出码。 */
    public int run() {
        this.loopThread = Thread.currentThread();
        try {
            return runCycles();
        } finally {
            finished = true;
        }
    }

    private int runCycles() {
        while (!stopping.get()) {
            // 每轮规格取自规格源（生产 = 指针 current）：指针翻转后下一轮自动用新 jar（§4.5）。
            // 解析失败与起不了进程同罪——走启动失败计数与三振，绝不静默用旧规格
            CoreLaunchSpec spec;
            try {
                spec = specSource.specForRound();
            } catch (IllegalStateException specError) {
                String detail = "本轮启动规格解析失败: " + specError.getMessage();
                SupervisorLog.error(detail);
                Integer exit = act(SupervisorPolicy.onLaunchFailure(consecutiveFailures, detail, config));
                if (exit != null) {
                    return exit;
                }
                continue;
            }
            // VERIFYING 期间起核前复核目标 sha256：sha 校验通过到进程启动之间目标可被
            // 同版本异内容替换，三方版本校验抓不住——每次起核（验证轮 + 启动续验）前都复核，
            // 不符按切换失败走回退（含 CONTEXT 告知），绝不把被替换过的字节码拉起来验证
            if (switchContext != null && !switchContext.verified) {
                String drift = upgradeSwitch.checkTargetIntact(switchContext.plan);
                if (drift != null) {
                    SupervisorLog.error("切换目标完整性复核失败: " + drift);
                    Integer blocked = applyRollbackWithRetry(switchContext,
                            "起核前目标完整性复核失败",
                            () -> upgradeSwitch.rollback(switchContext.plan, "起核前目标完整性复核失败"));
                    switchContext = null;
                    if (blocked != null) {
                        return blocked;
                    }
                    continue;
                }
            }
            String runId = UUID.randomUUID().toString();
            CoreProcess process;
            try {
                process = launcher.start(spec, runId);
            } catch (IOException launchFailure) {
                // 启动失败不伪造宣告：与运行期失败共用同一套计数与三振（onLaunchFailure）
                String detail = "无法启动 core 进程: " + launchFailure;
                SupervisorLog.error(detail);
                Integer exit = act(SupervisorPolicy.onLaunchFailure(consecutiveFailures, detail, config));
                if (exit != null) {
                    return exit;
                }
                continue;
            }
            // 进程与通道绑定为不可变句柄一次性发布（hook 可见性前提，见 RoundHandle）；
            // 通道与 loop 同用注入时钟——到达时刻与判定必须同一钟系，跨钟系比较会把时刻顶进远未来/远古
            CoreChannel channel = new CoreChannel(runId, process.stdin(), process.stdout(), clock);
            currentRound = new RoundHandle(process, channel);
            if (pendingStartupContext != null) {
                // 回退后的旧核第一课：上一次切换失败（§6.6）——旧核的升级编排据此作废计划。
                // 告知与档案同生命周期：档案未清前每一颗起的核都带 CONTEXT（真实核消费告知
                // 在判定窗，起核到判定窗正是启动崩溃高发段；重发幂等）。只认「收到告知的那个
                // runId」（= 本轮，BOOT_OK 块里可核）的 BOOT_OK 才把告知与档案一起清
                channel.send(pendingStartupContext);
                SupervisorLog.info("已向核 stdin 写入启动上下文（未确认前逐轮重发）: "
                        + pendingStartupContext.encode());
            }

            RoundOutcome outcome;
            try {
                outcome = supervise(process, channel, runId);
            } catch (InterruptedException interrupted) {
                return stopAfterInterrupt();
            }
            if (outcome.hardKillFailed) {
                // 杀不动的 core 无法处置：关 stdin 让 core 读到 EOF 自退（兜底），supervisor 退 1 交壳重拉。
                // 绝不读退出码——真实 Process 对存活进程抛 IllegalThreadStateException，会把错误放大成崩溃
                channel.finish();
                roundAbandoned = true; // hook 见此标记跳过 STOP / 等待：对该 core 的动作已全部被证明无效
                return UNGOVERNABLE_EXIT_CODE;
            }
            if (outcome.handoverExit != null) {
                // 验证成功且新核要求更高 ABI：退 75 交壳重拉（hook 负责停 core，§4.5 立即生效档）
                return outcome.handoverExit.intValue();
            }
            if (outcome.cause == TerminationCause.STOP) {
                // stopping 优先于一切评估（README §4③）：core 的停机由 hook 独占，loop 从此不碰进程与通道，
                // 否则停机途中会把 core 拉起来。切换验证若未完成，指针停在 VERIFYING——下次启动续验（§6.7）
                SupervisorLog.info("停机请求已受理，评估冻结；core 的停机由 shutdown hook 负责");
                return STOPPED_EXIT_CODE;
            }
            // 切换验证未过（退出 / 超时 / HUNG / 三方校验不过）→ 回退起旧核（§6.6）。
            // 切换失败不计失败数（§5.1：22/23 不计入）——失败数是对 core 代际的记账，回退后
            // 旧核是清白的一代
            if (switchContext != null && !switchContext.verified) {
                String reason = outcome.verifyFailedReason != null
                        ? outcome.verifyFailedReason
                        : "新核在验证期间终止（" + outcome.cause.name() + "）";
                channel.finish(); // 与其他评估路径一致：先收通道（排空新核最后的输出）再行动
                Integer blocked = applyRollbackWithRetry(switchContext, reason,
                        () -> upgradeSwitch.rollback(switchContext.plan, reason));
                switchContext = null;
                if (blocked != null) {
                    return blocked;
                }
                continue; // 下一轮从回退后的 current（旧核）起，首行带 CONTEXT
            }

            // 先收通道再评估：finish 等泵排空到 EOF，EXIT 宣告此刻必然已就位（README §3：宣告先于进程退出到达）
            channel.finish();
            ExitDeclaration declared = channel.declaredExit();
            long uptimeSinceBootOkMs = outcome.bootOkAt >= 0 ? clock.getAsLong() - outcome.bootOkAt : 0L;
            Decision decision = SupervisorPolicy.decide(outcome.cause, declared,
                    consecutiveFailures, uptimeSinceBootOkMs, config);
            if (decision.getKind() == Decision.Kind.SWITCH) {
                // 纯函数决策层拿不到挂起的 SWITCH 请求，Loop 把通道里留存的载荷注入
                decision = decision.withSwitchMessage(channel.switchRequest());
            }
            logDecision(outcome.cause, process.exitValue(), channel, decision);
            Integer exit = act(decision);
            if (exit != null) {
                return exit;
            }
        }
        return STOPPED_EXIT_CODE;
    }

    /**
     * 单轮等待：1s 轮询直到出现终止原因。每轮先查 stopping（轮询开始 + waitFor 返回之后，任何判定
     * 之前）；HUNG 与 BOOT_TIMEOUT 是 supervisor 主动硬杀——kill 拿回控制权，不读宣告（意图优先）。
     * 返回终止原因与 BOOT_OK 时刻（-1 = 未 BOOT_OK，uptime 以 0 计）。
     */
    private RoundOutcome supervise(CoreProcess process, CoreChannel channel, String runId)
            throws InterruptedException {
        long startedAt = clock.getAsLong();
        // 心跳陈旧基线 = 本轮启动时刻：启动期与运行期同一规则（README §4⑥，启动期先于 boot 超时生效）
        HeartbeatWatchdog watchdog = new HeartbeatWatchdog(startedAt, config.getHbStaleMs());
        BootOkAwait bootOkAwait = new BootOkAwait(config.getBootOkTimeoutMs());
        long bootOkAt = -1L;
        while (true) {
            if (stopping.get()) {
                return RoundOutcome.stopped();
            }
            boolean exited;
            try {
                exited = process.waitFor(config.getPollIntervalMs());
            } catch (InterruptedException interrupted) {
                throw interrupted; // 中断语义唯一 = 停机请求，统一由 run() 的停机路径处置
            }
            if (stopping.get()) {
                return RoundOutcome.stopped();
            }
            if (exited) {
                return RoundOutcome.of(TerminationCause.PROCESS_EXIT, bootOkAt);
            }
            long now = clock.getAsLong();
            if (bootOkAt < 0 && runId.equals(channel.bootOkRunId())) {
                bootOkAt = now;
                bootOkAwait.markReceived(runId);
                SupervisorLog.info("core BOOT_OK（runId=" + runId + "），进入 RUNNING");
                fireBootOkCallback();
                // 走到 BOOT_OK 的那颗必是被告知的核（档案未清前每颗核都带告知重发）：
                // 告知在此消费掉（校验拒绝路径置的上下文同样由 BOOT_OK 收口，不会变成
                // supervisor 存活期内的永久陈旧告知）
                pendingStartupContext = null;
                if (noticeArchivePending) {
                    // 告知已送达且核活着：档案使命完成，此刻一起清——被没收到告知的核的
                    // BOOT_OK 顺手清掉，是重发前的老缺陷
                    noticeArchivePending = false;
                    upgradeSwitch.clearSwitchArchiveAfterNotice();
                }
                if (switchContext != null && !switchContext.verified) {
                    // 三方校验第 ③ 步（§4.2 / §6.6）：BOOT_OK 的 jar、version 必须与计划目标全等
                    String mismatch = upgradeSwitch.checkBootOk(switchContext.plan,
                            channel.bootOkJar(), channel.bootOkVersion());
                    if (mismatch == null) {
                        switchContext.verified = true;
                        Integer handover = upgradeSwitch.onVerifySuccess(switchContext.plan);
                        if (handover != null) {
                            return RoundOutcome.handover(handover);
                        }
                        switchContext = null; // 验证成功且无让位：本轮转为普通轮，继续监管已在跑的新核
                    } else {
                        SupervisorLog.error("切换验证失败: " + mismatch + "（起错核比回退更危险，立即硬杀）");
                        if (!hardKill(process)) {
                            return RoundOutcome.hardKillFailed();
                        }
                        return RoundOutcome.verifyFailed(mismatch);
                    }
                }
            }
            long heartbeatAt = channel.lastHeartbeatAt();
            if (heartbeatAt >= 0) {
                watchdog.onHeartbeat(heartbeatAt);
            }
            if (watchdog.isStale(now)) {
                SupervisorLog.warn("心跳停滞超过 " + config.getHbStaleMs() + "ms，判 HUNG 强杀（不读宣告）");
                if (!hardKill(process)) {
                    return RoundOutcome.hardKillFailed();
                }
                return RoundOutcome.of(TerminationCause.HUNG, bootOkAt);
            }
            if (!bootOkAwait.isReceived(runId) && bootOkAwait.isTimedOut(startedAt, now)) {
                SupervisorLog.warn("超过 " + config.getBootOkTimeoutMs() + "ms 未收到 BOOT_OK，判启动超时强杀（不读宣告）");
                if (!hardKill(process)) {
                    return RoundOutcome.hardKillFailed();
                }
                return RoundOutcome.of(TerminationCause.BOOT_TIMEOUT, bootOkAt);
            }
            // 宣告后停机卡死：core 已宣告退出却迟迟不死（停机 hook 卡死时 HB 线程照跳、多半已
            // BOOT_OK，HUNG 与 boot 超时都抓不到）。等满停机预算就强杀，cause 仍为 PROCESS_EXIT——
            // 宣告先于 supervisor 动手，是 core 自己的意思，不是被逼写的，按已宣告评估
            Long declaredExitAtMs = channel.declaredExitAt();
            if (declaredExitAtMs != null && now - declaredExitAtMs > config.getStopTimeoutMs()) {
                SupervisorLog.warn("core 已宣告退出但 " + config.getStopTimeoutMs()
                        + "ms 内未退出（停机 hook 卡死），宣告后停机超时强杀，按已宣告评估");
                if (!hardKill(process)) {
                    return RoundOutcome.hardKillFailed();
                }
                return RoundOutcome.of(TerminationCause.PROCESS_EXIT, bootOkAt);
            }
        }
    }

    /**
     * 主动硬杀（HUNG / boot 超时）：返回 false = 两轮强杀后 core 仍存活（{@link CoreProcess#kill}
     * 返回 -1，无退出码可读）。此时 supervisor 无法处置该 core——退出码交给调用方按「交壳重拉」处置，
     * 绝不当「已退出」继续往下读。
     */
    private boolean hardKill(CoreProcess process) throws InterruptedException {
        int killExit = process.kill(config.getKillGraceMs());
        if (killExit < 0) {
            SupervisorLog.error("两轮强杀后 core 仍存活（kill 返回 -1，无退出码可读）：supervisor 无法处置该 core；"
                    + "supervisor 退出后 core 将因 stdin EOF 自退（或由服务管理器收尾），以 1 退出交壳重拉");
            return false;
        }
        return true;
    }

    /**
     * 执行决策。返回 null = 按 RESTART_AFTER 退避后继续循环；返回非 null = 终止退出码。
     * 停机摘要按类别分级：CORE_FAILED / FATAL 是「必须人工介入」，SHUTDOWN 是运维正常停。
     */
    private Integer act(Decision decision) {
        switch (decision.getKind()) {
            case RESTART_AFTER:
                consecutiveFailures = decision.getNewFailures();
                if (decision.getDelayMs() > 0) {
                    try {
                        sleeper.sleep(decision.getDelayMs());
                    } catch (InterruptedException interrupted) {
                        return stopAfterInterrupt();
                    }
                }
                return null;
            case STOP:
                // 摘要行必须自带 stopKind 字样（CORE_FAILED 等）：三振排障在服务日志里 grep 的就是它
                String stopLine = decision.getStopKind().name() + " " + decision.getLogSummary();
                if (decision.getStopKind() == Decision.StopKind.CORE_FAILED
                        || decision.getStopKind() == Decision.StopKind.FATAL) {
                    SupervisorLog.error(stopLine);
                } else {
                    SupervisorLog.info(stopLine);
                }
                return decision.getExitCode();
            case SWITCH:
                return actSwitch(decision.getSwitchMessage());
            case ROLLBACK:
                return actRollback();
            case NONE:
            default:
                throw new IllegalStateException("决策层返回了 loop 无法执行的决策: " + decision.getKind());
        }
    }

    /**
     * SWITCH_CORE 宣告的执行（§6.6）：校验 + 翻转指针 → 下一轮从新 current 起为验证轮；
     * 校验拒绝 → 指针不动，下一轮重起当前核并带 CONTEXT 行（旧核作废计划）。
     * 无载荷（宣告 22 但通道从未收到 SWITCH 行，协议失序）→ 不造目标，按立即重起处置并记 error。
     */
    private Integer actSwitch(Message.Switch request) {
        if (request == null) {
            SupervisorLog.error("收到 SWITCH_CORE 宣告但通道无 SWITCH 请求（协议失序）：无目标可切，"
                    + "按立即重起处置（不计失败）");
            return act(Decision.restartAfter(0L, consecutiveFailures));
        }
        UpgradeSwitch.PrepareResult prepared = upgradeSwitch.prepare(request);
        if (!prepared.passed()) {
            SupervisorLog.error("切换未执行（校验拒绝）: " + prepared.reason
                    + "；指针未动，下一轮重起当前核并作废计划 planId=" + request.getPlanId());
            pendingStartupContext = ControlLine.context("FAILED", request.getPlanId());
            return null;
        }
        switchContext = new SwitchContext(prepared.plan);
        return null; // 下一轮从翻转后的 current 起新核 = 验证轮
    }

    /**
     * 回退执行 + 落盘失败重试（重试口径与退避统一在 {@link UpgradeSwitch#rollbackWithRetry}，
     * 首次 + 3 次重试、退避用满 1s/5s/15s）：耗尽仍 BLOCKED = 指针可能仍指向坏目标，退 0 等
     * 人工，绝不在这个盘面上静默重起；回退成功 = 待发告知就位（下一轮首行带 CONTEXT），
     * 档案等告知对象 BOOT_OK 后清。返回非 null = 立即以此码退出。
     */
    private Integer applyRollbackWithRetry(SwitchContext context, String reason,
            Supplier<UpgradeSwitch.RollbackResult> attempt) {
        UpgradeSwitch.RollbackResult result;
        try {
            result = upgradeSwitch.rollbackWithRetry(reason, attempt, sleeper::sleep,
                    config.getRollbackRetryBackoffMs());
        } catch (InterruptedException interrupted) {
            return stopAfterInterrupt();
        }
        if (result.kind == UpgradeSwitch.RollbackResult.Kind.BLOCKED) {
            return ROLLBACK_BLOCKED_EXIT_CODE;
        }
        if (result.context != null) {
            pendingStartupContext = result.context;
            noticeArchivePending = true;
        }
        return null;
    }

    /**
     * UPGRADE_ROLLBACK 宣告的执行（§5.1 code=23）：翻回 previous 起旧核 + CONTEXT 行
     * （planId 取指针留存的最近一次成功切换计划）；无 previous 退安装件（同款告知）。
     * 回退被阻断（重试耗尽仍落盘失败/安装件不可定位）→ 退 0 等人工，绝不静默重起坏目标。
     * 可回退且无计划号可告知 → 23 不计失败（§5.1），立即重起回退后的核。
     */
    private Integer actRollback() {
        UpgradeSwitch.RollbackResult rollback;
        try {
            rollback = upgradeSwitch.rollbackWithRetry("新核宣告自身不可用（UPGRADE_ROLLBACK）",
                    () -> upgradeSwitch.rollbackForDeclaration(), sleeper::sleep,
                    config.getRollbackRetryBackoffMs());
        } catch (InterruptedException interrupted) {
            return stopAfterInterrupt();
        }
        if (rollback.kind == UpgradeSwitch.RollbackResult.Kind.BLOCKED) {
            return ROLLBACK_BLOCKED_EXIT_CODE;
        }
        if (rollback.context != null) {
            pendingStartupContext = rollback.context;
            noticeArchivePending = true;
            return null;
        }
        return act(Decision.restartAfter(0L, consecutiveFailures));
    }

    /** BOOT_OK 回写（指针记账 §4.5）：回写失败只降级为 error 日志——记账是旁路，不能拖垮监护主链路。 */
    private void fireBootOkCallback() {
        Runnable callback = bootOkCallback;
        if (callback == null) {
            return;
        }
        try {
            callback.run();
        } catch (RuntimeException callbackFailure) {
            SupervisorLog.error("BOOT_OK 指针回写失败（记账可能滞后，监护不受影响）: " + callbackFailure);
        }
    }

    /** 决策一行日志：cause、进程退出码、宣告（或畸形）、失败数、动作——三振排障的唯一现场。 */
    private void logDecision(TerminationCause cause, int exitCode, CoreChannel channel, Decision decision) {
        String declared;
        if (channel.declaredExit() != null) {
            declared = channel.declaredExit().getReason().name();
        } else if (channel.declaredExitMalformed()) {
            declared = "无（宣告行无法解析）";
        } else {
            declared = "无";
        }
        SupervisorLog.info("决策 cause=" + cause.name() + " 进程退出码=" + exitCode
                + " 宣告=" + declared + " 失败数=" + consecutiveFailures
                + " 动作=" + decision.getKind().name()
                + (decision.getKind() == Decision.Kind.RESTART_AFTER ? " 退避=" + decision.getDelayMs() + "ms" : ""));
    }

    /**
     * loop 线程被打断的统一出口。中断在本设计里语义唯一 = markStopping（先置位后中断）；
     * stopping 未置位的中断属未知来源——不猜原因继续重起 core，保守按停机退出并记 error。
     */
    private int stopAfterInterrupt() {
        if (!stopping.get()) {
            SupervisorLog.error("loop 线程被未知来源中断（stopping 未置位），按停机退出");
        }
        return STOPPED_EXIT_CODE;
    }

    /** 一轮等待的结果：终止原因 + BOOT_OK 时刻（-1 = 未 BOOT_OK）+ 硬杀是否失效 + 切换验证结果。 */
    private static final class RoundOutcome {
        final TerminationCause cause;
        final long bootOkAt;
        /** true = 两轮强杀后 core 仍存活（kill 返回 -1），loop 无法处置，须按交壳重拉退出。 */
        final boolean hardKillFailed;
        /** 验证轮三方校验不过（已硬杀错核）：非 null 时 runCycles 走回退路径。 */
        final String verifyFailedReason;
        /** 验证成功但新核要求更高 ABI：非 null 时 runCycles 以该码退出（75 交壳重拉）。 */
        final Integer handoverExit;

        private RoundOutcome(TerminationCause cause, long bootOkAt, boolean hardKillFailed,
                String verifyFailedReason, Integer handoverExit) {
            this.cause = cause;
            this.bootOkAt = bootOkAt;
            this.hardKillFailed = hardKillFailed;
            this.verifyFailedReason = verifyFailedReason;
            this.handoverExit = handoverExit;
        }

        static RoundOutcome of(TerminationCause cause, long bootOkAt) {
            return new RoundOutcome(cause, bootOkAt, false, null, null);
        }

        static RoundOutcome stopped() {
            return new RoundOutcome(TerminationCause.STOP, -1L, false, null, null);
        }

        static RoundOutcome hardKillFailed() {
            return new RoundOutcome(TerminationCause.HUNG, -1L, true, null, null);
        }

        static RoundOutcome verifyFailed(String reason) {
            return new RoundOutcome(TerminationCause.PROCESS_EXIT, -1L, false, reason, null);
        }

        static RoundOutcome handover(int exitCode) {
            return new RoundOutcome(TerminationCause.PROCESS_EXIT, -1L, false, null, exitCode);
        }
    }
}
