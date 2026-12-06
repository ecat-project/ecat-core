package com.ecat.core.Supervisor;

import com.ecat.core.Supervisor.Protocol.Message;

import lombok.Getter;

/**
 * 决策输出（纯函数值对象，{@link SupervisorPolicy} 的返回类型）。
 * 五种决策：退避后重起 / 停（三选一语义）/ 切换（P2）/ 回退（P2）/ 不动作。
 * 只携带数据不执行动作——起进程、写日志、退 JVM 都是有副作用层（SupervisorLoop）的事。
 */
@Getter
public final class Decision {

    public enum Kind { RESTART_AFTER, STOP, SWITCH, ROLLBACK, NONE }

    /** 停机三语义：三振等人工 / 响应 core 停机请求 / core 自判不可恢复。对服务管理器都退 0（有意停止，壳不重拉）。 */
    public enum StopKind { CORE_FAILED, SHUTDOWN, FATAL }

    private final Kind kind;
    /** RESTART_AFTER：重起前退避毫秒（0 = 立即重起，如 RESTART_REQUESTED）。 */
    private final long delayMs;
    /** RESTART_AFTER：计失败后的新连续失败数（RESTART_REQUESTED 不计失败，原样保留）。 */
    private final int newFailures;
    /** STOP：supervisor 进程自身的退出码（0 = 有意停止）。 */
    private final int exitCode;
    /** STOP：停机语义类别。 */
    private final StopKind stopKind;
    /** STOP：事件日志摘要（[supervisor] 行的内容，落 core-api.log 供三振排障）。 */
    private final String logSummary;
    /**
     * SWITCH：待执行的切换请求。纯函数层拿不到挂起的 SWITCH 请求（那是 SupervisorLoop 持有的状态），
     * 本期（P0 只定契约）此位为 null，P2 的 UpgradeSwitch.apply 注入真值——与 haltAt 崩溃缝同性质的契约位。
     */
    private final Message.Switch switchMessage;

    private Decision(Kind kind, long delayMs, int newFailures, int exitCode,
            StopKind stopKind, String logSummary, Message.Switch switchMessage) {
        this.kind = kind;
        this.delayMs = delayMs;
        this.newFailures = newFailures;
        this.exitCode = exitCode;
        this.stopKind = stopKind;
        this.logSummary = logSummary;
        this.switchMessage = switchMessage;
    }

    /** 退避后重起，携带计失败后的新失败数。 */
    public static Decision restartAfter(long delayMs, int newFailures) {
        if (delayMs < 0) {
            throw new IllegalArgumentException("退避毫秒必须 ≥ 0");
        }
        if (newFailures < 0) {
            throw new IllegalArgumentException("失败数必须 ≥ 0（RESTART_REQUESTED 保留原值，不从 0 起算）");
        }
        return new Decision(Kind.RESTART_AFTER, delayMs, newFailures, 0, null, null, null);
    }

    /** 停：supervisor 以明确码退出。 */
    public static Decision stop(int exitCode, StopKind stopKind, String logSummary) {
        if (stopKind == null) {
            throw new IllegalArgumentException("stopKind 不能为 null");
        }
        if (logSummary == null || logSummary.isEmpty()) {
            throw new IllegalArgumentException("停机决策必须携带日志摘要——三振等人工时原因只存在于服务日志");
        }
        return new Decision(Kind.STOP, 0, 0, exitCode, stopKind, logSummary, null);
    }

    /** SWITCH_CORE 宣告的决策形态：动作已定，载荷位由持有挂起请求的 Loop 注入（本期 null）。 */
    public static Decision switchPending() {
        return new Decision(Kind.SWITCH, 0, 0, 0, null, null, null);
    }

    /** Loop 注入挂起的 SWITCH 请求（通道里留存的载荷；纯函数决策层拿不到通道状态）。 */
    Decision withSwitchMessage(Message.Switch switchMessage) {
        return new Decision(Kind.SWITCH, delayMs, newFailures, exitCode, stopKind, logSummary, switchMessage);
    }

    /** 回退：翻回 previous 起旧核（P2）。 */
    public static Decision rollback() {
        return new Decision(Kind.ROLLBACK, 0, 0, 0, null, null, null);
    }

    /** 不动作（STOP / SWITCH 因果由外部驱动，决策层无话可说）。 */
    public static Decision none() {
        return new Decision(Kind.NONE, 0, 0, 0, null, null, null);
    }
}
