package com.ecat.core.Supervisor;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.fail;

import java.util.Properties;

import org.junit.Test;

/**
 * SupervisorConfig 测试：默认值、Properties 覆盖、系统属性覆盖、非法值一律 IllegalArgumentException。
 * 阈值经 ecat.supervisor.* 可配是既定契约（集成测试靠它缩短节拍），非法配置必须启动即炸。
 */
public class SupervisorConfigTest {

    @Test
    public void defaultsMatchContract() {
        SupervisorConfig c = SupervisorConfig.defaults();
        assertEquals(60000L, c.getHbStaleMs());
        assertEquals(180000L, c.getBootOkTimeoutMs());
        assertEquals(110000L, c.getStopTimeoutMs());
        assertEquals(5000L, c.getKillGraceMs());
        assertArrayEquals(new long[] {1000L, 5000L, 15000L}, c.getBackoffMs());
        assertEquals(3, c.getMaxRestarts());
        assertEquals(600000L, c.getStableUptimeMs());
        assertEquals("", c.getHaltAt());
    }

    @Test
    public void propertiesOverrideSingleField() {
        Properties p = new Properties();
        p.setProperty("hbStaleMs", "5000");
        SupervisorConfig c = SupervisorConfig.fromProperties(p);
        assertEquals(5000L, c.getHbStaleMs());
        assertEquals("未覆盖字段保持默认", 180000L, c.getBootOkTimeoutMs());
    }

    @Test
    public void propertiesOverrideBackoffAndString() {
        // 退避表与 maxRestarts 配套：默认 maxRestarts=3，覆盖表也须 3 项
        Properties p = new Properties();
        p.setProperty("backoffMs", "100,200,300");
        p.setProperty("haltAt", "AFTER_KILL");
        SupervisorConfig c = SupervisorConfig.fromProperties(p);
        assertArrayEquals(new long[] {100L, 200L, 300L}, c.getBackoffMs());
        assertEquals("AFTER_KILL", c.getHaltAt());
    }

    @Test
    public void unrelatedPropertiesIgnored() {
        Properties p = new Properties();
        p.setProperty("java.version", "1.8");
        p.setProperty("backoffMs", "100,200");
        p.setProperty("maxRestarts", "2");
        SupervisorConfig c = SupervisorConfig.fromProperties(p);
        assertEquals(2, c.getMaxRestarts());
        assertArrayEquals("配套校验按配套后的口径验证", new long[] {100L, 200L}, c.getBackoffMs());
    }

    @Test
    public void invalidNumbersRejected() {
        assertInvalid("hbStaleMs", "-1");
        assertInvalid("hbStaleMs", "abc");
        assertInvalid("bootOkTimeoutMs", "");
        assertInvalid("maxRestarts", "0");
        assertInvalid("maxRestarts", "-3");
        assertInvalid("stableUptimeMs", "-600000");
    }

    @Test
    public void invalidBackoffRejected() {
        assertInvalid("backoffMs", "");
        assertInvalid("backoffMs", "1000,,3000");
        assertInvalid("backoffMs", "1000,-2000,3000");
        assertInvalid("backoffMs", "1000,x,3000");
    }

    @Test
    public void systemPropertyOverride() {
        System.setProperty("ecat.supervisor.hbStaleMs", "1234");
        try {
            assertEquals(1234L, SupervisorConfig.fromSystemProperties().getHbStaleMs());
        } finally {
            System.clearProperty("ecat.supervisor.hbStaleMs");
        }
    }

    @Test
    public void unknownSystemPropertyInNamespaceRejected() {
        // 命名空间里的未知键大概率是字段名拼写错误——启动即炸好过静默用默认值
        System.setProperty("ecat.supervisor.hbStale", "1234");
        try {
            SupervisorConfig.fromSystemProperties();
            fail("ecat.supervisor.* 里的未知键必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        } finally {
            System.clearProperty("ecat.supervisor.hbStale");
        }
    }

    @Test
    public void backoffMsDefensiveCopy() {
        SupervisorConfig c = SupervisorConfig.defaults();
        c.getBackoffMs()[0] = 99999L;
        assertArrayEquals("外部改动不得穿透不可变配置", new long[] {1000L, 5000L, 15000L}, c.getBackoffMs());
    }

    @Test
    public void backoffLengthMustMatchMaxRestarts() {
        // 退避表与三振上限是配套契约：2 档退避配 3 次重起，第 3 次失败时退避表越界——
        // 必须构造期就炸，不能等到运行期才由 BackoffSchedule 兜出异常
        try {
            SupervisorConfig.fromProperties(props("backoffMs", "1000,5000", "maxRestarts", "3"));
            fail("退避表长度与 maxRestarts 不配套必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        }
    }

    @Test
    public void systemPropertyBackoffMismatchRejected() {
        System.setProperty("ecat.supervisor.backoffMs", "1000,5000");
        try {
            SupervisorConfig.fromSystemProperties();
            fail("系统属性路径同样必须校验退避表与 maxRestarts 配套");
        } catch (IllegalArgumentException expected) {
            // 契约明确
        } finally {
            System.clearProperty("ecat.supervisor.backoffMs");
        }
    }

    private static Properties props(String... kv) {
        Properties p = new Properties();
        for (int i = 0; i < kv.length; i += 2) {
            p.setProperty(kv[i], kv[i + 1]);
        }
        return p;
    }

    private void assertInvalid(String field, String value) {
        Properties p = new Properties();
        p.setProperty(field, value);
        try {
            SupervisorConfig.fromProperties(p);
            fail(field + "=" + value + " 必须抛 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 契约明确：非法配置不兜底
        }
    }

    /** 引导层注入的安装件位置属性（回退退底座契约键）不是配置字段：未知键检查必须放行，
     * 否则每个受护启动都会因它退 1（子进程 IT s1–s5 实测踩中）。 */
    @Test
    public void fromSystemPropertiesToleratesInstallerProperty() {
        System.setProperty("ecat.supervisor.installer", "/opt/ecat/ecat-core.jar");
        try {
            SupervisorConfig config = SupervisorConfig.fromSystemProperties();
            assertEquals("放行且不影响字段解析", 60000L, config.getHbStaleMs());
        } finally {
            System.clearProperty("ecat.supervisor.installer");
        }
    }

    /** 轮询节拍下限 100ms：低于它 waitFor 近忙等烧 CPU；该缝供测试缩短节拍，不给生产调小用。 */
    @Test
    public void pollIntervalBelowFloorRejected() {
        java.util.Properties props = new java.util.Properties();
        props.setProperty("pollIntervalMs", "50");
        try {
            SupervisorConfig.fromProperties(props);
            fail("低于 100ms 的轮询节拍必须拒绝");
        } catch (IllegalArgumentException e) {
            org.junit.Assert.assertTrue(e.getMessage().contains("100"));
        }
        props.setProperty("pollIntervalMs", "100");
        assertEquals(100L, SupervisorConfig.fromProperties(props).getPollIntervalMs());
    }
}
