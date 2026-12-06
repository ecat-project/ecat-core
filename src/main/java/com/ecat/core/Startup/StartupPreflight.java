package com.ecat.core.Startup;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 启动前置检查的编排：登记全部 {@link StartupCheck}，按序跑，把所有不合格项一次性报出。
 *
 * <p>设计取舍：不是遇到第一条失败就停，而是跑完再汇总——运维看一次报告就能把环境问题一轮修完，
 * 不用改一条、重启、再发现一条。检查本身必须只读、轻量、不依赖配置和日志系统（此时都还没初始化），
 * 报告直接写 stderr。</p>
 *
 * <p>全部通过才返回；有不合格则抛 {@link StartupEnvironmentException}，由 {@code EcatCore.main} 决定退出。</p>
 */
public final class StartupPreflight {

    private StartupPreflight() {
        // 编排工具，禁实例化
    }

    /** 全部检查在此登记（有序）。新增环境要求：实现 StartupCheck，加进这个列表，main 不改。 */
    static List<StartupCheck> checks() {
        return Arrays.asList(new JvmPathEncodingCheck());
    }

    /** 跑全部已登记的检查；不合格则抛出汇总报告。供 EcatCore.main 第一句调用。 */
    public static void run() throws StartupEnvironmentException {
        run(checks());
    }

    /** 对给定检查列表跑一遍（测试用：注入假检查验证编排，不碰真实环境）。 */
    static void run(List<StartupCheck> checks) throws StartupEnvironmentException {
        List<String> failures = new ArrayList<>();
        for (StartupCheck check : checks) {
            try {
                check.verify();
            } catch (StartupEnvironmentException e) {
                failures.add("[" + check.name() + "] " + e.getMessage());
            }
        }
        if (!failures.isEmpty()) {
            throw new StartupEnvironmentException(report(failures));
        }
    }

    /** 汇总报告：首行英文（ASCII 控制台可读）+ 逐项（各项消息自带中英两行）+ 中文结语。 */
    static String report(List<String> failures) {
        StringBuilder sb = new StringBuilder();
        sb.append("Refusing to start: ").append(failures.size())
                .append(" startup environment check(s) failed (exit code 24 = STARTUP_FAILED):\n");
        for (String failure : failures) {
            sb.append("  - ").append(failure.replace("\n", "\n    ")).append('\n');
        }
        sb.append("启动拒绝：").append(failures.size())
                .append(" 项运行环境检查不合格（退出码 24 专指启动失败，STARTUP_FAILED）。逐项按上述修法处理后重新启动。");
        return sb.toString();
    }
}
