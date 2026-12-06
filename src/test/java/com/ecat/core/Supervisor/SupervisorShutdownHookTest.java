package com.ecat.core.Supervisor;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.ArrayDeque;
import java.util.Properties;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

import org.junit.After;
import org.junit.Test;

import com.ecat.core.Supervisor.Protocol.ControlLine;

/**
 * SupervisorShutdownHook 契约测试（经真实 SupervisorLoop 并发驱动，不 mock 通道）：
 * loop 先跑起来（core 常驻），hook 在测试线程同步跑——正是线上 SIGTERM 的触发形态。
 * 断言三件事：stopping 先置位（评估从此冻结）、STOP 经 stdin 送达（优雅停机唯一通道）、
 * 超时才强杀；core 已死只收尾不动作。kill 伪装当停机、hook 不先置位都是这条链的致命缺陷。
 */
public class SupervisorShutdownHookTest {

    private static final String SOH = "\u0001";

    private final AtomicLong clock = new AtomicLong(1000L);
    private final List<Long> sleeps = new ArrayList<>();
    private final ByteArrayOutputStream logCapture = new ByteArrayOutputStream();

    @After
    public void restoreLogOutput() {
        SupervisorLog.setOutput(null);
    }

    @Test
    public void hookSendsStopWaitsGracefulExitAndFinishesChannel() throws Exception {
        Harness h = startHarness(Boolean.TRUE);

        h.hook.run();

        assertTrue("hook 必须先置 stopping（任何停机动作之前）", h.loop.isStopping());
        assertEquals("优雅停机只能经 stdin 送 STOP（绝不能 destroy 当停机）",
                ControlLine.stop().encode() + "\n", h.process.stdinCapture.bytes.toString(StandardCharsets.UTF_8.name()));
        assertTrue("core 在宽限内退出不得强杀", h.process.killCalls.isEmpty());
        assertFalse("hook 收尾必须等泵排空后关通道", h.loop.currentChannel().pumpAlive());
        assertTrue("hook 收尾必须关闭 stdin（finish 的可观测证据）", h.process.stdinCapture.closed);
        assertTrue(logs().contains("发送 STOP"));
        assertEquals("loop 线程必须被 stopping 打断退出且不重拉 core", 143, h.rc.get(5, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void hookKillsCoreWhenGracefulStopTimesOut() throws Exception {
        Harness h = startHarness(Boolean.FALSE);

        h.hook.run();

        assertEquals("超过停机预算必须强杀（宽限 = killGraceMs）",
                Collections.singletonList(5000L), h.process.killCalls);
        assertEquals(ControlLine.stop().encode() + "\n", h.process.stdinCapture.bytes.toString(StandardCharsets.UTF_8.name()));
        assertEquals(143, h.rc.get(5, TimeUnit.SECONDS).intValue());
    }

    @Test
    public void hookSkipsStopActionsWhenCoreAlreadyDead() throws Exception {
        Harness h = startHarness(null);
        h.process.setAlive(false);

        h.hook.run();

        assertEquals("core 已死不得再发 STOP", 0, h.process.stdinCapture.bytes.size());
        assertTrue("core 已死不得强杀", h.process.killCalls.isEmpty());
        assertTrue("core 已死的分支也必须收尾通道（等泵排空后关 stdin）", h.process.stdinCapture.closed);
        assertTrue(logs().contains("仅收尾通道"));
        assertEquals(143, h.rc.get(5, TimeUnit.SECONDS).intValue());
    }

    // ---- 竞态：SIGTERM 落在不可中断的起进程调用里 ----

    @Test
    public void hookDuringBlockedLaunchStillStopsTheStartedCore() throws Exception {
        SupervisorLog.setOutput(new PrintStream(logCapture, true, StandardCharsets.UTF_8.name()));
        // 起进程调用阻塞且不可中断（模拟 ProcessBuilder.start 卡在 OS 调用里）：hook 到达时句柄还是空
        UninterruptibleGate launchGate = new UninterruptibleGate();
        CountDownLatch launchEntered = new CountDownLatch(1);
        ScriptedLauncher launcher = new ScriptedLauncher();
        HookTestProcess process = new HookTestProcess(Boolean.TRUE);
        launcher.rounds.add(runId -> {
            launchEntered.countDown();
            launchGate.awaitUninterruptibly();
            return process.rebindRunId(runId);
        });

        SupervisorLoop theLoop = new SupervisorLoop(SupervisorConfig.defaults(), testSpec(), launcher,
                clock::get, sleeps::add);
        SupervisorShutdownHook hook = new SupervisorShutdownHook(theLoop, SupervisorConfig.defaults());

        FutureTask<Integer> rc = new FutureTask<>(theLoop::run);
        Thread loopRunner = new Thread(rc, "hook-race-test-loop");
        loopRunner.setDaemon(true);
        loopRunner.start();
        assertTrue("前置：loop 必须先进入阻塞的起进程调用", launchEntered.await(5, TimeUnit.SECONDS));

        FutureTask<Void> hookDone = new FutureTask<>(() -> {
            hook.run();
            return null;
        });
        Thread hookThread = new Thread(hookDone, "hook-race-test-hook");
        hookThread.setDaemon(true);
        hookThread.start();

        await().atMost(5, TimeUnit.SECONDS).until(() -> theLoop.isStopping());
        launchGate.release();

        hookDone.get(10, TimeUnit.SECONDS); // hook 必须等到 loop 结束、对新句柄完成停机后才返回
        assertEquals("停机途中被拉起的 core 也必须收到 STOP", ControlLine.stop().encode() + "\n",
                process.stdinCapture.bytes.toString(StandardCharsets.UTF_8.name()));
        assertTrue("新起的 core 在宽限内退出，不得强杀", process.killCalls.isEmpty());
        assertTrue("停机收尾必须关闭通道", process.stdinCapture.closed);
        assertEquals("只起过一轮 core，停机后不得再拉", 1, launcher.runIds.size());
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
    }

    // ---- 竞态：STOP 写入失败不得自欺 ----

    @Test
    public void hookReportsStopWriteFailureInsteadOfClaimingSuccess() throws Exception {
        Harness h = startHarness(Boolean.TRUE);
        h.process.stdinCapture.broken = true; // 管道已断：STOP 写不进去

        h.hook.run();

        assertTrue("STOP 写入失败必须显式报错，不以「已发 STOP」自居", logs().contains("STOP 未能写入"));
        assertEquals(143, h.rc.get(5, TimeUnit.SECONDS).intValue());
    }

    // ---- 强杀不动（kill 返回 -1）----

    @Test
    public void hookLogsErrorWhenForceKillCannotTerminate() throws Exception {
        Harness h = startHarness(Boolean.FALSE);
        h.process.scriptedKillResult = -1; // 两轮强杀后仍存活

        h.hook.run();

        assertTrue("kill 返回 -1 必须显式记录「仍存活」，不得当作已退出", logs().contains("仍存活"));
        assertEquals(1, h.process.killCalls.size());
        assertEquals(143, h.rc.get(5, TimeUnit.SECONDS).intValue());
    }

    // ---- 空句柄分支：core 从未启动 ----

    @Test
    public void hookWithNoCoreEverStartedReturnsQuietly() throws Exception {
        SupervisorLog.setOutput(new PrintStream(logCapture, true, StandardCharsets.UTF_8.name()));
        SupervisorLoop theLoop = new SupervisorLoop(SupervisorConfig.defaults(), testSpec(),
                new ScriptedLauncher(), clock::get, sleeps::add); // run() 从未被调
        SupervisorShutdownHook hook = new SupervisorShutdownHook(theLoop, SupervisorConfig.defaults());

        FutureTask<Void> hookDone = new FutureTask<>(() -> {
            hook.run();
            return null;
        });
        Thread hookThread = new Thread(hookDone, "hook-no-core-test");
        hookThread.setDaemon(true);
        hookThread.start();

        // 超时即红：主循环从未运行，hook 不存在任何等待事由，不得耗掉停机预算
        hookDone.get(2, TimeUnit.SECONDS);

        assertTrue("core 从未启动时 hook 必须显式说明并无动作", logs().contains("core 尚未启动"));
    }

    // ---- 单一停机预算：等主循环与等 core 退出共用同一份 stopTimeoutMs ----

    @Test
    public void hookWaitForCoreExitGetsOnlyTheBudgetLeftAfterWaitingForLoop() throws Exception {
        // 起进程卡死的竞态窗里，hook 先「有界等主循环」再「等 core 退出」：两段必须共用同一份
        // stopTimeoutMs 总预算（先等先用、后等用余）。各给一份全额会把最坏时间线翻倍
        // （110s+110s+kill+收尾 ≈ 232s），顶穿壳的 TimeoutStopSec=130
        SupervisorLog.setOutput(new PrintStream(logCapture, true, StandardCharsets.UTF_8.name()));
        long stopTimeoutMs = 2000L;
        Properties props = new Properties();
        props.setProperty("stopTimeoutMs", Long.toString(stopTimeoutMs));
        SupervisorConfig config = SupervisorConfig.fromProperties(props);

        UninterruptibleGate launchGate = new UninterruptibleGate();
        CountDownLatch launchEntered = new CountDownLatch(1);
        ScriptedLauncher launcher = new ScriptedLauncher();
        HookTestProcess process = new HookTestProcess(Boolean.FALSE); // 优雅等待必超时 → 强杀收尾
        launcher.rounds.add(runId -> {
            launchEntered.countDown();
            launchGate.awaitUninterruptibly();
            return process.rebindRunId(runId);
        });

        SupervisorLoop theLoop = new SupervisorLoop(config, testSpec(), launcher, clock::get, sleeps::add);
        SupervisorShutdownHook hook = new SupervisorShutdownHook(theLoop, config);
        FutureTask<Integer> rc = new FutureTask<>(theLoop::run);
        Thread loopRunner = new Thread(rc, "hook-budget-test-loop");
        loopRunner.setDaemon(true);
        loopRunner.start();
        assertTrue("前置：loop 必须先进入阻塞的起进程调用", launchEntered.await(5, TimeUnit.SECONDS));

        // 放行线程先于 hook 启动：放行时刻（+1s）锚在 hook 的预算起点之前，
        // 「等主循环已耗掉 ≥1s 预算」由此成为确定事实而非竞态运气
        Thread releaser = new Thread(() -> {
            try {
                Thread.sleep(1000L);
            } catch (InterruptedException ignored) {
                // 场景驱动线程：中断即提前放行，不影响断言方向
            }
            launchGate.release();
        }, "hook-budget-test-releaser");
        releaser.setDaemon(true);
        releaser.start();

        FutureTask<Void> hookDone = new FutureTask<>(() -> {
            hook.run();
            return null;
        });
        Thread hookThread = new Thread(hookDone, "hook-budget-test-hook");
        hookThread.setDaemon(true);
        hookThread.start();

        hookDone.get(10, TimeUnit.SECONDS); // 单一预算内必须走完停机全流程

        assertFalse("等主循环结束后必须对新句柄发起停机", process.hookWaitTimeouts.isEmpty());
        long granted = process.hookWaitTimeouts.get(0);
        assertTrue("等 core 的窗口必须被「等主循环」耗掉的 ≥1s 压缩，不得再给全额预算，实际 " + granted + "ms",
                granted <= stopTimeoutMs - 1000L);
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
    }

    // ---- 有界等待的超时分支：起进程永不返回时 hook 必须能放弃 ----

    @Test
    public void hookGivesUpWaitingWhenLaunchNeverReturnsAndStillFinishes() throws Exception {
        // 起进程调用卡死不返回：hook 等满停机预算后必须放弃并走完停机流程——超时分支没有牙齿的话，
        // 整条停机链会被一颗起不来的 core 无限拖死，systemd 强杀 supervisor 反而丢掉全部收尾
        SupervisorLog.setOutput(new PrintStream(logCapture, true, StandardCharsets.UTF_8.name()));
        Properties props = new Properties();
        props.setProperty("stopTimeoutMs", "400");
        SupervisorConfig config = SupervisorConfig.fromProperties(props);

        UninterruptibleGate launchGate = new UninterruptibleGate();
        CountDownLatch launchEntered = new CountDownLatch(1);
        ScriptedLauncher launcher = new ScriptedLauncher();
        launcher.rounds.add(runId -> {
            launchEntered.countDown();
            launchGate.awaitUninterruptibly();
            return new HookTestProcess(Boolean.TRUE).rebindRunId(runId);
        });

        SupervisorLoop theLoop = new SupervisorLoop(config, testSpec(), launcher, clock::get, sleeps::add);
        SupervisorShutdownHook hook = new SupervisorShutdownHook(theLoop, config);
        FutureTask<Integer> rc = new FutureTask<>(theLoop::run);
        Thread loopRunner = new Thread(rc, "hook-giveup-test-loop");
        loopRunner.setDaemon(true);
        loopRunner.start();
        assertTrue("前置：loop 必须先进入阻塞的起进程调用", launchEntered.await(5, TimeUnit.SECONDS));

        FutureTask<Void> hookDone = new FutureTask<>(() -> {
            hook.run();
            return null;
        });
        Thread hookThread = new Thread(hookDone, "hook-giveup-test-hook");
        hookThread.setDaemon(true);
        hookThread.start();

        hookDone.get(5, TimeUnit.SECONDS); // 超时即红：有界等待的超时分支失效（无限等）

        assertTrue("超时放弃必须显式记录", logs().contains("等待主循环退出超时"));
        assertTrue("放弃时主循环仍未结束（可能还卡在起进程调用里），日志必须按真实状态记",
                logs().contains("仍未结束"));
        assertFalse("不得谎称「主循环已确认结束」——此刻无从确认", logs().contains("主循环已确认结束"));
        assertNull("start 未返回，句柄不得已发布", theLoop.currentRound());
        launchGate.release(); // 放 loop 收尾退出，测试不留卡死线程
        assertEquals(143, rc.get(5, TimeUnit.SECONDS).intValue());
    }

    // ---- 脚手架 ----

    private Harness startHarness(Boolean hookWaitResult) throws Exception {
        SupervisorLog.setOutput(new PrintStream(logCapture, true, StandardCharsets.UTF_8.name()));

        ScriptedLauncher launcher = new ScriptedLauncher();
        HookTestProcess process = new HookTestProcess(hookWaitResult);
        launcher.rounds.add(process::rebindRunId);

        SupervisorLoop theLoop = new SupervisorLoop(SupervisorConfig.defaults(), testSpec(), launcher,
                clock::get, sleeps::add);
        SupervisorShutdownHook hook = new SupervisorShutdownHook(theLoop, SupervisorConfig.defaults());

        FutureTask<Integer> rc = new FutureTask<>(theLoop::run);
        Thread runner = new Thread(rc, "supervisor-hook-test-loop");
        runner.setDaemon(true);
        runner.start();
        await().atMost(5, TimeUnit.SECONDS).until(() -> theLoop.currentChannel() != null);
        return new Harness(theLoop, hook, process, rc);
    }

    private static final class Harness {
        final SupervisorLoop loop;
        final SupervisorShutdownHook hook;
        final HookTestProcess process;
        final FutureTask<Integer> rc;

        Harness(SupervisorLoop loop, SupervisorShutdownHook hook, HookTestProcess process, FutureTask<Integer> rc) {
            this.loop = loop;
            this.hook = hook;
            this.process = process;
            this.rc = rc;
        }
    }

    private static final class ScriptedLauncher implements SupervisorLoop.ProcessLauncher {
        final Deque<Function<String, HookTestProcess>> rounds = new ArrayDeque<>();
        final List<String> runIds = new ArrayList<>();

        @Override
        public CoreProcess start(CoreLaunchSpec spec, String runId) throws IOException {
            runIds.add(runId);
            return rounds.removeFirst().apply(runId);
        }
    }

    /**
     * 假进程：轮询停在闩上（模拟常驻 core），hook 的停机等待返回脚本值（TRUE 优雅退出 / FALSE 超时）；
     * stdin 捕获 STOP 行（可注入「管道已断」）；BOOT_OK 脚本在拿到真实 runId 后重写（泵惰性取流，
     * 时点在 start 之后）。存活语义与真实 Process 对齐：dead 前读退出码抛 IllegalThreadStateException。
     */
    private static final class HookTestProcess extends CoreProcess {
        private final AtomicReference<String> scriptRef;
        private final CountDownLatch parkOnPoll = new CountDownLatch(1);
        private final Boolean hookWaitForResult;
        private final RecordingStream stdinCapture = new RecordingStream();
        private final List<Long> killCalls = new ArrayList<>();
        /** hook 侧停机等待每次拿到的预算（毫秒）：单一停机预算断言的观测面。 */
        final List<Long> hookWaitTimeouts = new ArrayList<>();
        /** 非 null 时 kill 返回该值且进程保持存活（模拟两轮强杀仍杀不动的 core）。 */
        Integer scriptedKillResult;
        private volatile boolean alive = true;

        HookTestProcess(Boolean hookWaitForResult) {
            super(deadProcess());
            this.scriptRef = new AtomicReference<>("");
            this.hookWaitForResult = hookWaitForResult;
        }

        HookTestProcess rebindRunId(String runId) {
            scriptRef.set("\n" + SOH + "BOOT_OK runId=" + runId
                    + " jar=/opt/ecat/ecat-core.jar version=4.4.1 bootMs=1\n");
            return this;
        }

        void setAlive(boolean value) {
            this.alive = value;
        }

        @Override
        public InputStream stdout() {
            return new ByteArrayInputStream(scriptRef.get().getBytes(StandardCharsets.UTF_8));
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
                parkOnPoll.await(); // 常驻：只被 markStopping 的中断打破
                throw new IllegalStateException("轮询闩只能被中断打破");
            }
            hookWaitTimeouts.add(timeoutMillis);
            if (hookWaitForResult == null) {
                throw new IllegalStateException("本脚本未定义停机等待行为");
            }
            return hookWaitForResult.booleanValue();
        }

        @Override
        public int exitValue() {
            if (alive) {
                throw new IllegalThreadStateException("进程仍存活，无退出码可读（与 java.lang.Process 同规）");
            }
            return 0;
        }

        @Override
        public int kill(long killGraceMs) {
            killCalls.add(killGraceMs);
            if (scriptedKillResult != null) {
                return scriptedKillResult; // 杀不动：进程保持存活
            }
            alive = false;
            return 0;
        }

        /** 记录写入 / 关闭的捕获流：closed 是 hook 收尾（finish）的证据；broken 模拟 core 已死管道断裂。
         * 继承 FilterOutputStream 而非 ByteArrayOutputStream——write 抛 IOException 是方法签名既有的。 */
        private static final class RecordingStream extends FilterOutputStream {
            final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            volatile boolean closed;
            volatile boolean broken;

            RecordingStream() {
                super(new ByteArrayOutputStream());
            }

            @Override
            public void write(int b) throws IOException {
                if (broken) {
                    throw new IOException("stdin 管道已断（测试桩）");
                }
                bytes.write(b);
            }

            @Override
            public void write(byte[] b, int off, int len) throws IOException {
                if (broken) {
                    throw new IOException("stdin 管道已断（测试桩）");
                }
                bytes.write(b, off, len);
            }

            @Override
            public void close() throws IOException {
                closed = true;
                out.close();
            }
        }

        /** java.lang.Process 假壳：CoreProcess 只存引用，访问器全部被覆写，不会触达。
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

    /**
     * 不可中断闸门：模拟 {@code ProcessBuilder.start()} 卡在 OS 调用里的形态——中断只被吞掉，
     * 只有 release 能放行。JDK 的锁与闩对中断都是「唤醒并抛异常」，起不到「不可中断」的模拟效果。
     */
    private static final class UninterruptibleGate {
        private final Object monitor = new Object();
        private boolean open;

        void release() {
            synchronized (monitor) {
                open = true;
                monitor.notifyAll();
            }
        }

        void awaitUninterruptibly() {
            synchronized (monitor) {
                while (!open) {
                    try {
                        monitor.wait();
                    } catch (InterruptedException swallowed) {
                        // 起进程调用不可中断：吞掉中断继续等（真实语义 = 停机信号在此窗口不起作用）
                    }
                }
            }
        }
    }

    private static CoreLaunchSpec testSpec() {
        return CoreLaunchSpec.of("/bin/sh", "hook-test.jar", Collections.<String>emptyList(),
                Collections.<String>emptyList());
    }

    private String logs() throws UnsupportedEncodingException {
        return logCapture.toString(StandardCharsets.UTF_8.name());
    }
}
