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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.junit.Assume.assumeTrue;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collections;

import org.junit.Before;
import org.junit.Test;

/**
 * CoreProcess 测试：不起 ecat-core，用 /bin/sh -c 起短命子进程实测三条流的接线——
 * stdout=PIPE（读得到子进程输出）、stdin=PIPE（写得到子进程）、生命周期（waitFor/exitValue/isAlive）
 * 与 kill() 对已退出进程返回退出码。Java 命令本身没法往 stdout 打印（-version/-help 都走 stderr），
 * 故借 sh 探针；非 POSIX 平台按 assume 跳过。
 */
public class CoreProcessTest {

    @Before
    public void assumePosixShell() {
        assumeTrue(new File("/bin/sh").canExecute());
    }

    @Test
    public void stdoutIsPipedAndLifecycleReports() throws Exception {
        CoreProcess process = CoreProcess.start(shProbe("echo pipe-check"), "run-1");
        String out = readAll(process.stdout());
        assertEquals("stdout=PIPE：子进程输出必须可从本进程读回", "pipe-check", out);
        assertTrue(process.waitFor(5000));
        assertFalse(process.isAlive());
        assertEquals(0, process.exitValue());
        assertTrue("已退出的进程再 waitFor 也立即成立", process.waitFor(1));
    }

    @Test
    public void stdinIsPipedToChild() throws Exception {
        CoreProcess process = CoreProcess.start(shProbe("read line && echo got:$line"), "run-1");
        process.stdin().write("STOP\n".getBytes(StandardCharsets.UTF_8));
        process.stdin().flush();
        String out = readAll(process.stdout());
        assertEquals("stdin=PIPE：写入必须到达子进程（STOP 通道的物理前提）", "got:STOP", out);
        assertTrue(process.waitFor(5000));
    }

    @Test
    public void killOnExitedProcessReturnsItsExitCode() throws Exception {
        CoreProcess process = CoreProcess.start(shProbe("exit 0"), "run-1");
        assertTrue(process.waitFor(5000));
        assertEquals("对已退出进程 kill 是无害收尾，返回其退出码", 0, process.kill(200));
    }

    @Test
    public void killStopsLiveProcessWithinGrace() throws Exception {
        CoreProcess process = CoreProcess.start(shProbe("exec sleep 30"), "run-1");
        assertTrue(process.isAlive());
        int code = process.kill(500);
        assertFalse("destroy 后宽限窗内必须退出", process.isAlive());
        assertNotEquals("宽限窗内退出要返回真实退出码（-1 = 仍活）", -1, code);
    }

    @Test
    public void startRejectsMissingRunId() throws Exception {
        CoreLaunchSpec spec = shProbe("exit 0");
        try {
            CoreProcess.start(spec, null);
            fail("runId 为 null 必须抛 NPE");
        } catch (NullPointerException expected) {
            // 契约明确
        }
        try {
            CoreProcess.start(spec, "  ");
            fail("runId 空白必须抛 IAE");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        }
    }

    /**
     * 探针规格：command() 形态固定为 {@code <exe> <opts…> -jar <jar> <args…>}，
     * 借 {@code sh -c '<script>'} 把首段变任意命令（后续 -jar 与 jar 名只是被 sh 忽略的位置参数）。
     */
    private static CoreLaunchSpec shProbe(String script) {
        return CoreLaunchSpec.of("/bin/sh", "supervisor-pipe-probe.jar",
                Arrays.asList("-c", script), Collections.emptyList());
    }

    private static String readAll(InputStream in) throws IOException {
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
        try {
            StringBuilder sb = new StringBuilder();
            String line = reader.readLine();
            while (line != null) {
                if (sb.length() > 0) {
                    sb.append('\n');
                }
                sb.append(line);
                line = reader.readLine();
            }
            return sb.toString();
        } finally {
            reader.close();
        }
    }
}
