package com.ecat.core.Supervisor.Protocol;

/**
 * 退出原因契约（冻结）：core 对每次有意退出在管道里先写 {@code EXIT reason=… code=…} 再退出，
 * 码与名固定配对（26 曾属 DUPLICATE_INSTANCE，随双实例锁取消退役，码不复用）。
 *
 * <p>仅 {@link #UNCLASSIFIED} 与 {@link #STARTUP_FAILED} 计入连续失败（三振判据）；
 * UNCLASSIFIED 同时是「无宣告」（kill -9、崩溃、没来得及写）的确定性归类。
 * 按 README 演进规则，未知 reason 名的安全默认也落在 UNCLASSIFIED。
 */
public enum ExitReason {
    UNCLASSIFIED(0, true),
    RESTART_REQUESTED(21, false),
    SWITCH_CORE(22, false),
    UPGRADE_ROLLBACK(23, false),
    STARTUP_FAILED(24, true),
    SHUTDOWN_REQUESTED(25, false),
    FATAL_UNRECOVERABLE(27, false);

    private final int code;
    private final boolean countsAsFailure;

    ExitReason(int code, boolean countsAsFailure) {
        this.code = code;
        this.countsAsFailure = countsAsFailure;
    }

    /** 线上与宣告里的配对码。 */
    public int code() {
        return code;
    }

    /** 是否计入连续失败（三振判据）。 */
    public boolean countsAsFailure() {
        return countsAsFailure;
    }

    /** 按名严格查找；未知名抛 IllegalArgumentException（容忍未知是调用层的语义，编解码层必须显式报畸形）。 */
    public static ExitReason byName(String name) {
        for (ExitReason r : values()) {
            if (r.name().equals(name)) {
                return r;
            }
        }
        throw new IllegalArgumentException("未知退出原因名: " + name);
    }
}
