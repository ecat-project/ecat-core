package com.ecat.core.Supervisor;

import java.util.Objects;

/**
 * BOOT_OK 等待记录（无线程值对象）：单槽只记当前 runId 是否已收到 BOOT_OK，
 * 超时判定 = {@code now − startedAt > bootOkTimeoutMs}（超时按 STARTUP_FAILED，README §4①）。
 * 单槽：每次重起新 runId，上一轮记录随之作废——无界累记只会制造无人查询的死数据。
 * runId 不符的 BOOT_OK 由调用方丢弃（契约：与期望不符的事件一律丢弃），这里只做已收记录与超时算术。
 */
public final class BootOkAwait {

    private final long bootOkTimeoutMs;
    private String receivedRunId;

    public BootOkAwait(long bootOkTimeoutMs) {
        if (bootOkTimeoutMs < 0) {
            throw new IllegalArgumentException("bootOkTimeoutMs 必须 ≥ 0");
        }
        this.bootOkTimeoutMs = bootOkTimeoutMs;
    }

    /** 记录当前 runId 的 BOOT_OK 已收到（重起换 runId 后由新一轮覆盖）。 */
    public void markReceived(String runId) {
        this.receivedRunId = Objects.requireNonNull(runId, "runId");
    }

    /** 当前 runId 的 BOOT_OK 是否已收到；null 与 {@link #markReceived} 同规——NPE，不静默返回 false。 */
    public boolean isReceived(String runId) {
        return Objects.requireNonNull(runId, "runId").equals(receivedRunId);
    }

    /** 从 startedAt 起等 BOOT_OK 是否已超时（严格大于阈值）。 */
    public boolean isTimedOut(long startedAt, long now) {
        return now - startedAt > bootOkTimeoutMs;
    }
}
