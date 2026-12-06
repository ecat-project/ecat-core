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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Test;

import com.ecat.core.Supervision.CoreSidecar;
import com.ecat.core.Supervision.CoreSidecarTestAccess;
import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Supervisor.Protocol.Message;
import com.ecat.core.Supervisor.Protocol.ParseResult;
import com.ecat.core.Supervisor.Protocol.ProtocolCodec;

/**
 * EcatCore.main 接线契约：纯 core 形态未知参数在重初始化之前显式拒绝；受护形态启动失败
 * 经守护管道宣告 STARTUP_FAILED 后退 24（RUN 先于宣告落管道）；心跳间隔系统属性的
 * 默认/配置/非法值三态。main 内的退出缝与环境供给缝全部注入替身，surefire fork 不被真退。
 */
public class EcatCoreMainWiringTest {

    private IntConsumer savedExiter;
    private Supplier<Map<String, String>> savedEnvSource;
    private PrintStream savedOut;
    private InputStream savedIn;
    private String savedHbInterval;

    @After
    public void tearDown() throws Exception {
        // 先停 sidecar（中断守护线程、撤销登记）再关控制流、还原系统流，顺序不可换：
        // sidecar 存活时关闭管道会触发 EOF 停机链
        CoreSidecar sidecar = CoreSidecar.current();
        if (sidecar != null) {
            CoreSidecarTestAccess.stop(sidecar);
        }
        if (savedExiter != null) {
            EcatCore.startupExiter = savedExiter;
            savedExiter = null;
        }
        if (savedEnvSource != null) {
            EcatCore.environmentSource = savedEnvSource;
            savedEnvSource = null;
        }
        if (savedOut != null) {
            System.setOut(savedOut);
            savedOut = null;
        }
        if (savedIn != null) {
            System.setIn(savedIn);
            savedIn = null;
        }
        if (savedHbInterval != null) {
            if (savedHbInterval.isEmpty()) {
                System.clearProperty(EcatCore.HB_INTERVAL_PROPERTY);
            } else {
                System.setProperty(EcatCore.HB_INTERVAL_PROPERTY, savedHbInterval);
            }
            savedHbInterval = null;
        }
    }

    @Test
    public void pureCoreMainRejectsUnknownArgumentBeforeAnyReinitialization() {
        // 退出缝替换为哑元：非 UTF-8 环境里 preflight 会走 exitStartupFailure，真 System::exit
        // 会杀掉 surefire fork；哑元让该路径安全返回、用例以「未抛 IAE」显式失败
        savedExiter = EcatCore.startupExiter;
        EcatCore.startupExiter = code -> { };
        try {
            EcatCore.main(new String[] {"-bogus"});
            fail("未知启动参数应在重初始化之前显式拒绝");
        } catch (IllegalArgumentException expected) {
            // 预期路径：参数解析失败原样抛出（纯 core 形态与无守护时代一字不差）
        } finally {
            EcatCore.startupExiter = savedExiter;
            savedExiter = null;
        }
    }

    @Test
    public void protectedMainArgumentFailureDeclaresStartFailedAndExits24() throws Exception {
        ByteArrayOutputStream wire = new ByteArrayOutputStream(64 * 1024);
        PipedOutputStream controlWriter = new PipedOutputStream();
        PipedInputStream controlIn = new PipedInputStream(controlWriter, 4096);
        savedOut = System.out;
        savedIn = System.in;
        System.setOut(new PrintStream(wire, true, "UTF-8"));
        System.setIn(controlIn);

        Map<String, String> env = new HashMap<String, String>();
        env.put("ECAT_SUPERVISOR", "1");
        env.put("ECAT_RUN_ID", "run-main-24");
        savedEnvSource = EcatCore.environmentSource;
        EcatCore.environmentSource = () -> env;

        AtomicInteger exitCode = new AtomicInteger(-1);
        savedExiter = EcatCore.startupExiter;
        EcatCore.startupExiter = exitCode::set;
        try {
            EcatCore.main(new String[] {"-bogus"});
        } finally {
            EcatCore.startupExiter = savedExiter;
            savedExiter = null;
        }

        assertEquals("受护形态启动失败必须退 24", 24, exitCode.get());
        List<Message> messages = parseProtocolLines(new String(wire.toByteArray(), "UTF-8"));
        assertEquals("RUN 必须先于失败宣告落管道", 1, countKind(messages, Message.Run.class));
        List<Message> exits = ofKind(messages, Message.Exit.class);
        assertEquals(1, exits.size());
        Message.Exit exit = (Message.Exit) exits.get(0);
        assertEquals(ExitReason.STARTUP_FAILED, exit.getReason());
        assertEquals(24, exit.getCode());
    }

    @Test
    public void pureCoreArgumentRejectionIsNotPreemptedBySidecarPropertyParsing() {
        // 心跳间隔是受护形态专属配置，解析必须发生在受护判定之后：纯 core 形态下属性非法
        // 不得抢在任何校验之前把进程拖死（此前非法值让纯 core 退 1 且无任何宣告）
        savedHbInterval = System.getProperty(EcatCore.HB_INTERVAL_PROPERTY, "");
        System.setProperty(EcatCore.HB_INTERVAL_PROPERTY, "not-a-number");
        try {
            EcatCore.main(new String[] {"-bogus"});
            fail("未知启动参数应显式拒绝");
        } catch (IllegalArgumentException e) {
            assertTrue("纯 core 形态不得解析受护专属配置，失败原因必须是参数本身: " + e.getMessage(),
                    !e.getMessage().contains(EcatCore.HB_INTERVAL_PROPERTY));
        }
    }

    @Test
    public void heartbeatIntervalDefaultsToTenSecondsWithoutProperty() {
        savedHbInterval = System.getProperty(EcatCore.HB_INTERVAL_PROPERTY, "");
        System.clearProperty(EcatCore.HB_INTERVAL_PROPERTY);

        assertEquals(10_000L, EcatCore.sidecarHeartbeatIntervalMs());
    }

    @Test
    public void heartbeatIntervalParsesConfiguredProperty() {
        savedHbInterval = System.getProperty(EcatCore.HB_INTERVAL_PROPERTY, "");
        System.setProperty(EcatCore.HB_INTERVAL_PROPERTY, "250");

        assertEquals(250L, EcatCore.sidecarHeartbeatIntervalMs());
    }

    @Test
    public void heartbeatIntervalRejectsInvalidPropertyValueLoudly() {
        savedHbInterval = System.getProperty(EcatCore.HB_INTERVAL_PROPERTY, "");
        String[] invalid = {"abc", "0", "-5", "1.5"};
        for (String value : invalid) {
            System.setProperty(EcatCore.HB_INTERVAL_PROPERTY, value);
            try {
                EcatCore.sidecarHeartbeatIntervalMs();
                fail("非法心跳间隔 " + value + " 应显式拒绝");
            } catch (IllegalArgumentException expected) {
                assertTrue(expected.getMessage().contains(EcatCore.HB_INTERVAL_PROPERTY));
            }
        }
    }

    // ==================== 辅助 ====================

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

    private static int countKind(List<Message> messages, Class<? extends Message> kind) {
        return ofKind(messages, kind).size();
    }

    private static List<Message> ofKind(List<Message> messages, Class<? extends Message> kind) {
        List<Message> matched = new ArrayList<Message>();
        for (Message message : messages) {
            if (kind.isInstance(message)) {
                matched.add(message);
            }
        }
        return matched;
    }
}
