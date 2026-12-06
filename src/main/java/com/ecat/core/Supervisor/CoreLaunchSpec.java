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

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import lombok.Getter;

/**
 * core 子进程的启动规格（不可变）：java 可执行、core jar、JVM 选项、透传参数。
 * 解析失败的每一项都在构造期显式炸（消息带路径）——起错 core 比起不了 core 严重得多，
 * 静默回退任何一项都会把「配置错了」伪装成「配置对了」。
 *
 * <p>P0 部署事实：core jar = supervisor 自身所在 jar（单 jar 双角色，无独立 core 包）；
 * JVM 选项在部署根 {@code core-java.opts}（服务管理器 unit / NSSM 不承载 core 的 JVM 参数，
 * 改选项不动服务配置）。jar 定位走自身 CodeSource（URL→URI→Path 规范解码）——
 * {@code sun.java.command} 是空格拼接的展示串，{@code C:\Program Files\…} 这类带空格路径
 * 会在首个空白处截断，绝不能作为路径来源。
 */
@Getter
public final class CoreLaunchSpec {

    /** env 里指定 JVM 选项文件路径的键；缺省落到部署根（user.dir）core-java.opts。 */
    static final String OPTS_FILE_ENV = "ECAT_CORE_JAVA_OPTS_FILE";

    /** supervisor 进程的入口标记：其后参数全部透传给 core。 */
    private static final String SUPERVISOR_FLAG = "--supervisor";

    private final String javaExecutable;
    private final String jar;
    private final List<String> jvmOptions;
    private final List<String> coreArgs;

    private CoreLaunchSpec(String javaExecutable, String jar, List<String> jvmOptions, List<String> coreArgs) {
        this.javaExecutable = Objects.requireNonNull(javaExecutable, "javaExecutable");
        this.jar = Objects.requireNonNull(jar, "jar");
        this.jvmOptions = Collections.unmodifiableList(new ArrayList<>(jvmOptions));
        this.coreArgs = Collections.unmodifiableList(new ArrayList<>(coreArgs));
    }

    /** 包内工厂：测试直接指定各项；生产装配固定走 {@link #forCurrentJar(Map)}。 */
    static CoreLaunchSpec of(String javaExecutable, String jar, List<String> jvmOptions, List<String> coreArgs) {
        return new CoreLaunchSpec(javaExecutable, jar, jvmOptions, coreArgs);
    }

    /**
     * 从 supervisor 自身的运行环境推导启动规格：java 取当前 java.home（同一套 JDK，部署件
     * 不自带运行时）、jar 取 supervisor 自身所在 jar、JVM 选项取选项文件、coreArgs 取
     * {@code --supervisor} 之后的透传参数。
     */
    public static CoreLaunchSpec forCurrentJar(Map<String, String> env) {
        return of(resolveJavaExecutable(), resolveCurrentJar(),
                parseJavaOpts(resolveOptsPath(env)), resolveCoreArgs());
    }

    /**
     * 从指针的当前 jar 推导启动规格（§4.5 每轮启动规格取自指针）：java 取当前 java.home、
     * JVM 选项取选项文件（规则与 {@link #forCurrentJar(Map)} 一字不差）、coreArgs 取
     * {@code --supervisor} 之后的透传参数，仅 jar 来自调用方（指针 current）。jar 必须存在且
     * 是 .jar 文件——指针翻转后下一轮自动用新 jar；新 jar 中途被删属真实故障，构造期显式炸
     * 带路径，让 loop 走启动失败计数，绝不静默回落旧 jar（起哪个 jar 是指针的裁决权）。
     */
    public static CoreLaunchSpec forJar(Path jar, Map<String, String> env) {
        Path normalized = jar.toAbsolutePath().normalize();
        if (!normalized.getFileName().toString().endsWith(".jar")) {
            throw new IllegalStateException("指针 current 不是 jar 文件: " + normalized);
        }
        if (!Files.isRegularFile(normalized)) {
            throw new IllegalStateException("指针 current 指向的 jar 不存在: " + normalized);
        }
        return of(resolveJavaExecutable(), normalized.toString(),
                parseJavaOpts(resolveOptsPath(env)), resolveCoreArgs());
    }

    /**
     * 进程命令行：{@code java <opts…> -jar <jar> <coreArgs…>}。runId 不进命令行——
     * 它经环境变量注入（{@link CoreProcess#start}），但命令构建与身份注入是同一次启动的两半，
     * 在构建处先把身份键把关，防止两处对 runId 的校验漂移。
     */
    public List<String> command(String runId) {
        if (runId == null) {
            throw new NullPointerException("runId 不能为 null：core 的受护契约以它为身份");
        }
        if (runId.trim().isEmpty()) {
            throw new IllegalArgumentException("runId 不能为空白: \"" + runId + "\"");
        }
        List<String> command = new ArrayList<>(2 + jvmOptions.size() + coreArgs.size());
        command.add(javaExecutable);
        command.addAll(jvmOptions);
        command.add("-jar");
        command.add(jar);
        command.addAll(coreArgs);
        return command;
    }

    // ---- 解析（包内可见的分步缝，供单测逐段验证） ----

    /**
     * 选项文件路径：env 指定优先；缺省（或空白）落到部署根 core-java.opts。
     */
    static String resolveOptsPath(Map<String, String> env) {
        String configured = env.get(OPTS_FILE_ENV);
        if (configured != null && !configured.trim().isEmpty()) {
            return configured;
        }
        return System.getProperty("user.dir") + File.separator + "core-java.opts";
    }

    /**
     * 逐行解析 JVM 选项文件：一行一个完整选项——只去首尾空白、跳过空行与 # 注释行，
     * 绝不按空白再切分（{@code -DLOG_DIR=/var/log ecat} 这类带空格的值必须完整成一个参数，
     * 切开了就变成两个互不相干的 JVM 参数）。文件缺失 / 不可读显式炸并带路径。
     */
    static List<String> parseJavaOpts(String path) {
        File file = new File(path);
        if (!file.isFile()) {
            throw new IllegalStateException("core JVM 选项文件不存在: " + path
                    + "（部署根须有 core-java.opts，或用 " + OPTS_FILE_ENV + " 指定）");
        }
        List<String> options = new ArrayList<>();
        try (BufferedReader reader = new BufferedReader(
                new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                options.add(trimmed);
            }
        } catch (IOException e) {
            throw new IllegalStateException("读取 core JVM 选项文件失败: " + path + ": " + e.getMessage(), e);
        }
        return options;
    }

    /** java 可执行 = 当前 java.home/bin/java[.exe]；不存在显式炸（用缺失的运行时起 core 必死得莫名其妙）。 */
    private static String resolveJavaExecutable() {
        String executable = System.getProperty("java.home") + File.separator + "bin" + File.separator
                + (isWindows() ? "java.exe" : "java");
        if (!new File(executable).isFile()) {
            throw new IllegalStateException("java 可执行文件不存在: " + executable
                    + "（java.home=" + System.getProperty("java.home") + "）");
        }
        return executable;
    }

    /**
     * 当前 jar = supervisor 自身所在 jar（P0：安装件自身即 core jar）：按自身 CodeSource 定位
     * （与引导层 {@code SupervisorBootstrap} 同法）。{@code -jar} 形态下 CodeSource 就是安装 jar；
     * 目录形态（IDE / 测试）没有可 {@code -jar} 的制品，显式炸。路径不经空白切分，URL→URI→Path
     * 规范解码，{@code C:\Program Files\…} 与非 ASCII 目录名原样还原。
     */
    private static String resolveCurrentJar() {
        URI location;
        try {
            location = CoreLaunchSpec.class.getProtectionDomain().getCodeSource().getLocation().toURI();
        } catch (SecurityException | URISyntaxException | IllegalArgumentException broken) {
            throw new IllegalStateException("无法定位 supervisor 自身代码源（core jar = 安装件自身）: " + broken, broken);
        }
        return jarFromLocation(Paths.get(location));
    }

    /** 包内缝：从代码源位置解析 core jar 绝对路径；非 jar（目录形态）显式炸并带路径。 */
    static String jarFromLocation(Path location) {
        Path normalized = location.toAbsolutePath().normalize();
        if (!normalized.getFileName().toString().endsWith(".jar")) {
            throw new IllegalStateException("当前代码源不是 jar（目录运行形态取不到 core jar，"
                    + "core jar = 安装件自身）: " + normalized);
        }
        return normalized.toString();
    }

    /**
     * 透传参数 = {@code --supervisor} 之后的参数（core 的业务参数跟在入口标记后，supervisor
     * 原样转交，不解释）。标记缺失时为空表——引导层只在 {@code --supervisor} 形态进本类，
     * 无标记无透传是定义内的空集，不是异常。
     */
    private static List<String> resolveCoreArgs() {
        String command = System.getProperty("sun.java.command");
        if (command == null) {
            return Collections.emptyList();
        }
        String[] tokens = command.trim().split(" ");
        List<String> coreArgs = new ArrayList<>();
        boolean afterFlag = false;
        for (int i = 1; i < tokens.length; i++) {
            String token = tokens[i].trim();
            if (token.isEmpty()) {
                continue;
            }
            if (afterFlag) {
                coreArgs.add(token);
            } else if (SUPERVISOR_FLAG.equals(token)) {
                afterFlag = true;
            }
        }
        return coreArgs;
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    @Override
    public String toString() {
        return "CoreLaunchSpec{jar=" + jar + ", jvmOptions=" + jvmOptions + ", coreArgs=" + coreArgs + "}";
    }
}
