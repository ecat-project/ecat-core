package com.ecat.core.Supervisor;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.net.URISyntaxException;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.Map;

/**
 * supervisor 形态入口（{@code --supervisor}）：启动日志（带 ABI）→ 解析配置 → 崩溃缝 → 读指针
 * （启动续验）→ 解析启动规格源（每轮；起核前打一行 JVM 选项来源，见 {@link #announceJvmOptions}）
 * → 建 loop → 装 BOOT_OK 回写与停机 hook（任何耗时动作之前）→ 跑状态机。
 *
 * <p>冻结 ABI：{@code public static int run(String[])}——引导层
 * {@link com.ecat.core.SupervisorBootstrap} 只认这个签名（改它 = 整包重装）。
 * {@code coreArgs} 参数位是 ABI 的一部分但本实现不解释它：core 的透传参数由
 * {@link CoreLaunchSpec#forJar} 从 {@code sun.java.command} 单一路径解析（与启动规格
 * 同源），两处解析不会漂移。
 */
public final class SupervisorMain {

    /**
     * supervisor 协议/行为代际（§4.5 三档生效的标尺）：新核经 {@code SWITCH.supervisorAbiRequired}
     * 声明所需行为，高于本值则切换成功后本实现退 75 让位。与 pom 属性 {@code ecat.supervisor.abi}
     * 同步修改（构建期把本值烙进安装件 manifest）。
     */
    public static final int SUPERVISOR_ABI = 1;

    private SupervisorMain() {
    }

    public static int run(String[] coreArgs) {
        SupervisorLog.info("supervisor 启动 pid=" + pid()
                + " abi=" + SUPERVISOR_ABI
                + " java=" + System.getProperty("java.version")
                + " 启动命令=" + System.getProperty("sun.java.command"));
        SupervisorConfig config;
        try {
            config = SupervisorConfig.fromSystemProperties();
        } catch (IllegalArgumentException configError) {
            // 配置错误启动即炸（SupervisorConfig 契约）；进程入口的「炸」= 带原因退 1 交壳处置
            SupervisorLog.error("supervisor 配置非法: " + configError.getMessage());
            return 1;
        }
        // 崩溃缝：haltAt=INIT 在任何副作用之前自杀，供隔离 IT 断言退出码与类加载面；
        // 切换缝 SWITCH_AFTER_FLIP / SWITCH_AFTER_VERIFY 在 UpgradeSwitch 里按同一 haltAt 值生效
        if ("INIT".equals(config.getHaltAt())) {
            SupervisorLog.error("崩溃缝 haltAt=INIT 生效：halt(70)（不启动 core，隔离 IT 断言用）");
            Runtime.getRuntime().halt(UpgradeSwitch.HALT_EXIT_CODE);
        }
        UpgradeSwitch upgradeSwitch = UpgradeSwitch.production(config);
        // 启动续验（§6.7）：上代 supervisor 在切换验证中途退出 → 指针停在
        // VERIFYING——本代按「当前实现版本 vs 留存目标版本」分流：相等 = 重做验证轮；不等 =
        // 启动续验（§6.7）先核「运行实现就是指针 current 所指」：不等 = 目标在位但其 supervisor
        // 实现加载不了，按验证失败走带重试的回退；相等再按「当前实现版本 vs 留存目标版本」
        // 分流——版本不等 = 目标已被翻回（引导层快速失败安全网），给将起的核补发切换失败告知，
        // 档案等旧核 BOOT_OK 后才清
        UpgradeSwitch.ResumeDecision resume;
        try {
            resume = upgradeSwitch.resumeDecision(selfImplementationLocation(), Thread::sleep,
                    config.getRollbackRetryBackoffMs());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return SupervisorLoop.STOPPED_EXIT_CODE;
        }
        // 每轮规格源 = 重读指针 current（§4.5）：指针翻转后下一轮自动用新 jar。
        // 首轮解析失败的形态与后续轮一致（loop 按启动失败计数），这里只装配不预检；
        // 装配成功后打一行「选项来源」（RUN 行之前），排障可直接看到本轮 core 带了什么参数
        Map<String, String> env = System.getenv();
        SupervisorLoop loop = new SupervisorLoop(config, () -> {
            String current;
            try {
                current = SupervisorPointer.load(SupervisorPointer.defaultPath()).getCurrent();
            } catch (IllegalStateException pointerError) {
                throw new IllegalStateException("每轮读指针失败: " + pointerError.getMessage(), pointerError);
            }
            if (current == null || current.isEmpty()) {
                // 引导层记账必写 current；走到这里说明指针文件在两步之间被外部删改——真实故障显式炸
                throw new IllegalStateException("指针缺 current（未经引导层记账或文件被外部清改）");
            }
            CoreLaunchSpec spec = CoreLaunchSpec.forJar(Paths.get(current), env);
            announceJvmOptions(spec);
            return spec;
        }, CoreProcess::start, System::currentTimeMillis, Thread::sleep, upgradeSwitch);
        if (resume.kind == UpgradeSwitch.ResumeDecision.Kind.VERIFY) {
            loop.presetVerification(resume.plan);
        } else if (resume.kind == UpgradeSwitch.ResumeDecision.Kind.TARGET_ROLLED_BACK
                || resume.kind == UpgradeSwitch.ResumeDecision.Kind.VERIFICATION_FAILED) {
            if (resume.rollbackNotice != null) {
                loop.presetStartupContext(resume.rollbackNotice);
            }
        } else if (resume.kind == UpgradeSwitch.ResumeDecision.Kind.BLOCKED) {
            // 装配期回退阻断与运行期同口径：重试已耗尽（首次 + 3 次，退避 1s/5s/15s）仍无法
            // 落盘，退 0 等人工——NSSM（Win2003 生产形态）没有任何启动限流，退 1 会变成
            // 约 1.6 秒一次的无限重拉；systemd 的 StartLimitBurst 同样不该被这种循环消耗
            return SupervisorLoop.ROLLBACK_BLOCKED_EXIT_CODE;
        }
        loop.onBootOk(() -> markBootOkInPointer());
        SupervisorShutdownHook hook = new SupervisorShutdownHook(loop, config);
        Runtime.getRuntime().addShutdownHook(new Thread(hook, "ecat-supervisor-shutdown"));
        return loop.run();
    }

    /**
     * 起核前打出「core JVM 选项来源与内容」一行（每轮一次，与选项文件每轮重读同频，RUN 行之前）：
     * 排障时直接可见本轮 core 实际带了什么参数、从哪来。FILE 有内容 = INFO；文件为空与缺省
     * 无文件 = WARN（前者更像手误、后者是缺省启动的正式提醒）。内容经打码视图——参数值里
     * 可能带口令，日志不能成为泄漏面。DIRECT 规格属装配错误（生产装配经工厂必带 FILE/DEFAULT），
     * 遇到即抛，不静默跳过。
     */
    static void announceJvmOptions(CoreLaunchSpec spec) {
        if (spec.getOptsSource() == CoreLaunchSpec.OptsSource.DIRECT) {
            throw new IllegalStateException("起核装配拿到未经解析的规格（来源 DIRECT）："
                    + "生产规格必须经 CoreLaunchSpec 解析流程取得来源");
        }
        if (spec.getOptsSource() == CoreLaunchSpec.OptsSource.FILE) {
            List<String> options = spec.getJvmOptions();
            if (options.isEmpty()) {
                SupervisorLog.warn("core JVM 选项文件为空: " + spec.getOptsPath()
                        + "：core 以 JVM 默认参数启动。生产部署请在该文件写入 JVM 配方"
                        + "（样例见源码仓 deploy/core-java.opts）");
            } else {
                SupervisorLog.info("core JVM 选项来源=文件 " + spec.getOptsPath()
                        + "，共 " + options.size() + " 项：" + spec.maskedOptionsForLog());
            }
        } else {
            SupervisorLog.warn("未找到 core JVM 选项文件 " + spec.getOptsPath()
                    + "：core 以 JVM 默认参数启动（等价于不带任何 JVM 参数）。需调参请创建该文件"
                    + "（每行一个选项，UTF-8），或用 " + CoreLaunchSpec.OPTS_FILE_ENV
                    + " 指定路径；生产部署请提供该文件。"
                    + "注意启动命令上 -jar 之前的参数只作用于 supervisor，不会传给 core");
        }
    }

    /**
     * 当前实现的制品位置（= 引导层加载它的来源，§4.5 单 jar 双角色）：续验方向判定要用它读
     * 自身 manifest 版本。生产恒为 jar；目录形态（IDE / 单测）原样返回，方向判定由续验层
     * 按形态降级留痕。
     */
    private static Path selfImplementationLocation() {
        try {
            return Paths.get(SupervisorMain.class.getProtectionDomain()
                    .getCodeSource().getLocation().toURI()).toAbsolutePath().normalize();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("无法定位 supervisor 实现自身制品（续验判定需要它）", e);
        }
    }

    /**
     * BOOT_OK 记账回写（§4.5）：{@code bootOkSeq = startSeq}，读—改—写一次原子落盘。
     * 引导层此刻不再写指针（它只在进程启动期写），本方法只被 loop 单线程调用——无并发。
     */
    private static void markBootOkInPointer() {
        try {
            SupervisorPointer pointer = SupervisorPointer.load(SupervisorPointer.defaultPath());
            pointer.setBootOkSeq(pointer.getStartSeq());
            pointer.store();
            SupervisorLog.info("指针记账已回写 bootOkSeq=" + pointer.getBootOkSeq());
        } catch (IllegalStateException | IOException pointerError) {
            // 记账回写失败不拖垮监护主链路（loop 的回调层已按 error 落日志），此处补一行原因
            SupervisorLog.error("BOOT_OK 记账回写失败: " + pointerError.getMessage());
        }
    }

    /** Java 8 没有自身进程号 API；RuntimeMXBean.getName() 返回 "pid@host"，是标准取法。 */
    private static String pid() {
        String name = ManagementFactory.getRuntimeMXBean().getName();
        int at = name.indexOf('@');
        return at > 0 ? name.substring(0, at) : name;
    }
}
