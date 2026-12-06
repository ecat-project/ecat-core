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

package com.ecat.core;

import static org.junit.Assert.assertEquals;

import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;

import org.junit.After;
import org.junit.Test;

import com.ecat.core.Supervision.CoreSidecar;
import com.ecat.core.Supervision.CoreSidecarTestAccess;
import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Supervisor.Protocol.Message;
import com.ecat.core.Supervisor.Protocol.ParseResult;
import com.ecat.core.Supervisor.Protocol.ProtocolCodec;

/**
 * EcatCore 启动失败统一出口契约：受护形态先经守护管道宣告 STARTUP_FAILED 再退 24
 * （宣告优先于退出码，supervisor 据此计失败并退避重起）；纯 core 形态只退 24、无宣告。
 */
public class EcatCoreStartupFailureTest {

    private CoreSidecar sidecar;
    private PipedOutputStream controlWriter;
    private IntConsumer savedExiter;

    @After
    public void tearDown() throws Exception {
        if (savedExiter != null) {
            EcatCore.startupExiter = savedExiter;
            savedExiter = null;
        }
        if (sidecar != null) {
            CoreSidecarTestAccess.stop(sidecar);
            sidecar = null;
        }
        if (controlWriter != null) {
            controlWriter.close();
            controlWriter = null;
        }
    }

    @Test
    public void guardedStartupFailureDeclaresStartFailedAndExits24() throws Exception {
        ByteArrayOutputStream wire = new ByteArrayOutputStream(4096);
        controlWriter = new PipedOutputStream();
        PipedInputStream controlIn = new PipedInputStream(controlWriter, 4096);
        sidecar = CoreSidecar.start(supervisorEnv("run-boot-fail"),
                new PrintStream(wire, true, "UTF-8"), controlIn, 60_000);

        AtomicInteger exitCode = new AtomicInteger(-1);
        savedExiter = EcatCore.startupExiter;
        EcatCore.startupExiter = exitCode::set;
        try {
            EcatCore.exitStartupFailure(sidecar, "preflight: 运行环境不合格");
        } finally {
            EcatCore.startupExiter = savedExiter;
            savedExiter = null;
        }

        assertEquals(24, exitCode.get());
        Message.Exit exit = firstExit(wire);
        assertEquals(ExitReason.STARTUP_FAILED, exit.getReason());
        assertEquals(24, exit.getCode());
        assertEquals("preflight: 运行环境不合格", exit.getMessage());
    }

    @Test
    public void unguardedStartupFailureExits24WithoutDeclaration() {
        AtomicInteger exitCode = new AtomicInteger(-1);
        savedExiter = EcatCore.startupExiter;
        EcatCore.startupExiter = exitCode::set;
        try {
            EcatCore.exitStartupFailure(null, "preflight: 运行环境不合格");
        } finally {
            EcatCore.startupExiter = savedExiter;
            savedExiter = null;
        }

        assertEquals(24, exitCode.get());
    }

    // ==================== 辅助 ====================

    private static Map<String, String> supervisorEnv(String runId) {
        Map<String, String> env = new HashMap<String, String>();
        env.put("ECAT_SUPERVISOR", "1");
        env.put("ECAT_RUN_ID", runId);
        return env;
    }

    private static Message.Exit firstExit(ByteArrayOutputStream wire) throws UnsupportedEncodingException {
        for (String line : wire.toString("UTF-8").split("\n", -1)) {
            ParseResult<Message> result = ProtocolCodec.tryParse(line);
            if (result.getKind() == ParseResult.Kind.MESSAGE
                    && result.getValue() instanceof Message.Exit) {
                return (Message.Exit) result.getValue();
            }
        }
        throw new AssertionError("管道里没有 EXIT 宣告");
    }
}
