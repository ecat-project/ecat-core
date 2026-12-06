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
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * CoreLaunchSpec 测试：JVM 选项文件解析（每行一个完整选项，不按空白切分）、
 * 缺文件显式炸且消息带路径、env 指定路径优先于默认路径、命令行拼接顺序、
 * 非 jar 运行（单测环境）取不到当前 jar 抛 IllegalStateException。
 */
public class CoreLaunchSpecTest {

    private static final String OPTS_FILE_ENV = "ECAT_CORE_JAVA_OPTS_FILE";

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void optsFileParsedLineByLineKeepingSpacedOptionIntact() throws IOException {
        File opts = temp.newFile("core-java.opts");
        Files.write(opts.toPath(), Arrays.asList(
                "-Xmx16m",
                "   ",
                "",
                "# 这是注释行",
                "  # 带前导空格的注释",
                "-DLOG_DIR=/var/log ecat",
                "  -Xss256k  "), StandardCharsets.UTF_8);
        assertEquals("每行一个选项：带空格的 -D 值必须保持完整一项",
                Arrays.asList("-Xmx16m", "-DLOG_DIR=/var/log ecat", "-Xss256k"),
                CoreLaunchSpec.parseJavaOpts(opts.getPath()));
    }

    @Test
    public void missingOptsFileFailsWithPathInMessage() {
        String missing = new File(temp.getRoot(), "no-such.opts").getPath();
        try {
            CoreLaunchSpec.parseJavaOpts(missing);
            fail("选项文件缺失必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("异常消息必须带缺失路径: " + expected.getMessage(),
                    expected.getMessage().contains(missing));
        }
    }

    @Test
    public void envConfiguredOptsPathWinsOverDefault() {
        Map<String, String> env = new HashMap<>();
        env.put(OPTS_FILE_ENV, "/opt/ecat/conf/java.opts");
        assertEquals("env 指定路径优先", "/opt/ecat/conf/java.opts", CoreLaunchSpec.resolveOptsPath(env));
    }

    @Test
    public void defaultOptsPathIsUserDirCoreJavaOpts() {
        Map<String, String> env = new HashMap<>();
        String expected = System.getProperty("user.dir") + File.separator + "core-java.opts";
        assertEquals(expected, CoreLaunchSpec.resolveOptsPath(env));
        env.put(OPTS_FILE_ENV, "   ");
        assertEquals("空白 env 值视同未配置", expected, CoreLaunchSpec.resolveOptsPath(env));
    }

    @Test
    public void commandAssemblyOrder() {
        CoreLaunchSpec spec = CoreLaunchSpec.of("/usr/bin/java", "/opt/ecat/ecat-core.jar",
                Arrays.asList("-Xmx16m", "-DLOG_DIR=/var/log ecat"),
                Arrays.asList("--port", "8080"));
        assertEquals(Arrays.asList(
                "/usr/bin/java", "-Xmx16m", "-DLOG_DIR=/var/log ecat", "-jar",
                "/opt/ecat/ecat-core.jar", "--port", "8080"),
                spec.command("run-1"));
    }

    @Test
    public void specIsImmutable() {
        CoreLaunchSpec spec = CoreLaunchSpec.of("/usr/bin/java", "/opt/ecat/ecat-core.jar",
                Arrays.asList("-Xmx16m"), Collections.emptyList());
        try {
            spec.getJvmOptions().add("-Xss256k");
            fail("选项列表必须不可变，不允许外部写穿");
        } catch (UnsupportedOperationException expected) {
            // 契约明确
        }
    }

    @Test
    public void commandRejectsMissingRunId() {
        CoreLaunchSpec spec = CoreLaunchSpec.of("/usr/bin/java", "/opt/ecat/ecat-core.jar",
                Collections.emptyList(), Collections.emptyList());
        try {
            spec.command(null);
            fail("runId 为 null 必须抛 NPE");
        } catch (NullPointerException expected) {
            // 契约明确
        }
        try {
            spec.command("  ");
            fail("runId 空白必须抛 IAE");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        }
    }

    @Test
    public void nonJarRuntimeCannotResolveCurrentJar() {
        // 单测经 surefire 引导时代码源是 target/classes 目录（非 jar）——forCurrentJar 必须显式炸，
        // 不静默回退（起错 core 比起不了 core 严重得多）
        try {
            CoreLaunchSpec.forCurrentJar(new HashMap<String, String>());
            fail("非 jar 运行取不到当前 jar 必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("异常消息必须说明 jar 未定位: " + expected.getMessage(),
                    expected.getMessage().contains("jar"));
        }
    }

    @Test
    public void jarPathWithSpacesAndNonAsciiSurvivesResolution() throws Exception {
        // Windows 部署根形如 C:\Program Files\…：sun.java.command 按空白切分首段会被截断（阻断级缺陷），
        // CodeSource 的 file: URL 必须经 URI 规范解码还原完整路径；非 ASCII 目录名同理
        File jarFile = new File(temp.getRoot(), "program files/北侠部署/ecat-core-4.1.0.jar");
        URI encoded = new URI("file", null, jarFile.getAbsolutePath(), null); // 构造器做百分号转义
        assertTrue("前置：构造出的 URI 必须已把空格转义", encoded.getPath().contains("%20")
                || encoded.toString().contains("%20"));

        assertEquals("带空格与非 ASCII 的 jar 路径必须完整还原",
                jarFile.getAbsolutePath(), CoreLaunchSpec.jarFromLocation(Paths.get(encoded)));
    }

    @Test
    public void directoryCodeSourceFailsExplicitly() {
        // 目录运行形态（IDE / 测试）没有可 -jar 的制品：显式炸，不猜
        try {
            CoreLaunchSpec.jarFromLocation(temp.getRoot().toPath());
            fail("目录形态取不到 core jar 必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("异常消息必须带代码源路径: " + expected.getMessage(),
                    expected.getMessage().contains(temp.getRoot().getPath()));
        }
    }

    @Test
    public void missingJavaExecutableFailsWithPath() {
        String realJavaHome = System.getProperty("java.home");
        System.setProperty("java.home", "/nonexistent-java-home");
        try {
            CoreLaunchSpec.forCurrentJar(new HashMap<String, String>());
            fail("java 可执行文件缺失必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("异常消息必须带可执行文件路径: " + expected.getMessage(),
                    expected.getMessage().contains("/nonexistent-java-home/bin/java"));
        } finally {
            System.setProperty("java.home", realJavaHome);
        }
    }
}
