package com.ecat.core.Supervisor;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/** HeartbeatWatchdog 测试：无线程值对象，时钟全由调用方注入，边界判定 now − lastHbAt &gt; 阈值。 */
public class HeartbeatWatchdogTest {

    private static final long START = 1_000_000L;

    @Test
    public void freshAtStartEvenWithoutHeartbeat() {
        HeartbeatWatchdog dog = new HeartbeatWatchdog(START, 60000L);
        // 初值=启动时刻：启动后 60s 内不算卡死；恰好 60s 也不算（严格大于）
        assertFalse(dog.isStale(START + 59_999L));
        assertFalse(dog.isStale(START + 60_000L));
        assertTrue(dog.isStale(START + 60_001L));
    }

    @Test
    public void heartbeatRefreshesBaseline() {
        HeartbeatWatchdog dog = new HeartbeatWatchdog(START, 60000L);
        long hbAt = START + 1000L;
        dog.onHeartbeat(hbAt);
        // 基线从「最近一条心跳」重算，而不是启动时刻
        assertFalse(dog.isStale(hbAt + 60_000L));
        assertTrue(dog.isStale(hbAt + 60_001L));
    }

    @Test
    public void staleGapMeasuredFromLastHeartbeat() {
        HeartbeatWatchdog dog = new HeartbeatWatchdog(START, 60000L);
        dog.onHeartbeat(START + 50_000L);
        // 启动后 110s 处，但最近心跳在 50s 处：距上次心跳 60s 整，仍未卡死
        assertFalse(dog.isStale(START + 110_000L));
        assertTrue(dog.isStale(START + 110_001L));
    }

    @Test
    public void customThresholdHonored() {
        HeartbeatWatchdog dog = new HeartbeatWatchdog(START, 500L);
        assertFalse(dog.isStale(START + 500L));
        assertTrue(dog.isStale(START + 501L));
    }
}
