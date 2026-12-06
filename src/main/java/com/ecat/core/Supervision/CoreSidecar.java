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

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;

import com.ecat.core.EcatCore;
import com.ecat.core.Supervisor.Protocol.ControlLine;
import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Supervisor.Protocol.Message;
import com.ecat.core.Supervisor.Protocol.ParseResult;
import com.ecat.core.Supervisor.Protocol.ProtocolCodec;

/**
 * 受护模式代理（core 进程内）：supervisor 以 {@code ECAT_SUPERVISOR=1} + {@code ECAT_RUN_ID}
 * 启动 core 时，本类承包协议侧全部事务——启动即报 RUN、心跳线程定时 HB、stdin 读线程处置
 * STOP / EOF / CONTEXT、退出前宣告 EXIT（首写胜出）、启动序列走完写 BOOT_OK、
 * 受理升级切换请求写 SWITCH（P2）。启动时从环境变量 {@code ECAT_SUPERVISOR_ABI}
 * 读入 supervisor 声明的 ABI（未声明 = 0 = 未知）。
 *
 * <p>纯 core 形态（env 无 {@code ECAT_SUPERVISOR=1}）{@link #start} 返回 null，
 * 进程行为与无守护时代一字不差；受护但缺 runId 抛 {@link IllegalStateException}
 * （契约不完整不兜底，由调用方显式退 24）。
 *
 * <p>协议行以「换行 + 行首 \u0001 + 换行」整行写出（保证行首），与 logback 控制台等
 * System.out 写方共存；stderr 只用于 sidecar 自身的异常交代（守护通道故障时读者可能已死）。
 *
 * <p>依赖面受 ArchUnit 规则三约束：只许依赖协议类型与包根 {@link EcatCore}。
 */
public final class CoreSidecar {

    private static final String SUPERVISOR_ENV = "ECAT_SUPERVISOR";
    private static final String RUN_ID_ENV = "ECAT_RUN_ID";

    /**
     * 运行中 supervisor 声明的自身 ABI（supervisor 启动 core 时写入的整数）。
     * 未声明 = 未知 = 0（旧代 supervisor 无此能力的合法边界）；声明了但非正整数 =
     * supervisor 契约违约，启动显式失败（把违约静默当未知会把坏实现放进切换链）。
     */
    private static final String ABI_ENV = "ECAT_SUPERVISOR_ABI";

    /** 非 jar 运行（单测 / IDE classes 直启）无 manifest，版本合法不可得时的显式常量。 */
    private static final String DEV_VERSION = "dev";

    /** 当前进程的 sidecar；{@link #declare} 经它找到宣告对象（静态 volatile）。 */
    private static volatile CoreSidecar current;

    private final String runId;
    private final long pid;
    private final String jar;
    private final String version;
    private final PrintStream protocolOut;
    private final InputStream controlIn;
    private final long hbIntervalMs;
    private final Runnable shutdownAction;
    private final IntConsumer exiter;

    /** 宣告与 BOOT_OK 都只写一次：首写胜出（CAS），被 21/22 先写的宣告不会被停机路径覆盖。 */
    private final AtomicBoolean exitDeclared = new AtomicBoolean(false);
    private final AtomicBoolean bootOkWritten = new AtomicBoolean(false);

    /** P2 升级回退告知（supervisor 起旧核时经 stdin 下发），判定窗一次性消费（{@link #consumeContext}）。 */
    private volatile ControlLine lastContext;

    /** 运行中 supervisor 声明的 ABI（启动时从 {@code ECAT_SUPERVISOR_ABI} 读入；未声明 = 0）。 */
    private final int supervisorAbi;

    /** stop() 已请求：其后的 EOF/读失败是收尾副作用而非守护进程死亡，停机链不再触发。 */
    private volatile boolean stopped;

    private volatile Thread hbThread;
    private volatile Thread stdinThread;

    /**
     * 构造与 {@link #start} 分离：身份与动作全部注入，供测试直接构造惰性实例
     * （不点火线程）或在点火前断言单点行为。生产装配固定走 {@link #start}。
     * ABI 默认 0（= 未知）：显式构造形态是测试态，supervisor 声明面走 {@link #start}。
     */
    CoreSidecar(String runId, long pid, String jar, String version,
            PrintStream protocolOut, InputStream controlIn, long hbIntervalMs,
            Runnable shutdownAction, IntConsumer exiter) {
        this(runId, pid, jar, version, protocolOut, controlIn, hbIntervalMs,
                shutdownAction, exiter, 0);
    }

    /** 全参构造：ABI 由 {@link #start} 从 env 解析后传入（解析规则见 {@link #parseSupervisorAbi}）。 */
    CoreSidecar(String runId, long pid, String jar, String version,
            PrintStream protocolOut, InputStream controlIn, long hbIntervalMs,
            Runnable shutdownAction, IntConsumer exiter, int supervisorAbi) {
        this.runId = Objects.requireNonNull(runId, "runId");
        this.pid = pid;
        this.jar = Objects.requireNonNull(jar, "jar");
        this.version = Objects.requireNonNull(version, "version");
        this.protocolOut = Objects.requireNonNull(protocolOut, "protocolOut");
        this.controlIn = Objects.requireNonNull(controlIn, "controlIn");
        this.hbIntervalMs = hbIntervalMs;
        this.shutdownAction = Objects.requireNonNull(shutdownAction, "shutdownAction");
        this.exiter = Objects.requireNonNull(exiter, "exiter");
        this.supervisorAbi = supervisorAbi;
    }

    /**
     * 受护模式入口：env 无 {@code ECAT_SUPERVISOR=1} 返回 null（纯 core 形态）；
     * 有则校验 runId、报 RUN、起心跳与 stdin 读线程，并把自身登记为 {@link #current}。
     */
    public static CoreSidecar start(Map<String, String> env, PrintStream protocolOut,
            InputStream controlIn, long hbIntervalMs) {
        if (!isSupervised(env)) {
            return null;
        }
        String runId = env.get(RUN_ID_ENV);
        if (runId == null || runId.trim().isEmpty()) {
            throw new IllegalStateException("受护模式（ECAT_SUPERVISOR=1）但 " + RUN_ID_ENV
                    + " 缺失或空白：supervisor 契约不完整，拒绝启动");
        }
        CoreSidecar sidecar = new CoreSidecar(runId, resolvePid(), resolveJar(), resolveVersion(),
                protocolOut, controlIn, hbIntervalMs,
                CoreSidecar::defaultShutdownAction, System::exit,
                parseSupervisorAbi(env.get(ABI_ENV)));
        current = sidecar;
        sidecar.writeProtocol(new Message.Run(sidecar.runId, sidecar.pid, sidecar.jar, sidecar.version));
        sidecar.startThreads();
        return sidecar;
    }

    /** 受护形态判定（唯一谓词，main 与 start 共用）：受护专属配置只有确认受护才允许解析。 */
    public static boolean isSupervised(Map<String, String> env) {
        return "1".equals(env.get(SUPERVISOR_ENV));
    }

    /**
     * 解析 supervisor 声明的 ABI：未声明（null/空白）= 0 = 未知（旧代 supervisor 的合法边界）；
     * 声明了但非正整数 = 契约违约，启动显式失败——违约值静默折算成未知会把没把关的实现放进切换链。
     */
    static int parseSupervisorAbi(String raw) {
        if (raw == null || raw.trim().isEmpty()) {
            return 0;
        }
        try {
            int abi = Integer.parseInt(raw.trim());
            if (abi < 1) {
                throw new IllegalStateException(ABI_ENV + " 必须 ≥ 1，实际: " + raw);
            }
            return abi;
        } catch (NumberFormatException e) {
            throw new IllegalStateException(ABI_ENV + " 不是整数: " + raw, e);
        }
    }

    /** 查询当前进程的 sidecar（未受护或已 stop 后为 null）。 */
    public static CoreSidecar current() {
        return current;
    }

    /** 静态便捷宣告：无 sidecar（纯 core 形态）返回 false，有则转发 {@link #declareExit}。 */
    public static boolean declare(ExitReason reason, String message) {
        CoreSidecar sidecar = current;
        return sidecar != null && sidecar.declareExit(reason, message);
    }

    /**
     * 有意退出前宣告 {@code EXIT reason=… code=… message=…}：首写胜出，
     * 返回是否实际写入（后写者 false，消息不再落管道）。
     *
     * <p>截断先于 CAS 与编码：超过契约上限的消息（多项 preflight 报告、长异常链）在进入
     * 宣告流程前收敛到上限——若先 CAS 后编码，编码器对超长消息抛 {@link IllegalArgumentException}
     * 时首写位已被消费却无行落管道，受护启动失败退 1 无宣告、停机链留孤儿。
     */
    public boolean declareExit(ExitReason reason, String message) {
        Objects.requireNonNull(reason, "reason");
        Objects.requireNonNull(message, "message");
        String bounded = boundToMessageLimit(message);
        if (exitDeclared.compareAndSet(false, true)) {
            writeProtocol(new Message.Exit(reason, reason.code(), bounded));
            return true;
        }
        return false;
    }

    /**
     * 收敛到契约上限，截断点必须落在合法 UTF-16 边界：硬切字符数会把代理对劈成孤代理，
     * UTF-8 编码成占位符——宣告尾部变成没人认得的坏字节。成对字符整对让位（少 1 字符仍在上限内）。
     */
    static String boundToMessageLimit(String message) {
        if (message.length() <= ProtocolCodec.MAX_MESSAGE_CHARS) {
            return message;
        }
        int end = ProtocolCodec.MAX_MESSAGE_CHARS;
        if (Character.isHighSurrogate(message.charAt(end - 1))) {
            end--;
        }
        return message.substring(0, end);
    }

    /**
     * 启动序列走完（runPostLoadPhase 成功返回）后写 BOOT_OK：只写一次。
     * bootMs 取 JVM uptime（单调，不受墙钟回拨影响）。
     *
     * <p>版本在写入时刻现取而非沿用 start 时的字段：受护 + {@code -dev} 形态下版本源在
     * sidecar 启动之后才切换（main 先起 sidecar 再切版本源），RUN 带的是 sidecar 启动时刻
     * 的版本；P2 升级三方校验只看 BOOT_OK，它必须带切换后的版本。生产 jar 形态两个时刻
     * 同源（manifest），值恒一致，此差异只在受控开发形态可见。
     */
    public boolean markBootOk() {
        if (bootOkWritten.compareAndSet(false, true)) {
            writeProtocol(new Message.BootOk(runId, jar, resolveVersion(),
                    ManagementFactory.getRuntimeMXBean().getUptime()));
            return true;
        }
        return false;
    }

    /**
     * 发起升级切换（P2）：写 {@code SWITCH targetJar=… sha256=… version=… planId=…
     * supervisorAbiRequired=…}（README §3/§4⑧），supervisor 在 core 以 SWITCH_CORE 宣告退出后
     * 消费该请求翻指针换核。与宣告同一种整行写出（synchronized + UTF-8 字节 + 首换行）。
     *
     * <p>值域由 {@link ProtocolCodec} 编码把关（sha256 须 64 位小写十六进制、ABI ≥ 1），
     * 违约抛 {@link IllegalArgumentException}；写入后核对流的错误状态——管道已坏（supervisor
     * 已死 / 流已关）在 {@code checkError} 显形，此时切换请求根本没上路，调用方必须知道
     * （静默返回会让人以为切换已托付，进程退出后却无人换核）。
     *
     * @throws IllegalStateException 协议行未成功落管道
     */
    public void requestSwitch(String targetJar, String sha256, String version,
            String planId, int supervisorAbiRequired) {
        writeProtocol(new Message.Switch(targetJar, sha256, version, planId, supervisorAbiRequired));
        if (protocolOut.checkError()) {
            throw new IllegalStateException("SWITCH 协议行写入失败（守护管道不可用，切换请求未托付）: planId="
                    + planId + " targetJar=" + targetJar);
        }
    }

    /** 运行中 supervisor 声明的 ABI（未声明 = 0 = 未知，消费方据此 fail-closed）。 */
    int supervisorAbi() {
        return supervisorAbi;
    }

    /**
     * 一次性取走最近一次 CONTEXT（supervisor 回退告知）：判定窗消费后即清空，
     * 防止陈旧告知被后续无关计划误认领（把别人的失败安在自己头上=错误作废）。
     */
    public ControlLine consumeContext() {
        ControlLine taken = lastContext;
        lastContext = null;
        return taken;
    }

    /** P2 回退告知的最近一次 CONTEXT（判定窗消费前可见）；未收到过为 null。 */
    public ControlLine lastContext() {
        return lastContext;
    }

    /** 点火守护线程（{@link #start} 内部调用；测试可对构造实例显式点火）。 */
    void startThreads() {
        Thread hb = new Thread(this::heartbeatLoop, "ecat-sidecar-hb");
        hb.setDaemon(true);
        hb.start();
        this.hbThread = hb;

        Thread stdin = new Thread(this::controlLineLoop, "ecat-sidecar-stdin");
        stdin.setDaemon(true);
        stdin.start();
        this.stdinThread = stdin;
    }

    /** 测试缝：中断两个守护线程并撤销登记。生产进程靠自身退出收场，不走本方法。 */
    void stop() {
        stopped = true;
        Thread hb = this.hbThread;
        Thread stdin = this.stdinThread;
        if (hb != null) {
            hb.interrupt();
        }
        if (stdin != null) {
            stdin.interrupt();
        }
        if (current == this) {
            current = null;
        }
    }

    // ==================== 内部 ====================

    /** STOP / EOF 停机链：宣告 25 → 执行停机动作（幂等）→ 以 25 退出。 */
    private void gracefulStop(String cause) {
        if (stopped) {
            // stop()（测试缝）请求在先：中断是异步的，随后读到的 EOF/管道异常都源自收尾，
            // 不是 supervisor 死亡——安静退出线程，不宣告不退出（否则误杀宿主 JVM）
            return;
        }
        try {
            declareExit(ExitReason.SHUTDOWN_REQUESTED, cause);
            shutdownAction.run();
        } catch (Throwable failure) {
            // 停机链任何一环失败都必须走到退出（否则 core 被 supervisor 超时强杀、停机日志
            // 与宣告全丢）；失败原因写 stderr——守护通道故障时读者可能已死，但这是仅存的可见出口。
            // 必须带栈：一行消息定位不了停机链哪一环炸的
            System.err.println("[ecat-sidecar] 停机链失败（" + cause + "），仍按 "
                    + ExitReason.SHUTDOWN_REQUESTED.code() + " 退出: " + failure);
            failure.printStackTrace(System.err);
        } finally {
            exiter.accept(ExitReason.SHUTDOWN_REQUESTED.code());
        }
    }

    private static void defaultShutdownAction() {
        EcatCore core = EcatCore.getInstance();
        if (core != null) {
            core.shutdown();
        }
    }

    private void heartbeatLoop() {
        try {
            while (true) {
                Thread.sleep(hbIntervalMs);
                writeProtocol(new Message.Heartbeat(System.currentTimeMillis()));
                if (protocolOut.checkError()) {
                    // PrintStream 吞 IOException，错误状态是管道已关的唯一可见信号
                    System.err.println("[ecat-sidecar] 协议管道已关闭，心跳线程结束");
                    return;
                }
            }
        } catch (InterruptedException e) {
            // stop()（测试缝）或进程退出：安静收场
        }
    }

    private void controlLineLoop() {
        BufferedReader reader = new BufferedReader(
                new InputStreamReader(controlIn, StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                ParseResult<ControlLine> parsed = ControlLine.tryParse(line);
                if (parsed.getKind() == ParseResult.Kind.MALFORMED) {
                    System.err.println("[ecat-sidecar] 无法识别的控制行，忽略: " + line);
                    continue;
                }
                ControlLine control = parsed.getValue();
                if (control.getKind() == ControlLine.Kind.STOP) {
                    gracefulStop("收到 supervisor STOP 指令");
                    return;
                }
                lastContext = control;
            }
            gracefulStop("supervisor stdin 已关闭（EOF，守护进程已退出）");
        } catch (InterruptedIOException e) {
            // stop() 的中断：测试缝安静收场，不宣告不退出
        } catch (IOException e) {
            // 读失败等同守护通道不可达，按 EOF 语义自退（双保险路径）
            gracefulStop("supervisor stdin 读取失败: " + e.getMessage());
        }
    }

    /**
     * 协议行写法固定：{@code synchronized (protocolOut)} 下「换行 + 编码行 + 换行」整行写出并 flush——
     * 先换行保证行首（logback 控制台可能正写在一半），锁住流对象与其它写方互斥防撕裂。
     * 字节显式 UTF-8：{@code print(String)} 走流自身字符集（中文 Windows=GBK），而
     * supervisor 泵固定按 UTF-8 解码，平台字符集≠UTF-8 时协议行必乱码。
     */
    private void writeProtocol(Message message) {
        synchronized (protocolOut) {
            byte[] framed = ("\n" + ProtocolCodec.encode(message) + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            protocolOut.write(framed, 0, framed.length);
            protocolOut.flush();
        }
    }

    /** pid 解析：runtime MXBean 名形如 {@code pid@host}，取 @ 前段；解析不出属环境异常，显式失败。 */
    static long resolvePid() {
        String name = ManagementFactory.getRuntimeMXBean().getName();
        int at = name.indexOf('@');
        return Long.parseLong(at > 0 ? name.substring(0, at) : name);
    }

    /**
     * jar 解析：fat jar 运行时 {@code sun.java.command} 首段即 jar 路径（以 .jar 结尾才认）；
     * 非 jar 运行（单测 / IDE classes）如实上报 classpath——身份字段必须真实，不做路径猜测。
     */
    static String resolveJar() {
        String command = System.getProperty("sun.java.command");
        if (command != null) {
            String first = command.split(" ", 2)[0];
            if (first.endsWith(".jar")) {
                return first;
            }
        }
        return System.getProperty("java.class.path");
    }

    /**
     * 版本解析：权威出口是 CoreVersions（manifest 单源）。取不到（非 jar 运行的合法边界）
     * 写显式常量 dev——版本号不猜测，与 CoreVersions「禁 0.0.0 兜底」同一纪律。
     */
    static String resolveVersion() {
        try {
            return EcatCore.currentVersion();
        } catch (IllegalStateException e) {
            return DEV_VERSION;
        }
    }
}
