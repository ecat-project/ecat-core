package com.ecat.core.Supervisor;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Arrays;
import java.util.Properties;
import java.util.ArrayDeque;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ecat.core.Supervisor.Protocol.ExitReason;

/**
 * SupervisorLoop 状态机测试：脚本化假进程（覆写 CoreProcess 的 isAlive/waitFor/exitValue/kill，
 * stdout 喂协议行脚本）+ 注入时钟与睡眠，不起真 JVM，全确定性——无固定等待。
 *
 * <p>确定性手段：时钟由假进程的每次 waitFor 推进一格（「轮询一次 = 时间前进一格」，与线上
 * 1s 轮询同构）；泵是否消费完 stdout 脚本，以泵线程死亡为准（ProtocolReader 读到 EOF 即退出，
 * 最后一行必已处理完，比「字节读完」严格，无处理竞态）；退避睡眠的「被停机打断」由注入的
 * sleeper 主动触发，不等真实时间。
 */
public class SupervisorLoopTest {

    private static final String SOH = "\u0001";

    private final ByteArrayOutputStream logCapture = new ByteArrayOutputStream();
    private final AtomicLong clock = new AtomicLong(1000L);
    private final List<Long> sleeps = new ArrayList<>();
    /** 置位后下一次退避睡眠触发 markStopping 并中断：覆盖「退避期间收到停机请求」路径。 */
    private final AtomicBoolean stopOnNextSleep = new AtomicBoolean(false);

    private SupervisorLoop loop;

    @Before
    public void injectLogOutput() throws UnsupportedEncodingException {
        SupervisorLog.setOutput(new PrintStream(logCapture, true, StandardCharsets.UTF_8.name()));
    }

    @After
    public void restoreLogOutput() {
        SupervisorLog.setOutput(null);
    }

    // ---- 场景：宣告驱动 ----

    @Test
    public void restartRequestedDeclarationRestartsImmediatelyWithNewRunId() throws Exception {
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        launcher.rounds.add(runId -> new ScriptedProcess(exitLine(ExitReason.RESTART_REQUESTED, "integration-upgrade"),
                exitAnswers(true), 21, 1000L, clock, null, null, null, settleVia(loopRef)));
        // 第二轮：BOOT_OK 后常驻（轮询停在闩上），靠 markStopping 结束
        launcher.rounds.add(runId -> new ScriptedProcess(bootOkLine(runId),
                exitAnswers(false), 0, 1000L, clock, new CountDownLatch(1), null, null, settleVia(loopRef)));

        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.defaults(), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        await().atMost(5, TimeUnit.SECONDS).until(() -> launcher.runIds.size() == 2);
        theLoop.markStopping();
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
        assertEquals(2, launcher.runIds.size());
        assertNotEquals("重起必须换新 runId（core 以它为身份）", launcher.runIds.get(0), launcher.runIds.get(1));
        assertTrue("RESTART_REQUESTED 是立即重起，不得有退避睡眠", sleeps.isEmpty());
    }

    @Test
    public void shutdownDeclarationStopsWithZero() throws Exception {
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        launcher.rounds.add(runId -> new ScriptedProcess(exitLine(ExitReason.SHUTDOWN_REQUESTED, "ops-stop"),
                exitAnswers(true), 25, 1000L, clock, null, null, null, settleVia(loopRef)));

        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.defaults(), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        assertEquals(0, rc.get(5, TimeUnit.SECONDS).intValue());
        assertEquals(1, launcher.runIds.size());
        assertTrue("停机决策后不得重起", sleeps.isEmpty());
        assertTrue(logs().contains("SHUTDOWN_REQUESTED"));
        assertTrue(logs().contains("core 请求停机"));
    }

    @Test
    public void fourUnclassifiedFailuresTripCoreFailedWithBackoffSequence() throws Exception {
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        for (int round = 0; round < 4; round++) {
            launcher.rounds.add(runId -> new ScriptedProcess("", exitAnswers(true), 1,
                    1000L, clock, null, null, null, settleVia(loopRef)));
        }

        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.defaults(), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        assertEquals(0, rc.get(10, TimeUnit.SECONDS).intValue());
        assertEquals(4, launcher.runIds.size());
        assertEquals("退避序列必须是退避表原值 1s/5s/15s",
                Arrays.asList(1000L, 5000L, 15000L), sleeps);
        assertTrue(logs().contains("连续失败 4 次"));
        assertTrue(logs().contains("CORE_FAILED"));
    }

    // ---- 场景：supervisor 主动硬杀 ----

    @Test
    public void heartbeatStallAfterBootOkTriggersHungAndKill() throws Exception {
        stopOnNextSleep.set(true); // HUNG 强杀后的退避睡眠即被停机打断：测试在第一轮的退避中结束
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        launcher.rounds.add(runId -> new ScriptedProcess(bootOkLine(runId),
                exitAnswers(false), 0, 10_000L, clock, null, null, null, settleVia(loopRef)));

        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.defaults(), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        assertEquals(143, rc.get(10, TimeUnit.SECONDS).intValue());
        ScriptedProcess first = launcher.processes.get(0);
        assertEquals("HUNG 必须走强杀（宽限 = killGraceMs）",
                Collections.singletonList(5000L), first.killCalls);
        assertEquals("退避被打断后不得再起第二轮", 1, launcher.runIds.size());
        assertTrue(logs().contains("RUNNING"));
        assertTrue(logs().contains("HUNG"));
    }

    @Test
    public void bootOkTimeoutTriggersKillAndRestart() throws Exception {
        stopOnNextSleep.set(true);
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        // 有心跳（HB 行喂泵）但永远不来 BOOT_OK：hbStaleMs 调大，让 BOOT_TIMEOUT 先于 HUNG
        launcher.rounds.add(runId -> new ScriptedProcess("\n" + SOH + "HB ts=42\n",
                exitAnswers(false), 0, 1000L, clock, null, null, null, settleVia(loopRef)));

        SupervisorConfig config = configWith(5000L, 999_999_999L);
        SupervisorLoop theLoop = newLoop(launcher, config, loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        assertEquals(143, rc.get(10, TimeUnit.SECONDS).intValue());
        ScriptedProcess first = launcher.processes.get(0);
        assertEquals("BOOT_TIMEOUT 与 HUNG 同规：必须强杀",
                Collections.singletonList(5000L), first.killCalls);
        assertTrue(logs().contains("BOOT_TIMEOUT"));
    }

    // ---- 场景：stopping 优先于一切评估 ----

    @Test
    public void stoppingDuringWaitForPreventsRestart() throws Exception {
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        AtomicBoolean enteredPoll = new AtomicBoolean(false);
        launcher.rounds.add(runId -> new ScriptedProcess("", exitAnswers(false), 0, 1000L,
                clock, new CountDownLatch(1), null, enteredPoll, settleVia(loopRef)));

        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.defaults(), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        await().atMost(5, TimeUnit.SECONDS).untilTrue(enteredPoll);
        theLoop.markStopping();
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
        assertEquals("stopping 置位后绝不能把 core 拉起来", 1, launcher.runIds.size());
        assertTrue(sleeps.isEmpty());
    }

    @Test
    public void stoppingBeforeRunStartsNothing() throws Exception {
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.defaults(), loopRef);
        theLoop.markStopping();
        FutureTask<Integer> rc = runInBackground(theLoop);
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
        assertEquals(0, launcher.runIds.size());
    }

    // ---- 场景：心跳接线（持续喂 HB 不得误判 HUNG）----

    @Test
    public void continuouslyFedHeartbeatsSuppressHungJudgement() throws Exception {
        // 持续喂 HB 的 core 不得判 HUNG。HB 到达必须有真实时间分布——预载脚本会被泵瞬间吃完，
        // 所有 HB 记在同一时刻，那测的是「启动后静默」不是「持续」；管道逐行喂（泵阻塞在读上）
        // + loop 与通道同用真实墙钟：只要 HB 跟得上，now − lastHb 恒小于停滞阈值
        stopOnNextSleep.set(true); // 若误判 HUNG，强杀后的退避立即被停机打断：测试快速终局
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        PipedOutputStream hbWriter = new PipedOutputStream();
        PipedInputStream hbReader = new PipedInputStream(hbWriter, 4096);
        launcher.rounds.add(runId -> {
            ScriptedProcess process = new ScriptedProcess(hbReader, exitAnswers(false), 0,
                    0L, 20L, clock, null, null, null, null);
            Thread feeder = new Thread(() -> {
                try {
                    hbWriter.write(("\n" + SOH + "BOOT_OK runId=" + runId
                            + " jar=/opt/ecat/ecat-core.jar version=4.4.1 bootMs=1\n")
                            .getBytes(StandardCharsets.UTF_8));
                    for (int i = 0; i < 15; i++) {
                        Thread.sleep(100L);
                        hbWriter.write((SOH + "HB ts=" + i + "\n").getBytes(StandardCharsets.UTF_8));
                    }
                    // 喂完不关管：泵停在读上等下一条，管道由本用例收尾时关闭
                } catch (IOException | InterruptedException ignored) {
                    // 测试收尾关闭管道：喂线线程自然退出
                }
            }, "hb-feeder");
            feeder.setDaemon(true);
            feeder.start();
            return process;
        });

        // loop 与通道同用真实墙钟；hbStaleMs=5000，HB 每 100ms 一条、轮询每 20ms 一次——
        // 到达时刻恒新鲜，判 HUNG 即接线断裂
        SupervisorLoop theLoop = new SupervisorLoop(configWith(999_999_999L, 5000L), testSpec(),
                launcher, System::currentTimeMillis, sleeps::add);
        loopRef.set(theLoop);
        FutureTask<Integer> rc = runInBackground(theLoop);

        await().atMost(5, TimeUnit.SECONDS).until(() ->
                !launcher.processes.isEmpty() && launcher.processes.get(0).polls.get() >= 10);
        theLoop.markStopping();
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
        hbWriter.close(); // 泵读到 EOF 自然结束，不留挂着的读线程
        assertTrue("持续收到 HB 的 core 不得判 HUNG 强杀", launcher.processes.get(0).killCalls.isEmpty());
        assertFalse("日志不得出现 HUNG 判定", logs().contains("判 HUNG"));
    }

    // ---- 场景：BOOT_OK 只认一次（收到后不再按 boot 超时评估）----

    @Test
    public void bootOkIsCountedOnceAndHealthyRunnerSurvivesBootTimeout() throws Exception {
        stopOnNextSleep.set(true);
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        launcher.rounds.add(runId -> new ScriptedProcess("\n" + SOH + "BOOT_OK runId=" + runId
                        + " jar=/opt/ecat/ecat-core.jar version=4.4.1 bootMs=1\n"
                        + SOH + "HB ts=1\n" + SOH + "HB ts=2\n" + SOH + "HB ts=3\n",
                exitAnswers(false), 0, 1000L, clock, null, null, null, settleVia(loopRef)));

        // bootOkTimeoutMs=3000：BOOT_OK 已收到后若仍参与超时评估，第 4 次轮询（4s）必误杀健康 core
        SupervisorLoop theLoop = newLoop(launcher, configWith(3000L, 999_999_999L), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        await().atMost(5, TimeUnit.SECONDS).until(() -> launcher.processes.get(0).polls.get() >= 6);
        theLoop.markStopping();
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
        assertEquals("BOOT_OK 只认一次，不得随轮询重复记", 1, countOccurrences(logs(), "core BOOT_OK"));
        assertTrue("BOOT_OK 之后的 core 不得再被 boot 超时强杀", launcher.processes.get(0).killCalls.isEmpty());
        assertFalse(logs().contains("BOOT_TIMEOUT"));
    }

    // ---- 场景：稳定窗清零（跨重启窗退避必须回落到首档）----

    @Test
    public void stableUptimeResetsFailureCountAcrossRestartWindows() throws Exception {
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        // 3 轮「BOOT_OK 后跑满稳定窗再退」：每轮 uptime ≥ 稳定窗 → 失败数清零，退避永远从首档起
        for (int round = 0; round < 3; round++) {
            launcher.rounds.add(runId -> new ScriptedProcess(bootOkLine(runId),
                    pollThenExit(8), 1, 1000L, clock, null, null, null, settleVia(loopRef)));
        }
        // 3 轮快败（无 BOOT_OK 即退）：清零后从 1 爬到 4，第 4 次才三振
        for (int round = 0; round < 3; round++) {
            launcher.rounds.add(runId -> new ScriptedProcess("", exitAnswers(true), 1,
                    1000L, clock, null, null, null, settleVia(loopRef)));
        }

        Properties props = new Properties();
        props.setProperty("stableUptimeMs", "5000");
        props.setProperty("hbStaleMs", "999999999");
        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.fromProperties(props), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        assertEquals(0, rc.get(15, TimeUnit.SECONDS).intValue());
        assertEquals("稳定轮把失败数清零：退避序列必须是 1s/1s/1s 再从 1s/5s/15s 爬坡",
                Arrays.asList(1000L, 1000L, 1000L, 5000L, 15000L), sleeps);
        assertEquals("三振前共 6 轮（3 稳定 + 3 快败）", 6, launcher.runIds.size());
        assertTrue(logs().contains("CORE_FAILED"));
    }

    // ---- 场景：宣告后停机卡死（core 已宣告退出却迟迟不死，hook 卡死时 HB 照跳，HUNG 抓不到）----

    @Test
    public void declaredExitThenStuckCoreIsKilledAndEvaluatedByDeclaration() throws Exception {
        // 计时起点 = 泵读到 EXIT 行的时刻（CoreChannel.declaredExitAt，与 loop 同一注入钟）；
        // stopTimeoutMs=300，假进程轮询即时返回（不睡眠），「有界等待 kill 被调」即确定性判据——
        // 修前 loop 永不返回，此等待超时即红
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        // 第一轮：BOOT_OK + 宣告 21（RESTART_REQUESTED）后「卡死不退」；每轮询推进 1s（注入钟
        // 只在轮询里走，宣告计时靠它越过 300ms 预算）
        launcher.rounds.add(runId -> new ScriptedProcess(
                "\n" + SOH + "BOOT_OK runId=" + runId + " jar=/opt/ecat/ecat-core.jar version=4.4.1 bootMs=1\n"
                        + SOH + "EXIT reason=RESTART_REQUESTED code=21 message=integration-upgrade\n",
                exitAnswers(false), 21, 1000L, clock, null, null, null, settleVia(loopRef)));
        // 第二轮：BOOT_OK 后常驻，markStopping 收尾
        launcher.rounds.add(runId -> new ScriptedProcess(bootOkLine(runId),
                exitAnswers(false), 0, 1000L, clock, new CountDownLatch(1), null, null, settleVia(loopRef)));

        Properties props = new Properties();
        props.setProperty("stopTimeoutMs", "300");
        props.setProperty("hbStaleMs", "999999999"); // HUNG 关掉：宣告后 HB 线程照跳，HUNG 本来也抓不到
        props.setProperty("bootOkTimeoutMs", "999999999");
        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.fromProperties(props), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        await().atMost(5, TimeUnit.SECONDS).until(() -> !launcher.processes.isEmpty());
        ScriptedProcess first = launcher.processes.get(0);
        await().atMost(5, TimeUnit.SECONDS).until(() -> !first.killCalls.isEmpty());
        await().atMost(5, TimeUnit.SECONDS).until(() -> launcher.runIds.size() >= 2);
        theLoop.markStopping();
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
        assertEquals("宣告后停机超时必须强杀（宽限 = killGraceMs）",
                Collections.singletonList(5000L), first.killCalls);
        assertTrue("强杀后按已宣告评估（意图优先）：21 = 立即重起，退避睡眠记录必须为空",
                sleeps.isEmpty());
        assertTrue("决策必须按已宣告评估（退避 0ms = 页内重启业务动作）", logs().contains("退避=0ms"));
        assertTrue("强杀原因必须写明宣告后停机超时", logs().contains("宣告后停机超时"));
        assertTrue("决策必须按已宣告评估（cause 仍为 PROCESS_EXIT）", logs().contains("RESTART_REQUESTED"));
        assertNotEquals("重起必须换新 runId", launcher.runIds.get(0), launcher.runIds.get(1));
    }

    // ---- 场景：宣告行畸形（与「未宣告」可区分） ----

    @Test
    public void malformedExitDeclarationCountsAsUnclassifiedButIsObservable() throws Exception {
        stopOnNextSleep.set(true);
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        launcher.rounds.add(runId -> new ScriptedProcess("\n" + SOH + "EXIT reason=NO_SUCH code=99 message=x\n",
                exitAnswers(true), 1, 1000L, clock, null, null, null, settleVia(loopRef)));

        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.defaults(), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        assertEquals(143, rc.get(10, TimeUnit.SECONDS).intValue());
        assertTrue("畸形宣告必须可观测（与真正的未宣告区分）", logs().contains("EXIT 宣告行无法解析"));
        assertTrue("决策行必须把宣告记为无法解析", logs().contains("宣告行无法解析"));
        assertTrue("畸形宣告按 UNCLASSIFIED 计失败", logs().contains("退避=1000ms"));
    }

    // ---- 场景：畸形 EXIT 形行也必须开启「宣告后停机超时」计时 ----

    @Test
    public void malformedExitLineStillArmsStopTimeoutAndIsEvaluatedUndeclared() throws Exception {
        // core 写了 EXIT 形行但解析失败后卡死不退：HB 照跳（HUNG 抓不到）、boot 超时已过，
        // 唯一的挂起防线是「宣告后停机超时」——它只认 declaredExitAt 计时，畸形行不开计时
        // 就是永久挂起洞。强杀后无完整宣告可依 → 按未宣告（UNCLASSIFIED）评估
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        // 第一轮：BOOT_OK + 畸形 EXIT（未知 reason）后「卡死不退」
        launcher.rounds.add(runId -> new ScriptedProcess(
                "\n" + SOH + "BOOT_OK runId=" + runId + " jar=/opt/ecat/ecat-core.jar version=4.4.1 bootMs=1\n"
                        + SOH + "EXIT reason=NO_SUCH code=99 message=broken-declaration\n",
                exitAnswers(false), 0, 1000L, clock, null, null, null, settleVia(loopRef)));
        // 第二轮：BOOT_OK 后常驻，markStopping 收尾
        launcher.rounds.add(runId -> new ScriptedProcess(bootOkLine(runId),
                exitAnswers(false), 0, 1000L, clock, new CountDownLatch(1), null, null, settleVia(loopRef)));

        Properties props = new Properties();
        props.setProperty("stopTimeoutMs", "300");
        props.setProperty("hbStaleMs", "999999999");
        props.setProperty("bootOkTimeoutMs", "999999999");
        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.fromProperties(props), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        await().atMost(5, TimeUnit.SECONDS).until(() -> !launcher.processes.isEmpty());
        ScriptedProcess first = launcher.processes.get(0);
        await().atMost(5, TimeUnit.SECONDS).until(() -> !first.killCalls.isEmpty()); // 修前永不强杀，此处超时即红
        await().atMost(5, TimeUnit.SECONDS).until(() -> launcher.runIds.size() >= 2);
        theLoop.markStopping();
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
        assertEquals("畸形宣告卡死同样必须超时强杀（宽限 = killGraceMs）",
                Collections.singletonList(5000L), first.killCalls);
        assertTrue("畸形行必须可观测", logs().contains("EXIT 宣告行无法解析"));
        assertTrue("无法解析的宣告按未宣告评估：UNCLASSIFIED 计失败走退避首档",
                logs().contains("退避=1000ms"));
        assertNotEquals("重起必须换新 runId", launcher.runIds.get(0), launcher.runIds.get(1));
    }

    // ---- 场景：单一时钟系（HB 记录时刻与 loop 判定同用注入钟）----

    @Test
    public void singleHeartbeatThenSilenceIsJudgedHungUnderInjectedClock() throws Exception {
        // CoreChannel 记 HB 到达时刻若自用墙钟、loop 判定用注入钟，两个钟系一混：注入钟落后墙钟时
        // 唯一一条 HB 落在「远未来」，进程永远「新鲜」——心跳停滞判 HUNG 形同虚设
        stopOnNextSleep.set(true); // HUNG 强杀后的退避睡眠即被停机打断：测试在第一轮的退避中结束
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        // 一条 HB 然后永久静默：hbStaleMs=3000（注入钟推进 3 格后必到线）
        launcher.rounds.add(runId -> new ScriptedProcess("\n" + SOH + "HB ts=1\n",
                exitAnswers(false), 0, 1000L, clock, null, null, null, settleVia(loopRef)));

        SupervisorLoop theLoop = newLoop(launcher, configWith(999_999_999L, 3000L), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        await().atMost(5, TimeUnit.SECONDS).until(() ->
                !launcher.processes.isEmpty() && !launcher.processes.get(0).killCalls.isEmpty()); // 修前永不强杀，此处超时即红
        assertEquals(143, rc.get(10, TimeUnit.SECONDS).intValue());
        assertTrue("注入钟下 HB 停滞 3s 必须判 HUNG（而非被墙钟记录顶进远未来）",
                logs().contains("判 HUNG"));
    }

    // ---- 场景：杀不动的 core——hook 不得对已放弃的轮次再做 STOP / 等待 ----

    @Test
    public void hookSkipsStopAndWaitForAbandonedRoundAfterHardKillFailure() throws Exception {
        // loop 两轮强杀杀不动 core → 关通道、标记该轮已放弃、退 1 交壳重拉。JVM 退出触发 hook 时
        // 若对该 core 照发 STOP + 等 110s + kill 10s，全是已被证明无效的动作——白耗 2 分钟预算
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        launcher.rounds.add(runId -> {
            ScriptedProcess process = new ScriptedProcess(bootOkLine(runId),
                    exitAnswers(false), 0, 1000L, clock, null, null, null, settleVia(loopRef));
            process.scriptedKillResult = -1; // 两轮强杀仍存活
            return process;
        });

        SupervisorLoop theLoop = newLoop(launcher, configWith(999_999_999L, 3000L), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);
        assertEquals("前置：杀不动 → supervisor 以 1 退出交壳重拉", 1, rc.get(10, TimeUnit.SECONDS).intValue());

        SupervisorShutdownHook hook = new SupervisorShutdownHook(theLoop, configWith(999_999_999L, 3000L));
        FutureTask<Void> hookDone = new FutureTask<>(() -> {
            hook.run();
            return null;
        });
        Thread hookThread = new Thread(hookDone, "hook-abandoned-test");
        hookThread.setDaemon(true);
        hookThread.start();

        hookDone.get(5, TimeUnit.SECONDS); // 修前：hook 对已放弃 core 照发 STOP 并等待（假进程未定义停机等待 → 炸），此处即红

        ScriptedProcess first = launcher.processes.get(0);
        assertEquals("hook 不得再对已放弃 core 强杀", 1, first.killCalls.size());
        assertEquals("hook 不得再向已放弃 core 写 STOP", 0, first.stdinCapture.size());
        assertTrue("跳过必须记日志交代原因", logs().contains("已被主循环放弃"));
    }


    // ---- 场景：强杀不动（kill 返回 -1）----

    @Test
    public void unkillableCoreExitsOneWithoutReadingExitCode() throws Exception {
        AtomicReference<SupervisorLoop> loopRef = new AtomicReference<>();
        ScriptedLauncher launcher = new ScriptedLauncher();
        launcher.rounds.add(runId -> {
            ScriptedProcess process = new ScriptedProcess(bootOkLine(runId),
                    exitAnswers(false), 0, 1000L, clock, null, null, null, settleVia(loopRef));
            process.scriptedKillResult = -1; // 两轮强杀后仍存活（kill 桩返回 -1）
            return process;
        });

        SupervisorLoop theLoop = newLoop(launcher, configWith(999_999_999L, 3000L), loopRef);
        FutureTask<Integer> rc = runInBackground(theLoop);

        assertEquals("杀不动的 core 无法处置：supervisor 必须以 1 退出交壳重拉", 1,
                rc.get(10, TimeUnit.SECONDS).intValue());
        assertEquals(Collections.singletonList(5000L), launcher.processes.get(0).killCalls);
        assertTrue("必须显式记录「无法处置」而非当作已退出", logs().contains("无法处置"));
        assertFalse("存活进程不得读退出码（真实 Process 会抛 IllegalThreadStateException）",
                logs().contains("退出码="));
    }

    // ---- 场景：起进程失败 ----

    @Test
    public void launchFailuresTripThreeStrikesViaOnLaunchFailure() throws Exception {
        ScriptedLauncher launcher = new ScriptedLauncher();
        launcher.launchFailure = new IOException("core-java.opts 缺失: /opt/ecat/core-java.opts");

        SupervisorLoop theLoop = newLoop(launcher, SupervisorConfig.defaults(), new AtomicReference<>());
        FutureTask<Integer> rc = runInBackground(theLoop);

        assertEquals(0, rc.get(10, TimeUnit.SECONDS).intValue());
        assertEquals("每次启动尝试都记一次 runId", 4, launcher.runIds.size());
        assertEquals(Arrays.asList(1000L, 5000L, 15000L), sleeps);
        assertTrue(logs().contains("无法启动 core 进程"));
        assertTrue(logs().contains("连续失败 4 次"));
    }

    // ---- 场景：每轮规格源解析失败（与起不了进程同罪）----

    @Test
    public void specSourceFailuresTripThreeStrikesWithoutStartingCore() throws Exception {
        // 规格解析失败走与启动失败同一套计数与三振（不静默用旧规格）：此前的循环分支零覆盖，
        // 这里用自写规格源直接抛 ISE——真等退避被睡眠缝替换，全确定性
        ScriptedLauncher launcher = new ScriptedLauncher();
        SupervisorLoop theLoop = new SupervisorLoop(SupervisorConfig.defaults(),
                () -> {
                    throw new IllegalStateException(
                            "core JVM 选项文件不存在: /deploy/core-java.opts（已由 ECAT_CORE_JAVA_OPTS_FILE 指定，须存在）");
                },
                launcher, clock::get, sleeps::add, null);
        FutureTask<Integer> rc = runInBackground(theLoop);

        assertEquals("三振退 0 等人工（退 1 会被壳无限重拉）", 0, rc.get(10, TimeUnit.SECONDS).intValue());
        assertEquals("解析失败绝不真起 core", 0, launcher.runIds.size());
        assertEquals("退避序列必须是退避表原值 1s/5s/15s",
                Arrays.asList(1000L, 5000L, 15000L), sleeps);
        assertTrue(logs().contains("本轮启动规格解析失败"));
        assertTrue(logs().contains("连续失败 4 次"));
        assertTrue(logs().contains("CORE_FAILED"));
    }

    // ---- 假件与脚手架 ----

    /** 假启动器：按轮次供给脚本化进程，记录每次启动尝试的 runId；launchFailure 非 null 则启动必败。 */
    private final class ScriptedLauncher implements SupervisorLoop.ProcessLauncher {
        final List<String> runIds = new ArrayList<>();
        final List<ScriptedProcess> processes = new ArrayList<>();
        final Deque<Function<String, ScriptedProcess>> rounds = new ArrayDeque<>();
        IOException launchFailure;

        @Override
        public CoreProcess start(CoreLaunchSpec spec, String runId) throws IOException {
            runIds.add(runId);
            if (launchFailure != null) {
                throw launchFailure;
            }
            ScriptedProcess process = rounds.removeFirst().apply(runId);
            processes.add(process);
            return process;
        }
    }

    /**
     * 脚本化 core 进程：waitFor 分两个模式——loop 的轮询（timeout = {@link SupervisorLoop#POLL_INTERVAL_MS}）
     * 与停机 hook 的等待（timeout ≠ 轮询节拍）。轮询模式先等泵排空脚本（确定性），再推进时钟、按脚本
     * 回答是否退出；parkOnPoll 非 null 则停在闩上直到被中断（模拟常驻 core + STOP 优先路径）。
     *
     * <p>存活语义与真实 Process 对齐：轮询答「已退出」或被 kill 才转 dead；dead 前读 {@link #exitValue()}
     * 抛 {@link IllegalThreadStateException}——loop 若在杀不动的存活进程上读退出码，测试当场炸出来。
     */
    private static final class ScriptedProcess extends CoreProcess {
        private final InputStream stdout;
        private final RecordingStream stdinCapture = new RecordingStream();
        private final AtomicLong clock;
        private final long advancePerPollMs;
        /** 非 0 时每次轮询真实停顿该毫秒数（管道喂线场景：给泵留出消费新到 HB 的真实时间）。 */
        private final long pollPaceMs;
        private final Deque<Boolean> pollExitAnswers;
        private final int exitCode;
        private final CountDownLatch parkOnPoll;
        private final Boolean hookWaitForResult;
        private final AtomicBoolean enteredPoll;
        private final Runnable settleAction;
        private final List<Long> killCalls = new ArrayList<>();
        private final AtomicInteger polls = new AtomicInteger();
        /** 非 null 时 kill 返回该值且进程保持存活（模拟两轮强杀仍杀不动的 core）。 */
        Integer scriptedKillResult;
        private volatile boolean alive = true;
        /** 答案队列耗尽后重复的最后一项（[false] = 常驻进程每次轮询都未退出）。 */
        private boolean lastPollAnswer = false;

        ScriptedProcess(String protocolScript, Deque<Boolean> pollExitAnswers, int exitCode,
                long advancePerPollMs, AtomicLong clock, CountDownLatch parkOnPoll,
                Boolean hookWaitForResult, AtomicBoolean enteredPoll, Runnable settleAction) {
            this(new ByteArrayInputStream(protocolScript.getBytes(StandardCharsets.UTF_8)),
                    pollExitAnswers, exitCode, advancePerPollMs, 0L, clock, parkOnPoll,
                    hookWaitForResult, enteredPoll, settleAction);
        }

        /** 管道喂线变体：stdout 由测试线程逐步写入（泵阻塞在读上等新行），HB 到达有真实时间分布。 */
        ScriptedProcess(InputStream stdoutSource, Deque<Boolean> pollExitAnswers, int exitCode,
                long advancePerPollMs, long pollPaceMs, AtomicLong clock, CountDownLatch parkOnPoll,
                Boolean hookWaitForResult, AtomicBoolean enteredPoll, Runnable settleAction) {
            super(deadProcess());
            this.stdout = stdoutSource;
            this.pollExitAnswers = pollExitAnswers;
            this.exitCode = exitCode;
            this.advancePerPollMs = advancePerPollMs;
            this.pollPaceMs = pollPaceMs;
            this.clock = clock;
            this.parkOnPoll = parkOnPoll;
            this.hookWaitForResult = hookWaitForResult;
            this.enteredPoll = enteredPoll;
            this.settleAction = settleAction;
        }

        void setAlive(boolean value) {
            this.alive = value;
        }

        @Override
        public InputStream stdout() {
            return stdout;
        }

        @Override
        public OutputStream stdin() {
            return stdinCapture;
        }

        @Override
        public boolean isAlive() {
            return alive;
        }

        @Override
        public boolean waitFor(long timeoutMillis) throws InterruptedException {
            if (timeoutMillis == SupervisorLoop.POLL_INTERVAL_MS) {
                polls.incrementAndGet();
                if (enteredPoll != null) {
                    enteredPoll.set(true);
                }
                if (settleAction != null) {
                    settleAction.run();
                }
                if (pollPaceMs > 0) {
                    try {
                        Thread.sleep(pollPaceMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt(); // markStopping 的中断：置回标记，下一轮 stopping 检查收场
                    }
                }
                if (parkOnPoll != null) {
                    parkOnPoll.await(); // 只会被 markStopping 的中断打破
                    throw new IllegalStateException("轮询闩只能被中断打破，不应自然放行");
                }
                clock.addAndGet(advancePerPollMs);
                Boolean answer = pollExitAnswers.isEmpty() ? Boolean.valueOf(lastPollAnswer) : pollExitAnswers.removeFirst();
                lastPollAnswer = answer.booleanValue();
                if (answer.booleanValue()) {
                    alive = false; // 轮询答「已退出」= 进程终了，与真实 isAlive 语义对齐
                }
                return answer.booleanValue();
            }
            if (hookWaitForResult == null) {
                throw new IllegalStateException("本脚本未定义停机等待行为（timeout=" + timeoutMillis + "ms）");
            }
            return hookWaitForResult;
        }

        @Override
        public int exitValue() {
            if (alive) {
                throw new IllegalThreadStateException("进程仍存活，无退出码可读（与 java.lang.Process 同规）");
            }
            return exitCode;
        }

        @Override
        public int kill(long killGraceMs) {
            killCalls.add(killGraceMs);
            if (scriptedKillResult != null) {
                return scriptedKillResult; // 杀不动：进程保持存活
            }
            alive = false;
            return exitCode;
        }

        /** java.lang.Process 假壳：CoreProcess 只存引用，访问器被子类覆写，不会触达。
         * 只覆写 Java 8 的六个抽象方法；waitFor(long,TimeUnit) / destroyForcibly 的具体实现永不触达。 */
        private static Process deadProcess() {
            return new Process() {
                @Override public OutputStream getOutputStream() { throw new UnsupportedOperationException(); }
                @Override public InputStream getInputStream() { throw new UnsupportedOperationException(); }
                @Override public InputStream getErrorStream() { throw new UnsupportedOperationException(); }
                @Override public int waitFor() { throw new UnsupportedOperationException(); }
                @Override public int exitValue() { throw new UnsupportedOperationException(); }
                @Override public void destroy() { throw new UnsupportedOperationException(); }
            };
        }
    }

    private SupervisorLoop newLoop(ScriptedLauncher launcher, SupervisorConfig config,
            AtomicReference<SupervisorLoop> loopRef) {
        SupervisorLoop created = new SupervisorLoop(config, testSpec(), launcher, clock::get, ms -> {
            sleeps.add(ms);
            if (stopOnNextSleep.get() && loop != null) {
                loop.markStopping();
                throw new InterruptedException("退避睡眠被停机打断");
            }
        });
        this.loop = created;
        loopRef.set(created);
        return created;
    }

    /** 泵确定性判据：通道已建且泵线程已死亡 = stdout 脚本全部消费并处理完（EOF 退出在处理之后）。 */
    private static Runnable settleVia(AtomicReference<SupervisorLoop> loopRef) {
        return () -> await().atMost(2, TimeUnit.SECONDS).until(() -> {
            CoreChannel channel = loopRef.get().currentChannel();
            return channel != null && !channel.pumpAlive();
        });
    }

    private FutureTask<Integer> runInBackground(SupervisorLoop theLoop) {
        FutureTask<Integer> task = new FutureTask<>(theLoop::run);
        Thread runner = new Thread(task, "supervisor-loop-test");
        runner.setDaemon(true);
        runner.start();
        return task;
    }

    /** 单项答案耗尽即视为重复答案的队列（[true] = 每次轮询都已退出；[false] = 常驻）。 */
    private static Deque<Boolean> exitAnswers(boolean exited) {
        return new ArrayDeque<>(Collections.singletonList(exited));
    }

    /** 前 falseCount 次轮询「未退出」，随后一次「已退出」并保持——模拟跑了一段时间后退出的 core。 */
    private static Deque<Boolean> pollThenExit(int falseCount) {
        ArrayDeque<Boolean> answers = new ArrayDeque<>();
        for (int i = 0; i < falseCount; i++) {
            answers.add(Boolean.FALSE);
        }
        answers.add(Boolean.TRUE);
        return answers;
    }

    /** 记录 stdin 写入与关闭的捕获流：close 是 hook 收尾（finish）的可观测证据。 */
    private static final class RecordingStream extends ByteArrayOutputStream {
        volatile boolean closed;

        @Override
        public void close() {
            closed = true;
        }
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int index = 0;
        while ((index = haystack.indexOf(needle, index)) >= 0) {
            count++;
            index += needle.length();
        }
        return count;
    }

    private static CoreLaunchSpec testSpec() {
        return CoreLaunchSpec.of("/bin/sh", "loop-test.jar", Collections.<String>emptyList(),
                Collections.<String>emptyList());
    }

    private static SupervisorConfig configWith(long bootOkTimeoutMs, long hbStaleMs) {
        Properties props = new Properties();
        props.setProperty("bootOkTimeoutMs", Long.toString(bootOkTimeoutMs));
        props.setProperty("hbStaleMs", Long.toString(hbStaleMs));
        return SupervisorConfig.fromProperties(props);
    }

    private static String bootOkLine(String runId) {
        return "\n" + SOH + "BOOT_OK runId=" + runId + " jar=/opt/ecat/ecat-core.jar version=4.4.1 bootMs=800\n";
    }

    private static String exitLine(ExitReason reason, String message) {
        return "\n" + SOH + "EXIT reason=" + reason.name() + " code=" + reason.code()
                + " message=" + message + "\n";
    }

    private String logs() throws UnsupportedEncodingException {
        return logCapture.toString(StandardCharsets.UTF_8.name());
    }
}
