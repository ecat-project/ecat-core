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

package com.ecat.core.Supervisor;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.TimeUnit;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ecat.core.Supervisor.Protocol.ControlLine;
import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Supervisor.Protocol.MalformedKind;

/**
 * CoreChannel 契约测试：脚本化字节流喂泵线程（不起进程）、注入输出流捕获事件行与转发行。
 * 全部用 awaitility 判「事件已发生」，无固定等待；HB 不打日志、runId 不符丢弃、
 * 畸形行计数与 EXIT 形畸形单列，都是线上一眼能定位事故的可观测面。
 */
public class CoreChannelTest {

    private static final String SOH = "\u0001";

    private final ByteArrayOutputStream stdinCapture = new ByteArrayOutputStream();
    private ByteArrayOutputStream logCapture;
    private CoreChannel channel;

    @Before
    public void injectLogOutput() throws UnsupportedEncodingException {
        logCapture = new ByteArrayOutputStream();
        SupervisorLog.setOutput(new PrintStream(logCapture, true, StandardCharsets.UTF_8.name()));
    }

    @After
    public void restoreAndFinish() {
        if (channel != null) {
            channel.finish();
            channel = null;
        }
        SupervisorLog.setOutput(null);
    }

    // ---- 协议消息 → 通道状态 + 事件行 ----

    @Test
    public void runBootOkExitSwitchUpdateStateAndLog() {
        String script = "\n" + SOH + "RUN runId=r1 pid=42 jar=/opt/ecat/ecat-core.jar version=4.4.1\n"
                + "\n" + SOH + "BOOT_OK runId=r1 jar=/opt/ecat/ecat-core.jar version=4.4.1 bootMs=800\n"
                + "\n" + SOH + "EXIT reason=SHUTDOWN_REQUESTED code=25 message=graceful-stop\n"
                + "\n" + SOH + "SWITCH targetJar=/opt/ecat/new.jar sha256=" + sha256() + " version=4.5.0 planId=plan-1 supervisorAbiRequired=1\n";
        channel = channelFor("r1", script);

        await().atMost(2, TimeUnit.SECONDS).until(() -> channel.switchRequest() != null);
        assertEquals("r1", channel.runLineRunId());
        assertEquals(42L, channel.runPid());
        assertEquals("/opt/ecat/ecat-core.jar", channel.runJar());
        assertEquals("4.4.1", channel.runVersion());
        assertEquals("r1", channel.bootOkRunId());
        assertEquals("/opt/ecat/ecat-core.jar", channel.bootOkJar());
        assertEquals("4.4.1", channel.bootOkVersion());
        assertTrue("bootOkAt 应是泵读到行的时刻（毫秒）", channel.bootOkAt() > 0);
        assertTrue(channel.exitLineSeen());
        assertTrue("declaredExitAt 应是泵读到 EXIT 行的时刻（毫秒，宣告后停机超时的计时起点）",
                channel.declaredExitAt() != null && channel.declaredExitAt() > 0);
        assertNotNull(channel.declaredExit());
        assertEquals(ExitReason.SHUTDOWN_REQUESTED, channel.declaredExit().getReason());
        assertEquals(25, channel.declaredExit().getCode());
        assertEquals("graceful-stop", channel.declaredExit().getMessage());
        assertEquals("/opt/ecat/new.jar", channel.switchRequest().getTargetJar());
        assertEquals("plan-1", channel.switchRequest().getPlanId());
        assertFalse("EXIT 已完整解析，不算畸形宣告", channel.declaredExitMalformed());

        String log = logText();
        assertTrue("RUN 要有事件行: " + log, log.contains(" INFO ") && log.contains("runId=r1"));
        assertTrue("BOOT_OK 要有事件行: " + log, log.contains("BOOT_OK"));
        assertTrue("EXIT 要有事件行: " + log, log.contains("SHUTDOWN_REQUESTED"));
        assertTrue("SWITCH 要有事件行: " + log, log.contains("SWITCH"));
    }

    @Test
    public void heartbeatStoresReadMomentWithoutLogging() {
        long before = System.currentTimeMillis();
        channel = channelFor("r1", "\n" + SOH + "HB ts=1\n");
        await().atMost(2, TimeUnit.SECONDS).until(() -> channel.lastHeartbeatAt() >= before);
        assertTrue("记泵读到 HB 的时刻，不是线上的 ts（对端时钟不可信）",
                channel.lastHeartbeatAt() <= System.currentTimeMillis());
        for (String line : capturedLogLines()) {
            assertFalse("HB 不打日志: " + line, line.contains("HB"));
        }
    }

    // ---- 转发（NOT_PROTOCOL 行）----

    @Test
    public void plainLinesForwardedVerbatimBlankLinesDropped() {
        String logLine1 = "2026-12-05 10:00:00.123 INFO core 启动中";
        String logLine2 = "ordinary line without any leading marker";
        channel = channelFor("r1", "\n\n\n" + logLine1 + "\n\n" + logLine2 + "\n");
        await().atMost(2, TimeUnit.SECONDS).until(() -> !channel.pumpAlive());
        assertEquals("空行丢弃、其余原样转发（事件行带 [supervisor] 前缀，其余不得改动）",
                Arrays.asList(logLine1, logLine2), forwardedLines());
    }

    // ---- runId 不符一律丢弃 ----

    @Test
    public void runIdMismatchedRunAndBootOkDiscardedWithWarn() {
        channel = channelFor("r1",
                "\n" + SOH + "RUN runId=other pid=1 jar=j version=v\n"
                + "\n" + SOH + "BOOT_OK runId=other jar=j version=v bootMs=5\n");
        await().atMost(2, TimeUnit.SECONDS).until(() -> !channel.pumpAlive());
        assertNull(channel.runLineRunId());
        assertNull(channel.bootOkRunId());
        assertEquals(-1L, channel.bootOkAt());
        String log = logText();
        assertTrue("runId 不符要 WARN: " + log, log.contains("WARN"));
        assertTrue("WARN 要指出来路 runId: " + log, log.contains("other"));
    }

    // ---- 畸形行 ----

    @Test
    public void malformedLinesCountedAndLoggedWithKind() {
        channel = channelFor("r1",
                "\n" + SOH + "RUN runId= pid=1 jar=j version=v\n"
                + "\n" + SOH + "BOGUS x=1\n");
        await().atMost(2, TimeUnit.SECONDS).until(() -> channel.malformedCount() == 2);
        String log = logText();
        assertTrue("WARN 要带结构化 kind: " + log, log.contains(MalformedKind.EMPTY_VALUE.name()));
        assertTrue(log.contains(MalformedKind.UNKNOWN_MESSAGE.name()));
        assertFalse("畸形不产生状态", channel.exitLineSeen());
    }

    @Test
    public void malformedRawLineTruncatedInLog() {
        StringBuilder longLine = new StringBuilder(SOH).append("BOGUS x=");
        for (int i = 0; i < 300; i++) {
            longLine.append('x');
        }
        channel = channelFor("r1", "\n" + longLine + "\n");
        await().atMost(2, TimeUnit.SECONDS).until(() -> channel.malformedCount() == 1);
        String log = logText();
        assertTrue("日志要带截断后的原行前缀", log.contains(longLine.substring(0, 200)));
        assertFalse("超长原行不得整行进日志: " + log, log.contains(longLine.toString()));
    }

    @Test
    public void exitShapedMalformedMarkedSeparately() {
        channel = channelFor("r1", "\n" + SOH + "EXIT reason=NOPE code=99 message=x\n");
        await().atMost(2, TimeUnit.SECONDS).until(() -> channel.declaredExitMalformed());
        assertTrue(channel.malformedCount() == 1);
        assertTrue("EXIT 行到过（解析失败也是 core 发出的宣告意图）", channel.exitLineSeen());
        assertNotNull("畸形 EXIT 形行同样开启「宣告后停机超时」计时——这是 core 有意退出却卡死时"
                + "唯一的防挂起防线，不看行能否解析", channel.declaredExitAt());
        assertNull("无完整宣告可依（强杀后按未宣告评估）", channel.declaredExit());
        String log = logText();
        assertTrue("宣告行无法解析要单独可查: " + log, log.contains("宣告行无法解析"));
        assertTrue(log.contains(MalformedKind.UNKNOWN_REASON.name()));
    }

    // ---- 初始态与生命周期 ----

    @Test
    public void initialStateIsNeutral() {
        channel = channelFor("r1", "");
        await().atMost(2, TimeUnit.SECONDS).until(() -> !channel.pumpAlive());
        assertEquals(-1L, channel.lastHeartbeatAt());
        assertEquals(-1L, channel.runPid());
        assertEquals(-1L, channel.bootOkAt());
        assertNull(channel.runLineRunId());
        assertNull(channel.runJar());
        assertNull(channel.bootOkRunId());
        assertFalse(channel.exitLineSeen());
        assertFalse(channel.declaredExitMalformed());
        assertNull(channel.declaredExitAt());
        assertNull(channel.declaredExit());
        assertNull(channel.switchRequest());
        assertEquals(0, channel.malformedCount());
    }

    @Test
    public void eofEndsPumpThread() {
        channel = channelFor("r1", "hello\n");
        await().atMost(2, TimeUnit.SECONDS).until(() -> !channel.pumpAlive());
    }

    @Test
    public void pumpThreadIsDaemonNamedEcatSupervisorPump() {
        channel = channelFor("r1", "");
        // 泵线程的命名契约在 CoreChannel 构造时确定；经兜底查找核对名字与 daemon 标记
        await().atMost(2, TimeUnit.SECONDS).until(() -> findPumpThread() != null || !channel.pumpAlive());
        Thread pump = findPumpThread();
        if (channel.pumpAlive()) {
            assertNotNull(pump);
            assertEquals("ecat-supervisor-pump", pump.getName());
            assertTrue("泵线程必须是 daemon，不阻塞 supervisor 退出", pump.isDaemon());
        }
    }

    // ---- send 与 finish ----

    @Test
    public void sendWritesEncodedControlLineWithNewlineAndFlush() {
        channel = channelFor("r1", "");
        assertTrue(channel.send(ControlLine.stop()));
        assertTrue(channel.send(ControlLine.context("FAILED", "plan-1")));
        assertEquals("STOP\nCONTEXT lastSwitch=FAILED planId=plan-1\n",
                new String(stdinCapture.toByteArray(), StandardCharsets.UTF_8));
    }

    @Test
    public void sendFailureReturnsFalseAndWarns() {
        channel = new CoreChannel("r1", new FailingOutputStream(),
                new ByteArrayInputStream(new byte[0]));
        assertFalse("core 已死时 send 必须返回 false，不抛异常打断停机链", channel.send(ControlLine.stop()));
        assertTrue(logText().contains("WARN"));
    }

    @Test
    public void finishClosesStdinAfterPumpEnds() {
        CloseRecorder stdin = new CloseRecorder();
        channel = new CoreChannel("r1", stdin, new ByteArrayInputStream(new byte[0]));
        channel.finish();
        await().atMost(2, TimeUnit.SECONDS).until(() -> !channel.pumpAlive());
        assertTrue("finish 要关 stdin（core 读到 EOF 自退是孤儿防线）", stdin.closed);
    }

    // ---- 工具 ----

    private CoreChannel channelFor(String runId, String stdoutScript) {
        return new CoreChannel(runId, stdinCapture,
                new ByteArrayInputStream(stdoutScript.getBytes(StandardCharsets.UTF_8)));
    }

    private String logText() {
        return new String(logCapture.toByteArray(), StandardCharsets.UTF_8);
    }

    private List<String> capturedLogLines() {
        List<String> lines = new ArrayList<>();
        // \R 匹配任意行终止符：SupervisorLog 经 println 落平台换行（Windows \r\n），按固定 "\n" 切会留尾 \r
        for (String line : logText().split("\\R", -1)) {
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }

    /** 事件行（[supervisor] 前缀）以外的行 = 原样转发的 core 输出。 */
    private List<String> forwardedLines() {
        List<String> lines = new ArrayList<>();
        for (String line : capturedLogLines()) {
            if (!line.startsWith("[supervisor] ")) {
                lines.add(line);
            }
        }
        return lines;
    }

    private static Thread findPumpThread() {
        Thread[] roots = new Thread[Thread.activeCount() + 8];
        int count = Thread.enumerate(roots);
        for (int i = 0; i < count; i++) {
            if ("ecat-supervisor-pump".equals(roots[i].getName())) {
                return roots[i];
            }
        }
        return null;
    }

    private static String sha256() {
        StringBuilder sb = new StringBuilder(64);
        for (int i = 0; i < 64; i++) {
            sb.append('a');
        }
        return sb.toString();
    }

    /** 写入即断的流：模拟 core 已死、管道已断的 send 路径。 */
    private static class FailingOutputStream extends OutputStream {
        @Override
        public void write(int b) throws IOException {
            throw new IOException("管道已断");
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            throw new IOException("管道已断");
        }
    }

    /** 记录 close 的流：验证 finish 关 stdin。 */
    private static class CloseRecorder extends OutputStream {
        boolean closed;

        @Override
        public void write(int b) {
            // send 测试不经此流
        }

        @Override
        public void close() {
            closed = true;
        }
    }
}
