package com.ecat.core.Supervisor;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.Assume;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.Test;

import com.ecat.core.Supervisor.Protocol.ControlLine;
import com.ecat.core.Supervisor.Protocol.ExitReason;

/**
 * supervisor 状态机 × 真 JVM 子进程集成测试（真进程 + 真管道，{@link CoreStub} 桩 jar）。
 * 与 {@link SupervisorLoopTest} 互补：那里的脚本化假进程覆盖全部分支时序，这里锁的是只有
 * 真 JVM 才暴露的形态——真实 JVM 启动节奏下的判定窗、真管道上的 EOF 自退、宣告后 hook 卡死
 * 被「宣告后停机超时」抓到、强杀对真进程的两段式生效、噪声流下的排空与 stderr 直通。
 *
 * <p>确定性纪律（无一处 Thread.sleep 做同步）：所有等待用 Awaitility 有界等待真实发生的事件
 * （通道状态、启动器调用数、退避序列、进程死亡）；「停令先于下一轮拉起」的先后靠闩锁定序
 * （D3 第二次退避入口）；稳定窗靠注入时钟在「退出被检测的那一刻」
 * 前移（waitFor 包装器在返回 true 前跳钟，决策读到的 uptime 必然已跨窗，与看门狗零竞态）。
 * 时间敏感性靠阈值设计消化：boot=50/200 让 BOOT_OK 先于 1s 轮询栅格被泵捕获；
 * crash:300 崩在首个栅格之前（BOOT_OK 之前），crash:1500/2000 崩在第一、二栅格之间
 * （loop 先处理 BOOT_OK 再见到退出）。
 *
 * <p>配置用极小阈值（hbStale=400 / bootOk=800 / stop=1500 / killGrace=300 / 退避 50,80,120 /
 * 三振 3），stableUptimeMs 保持生产默认 10 分钟——稳定窗跨跃证明「注入时钟前移即跨」，
 * 不依赖缩短阈值；fromProperties 走生产配置解析路径。
 */
public class SupervisorSubprocessTest {

    private static final long STABLE_UPTIME_DEFAULT_MS = 600_000L;

    /** 桩 jar 落 target/（构建产物目录，不入 git）。 */
    private static File stubJar;

    private final ByteArrayOutputStream logCapture = new ByteArrayOutputStream();
    /** D7 计数经 SupervisorLog.forward 转发的桩普通行（噪声行以 NOISE 开头）。 */
    private final AtomicInteger noiseForwarded = new AtomicInteger();
    /** 全部真实桩进程（含已死）：@After 兜底强杀，保证零残留。 */
    private final List<CoreProcess> liveProcesses = new ArrayList<>();
    private final List<Long> sleeps = Collections.synchronizedList(new ArrayList<Long>());
    /** 注入时钟 = 真实墙钟 + offset；D3 在「退出被检测」一刻前移 offset 跨稳定窗。 */
    private final AtomicLong clockOffset = new AtomicLong(0);

    /**
     * D3 专用缝：武装后第二次退避入口改挂闩锁——测试观察到「两次退避均已记账」后先 markStopping
     * （先置停令再中断），loop 线程从闩锁 await 被中断直达停机路径，第三轮拉起在结构上不可能
     * 先于停令。旧写法让 Awaitility（100ms 轮询栅格）去抢 50ms 真实退避睡眠窗：观察落在窗外的
     * 每一次 loop 都已过 while 停令检查拉起第三轮（runIds 记到 3，发版门实测红）。
     */
    private final CountDownLatch secondBackoffGate = new CountDownLatch(1);

    /** D3 置位才生效的闸：其余用例退避照走真实睡眠（D2 的三档退避序列不受影响）。 */
    private final AtomicBoolean parkAtSecondBackoff = new AtomicBoolean(false);

    private SupervisorConfig config;
    private SupervisorLoop loop;

    // ---- 装配与收尾 ----

    @BeforeClass
    public static void buildStubJar() throws IOException {
        File targetDir = new File("target");
        if (!targetDir.isDirectory() && !targetDir.mkdirs()) {
            throw new IOException("无法创建 target 目录: " + targetDir.getAbsolutePath());
        }
        stubJar = new File(targetDir, "core-stub-supervisor-it.jar");
        String mainClass = CoreStub.class.getName();
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, mainClass);
        try (JarOutputStream jar = new JarOutputStream(new FileOutputStream(stubJar), manifest)) {
            jar.putNextEntry(new JarEntry(mainClass.replace('.', '/') + ".class"));
            jar.write(classBytesOf(mainClass));
            jar.closeEntry();
        }
    }

    /** 从 classpath 读桩类字节（桩自含、无嵌套类，单条目即完整）。 */
    private static byte[] classBytesOf(String binaryName) throws IOException {
        InputStream in = CoreStub.class.getClassLoader()
                .getResourceAsStream(binaryName.replace('.', '/') + ".class");
        if (in == null) {
            throw new IllegalStateException("找不到桩类字节码: " + binaryName);
        }
        ByteArrayOutputStream buffer = new ByteArrayOutputStream(8 * 1024);
        byte[] chunk = new byte[4096];
        try {
            int read;
            while ((read = in.read(chunk)) > 0) {
                buffer.write(chunk, 0, read);
            }
        } finally {
            in.close();
        }
        return buffer.toByteArray();
    }

    @AfterClass
    public static void deleteStubJar() {
        if (stubJar != null && stubJar.isFile() && !stubJar.delete()) {
            stubJar.deleteOnExit();
        }
    }

    @Before
    public void setUp() throws UnsupportedEncodingException {
        Properties props = new Properties();
        props.setProperty("hbStaleMs", "400");
        props.setProperty("bootOkTimeoutMs", "800");
        props.setProperty("stopTimeoutMs", "1500");
        props.setProperty("killGraceMs", "300");
        props.setProperty("backoffMs", "50,80,120");
        props.setProperty("maxRestarts", "3");
        props.setProperty("pollIntervalMs", "250");
        // stableUptimeMs 不设键 = 生产默认 10 分钟；D3 用注入时钟前移跨越
        config = SupervisorConfig.fromProperties(props);
        PrintStream base = new PrintStream(logCapture, true, StandardCharsets.UTF_8.name());
        // 计数包装必须显式 UTF-8：同一字节流上只应有一个编码器——base 已按 UTF-8 落字节，
        // 包装层再用平台默认字符集（Windows=GBK）重编码会把中文写成 U+FFFD，读回必错
        PrintStream counting = new PrintStream(base, false, StandardCharsets.UTF_8.name()) {
            @Override
            public void println(String line) {
                if (line != null && line.startsWith("NOISE ")) {
                    noiseForwarded.incrementAndGet();
                }
                super.println(line);
            }
        };
        SupervisorLog.setOutput(counting);
    }

    @After
    public void cleanupStubProcesses() {
        if (loop != null) {
            // 先冻结 loop（不再起下一轮）并等它退出，再清进程——否则清完旧进程 loop 又拉起新桩
            loop.markStopping();
            loop.awaitFinishedBounded(5000);
        }
        for (CoreProcess process : liveProcesses) {
            try {
                if (process.isAlive()) {
                    process.kill(300);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        liveProcesses.clear();
        SupervisorLog.setOutput(null);
    }

    // ---- D1：BOOT_OK 之后崩溃 → 退避首档重起 ----

    @Test
    public void d1_crashAfterBootOkRestartsWithNewRunIdAndNoKill() throws Exception {
        StubLauncher launcher = new StubLauncher(
                // crash:1500 让 loop 在 1s 栅格上先处理到 BOOT_OK（进入 RUNNING），再在下一栅格看到崩溃
                new RoundPlan("hb=100", "boot=200", "crash:1500"),
                RoundPlan.normal());
        SupervisorLoop theLoop = newLoop(launcher);
        FutureTask<Integer> rc = startLoop(theLoop);

        await().atMost(10, TimeUnit.SECONDS).until(() -> launcher.runIds.size() == 2);
        finishLoop(theLoop, rc);

        assertEquals(2, launcher.runIds.size());
        assertNotEquals("重起必须换新 runId", launcher.runIds.get(0), launcher.runIds.get(1));
        assertEquals("UNCLASSIFIED 崩溃退避必须落首档", Collections.singletonList(50L), sleeps);
        assertTrue("崩溃是 core 自退，绝不能走强杀", launcher.processes.get(0).killCalls.isEmpty());
        // 协议事件钉产出物：泵解出了 BOOT_OK 与 RUN（带真实 pid），loop 进入过 RUNNING，
        // 决策行按「无宣告 + 实际码 137（halt）」归类
        await().atMost(5, TimeUnit.SECONDS).until(() ->
                logs().contains("core BOOT_OK（runId=" + launcher.runIds.get(0) + "），进入 RUNNING"));
        assertTrue(logs().contains("RUN runId=" + launcher.runIds.get(0) + " pid="));
        // 失败数打印于 act() 更新之前，故为动作前的 0；退避=决策的 delayMs
        assertTrue("决策行不符，实际日志:\n" + logs(),
                logs().contains("决策 cause=PROCESS_EXIT 进程退出码=137 宣告=无 失败数=0 动作=RESTART_AFTER 退避=50ms"));
    }

    // ---- D2：三振停机 ----

    @Test
    public void d2_consecutiveCrashesTripCoreFailedAfterFullBackoffLadder() throws Exception {
        StubLauncher launcher = new StubLauncher(
                new RoundPlan("hb=100", "boot=3000", "crash:300"),
                new RoundPlan("hb=100", "boot=3000", "crash:300"),
                new RoundPlan("hb=100", "boot=3000", "crash:300"),
                new RoundPlan("hb=100", "boot=3000", "crash:300"));
        SupervisorLoop theLoop = newLoop(launcher);
        FutureTask<Integer> rc = startLoop(theLoop);

        assertEquals("三振后必须打 CORE_FAILED 摘要以 0 退出（壳不重拉）", 0,
                rc.get(30, TimeUnit.SECONDS).intValue());

        assertEquals(4, launcher.runIds.size());
        assertEquals("4 次启动的 runId 必须互不相同", 4, new HashSet<>(launcher.runIds).size());
        assertEquals("退避序列必须逐项等于退避表", Arrays.asList(50L, 80L, 120L), sleeps);
        String logs = logs();
        assertTrue(logs.contains("CORE_FAILED"));
        assertTrue(logs.contains("连续失败 4 次"));
        assertTrue("每轮都在 BOOT_OK 之前崩，不得有任何一轮进入 RUNNING", !logs.contains("进入 RUNNING"));
        for (RecordingCoreProcess process : launcher.processes) {
            assertTrue("自退路径不走强杀: killCalls=" + process.killCalls, process.killCalls.isEmpty());
        }
    }

    // ---- D3：稳定窗清零 → 退避回到首档 ----

    @Test
    public void d3_stableUptimeAcrossWindowResetsBackoffToFirstTier() throws Exception {
        StubLauncher launcher = new StubLauncher(
                new RoundPlan("hb=100", "boot=3000", "crash:300"),
                // 第二轮 BOOT_OK 后跑 2s 再崩；退出被检测那一刻把注入时钟前移跨过稳定窗（生产默认 10 分钟）
                new RoundPlan(crossStableWindowOnExit(), "hb=100", "boot=50", "crash:2000"));
        SupervisorLoop theLoop = newLoop(launcher);
        parkAtSecondBackoff.set(true);
        FutureTask<Integer> rc = startLoop(theLoop);

        // sleep 记账在睡之前（见 newLoop 的测试缝），故 size==2 = loop 已停在第二次退避入口的
        // 闩锁上；此刻收停令，第三轮拉起无从发生
        await().atMost(15, TimeUnit.SECONDS).until(() -> sleeps.size() == 2);
        finishLoop(theLoop, rc);

        assertEquals("退避回到首档 = 稳定窗清零生效（未清零应是 80）",
                Arrays.asList(50L, 50L), sleeps);
        assertEquals(2, launcher.runIds.size());
        assertTrue("稳定轮是自退崩溃，不走强杀", launcher.processes.get(1).killCalls.isEmpty());
        assertEquals("两轮都按首档退避重起", 2, countOccurrences(logs(), "退避=50ms"));
        assertTrue("稳定轮必须真的 BOOT_OK 过", logs().contains(
                "core BOOT_OK（runId=" + launcher.runIds.get(1) + "）"));
    }

    // ---- D4：EOF 自退（不经 Loop，真管道 EOF 路径）----

    @Test
    public void d4_stdinEofMakesStubDeclare25AndSelfExit() throws Exception {
        String runId = UUID.randomUUID().toString();
        CoreProcess process = CoreProcess.start(stubSpec("hb=100", "boot=200"), runId);
        liveProcesses.add(process);
        CoreChannel channel = new CoreChannel(runId, process.stdin(), process.stdout());

        await("桩应先报 RUN 且带真实 pid").atMost(5, TimeUnit.SECONDS).until(
                () -> channel.runLineRunId() != null && channel.runPid() > 0);
        await().atMost(5, TimeUnit.SECONDS).until(() -> runId.equals(channel.bootOkRunId()));

        process.stdin().close();
        await("关闭 stdin（EOF）后桩须在 2s 内写出 25 宣告").atMost(2, TimeUnit.SECONDS)
                .until(() -> channel.declaredExit() != null);
        assertEquals(ExitReason.SHUTDOWN_REQUESTED, channel.declaredExit().getReason());
        assertEquals(25, channel.declaredExit().getCode());

        assertTrue("EOF 自退须在 2s 内完成", process.waitFor(2000));
        assertEquals("退出码 = 宣告码 25", 25, process.exitValue());
        channel.finish();
    }

    // ---- D5：STOP 优先（真 shutdown hook 路径）----

    @Test
    public void d5_stopViaRealShutdownHookStopsCoreWith25AndNeverRestarts() throws Exception {
        StubLauncher launcher = new StubLauncher(RoundPlan.normal());
        SupervisorLoop theLoop = newLoop(launcher);
        FutureTask<Integer> rc = startLoop(theLoop);

        await().atMost(5, TimeUnit.SECONDS).until(() ->
                theLoop.currentChannel() != null && theLoop.currentChannel().bootOkRunId() != null);
        theLoop.markStopping();
        assertEquals("markStopping 后 loop 退出 143", 143, rc.get(10, TimeUnit.SECONDS).intValue());

        new SupervisorShutdownHook(theLoop, config).run();

        assertEquals("STOP 优先：启动器只被调 1 次，绝不重起", 1, launcher.runIds.size());
        assertTrue(sleeps.isEmpty());
        CoreChannel channel = theLoop.currentChannel();
        assertEquals(ExitReason.SHUTDOWN_REQUESTED, channel.declaredExit().getReason());
        assertEquals(25, channel.declaredExit().getCode());
        assertEquals(25, theLoop.currentRound().process.exitValue());
        assertTrue(logs().contains("停机 hook：发送 STOP"));
    }

    // ---- D6：宣告后 hook 卡死 → 停机超时强杀 + 按 21 立即重起 ----

    @Test
    public void d6_declaredExitWithStuckHookIsForceKilledThenRestartsImmediately() throws Exception {
        // poll=250 与 supervisor 侧 pollIntervalMs 同源：declare 模式的 BOOT_OK 可见窗按它推导
        StubLauncher launcher = new StubLauncher(
                new RoundPlan("hb=100", "boot=200", "poll=250", "declare:RESTART_REQUESTED:21:10000"),
                RoundPlan.normal());
        SupervisorLoop theLoop = newLoop(launcher);
        FutureTask<Integer> rc = startLoop(theLoop);

        await().atMost(15, TimeUnit.SECONDS).until(() -> launcher.runIds.size() == 2);
        finishLoop(theLoop, rc);

        assertNotEquals(launcher.runIds.get(0), launcher.runIds.get(1));
        assertEquals("RESTART_REQUESTED 必须立即重起，退避序列为空", Collections.emptyList(), sleeps);
        assertEquals("宣告后停机超时必须走强杀（宽限 = killGraceMs）",
                Collections.singletonList(300L), launcher.processes.get(0).killCalls);
        String logs = logs();
        assertTrue("通道须解出 21 宣告（泵事件行）", logs.contains("EXIT reason=RESTART_REQUESTED code=21"));
        assertTrue(logs.contains("宣告后停机超时强杀"));
        assertTrue("强杀后按已宣告评估（意图优先）", logs.contains("宣告=RESTART_REQUESTED"));
        assertTrue("强杀后仍按 PROCESS_EXIT 评估（宣告先于 supervisor 动手）",
                logs.contains("决策 cause=PROCESS_EXIT"));
        // 进程实际退出码不钉死：destroy 在宽限内生效=143，落到 destroyForcibly=137，两者都只进日志
    }

    // ---- D7：噪声与排空 + stderr 直通 ----

    @Test
    public void d7_noiseLinesAreForwardedAndFinishDrainsPromptly() throws Exception {
        String runId = UUID.randomUUID().toString();
        CoreProcess process = CoreProcess.start(stubSpec("hb=100", "boot=200", "noise:200"), runId);
        liveProcesses.add(process);
        CoreChannel channel = new CoreChannel(runId, process.stdin(), process.stdout());

        await().atMost(5, TimeUnit.SECONDS).until(
                () -> channel.runLineRunId() != null && channel.runPid() > 0);
        assertStderrIsInheritedToTestJvm(channel.runPid());
        await().atMost(5, TimeUnit.SECONDS).until(() -> runId.equals(channel.bootOkRunId()));
        // 400 行 @200 行/s = 桩持续输出 2s（真管道持续排空，非瞬时）
        await("2s 噪声须全部转发到 SupervisorLog 输出").atMost(10, TimeUnit.SECONDS)
                .until(() -> noiseForwarded.get() >= 400);

        assertTrue(channel.send(ControlLine.stop()));
        await().atMost(2, TimeUnit.SECONDS).until(() -> !process.isAlive());

        long finishStartNanos = System.nanoTime();
        channel.finish();
        long finishMs = (System.nanoTime() - finishStartNanos) / 1_000_000L;
        assertTrue("finish() 须及时返回（EOF 已到，泵秒退；实测 " + finishMs + "ms）", finishMs < 2500);
        assertEquals(ExitReason.SHUTDOWN_REQUESTED, channel.declaredExit().getReason());
        assertEquals(25, process.exitValue());
        assertTrue("BOOT_OK 须被通道捕获", runId.equals(channel.bootOkRunId()));
        assertTrue("转发普通行必须 > 0（实测 " + noiseForwarded.get() + " 行）", noiseForwarded.get() > 0);
    }

    /**
     * stderr 直通断言（CoreProcess.start 对 stderr 用 INHERIT）：桩的 fd 2 与本测试 JVM 的 fd 2
     * 指向同一目标 = 直通未被泵接管。经 /proc 核对符号链接目标（管道同 inode 即同pipe）；
     * 非 Linux 无 /proc，无核对手段（平台能力缺失，Assume 收窄，非行为失败）。
     */
    private void assertStderrIsInheritedToTestJvm(long stubPid) throws IOException {
        Assume.assumeTrue("stderr 直通核对依赖 /proc（Linux）",
                Files.isDirectory(Paths.get("/proc/self/fd")));
        String stubTarget = Files.readSymbolicLink(Paths.get("/proc/" + stubPid + "/fd/2")).toString();
        String selfTarget = Files.readSymbolicLink(Paths.get("/proc/self/fd/2")).toString();
        assertEquals("桩 stderr 必须继承测试 JVM 的 fd 2（INHERIT 直通）", selfTarget, stubTarget);
    }

    // ---- D8：心跳停滞 → HUNG 强杀 → 重起 ----

    @Test
    public void d8_heartbeatSilenceTriggersHungKillAndRestart() throws Exception {
        StubLauncher launcher = new StubLauncher(
                new RoundPlan("hb=100", "boot=50", "silence:1000"),
                RoundPlan.normal());
        SupervisorLoop theLoop = newLoop(launcher);
        FutureTask<Integer> rc = startLoop(theLoop);

        await().atMost(15, TimeUnit.SECONDS).until(() -> launcher.runIds.size() == 2);
        finishLoop(theLoop, rc);

        assertEquals(Collections.singletonList(300L), launcher.processes.get(0).killCalls);
        assertEquals("HUNG 计失败，退避首档", Collections.singletonList(50L), sleeps);
        assertNotEquals(launcher.runIds.get(0), launcher.runIds.get(1));
        String logs = logs();
        assertTrue(logs.contains("判 HUNG 强杀"));
        assertTrue(logs.contains("决策 cause=HUNG"));
    }

    // ---- D9：BOOT_TIMEOUT 强杀 ----

    @Test
    public void d9_neverBootTriggersBootTimeoutKillWithBackoff() throws Exception {
        StubLauncher launcher = new StubLauncher(
                new RoundPlan("hb=100", "boot=100", "neverboot"),
                RoundPlan.normal());
        SupervisorLoop theLoop = newLoop(launcher);
        FutureTask<Integer> rc = startLoop(theLoop);

        await().atMost(15, TimeUnit.SECONDS).until(() -> launcher.runIds.size() == 2);
        finishLoop(theLoop, rc);

        assertEquals("启动超时必须强杀", Collections.singletonList(300L),
                launcher.processes.get(0).killCalls);
        assertEquals("BOOT_TIMEOUT 计失败，退避首档", Collections.singletonList(50L), sleeps);
        String logs = logs();
        assertTrue(logs.contains("未收到 BOOT_OK"));
        assertTrue(logs.contains("决策 cause=BOOT_TIMEOUT"));
        assertTrue("neverboot 轮不得有 BOOT_OK 事件", !logs.contains(
                "core BOOT_OK（runId=" + launcher.runIds.get(0) + "）"));
    }

    // ---- D10：ignorestop——STOP 与 EOF 全忽略，只能强杀结束 ----

    @Test
    public void d10_ignoreStopStubSurvivesGracefulStopAndDiesUnderKill() throws Exception {
        String runId = UUID.randomUUID().toString();
        CoreProcess process = CoreProcess.start(stubSpec("hb=100", "boot=200", "ignorestop"), runId);
        liveProcesses.add(process);
        CoreChannel channel = new CoreChannel(runId, process.stdin(), process.stdout());
        await().atMost(5, TimeUnit.SECONDS).until(() -> runId.equals(channel.bootOkRunId()));

        assertTrue(channel.send(ControlLine.stop()));
        process.stdin().close();
        // STOP 与 EOF 双双被忽略：0.6s 观察窗内必须持续存活（优雅路径对它无效）
        await().during(600, TimeUnit.MILLISECONDS).atMost(3, TimeUnit.SECONDS)
                .until(process::isAlive);
        assertTrue("忽略停机的桩不得自行宣告", channel.declaredExit() == null);

        int exitCode = process.kill(300);
        assertTrue("两段式强杀必须结束进程（-1 = 杀不动）", exitCode >= 0);
        await().atMost(2, TimeUnit.SECONDS).until(() -> !process.isAlive());
    }

    // ---- 脚手架 ----

    private SupervisorLoop newLoop(StubLauncher launcher) {
        LongSupplier clock = () -> System.currentTimeMillis() + clockOffset.get();
        loop = new SupervisorLoop(config, stubSpec("hb=100", "boot=200"), launcher, clock, millis -> {
            sleeps.add(millis);
            if (parkAtSecondBackoff.get() && sleeps.size() == 2) {
                secondBackoffGate.await(); // D3：挂到 markStopping 的中断到来为止（见字段注释）
            }
            Thread.sleep(millis); // 真实退避等待（毫秒级），markStopping 的中断照常打断它
        });
        return loop;
    }

    private FutureTask<Integer> startLoop(SupervisorLoop theLoop) {
        FutureTask<Integer> task = new FutureTask<>(theLoop::run);
        Thread runner = new Thread(task, "supervisor-subprocess-loop");
        runner.setDaemon(true);
        runner.start();
        return task;
    }

    /** 收口：停 loop → 等退出 → 真 shutdown hook 停掉当前轮 core（与生产停机同一条路径）。 */
    private void finishLoop(SupervisorLoop theLoop, FutureTask<Integer> rc) throws Exception {
        theLoop.markStopping();
        assertEquals("loop 退出码须为 143（SIGTERM 正常停）", 143, rc.get(15, TimeUnit.SECONDS).intValue());
        new SupervisorShutdownHook(theLoop, config).run();
    }

    /** D3 缝：退出被检测那一刻前移注入时钟——决策读 uptime 时必然已跨稳定窗，与看门狗零竞态。 */
    private Runnable crossStableWindowOnExit() {
        return () -> clockOffset.addAndGet(STABLE_UPTIME_DEFAULT_MS + 60_000L);
    }

    private CoreLaunchSpec stubSpec(String... stubArgs) {
        String javaExecutable = System.getProperty("java.home") + File.separator + "bin" + File.separator
                + (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win") ? "java.exe" : "java");
        return CoreLaunchSpec.of(javaExecutable, stubJar.getAbsolutePath(),
                Collections.<String>emptyList(), Arrays.asList(stubArgs));
    }

    private String logs() {
        return new String(logCapture.toByteArray(), StandardCharsets.UTF_8);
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

    /** 单轮计划：桩参数 + 可选的「退出被检测」动作（D3 跳钟缝）。 */
    private static final class RoundPlan {
        private final String[] stubArgs;
        private final Runnable onExitDetected;

        RoundPlan(String... stubArgs) {
            this(null, stubArgs);
        }

        RoundPlan(Runnable onExitDetected, String... stubArgs) {
            this.stubArgs = stubArgs;
            this.onExitDetected = onExitDetected;
        }

        static RoundPlan normal() {
            return new RoundPlan("hb=100", "boot=200");
        }
    }

    /** 启动器：真 CoreProcess.start 起桩，包一层记录 kill 调用与退出检测动作的代理。 */
    private final class StubLauncher implements SupervisorLoop.ProcessLauncher {
        final List<String> runIds = new ArrayList<>();
        final List<RecordingCoreProcess> processes = new ArrayList<>();
        private final Deque<RoundPlan> plans = new ArrayDeque<>();

        StubLauncher(RoundPlan... rounds) {
            plans.addAll(Arrays.asList(rounds));
        }

        @Override
        public CoreProcess start(CoreLaunchSpec spec, String runId) throws IOException {
            runIds.add(runId);
            RoundPlan plan = plans.isEmpty() ? RoundPlan.normal() : plans.removeFirst();
            CoreProcess real = CoreProcess.start(stubSpec(plan.stubArgs), runId);
            liveProcesses.add(real);
            RecordingCoreProcess wrapped = new RecordingCoreProcess(real, plan.onExitDetected);
            processes.add(wrapped);
            return wrapped;
        }
    }

    /** 记录代理：kill 调用记账 + 首次「waitFor 报已退出」时执行动作（D3 跳钟），其余全部转发真进程。 */
    private static final class RecordingCoreProcess extends CoreProcess {
        private final CoreProcess delegate;
        private final Runnable onExitDetected;
        private final AtomicBoolean exitActionFired = new AtomicBoolean(false);
        private final List<Long> killCalls = new ArrayList<>();

        RecordingCoreProcess(CoreProcess delegate, Runnable onExitDetected) {
            super(deadProcess());
            this.delegate = delegate;
            this.onExitDetected = onExitDetected;
        }

        @Override
        public boolean isAlive() {
            return delegate.isAlive();
        }

        @Override
        public boolean waitFor(long timeoutMs) throws InterruptedException {
            boolean exited = delegate.waitFor(timeoutMs);
            if (exited && onExitDetected != null && exitActionFired.compareAndSet(false, true)) {
                onExitDetected.run();
            }
            return exited;
        }

        @Override
        public int exitValue() {
            return delegate.exitValue();
        }

        @Override
        public int kill(long killGraceMs) throws InterruptedException {
            killCalls.add(killGraceMs);
            return delegate.kill(killGraceMs);
        }

        @Override
        public OutputStream stdin() {
            return delegate.stdin();
        }

        @Override
        public InputStream stdout() {
            return delegate.stdout();
        }

        /** java.lang.Process 假壳：CoreProcess 只存引用，访问器全部被代理覆写，不会触达。 */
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
}
