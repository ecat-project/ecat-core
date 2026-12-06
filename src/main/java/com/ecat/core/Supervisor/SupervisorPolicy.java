package com.ecat.core.Supervisor;

import java.util.Objects;

/**
 * 决策纯函数：{@code (TerminationCause, ExitDeclaration, 连续失败数, 距 BOOT_OK 的运行时长, 配置) → Decision}。
 * 无线程、无时钟、无 IO——可确定性测试，副作用由 SupervisorLoop 执行。
 *
 * <p>契约要点：STOP / SWITCH 因果由外部驱动，决策层一律 None；
 * 宣告只在 PROCESS_EXIT 时采信（意图优先，README §1.5）；HUNG 与 BOOT_TIMEOUT 同类——supervisor 主动硬杀，
 * 不读宣告、计失败（三振逻辑相同）；计失败 = UNCLASSIFIED / STARTUP_FAILED / HUNG / BOOT_TIMEOUT；
 * RESTART_REQUESTED 立即重起且不计失败；三振 = 连续失败超过 maxRestarts → CORE_FAILED 退 0 等人工；
 * 稳定窗清零在本函数内、计数之前完成——Loop 无须记得先归零，隐式时序契约从根上消除。
 *
 * <p>decl 为 null（无可采信宣告）时摘要只说「未宣告或宣告行无法解析」，不说死「无宣告」——
 * core 宣告过但解码失败的情形（{@link com.ecat.core.Supervisor.Protocol.MalformedKind}）由 Loop
 * 在收到 MALFORMED EXIT 行时记 WARN，两种可观测情形据此区分。
 */
public final class SupervisorPolicy {

    private SupervisorPolicy() {
    }

    /**
     * @param decl 进程退出时的宣告，可为 null（无可采信宣告，按 UNCLASSIFIED 归类）
     * @param uptimeSinceBootOkMs 当前这颗 core 距 BOOT_OK 连续运行的毫秒数（未 BOOT_OK 按 0 计：
     *                            从未跑稳过的失败不触发清零，保守计满）
     */
    public static Decision decide(TerminationCause cause, ExitDeclaration decl,
            int consecutiveFailures, long uptimeSinceBootOkMs, SupervisorConfig config) {
        Objects.requireNonNull(cause, "cause");
        Objects.requireNonNull(config, "config");
        // 稳定窗清零是评估语义的一部分，内联在计数之前——消除「Loop 里先清零还是先计数」的隐式契约
        int failures = uptimeSinceBootOkMs >= config.getStableUptimeMs() ? 0 : consecutiveFailures;
        switch (cause) {
            case STOP:
                // 运维停机：评估停止，hook 链负责停 core 后 supervisor 退 0
                return Decision.none();
            case SWITCH:
                // P2 切换流程自主驱动重起，不经失败计数
                return Decision.none();
            case HUNG:
                // supervisor 主动硬杀：意图优先，不读宣告（core 补写的 25 不可采信）
                return countFailure(failures, config, "HUNG 心跳超时被硬杀");
            case BOOT_TIMEOUT:
                // 启动超时与 HUNG 同类：不读宣告、计失败；摘要写明 boot 超时，排障时与心跳停区分
                return countFailure(failures, config, "boot 超时未收到 BOOT_OK 被硬杀");
            case PROCESS_EXIT:
                return decideOnDeclaration(decl, failures, config);
        }
        throw new IllegalArgumentException("未知终止原因: " + cause);
    }

    private static Decision decideOnDeclaration(ExitDeclaration decl, int failures, SupervisorConfig config) {
        if (decl == null) {
            return countFailure(failures, config, "进程退出且无可采信宣告（core 未宣告或宣告行无法解析），按 UNCLASSIFIED 归类");
        }
        switch (decl.getReason()) {
            case UNCLASSIFIED:
                return countFailure(failures, config, "进程退出宣告 UNCLASSIFIED");
            case STARTUP_FAILED:
                return countFailure(failures, config, "启动失败 STARTUP_FAILED");
            case RESTART_REQUESTED:
                // 页内重启是业务动作不是故障：立即重起且失败数原样保留
                return Decision.restartAfter(0L, failures);
            case SHUTDOWN_REQUESTED:
                return Decision.stop(0, Decision.StopKind.SHUTDOWN, summary(decl, "core 请求停机"));
            case FATAL_UNRECOVERABLE:
                return Decision.stop(0, Decision.StopKind.FATAL, summary(decl, "core 自判不可恢复"));
            case SWITCH_CORE:
                // 升级切换（P2 实现挂起请求的执行）；载荷由 Loop 注入
                return Decision.switchPending();
            case UPGRADE_ROLLBACK:
                // 新核自判不可用：翻回 previous 起旧核（P2）
                return Decision.rollback();
        }
        throw new IllegalArgumentException("未知退出原因: " + decl.getReason());
    }

    /**
     * 进程启动失败（{@link CoreProcess#start} 抛 IOException）的决策入口：起不来和跑不起来同罪，
     * 与运行期失败共用同一套计数与三振规则。摘要必须携带启动失败的异常文本——三振等人工时
     * 原因只存在于最后一行 [supervisor] 日志里，丢掉异常细节等于让排障从头猜。
     *
     * <p>无稳定窗入参：启动失败意味着从未 BOOT_OK，稳定窗清零语义不适用。
     */
    public static Decision onLaunchFailure(int consecutiveFailures, String launchFailure, SupervisorConfig config) {
        return countFailure(consecutiveFailures, config, "无法启动 core 进程: " + launchFailure);
    }

    /** 计失败：newCount = failures+1；超过三振上限 → CORE_FAILED 退 0 等人工，否则按退避表重起。 */
    private static Decision countFailure(int failures, SupervisorConfig config, String why) {
        int newCount = failures + 1;
        if (newCount > config.getMaxRestarts()) {
            return Decision.stop(0, Decision.StopKind.CORE_FAILED,
                    "连续失败 " + newCount + " 次超过三振上限 " + config.getMaxRestarts() + "，原因：" + why);
        }
        long delayMs = new BackoffSchedule(config.getBackoffMs()).delayMs(newCount);
        return Decision.restartAfter(delayMs, newCount);
    }

    /** 停机摘要带 reason 名与宣告原文——三振等人工时，原因只存在于服务日志的 [supervisor] 行里。 */
    private static String summary(ExitDeclaration decl, String prefix) {
        return prefix + "（" + decl.getReason().name() + "）" + (decl.getMessage().isEmpty() ? "" : ": " + decl.getMessage());
    }
}
