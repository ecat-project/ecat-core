package com.ecat.core.Supervisor;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.Test;

/**
 * BootOkAwait 测试：runId 匹配记录与启动超时判定（无线程，时间由调用方注入）。
 * 断言只落在调用方可见的契约上（当前 runId 是否已收到、超时边界），不把单槽实现细节钉成契约。
 */
public class BootOkAwaitTest {

    @Test
    public void nullRunIdRejectedOnBothPaths() {
        BootOkAwait await = new BootOkAwait(180000L);
        try {
            await.markReceived(null);
            fail("markReceived(null) 必须抛 NPE");
        } catch (NullPointerException expected) {
            // 契约明确
        }
        try {
            await.isReceived(null);
            fail("isReceived(null) 与 markReceived(null) 行为必须一致——都拒绝，不静默返回 false");
        } catch (NullPointerException expected) {
            // 契约明确
        }
    }

    @Test
    public void notReceivedUntilMarked() {
        BootOkAwait await = new BootOkAwait(180000L);
        assertFalse(await.isReceived("run-1"));
        await.markReceived("run-1");
        assertTrue(await.isReceived("run-1"));
    }

    @Test
    public void runIdMismatchDiscarded() {
        BootOkAwait await = new BootOkAwait(180000L);
        await.markReceived("run-1");
        assertFalse("runId 不符的 BOOT_OK 一律丢弃（契约：与期望不符的事件丢弃）", await.isReceived("run-2"));
    }

    @Test
    public void newerRunReplacesOlderRecord() {
        // 重起换 runId 后，判定只对新一轮 runId 有意义；不断言旧 runId 的残留状态（那是实现细节）
        BootOkAwait await = new BootOkAwait(180000L);
        await.markReceived("run-1");
        await.markReceived("run-2");
        assertTrue(await.isReceived("run-2"));
    }

    @Test
    public void timeoutBoundary() {
        BootOkAwait await = new BootOkAwait(180000L);
        long startedAt = 10_000L;
        assertFalse(await.isTimedOut(startedAt, startedAt + 180_000L));
        assertTrue(await.isTimedOut(startedAt, startedAt + 180_001L));
    }
}
