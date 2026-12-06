package com.ecat.core.Supervisor;

/**
 * 心跳看门狗（无线程值对象）：只记「最近一条 HB 何时到」。
 * 初值 = 启动时刻（core 起来后 HB 线程 10s 一跳，首跳到达前看门狗不能误叫）；
 * 判卡死 = {@code now − lastHbAt > hbStaleMs}（严格大于，README §4⑥：60 秒没收到 → HUNG）。
 * 状态只被 SupervisorLoop 单线程读写（唯一持状态线程），无需同步。
 */
public final class HeartbeatWatchdog {

    private final long hbStaleMs;
    private long lastHbAt;

    public HeartbeatWatchdog(long startedAt, long hbStaleMs) {
        if (hbStaleMs < 0) {
            throw new IllegalArgumentException("hbStaleMs 必须 ≥ 0");
        }
        this.hbStaleMs = hbStaleMs;
        this.lastHbAt = startedAt;
    }

    /** 收到一条 HB：基线前移。 */
    public void onHeartbeat(long now) {
        this.lastHbAt = now;
    }

    /** now 时刻是否已判卡死（严格大于阈值）。 */
    public boolean isStale(long now) {
        return now - lastHbAt > hbStaleMs;
    }
}
