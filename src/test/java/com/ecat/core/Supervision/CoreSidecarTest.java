/*
 * Copyright (c) 2026 ECAT Team
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.ecat.core.Supervision;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Test;

import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Supervisor.Protocol.Message;
import com.ecat.core.Supervisor.Protocol.ParseResult;
import com.ecat.core.Supervisor.Protocol.ProtocolCodec;
import com.ecat.core.Version.CoreVersionsTestAccess;

/**
 * CoreSidecar 契约测试：受护/纯 core 分流、RUN/BOOT_OK/EXIT 宣告（首写胜出）、
 * STOP/EOF/CONTEXT 控制行处置、心跳节奏、协议行框线与身份解析。
 * 全部经注入流 + 真线程验证，无固定等待（awaitility 判「事件已发生」）。
 *
 * <p>fork 安全审计：经 {@link CoreSidecar#start} 起的实例其退出缝是真 {@code System::exit}，
 * 但只在 STOP/EOF 停机链可达——本类与 EcatCoreStartupFailureTest、EcatCoreMainWiringTest、
 * SystemRestarterTest 的控制流写入端全程保持打开，且 @After 先 {@link #stop} sidecar 再关
 * 管道，不存在触达真退出的路径（EOF 用例与 STOP 用例一律用注入记录器的构造器）。
 */
public class CoreSidecarTest {

    private CoreSidecar started;
    private PipedOutputStream controlWriter;
    private final ByteArrayOutputStream wire = new ByteArrayOutputStream(64 * 1024);

    @After
    public void tearDown() throws Exception {
        if (started != null) {
            started.stop();
            started = null;
        }
        if (controlWriter != null) {
            controlWriter.close();
            controlWriter = null;
        }
    }

    @Test
    public void startWithoutSupervisorEnvReturnsNull() throws Exception {
        assertNull(CoreSidecar.start(env(null, null), protocolOut(), openControlIn(), 60_000));
        // 非 1 的值同样视为纯 core 形态：只有 supervisor 显式写入的 1 才算受护
        assertNull(CoreSidecar.start(env("0", "run-a"), protocolOut(), openControlIn(), 60_000));
    }

    @Test
    public void guardedStartWritesRunWithContractFields() throws Exception {
        started = CoreSidecar.start(env("1", "run-abc"), protocolOut(), openControlIn(), 60_000);

        assertNotNull(started);
        List<Message> messages = protocolMessages();
        assertEquals(1, messages.size());
        Message.Run run = (Message.Run) messages.get(0);
        assertEquals("run-abc", run.getRunId());
        assertEquals(CoreSidecar.resolvePid(), run.getPid());
        assertEquals(CoreSidecar.resolveJar(), run.getJar());
        assertEquals(CoreSidecar.resolveVersion(), run.getVersion());
    }

    @Test
    public void missingOrBlankRunIdRejectedLoudly() throws Exception {
        try {
            CoreSidecar.start(env("1", null), protocolOut(), openControlIn(), 60_000);
            fail("受护但缺 ECAT_RUN_ID 应显式拒绝");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("ECAT_RUN_ID"));
        }
        try {
            CoreSidecar.start(env("1", "   "), protocolOut(), openControlIn(), 60_000);
            fail("空白 ECAT_RUN_ID 应显式拒绝");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("ECAT_RUN_ID"));
        }
    }

    @Test
    public void declareExitFirstWriteWins() throws Exception {
        CoreSidecar sidecar = inertSidecar();

        assertTrue(sidecar.declareExit(ExitReason.RESTART_REQUESTED, "first"));
        assertFalse(sidecar.declareExit(ExitReason.SHUTDOWN_REQUESTED, "second"));

        List<Message> messages = protocolMessages();
        assertEquals(1, messages.size());
        Message.Exit exit = (Message.Exit) messages.get(0);
        assertEquals(ExitReason.RESTART_REQUESTED, exit.getReason());
        assertEquals(ExitReason.RESTART_REQUESTED.code(), exit.getCode());
        assertEquals("first", exit.getMessage());
    }

    @Test
    public void markBootOkWritesOnceWithFullFields() throws Exception {
        CoreSidecar sidecar = inertSidecar();

        assertTrue(sidecar.markBootOk());
        assertFalse(sidecar.markBootOk());

        Message.BootOk bootOk = (Message.BootOk) protocolMessages().get(0);
        assertEquals("run-inert", bootOk.getRunId());
        assertEquals("/opt/ecat/ecat-core.jar", bootOk.getJar());
        assertEquals("dev", bootOk.getVersion());
        assertTrue(bootOk.getBootMs() >= 0);
    }

    @Test
    public void stopControlLineTriggersShutdownDeclarationAndExit25() throws Exception {
        AtomicInteger shutdownCalls = new AtomicInteger();
        AtomicInteger exitCode = new AtomicInteger(-1);
        CountDownLatch exited = new CountDownLatch(1);
        CoreSidecar sidecar = new CoreSidecar("run-stop", 1L, "/x.jar", "dev", protocolOut(),
                new ByteArrayInputStream("STOP\n".getBytes(StandardCharsets.UTF_8)), 60_000,
                shutdownCalls::incrementAndGet,
                code -> {
                    exitCode.set(code);
                    exited.countDown();
                });

        sidecar.startThreads();

        assertTrue("收到 STOP 应走停机链", exited.await(2, TimeUnit.SECONDS));
        assertEquals(1, shutdownCalls.get());
        assertEquals(25, exitCode.get());
        List<Message> messages = protocolMessages();
        assertEquals(1, messages.size());
        Message.Exit exit = (Message.Exit) messages.get(0);
        assertEquals(ExitReason.SHUTDOWN_REQUESTED, exit.getReason());
        assertEquals(25, exit.getCode());
    }

    @Test
    public void stdinEofTriggersShutdownDeclarationAndExit25() throws Exception {
        AtomicInteger shutdownCalls = new AtomicInteger();
        AtomicInteger exitCode = new AtomicInteger(-1);
        CountDownLatch exited = new CountDownLatch(1);
        CoreSidecar sidecar = new CoreSidecar("run-eof", 1L, "/x.jar", "dev", protocolOut(),
                new ByteArrayInputStream(new byte[0]), 60_000,
                shutdownCalls::incrementAndGet,
                code -> {
                    exitCode.set(code);
                    exited.countDown();
                });

        sidecar.startThreads();

        assertTrue("supervisor 死亡（EOF）应自退", exited.await(2, TimeUnit.SECONDS));
        assertEquals(1, shutdownCalls.get());
        assertEquals(25, exitCode.get());
        Message.Exit exit = (Message.Exit) protocolMessages().get(0);
        assertEquals(ExitReason.SHUTDOWN_REQUESTED, exit.getReason());
    }

    @Test
    public void unknownControlLineDoesNotStopButLaterEofDoes() throws Exception {
        AtomicInteger exitCode = new AtomicInteger(-1);
        CountDownLatch exited = new CountDownLatch(1);
        CoreSidecar sidecar = new CoreSidecar("run-junk", 1L, "/x.jar", "dev", protocolOut(),
                openControlIn(), 60_000, () -> { },
                code -> {
                    exitCode.set(code);
                    exited.countDown();
                });
        sidecar.startThreads();

        controlWriter.write("not a control line\n".getBytes(StandardCharsets.UTF_8));
        controlWriter.flush();
        // 未知行不触发停机：300ms 观察窗内退出缝必须保持未触（负向断言有时间界，不是干等）
        await().during(300, TimeUnit.MILLISECONDS).atMost(900, TimeUnit.MILLISECONDS)
                .untilAtomic(exitCode, equalTo(-1));

        controlWriter.close();
        assertTrue("随后的 EOF 应正常触发停机", exited.await(2, TimeUnit.SECONDS));
        assertEquals(25, exitCode.get());
        // 全程只有 EOF 这一条 EXIT：未知行既没停机也没宣告
        assertEquals(1, protocolMessages().size());
    }

    @Test
    public void contextLineStoredAsLastContextWithoutStopping() throws Exception {
        AtomicInteger exitCode = new AtomicInteger(-1);
        CoreSidecar sidecar = new CoreSidecar("run-ctx", 1L, "/x.jar", "dev", protocolOut(),
                openControlIn(), 60_000, () -> { }, exitCode::set);
        sidecar.startThreads();

        controlWriter.write("CONTEXT lastSwitch=FAILED planId=plan-9\n".getBytes(StandardCharsets.UTF_8));
        controlWriter.flush();

        await().atMost(2, TimeUnit.SECONDS).until(() -> sidecar.lastContext() != null);
        assertEquals("FAILED", sidecar.lastContext().getLastSwitch());
        assertEquals("plan-9", sidecar.lastContext().getPlanId());

        sidecar.stop();
        // stop() 只中断线程（测试缝），不触发宣告与退出
        assertEquals(-1, exitCode.get());
        assertEquals(0, protocolMessages().size());
    }

    @Test
    public void heartbeatWritesAtConfiguredInterval() throws Exception {
        started = CoreSidecar.start(env("1", "run-hb"), protocolOut(), openControlIn(), 50);

        await().atMost(1, TimeUnit.SECONDS).until(
                () -> countKind(protocolMessages(), Message.Heartbeat.class) >= 2);
    }

    @Test
    public void protocolWritesAreFramedByLeadingNewlineSohAndTrailingNewline() throws Exception {
        CoreSidecar sidecar = inertSidecar();
        sidecar.declareExit(ExitReason.RESTART_REQUESTED, "with space and\nnewline inside");

        String wireText = wire.toString("UTF-8");
        assertTrue(wireText.startsWith("\n\u0001"));
        assertTrue(wireText.endsWith("\n"));
        // 每个 SOH 都必须紧跟换行之后（保证行首，logback 控制台通道共存的前提）
        for (int i = wireText.indexOf('\u0001'); i > 0; i = wireText.indexOf('\u0001', i + 1)) {
            assertEquals("协议行必须以换行开头", '\n', wireText.charAt(i - 1));
        }
        // 值内换行已转义：整段输出仍能按行全部解析
        assertEquals(1, protocolMessages().size());
    }

    @Test
    public void staticDeclareReturnsFalseWhenNoSidecarRegistered() throws Exception {
        started = CoreSidecar.start(env("1", "run-clear"), protocolOut(), openControlIn(), 60_000);
        started.stop();

        assertFalse(CoreSidecar.declare(ExitReason.SHUTDOWN_REQUESTED, "nobody listens"));
    }

    @Test
    public void resolveJarPrefersCommandJarElseClasspath() {
        String original = System.getProperty("sun.java.command");
        try {
            System.setProperty("sun.java.command", "/opt/ecat/ecat-core.jar --supervisor");
            assertEquals("/opt/ecat/ecat-core.jar", CoreSidecar.resolveJar());

            System.setProperty("sun.java.command", "com.example.Main run");
            assertEquals(System.getProperty("java.class.path"), CoreSidecar.resolveJar());
        } finally {
            if (original == null) {
                System.clearProperty("sun.java.command");
            } else {
                System.setProperty("sun.java.command", original);
            }
        }
    }

    @Test
    public void resolvePidMatchesRuntimeMxBeanNamePrefix() {
        String name = ManagementFactory.getRuntimeMXBean().getName();
        long expected = Long.parseLong(name.substring(0, name.indexOf('@')));
        assertEquals(expected, CoreSidecar.resolvePid());
    }

    @Test
    public void overLongExitMessageIsTruncatedBeforeDeclaration() throws Exception {
        CoreSidecar sidecar = inertSidecar();
        StringBuilder longMessage = new StringBuilder();
        for (int i = 0; i < 3000; i++) {
            longMessage.append('长');
        }

        // 宣告不得因消息过长而失败：截断先于 CAS 与编码，长消息（多项 preflight 报告、
        // 长异常链）不能让宣告在编码处炸出——否则受护启动失败退 1 无宣告、停机链留孤儿
        assertTrue(sidecar.declareExit(ExitReason.STARTUP_FAILED, longMessage.toString()));

        List<Message> messages = protocolMessages();
        assertEquals(1, messages.size());
        Message.Exit exit = (Message.Exit) messages.get(0);
        assertEquals(ProtocolCodec.MAX_MESSAGE_CHARS, exit.getMessage().length());
    }

    @Test
    public void overLongExitMessageTruncatesAtUtf16BoundaryNotMidSurrogatePair() throws Exception {
        CoreSidecar sidecar = inertSidecar();
        // 截断点刻意压在代理对中间：1023 个 ASCII + 一个增补字符（UTF-16 占 2 个 char）+ 尾巴。
        // 硬切 1024 个 char 会劈出孤代理——UTF-8 编码成占位符，宣告尾部变成坏字节
        StringBuilder message = new StringBuilder();
        for (int i = 0; i < 1023; i++) {
            message.append('x');
        }
        message.appendCodePoint(0x1D11E); // 𝄞 增补平面音符：高代理 + 低代理
        message.append("-tail");

        assertTrue(sidecar.declareExit(ExitReason.STARTUP_FAILED, message.toString()));

        Message.Exit exit = (Message.Exit) protocolMessages().get(0);
        String truncated = exit.getMessage();
        assertTrue("截断后不得超契约上限: " + truncated.length(),
                truncated.length() <= ProtocolCodec.MAX_MESSAGE_CHARS);
        assertFalse("截断点不得落在代理对中间（孤代理编码成占位符 = 尾部坏字节）",
                truncated.isEmpty() || Character.isHighSurrogate(truncated.charAt(truncated.length() - 1)));
        assertEquals("成对字符要么整对保留要么整对让位：截断必须退到合法 UTF-16 边界",
                message.substring(0, 1023), truncated);
    }

    @Test
    public void shutdownActionThrowingStillDeclaresAndExits25WithReasonOnStderr() throws Exception {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream originalErr = System.err;
        System.setErr(new PrintStream(err, true, "UTF-8"));
        try {
            AtomicInteger exitCode = new AtomicInteger(-1);
            CountDownLatch exited = new CountDownLatch(1);
            CoreSidecar sidecar = new CoreSidecar("run-throwing", 1L, "/x.jar", "dev", protocolOut(),
                    new ByteArrayInputStream("STOP\n".getBytes(StandardCharsets.UTF_8)), 60_000,
                    () -> { throw new IllegalStateException("停机动作炸了"); },
                    code -> {
                        exitCode.set(code);
                        exited.countDown();
                    });

            sidecar.startThreads();

            assertTrue("停机动作抛异常也必须走到退出", exited.await(2, TimeUnit.SECONDS));
            assertEquals(25, exitCode.get());
            List<Message> messages = protocolMessages();
            assertEquals(1, messages.size());
            assertEquals(ExitReason.SHUTDOWN_REQUESTED, ((Message.Exit) messages.get(0)).getReason());
            // 失败原因写 stderr（仅存的可见出口），且先于退出缝调用（同一线程顺序保证）
            assertTrue("停机链失败原因应落 stderr: " + err, err.toString("UTF-8").contains("停机动作炸了"));
            assertTrue("失败必须带栈：无栈只剩一行消息，定位不了停机链哪一环炸的: " + err,
                    err.toString("UTF-8").contains("at com.ecat.core"));
        } finally {
            System.setErr(originalErr);
        }
    }

    @Test
    public void eofArrivingAfterTestStopDoesNotDeclareOrExit() throws Exception {
        InterruptIgnoringEofStream control = new InterruptIgnoringEofStream();
        AtomicInteger exitCode = new AtomicInteger(-1);
        CoreSidecar sidecar = new CoreSidecar("run-late-eof", 1L, "/x.jar", "dev", protocolOut(),
                control, 60_000, () -> { }, exitCode::set);
        sidecar.startThreads();

        sidecar.stop();
        // stop() 之后才到达的 EOF 是收尾副作用而非守护进程死亡：不得宣告、不得触发退出缝
        // （守卫若删，此用例必红——现有用例的中断都会先终结读线程，压不到该分支）
        control.releaseToEof();

        await().during(500, TimeUnit.MILLISECONDS).atMost(1500, TimeUnit.MILLISECONDS)
                .untilAtomic(exitCode, equalTo(-1));
        assertEquals(0, protocolMessages().size());
    }

    @Test
    public void concurrentDeclareExitElectsExactlyOneWinner() throws Exception {
        CoreSidecar sidecar = inertSidecar();
        final int threads = 16;
        CyclicBarrier barrier = new CyclicBarrier(threads);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            List<Future<Boolean>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    barrier.await(5, TimeUnit.SECONDS);
                    return sidecar.declareExit(ExitReason.RESTART_REQUESTED,
                            "race-" + Thread.currentThread().getName());
                }));
            }
            int winners = 0;
            for (Future<Boolean> result : results) {
                if (result.get(5, TimeUnit.SECONDS)) {
                    winners++;
                }
            }
            assertEquals("并发宣告必须恰一个胜出", 1, winners);
            assertEquals("管道里必须恰一条 EXIT", 1, countKind(protocolMessages(), Message.Exit.class));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void protocolLineBytesAreUtf8RegardlessOfStreamCharset() throws Exception {
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        PrintStream gbkOut = new PrintStream(raw, true, "GBK");
        CoreSidecar sidecar = new CoreSidecar("run-gbk", 1L, "/x/中文目录/core.jar", "dev",
                gbkOut, new ByteArrayInputStream(new byte[0]), 60_000, () -> { }, code -> { });

        sidecar.declareExit(ExitReason.STARTUP_FAILED, "失败原因含中文");

        // supervisor 泵固定按 UTF-8 解码：字节必须是 UTF-8（print(String) 走流字符集 GBK 会乱码）
        List<Message> messages = parseProtocolLines(new String(raw.toByteArray(), StandardCharsets.UTF_8));
        assertEquals(1, messages.size());
        Message.Exit exit = (Message.Exit) messages.get(0);
        assertEquals("失败原因含中文", exit.getMessage());
    }

    @Test
    public void bootOkCarriesVersionResolvedAtBootOkTime() throws Exception {
        Supplier<String> savedSource = CoreVersionsTestAccess.currentSource();
        CoreVersionsTestAccess.injectSource(() -> "9.9.9");
        try {
            // start 时刻版本为 stale（-dev 形态下版本源在 sidecar 启动后才切换）：
            // BOOT_OK 必须带写入时刻现取的版本——P2 三方校验只看 BOOT_OK
            CoreSidecar sidecar = new CoreSidecar("run-bootver", 1L, "/x.jar", "stale", protocolOut(),
                    new ByteArrayInputStream(new byte[0]), 60_000, () -> { }, code -> { });

            sidecar.markBootOk();

            Message.BootOk bootOk = (Message.BootOk) protocolMessages().get(0);
            assertEquals("9.9.9", bootOk.getVersion());
        } finally {
            CoreVersionsTestAccess.injectSource(savedSource);
        }
    }

    @Test
    public void requestSwitchWritesFramedSwitchLineDecodableByProtocol() throws Exception {
        CoreSidecar sidecar = inertSidecar();

        sidecar.requestSwitch("/opt/ecat/ecat-core-9.9.9.jar",
                "a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8",
                "9.9.9", "plan-77", 2);

        String wireText = wire.toString("UTF-8");
        // 与宣告同一写法：换行 + 行首 SOH，保证行首（logback 控制台通道共存前提）
        assertTrue(wireText.startsWith("\n\u0001"));
        assertTrue(wireText.endsWith("\n"));
        List<Message> messages = protocolMessages();
        assertEquals(1, messages.size());
        Message.Switch sw = (Message.Switch) messages.get(0);
        assertEquals("/opt/ecat/ecat-core-9.9.9.jar", sw.getTargetJar());
        assertEquals("a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8", sw.getSha256());
        assertEquals("9.9.9", sw.getVersion());
        assertEquals("plan-77", sw.getPlanId());
        assertEquals(2, sw.getSupervisorAbiRequired());
    }

    @Test
    public void requestSwitchBytesAreUtf8OnNonUtf8Stream() throws Exception {
        // 中文 Windows 形态：流自身字符集 GBK，协议行字节必须仍是 UTF-8（泵按 UTF-8 解码）
        ByteArrayOutputStream raw = new ByteArrayOutputStream();
        PrintStream gbkOut = new PrintStream(raw, true, "GBK");
        CoreSidecar sidecar = new CoreSidecar("run-switch-gbk", 1L, "/x.jar", "dev",
                gbkOut, new ByteArrayInputStream(new byte[0]), 60_000, () -> { }, code -> { });

        sidecar.requestSwitch("/opt/中文目录/ecat-core.jar",
                "a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8",
                "9.9.9", "plan-gbk", 1);

        List<Message> messages = parseProtocolLines(new String(raw.toByteArray(), StandardCharsets.UTF_8));
        assertEquals(1, messages.size());
        assertEquals("/opt/中文目录/ecat-core.jar", ((Message.Switch) messages.get(0)).getTargetJar());
    }

    @Test
    public void requestSwitchThrowsWhenPipeBrokenInsteadOfSilentLoss() throws Exception {
        PrintStream broken = new PrintStream(new ThrowingSink(), true, "UTF-8");
        CoreSidecar sidecar = new CoreSidecar("run-broken", 1L, "/x.jar", "dev",
                broken, new ByteArrayInputStream(new byte[0]), 60_000, () -> { }, code -> { });

        try {
            sidecar.requestSwitch("/opt/ecat/ecat-core.jar",
                    "a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8a1b2c3d4e5f6a7b8",
                    "9.9.9", "plan-broken", 1);
            fail("SWITCH 写入失败必须显式抛出（静默返回=切换没托付出去却以为托付了）");
        } catch (IllegalStateException e) {
            assertTrue("失败消息应写明 planId: " + e.getMessage(), e.getMessage().contains("plan-broken"));
        }
    }

    @Test
    public void supervisorAbiParsedFromEnvWithUnknownFallback() throws Exception {
        started = CoreSidecar.start(envWithAbi("3"), protocolOut(), openControlIn(), 60_000);
        assertEquals("声明的 ABI 应从 env 读入", 3, started.supervisorAbi());

        CoreSidecarTestAccess.stop(started);
        started = CoreSidecar.start(envWithAbi(null), protocolOut(), openControlIn(), 60_000);
        assertEquals("未声明 = 0 = 未知（旧代 supervisor 合法边界）", 0, started.supervisorAbi());
    }

    @Test
    public void malformedSupervisorAbiFailsStartupLoudly() throws Exception {
        assertAbiRejected("abc");
        assertAbiRejected("0");
        assertAbiRejected("-1");
    }

    private void assertAbiRejected(String raw) throws Exception {
        if (started != null) {
            CoreSidecarTestAccess.stop(started);
            started = null;
        }
        try {
            started = CoreSidecar.start(envWithAbi(raw), protocolOut(), openControlIn(), 60_000);
            fail("ECAT_SUPERVISOR_ABI=" + raw + " 应显式拒绝（契约违约不折算成未知）");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("ECAT_SUPERVISOR_ABI"));
        }
    }

    private static Map<String, String> envWithAbi(String abi) {
        Map<String, String> env = env("1", "run-abi");
        if (abi != null) {
            env.put("ECAT_SUPERVISOR_ABI", abi);
        }
        return env;
    }

    /** 写入即抛 IOException 的汇（PrintStream 吞异常转错误状态）——管道已坏的替身。 */
    private static final class ThrowingSink extends OutputStream {
        @Override
        public void write(int b) throws IOException {
            throw new IOException("pipe broken");
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("pipe broken");
        }
    }

    // ==================== 辅助 ====================

    /** 惰性实例：不点火线程，stdin 内容永不读——declare/markBootOk 单点行为不受守护线程干扰。 */
    private CoreSidecar inertSidecar() throws UnsupportedEncodingException {
        return new CoreSidecar("run-inert", 1L, "/opt/ecat/ecat-core.jar", "dev",
                protocolOut(), new ByteArrayInputStream(new byte[0]), 60_000,
                () -> { }, code -> { });
    }

    private PrintStream protocolOut() throws UnsupportedEncodingException {
        return new PrintStream(wire, true, "UTF-8");
    }

    /** 打开的控制通道（不写不关）：stdin 读线程阻塞等待，测试期间不产生 EOF 副作用。 */
    private PipedInputStream openControlIn() throws Exception {
        if (controlWriter != null) {
            controlWriter.close();
        }
        controlWriter = new PipedOutputStream();
        return new PipedInputStream(controlWriter, 4096);
    }

    private static Map<String, String> env(String supervisor, String runId) {
        Map<String, String> env = new HashMap<String, String>();
        if (supervisor != null) {
            env.put("ECAT_SUPERVISOR", supervisor);
        }
        if (runId != null) {
            env.put("ECAT_RUN_ID", runId);
        }
        return env;
    }

    private List<Message> protocolMessages() throws UnsupportedEncodingException {
        return parseProtocolLines(wire.toString("UTF-8"));
    }

    /** 按协议解析整段线文本（按行拆分，非协议行忽略），供管道内容与字符集无关的断言复用。 */
    private static List<Message> parseProtocolLines(String wireText) {
        List<Message> messages = new ArrayList<Message>();
        for (String line : wireText.split("\n", -1)) {
            ParseResult<Message> result = ProtocolCodec.tryParse(line);
            if (result.getKind() == ParseResult.Kind.MESSAGE) {
                messages.add(result.getValue());
            }
        }
        return messages;
    }

    /**
     * 不可中断的阻塞读桩：底层读吞掉中断、只在放行后返回 EOF。模拟「stop() 的中断
     * 杀不死读线程」的真实形态（现有用例的中断都会先终结读线程，压不到 stopped 压 EOF 的分支）。
     */
    private static final class InterruptIgnoringEofStream extends InputStream {
        private final CountDownLatch release = new CountDownLatch(1);

        /** 放行读阻塞，此后 read 一律报 EOF。 */
        void releaseToEof() {
            release.countDown();
        }

        @Override
        public int read() {
            while (true) {
                try {
                    release.await();
                    return -1;
                } catch (InterruptedException swallowed) {
                    // 模拟不可中断的底层阻塞：中断被底层吞掉，继续等放行
                }
            }
        }
    }

    private static int countKind(List<Message> messages, Class<? extends Message> kind) {
        int count = 0;
        for (Message message : messages) {
            if (kind.isInstance(message)) {
                count++;
            }
        }
        return count;
    }
}
