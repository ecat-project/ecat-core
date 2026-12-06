package com.ecat.core.Supervisor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import com.ecat.core.Supervisor.Protocol.ExitReason;

import org.junit.Test;

/**
 * SupervisorPolicy 决策表测试：表驱动覆盖 cause × 宣告 × 失败数 0..4 全组合；
 * 三振边界、RESTART_REQUESTED 不计失败、意图优先（HUNG / BOOT_TIMEOUT 不读宣告）、
 * 稳定窗清零并入 decide 的组合行为。期望值按契约表（设计 §5.1 / README §4⑤）逐行推导，
 * 不由实现反推。
 */
public class SupervisorPolicyTest {

    private final SupervisorConfig config = SupervisorConfig.defaults();

    /** 一行决策期望：cause+宣告+失败数+稳定窗运行时长 → 决策类型与载荷。 */
    private static final class Row {
        final TerminationCause cause;
        final ExitDeclaration decl;
        final int failures;
        /** 距 BOOT_OK 的运行毫秒数：0 = 刚 BOOT_OK（远未达稳定窗）。 */
        final long uptimeSinceBootOkMs;
        final Decision.Kind kind;
        final long delayMs;
        final int newFailures;
        final Decision.StopKind stopKind;

        Row(TerminationCause cause, ExitDeclaration decl, int failures, long uptimeSinceBootOkMs,
                Decision.Kind kind, long delayMs, int newFailures, Decision.StopKind stopKind) {
            this.cause = cause;
            this.decl = decl;
            this.failures = failures;
            this.uptimeSinceBootOkMs = uptimeSinceBootOkMs;
            this.kind = kind;
            this.delayMs = delayMs;
            this.newFailures = newFailures;
            this.stopKind = stopKind;
        }
    }

    private static ExitDeclaration decl(ExitReason reason) {
        return ExitDeclaration.of(reason, "测试宣告");
    }

    /** 失败计数行的期望：第 n 次失败 → 退避表[n] 重起；超过 maxRestarts(3) → 三振停。 */
    private static Row[] failureCountingRows(TerminationCause cause, ExitDeclaration d) {
        return new Row[] {
            new Row(cause, d, 0, 0L, Decision.Kind.RESTART_AFTER, 1000L, 1, null),
            new Row(cause, d, 1, 0L, Decision.Kind.RESTART_AFTER, 5000L, 2, null),
            new Row(cause, d, 2, 0L, Decision.Kind.RESTART_AFTER, 15000L, 3, null),
            new Row(cause, d, 3, 0L, Decision.Kind.STOP, 0L, 0, Decision.StopKind.CORE_FAILED),
            new Row(cause, d, 4, 0L, Decision.Kind.STOP, 0L, 0, Decision.StopKind.CORE_FAILED),
        };
    }

    private Row[] buildTable() {
        List<Row> rows = new ArrayList<>();
        Row[] hungRows = failureCountingRows(TerminationCause.HUNG, null);
        Row[] bootTimeoutRows = failureCountingRows(TerminationCause.BOOT_TIMEOUT, null);
        // 运维 stop 与切换由外部驱动，与宣告/失败数无关 → None
        for (int f = 0; f <= 4; f++) {
            rows.add(new Row(TerminationCause.STOP, null, f, 0L, Decision.Kind.NONE, 0, 0, null));
            rows.add(new Row(TerminationCause.SWITCH, null, f, 0L, Decision.Kind.NONE, 0, 0, null));
            // HUNG / BOOT_TIMEOUT 都是 supervisor 主动硬杀：意图优先，即使 hook 来得及写 25 也不采信（README §1.5 / §5.1）
            rows.add(new Row(TerminationCause.HUNG, decl(ExitReason.SHUTDOWN_REQUESTED), f, 0L,
                    hungRows[f].kind, hungRows[f].delayMs, hungRows[f].newFailures, hungRows[f].stopKind));
            rows.add(new Row(TerminationCause.BOOT_TIMEOUT, decl(ExitReason.SHUTDOWN_REQUESTED), f, 0L,
                    bootTimeoutRows[f].kind, bootTimeoutRows[f].delayMs, bootTimeoutRows[f].newFailures,
                    bootTimeoutRows[f].stopKind));
        }
        // PROCESS_EXIT：无宣告 / UNCLASSIFIED / STARTUP_FAILED 计失败
        rows.addAll(Arrays.asList(failureCountingRows(TerminationCause.PROCESS_EXIT, null)));
        rows.addAll(Arrays.asList(failureCountingRows(TerminationCause.PROCESS_EXIT, decl(ExitReason.UNCLASSIFIED))));
        rows.addAll(Arrays.asList(failureCountingRows(TerminationCause.PROCESS_EXIT, decl(ExitReason.STARTUP_FAILED))));
        // RESTART_REQUESTED：立即重起，失败数不变
        for (int f = 0; f <= 4; f++) {
            rows.add(new Row(TerminationCause.PROCESS_EXIT, decl(ExitReason.RESTART_REQUESTED), f, 0L,
                    Decision.Kind.RESTART_AFTER, 0L, f, null));
        }
        // SHUTDOWN_REQUESTED / FATAL_UNRECOVERABLE：停（退 0），与失败数无关；SWITCH_CORE / UPGRADE_ROLLBACK：P2 动作
        for (int f = 0; f <= 4; f++) {
            rows.add(new Row(TerminationCause.PROCESS_EXIT, decl(ExitReason.SHUTDOWN_REQUESTED), f, 0L,
                    Decision.Kind.STOP, 0L, 0, Decision.StopKind.SHUTDOWN));
            rows.add(new Row(TerminationCause.PROCESS_EXIT, decl(ExitReason.FATAL_UNRECOVERABLE), f, 0L,
                    Decision.Kind.STOP, 0L, 0, Decision.StopKind.FATAL));
            rows.add(new Row(TerminationCause.PROCESS_EXIT, decl(ExitReason.SWITCH_CORE), f, 0L,
                    Decision.Kind.SWITCH, 0L, 0, null));
            rows.add(new Row(TerminationCause.PROCESS_EXIT, decl(ExitReason.UPGRADE_ROLLBACK), f, 0L,
                    Decision.Kind.ROLLBACK, 0L, 0, null));
        }
        return rows.toArray(new Row[0]);
    }

    @Test
    public void decisionTableCoversAllCauseReasonFailureCombinations() {
        for (Row row : buildTable()) {
            Decision d = SupervisorPolicy.decide(row.cause, row.decl, row.failures, row.uptimeSinceBootOkMs, config);
            String where = row.cause + "/" + (row.decl == null ? "无宣告" : row.decl.getReason().name())
                    + "/failures=" + row.failures + "/uptime=" + row.uptimeSinceBootOkMs;
            assertEquals(where + " 决策类型", row.kind, d.getKind());
            if (row.kind == Decision.Kind.RESTART_AFTER) {
                assertEquals(where + " 退避毫秒", row.delayMs, d.getDelayMs());
                assertEquals(where + " 新失败数", row.newFailures, d.getNewFailures());
            }
            if (row.kind == Decision.Kind.STOP) {
                assertEquals(where + " 停机类别", row.stopKind, d.getStopKind());
                assertEquals(where + " 服务管理器语义退 0", 0, d.getExitCode());
                assertTrue(where + " 停机必须带日志摘要", d.getLogSummary() != null && !d.getLogSummary().isEmpty());
            }
        }
    }

    @Test
    public void threeStrikesBoundaryFourthFailureStops() {
        // 第 3 次失败仍重起（退避 15s），第 4 次失败 → CORE_FAILED 退 0 等人工（壳不重拉）
        Decision third = SupervisorPolicy.decide(TerminationCause.PROCESS_EXIT, null, 2, 0L, config);
        assertEquals(Decision.Kind.RESTART_AFTER, third.getKind());
        assertEquals(15000L, third.getDelayMs());
        Decision fourth = SupervisorPolicy.decide(TerminationCause.PROCESS_EXIT, null, 3, 0L, config);
        assertEquals(Decision.Kind.STOP, fourth.getKind());
        assertEquals(Decision.StopKind.CORE_FAILED, fourth.getStopKind());
        assertEquals(0, fourth.getExitCode());
    }

    @Test
    public void restartRequestedDoesNotCountFailure() {
        for (int f = 0; f <= 4; f++) {
            Decision d = SupervisorPolicy.decide(TerminationCause.PROCESS_EXIT,
                    decl(ExitReason.RESTART_REQUESTED), f, 0L, config);
            assertEquals(Decision.Kind.RESTART_AFTER, d.getKind());
            assertEquals("页内重不计失败，失败数原样保留", f, d.getNewFailures());
            assertEquals(0L, d.getDelayMs());
        }
    }

    @Test
    public void startupFailedAndMissingDeclarationCountFailure() {
        assertEquals(Decision.Kind.RESTART_AFTER, SupervisorPolicy.decide(
                TerminationCause.PROCESS_EXIT, decl(ExitReason.STARTUP_FAILED), 0, 0L, config).getKind());
        assertEquals(Decision.Kind.RESTART_AFTER, SupervisorPolicy.decide(
                TerminationCause.PROCESS_EXIT, null, 0, 0L, config).getKind());
        // 两者退避口径一致：都按第 1 次失败退避 1s
        assertEquals(1000L, SupervisorPolicy.decide(
                TerminationCause.PROCESS_EXIT, decl(ExitReason.STARTUP_FAILED), 0, 0L, config).getDelayMs());
    }

    @Test
    public void hungAndBootTimeoutIgnoreDeclarationByIntentPriority() {
        // core 被 destroy 时 hook 可能补写 25——那是被打出来的，按 HUNG / BOOT_TIMEOUT 计失败而不是按停机
        for (TerminationCause killed : new TerminationCause[] {TerminationCause.HUNG, TerminationCause.BOOT_TIMEOUT}) {
            Decision d = SupervisorPolicy.decide(killed,
                    ExitDeclaration.of(ExitReason.SHUTDOWN_REQUESTED, "被打出来的"), 0, 0L, config);
            assertEquals(killed + " 不读宣告", Decision.Kind.RESTART_AFTER, d.getKind());
            assertEquals(1, d.getNewFailures());
        }
    }

    @Test
    public void bootTimeoutSummaryNamesBootTimeout() {
        // 三振摘要必须写明 boot 超时——排障时与 HUNG（心跳停）区分
        Decision d = SupervisorPolicy.decide(TerminationCause.BOOT_TIMEOUT, null, 3, 0L, config);
        assertEquals(Decision.Kind.STOP, d.getKind());
        assertTrue("摘要应写明 boot 超时，实际：" + d.getLogSummary(), d.getLogSummary().contains("boot 超时"));
    }

    @Test
    public void switchCoreDeclaresSwitchAction() {
        Decision d = SupervisorPolicy.decide(TerminationCause.PROCESS_EXIT,
                decl(ExitReason.SWITCH_CORE), 0, 0L, config);
        assertEquals(Decision.Kind.SWITCH, d.getKind());
        // 纯函数层拿不到挂起的 SWITCH 请求（那是 Loop 持有的状态，§6.6）——载荷位留空由 P2 的 UpgradeSwitch.apply 注入
        assertNull(d.getSwitchMessage());
    }

    @Test
    public void stableWindowResetFoldsIntoDecide() {
        // 失败数=3 且稳定运行达标 → 先归零再计数：按第 1 次失败重起而非停机
        Decision restarted = SupervisorPolicy.decide(TerminationCause.PROCESS_EXIT, null, 3, 600_000L, config);
        assertEquals(Decision.Kind.RESTART_AFTER, restarted.getKind());
        assertEquals(1000L, restarted.getDelayMs());
        assertEquals(1, restarted.getNewFailures());
        // 失败数=3 且未达标 → 第 4 次失败，三振停
        Decision stopped = SupervisorPolicy.decide(TerminationCause.PROCESS_EXIT, null, 3, 599_999L, config);
        assertEquals(Decision.Kind.STOP, stopped.getKind());
        assertEquals(Decision.StopKind.CORE_FAILED, stopped.getStopKind());
    }

    @Test
    public void stableWindowBoundaryResetsBeforeCountingForAllCountingCauses() {
        // 边界值本身算稳定（≥ stableUptimeMs）；HUNG / BOOT_TIMEOUT 同样先归零再计数
        long stable = config.getStableUptimeMs();
        for (TerminationCause cause : new TerminationCause[] {
                TerminationCause.PROCESS_EXIT, TerminationCause.HUNG, TerminationCause.BOOT_TIMEOUT}) {
            Decision atBoundary = SupervisorPolicy.decide(cause, null, 3, stable, config);
            assertEquals(cause + " 稳定窗边界归零", Decision.Kind.RESTART_AFTER, atBoundary.getKind());
            assertEquals(1, atBoundary.getNewFailures());
            Decision belowBoundary = SupervisorPolicy.decide(cause, null, 3, stable - 1, config);
            assertEquals(cause + " 未达标不停机不归零", Decision.Kind.STOP, belowBoundary.getKind());
        }
    }

    @Test
    public void stopSummaryNamesTheCause() {
        Decision shutdown = SupervisorPolicy.decide(TerminationCause.PROCESS_EXIT,
                ExitDeclaration.of(ExitReason.SHUTDOWN_REQUESTED, "systemctl stop"), 0, 0L, config);
        assertTrue(shutdown.getLogSummary().contains("SHUTDOWN_REQUESTED"));
        assertTrue("宣告原文进摘要", shutdown.getLogSummary().contains("systemctl stop"));
        Decision coreFailed = SupervisorPolicy.decide(TerminationCause.PROCESS_EXIT, null, 3, 0L, config);
        assertTrue(coreFailed.getLogSummary().contains("4"));
    }

    @Test
    public void launchFailureCountsLikeRuntimeFailureAndCarriesTheError() {
        // 起不来和跑不起来同罪：与运行期失败共用同一套计数与三振（第 n 次失败 → 退避表[n]）
        Decision first = SupervisorPolicy.onLaunchFailure(0, "java.io.IOException: 选项文件不存在", config);
        assertEquals(Decision.Kind.RESTART_AFTER, first.getKind());
        assertEquals(1000L, first.getDelayMs());
        assertEquals(1, first.getNewFailures());
        Decision third = SupervisorPolicy.onLaunchFailure(2, "java.io.IOException: 选项文件不存在", config);
        assertEquals(15000L, third.getDelayMs());
        // 三振摘要必须携带异常文本——三振等人工时原因只存在于最后一行 [supervisor] 日志里
        Decision fourth = SupervisorPolicy.onLaunchFailure(3, "java.io.IOException: 选项文件不存在", config);
        assertEquals(Decision.Kind.STOP, fourth.getKind());
        assertEquals(Decision.StopKind.CORE_FAILED, fourth.getStopKind());
        assertTrue("摘要必须携带启动失败详情，实际：" + fourth.getLogSummary(),
                fourth.getLogSummary().contains("选项文件不存在"));
    }

    @Test
    public void missingDeclarationSummaryDoesNotClaimUndeclaredAsFact() {
        // decl=null 覆盖「core 未宣告」与「宣告行无法解析」两种情形——摘要不得写死「无宣告」，
        // 区分由 Loop 依据解码 kind 的 WARN 行完成，策略层摘要只如实说「无可采信宣告」。
        // 走三振停机路径（failures=3）才有摘要可验
        Decision d = SupervisorPolicy.decide(TerminationCause.PROCESS_EXIT, null, 3, 0L, config);
        assertEquals(Decision.Kind.STOP, d.getKind());
        assertTrue("摘要应覆盖两种情形，实际：" + d.getLogSummary(),
                d.getLogSummary().contains("未宣告或宣告行无法解析"));
    }

    @Test
    public void nullCauseIsRejected() {
        try {
            SupervisorPolicy.decide(null, null, 0, 0L, config);
            org.junit.Assert.fail("cause=null 必须抛异常，不猜测兜底");
        } catch (NullPointerException | IllegalArgumentException expected) {
            // 契约明确
        }
    }
}
