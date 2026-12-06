package com.ecat.core.Supervisor;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Properties;
import java.util.Set;

import lombok.Getter;

/**
 * supervisor 阈值配置（不可变）。默认值即生产值；阈值经系统属性 {@code ecat.supervisor.<字段名>} 可配
 * （集成测试靠它缩短节拍）。非法值一律 {@link IllegalArgumentException}——配置错误启动即炸，
 * 不静默回退默认（猜测性兜底会把「配错了」伪装成「配对了」）。
 *
 * <p>配置键纪律：{@code ecat.supervisor.*} 键名「只增不改名」——实现随 jar 换代而 {@code -D}
 * 留在 systemd drop-in / NSSM AppEnvironmentExtra 里不跟着换，改键名会让升级后的 supervisor
 * 因读到未知键（或丢失覆盖）直接起不来。
 */
@Getter
public final class SupervisorConfig {

    /** 心跳陈旧阈值：超时判 HUNG。 */
    private final long hbStaleMs;
    /** 等 BOOT_OK 的超时：超时按 STARTUP_FAILED。 */
    private final long bootOkTimeoutMs;
    /** 优雅停机等 core 退出的上限（core 停机预算 100s + 余量）；同一预算也用于宣告后停机卡死的强杀判定。 */
    private final long stopTimeoutMs;
    /** destroy 后留的宽限，到点 destroyForcibly。 */
    private final long killGraceMs;
    /** 退避表（毫秒）：第 n 次失败取第 n 项。 */
    private final long[] backoffMs;
    /** 回退落盘失败的重试退避（毫秒，恰 3 项 = 首次失败后的三次重试间隔）；测试可置 0,0,0 取消真实等待。 */
    private final long[] rollbackRetryBackoffMs;

    /** 回退重试退避的单源默认值（配置缺省与无配置调用方都取这里，勿在别处复写字面量）。 */
    static long[] defaultRollbackRetryBackoffMs() {
        return new long[] {1000L, 5000L, 15000L};
    }
    /** 三振上限：连续失败超过该数 → CORE_FAILED 停。 */
    private final int maxRestarts;
    /** 稳定窗：BOOT_OK 后连续运行满此时长，失败数清零。 */
    private final long stableUptimeMs;
    /**
     * 轮询节拍（毫秒）：每次 {@code waitFor(该值)}。默认取 {@link SupervisorLoop#POLL_INTERVAL_MS}
     * 即生产值；集成测试靠调小节拍压缩「BOOT_OK 可见窗」类时序余量（否则桩核要靠真实睡眠等轮询栅格）。
     */
    private final long pollIntervalMs;
    /** 崩溃缝自杀点：置 INIT 时入口在任何副作用之前 halt(70)（SupervisorMain 消费；隔离 IT 断言退出码与类加载面用）。 */
    private final String haltAt;

    private SupervisorConfig(long hbStaleMs, long bootOkTimeoutMs, long stopTimeoutMs, long killGraceMs,
            long[] backoffMs, int maxRestarts, long stableUptimeMs, String haltAt, long pollIntervalMs,
            long[] rollbackRetryBackoffMs) {
        // 退避表与三振上限是配套契约（默认都是 3，第 n 次失败取第 n 项）：长度不等说明配置者只改了一半，
        // 运行期会以「第 3 次失败退避越界」的间接形态爆炸——构造期就摊开说清
        if (backoffMs.length != maxRestarts) {
            throw new IllegalArgumentException("backoffMs.length=" + backoffMs.length
                    + " 与 maxRestarts=" + maxRestarts + " 不配套：退避表长度必须等于三振上限");
        }
        this.hbStaleMs = hbStaleMs;
        this.bootOkTimeoutMs = bootOkTimeoutMs;
        this.stopTimeoutMs = stopTimeoutMs;
        this.killGraceMs = killGraceMs;
        this.backoffMs = backoffMs;
        this.maxRestarts = maxRestarts;
        this.stableUptimeMs = stableUptimeMs;
        this.haltAt = haltAt;
        if (pollIntervalMs <= 0) {
            throw new IllegalArgumentException("pollIntervalMs 必须 > 0: " + pollIntervalMs);
        }
        this.pollIntervalMs = pollIntervalMs;
        if (rollbackRetryBackoffMs == null || rollbackRetryBackoffMs.length != 3) {
            // 直接构造（绕过属性解析）传短数组，会在第 N 次重试时数组越界——构造期就摊开说清
            throw new IllegalArgumentException("rollbackRetryBackoffMs 必须恰为 3 项: "
                    + (rollbackRetryBackoffMs == null ? "null" : rollbackRetryBackoffMs.length));
        }
        this.rollbackRetryBackoffMs = rollbackRetryBackoffMs.clone();
    }

    /** 生产默认值：1s/5s/15s 退避、三振、60s 心跳、180s boot-ok、110s 停机、10 分钟稳定窗、1s 轮询、1s/5s/15s 回退重试退避。 */
    public static SupervisorConfig defaults() {
        return new SupervisorConfig(60000L, 180000L, 110000L, 5000L,
                new long[] {1000L, 5000L, 15000L}, 3, 600000L, "", SupervisorLoop.POLL_INTERVAL_MS,
                defaultRollbackRetryBackoffMs());
    }

    /** 从属性覆盖构造：只认已知字段名（缺省用默认），非法值抛 IllegalArgumentException。 */
    public static SupervisorConfig fromProperties(Properties props) {
        return new SupervisorConfig(
                nonNegativeLong(props, "hbStaleMs", 60000L),
                nonNegativeLong(props, "bootOkTimeoutMs", 180000L),
                nonNegativeLong(props, "stopTimeoutMs", 110000L),
                nonNegativeLong(props, "killGraceMs", 5000L),
                backoffMs(props),
                maxRestarts(props),
                nonNegativeLong(props, "stableUptimeMs", 600000L),
                props.getProperty("haltAt", ""),
                positiveLong(props, "pollIntervalMs", SupervisorLoop.POLL_INTERVAL_MS),
                rollbackRetryBackoffMs(props));
    }

    /** 从系统属性 {@code ecat.supervisor.*} 覆盖构造；命名空间里的未知键视为字段名拼写错误，启动即炸。 */
    public static SupervisorConfig fromSystemProperties() {
        Properties scoped = new Properties();
        Properties system = System.getProperties();
        for (String name : system.stringPropertyNames()) {
            if (!name.startsWith(PREFIX)) {
                continue;
            }
            if (name.equals(SupervisorPointer.PATH_PROPERTY)
                    || name.equals(SupervisorPointer.INSTALLER_PROPERTY)) {
                // 指针路径与安装件位置同命名空间但消费方不是本类（§4.5 记账 / 无 previous 回退的底座定位）——
                // 显式放行，否则严格未知键检查会把引导层/实现层的合法契约参数当成拼写错误炸掉
                continue;
            }
            String field = name.substring(PREFIX.length());
            if (!KNOWN_FIELDS.contains(field)) {
                throw new IllegalArgumentException("未知配置字段: " + name + "（已知字段: " + KNOWN_FIELDS + "）");
            }
            scoped.setProperty(field, system.getProperty(name));
        }
        return fromProperties(scoped);
    }

    /** 退避表防御性拷贝——不可变配置不允许外部写穿。 */
    public long[] getBackoffMs() {
        return backoffMs.clone();
    }

    // ---- 内部：解析与校验（非法配置显式炸，不回退默认） ----

    private static final String PREFIX = "ecat.supervisor.";

    private static final Set<String> KNOWN_FIELDS = Collections.unmodifiableSet(
            new HashSet<>(Arrays.asList(
                    "hbStaleMs", "bootOkTimeoutMs", "stopTimeoutMs", "killGraceMs",
                    "backoffMs", "maxRestarts", "stableUptimeMs", "haltAt", "pollIntervalMs",
                    "rollbackRetryBackoffMs")));

    private static long nonNegativeLong(Properties props, String field, long dflt) {
        String raw = props.getProperty(field);
        if (raw == null) {
            return dflt;
        }
        long value;
        try {
            value = Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(field + " 不是整数: \"" + raw + "\"");
        }
        if (value < 0) {
            throw new IllegalArgumentException(field + " 必须 ≥ 0: " + raw);
        }
        return value;
    }

    /** 正整数下限校验（轮询节拍另设 100ms 地板，见 pollIntervalMs）。 */
    private static long positiveLong(Properties props, String field, long dflt) {
        long value = nonNegativeLong(props, field, dflt);
        if (value <= 0) {
            throw new IllegalArgumentException(field + " 必须 > 0: " + value);
        }
        if (field.equals("pollIntervalMs") && value < 100L) {
            // 轮询节拍缝供测试缩短节拍；低于 100ms 时 waitFor 形同忙等，烧 CPU 且拉高调度噪声，
            // 不给生产配置这种值
            throw new IllegalArgumentException(field + " 不低于 100ms（该缝供测试缩短节拍）: " + value);
        }
        return value;
    }

    /** 回退重试退避：逗号分隔毫秒表，恰 3 项、每项 ≥ 0（0 = 重试立即进行，测试用）。 */
    private static long[] rollbackRetryBackoffMs(Properties props) {
        String raw = props.getProperty("rollbackRetryBackoffMs");
        if (raw == null) {
            return defaultRollbackRetryBackoffMs();
        }
        String[] parts = raw.split(",");
        if (parts.length != 3) {
            throw new IllegalArgumentException(
                    "rollbackRetryBackoffMs 须为 3 项逗号分隔毫秒: \"" + raw + "\"");
        }
        long[] values = new long[3];
        for (int i = 0; i < 3; i++) {
            try {
                values[i] = Long.parseLong(parts[i].trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("rollbackRetryBackoffMs 第 " + (i + 1)
                        + " 项不是整数: \"" + parts[i] + "\"");
            }
            if (values[i] < 0) {
                throw new IllegalArgumentException("rollbackRetryBackoffMs 各项必须 ≥ 0: " + raw);
            }
        }
        return values;
    }

    /** 回退重试退避的防御性拷贝。 */
    public long[] getRollbackRetryBackoffMs() {
        return rollbackRetryBackoffMs.clone();
    }

    /** 逗号分隔毫秒表，每项 ≥ 0。 */
    private static long[] backoffMs(Properties props) {
        String raw = props.getProperty("backoffMs");
        if (raw == null) {
            return new long[] {1000L, 5000L, 15000L};
        }
        String[] parts = raw.split(",", -1);
        long[] values = new long[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                values[i] = Long.parseLong(parts[i]);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("backoffMs 第 " + (i + 1) + " 项不是整数: \"" + parts[i] + "\"");
            }
            if (values[i] < 0) {
                throw new IllegalArgumentException("backoffMs 第 " + (i + 1) + " 项必须 ≥ 0: " + parts[i]);
            }
        }
        return values;
    }

    /** 三振上限至少 1：0 会让任何失败立即停机，属配置错误而非策略。 */
    private static int maxRestarts(Properties props) {
        String raw = props.getProperty("maxRestarts");
        if (raw == null) {
            return 3;
        }
        int value;
        try {
            value = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("maxRestarts 不是整数: \"" + raw + "\"");
        }
        if (value < 1) {
            throw new IllegalArgumentException("maxRestarts 必须 ≥ 1: " + raw);
        }
        return value;
    }
}
