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
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/**
 * SupervisorLog 测试：行格式（[supervisor] + ISO 本地时间 + 级别 + 消息）、三级方法、
 * 输出流注入（测试缝）、原样转发（无前缀）、多行消息压平（日志行必须单行）。
 */
public class SupervisorLogTest {

    private ByteArrayOutputStream capture;

    @Before
    public void injectOutput() throws UnsupportedEncodingException {
        capture = new ByteArrayOutputStream();
        SupervisorLog.setOutput(new PrintStream(capture, true, StandardCharsets.UTF_8.name()));
    }

    @After
    public void restoreOutput() {
        SupervisorLog.setOutput(null);
    }

    @Test
    public void infoLineMatchesFormat() {
        SupervisorLog.info("core 已启动 runId=r1");
        List<String> lines = capturedLines();
        assertEquals(1, lines.size());
        // ISO 本地时间的小数秒可有可无（纳秒为 0 时 ISO_LOCAL_DATE_TIME 省略小数部分）
        assertTrue("行格式不符: " + lines.get(0),
                lines.get(0).matches("\\[supervisor\\] \\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)? INFO core 已启动 runId=r1"));
    }

    @Test
    public void warnAndErrorCarryTheirLevels() {
        SupervisorLog.warn("心跳超时");
        SupervisorLog.error("core 强杀无效");
        List<String> lines = capturedLines();
        assertEquals(2, lines.size());
        assertTrue(lines.get(0).contains(" WARN 心跳超时"));
        assertTrue(lines.get(1).contains(" ERROR core 强杀无效"));
    }

    @Test
    public void forwardedLineIsRawWithoutPrefix() {
        SupervisorLog.forward("2026-12-05 10:00:00.123 INFO core 普通日志行");
        List<String> lines = capturedLines();
        assertEquals(1, lines.size());
        assertEquals("转发必须原样、不带 [supervisor] 前缀",
                "2026-12-05 10:00:00.123 INFO core 普通日志行", lines.get(0));
    }

    @Test
    public void multilineMessageIsFlattenedToSingleLine() {
        SupervisorLog.info("第一行\n第二行");
        List<String> lines = capturedLines();
        assertEquals("日志行必须单行：消息内换行要压平", 1, lines.size());
        assertTrue(lines.get(0).endsWith("第一行\\n第二行"));
    }

    @Test
    public void outputGoesToInjectedStreamOnly() {
        SupervisorLog.info("落点检查");
        assertFalse("注入流必须吃到输出", capturedLines().isEmpty());
    }

    private List<String> capturedLines() {
        List<String> lines = new ArrayList<>();
        // \R 匹配任意行终止符：SupervisorLog 经 println 落平台换行（Windows \r\n），按固定 "\n" 切会留尾 \r
        for (String line : new String(capture.toByteArray(), StandardCharsets.UTF_8).split("\\R", -1)) {
            if (!line.isEmpty()) {
                lines.add(line);
            }
        }
        return lines;
    }
}
