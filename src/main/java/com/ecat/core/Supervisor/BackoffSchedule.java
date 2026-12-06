package com.ecat.core.Supervisor;

/**
 * 退避表：第 n 次失败等表[n-1] 再做第 n 次重起，默认 1s / 5s / 15s。
 * 表长与三振上限配套（默认都是 3）；越界显式抛异常——策略层三振在先，走到越界说明上游错了。
 */
public final class BackoffSchedule {

    private final long[] backoffMs;

    public BackoffSchedule(long[] backoffMs) {
        if (backoffMs == null || backoffMs.length == 0) {
            throw new IllegalArgumentException("退避表不能为空");
        }
        this.backoffMs = backoffMs.clone();
    }

    /** failureCount 从 1 计：1 → 表[0]。 */
    public long delayMs(int failureCount) {
        if (failureCount < 1) {
            throw new IllegalArgumentException("失败数从 1 计，收到 " + failureCount);
        }
        if (failureCount > backoffMs.length) {
            throw new IllegalArgumentException("失败数 " + failureCount + " 超出退避表长度 " + backoffMs.length
                    + "——三振拦截应发生在策略层，走到这里说明上游错配");
        }
        return backoffMs[failureCount - 1];
    }
}
