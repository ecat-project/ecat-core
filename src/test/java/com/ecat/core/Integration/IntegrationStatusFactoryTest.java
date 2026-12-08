package com.ecat.core.Integration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Arrays;
import java.util.Date;
import java.util.List;

import org.junit.Test;

import com.ecat.core.Integration.LifecycleOutcome.Capability;

/**
 * {@link IntegrationStatusFactory} / {@link LifecycleOutcome} 契约单测：工厂与值对象
 * 是纯函数（无 I/O、无状态、不抛），针对性锁四件事——
 * <ol>
 * <li>五个 Capability 枚举值的能力位映射逐位断言（每一格都是现行返回点实测的组合）；</li>
 * <li>三个命名方法「复制当前能力位、再清一位」逐位断言；</li>
 * <li>未设字段沿用 IntegrationStatus.Builder 默认值（空列表 / lastUpdate=构建时刻 /
 * enabled=false），这是与现状 26 处逐字段构建逐字段一致的根据；</li>
 * <li>失败文本族公开行为（根因链格式与深度上限、防环、整账封顶与代理对回退）——
 * describeException 的格式契约已由 {@link FailureReasonDescribeTest} 覆盖，不重复。</li>
 * </ol>
 */
public class IntegrationStatusFactoryTest {

    // ==================== Capability 能力位映射（逐位） ====================

    /** NONE：四格全 false（锁定拒绝、add 早退、PENDING 受理等返回点）。 */
    @Test
    public void capabilityNone_allBitsFalse() {
        assertCaps(Capability.NONE, false, false, false, false);
    }

    /** RETRYABLE：可启用、可卸载、可升级，不可停用（停过的件没有「停用」可言）。 */
    @Test
    public void capabilityRetryable_enableRemoveUpgradeTrueDisableFalse() {
        assertCaps(Capability.RETRYABLE, true, false, true, true);
    }

    /** RUNNING：可停用、可卸载、可升级，不可再启用。 */
    @Test
    public void capabilityRunning_disableRemoveUpgradeTrueEnableFalse() {
        assertCaps(Capability.RUNNING, false, true, true, true);
    }

    /** REMOVE_ONLY：仅可卸载（enable 缺依赖拒绝）。 */
    @Test
    public void capabilityRemoveOnly_onlyRemoveTrue() {
        assertCaps(Capability.REMOVE_ONLY, false, false, true, false);
    }

    /** UPGRADE_ONLY：仅可升级（依赖者拒绝停用/卸载、有配置条目拒绝卸载）。 */
    @Test
    public void capabilityUpgradeOnly_onlyUpgradeTrue() {
        assertCaps(Capability.UPGRADE_ONLY, false, false, false, true);
    }

    private static void assertCaps(Capability capability, boolean canEnable, boolean canDisable,
            boolean canRemove, boolean canUpgrade) {
        IntegrationStatus status = IntegrationStatusFactory.of("g:a", LifecycleOutcome.builder()
                .state(IntegrationState.STOPPED)
                .capability(capability)
                .build());

        assertEquals("canEnable", canEnable, status.canEnable());
        assertEquals("canDisable", canDisable, status.canDisable());
        assertEquals("canRemove", canRemove, status.canRemove());
        assertEquals("canUpgrade", canUpgrade, status.canUpgrade());
    }

    // ==================== of()：字段映射与未设字段默认值 ====================

    /** 全字段 outcome：逐字段映射 + 锁定位随状态推导（PENDING_* → locked）。 */
    @Test
    public void of_fullOutcome_mapsEveryFieldAndDerivesLockedFromPendingState() {
        List<String> dependencies = Arrays.asList("com.ecat:dep-a");
        List<String> dependents = Arrays.asList("com.ecat:dep-b");

        IntegrationStatus status = IntegrationStatusFactory.of("g:a", LifecycleOutcome.builder()
                .state(IntegrationState.PENDING_ADDED)
                .message("新集成需要调整类加载器层级，请重启系统以加载")
                .capability(Capability.NONE)
                .dependencies(dependencies)
                .dependents(dependents)
                .version("1.0.0")
                .pendingVersion("1.0.1")
                .build());

        assertEquals("g:a", status.getCoordinate());
        assertEquals(IntegrationState.PENDING_ADDED, status.getState());
        assertEquals("新集成需要调整类加载器层级，请重启系统以加载", status.getMessage());
        assertTrue("PENDING_* 状态推导为锁定", status.isLocked());
        assertEquals(dependencies, status.getDependencies());
        assertEquals(dependents, status.getDependents());
        assertEquals("1.0.0", status.getVersion());
        assertEquals("1.0.1", status.getPendingVersion());
        assertEquals("NONE 能力位逐格落到返回对象", false, status.canEnable());
        assertEquals(false, status.canDisable());
        assertEquals(false, status.canRemove());
        assertEquals(false, status.canUpgrade());
        assertFalse("enabled 没有被 outcome 携带 → 沿用 builder 默认 false", status.isEnabled());
    }

    /** 只设 state+message：未设字段全部落到 IntegrationStatus.Builder 默认值——空列表 /
     *  lastUpdate=构建时刻（落在造数前后区间内）/ enabled=false / 能力位全 false。 */
    @Test
    public void of_unsetFields_fallBackToBuilderDefaults() {
        Date before = new Date();

        IntegrationStatus status = IntegrationStatusFactory.of("g:a", LifecycleOutcome.builder()
                .state(IntegrationState.STOPPED)
                .message("集成已添加但未启用")
                .build());

        Date after = new Date();

        assertTrue("dependents 沿用 builder 默认空列表（非 null）", status.getDependents().isEmpty());
        assertTrue("dependencies 沿用 builder 默认空列表（非 null）", status.getDependencies().isEmpty());
        assertFalse("enabled 沿用 builder 默认 false", status.isEnabled());
        assertTrue("lastUpdate=构建时刻，须落在造数区间内（未设时工厂不调 setter）",
                !status.getLastUpdate().before(before) && !status.getLastUpdate().after(after));
        assertFalse("STOPPED 非 PENDING → 锁定位推导为 false", status.isLocked());
        assertNull(status.getVersion());
        assertNull(status.getPendingVersion());
        assertEquals("未设能力位 → builder 默认全 false", false, status.canEnable());
        assertEquals(false, status.canDisable());
        assertEquals(false, status.canRemove());
        assertEquals(false, status.canUpgrade());
    }

    // ==================== 三个命名方法：复制当前能力位、再清一位（逐位） ====================

    /** 当前四格全 true 的替身状态（清位效果逐位可辨）。 */
    private static IntegrationStatus currentWithAllCapsTrue(IntegrationState state) {
        return IntegrationStatus.builder()
                .coordinate("g:a")
                .state(state)
                .canEnable(true)
                .canDisable(true)
                .canRemove(true)
                .canUpgrade(true)
                .build();
    }

    /** enable 非停止态：复制后仅清 canEnable，state/message/isLocked 逐项断言。 */
    @Test
    public void enableNotStopped_copiesCapsAndClearsOnlyCanEnable() {
        IntegrationStatus result = IntegrationStatusFactory.enableNotStopped("g:a",
                currentWithAllCapsTrue(IntegrationState.RUNNING));

        assertEquals(IntegrationState.RUNNING, result.getState());
        assertEquals("集成不是停止状态，无法启用", result.getMessage());
        assertFalse(result.isLocked());
        assertFalse("仅清 canEnable", result.canEnable());
        assertTrue(result.canDisable());
        assertTrue(result.canRemove());
        assertTrue(result.canUpgrade());
    }

    /** disable 非运行态：复制后仅清 canDisable。 */
    @Test
    public void disableNotRunning_copiesCapsAndClearsOnlyCanDisable() {
        IntegrationStatus result = IntegrationStatusFactory.disableNotRunning("g:a",
                currentWithAllCapsTrue(IntegrationState.STOPPED));

        assertEquals(IntegrationState.STOPPED, result.getState());
        assertEquals("集成不是运行状态，无法停用", result.getMessage());
        assertFalse(result.isLocked());
        assertTrue(result.canEnable());
        assertFalse("仅清 canDisable", result.canDisable());
        assertTrue(result.canRemove());
        assertTrue(result.canUpgrade());
    }

    /** upgrade 新 jar 缺：复制后仅清 canUpgrade，带旧版本号与 jar 路径消息。 */
    @Test
    public void upgradeJarMissing_copiesCapsAndClearsOnlyCanUpgrade_withVersionAndPath() {
        IntegrationStatus result = IntegrationStatusFactory.upgradeJarMissing("g:a",
                currentWithAllCapsTrue(IntegrationState.RUNNING), "1.0.0", "/m2/g/a/1.0.1/a-1.0.1.jar");

        assertEquals(IntegrationState.RUNNING, result.getState());
        assertEquals("新版本 JAR 文件不存在: /m2/g/a/1.0.1/a-1.0.1.jar", result.getMessage());
        assertEquals("1.0.0", result.getVersion());
        assertFalse(result.isLocked());
        assertTrue(result.canEnable());
        assertTrue(result.canDisable());
        assertTrue(result.canRemove());
        assertFalse("仅清 canUpgrade", result.canUpgrade());
    }

    // ==================== 失败文本族（describeException 见 FailureReasonDescribeTest） ====================

    /** 根因链：从 failure 的 cause 起逐层拼接（外层由 baseReason 自带），空消息层写「(无消息) at 抛出点」。 */
    @Test
    public void appendRootCauseChain_appendsCauseLayers_emptyMessageLayerKeepsOrigin() {
        RuntimeException chain = new RuntimeException("外层: 连接失败",
                new NullPointerException());

        String text = IntegrationStatusFactory.appendRootCauseChain("启用失败: onStart 失败", chain);

        assertTrue("外层消息由 baseReason 自带，链从 cause 层起拼: " + text,
                text.startsWith("启用失败: onStart 失败 ← NullPointerException: (无消息) at "));
        assertTrue("抛出点须指向真正构造异常的方法与源文件: " + text,
                text.contains(".appendRootCauseChain_appendsCauseLayers_emptyMessageLayerKeepsOrigin("));
    }

    /** 根因链深度上限：从 failure 的 cause 起最多向下 8 层，更深的根因不再拼接。 */
    @Test
    public void appendRootCauseChain_stopsAtEightCauseLayers() {
        Throwable chain = new Exception("layer0");
        for (int i = 1; i <= 12; i++) {
            chain = new Exception("layer" + i, chain);
        }

        String text = IntegrationStatusFactory.appendRootCauseChain("base", chain);

        assertTrue("第 8 层（layer4）仍在链内", text.contains(" ← Exception: layer4"));
        assertFalse("第 9 层起（layer3）不得再拼", text.contains("layer3"));
    }

    /** 根因链防环：cause 链成环（a→b→a）时按已访问集合截断，不无限拼接。 */
    @Test
    public void appendRootCauseChain_breaksCauseCycle() {
        Exception a = new Exception("cycle-a");
        Exception b = new Exception("cycle-b", a);
        a.initCause(b);

        String text = IntegrationStatusFactory.appendRootCauseChain("base", a);

        assertEquals("base ← Exception: cycle-b", text);
    }

    /** describeReason 消息为全空白（非 null）同样按「无消息」处理，带抛出点。 */
    @Test
    public void describeReason_blankMessage_namesMissingMessage() {
        String text = IntegrationStatusFactory.describeReason(new IllegalStateException("   "));

        assertTrue(text, text.startsWith("(无消息), at ")
                && text.contains(".describeReason_blankMessage_namesMissingMessage("));
    }

    /** 整账封顶：不超过 500 字原样返回（不改写合法文本）。 */
    @Test
    public void capFailureReason_withinLimit_returnsUnchanged() {
        String reason = repeat('a', 500);

        assertEquals(reason, IntegrationStatusFactory.capFailureReason(reason));
    }

    /** 整账封顶：超长截断到 500 字（含截断标记），明细层不预先封顶的预算留给前缀。 */
    @Test
    public void capFailureReason_overLimit_capsAt500WithMarker() {
        String reason = repeat('a', 501) + "tail";

        String capped = IntegrationStatusFactory.capFailureReason(reason);

        assertEquals("封顶施于最终文本：总长恰为上限", 500, capped.length());
        assertTrue(capped, capped.endsWith("…(已截断)"));
    }

    /** 截断点落在代理对中间：回退一个单元保住完整字符，不产出孤立高代理项
     *  （SnakeYAML 遇非法 UTF-16 抛 YAMLException 逃出启动）。 */
    @Test
    public void capFailureReason_cutAtSurrogatePair_retreatsOneUnit() {
        // 前 493 个单元 = 'a'×493，第 494/495 单元是一个增补平面字符（高+低代理项）
        String text = repeat('a', 493)
                + new String(Character.toChars(0x1F600))
                + repeat('a', 7);

        String capped = IntegrationStatusFactory.capFailureReason(text);

        assertEquals("回退一个单元后保留段 + 标记", 493 + "…(已截断)".length(), capped.length());
        assertTrue(capped, capped.endsWith("…(已截断)"));
        char lastKept = capped.charAt(capped.length() - "…(已截断)".length() - 1);
        assertFalse("保留段末不得是孤立高代理项", Character.isHighSurrogate(lastKept));
        assertFalse(Character.isLowSurrogate(lastKept));
    }

    private static String repeat(char c, int count) {
        StringBuilder builder = new StringBuilder(count);
        for (int i = 0; i < count; i++) {
            builder.append(c);
        }
        return builder.toString();
    }
}
