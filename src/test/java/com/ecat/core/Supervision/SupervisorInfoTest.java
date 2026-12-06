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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import com.ecat.core.Version.CoreVersionsTestAccess;

/**
 * SupervisorInfo 三种来源契约：纯 core 形态（非受护、ABI=0）、受护未声明 ABI（0=未知）、
 * 受护声明 ABI。版本经 CoreVersions 测试缝注值（无 manifest 的单测环境唯一合法取值路径）。
 */
public class SupervisorInfoTest {

    private CoreSidecar started;
    private PipedOutputStream controlWriter;
    private final ByteArrayOutputStream wire = new ByteArrayOutputStream(16 * 1024);
    private Supplier<String> originalVersionSource;

    @Before
    public void setUp() {
        originalVersionSource = CoreVersionsTestAccess.currentSource();
        CoreVersionsTestAccess.injectSource(() -> "4.1.0");
    }

    @After
    public void tearDown() throws Exception {
        if (started != null) {
            CoreSidecarTestAccess.stop(started);
            started = null;
        }
        if (controlWriter != null) {
            controlWriter.close();
            controlWriter = null;
        }
        CoreVersionsTestAccess.injectSource(originalVersionSource);
    }

    @Test
    public void unsupervisedReportsFalseAbiZeroAndCoreVersion() {
        SupervisorInfo info = SupervisorInfo.current();

        assertFalse("纯 core 形态应报非受护", info.isSupervised());
        assertEquals("非受护形态 ABI 恒 0", 0, info.getSupervisorAbi());
        assertEquals("版本=当前核版本(测试缝值)", "4.1.0", info.getCoreVersion());
    }

    @Test
    public void supervisedWithoutAbiDeclarationReportsZeroUnknown() throws Exception {
        started = CoreSidecar.start(envWithAbi(null), protocolOut(), openControlIn(), 60_000);

        SupervisorInfo info = SupervisorInfo.current();

        assertTrue("受护形态应报受护", info.isSupervised());
        assertEquals("supervisor 未声明 ABI = 0 = 未知(切换请求据此 fail-closed)",
                0, info.getSupervisorAbi());
        assertEquals("4.1.0", info.getCoreVersion());
    }

    @Test
    public void supervisedWithDeclaredAbiReportsTheValue() throws Exception {
        started = CoreSidecar.start(envWithAbi("2"), protocolOut(), openControlIn(), 60_000);

        SupervisorInfo info = SupervisorInfo.current();

        assertTrue(info.isSupervised());
        assertEquals("supervisor 经 ECAT_SUPERVISOR_ABI 声明的值应透出", 2, info.getSupervisorAbi());
    }

    // ==================== 辅助 ====================

    private static Map<String, String> envWithAbi(String abi) {
        Map<String, String> env = new HashMap<String, String>();
        env.put("ECAT_SUPERVISOR", "1");
        env.put("ECAT_RUN_ID", "run-info");
        if (abi != null) {
            env.put("ECAT_SUPERVISOR_ABI", abi);
        }
        return env;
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
}
