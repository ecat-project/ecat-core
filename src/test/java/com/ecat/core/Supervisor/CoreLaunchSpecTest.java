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
import static org.junit.Assume.assumeTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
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
    public void explicitMissingOptsFileFailsWithMustExistMessage() throws IOException {
        // 显式指定 = 要求存在：缺文件拒起且文案必须写明「须存在」（与缺省形态的默认启动相反），
        // 让「配坏了」在日志里一眼可辨，而不是伪装成部署问题
        File jar = temp.newFile("ecat-core.jar");
        String missing = new File(temp.getRoot(), "no-such.opts").getPath();
        try {
            CoreLaunchSpec.forJar(jar.toPath(), explicitEnv(missing));
            fail("显式指定的选项文件缺失必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("异常消息必须带缺失路径: " + expected.getMessage(),
                    expected.getMessage().contains(missing));
            assertTrue("显式缺失的文案必须写明「须存在」: " + expected.getMessage(),
                    expected.getMessage().contains("须存在"));
        }
    }

    @Test
    public void explicitPathWithIllegalCharactersFailsAsLaunchFailure() throws IOException {
        // 路径字符串本身非法（这里用 NUL；Windows 的保留字符同理）时必须仍是 IllegalStateException：
        // loop 只把 ISE 计为启动失败走三振；放任 InvalidPathException 逃出规格源，进程会退 1 被服务管理器重拉
        File jar = temp.newFile("ecat-core.jar");
        String illegal = new File(temp.getRoot(), "bad\u0000path.opts").getPath();
        try {
            CoreLaunchSpec.forJar(jar.toPath(), explicitEnv(illegal));
            fail("显式指定的路径字符串非法必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("异常消息必须说明路径非法: " + expected.getMessage(),
                    expected.getMessage().contains("路径非法"));
        }
    }

    @Test
    public void defaultMissingOptsFileYieldsDefaultSourceWithEmptyOptions() throws IOException {
        // 缺省形态无文件不是失败：core 以 JVM 默认参数启动（来源 DEFAULT、选项空表），
        // 让首次试用守护形态的人不必先读部署文档
        File jar = temp.newFile("ecat-core.jar");
        File deploymentRoot = temp.newFolder("empty-deployment-root");
        String realUserDir = System.getProperty("user.dir");
        System.setProperty("user.dir", deploymentRoot.getAbsolutePath());
        try {
            CoreLaunchSpec spec = CoreLaunchSpec.forJar(jar.toPath(), new HashMap<String, String>());
            assertEquals("缺省无文件必须给空选项（JVM 默认参数）",
                    Collections.emptyList(), spec.getJvmOptions());
            assertEquals(CoreLaunchSpec.OptsSource.DEFAULT, spec.getOptsSource());
            assertEquals("路径必须是部署根 core-java.opts（排障要知道去哪建文件）",
                    new File(deploymentRoot, "core-java.opts").getPath(), spec.getOptsPath());
        } finally {
            System.setProperty("user.dir", realUserDir);
        }
    }

    @Test
    public void explicitOptsFileYieldsFileSourceWithOptions() throws IOException {
        File jar = temp.newFile("ecat-core.jar");
        File opts = temp.newFile("custom.opts");
        Files.write(opts.toPath(), Arrays.asList("-Xmx16m", "# 注释", "-DLOG_DIR=/var/log ecat"),
                StandardCharsets.UTF_8);
        CoreLaunchSpec spec = CoreLaunchSpec.forJar(jar.toPath(), explicitEnv(opts.getPath()));
        assertEquals(Arrays.asList("-Xmx16m", "-DLOG_DIR=/var/log ecat"), spec.getJvmOptions());
        assertEquals(CoreLaunchSpec.OptsSource.FILE, spec.getOptsSource());
        assertEquals("来源路径必须与显式指定一致", opts.getPath(), spec.getOptsPath());
    }

    @Test
    public void explicitOptsPathIsTrimmedBeforeUse() throws IOException {
        // 显式路径裁首尾空白：环境变量经壳配置时易带尾随空格，不裁会把「配对了」读成「文件不存在」
        File jar = temp.newFile("ecat-core.jar");
        File opts = temp.newFile("spaced.opts");
        Files.write(opts.toPath(), Collections.singletonList("-Xss256k"), StandardCharsets.UTF_8);
        Map<String, String> env = explicitEnv("  " + opts.getPath() + "  ");
        CoreLaunchSpec spec = CoreLaunchSpec.forJar(jar.toPath(), env);
        assertEquals("必须按裁剪后的路径读取并记录", opts.getPath(), spec.getOptsPath());
        assertEquals(Arrays.asList("-Xss256k"), spec.getJvmOptions());
    }

    @Test
    public void explicitOptsDirectoryFailsAsNotRegularFile() throws IOException {
        File jar = temp.newFile("ecat-core.jar");
        File dir = temp.newFolder("opts-dir");
        try {
            CoreLaunchSpec.forJar(jar.toPath(), explicitEnv(dir.getPath()));
            fail("显式指定目录必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("目录不是「不存在」而是「不是普通文件」: " + expected.getMessage(),
                    expected.getMessage().contains("不是普通文件"));
            assertTrue(expected.getMessage().contains(dir.getPath()));
        }
    }

    @Test
    public void explicitBrokenSymlinkFailsAsNotRegularFile() throws IOException {
        // 断链 = 路径上有东西但不是可读普通文件：存在性判定不跟随符号链接，
        // 否则断链会被误报成「不存在」，显式形态的拒起保护失效
        File jar = temp.newFile("ecat-core.jar");
        Path target = temp.getRoot().toPath().resolve("missing-target.opts");
        Path link = temp.getRoot().toPath().resolve("broken-link.opts");
        boolean linkCreated;
        try {
            Files.createSymbolicLink(link, target);
            linkCreated = true;
        } catch (IOException | UnsupportedOperationException unsupported) {
            linkCreated = false; // 环境不支持符号链接（Windows 无特权常见）：按仓内先例跳过
        }
        assumeTrue("环境不支持符号链接，断链形态跳过", linkCreated);
        try {
            CoreLaunchSpec.forJar(jar.toPath(), explicitEnv(link.toString()));
            fail("断链必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("断链必须报「不是普通文件」而非「不存在」: " + expected.getMessage(),
                    expected.getMessage().contains("不是普通文件"));
        }
    }

    @Test
    public void defaultOptsFilePresentYieldsFileSource() throws IOException {
        File jar = temp.newFile("ecat-core.jar");
        File deploymentRoot = temp.newFolder("root-with-opts");
        Files.write(new File(deploymentRoot, "core-java.opts").toPath(),
                Collections.singletonList("-Xmx32m"), StandardCharsets.UTF_8);
        String realUserDir = System.getProperty("user.dir");
        System.setProperty("user.dir", deploymentRoot.getAbsolutePath());
        try {
            CoreLaunchSpec spec = CoreLaunchSpec.forJar(jar.toPath(), new HashMap<String, String>());
            assertEquals(CoreLaunchSpec.OptsSource.FILE, spec.getOptsSource());
            assertEquals(Arrays.asList("-Xmx32m"), spec.getJvmOptions());
        } finally {
            System.setProperty("user.dir", realUserDir);
        }
    }

    @Test
    public void defaultOptsPathAsDirectoryFailsAsNotRegularFile() throws IOException {
        // 缺省形态路径上有东西但配坏（目录）同样拒起——配坏了不该被当成「没配」静默默认启动
        File jar = temp.newFile("ecat-core.jar");
        File deploymentRoot = temp.newFolder("root-with-opts-dir");
        assertTrue(new File(deploymentRoot, "core-java.opts").mkdirs());
        String realUserDir = System.getProperty("user.dir");
        System.setProperty("user.dir", deploymentRoot.getAbsolutePath());
        try {
            CoreLaunchSpec.forJar(jar.toPath(), new HashMap<String, String>());
            fail("缺省路径是目录必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("文案必须报「不是普通文件」: " + expected.getMessage(),
                    expected.getMessage().contains("不是普通文件"));
        } finally {
            System.setProperty("user.dir", realUserDir);
        }
    }

    @Test
    public void emptyOrCommentOnlyOptsFileYieldsFileSourceWithZeroOptions() throws IOException {
        // 空文件 / 仅注释 = 来源仍是文件但 0 项（正常形态，日志另有「文件为空」提醒，不在解析层拒起）
        File jar = temp.newFile("ecat-core.jar");
        File empty = temp.newFile("empty.opts");
        CoreLaunchSpec emptySpec = CoreLaunchSpec.forJar(jar.toPath(), explicitEnv(empty.getPath()));
        assertEquals(Collections.emptyList(), emptySpec.getJvmOptions());
        assertEquals(CoreLaunchSpec.OptsSource.FILE, emptySpec.getOptsSource());

        File comments = temp.newFile("comments.opts");
        Files.write(comments.toPath(), Arrays.asList("# 只有注释", "   ", "#b"), StandardCharsets.UTF_8);
        CoreLaunchSpec commentSpec = CoreLaunchSpec.forJar(jar.toPath(), explicitEnv(comments.getPath()));
        assertEquals(Collections.emptyList(), commentSpec.getJvmOptions());
        assertEquals(CoreLaunchSpec.OptsSource.FILE, commentSpec.getOptsSource());
    }

    @Test
    public void utf8BomAtFileStartIsSkipped() throws IOException {
        // Windows 记事本 / PowerShell 5.1 -Encoding utf8 写的文件带 UTF-8 BOM：
        // 必须跳过文件最开头的 3 字节记号，BOM 不得混进首行内容
        File bomComment = temp.newFile("bom-comment.opts");
        Files.write(bomComment.toPath(), "﻿# 注释行\n-Xmx16m\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("BOM 后的注释行必须照常跳过",
                Arrays.asList("-Xmx16m"), CoreLaunchSpec.parseJavaOpts(bomComment.getPath()));

        File bomOption = temp.newFile("bom-option.opts");
        Files.write(bomOption.toPath(), "﻿-Xmx16m\n".getBytes(StandardCharsets.UTF_8));
        assertEquals("BOM 与首个选项同行时选项必须完整还原（不含 U+FEFF）",
                Arrays.asList("-Xmx16m"), CoreLaunchSpec.parseJavaOpts(bomOption.getPath()));
    }

    @Test
    public void bomAfterFirstLineIsContentNotStripped() throws IOException {
        // 只有文件最开头的 BOM 才剥；文件中间出现的 U+FEFF 属于该行内容，照常处理
        File midBom = temp.newFile("mid-bom.opts");
        Files.write(midBom.toPath(), Arrays.asList("# 头注释", "﻿-Dflag"), StandardCharsets.UTF_8);
        assertEquals(Arrays.asList("﻿-Dflag"), CoreLaunchSpec.parseJavaOpts(midBom.getPath()));
    }

    @Test
    public void utf16ByteOrderMarkIsRejectedBeforeDecoding() throws IOException {
        // UTF-16 字节序记号必须在字节层、UTF-8 解码之前拒绝：FF FE 经 UTF-8 解码会变成
        // 替换字符、原始字节丢失，按 UTF-8 读只会得到莫名乱码参数
        byte[][] marks = {
                {(byte) 0xFF, (byte) 0xFE}, // UTF-16LE
                {(byte) 0xFE, (byte) 0xFF}, // UTF-16BE
        };
        for (int i = 0; i < marks.length; i++) {
            File utf16 = temp.newFile("utf16-" + i + ".opts");
            Files.write(utf16.toPath(), marks[i]);
            try {
                CoreLaunchSpec.parseJavaOpts(utf16.getPath());
                fail("UTF-16 字节序记号必须拒绝: " + utf16.getPath());
            } catch (IllegalStateException expected) {
                assertTrue("文案必须提示疑似 UTF-16: " + expected.getMessage(),
                        expected.getMessage().contains("UTF-16"));
                assertTrue("文案必须带路径: " + expected.getMessage(),
                        expected.getMessage().contains(utf16.getPath()));
            }
        }
    }

    /** 显式指定选项文件路径的 env（ECAT_CORE_JAVA_OPTS_FILE → 给定路径）。 */
    private static Map<String, String> explicitEnv(String optsPath) {
        Map<String, String> env = new HashMap<>();
        env.put(OPTS_FILE_ENV, optsPath);
        return env;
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
        // CodeSource 的 file: URL 必须经 URI 规范解码还原完整路径；非 ASCII 目录名同理。
        // URI 取法用 File.toURI()（规范百分号转义）：URI 构造器对盘符路径（不以 / 开头）抛
        // 「Relative path in absolute URI」，Windows 上测试自身先炸、被测行为反而到不了
        File jarFile = new File(temp.getRoot(), "program files/北侠部署/ecat-core-4.1.0.jar");
        URI encoded = jarFile.toURI();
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
        String absentHome = "/nonexistent-java-home";
        System.setProperty("java.home", absentHome);
        try {
            CoreLaunchSpec.forCurrentJar(new HashMap<String, String>());
            fail("java 可执行文件缺失必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            // 期望值按平台推导（分隔符 + java/java.exe）：报错漏拼路径或拼错可执行名都必失败
            boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
            String executable = absentHome + File.separator + "bin" + File.separator
                    + (windows ? "java.exe" : "java");
            assertTrue("异常消息必须带可执行文件路径: " + expected.getMessage(),
                    expected.getMessage().contains(executable));
        } finally {
            System.setProperty("java.home", realJavaHome);
        }
    }
}
