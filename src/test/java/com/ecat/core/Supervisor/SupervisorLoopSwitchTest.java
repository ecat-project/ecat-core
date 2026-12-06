package com.ecat.core.Supervisor;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ecat.core.Supervisor.Protocol.Message;

/**
 * 切换与回退状态机 × SupervisorLoop（假进程、注入时钟、真指针文件，零 sleep 同步）：
 * SWITCH 决策 → 校验翻转 → 下一轮从指针取新规格（验证轮）→ 三方校验通过收尾 / 失败回退带
 * CONTEXT 行；UPGRADE_ROLLBACK 回退；启动续验两种结局；验证期 boot 超时照常硬杀后回退；
 * requiredAbi 更高验证成功后 run() 返回 75。规格源按生产形态每轮重读指针文件——
 * 「指针翻转后下一轮自动用新 jar」断的是真读盘行为，不是桩内约定。
 */
public class SupervisorLoopSwitchTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path pointerPath;
    private Path v1Jar;
    private Path v2Jar;
    private String savedPointerProperty;
    private final ByteArrayOutputStream logCapture = new ByteArrayOutputStream();
    private final AtomicLong clock = new AtomicLong(1000L);
    private final List<FakeLauncher.Round> rounds = new ArrayList<>();

    private SupervisorConfig config;
    private FakeLauncher launcher;
    private UpgradeSwitch upgradeSwitch;
    private SupervisorLoop loop;

    @Before
    public void setUp() throws IOException {
        pointerPath = new File(folder.getRoot(), "pointer.properties").toPath();
        savedPointerProperty = System.getProperty(SupervisorPointer.PATH_PROPERTY);
        System.setProperty(SupervisorPointer.PATH_PROPERTY, pointerPath.toString());
        v1Jar = tinyJar("v1.jar", "1.0.0", "1");
        v2Jar = tinyJar("v2.jar", "2.0.0", "1");
        config = smallThresholds("");
        upgradeSwitch = new UpgradeSwitch(config, seam -> {
            throw new AssertionError("本测试场景不应命中崩溃缝: " + seam);
        });
        SupervisorLog.setOutput(new PrintStream(logCapture, true, StandardCharsets.UTF_8.name()));
    }

    @After
    public void tearDown() {
        if (loop != null) {
            loop.markStopping();
            loop.awaitFinishedBounded(3000);
        }
        SupervisorLog.setOutput(null);
        if (savedPointerProperty == null) {
            System.clearProperty(SupervisorPointer.PATH_PROPERTY);
        } else {
            System.setProperty(SupervisorPointer.PATH_PROPERTY, savedPointerProperty);
        }
    }

    /** 三方校验要开 JarFile 读 manifest：目标必须是真 jar（内容随意，manifest 必真）。 */
    private Path tinyJar(String name, String implVersion, String abi) throws IOException {
        Path jar = new File(folder.getRoot(), name).toPath();
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.IMPLEMENTATION_VERSION, implVersion);
        manifest.getMainAttributes().put(new java.util.jar.Attributes.Name("Ecat-Supervisor-Abi"), abi);
        java.io.FileOutputStream out = new java.io.FileOutputStream(jar.toFile());
        java.util.jar.JarOutputStream jarOut = new java.util.jar.JarOutputStream(out, manifest);
        jarOut.close();
        return jar;
    }

    private SupervisorConfig smallThresholds(String haltAt) {
        return thresholds(60000L, haltAt);
    }

    /** bootOkTimeoutMs 可调：超时命中场景用 5000（虚拟钟 3 次轮询到点），其余用 60000——
     * 泵解析 BOOT_OK 的早晚只可能延迟成功、不可能把成功翻成超时（确定性单向闸）。 */
    private SupervisorConfig thresholds(long bootOkTimeoutMs, String haltAt) {
        java.util.Properties props = new java.util.Properties();
        props.setProperty("hbStaleMs", "600000");
        props.setProperty("bootOkTimeoutMs", Long.toString(bootOkTimeoutMs));
        props.setProperty("stopTimeoutMs", "30000");
        props.setProperty("killGraceMs", "100");
        props.setProperty("backoffMs", "10,20,30");
        props.setProperty("maxRestarts", "3");
        if (!haltAt.isEmpty()) {
            props.setProperty("haltAt", haltAt);
        }
        return SupervisorConfig.fromProperties(props);
    }

    private void seedPointer(String current, String version) throws IOException {
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        pointer.setCurrent(current);
        pointer.setCurrentVersion(version);
        pointer.store();
    }

    private Message.Switch switchRequest(String targetJar, String version, String planId, int requiredAbi)
            throws IOException {
        return new Message.Switch(new File(targetJar).toPath().toRealPath().toString(),
                UpgradeSwitch.sha256Hex(new File(targetJar).toPath()), version, planId, requiredAbi);
    }

    /** 生产同款规格源：每轮重读指针 current。 */
    private SupervisorLoop.LaunchSpecSource pointerSpecSource() {
        return () -> CoreLaunchSpec.of("java", SupervisorPointer.load(pointerPath).getCurrent(),
                Collections.<String>emptyList(), Collections.<String>emptyList());
    }

    /** 第 2 轮规格门：把「翻转落盘」与「下一轮起核」之间的时窗交给测试（确定性，禁猜时序）。 */
    private final CountDownLatch secondRoundGate = new CountDownLatch(1);
    private final AtomicInteger specCalls = new AtomicInteger();

    private SupervisorLoop.LaunchSpecSource gatedSpecSource() {
        return () -> {
            if (specCalls.incrementAndGet() == 2) {
                try {
                    secondRoundGate.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException("测试规格门等待被打断", e);
                }
            }
            return CoreLaunchSpec.of("java", SupervisorPointer.load(pointerPath).getCurrent(),
                    Collections.<String>emptyList(), Collections.<String>emptyList());
        };
    }

    private SupervisorLoop newLoop() {
        return newLoop(pointerSpecSource());
    }

    /** 恢复型注入用：第一次退避等待时执行的恢复动作（null = 无）。 */
    private volatile Runnable permsRestorer;

    private SupervisorLoop newLoop(SupervisorLoop.LaunchSpecSource specSource) {
        return newLoop(specSource, millis -> clock.addAndGet(millis));
    }

    private SupervisorLoop newLoop(SupervisorLoop.LaunchSpecSource specSource,
            SupervisorLoop.Sleeper sleeper) {
        launcher = new FakeLauncher(rounds, clock);
        loop = new SupervisorLoop(config, specSource, launcher, clock::get, sleeper, upgradeSwitch);
        return loop;
    }

    /** 后台跑 loop（常驻轮场景），返回退出码任务。 */
    private FutureTask<Integer> startLoop() {
        FutureTask<Integer> task = new FutureTask<>(loop::run);
        Thread runner = new Thread(task, "switch-test-loop");
        runner.setDaemon(true);
        runner.start();
        return task;
    }

    private int runLoopToShutdown() throws Exception {
        FutureTask<Integer> task = startLoop();
        return task.get(30, TimeUnit.SECONDS);
    }

    /** 等到指针文件呈现期望的 current（泵/落盘时序的确定性等待，禁 sleep）。 */
    private void awaitPointerCurrent(String expectedCurrent) {
        await().atMost(5, TimeUnit.SECONDS).until(() -> {
            try {
                return expectedCurrent.equals(SupervisorPointer.load(pointerPath).getCurrent());
            } catch (IllegalStateException e) {
                return false;
            }
        });
    }

    private String stdinOf(int roundIndex) {
        return launcher.processes.get(roundIndex).stdinCapture();
    }

    // ---- 成功全链：翻转 → 验证轮新规格 → BOOT_OK 三方过 → 清状态 → 继续监管 ----

    @Test
    public void switchRequestFlipsPointerVerifiesAndContinuesSupervising() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-1", 1)));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v2Jar.toRealPath().toString(), "2.0.0"));

        newLoop();
        FutureTask<Integer> task = startLoop();

        await("验证成功后 switchState 必须清空、计划档案留存").atMost(5, TimeUnit.SECONDS).until(() -> {
            SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
            return v2Jar.toRealPath().toString().equals(pointer.getCurrent())
                    && v1Jar.toString().equals(pointer.getPrevious())
                    && !pointer.isVerifying()
                    && "plan-1".equals(pointer.getSwitchPlanId());
        });
        await("验证轮必须用新规格（从翻转后的指针取）").atMost(5, TimeUnit.SECONDS)
                .until(() -> launcher.startedSpecs.size() == 2);

        loop.markStopping();
        assertEquals("验证成功后停机 = 正常停 143（loop 没有因切换退出）", 143,
                task.get(10, TimeUnit.SECONDS).intValue());
        assertEquals("验证成功后必须继续监管已在跑的新核（绝不重起第 3 轮）", 2, launcher.startedSpecs.size());
        assertEquals("第 1 轮规格 = 翻转前 current", v1Jar.toString(), launcher.startedSpecs.get(0));
        assertEquals("验证轮规格 = 翻转后 current", v2Jar.toRealPath().toString(),
                launcher.startedSpecs.get(1));
        String logs = logs();
        assertTrue(logs.contains("切换校验通过"));
        assertTrue(logs.contains("切换：指针已翻转"));
        assertTrue(logs.contains("切换验证成功"));
        assertTrue("继续监管路径不得出现让位日志", !logs.contains("交壳重拉"));
    }

    // ---- BOOT_OK 三方不过（jar 是旧核的）→ 硬杀 + 回退 + 下一轮 CONTEXT 行 ----

    @Test
    public void mismatchedBootOkIsKilledAndRollsBackWithContextLine() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-2", 1)));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v1Jar.toString(), "2.0.0")); // 冒名：BOOT_OK 还是旧 jar
        rounds.add(FakeLauncher.Round.shutdown());
        newLoop();

        assertEquals("回退后旧核宣告停机，loop 正常收场", 0, runLoopToShutdown());
        awaitPointerCurrent(v1Jar.toString());
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertNull("回退后 previous 必须清空", pointer.getPrevious());
        // 回退轮（shutdown 桩）没有 BOOT_OK：翻回形态的档案保留，等告知对象 BOOT_OK 才清
        assertTrue("BOOT_OK 前档案保留（翻回形态）", pointer.isVerifying());
        assertEquals("plan-2", pointer.getSwitchPlanId());
        assertEquals("回退轮（第 3 轮）必须从旧 jar 起", v1Jar.toString(), launcher.startedSpecs.get(2));
        assertTrue("CONTEXT 行必须写入旧核 stdin:\n" + stdinOf(2),
                stdinOf(2).contains("CONTEXT lastSwitch=FAILED planId=plan-2"));
        String logs = logs();
        assertTrue(logs.contains("切换验证失败"));
        assertTrue(logs.contains("已向核 stdin 写入启动上下文"));
    }

    // ---- 验证期新核不 BOOT_OK → boot 超时硬杀 → 回退 ----

    @Test
    public void bootTimeoutDuringVerificationKillsAndRollsBack() throws Exception {
        config = thresholds(5000L, "");
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-3", 1)));
        rounds.add(FakeLauncher.Round.neverBoot());
        rounds.add(FakeLauncher.Round.shutdown());
        newLoop();

        assertEquals(0, runLoopToShutdown());
        assertEquals("超时轮必须被硬杀（宽限 = killGraceMs）", Collections.singletonList(100L),
                launcher.processes.get(1).killCalls());
        awaitPointerCurrent(v1Jar.toString());
        assertTrue(stdinOf(2).contains("planId=plan-3"));
        assertTrue(logs().contains("新核在验证期间终止（BOOT_TIMEOUT）"));
    }

    // ---- UPGRADE_ROLLBACK 宣告 → 回退 + CONTEXT ----

    @Test
    public void upgradeRollbackDeclarationFlipsBackWithContext() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        upgradeSwitch.prepare(switchRequest(v2Jar.toString(), "2.0.0", "plan-4", 1));
        rounds.add(FakeLauncher.Round.declaringExit("UPGRADE_ROLLBACK", 23));
        rounds.add(FakeLauncher.Round.shutdown());
        newLoop();

        assertEquals(0, runLoopToShutdown());
        awaitPointerCurrent(v1Jar.toString());
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertNull(pointer.getPrevious());
        assertTrue("回退宣告路径同样写翻回形态（档案等 BOOT_OK 清）", pointer.isVerifying());
        assertEquals("plan-4", pointer.getSwitchPlanId());
        assertEquals("回退轮从旧核起", v1Jar.toString(), launcher.startedSpecs.get(1));
        assertTrue(stdinOf(1).contains("CONTEXT lastSwitch=FAILED planId=plan-4"));
        assertTrue(logs().contains("新核自判不可用（UPGRADE_ROLLBACK），执行回退"));
    }

    // ---- 验证成功后新核宣告 ROLLBACK → 用留存的 planId 回退 + CONTEXT ----

    @Test
    public void rollbackAfterSuccessfulSwitchUsesRetainedPlanIdAndContext() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-rb", 1)));
        // BOOT_OK（验证成功）后留 3 拍再宣告 23：升级已完成、计划档案留存，事后自判不可用
        rounds.add(FakeLauncher.Round.bootOkThenExitAfterPolls(
                v2Jar.toRealPath().toString(), "2.0.0", "UPGRADE_ROLLBACK", 23, 3));
        rounds.add(FakeLauncher.Round.shutdown());
        newLoop();

        assertEquals(0, runLoopToShutdown());
        awaitPointerCurrent(v1Jar.toString());
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertNull(pointer.getPrevious());
        assertTrue("回退轮（shutdown 桩）无 BOOT_OK：翻回形态档案保留", pointer.isVerifying());
        assertEquals("plan-rb", pointer.getSwitchPlanId());
        assertEquals("回退轮从旧核起", v1Jar.toString(), launcher.startedSpecs.get(2));
        assertTrue("CONTEXT 必须带留存 planId:\n" + stdinOf(2),
                stdinOf(2).contains("CONTEXT lastSwitch=FAILED planId=plan-rb"));
        String logs = logs();
        assertTrue(logs.contains("切换验证成功"));
        assertTrue(logs.contains("新核自判不可用（UPGRADE_ROLLBACK），执行回退"));
    }

    // ---- SWITCH 校验拒绝（sha 不符）→ 指针不动，重起当前核 + CONTEXT ----

    @Test
    public void rejectedSwitchRestartsCurrentCoreWithContextLine() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        // 拒绝路径的载荷必须是「合法编码、错误取值」：sha256 线格式校验 64 位小写 hex，
        // 畸形编码在泵层就被丢弃（那是另一条路径，单测 UpgradeSwitchTest 已覆盖校验拒绝）
        Message.Switch badSha = new Message.Switch(v2Jar.toRealPath().toString(),
                "000000000000000000000000000000000000000000000000000000000000dead", "2.0.0", "plan-9", 1);
        rounds.add(FakeLauncher.Round.declaringSwitch(badSha));
        rounds.add(FakeLauncher.Round.shutdown());
        newLoop();

        assertEquals(0, runLoopToShutdown());
        assertEquals("指针未动：current 保持旧核", v1Jar.toString(), launcher.startedSpecs.get(0));
        assertEquals(v1Jar.toString(), launcher.startedSpecs.get(1));
        assertTrue(stdinOf(1).contains("CONTEXT lastSwitch=FAILED planId=plan-9"));
        assertTrue(logs().contains("切换未执行（校验拒绝）"));
    }

    // ---- 启动续验两种结局 ----

    @Test
    public void startupResumeVerificationSucceedsAndClearsKeys() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        upgradeSwitch.prepare(switchRequest(v2Jar.toString(), "2.0.0", "plan-5", 1));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v2Jar.toRealPath().toString(), "2.0.0"));

        newLoop();
        // 续验上下文必须先于 loop 启动装配（生产 = SupervisorMain 装配期注入，同一时序）；
        // 自实现制品 = 目标 jar（版本 2.0.0 一致）→ 正常验证轮
        loop.presetVerification(upgradeSwitch.resumeDecision(v2Jar).plan);
        FutureTask<Integer> task = startLoop();

        await().atMost(5, TimeUnit.SECONDS).until(() -> !SupervisorPointer.load(pointerPath).isVerifying());
        loop.markStopping();
        assertEquals(143, task.get(10, TimeUnit.SECONDS).intValue());
        assertEquals("续验成功不重起", 1, launcher.startedSpecs.size());
        assertTrue(logs().contains("启动续验"));
        assertTrue(logs().contains("切换验证成功"));
    }

    @Test
    public void startupResumeVerificationFailureRollsBack() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        upgradeSwitch.prepare(switchRequest(v2Jar.toString(), "2.0.0", "plan-6", 1));
        rounds.add(FakeLauncher.Round.neverBoot());
        rounds.add(FakeLauncher.Round.shutdown());
        newLoop();
        loop.presetVerification(upgradeSwitch.resumeDecision(v2Jar).plan);
        assertEquals(0, runLoopToShutdown());
        awaitPointerCurrent(v1Jar.toString());
        assertEquals("续验失败回退后从旧核起", v1Jar.toString(), launcher.startedSpecs.get(1));
        assertTrue(stdinOf(1).contains("planId=plan-6"));
    }

    // ---- requiredAbi 更高 → 验证成功后 run() 返回 75 ----

    @Test
    public void verifySuccessWithHigherAbiExits75() throws Exception {
        Path v2Abi2 = tinyJar("v2-abi2.jar", "2.0.0", "2"); // manifest 自报 ABI 2，SWITCH 也要求 2
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Abi2.toString(), "2.0.0", "plan-8", 2)));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v2Abi2.toRealPath().toString(), "2.0.0"));

        newLoop();
        FutureTask<Integer> task = startLoop();
        assertEquals("让位路径必须以 75 退出", 75, task.get(15, TimeUnit.SECONDS).intValue());
        assertFalse("让位前 switch 状态必须已清空", SupervisorPointer.load(pointerPath).isVerifying());
        assertEquals("让位退出不再起新轮", 2, launcher.startedSpecs.size());
        assertTrue(logs().contains("退出 75 交壳重拉"));
    }

    // ---- VERIFYING 期间起核前复核目标 sha256（同版本异内容替换必被抓住） ----

    @Test
    public void tamperedTargetJarIsRejectedBeforeLaunchAndRollsBack() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-c5", 1)));
        rounds.add(FakeLauncher.Round.shutdown()); // 回退轮：从旧核起、宣告停机收场
        newLoop(gatedSpecSource());
        FutureTask<Integer> task = startLoop();

        // 翻转已落盘；第 2 轮被规格门拦住 = 处于「校验已过、目标未起」的攻击窗
        await("指针翻转已落盘").atMost(5, TimeUnit.SECONDS)
                .until(() -> SupervisorPointer.load(pointerPath).isVerifying());
        Files.write(v2Jar, "TAMPERED same version different bytes".getBytes(StandardCharsets.UTF_8));
        secondRoundGate.countDown();

        assertEquals(0, task.get(30, TimeUnit.SECONDS).intValue());
        awaitPointerCurrent(v1Jar.toString());
        assertEquals("验证轮不得起被篡改的目标，回退轮从旧核起", v1Jar.toString(),
                launcher.startedSpecs.get(1));
        assertTrue("回退告知必须写给旧核:\n" + stdinOf(1),
                stdinOf(1).contains("CONTEXT lastSwitch=FAILED planId=plan-c5"));
        assertTrue(logs().contains("完整性复核失败"));
    }

    // ---- 回退落盘失败 → 重试三次后退 0 等人工，绝不在坏目标上静默重起 ----

    @Test
    public void rollbackStoreFailureRetriesThenExitsZeroForHuman() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-c3", 1)));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v1Jar.toString(), "2.0.0")); // 冒名 BOOT_OK → 验证失败回退
        newLoop(gatedSpecSource());
        FutureTask<Integer> task = startLoop();

        await("指针翻转已落盘").atMost(5, TimeUnit.SECONDS)
                .until(() -> SupervisorPointer.load(pointerPath).isVerifying());
        // 注入缝：指针目录去写权限——读照常、回退写必败（Linux 非 root 下确定性）
        java.io.File root = folder.getRoot();
        Set<PosixFilePermission> originalPerms = Files.getPosixFilePermissions(root.toPath());
        try {
            Files.setPosixFilePermissions(root.toPath(),
                    EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
            secondRoundGate.countDown();

            // 连续落盘失败：1s/5s/15s 三次重试全败 → 退 0 等人工（退 1 会被壳无限重拉，
            // 坏核挂死时每轮 ≥180s 永远触发不了启动限流）
            assertEquals("重试三次仍失败必须退 0 等人工", 0, task.get(30, TimeUnit.SECONDS).intValue());
            assertEquals("失败目标上不得再有下一轮（拒绝静默重起）", 2, launcher.startedSpecs.size());
            SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
            assertTrue("指针保留 VERIFYING（内容未变，等待人工处置）", pointer.isVerifying());
            assertEquals("指针 current 未动（仍指向失败目标）", v2Jar.toRealPath().toString(),
                    pointer.getCurrent());
            assertTrue("必须打 ROLLBACK_BLOCKED 日志行指明运维动作", logs().contains("ROLLBACK_BLOCKED"));
        } finally {
            Files.setPosixFilePermissions(root.toPath(), originalPerms);
        }
    }

    /** 重试窗内故障消除 → 第二次尝试完成回退（不放弃）。sleep 缝在第一次退避时恢复权限，
     *  与重试节奏严格同步（虚拟钟，零真实等待）。 */
    @Test
    public void rollbackRetriesSucceedAfterTransientFailure() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-rs", 1)));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v1Jar.toString(), "2.0.0"));
        rounds.add(FakeLauncher.Round.shutdown());
        java.io.File root = folder.getRoot();
        Set<PosixFilePermission> originalPerms = Files.getPosixFilePermissions(root.toPath());
        // 第一次重试退避时刻恢复写权限：故障只持续一次尝试（与重试节奏严格同步，虚拟钟零等待）
        permsRestorer = () -> {
            try {
                Files.setPosixFilePermissions(root.toPath(), originalPerms);
            } catch (IOException e) {
                throw new IllegalStateException("恢复指针目录写权限失败", e);
            }
        };
        newLoop(gatedSpecSource(), millis -> {
            if (permsRestorer != null) {
                permsRestorer.run();
            }
            clock.addAndGet(millis);
        });
        FutureTask<Integer> task = startLoop();

        await("指针翻转已落盘").atMost(5, TimeUnit.SECONDS)
                .until(() -> SupervisorPointer.load(pointerPath).isVerifying());
        try {
            Files.setPosixFilePermissions(root.toPath(),
                    EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));
            secondRoundGate.countDown();

            assertEquals("故障消除后回退应完成，loop 正常收场", 0, task.get(30, TimeUnit.SECONDS).intValue());
            awaitPointerCurrent(v1Jar.toString());
            // 回退轮（shutdown 桩）没有 BOOT_OK：翻回形态的档案保留属预期
            assertTrue("回退完成（翻回形态，档案等 BOOT_OK 清）",
                    SupervisorPointer.load(pointerPath).isVerifying());
            assertTrue("回退轮必须带失败告知:\n" + stdinOf(2),
                    stdinOf(2).contains("CONTEXT lastSwitch=FAILED planId=plan-rs"));
        } finally {
            permsRestorer = null;
            Files.setPosixFilePermissions(root.toPath(), originalPerms);
        }
    }

    private String logs() {
        return new String(logCapture.toByteArray(), StandardCharsets.UTF_8);
    }

    // ---- 假件 ----

    /** 假启动器：按轮次供给假进程并记录每轮规格（规格 jar 即断言面）。 */
    private static final class FakeLauncher implements SupervisorLoop.ProcessLauncher {
        final List<String> startedSpecs = new ArrayList<>();
        private final List<Round> rounds;
        private final List<FakeCoreProcess> processes = new ArrayList<>();
        private final AtomicLong clockRef;
        private int next = 0;

        FakeLauncher(List<Round> rounds, AtomicLong clockRef) {
            this.rounds = rounds;
            this.clockRef = clockRef;
        }

        @Override
        public CoreProcess start(CoreLaunchSpec spec, String runId) throws IOException {
            startedSpecs.add(spec.getJar());
            FakeCoreProcess process = new FakeCoreProcess(runId, rounds.get(next), clockRef);
            next++;
            processes.add(process);
            return process;
        }

        /** 每轮的脚本（工厂构造完整协议流，runId 在 start 时拼入）。 */
        static final class Round {
            final String protocol;
            final boolean exits;
            final int exitCode;
            /** 先活满 N 次轮询再应答退出（BOOT_OK 可见窗，真实核跑一段才自判不可用）。 */
            int minPollsBeforeExit;
            /** 非 null = waitFor 挂起在该闩上（仅 markStopping 的中断能打破）。 */
            CountDownLatch parkOnWaitFor;
            /** 虚拟钟推进的轮询数上限；stay-alive 轮推进到顶后冻结时钟并挂起——不冻结的话
             *  零成本轮询会在测试断言窗内把虚拟钟推到 boot 超时（真实时间本会自然流过）。 */
            int clockAdvances = Integer.MAX_VALUE;

            private Round(String protocol, boolean exits, int exitCode) {
                this.protocol = protocol;
                this.exits = exits;
                this.exitCode = exitCode;
            }

            /** 正常 SWITCH 全链第 1 轮：写 SWITCH 行 + 宣告 22 + 退出。 */
            static Round declaringSwitch(Message.Switch request) {
                String line = frame("SWITCH targetJar=" + request.getTargetJar()
                        + " sha256=" + request.getSha256() + " version=" + request.getVersion()
                        + " planId=" + request.getPlanId()
                        + " supervisorAbiRequired=" + request.getSupervisorAbiRequired());
                return new Round(line + exitLine("SWITCH_CORE", 22), true, 22);
            }

            /** 指定宣告的退出轮（ROLLBACK 23 等）。 */
            static Round declaringExit(String reason, int code) {
                return new Round(exitLine(reason, code), true, code);
            }

            /** 验证成功且继续监管的形态：BOOT_OK 后常驻（等待 markStopping 收场）。
             *  时钟只推进 2 拍（第 1 拍处理 BOOT_OK/验证），随后冻结——常驻轮的存活不靠
             *  虚拟钟流逝，靠「未退出」这个事实本身。 */
            static Round bootOkAndStay(String jar, String version) {
                Round round = new Round(frame("BOOT_OK runId=%RUNID% jar=" + jar + " version=" + version
                        + " bootMs=5"), false, 0);
                round.clockAdvances = 2;
                return round;
            }

            /** 验证失败的形态：永不 BOOT_OK、永不自退（等 boot 超时硬杀）。 */
            static Round neverBoot() {
                return new Round("", false, 0);
            }

            /** 启动即死形态：收下 stdin 但 BOOT_OK 前就退出（真实核撞上启动期故障的高发段）。 */
            static Round dieBeforeBoot() {
                return new Round("", true, 137);
            }

            /** 常驻不响应形态：进程既不退出也不 BOOT_OK，waitFor 挂起（只能被 markStopping
             *  的中断打破）——断言「BOOT_OK 之前」的状态时用它，不与 boot 超时竞速。 */
            static Round parkForever() {
                Round round = new Round("", false, 0);
                round.parkOnWaitFor = new CountDownLatch(1);
                return round;
            }

            /** 验证成功后再宣告退出的形态（新核事后自判不可用）：
             *  先留足轮询拍数让 BOOT_OK 走完验证成功路径，随后宣告退出。 */
            static Round bootOkThenExitAfterPolls(String jar, String version, String reason,
                    int code, int minPolls) {
                String protocol = frame("BOOT_OK runId=%RUNID% jar=" + jar + " version=" + version
                        + " bootMs=5") + exitLine(reason, code);
                Round round = new Round(protocol, true, code);
                round.minPollsBeforeExit = minPolls;
                return round;
            }

            /** 终局轮：宣告 25 退出，让 loop 以 STOP 决策自然收场（测试主路径可 join）。 */
            static Round shutdown() {
                return new Round(exitLine("SHUTDOWN_REQUESTED", 25), true, 25);
            }

            private static String exitLine(String reason, int code) {
                return frame("EXIT reason=" + reason + " code=" + code + " message=stub");
            }

            private static String frame(String line) {
                return "\n\u0001" + line + "\n";
            }
        }
    }

    /**
     * 脚本化假 core 进程：stdout = 协议行流（%RUNID% 在 start 时替换）；stdin = 记录流
     * （CONTEXT 行断言面）；轮询推进注入时钟（boot 超时窗纯靠虚拟钟走到，零真实等待）。
     * 存活语义对齐真实 Process：死后 exitValue 才可读。
     */
    private static final class FakeCoreProcess extends CoreProcess {
        private final AtomicBoolean dead = new AtomicBoolean(false);
        private final List<Long> killCalls = new ArrayList<>();
        private final ByteArrayOutputStream stdinCapture = new ByteArrayOutputStream();
        /** 泵线程把本进程协议流消费到 EOF 的确定性信号（行解析先于 EOF，见 waitFor）。 */
        private final CountDownLatch streamConsumed = new CountDownLatch(1);
        /** 虚拟钟冻结闩（stay-alive 轮推进到顶后挂起，仅 markStopping 的中断打破）。 */
        private final CountDownLatch clockFrozen = new CountDownLatch(1);
        private final String protocol;
        private final boolean exits;
        private final int exitCode;
        private final int minPollsBeforeExit;
        private final CountDownLatch parkOnWaitFor;
        private final int clockAdvances;
        private final AtomicLong clockRef;
        private int polls = 0;

        FakeCoreProcess(String runId, FakeLauncher.Round round, AtomicLong clockRef) {
            super(deadProcess());
            this.protocol = round.protocol.replace("%RUNID%", runId);
            this.exits = round.exits;
            this.exitCode = round.exitCode;
            this.minPollsBeforeExit = round.minPollsBeforeExit;
            this.parkOnWaitFor = round.parkOnWaitFor;
            this.clockAdvances = round.clockAdvances;
            this.clockRef = clockRef;
        }

        @Override
        public InputStream stdout() {
            return new ByteArrayInputStream(protocol.getBytes(StandardCharsets.UTF_8)) {
                @Override
                public synchronized int read() {
                    int result = super.read();
                    if (result == -1) {
                        streamConsumed.countDown();
                    }
                    return result;
                }

                @Override
                public synchronized int read(byte[] buffer, int offset, int length) {
                    int result = super.read(buffer, offset, length);
                    if (result == -1) {
                        streamConsumed.countDown();
                    }
                    return result;
                }
            };
        }

        @Override
        public OutputStream stdin() {
            return new OutputStream() {
                @Override
                public void write(int b) {
                    stdinCapture.write(b);
                }

                @Override
                public void write(byte[] buffer, int offset, int length) {
                    stdinCapture.write(buffer, offset, length);
                }
            };
        }

        String stdinCapture() {
            return new String(stdinCapture.toByteArray(), StandardCharsets.UTF_8);
        }

        List<Long> killCalls() {
            return killCalls;
        }

        @Override
        public boolean isAlive() {
            return !dead.get();
        }

        @Override
        public boolean waitFor(long timeoutMs) throws InterruptedException {
            if (Thread.currentThread().isInterrupted()) {
                throw new InterruptedException();
            }
            if (timeoutMs == SupervisorLoop.POLL_INTERVAL_MS) {
                // 确定性节拍：先等泵线程把本进程协议流消费到 EOF（行解析先于 EOF，BOOT_OK/EXIT
                // 此刻必然已入通道）再推进虚拟钟——轮询判定与泵线程零竞速、零真实时间依赖
                if (!streamConsumed.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("泵线程 5s 内未消费完本进程协议流（协议长度="
                            + protocol.length() + "）");
                }
                if (parkOnWaitFor != null) {
                    // 常驻不响应：waitFor 挂起在该闩上，markStopping 的中断经 InterruptedException 收场
                    parkOnWaitFor.await();
                    throw new IllegalStateException("park 闩只能被中断打破，不应自然放行");
                }
                polls++;
                if (polls > clockAdvances) {
                    // 虚拟钟冻结：stay-alive 轮在测试断言窗内时间停走（不触 boot 超时/HUNG），
                    // 仅 markStopping 的中断能打破
                    clockFrozen.await();
                    throw new IllegalStateException("时钟冻结闩只能被中断打破，不应自然放行");
                }
                clockRef.addAndGet(2000L);
                if (polls < minPollsBeforeExit) {
                    return false;
                }
                return dead.get() || exits;
            }
            return dead.get();
        }

        @Override
        public int exitValue() {
            if (!dead.get() && !exits) {
                throw new IllegalThreadStateException("进程还活着，读退出码是 loop 的 bug");
            }
            return exits ? exitCode : 0;
        }

        @Override
        public int kill(long killGraceMs) {
            killCalls.add(killGraceMs);
            dead.set(true);
            return 0;
        }

        /** java.lang.Process 假壳：CoreProcess 只存引用，访问器全部被覆写。 */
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

    // ---- 切换档案等「告知对象 BOOT_OK」后才清 ----

    /** 发过失败告知后、核 BOOT_OK 前，档案必须保留（告知写入与核读到之间崩溃时，重启续验
     *  靠它补发；此处用永不 BOOT_OK 的轮做确定性断言，不与轮询竞速）。 */
    @Test
    public void switchArchiveRetainedUntilNotifiedCoreBootOks() throws Exception {
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(v1Jar.toString());
        seed.setCurrentVersion("1.0.0");
        seed.setSwitchState(SupervisorPointer.SWITCH_STATE_VERIFYING);
        seed.setSwitchTargetVersion("2.0.0");
        seed.setSwitchPlanId("plan-s4a");
        seed.setSwitchTargetSha256(UpgradeSwitch.sha256Hex(v1Jar));
        seed.setStartSeq(5);
        seed.store();
        rounds.add(FakeLauncher.Round.parkForever());
        newLoop();
        UpgradeSwitch.ResumeDecision resume = upgradeSwitch.resumeDecision(v1Jar);
        assertEquals(UpgradeSwitch.ResumeDecision.Kind.TARGET_ROLLED_BACK, resume.kind);
        loop.presetStartupContext(resume.rollbackNotice);
        FutureTask<Integer> task = startLoop();

        await("告知已写入核 stdin").atMost(5, TimeUnit.SECONDS).until(
                () -> stdinOf(0).contains("CONTEXT lastSwitch=FAILED planId=plan-s4a"));
        SupervisorPointer midRound = SupervisorPointer.load(pointerPath);
        assertTrue("BOOT_OK 前档案与验证态必须保留", midRound.isVerifying()
                && "plan-s4a".equals(midRound.getSwitchPlanId()));

        loop.markStopping();
        assertEquals(143, task.get(10, TimeUnit.SECONDS).intValue());
        assertTrue("停机时档案仍未被误清", SupervisorPointer.load(pointerPath).isVerifying());
    }

    /** 告知对象 BOOT_OK（活着的第一个凭证）→ 档案与验证态清理落盘。 */
    @Test
    public void switchArchiveClearedWhenNotifiedCoreBootOks() throws Exception {
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(v1Jar.toString());
        seed.setCurrentVersion("1.0.0");
        seed.setSwitchState(SupervisorPointer.SWITCH_STATE_VERIFYING);
        seed.setSwitchTargetVersion("2.0.0");
        seed.setSwitchPlanId("plan-s4b");
        seed.setSwitchTargetSha256(UpgradeSwitch.sha256Hex(v1Jar));
        seed.setStartSeq(5);
        seed.store();
        rounds.add(FakeLauncher.Round.bootOkAndStay(v1Jar.toString(), "1.0.0"));
        newLoop();
        UpgradeSwitch.ResumeDecision resume = upgradeSwitch.resumeDecision(v1Jar);
        loop.presetStartupContext(resume.rollbackNotice);
        FutureTask<Integer> task = startLoop();

        await("BOOT_OK 后档案清理落盘").atMost(5, TimeUnit.SECONDS).until(() -> {
            SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
            return !pointer.isVerifying() && pointer.getSwitchPlanId() == null
                    && pointer.getSwitchTargetVersion() == null;
        });
        loop.markStopping();
        assertEquals(143, task.get(10, TimeUnit.SECONDS).intValue());
        assertTrue(logs().contains("切换档案与验证态已清"));
    }

    // ---- 普通回退路径的档案也等旧核 BOOT_OK 后才清 ----

    /** 回退（验证失败）落盘写「翻回形态」：VERIFYING + 档案保留——告知写入与旧核读到之间
     *  supervisor 崩溃时，重启续验凭档案补发 CONTEXT FAILED（档案回退当时就清，计划悬挂）。 */
    @Test
    public void rollbackKeepsArchiveUntilNotifiedCoreBootOks() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-m2", 1)));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v1Jar.toString(), "2.0.0")); // 冒名 BOOT_OK → 验证失败回退
        rounds.add(FakeLauncher.Round.parkForever()); // 回退后的旧核：收下告知但先不 BOOT_OK
        newLoop();
        FutureTask<Integer> task = startLoop();

        await("回退轮已带上失败告知").atMost(5, TimeUnit.SECONDS).until(
                () -> stdinOf(2).contains("CONTEXT lastSwitch=FAILED planId=plan-m2"));
        awaitPointerCurrent(v1Jar.toString());
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertTrue("BOOT_OK 前档案必须保留（崩溃窗内供重启补发）",
                pointer.isVerifying() && "plan-m2".equals(pointer.getSwitchPlanId()));

        loop.markStopping();
        assertEquals(143, task.get(10, TimeUnit.SECONDS).intValue());
    }

    /** 旧核 BOOT_OK（活着的凭证）→ 回退路径的档案照续验告知路径同款清理。 */
    @Test
    public void rollbackArchiveClearedWhenNotifiedCoreBootOks() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-m2b", 1)));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v1Jar.toString(), "2.0.0"));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v1Jar.toString(), "1.0.0"));
        newLoop();
        FutureTask<Integer> task = startLoop();

        await("BOOT_OK 后回退档案清理落盘").atMost(5, TimeUnit.SECONDS).until(() -> {
            SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
            return v1Jar.toString().equals(pointer.getCurrent()) && !pointer.isVerifying()
                    && pointer.getSwitchPlanId() == null;
        });
        loop.markStopping();
        assertEquals(143, task.get(10, TimeUnit.SECONDS).intValue());
    }

    // ---- 告知与档案同生命周期：未确认前逐轮重发，只认收到告知的 runId 的 BOOT_OK ----

    /** 被告知的旧核在 BOOT_OK 前死掉 → 下一颗核 stdin 再次出现告知（重发幂等）；第二颗
     *  BOOT_OK 后档案才清。修前告知单发，第二颗收不到且档案被它的 BOOT_OK 顺手清掉。 */
    @Test
    public void noticeRedeliveredToNextCoreWhenNotifiedCoreDiesBeforeBootOk() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        rounds.add(FakeLauncher.Round.declaringSwitch(switchRequest(v2Jar.toString(), "2.0.0", "plan-n1", 1)));
        rounds.add(FakeLauncher.Round.bootOkAndStay(v1Jar.toString(), "2.0.0")); // 冒名 BOOT_OK → 验证失败回退
        rounds.add(FakeLauncher.Round.dieBeforeBoot()); // 被告知的旧核：收下告知、BOOT_OK 前死
        // 第二颗核：先活 1 拍让 BOOT_OK 被评估（档案就此清），再宣告停机让 loop 可收场
        rounds.add(FakeLauncher.Round.bootOkThenExitAfterPolls(
                v1Jar.toString(), "1.0.0", "SHUTDOWN_REQUESTED", 25, 2));
        newLoop();

        assertEquals(0, runLoopToShutdown());
        assertTrue("第一颗（死于 BOOT_OK 前）必须带告知:\n" + stdinOf(2),
                stdinOf(2).contains("CONTEXT lastSwitch=FAILED planId=plan-n1"));
        assertTrue("第二颗核 stdin 必须再次出现告知（重发幂等）:\n" + stdinOf(3),
                stdinOf(3).contains("CONTEXT lastSwitch=FAILED planId=plan-n1"));
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertFalse("被告知的第二颗 BOOT_OK 后档案清", pointer.isVerifying());
        assertNull(pointer.getSwitchPlanId());
    }

    /** SWITCH 校验拒绝置的启动上下文在核 BOOT_OK 后必须消费掉：此后重启的核不得再带陈旧
     *  告知（修前该上下文不在 BOOT_OK 清理面内，supervisor 存活期内每颗核都重发）。 */
    @Test
    public void rejectedSwitchContextIsConsumedAtBootOk() throws Exception {
        seedPointer(v1Jar.toString(), "1.0.0");
        Message.Switch badSha = new Message.Switch(v2Jar.toRealPath().toString(),
                "000000000000000000000000000000000000000000000000000000000000dead", "2.0.0", "plan-f1", 1);
        rounds.add(FakeLauncher.Round.declaringSwitch(badSha)); // 校验拒绝：指针未动、置启动上下文
        // 带告知的核：BOOT_OK（消费上下文）后宣告 21 重启，暴露「之后的核」是否还带陈旧告知
        rounds.add(FakeLauncher.Round.bootOkThenExitAfterPolls(
                v1Jar.toString(), "1.0.0", "RESTART_REQUESTED", 21, 2));
        rounds.add(FakeLauncher.Round.dieBeforeBoot()); // 之后的核：不得再带陈旧告知
        rounds.add(FakeLauncher.Round.shutdown());
        newLoop();

        assertEquals(0, runLoopToShutdown());
        assertTrue("校验拒绝后的核必须带告知:\n" + stdinOf(1),
                stdinOf(1).contains("CONTEXT lastSwitch=FAILED planId=plan-f1"));
        assertFalse("BOOT_OK 消费后，后续核不得再带陈旧告知:\n" + stdinOf(2),
                stdinOf(2).contains("CONTEXT lastSwitch=FAILED"));
    }
}
