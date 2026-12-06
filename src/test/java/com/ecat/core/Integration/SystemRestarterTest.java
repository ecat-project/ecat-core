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

package com.ecat.core.Integration;

import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.After;
import org.junit.Test;

import com.ecat.core.Supervision.CoreSidecar;
import com.ecat.core.Supervision.CoreSidecarTestAccess;
import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Supervisor.Protocol.Message;
import com.ecat.core.Supervisor.Protocol.ParseResult;
import com.ecat.core.Supervisor.Protocol.ProtocolCodec;

/**
 * SystemRestarter 退出契约测试：重启前先经守护管道宣告退出原因、以配对码退出；
 * 纯 core 形态（无 sidecar）stderr 有一行人话交代。退出缝注入记录器，fork 不会被杀死。
 */
public class SystemRestarterTest {

    private CoreSidecar sidecar;
    private PipedOutputStream controlWriter;
    private final ByteArrayOutputStream wire = new ByteArrayOutputStream(64 * 1024);
    private PrintStream originalErr;

    @After
    public void tearDown() throws Exception {
        if (sidecar != null) {
            CoreSidecarTestAccess.stop(sidecar);
            sidecar = null;
        }
        if (controlWriter != null) {
            controlWriter.close();
            controlWriter = null;
        }
        if (originalErr != null) {
            System.setErr(originalErr);
            originalErr = null;
        }
    }

    @Test
    public void guardedRestartDeclaresReasonAndExitsWithPairedCode() throws Exception {
        controlWriter = new PipedOutputStream();
        PipedInputStream controlIn = new PipedInputStream(controlWriter, 4096);
        sidecar = CoreSidecar.start(supervisorEnv("run-restart"),
                new PrintStream(wire, true, "UTF-8"), controlIn, 60_000);

        AtomicInteger exitCode = new AtomicInteger(-1);
        // 倒计时睡眠缝注入立即返回替身：验证宣告与配对码接线，不真等 1 秒墙钟
        SystemRestarter restarter = new SystemRestarter(exitCode::set, millis -> { });
        restarter.scheduleRestart(ExitReason.SWITCH_CORE, 1);

        await().atMost(5, TimeUnit.SECONDS).untilAtomic(exitCode,
                equalTo(ExitReason.SWITCH_CORE.code()));
        Message.Exit exit = firstExit();
        assertEquals(ExitReason.SWITCH_CORE, exit.getReason());
        assertEquals(ExitReason.SWITCH_CORE.code(), exit.getCode());
    }

    @Test
    public void performRestartWithOccupiedDeclarationExplainsAndStillExits() throws Exception {
        controlWriter = new PipedOutputStream();
        PipedInputStream controlIn = new PipedInputStream(controlWriter, 4096);
        sidecar = CoreSidecar.start(supervisorEnv("run-occupied"),
                new PrintStream(wire, true, "UTF-8"), controlIn, 60_000);
        // 首写已被占据（如 EOF 停机链先宣告，重启倒计时随后到点）
        assertTrue(sidecar.declareExit(ExitReason.SHUTDOWN_REQUESTED, "先写占位"));

        ByteArrayOutputStream err = new ByteArrayOutputStream();
        originalErr = System.err;
        System.setErr(new PrintStream(err, true, "UTF-8"));
        AtomicInteger exitCode = new AtomicInteger(-1);
        try {
            new SystemRestarter(exitCode::set).performRestart();
        } finally {
            System.setErr(originalErr);
            originalErr = null;
        }

        assertEquals(ExitReason.RESTART_REQUESTED.code(), exitCode.get());
        String text = err.toString("UTF-8");
        assertTrue("应说明宣告已被先写占据: " + text, text.contains("已被先写占据"));
        assertTrue(text.contains("RESTART_REQUESTED"));
        assertFalse("有 sidecar 时不得谎称无 supervisor 接管: " + text, text.contains("无 supervisor 接管"));
    }

    @Test
    public void performRestartWithoutSidecarExits21AndExplainsOnStderr() throws Exception {
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        originalErr = System.err;
        System.setErr(new PrintStream(err, true, "UTF-8"));

        AtomicInteger exitCode = new AtomicInteger(-1);
        new SystemRestarter(exitCode::set).performRestart();

        System.setErr(originalErr);
        originalErr = null;

        assertEquals(ExitReason.RESTART_REQUESTED.code(), exitCode.get());
        String text = err.toString("UTF-8");
        assertTrue("应有人话交代无 supervisor 接管: " + text, text.contains("重启请求"));
        assertTrue(text.contains("RESTART_REQUESTED"));
        assertTrue(text.contains("21"));
        assertTrue(text.contains("--supervisor"));
    }

    @Test
    public void legacyIntOverloadDelegatesToRestartRequested() {
        final AtomicReference<ExitReason> seenReason = new AtomicReference<>();
        final AtomicInteger seenDelay = new AtomicInteger(-1);
        SystemRestarter restarter = new SystemRestarter(code -> { }) {
            @Override
            public void scheduleRestart(ExitReason reason, int delaySeconds) {
                seenReason.set(reason);
                seenDelay.set(delaySeconds);
            }
        };

        restarter.scheduleRestart(7);

        assertEquals(ExitReason.RESTART_REQUESTED, seenReason.get());
        assertEquals(7, seenDelay.get());
    }

    @Test
    public void delayOutsideBoundsRejectedLoudly() {
        SystemRestarter restarter = new SystemRestarter(code -> { });
        int[] invalid = {0, 301, -5};
        for (int delay : invalid) {
            try {
                restarter.scheduleRestart(delay);
                fail("延迟 " + delay + " 应显式拒绝");
            } catch (IllegalArgumentException e) {
                // 预期路径
            }
            try {
                restarter.scheduleRestart(ExitReason.SWITCH_CORE, delay);
                fail("带原因的延迟 " + delay + " 应显式拒绝");
            } catch (IllegalArgumentException e) {
                // 预期路径
            }
        }
    }

    // ==================== 辅助 ====================

    private static Map<String, String> supervisorEnv(String runId) {
        Map<String, String> env = new HashMap<String, String>();
        env.put("ECAT_SUPERVISOR", "1");
        env.put("ECAT_RUN_ID", runId);
        return env;
    }

    private Message.Exit firstExit() throws UnsupportedEncodingException {
        for (String line : wire.toString("UTF-8").split("\n", -1)) {
            ParseResult<Message> result = ProtocolCodec.tryParse(line);
            if (result.getKind() == ParseResult.Kind.MESSAGE
                    && result.getValue() instanceof Message.Exit) {
                return (Message.Exit) result.getValue();
            }
        }
        fail("管道里没有 EXIT 宣告");
        return null; // 不可达：fail 会中断
    }
}
