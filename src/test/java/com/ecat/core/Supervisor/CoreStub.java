package com.ecat.core.Supervisor;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * supervisor 真子进程集成测试的自含桩 core：模拟受护 core 的协议侧全部事务（启动报 RUN、
 * 定时 HB、BOOT_OK、退出宣告 EXIT、STOP / EOF 应答），并按模式参数表演故障——崩溃、宣告后
 * 停机 hook 卡死、不来 BOOT_OK、心跳静止、日志噪声、拒绝停机。单类打成瘦 jar 在独立 JVM 运行，
 * 因此不得 import 仓内任何主代码或测试代码；协议行以字符串字面量按与 CoreSidecar 一致的线格式
 * 直写：「\n」+ 行首 \u0001 + 消息 +「\n」（先换行保证行首，UTF-8 字节整行写出并 flush）。
 *
 * <p>用法：{@code java -jar stub.jar [hb=<毫秒>] [boot=<毫秒>] [poll=<毫秒>] [模式]}（模式互斥，缺省 = 正常常驻）：
 * <li>{@code poll=<毫秒>}——supervisor 侧轮询节拍（与 ecat.supervisor.pollIntervalMs 同值），
 *     declare 模式的「BOOT_OK 可见窗」按它推导（2×poll），去掉对固定 1s 轮询的余量假设；
 * <ul>
 *   <li>{@code crash:<ms>}——运行到 uptime=<ms> 时 {@code Runtime.halt(137)}：跳过一切 hook、
 *       无宣告，等价 kill -9（halt 不走 System.exit，退出码 137 只出现在进程层面）；</li>
 *   <li>{@code declare:<REASON>:<code>:<hookSleepMs>}——BOOT_OK 后立即宣告
 *       {@code EXIT reason=… code=… message=stub}，再按「停机 hook 卡死」睡眠 hookSleepMs 后以
 *       code 退出，期间 HB 照常（HUNG 与 boot 超时都抓不到它，只有「宣告后停机超时」能抓）；</li>
 *   <li>{@code neverboot}——永不写 BOOT_OK，HB 照常（启动超时路径）；</li>
 *   <li>{@code silence:<ms>}——uptime≥<ms> 后停止 HB，其余照常（心跳停滞路径）；</li>
 *   <li>{@code noise:<行/秒>}——额外往 stdout 打普通日志行（无 \u0001 前缀，验证透明转发），
 *       每 100 行往 stderr 打一行（stderr 直通路径）；</li>
 *   <li>{@code ignorestop}——忽略 STOP 与 EOF，进程只能被强杀结束（强杀路径的活体靶子）。</li>
 *   <li>{@code switch:<标记文件>|<targetJar>|<sha256>|<version>|<planId>|<requiredAbi>}——
 *       BOOT_OK 后写 SWITCH 行、宣告 SWITCH_CORE(22) 并以 22 退出（升级发起方；字段以 | 分隔，
 *       缘由见 {@link #parseSwitchPayload}）；若标记文件
 *       已存在则当作「计划已作废」，按正常常驻运行——回退后旧核经 CONTEXT 得知上次切换失败
 *       不再重试，标记文件就是「作废」的可复现替身（计划队列是 core 侧真源，桩不模拟它）。</li>
 * </ul>
 *
 * <p>身份取自自身 jar manifest（单 jar 双角色的生产形态）：RUN / BOOT_OK 的 jar = 自身代码源
 * 绝对路径、version = {@code Implementation-Version}；{@code Ecat-Supervisor-Abi} 一并读出
 * （值本身不进协议行，但升级链 supervisor 端从 jar 上核它）。无 manifest 时回落 0.0.1 / 1
 * （D 系列旧场景的瘦 jar 形态）。stdin 收到的每一行以 {@code STUB_STDIN:<原行>} 普通日志行
 * 回显——CONTEXT 行是否送达旧核，断言面就在 supervisor 的 stdout 转发流里。
 *
 * <p>身份与环境：runId 只从环境变量 {@code ECAT_RUN_ID} 取（与 CoreSidecar 同一契约入口，
 * 由 CoreProcess.start 注入），缺失或空白则拒起退 24——受护契约不完整不兜底。
 * 宣告首写胜出（CAS）：STOP / EOF 路径与 declare 模式并发时只有第一写落管道。
 */
public final class CoreStub {

    private static final String SOH = "\u0001";
    private static final String RUN_ID_ENV = "ECAT_RUN_ID";

    /** 宣告首写胜出：与 CoreSidecar 的 exitDeclared 同一语义（CAS 保证并发路径只写一次）。 */
    private static final AtomicBoolean EXIT_DECLARED = new AtomicBoolean(false);

    private CoreStub() {
    }

    public static void main(String[] args) throws Exception {
        long hbMs = 100L;
        long bootMs = 200L;
        long pollMs = 1000L;
        String mode = "normal";
        long modeArg = 0L;
        String declareReason = "";
        int declareCode = 0;
        long hookSleepMs = 0L;
        // switch 模式的升级载荷（在主参数循环里解析；null = 非 switch）
        String[] switchPayload = null;
        for (String arg : args) {
            if (arg.startsWith("hb=")) {
                hbMs = Long.parseLong(arg.substring(3));
            } else if (arg.startsWith("boot=")) {
                bootMs = Long.parseLong(arg.substring(5));
            } else if (arg.startsWith("poll=")) {
                pollMs = Long.parseLong(arg.substring(5));
            } else if (arg.startsWith("crash:")) {
                mode = "crash";
                modeArg = Long.parseLong(arg.substring("crash:".length()));
            } else if (arg.startsWith("declare:")) {
                String[] parts = arg.split(":", 4);
                if (parts.length != 4) {
                    System.err.println("[stub] declare 参数须为 declare:<REASON>:<code>:<hookSleepMs>: " + arg);
                    System.exit(2);
                }
                mode = "declare";
                declareReason = parts[1];
                declareCode = Integer.parseInt(parts[2]);
                hookSleepMs = Long.parseLong(parts[3]);
            } else if (arg.equals("neverboot")) {
                mode = "neverboot";
            } else if (arg.startsWith("silence:")) {
                mode = "silence";
                modeArg = Long.parseLong(arg.substring("silence:".length()));
            } else if (arg.startsWith("noise:")) {
                mode = "noise";
                modeArg = Long.parseLong(arg.substring("noise:".length()));
            } else if (arg.equals("ignorestop")) {
                mode = "ignorestop";
            } else if (arg.startsWith("switch:")) {
                mode = "switch";
                switchPayload = parseSwitchPayload(arg);
            } else {
                System.err.println("[stub] 未知参数: " + arg);
                System.exit(2);
            }
        }
        String runId = System.getenv(RUN_ID_ENV);
        if (runId == null || runId.trim().isEmpty()) {
            System.err.println("[stub] " + RUN_ID_ENV + " 缺失或空白（受护契约不完整），拒绝启动");
            System.exit(24);
            return;
        }
        // 单 jar 双角色：身份 = 自身 jar 的 manifest（与生产「版本真相源 = fat jar manifest」同规）
        String jarPath = "unknown";
        String version = "0.0.1";
        String abiAttr = "1";
        try {
            java.net.URL codeSource = CoreStub.class.getProtectionDomain().getCodeSource().getLocation();
            jarPath = new java.io.File(codeSource.toURI()).getAbsolutePath();
            java.io.InputStream manifestStream = CoreStub.class.getResourceAsStream("/META-INF/MANIFEST.MF");
            if (manifestStream != null) {
                java.util.jar.Manifest manifest = new java.util.jar.Manifest(manifestStream);
                String v = manifest.getMainAttributes().getValue("Implementation-Version");
                if (v != null && !v.trim().isEmpty()) {
                    version = v.trim();
                }
                String a = manifest.getMainAttributes().getValue("Ecat-Supervisor-Abi");
                if (a != null && !a.trim().isEmpty()) {
                    abiAttr = a.trim();
                }
            }
        } catch (Exception identityFailure) {
            System.err.println("[stub] 身份解析失败（按缺省继续）: " + identityFailure);
        }
        // 单 jar 双角色的行为路由：核心 jar 的行为模式来自自身 manifest（Ecat-Stub-Mode），
        // 完全覆盖透传参数推导的模式——升级后每个化身拿到的是同一份透传参数，行为差异
        // 只能由「是哪个 jar」决定（与生产行为随制品走同构）
        String manifestMode = null;
        try {
            java.io.InputStream manifestStream = CoreStub.class.getResourceAsStream("/META-INF/MANIFEST.MF");
            if (manifestStream != null) {
                manifestMode = new java.util.jar.Manifest(manifestStream)
                        .getMainAttributes().getValue("Ecat-Stub-Mode");
            }
        } catch (Exception modeReadFailure) {
            System.err.println("[stub] 行为模式读取失败（按透传参数继续）: " + modeReadFailure);
        }
        if (manifestMode != null && !manifestMode.trim().isEmpty()) {
            String spec = manifestMode.trim();
            if (spec.equals("neverboot")) {
                mode = "neverboot";
                switchPayload = null;
            } else if (spec.startsWith("declare:")) {
                String[] parts = spec.split(":", 4);
                mode = "declare";
                declareReason = parts[1];
                declareCode = Integer.parseInt(parts[2]);
                hookSleepMs = Long.parseLong(parts[3]);
                switchPayload = null;
            }
            System.out.println("NOISE stub behavior from manifest: " + spec);
        }
        final String stubVersion = version;
        final String stubJarPath = jarPath;
        final String[] stubSwitch = switchPayload;
        System.out.println("NOISE stub identity jar=" + jarPath + " version=" + version
                + " abi=" + abiAttr);
        final long stubHbMs = hbMs;
        final long stubBootMs = bootMs;
        final String stubMode = mode;
        final long stubModeArg = modeArg;
        final String stubDeclareReason = declareReason;
        final int stubDeclareCode = declareCode;
        final long stubHookSleepMs = hookSleepMs;

        writeProtocol(runLine(runId, currentPid(), stubJarPath, stubVersion));

        Thread hb = new Thread(() -> heartbeatLoop(stubHbMs, stubMode, stubModeArg), "stub-hb");
        hb.setDaemon(true);
        hb.start();
        if (stubMode.equals("noise")) {
            Thread noise = new Thread(() -> noiseLoop(stubModeArg), "stub-noise");
            noise.setDaemon(true);
            noise.start();
        }
        Thread stdin = new Thread(() -> controlLineLoop(stubMode, stubSwitch), "stub-stdin");
        stdin.setDaemon(true);
        stdin.start();

        // crash 走独立线程：halt 时刻是 uptime 绝对时刻，必须先于 boot 睡眠到点（crash:300 + boot=3000
        // = BOOT_OK 之前崩）——排在 main 的 boot 睡眠之后会让 crash 被推迟到 boot 睡完才检查
        if (stubMode.equals("crash")) {
            Thread crasher = new Thread(() -> {
                try {
                    sleepUntilUptime(stubModeArg);
                } catch (InterruptedException e) {
                    // 桩无常驻停机链，中断不改变 crash 语义
                }
                Runtime.getRuntime().halt(137);
            }, "stub-crash");
            crasher.setDaemon(true);
            crasher.start();
        }

        sleepUntilUptime(stubBootMs);
        if (!stubMode.equals("neverboot")) {
            writeProtocol(bootOkLine(runId, stubJarPath, stubVersion,
                    ManagementFactory.getRuntimeMXBean().getUptime()));
        }
        if (stubSwitch != null) {
            // 计划裁决窗：给 stdin 线程一拍消化启动上下文——CONTEXT（计划作废）先到就不升级。
            // 窗口 300ms vs CONTEXT 落管道时刻（进程启动即写）：竞态只剩理论可能，输了也只是
            // 多做一轮「升级→失败→回退」，回退路径幂等
            Thread.sleep(300L);
            if (sameFile(stubSwitch[1], stubJarPath)) {
                // 升级计划属于旧核化身：已在目标版本的核没有可请求的东西（与生产「计划队列
                // 只在旧核」同构），常驻——否则新核会对自己再发一次 SWITCH，切换死循环
                System.out.println("NOISE already at target " + stubSwitch[3] + ", staying resident");
            } else if (new java.io.File(stubSwitch[0]).exists()) {
                System.out.println("NOISE upgrade plan " + stubSwitch[4]
                        + " already invalidated (marker file present), staying resident");
            } else {
                writeProtocol(switchLine(stubSwitch[1], stubSwitch[2], stubSwitch[3],
                        stubSwitch[4], stubSwitch[5]));
                System.out.println("NOISE switch declared, plan=" + stubSwitch[4]);
                declareExit("SWITCH_CORE", 22, "stub");
                System.exit(22);
                return;
            }
        }
        if (stubMode.equals("declare")) {
            // BOOT_OK 可见窗：宣告紧贴 BOOT_OK 时轮询先见到进程退出，supervisor 会把「BOOT_OK
            // 后自判不可用」走成「验证期退出」——窗按 supervisor 轮询节拍推导（2×poll，与
            // 测试注入的 ecat.supervisor.pollIntervalMs 同源），去掉对固定 1s 轮询的余量假设
            // （真实核自判不可用也发生在 boot 完成运行一段时间之后）
            Thread.sleep(2 * pollMs);
            declareExit(stubDeclareReason, stubDeclareCode, "stub");
            // 停机 hook 卡死窗：HB 线程与 stdin 线程照常活——真实形态里 hook 卡死时心跳线程照跳
            Thread.sleep(stubHookSleepMs);
            System.exit(stubDeclareCode);
            return;
        }
        parkForever();
    }

    /**
     * 解析 switch 载荷 {@code switch:<标记文件>|<targetJar>|<sha256>|<version>|<planId>|<requiredAbi>}。
     * 字段分隔用 {@code |}：Windows 文件名禁用字符，路径内容不可能含它（Linux 文件名合法允许
     * {@code |}，本仓测试不创建此类路径）；原冒号分隔会被盘符冒号（{@code D:\…}）错位且切完仍
     * 恰 6 段、长度校验拦不住，真 Windows 上静默坏字段。切分不设 limit 并严格校验 6 段：带 limit
     * 会把多余字段静默并进末段，与被修掉的缺陷同形。字段数不符打印用法退 2（与 declare 等参数错误同款）。
     */
    static String[] parseSwitchPayload(String arg) {
        String[] payload = arg.substring("switch:".length()).split("\\|");
        if (payload.length != 6) {
            System.err.println("[stub] switch 参数须为 switch:<标记>|<jar>|<sha>|<版本>|<计划>|<ABI>: " + arg);
            System.exit(2);
        }
        return payload;
    }

    /** 心跳线程：每 hbMs 一条 HB（ts = 桩自己的墙钟，与 CoreSidecar 同源）；silence 模式到点收摊。 */
    private static void heartbeatLoop(long hbMs, String mode, long silenceAtUptime) {
        try {
            while (true) {
                if (mode.equals("silence") && uptime() >= silenceAtUptime) {
                    return;
                }
                writeProtocol("HB ts=" + System.currentTimeMillis());
                Thread.sleep(hbMs);
            }
        } catch (InterruptedException e) {
            // 桩无常驻停机链，中断即收场
        }
    }

    /** 噪声线程：往 stdout 打无 \u0001 前缀的普通行（验证泵透明转发），每 100 行打一行 stderr。 */
    private static void noiseLoop(long linesPerSec) {
        long intervalMs = Math.max(1L, 1000L / linesPerSec);
        long n = 0;
        try {
            while (true) {
                String line = "NOISE " + n + " core 普通日志行，受护前后目的地一字不变 "
                        + "................................................................";
                System.out.println(line);
                if (n % 100 == 99) {
                    System.err.println("STUB-ERR " + n + " stderr 直通行（不经 supervisor）");
                }
                n++;
                Thread.sleep(intervalMs);
            }
        } catch (InterruptedException e) {
            // 同上
        }
    }

    /** stdin 读线程：STOP → 宣告 25 退出；EOF → 同路径；ignorestop 模式两者全忽略、常驻到被强杀。 */
    private static void controlLineLoop(String mode, String[] switchPayload) {
        if (mode.equals("ignorestop")) {
            // 故意不读 stdin：STOP 与 EOF 都无法触达它，唯一出路是 supervisor 强杀
            parkForever();
            return;
        }
        BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        try {
            String line;
            while ((line = reader.readLine()) != null) {
                System.out.println("STUB_STDIN:" + line);
                if (line.equals("STOP")) {
                    gracefulStop("STOP");
                    return;
                }
                if (switchPayload != null && line.startsWith("CONTEXT lastSwitch=FAILED planId=")
                        && line.endsWith("planId=" + switchPayload[4])) {
                    // 升级编排契约：旧核据 CONTEXT lastSwitch=FAILED 作废计划——
                    // 标记文件即「已作废」的可复现替身（计划队列真源在 core 侧，桩不模拟）
                    new java.io.File(switchPayload[0]).createNewFile();
                    System.out.println("NOISE plan " + switchPayload[4]
                            + " invalidated by supervisor CONTEXT");
                }
            }
            gracefulStop("EOF");
        } catch (IOException e) {
            // 读失败与 EOF 同语义：守护通道不可达，自退
            gracefulStop("EOF");
        }
    }

    /** STOP / EOF 的应答：宣告 25（首写胜出）→ 以 25 退出——与 CoreSidecar 的 gracefulStop 同账。 */
    private static void gracefulStop(String cause) {
        declareExit("SHUTDOWN_REQUESTED", 25, cause);
        System.exit(25);
    }

    /** 宣告 EXIT：CAS 首写胜出，后写者放弃（declare 模式已宣告时 STOP 路径不再覆盖）。 */
    private static void declareExit(String reason, int code, String message) {
        if (EXIT_DECLARED.compareAndSet(false, true)) {
            writeProtocol(exitLine(reason, code, message));
        }
    }

    // ---- 协议行构帧（main 流程与 CoreStubEscapeParityTest 同调：对拍锁必须打在真实拼帧点上，
    // 测试里另拼一份的话删掉 escape 也能全绿，到 Windows 才炸）----

    /** RUN 行：core 启动身份（runId / pid / 自身 jar / 版本）。 */
    static String runLine(String runId, long pid, String jarPath, String version) {
        return "RUN runId=" + escape(runId) + " pid=" + pid + " jar=" + escape(jarPath)
                + " version=" + escape(version);
    }

    /** BOOT_OK 行：启动序列走完（bootMs = 进程起到现在的毫秒）。 */
    static String bootOkLine(String runId, String jarPath, String version, long bootMs) {
        return "BOOT_OK runId=" + escape(runId) + " jar=" + escape(jarPath) + " version=" + escape(version)
                + " bootMs=" + bootMs;
    }

    /** SWITCH 行：升级请求转发（targetJar / 摘要 / 版本 / 计划 / 要求 ABI）。 */
    static String switchLine(String targetJar, String sha256, String version, String planId,
            String requiredAbi) {
        return "SWITCH targetJar=" + escape(targetJar) + " sha256=" + sha256 + " version=" + escape(version)
                + " planId=" + escape(planId) + " supervisorAbiRequired=" + requiredAbi;
    }

    /** EXIT 行：退出宣告（reason 与 code 固定配对）。 */
    static String exitLine(String reason, int code, String message) {
        return "EXIT reason=" + escape(reason) + " code=" + code + " message=" + escape(message);
    }

    /** 路径同一性（存在即走 toRealPath 消符号链接，不存在按规范化路径比）。 */
    private static boolean sameFile(String a, String b) {
        try {
            return new java.io.File(a).getCanonicalPath().equals(new java.io.File(b).getCanonicalPath());
        } catch (java.io.IOException e) {
            return new java.io.File(a).getAbsolutePath().equals(new java.io.File(b).getAbsolutePath());
        }
    }

    /**
     * 协议值转义，与主代码 ProtocolCodec.escape 同表（{@code \\ \s \n \r \t}）：桩单类打瘦 jar
     * 不得 import 主代码，两表一致由 CoreStubEscapeParityTest 对拍锁住。Windows 路径的反斜杠
     * 不转义会被解码端按坏转义拒帧（或整段静默解错），RUN / BOOT_OK / SWITCH 全帧作废。
     */
    static String escape(String value) {
        StringBuilder sb = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '\\':
                    sb.append("\\\\");
                    break;
                case ' ':
                    sb.append("\\s");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    sb.append(c);
            }
        }
        return sb.toString();
    }

    /** 协议行写法与 CoreSidecar 固定同款：锁 System.out、「换行+SOH+行+换行」UTF-8 字节整行写出并 flush。 */
    private static void writeProtocol(String line) {
        byte[] framed = ("\n" + SOH + line + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (System.out) {
            System.out.write(framed, 0, framed.length);
            System.out.flush();
        }
    }

    private static long uptime() {
        return ManagementFactory.getRuntimeMXBean().getUptime();
    }

    /** 睡到指定 uptime（20ms 步进逼近：crash / boot 时刻精度够测试用）。 */
    private static void sleepUntilUptime(long targetUptimeMs) throws InterruptedException {
        while (true) {
            long remaining = targetUptimeMs - uptime();
            if (remaining <= 0) {
                return;
            }
            Thread.sleep(Math.min(remaining, 20L));
        }
    }

    /** 常驻到被强杀：ignorestop 模式与 stdin 线程用（Runnable 内不可抛受检异常，中断被吞是有意语义）。 */
    private static void parkForever() {
        while (true) {
            try {
                Thread.sleep(60000L);
            } catch (InterruptedException e) {
                // 桩无常驻停机链，唯一出路是 supervisor 强杀——中断不改变常驻语义
            }
        }
    }

    /** pid 解析与 CoreSidecar 同法：runtime MXBean 名形如 pid@host。解析不出如实写 0（协议值域 ≥0）。 */
    private static long currentPid() {
        String name = ManagementFactory.getRuntimeMXBean().getName();
        int at = name.indexOf('@');
        try {
            return Long.parseLong(at > 0 ? name.substring(0, at) : name);
        } catch (NumberFormatException e) {
            System.err.println("[stub] pid 解析失败: " + name);
            return 0L;
        }
    }
}
