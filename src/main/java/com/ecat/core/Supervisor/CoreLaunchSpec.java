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
import java.io.PushbackInputStream;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import lombok.AccessLevel;
import lombok.Getter;

/**
 * core 子进程的启动规格（不可变）：java 可执行、core jar、JVM 选项、透传参数。
 * 解析失败的每一项都在构造期显式炸（消息带路径）——起错 core 比起不了 core 严重得多，
 * 静默回退任何一项都会把「配置错了」伪装成「配置对了」。
 *
 * <p>P0 部署事实：core jar = supervisor 自身所在 jar（单 jar 双角色，无独立 core 包）；
 * JVM 选项文件在部署根 {@code core-java.opts}（服务管理器 unit / NSSM 不承载 core 的 JVM 参数，
 * 改选项不动服务配置）；缺省位置无此文件且未显式指定 = core 以 JVM 默认参数启动，不是失败
 * （显式指定了路径而文件缺失或不是普通文件才拒起，取参规则见 {@link #fromEnvironment}）。
 * jar 定位走自身 CodeSource（URL→URI→Path 规范解码）——
 * {@code sun.java.command} 是空格拼接的展示串，{@code C:\Program Files\…} 这类带空格路径
 * 会在首个空白处截断，绝不能作为路径来源。
 *
 * <p>选项来源（随规格走——规格对象回答的就是「这次启动用了什么参数、从哪来」）：
 * FILE = 来自选项文件；DEFAULT = 未显式指定且缺省位置无文件（core 以 JVM 默认参数启动）；
 * DIRECT = 测试缝直接指定选项、未经解析流程（生产装配不可达，来源日志遇到即抛）。
 */
@Getter
public final class CoreLaunchSpec {

    /** 选项来源三档（嵌套于规格对象——来源随规格走，是「从哪来」的唯一答案）。 */
    enum OptsSource { FILE, DEFAULT, DIRECT }

    /** env 里指定 JVM 选项文件路径的键；缺省落到部署根（user.dir）core-java.opts。 */
    static final String OPTS_FILE_ENV = "ECAT_CORE_JAVA_OPTS_FILE";

    /** supervisor 进程的入口标记：其后参数全部透传给 core。 */
    private static final String SUPERVISOR_FLAG = "--supervisor";

    private final String javaExecutable;
    private final String jar;
    private final List<String> jvmOptions;
    private final List<String> coreArgs;
    /** 选项来源与解析所查路径（DIRECT 形态路径为空串）：来源日志与排障的真相源。 */
    @Getter(AccessLevel.PACKAGE)
    private final OptsSource optsSource;
    @Getter(AccessLevel.PACKAGE)
    private final String optsPath;

    private CoreLaunchSpec(String javaExecutable, String jar, List<String> jvmOptions, List<String> coreArgs,
            OptsSource optsSource, String optsPath) {
        this.javaExecutable = Objects.requireNonNull(javaExecutable, "javaExecutable");
        this.jar = Objects.requireNonNull(jar, "jar");
        this.jvmOptions = Collections.unmodifiableList(new ArrayList<>(jvmOptions));
        this.coreArgs = Collections.unmodifiableList(new ArrayList<>(coreArgs));
        this.optsSource = Objects.requireNonNull(optsSource, "optsSource");
        this.optsPath = Objects.requireNonNull(optsPath, "optsPath");
    }

    /** 包内工厂：测试直接指定各项（来源 DIRECT，未经解析流程）；生产装配固定走 {@link #forJar(Path, Map)}。 */
    static CoreLaunchSpec of(String javaExecutable, String jar, List<String> jvmOptions, List<String> coreArgs) {
        return of(javaExecutable, jar, jvmOptions, coreArgs, OptsSource.DIRECT, "");
    }

    /**
     * 唯一装配点（生产工厂与日志单测共用）：生产工厂经它把解析结果（来源 + 所查路径）随规格走，
     * 来源日志据此分档；四参测试缝落 DIRECT，让「未经解析的规格」在生产装配里显式可辨。
     */
    static CoreLaunchSpec of(String javaExecutable, String jar, List<String> jvmOptions, List<String> coreArgs,
            OptsSource optsSource, String optsPath) {
        return new CoreLaunchSpec(javaExecutable, jar, jvmOptions, coreArgs, optsSource, optsPath);
    }

    /**
     * 从 supervisor 自身的运行环境推导启动规格：java 取当前 java.home（同一套 JDK，部署件
     * 不自带运行时）、jar 取 supervisor 自身所在 jar、JVM 选项取选项文件、coreArgs 取
     * {@code --supervisor} 之后的透传参数。
     */
    public static CoreLaunchSpec forCurrentJar(Map<String, String> env) {
        return fromEnvironment(resolveJavaExecutable(), resolveCurrentJar(), env, resolveCoreArgs());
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
        return fromEnvironment(resolveJavaExecutable(), normalized.toString(), env, resolveCoreArgs());
    }

    /**
     * 选项解析全流程（取参规则）：查路径 → 判有无 → 读文件剥 BOM / 拒 UTF-16 → 来源随规格走。
     * 三种形态：显式指定缺失拒起（显式指定就是要求存在）；缺省位置无文件按默认启动（不是失败，
     * 首次试用守护形态零门槛）；路径上有东西但不是可读普通文件一律拒起（目录 / 断链 = 配坏，
     * 缺省形态配坏同样拒起——配坏了不该被当成「没配」静默默认启动）。每轮解析失败显式炸带路径，
     * 让 loop 按启动失败计数三振，绝不静默用旧规格。
     */
    private static CoreLaunchSpec fromEnvironment(String javaExecutable, String jar,
            Map<String, String> env, List<String> coreArgs) {
        String optsPath = resolveOptsPath(env);
        Path optsFile;
        try {
            optsFile = Paths.get(optsPath);
        } catch (InvalidPathException e) {
            // 路径字符串本身非法（NUL / Windows 保留字符）同样按启动失败处理：这一步若抛出别的异常类型，
            // loop 不会把它计入三振，进程会退 1 被服务管理器重拉——与「配坏了就该停下等人」相悖。
            // 路径里的控制字符不原样进日志（会污染日志行），替换为 ? 后显示
            throw new IllegalStateException("core JVM 选项文件路径非法（" + e.getReason() + "）: "
                    + optsPath.replaceAll("\\p{Cntrl}", "?"), e);
        }
        OptsSource source = OptsSource.DEFAULT;
        List<String> options = Collections.emptyList();
        if (Files.exists(optsFile, LinkOption.NOFOLLOW_LINKS)) {
            // 存在性判定不跟随符号链接（断链算「有东西」）；普通文件判定跟随链接（链接到文件的选项文件可用）
            if (!Files.isRegularFile(optsFile)) {
                throw new IllegalStateException("core JVM 选项文件不是普通文件: " + optsPath);
            }
            options = parseJavaOpts(optsPath);
            source = OptsSource.FILE;
        } else if (explicitlyConfigured(env)) {
            throw new IllegalStateException("core JVM 选项文件不存在: " + optsPath
                    + "（已由 " + OPTS_FILE_ENV + " 指定，须存在）");
        }
        return of(javaExecutable, jar, options, coreArgs, source, optsPath);
    }

    /** env 是否显式指定了选项文件路径：非空白才算指定，全空白视同未设置（与 resolveOptsPath 同判据）。 */
    private static boolean explicitlyConfigured(Map<String, String> env) {
        String configured = env.get(OPTS_FILE_ENV);
        return configured != null && !configured.trim().isEmpty();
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
     * 选项文件路径：env 指定优先（裁首尾空白——壳配置环境变量时易带尾随空格，不裁会把
     * 「配对了」读成「文件不存在」）；缺省（或空白）落到部署根 core-java.opts。
     */
    static String resolveOptsPath(Map<String, String> env) {
        String configured = env.get(OPTS_FILE_ENV);
        if (configured != null && !configured.trim().isEmpty()) {
            return configured.trim();
        }
        return System.getProperty("user.dir") + File.separator + "core-java.opts";
    }

    /**
     * 逐行解析 JVM 选项文件：一行一个完整选项——只去首尾空白、跳过空行与 # 注释行，
     * 绝不按空白再切分（{@code -DLOG_DIR=/var/log ecat} 这类带空格的值必须完整成一个参数，
     * 切开了就变成两个互不相干的 JVM 参数）。文件缺失 / 不可读显式炸并带路径。
     *
     * <p>字节序记号在字节层、UTF-8 解码之前判定（{@code FF FE} 经 UTF-8 解码会变成替换字符、
     * 原始字节丢失）：UTF-16 记号显式拒绝并提示改存 UTF-8（PowerShell 5.1 的 {@code >} 重定向
     * 缺省即 UTF-16，报出原因才可自救）；UTF-8 BOM 只在文件最开头剥一次，文件中间出现的
     * U+FEFF 属于该行内容，照常处理。
     */
    static List<String> parseJavaOpts(String path) {
        List<String> options = new ArrayList<>();
        try (PushbackInputStream raw = new PushbackInputStream(new FileInputStream(path), 3)) {
            byte[] head = new byte[3];
            int headLen = 0;
            int read;
            while (headLen < 3 && (read = raw.read(head, headLen, 3 - headLen)) > 0) {
                headLen += read;
            }
            int first = headLen > 0 ? head[0] & 0xFF : -1;
            int second = headLen > 1 ? head[1] & 0xFF : -1;
            if ((first == 0xFF && second == 0xFE) || (first == 0xFE && second == 0xFF)) {
                throw new IllegalStateException("core JVM 选项文件不是 UTF-8 编码（疑似 UTF-16），"
                        + "请存为 UTF-8: " + path);
            }
            boolean utf8Bom = headLen == 3 && first == 0xEF && second == 0xBB && (head[2] & 0xFF) == 0xBF;
            if (!utf8Bom && headLen > 0) {
                raw.unread(head, 0, headLen); // 记号不是 BOM：已读字节退回，交解码器原样读
            }
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(raw, StandardCharsets.UTF_8));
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

    /**
     * 单项选项的日志打码视图（与 toString 共用，防两处规则漂移）：{@code -X} 开头且不含空白的项
     * 原样（排障最常看的内存类参数可读）；其余含 {@code =} 的项只显示第一个 {@code =} 之前、
     * 值替换为 {@code ***}（参数值里可能带口令，日志不得成为泄漏面；带空格的一行多选项与
     * {@code -XX:OnError=} 命令串都经此遮值）；不含 {@code =} 的旗标项原样。
     * 不按键名做白名单，避免启发式规则。
     */
    static String maskOptionForLog(String option) {
        if (option.startsWith("-X") && !containsWhitespace(option)) {
            return option;
        }
        int eq = option.indexOf('=');
        return eq >= 0 ? option.substring(0, eq) + "=***" : option;
    }

    /** 打码后的选项列表视图：来源日志行与 toString 用（口令类值不进任何日志面）。 */
    List<String> maskedOptionsForLog() {
        List<String> masked = new ArrayList<>(jvmOptions.size());
        for (String option : jvmOptions) {
            masked.add(maskOptionForLog(option));
        }
        return masked;
    }

    private static boolean containsWhitespace(String option) {
        for (int i = 0; i < option.length(); i++) {
            if (Character.isWhitespace(option.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    @Override
    public String toString() {
        return "CoreLaunchSpec{jar=" + jar + ", jvmOptions=" + maskedOptionsForLog()
                + ", coreArgs=" + coreArgs + "}";
    }
}
