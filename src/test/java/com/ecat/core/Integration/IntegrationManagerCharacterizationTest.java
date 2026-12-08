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

package com.ecat.core.Integration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.text.ParseException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.LoggerContext;

import static org.mockito.Mockito.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ecat.core.Bus.BusRegistry;
import com.ecat.core.Bus.BusTopic;
import com.ecat.core.Bus.event.BusEvent;
import com.ecat.core.Bus.event.IntegrationLifecycleEvent;
import com.ecat.core.ConfigEntry.ConfigEntryRegistry;
import com.ecat.core.ConfigFlow.ConfigFlowRegistry;
import com.ecat.core.EcatCore;
import com.ecat.core.State.StateManager;
import com.ecat.core.Utils.LoadJarResult;
import com.ecat.core.Version.CoreVersionsTestAccess;

import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;

/**
 * IntegrationManager 重构前特征测试：把重构设计 §4.1 保序表的 31 个特征结果逐字段钉死
 * （state、四能力位、isLocked、message 逐字、deps/dependents/version/pendingVersion、
 * coordinate），外加每个返回点的 yml 落盘全量读回逐键比对（写没写、写了什么）、零写断言
 * （fileKey+mtime+size，tmp+rename 必换 fileKey）、生命周期事件有无（action+effect）。
 * 另含 §4.3 点名的 3 条副作用序探针与 5 条入口日志行断言。
 *
 * <p>缝的使用边界（设计 §3.4-G，五刀零改的保证）：设 yml 路径只用 5 参 public 构造器；
 * 判零写用纯文件系统观测；替身实例化只经本测试一个适配器子类接入（覆写 protected
 * instantiateIntegration、懒读委托）——装载缝迁入 IntegrationLoader 时只改适配器一处，断言体零改。
 * D2/M2/Q-FOUND 三条需要的「非空初始依赖者」经 public {@code loadIntegrations()} 最小
 * boot 由 saveInitialDependencySnapshot 自然建立，零反射。
 *
 * <p>红预测（变异靶面）：31 个结果各自的消息文案/能力位/落盘键值/事件/零写断言在对应
 * 生产行为被临时变异时必红——变异记录见特征测试验证报告。
 */
public class IntegrationManagerCharacterizationTest {

    private static final String GROUP = "com.ecat";
    private static final String VERSION = "1.0.0";

    @Mock
    private EcatCore core;
    @Mock
    private IntegrationRegistry integrationRegistry;
    @Mock
    private StateManager stateManager;
    @Mock
    private ConfigFlowRegistry flowRegistry;
    @Mock
    private ConfigEntryRegistry entryRegistry;

    private AutoCloseable mocks;
    private BusRegistry bus;
    /** lifecycle 事件捕获（payload=IntegrationLifecycleEvent），boot 的 ALL_LOADED 走别的 topic 不混入。 */
    private final List<BusEvent<?>> lifecycleEvents = new CopyOnWriteArrayList<>();
    private File testDir;
    private Path ymlPath;
    private String originalUserHome;
    private Supplier<String> savedVersionSource;

    private IntegrationManager manager;

    // ==================== 适配器：装载缝迁入 IntegrationLoader 时只改这一处（§3.4-G 硬前提） ====================

    /**
     * 测试本地适配器：经 5 参构造器注入 yml 路径（零改缝），覆写门面包级虚工厂
     * newIntegrationLoader 返回 Loader 子类、在子类里覆写包级虚 instantiateIntegration
     * 返回替身实例（protected 缝已随装载机制迁入 IntegrationLoader，特征测试承诺的「只改适配器一处」）。
     *
     * <p><b>懒读委托（硬前提①）</b>：委托 Supplier 保存字段、在 Loader 子类的
     * instantiateIntegration 方法体内才调用——工厂被门面构造器虚调用时测试侧替身配置
     * 可能尚未就位；急切读取会拿到 null，R7/E6 以另一种失败文本落进 E5 形态，
     * 「迁移前后各跑一次绿」挡不住，故约定在装载真正发生时才取。
     */
    private final class StubbedManager extends IntegrationManager {

        private final Supplier<CharacterizationStubIntegration> delegate;

        StubbedManager(Supplier<CharacterizationStubIntegration> delegate) {
            super(core, integrationRegistry, stateManager,
                ymlPath.toAbsolutePath().toString(), itemYmlPath());
            this.delegate = delegate;
        }

        @Override
        IntegrationLoader newIntegrationLoader(EcatCore core, IntegrationRegistry registry,
                                               IntegrationConfigStore store) {
            return new IntegrationLoader(core, registry, store) {
                @Override
                LoadJarResult instantiateIntegration(IntegrationInfo info,
                                                     List<IntegrationInfo> loadOrder) throws Exception {
                    // 懒读点：此刻（装载发生时）才向测试用例要替身实例（硬前提①）
                    CharacterizationStubIntegration stub = delegate.get();
                    return new LoadJarResult(stub,
                        (URLClassLoader) Thread.currentThread().getContextClassLoader());
                }
            };
        }
    }

    private String itemYmlPath() {
        return new File(testDir, "integrations/items/%s.yml").getAbsolutePath();
    }

    // ==================== 生命周期 ====================

    @Before
    public void setUp() throws Exception {
        mocks = MockitoAnnotations.openMocks(this);
        // requires_core 门版本缝：夹具 jar 声明 ^4.0.0，current 注 4.0.0 恒满足
        savedVersionSource = CoreVersionsTestAccess.currentSource();
        CoreVersionsTestAccess.injectSource(() -> "4.0.0");

        testDir = new File("target", ".ecat-im-characterization");
        deleteRecursively(testDir);
        assertTrue("测试目录创建失败: " + testDir, testDir.mkdirs() || testDir.isDirectory());

        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", testDir.getAbsolutePath());

        ymlPath = new File(testDir, "core/integrations.yml").toPath();
        Files.createDirectories(ymlPath.getParent());
        // 预置带版本戳的最小文档：零写断言的基线文件必须先存在，
        // 否则首个读操作会触发首启建文件（一次合法写盘），污染零写比对
        writeRawYml("version: '4.0'\nintegrations: {}\n");

        bus = new BusRegistry();
        bus.subscribe(BusTopic.INTEGRATION_LIFECYCLE.getTopicName(), lifecycleEvents::add);

        whenBusCoreAvailable();
        // 两个 registry 的打桩上移到构造之前（评审 Y7）：门面在调用时才经 core 取
        // （生产 L287/L296），打桩滞后会隐含依赖「调用时才取」的时序，改构造期
        // 装配时这两处要么红要么被迫回改——上移后零成本消除
        when(core.getEntryRegistry()).thenReturn(entryRegistry);
        when(core.getFlowRegistry()).thenReturn(flowRegistry);
        manager = new StubbedManager(() -> new CharacterizationStubIntegration());
    }

    @After
    public void tearDown() throws Exception {
        System.setProperty("user.home", originalUserHome);
        CoreVersionsTestAccess.injectSource(savedVersionSource);
        mocks.close();
        deleteRecursively(testDir);
    }

    private void whenBusCoreAvailable() {
        when(core.getBusRegistry()).thenReturn(bus);
    }

    // ==================== add：R1–R7（含 R4 两个场景） ====================

    /** R1 已存在：当前状态 + 能力位全 false，零副作用。 */
    @Test
    public void r1_addAlreadyExists_returnsCurrentStateAllCapsFalse() throws Exception {
        seedYml(entries(entry("alpha", true, "RUNNING")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.addIntegration(coord("alpha"), gav());
        long t1 = System.currentTimeMillis();

        assertEquals(coord("alpha"), s.getCoordinate());
        assertEquals(IntegrationState.RUNNING, s.getState());
        assertEquals("集成已存在", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("alpha"), false, false, false, false);
        assertTrue("R1 不带依赖", s.getDependencies().isEmpty());
        assertTrue("R1 不带依赖者", s.getDependents().isEmpty());
        assertNull("R1 不带 version", s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** R2 缺字段：无 jar 无 yml 副作用。 */
    @Test
    public void r2_addMissingFields_returnsStoppedMissingMessage() throws Exception {
        YmlStamp before = stampYml();
        Map<String, Object> config = new HashMap<>();
        config.put("groupId", GROUP);
        config.put("artifactId", "alpha");

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.addIntegration(coord("alpha"), config);
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("配置缺少必要字段 (groupId, artifactId, version)", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("alpha"), false, false, false, false);
        assertTrue(s.getDependencies().isEmpty());
        assertTrue("R2 dependents=默认空（评审 J4）", s.getDependents().isEmpty());
        assertNull("R2 version=默认无（评审 J4）", s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** R3 jar 缺：消息带完整 jar 路径（user.home 拼 .m2 仓）。 */
    @Test
    public void r3_addJarMissing_returnsStoppedWithJarPath() throws Exception {
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.addIntegration(coord("alpha"), gav());
        long t1 = System.currentTimeMillis();

        String expectedJarPath = System.getProperty("user.home")
            + "/.m2/repository/com/ecat/alpha/1.0.0/alpha-1.0.0.jar";
        assertEquals("JAR 文件不存在: " + expectedJarPath, s.getMessage());
        assertEquals(IntegrationState.STOPPED, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("alpha"), false, false, false, false);
        assertTrue("R3 dependents=默认空（评审 J4）", s.getDependents().isEmpty());
        assertNull("R3 version=默认无（评审 J4）", s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** R4-A 需重启且未启用：yml 预写 _deleted+enabled=false 条目（安装链反向场景），
     *  jar 声明依赖 → 需调整层级分支的未启用出口。 */
    @Test
    public void r4a_addNeedsAdjustmentDisabledEntry_returnsStoppedEnableable() throws Exception {
        Map<String, Object> alpha = entry("alpha", false, "STOPPED");
        alpha.put("_deleted", true);
        // Z6：预置白名单外三键，add 落盘的去留从此逐键断言（评审 H18/H17c 的牙）
        alpha.put("failureReason", "旧失败原因");
        alpha.put("oldVersion", "0.9.0");
        alpha.put("pendingVersion", "0.9.0");
        seedYml(entries(alpha));
        fixtureJar("alpha", true, "com.ecat:delta");

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.addIntegration(coord("alpha"), gav());
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("集成已添加但未启用", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("alpha"), true, false, true, true);
        assertEquals(list("com.ecat:delta"), s.getDependencies());
        assertTrue(s.getDependents().isEmpty());
        assertEquals(VERSION, s.getVersion());
        // 落盘逐键：白名单重建 + _deleted 被原样带回（附录 B #6 的既有事实，特征钉住）；
        // Z6：failureReason/oldVersion 被白名单丢弃、pendingVersion 被放行——逐键断言（评审 H18/H17c）
        assertYmlEntry(coord("alpha"), mapOf(
            "groupId", GROUP, "artifactId", "alpha", "version", VERSION,
            "enabled", false, "state", "STOPPED", "_deleted", true,
            "pendingVersion", "0.9.0"));
        assertIntegrationsOnly(coord("alpha"));
        assertNoEvent();
    }

    /** R4-C 不需调整且未启用：jar 无依赖声明 → 分支 C 出口（与 R4-A 同文案同能力位、deps 为空）。 */
    @Test
    public void r4c_addNoAdjustmentDisabledEntry_returnsStoppedEnableable() throws Exception {
        Map<String, Object> alpha = entry("alpha", false, "STOPPED");
        alpha.put("_deleted", true);
        // Z6：预置白名单外三键（评审 H18/H17c 的牙）
        alpha.put("failureReason", "旧失败原因");
        alpha.put("oldVersion", "0.9.0");
        alpha.put("pendingVersion", "0.9.0");
        seedYml(entries(alpha));
        fixtureJar("alpha", true);

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.addIntegration(coord("alpha"), gav());
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("集成已添加但未启用", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("alpha"), true, false, true, true);
        assertTrue(s.getDependencies().isEmpty());
        assertEquals(VERSION, s.getVersion());
        // Z6：failureReason/oldVersion 丢弃、pendingVersion 放行、_deleted 回带（白名单逐键）
        assertYmlEntry(coord("alpha"), mapOf(
            "groupId", GROUP, "artifactId", "alpha", "version", VERSION,
            "enabled", false, "state", "STOPPED", "_deleted", true,
            "pendingVersion", "0.9.0"));
        assertIntegrationsOnly(coord("alpha"));
        assertNoEvent();
    }

    /** R5 需重启：新坐标（yml 仅 _deleted 残条：isIntegrationPresent=false 但条目取得到，
     *  enabled 取自 yml）+ jar 声明依赖（初始快照缺位 → 恒需调整）→ PENDING_ADDED + 锁定。 */
    @Test
    public void r5_addNeedsAdjustmentNewEntry_returnsPendingAddedLocked() throws Exception {
        Map<String, Object> alpha = entry("alpha", true, null);
        alpha.put("_deleted", true);
        // Z6：预置白名单外三键（评审 H18/H17c 的牙）
        alpha.put("failureReason", "旧失败原因");
        alpha.put("oldVersion", "0.9.0");
        alpha.put("pendingVersion", "0.9.0");
        seedYml(entries(alpha));
        fixtureJar("alpha", true, "com.ecat:delta");

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.addIntegration(coord("alpha"), gav());
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.PENDING_ADDED, s.getState());
        assertEquals("新集成需要调整类加载器层级，请重启系统以加载", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("alpha"), false, false, false, false);
        assertEquals(list("com.ecat:delta"), s.getDependencies());
        assertTrue(s.getDependents().isEmpty());
        assertEquals(VERSION, s.getVersion());
        // Z6：PENDING_ADDED 落盘同样走白名单——三键去留逐键断言
        assertYmlEntry(coord("alpha"), mapOf(
            "groupId", GROUP, "artifactId", "alpha", "version", VERSION,
            "enabled", true, "state", "PENDING_ADDED", "_deleted", true,
            "pendingVersion", "0.9.0"));
        assertIntegrationsOnly(coord("alpha"));
        assertExactly(triple(coord("alpha"),
            IntegrationLifecycleEvent.Action.ADDED,
            IntegrationLifecycleEvent.Effect.PENDING_RESTART));
    }

    /** R6 热加载失败：先卸载回滚再落盘 STOPPED，消息=「热加载失败: 」+原因（无根因链），
     *  可重试能力位，不发事件。回滚卸载（Z1/H01）经 mock registry 的 unregister verify 观测。
     *  注（Z6 范围）：本分支热加载要求候选坐标不在 yml/registry 推导集（deriveLoadOrder
     *  输入态校验），预置 alpha 条目会把场景改写成另一失败文本——目标条目的白名单三键
     *  去留钉在共用同一 saveIntegrationConfig 路径的 r4a/r4c/r5。 */
    @Test
    public void r6_addHotLoadFailure_returnsRetryableWithBareReason() throws Exception {
        fixtureJar("alpha", true);
        RuntimeException failure = new RuntimeException("stub 启动失败");
        manager = new StubbedManager(() -> new CharacterizationStubIntegration(null, null, failure));

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.addIntegration(coord("alpha"), gav());
        long t1 = System.currentTimeMillis();

        assertEquals("热加载失败: onStart 失败: " + coord("alpha"), s.getMessage());
        assertEquals(IntegrationState.STOPPED, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("alpha"), true, false, true, true);
        assertTrue(s.getDependencies().isEmpty());
        assertTrue("R6 dependents=默认空（评审 J4）", s.getDependents().isEmpty());
        assertEquals(VERSION, s.getVersion());
        // Z1：回滚=卸载半加载残留（§4.1 add 步骤 9），无条件走 registry.unregister（H01 的牙）
        verify(integrationRegistry).unregister(coord("alpha"));
        assertYmlEntry(coord("alpha"), mapOf(
            "groupId", GROUP, "artifactId", "alpha", "version", VERSION,
            "enabled", false, "state", "STOPPED"));
        assertIntegrationsOnly(coord("alpha"));
        assertNoEvent();
    }

    /** R7 热加载成功：先装载后落盘 RUNNING，消息逐字、ADDED/ACTIVE 已发。
     *  注（Z6 范围）：同 r6——热加载分支候选必须不在 yml，白名单三键去留在 r4a/r4c/r5 钉。 */
    @Test
    public void r7_addHotLoadSuccess_returnsRunningDisableable() throws Exception {
        fixtureJar("alpha", true);

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.addIntegration(coord("alpha"), gav());
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.RUNNING, s.getState());
        assertEquals("集成已成功加载", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("alpha"), false, true, true, true);
        assertTrue(s.getDependencies().isEmpty());
        assertTrue("R7 dependents=默认空（评审 J4）", s.getDependents().isEmpty());
        assertEquals(VERSION, s.getVersion());
        assertYmlEntry(coord("alpha"), mapOf(
            "groupId", GROUP, "artifactId", "alpha", "version", VERSION,
            "enabled", true, "state", "RUNNING"));
        assertIntegrationsOnly(coord("alpha"));
        assertExactly(triple(coord("alpha"),
            IntegrationLifecycleEvent.Action.ADDED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    // ==================== enable：E1–E7 ====================

    /** E1 锁定：当前 PENDING 状态原样返回 + 拒绝文案，零副作用。 */
    @Test
    public void e1_enableLockedCoordinate_rejected() throws Exception {
        seedYml(entries(entry("bravo", true, "PENDING_ADDED")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.enableIntegration(coord("bravo"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.PENDING_ADDED, s.getState());
        assertEquals("集成处于待重启状态，禁止操作", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("bravo"), false, false, false, false);
        assertNoWrite(before);
        assertNoEvent();
    }

    /** E2 非停止态：当前 state + 当前查询能力位（RUNNING 无初始依赖者 → 可停用可卸载可升级）。 */
    @Test
    public void e2_enableNotStopped_rejectedWithCurrentCaps() throws Exception {
        seedYml(entries(entry("bravo", true, "RUNNING")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.enableIntegration(coord("bravo"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.RUNNING, s.getState());
        assertEquals("集成不是停止状态，无法启用", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("bravo"), false, true, true, true);
        assertNoWrite(before);
        assertNoEvent();
    }

    /** E2b 非停止态 + 有初始依赖者（评审 Y4/H10）：boot 后 delta 带初始依赖者 [echo] →
     *  canRemove=false 与 canUpgrade=true 取值可区分（「- - - +」形态）。 */
    @Test
    public void e2b_enableNotStoppedWithInitialDependents_canRemoveDiffersFromCanUpgrade() throws Exception {
        bootEchoDependingOnDelta();
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.enableIntegration(coord("delta"));
        long t1 = System.currentTimeMillis();

        assertEquals(coord("delta"), s.getCoordinate());
        assertEquals(IntegrationState.RUNNING, s.getState());
        assertEquals("集成不是停止状态，无法启用", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("delta"), false, false, false, true);
        assertNoWrite(before);
        assertNoEvent();
    }

    /** E3a 依赖未登记：文案列缺失依赖，REMOVE_ONLY 能力位，当前字段原样。 */
    @Test
    public void e3a_enableMissingDependency_rejected() throws Exception {
        seedYml(entries(entry("bravo", false, "STOPPED")));
        fixtureJar("bravo", true, "com.ecat:charlie");
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.enableIntegration(coord("bravo"));
        long t1 = System.currentTimeMillis();

        assertEquals("缺少依赖: com.ecat:charlie。请先安装这些依赖。", s.getMessage());
        assertEquals(IntegrationState.STOPPED, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("bravo"), false, false, true, false);
        assertEquals(list("com.ecat:charlie"), s.getDependencies());
        assertTrue(s.getDependents().isEmpty());
        assertEquals(VERSION, s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** E3b 依赖未启用：文案列未启用依赖，其余同 E3a。 */
    @Test
    public void e3b_enableDisabledDependency_rejected() throws Exception {
        seedYml(entries(entry("bravo", false, "STOPPED"), entry("charlie", false, "STOPPED")));
        fixtureJar("bravo", true, "com.ecat:charlie");
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.enableIntegration(coord("bravo"));
        long t1 = System.currentTimeMillis();

        assertEquals("依赖未启用: com.ecat:charlie。请先启用这些依赖。", s.getMessage());
        assertEquals(IntegrationState.STOPPED, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("bravo"), false, false, true, false);
        assertEquals(list("com.ecat:charlie"), s.getDependencies());
        assertTrue("E3b dependents=当前（评审 J4）", s.getDependents().isEmpty());
        assertEquals("E3b version=当前（评审 J4）", VERSION, s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** E4 需层级调整：落盘 PENDING_ADDED + ENABLED/PENDING_RESTART，锁定。 */
    @Test
    public void e4_enableNeedsHierarchyChange_returnsPendingAddedLocked() throws Exception {
        Map<String, Object> charlie = entry("charlie", true, "STOPPED");
        charlie.put("update", "2026-12-08 00:00:00");
        seedYml(entries(entry("bravo", false, "STOPPED"), charlie));
        fixtureJar("bravo", true, "com.ecat:charlie");

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.enableIntegration(coord("bravo"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.PENDING_ADDED, s.getState());
        assertEquals("集成需要调整 ClassLoader 层级，请重启系统以生效", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("bravo"), false, false, false, false);
        assertEquals(list("com.ecat:charlie"), s.getDependencies());
        assertTrue(s.getDependents().isEmpty());
        assertEquals(VERSION, s.getVersion());
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", true, "state", "PENDING_ADDED"));
        // Y5：写盘后旁路条目逐键等于预置值（评审 H12）——落盘只许改写目标分支，不许扫全文档
        assertYmlEntry(coord("charlie"), mapOf(
            "groupId", GROUP, "artifactId", "charlie", "version", VERSION,
            "enabled", true, "state", "STOPPED", "update", "2026-12-08 00:00:00"));
        assertIntegrationsOnly(coord("bravo"), coord("charlie"));
        assertExactly(triple(coord("bravo"),
            IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.PENDING_RESTART));
    }

    /** E5 热加载失败：回滚卸载 + 在本分支读快照上落 STOPPED+failureReason（带根因链整账），
     *  消息=落盘 failureReason 同文，可重试，不发事件。 */
    @Test
    public void e5_enableHotLoadFailure_rollsBackWithRootCauseChain() throws Exception {
        seedYml(entries(entry("bravo", false, "STOPPED")));
        fixtureJar("bravo", true);
        RuntimeException failure = new RuntimeException("stub 启动失败");
        manager = new StubbedManager(() -> new CharacterizationStubIntegration(null, null, failure));

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.enableIntegration(coord("bravo"));
        long t1 = System.currentTimeMillis();

        String expectedReason = "启用失败: onStart 失败: " + coord("bravo")
            + " ← RuntimeException: stub 启动失败";
        assertEquals(expectedReason, s.getMessage());
        assertEquals(IntegrationState.STOPPED, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("bravo"), true, false, true, true);
        assertTrue(s.getDependencies().isEmpty());
        assertTrue(s.getDependents().isEmpty());
        assertEquals(VERSION, s.getVersion());
        // 落盘逐键：enabled 保持预置 false（失败回滚不翻 enabled），failureReason=消息同文
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", false, "state", "STOPPED", "failureReason", expectedReason));
        // Z1：回滚=卸载半加载残留（§4.1 enable 步骤 6 的失败分支），经 unregister 观测（H01 的牙）
        verify(integrationRegistry).unregister(coord("bravo"));
        assertIntegrationsOnly(coord("bravo"));
        assertNoEvent();
    }

    /** E6 成功：执行+落盘 RUNNING 后重读——enabled=true、消息=查询文本、能力位按查询规则。 */
    @Test
    public void e6_enableHotLoadSuccess_rereadRunning() throws Exception {
        seedYml(entries(entry("bravo", false, "STOPPED")));
        fixtureJar("bravo", true);

        IntegrationStatus s = manager.enableIntegration(coord("bravo"));

        assertEquals(IntegrationState.RUNNING, s.getState());
        assertEquals("功能正常运行", s.getMessage());
        assertFalse(s.isLocked());
        assertTrue("重读对象 enabled=真相值", s.isEnabled());
        assertCaps(s, coord("bravo"), false, true, true, true);
        assertTrue(s.getDependencies().isEmpty());
        assertTrue(s.getDependents().isEmpty());
        assertEquals(VERSION, s.getVersion());
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", true, "state", "RUNNING"));
        assertIntegrationsOnly(coord("bravo"));
        assertExactly(triple(coord("bravo"),
            IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    /** E7 yml 未登记坐标（守卫外路径）：不执行不落盘，但 ENABLED/ACTIVE 照发，返回「集成不存在」。 */
    @Test
    public void e7_enableUnregisteredCoordinate_zeroWriteButEventFired() throws Exception {
        YmlStamp before = stampYml();

        IntegrationStatus s = manager.enableIntegration(coord("bravo"));

        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("集成不存在", s.getMessage());
        assertFalse(s.isLocked());
        assertCaps(s, coord("bravo"), false, false, false, false);
        assertTrue(s.getDependencies().isEmpty());
        assertTrue("E7 dependents=查询结果空（评审 J4）", s.getDependents().isEmpty());
        assertNull(s.getVersion());
        assertNoWrite(before);
        assertIntegrationsOnly();
        assertExactly(triple(coord("bravo"),
            IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    /** E6b 再启用分支（disable→再启用的唯一通路，评审 Z2/H04）：实例已在 → 直接
     *  integration.onStart()（不经看门狗 GuardedExecutor）+ loadEntries，落盘 RUNNING
     *  （清 failureReason），发 ENABLED/ACTIVE，不卸载。 */
    @Test
    public void e6b_enableRegisteredInstance_resumesWithDirectOnStart() throws Exception {
        seedYml(entries(entry("bravo", false, "STOPPED")));
        List<String> started = new CopyOnWriteArrayList<>();
        when(integrationRegistry.getIntegration(coord("bravo")))
            .thenReturn(new CharacterizationStubIntegration(started::add, null, null));
        YmlStamp before = stampYml();

        IntegrationStatus s = manager.enableIntegration(coord("bravo"));

        assertEquals(coord("bravo"), s.getCoordinate());
        assertEquals(IntegrationState.RUNNING, s.getState());
        assertEquals("功能正常运行", s.getMessage());
        assertFalse(s.isLocked());
        assertCaps(s, coord("bravo"), false, true, true, true);
        assertEquals("onStart 恰触发一次（直接调用不经看门狗，H04 的牙）", 1, started.size());
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", true, "state", "RUNNING"));
        assertIntegrationsOnly(coord("bravo"));
        verify(integrationRegistry, never()).unregister(coord("bravo"));
        assertExactly(triple(coord("bravo"),
            IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    /** E5b 实例已在 + onStart 抛（评审 Z2/H04，附录 B11 现状事实）：回滚卸载对「实例原在」
     *  分支同样生效——原在实例也被注销；落盘 STOPPED+failureReason，无事件。与 E5 不同：
     *  本分支直接调 onStart（不经看门狗），异常是原始 RuntimeException——无「onStart 失败:
     *  坐标」包裹、无根因链可接（cause=null），消息=「启用失败: 」+原始异常文本。 */
    @Test
    public void e5b_enableRegisteredInstanceOnStartFails_unloadsOriginalInstance() throws Exception {
        seedYml(entries(entry("bravo", false, "STOPPED")));
        RuntimeException failure = new RuntimeException("stub 启动失败");
        when(integrationRegistry.getIntegration(coord("bravo")))
            .thenReturn(new CharacterizationStubIntegration(null, null, failure));

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.enableIntegration(coord("bravo"));
        long t1 = System.currentTimeMillis();

        String expectedReason = "启用失败: stub 启动失败";
        assertEquals(coord("bravo"), s.getCoordinate());
        assertEquals(expectedReason, s.getMessage());
        assertEquals(IntegrationState.STOPPED, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("bravo"), true, false, true, true);
        // 原在实例同样被回滚卸载（两分支共用 unload，§4.1 enable 步骤 6 异常分支）
        verify(integrationRegistry).unregister(coord("bravo"));
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", false, "state", "STOPPED", "failureReason", expectedReason));
        assertIntegrationsOnly(coord("bravo"));
        assertNoEvent();
    }

    // ==================== disable：D1–D4 ====================

    /** D1 锁定：当前 PENDING 状态 + 拒绝文案，零副作用。 */
    @Test
    public void d1_disableLockedCoordinate_rejected() throws Exception {
        seedYml(entries(entry("golf", true, "PENDING_UPGRADE")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.disableIntegration(coord("golf"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.PENDING_UPGRADE, s.getState());
        assertEquals("集成处于待重启状态，禁止操作", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("golf"), false, false, false, false);
        assertNoWrite(before);
        assertNoEvent();
    }

    /** D2 有初始依赖者：state 硬编码 RUNNING + 依赖者文案（初始快照），仅保留升级位。 */
    @Test
    public void d2_disableWithInitialDependents_hardcodesRunningState() throws Exception {
        bootEchoDependingOnDelta();
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.disableIntegration(coord("delta"));
        long t1 = System.currentTimeMillis();

        assertEquals("RUNNING（硬编码，不取当前状态）", IntegrationState.RUNNING, s.getState());
        assertEquals("无法停用：此集成在初始加载时被其他集成依赖，需要重启后才能停用 - [com.ecat:echo]",
            s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("delta"), false, false, false, true);
        assertEquals(list("com.ecat:echo"), s.getDependents());
        assertNull("D2 不带 version", s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** D2b 初始依赖者可区分场景（评审 Y2/H07 对偶）：boot 后停用 echo（运行时依赖者变空），
     *  D2 文案仍列初始依赖者 [com.ecat:echo]——与 m2b 的空运行时列表构成可区分对。 */
    @Test
    public void d2b_disableAfterDependentDisabled_stillListsInitialDependents() throws Exception {
        bootEchoDependingOnDelta();
        manager.disableIntegration(coord("echo"));
        clearCapturedEvents();
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.disableIntegration(coord("delta"));
        long t1 = System.currentTimeMillis();

        assertEquals(coord("delta"), s.getCoordinate());
        assertEquals("D2 文案列初始依赖者（停用 echo 不改初始快照）",
            "无法停用：此集成在初始加载时被其他集成依赖，需要重启后才能停用 - [com.ecat:echo]",
            s.getMessage());
        assertEquals("RUNNING（硬编码，不取当前状态）", IntegrationState.RUNNING, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("delta"), false, false, false, true);
        assertEquals("dependents=初始依赖快照", list("com.ecat:echo"), s.getDependents());
        assertNull("D2b 不带 version", s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** D3 非运行态：当前 state + c-c 能力位形态（保留可启用/可卸载/可升级）。
     *  注（评审 Y4）：D2 门槛=初始依赖者非空且先于 D3，故任何「有初始依赖者」的坐标到不了
     *  D3——D3 场景里 canRemove 与 canUpgrade 恒同为 true，互换变异不可观测，无法补
     *  「- - - +」形态的用例（与 E2b 不同，见 d3 无对应用例的事实记录）。 */
    @Test
    public void d3_disableNotRunning_rejectedWithCurrentCaps() throws Exception {
        seedYml(entries(entry("golf", false, "STOPPED")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.disableIntegration(coord("golf"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("集成不是运行状态，无法停用", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("golf"), true, false, true, true);
        assertNoWrite(before);
        assertNoEvent();
    }

    /** D4 成功：先落盘 STOPPED 再 onPause，重读返回「暂时停止，可恢复」，DISABLED/ACTIVE 已发。
     *  Z3/H02：停用不注销实例（§4.1 disable 步骤 6）；Z3/H03：不触发 onRelease。 */
    @Test
    public void d4_disableRunning_persistsThenPauses() throws Exception {
        seedYml(entries(entry("golf", true, "RUNNING")));
        List<String> paused = new CopyOnWriteArrayList<>();
        List<String> released = new CopyOnWriteArrayList<>();
        when(integrationRegistry.getIntegration(coord("golf")))
            .thenReturn(new CharacterizationStubIntegration(null,
                stage -> paused.add(stage), null, released::add));

        IntegrationStatus s = manager.disableIntegration(coord("golf"));

        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("暂时停止，可恢复", s.getMessage());
        assertFalse(s.isLocked());
        assertFalse(s.isEnabled());
        assertCaps(s, coord("golf"), true, false, true, true);
        assertTrue("onPause 恰触发一次", paused.size() == 1);
        assertTrue("停用不得触发 onRelease（H03 的牙）", released.isEmpty());
        verify(integrationRegistry, never()).unregister(coord("golf"));
        assertYmlEntry(coord("golf"), mapOf(
            "groupId", GROUP, "artifactId", "golf", "version", VERSION,
            "enabled", false, "state", "STOPPED"));
        assertIntegrationsOnly(coord("golf"));
        assertExactly(triple(coord("golf"),
            IntegrationLifecycleEvent.Action.DISABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    // ==================== remove：M1–M4′ ====================

    /** M1 锁定：拒绝文案 + 当前 PENDING 状态，零副作用。 */
    @Test
    public void m1_removeLockedCoordinate_rejected() throws Exception {
        seedYml(entries(entry("foxtrot", true, "PENDING_ADDED")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.removeIntegration(coord("foxtrot"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.PENDING_ADDED, s.getState());
        assertEquals("集成处于待重启状态，禁止操作", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("foxtrot"), false, false, false, false);
        assertNoWrite(before);
        assertNoEvent();
    }

    /** M2 有依赖者：文案列运行时依赖者、state 取重读、仅保留升级位。 */
    @Test
    public void m2_removeWithDependents_rejectedListingRuntimeDependents() throws Exception {
        bootEchoDependingOnDelta();
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.removeIntegration(coord("delta"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.RUNNING, s.getState());
        assertEquals("无法卸载：有其他集成依赖此集成 - [com.ecat:echo]", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("delta"), false, false, false, true);
        assertEquals(list("com.ecat:echo"), s.getDependents());
        assertNull("M2 不带 version（评审 J4）", s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** M2b 运行时依赖者可区分场景（评审 Y2/H07）：boot 后停用 echo → 运行时依赖者变空，
     *  M2 文案列「运行时」依赖者 →「- []」；初始快照不变（对偶见 d2b）。两来源自此可区分。 */
    @Test
    public void m2b_removeAfterDependentDisabled_listsRuntimeDependentsEmpty() throws Exception {
        bootEchoDependingOnDelta();
        manager.disableIntegration(coord("echo"));
        clearCapturedEvents();
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.removeIntegration(coord("delta"));
        long t1 = System.currentTimeMillis();

        assertEquals(coord("delta"), s.getCoordinate());
        assertEquals("M2 文案列运行时依赖者（echo 已停用 → 空）",
            "无法卸载：有其他集成依赖此集成 - []", s.getMessage());
        assertEquals(IntegrationState.RUNNING, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("delta"), false, false, false, true);
        assertTrue("dependents=运行时依赖者（空）", s.getDependents().isEmpty());
        assertNull("M2b 不带 version", s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** M3 有配置条目：卸载保护拒绝，REMOVE_ONLY 形态（仅升级位）。 */
    @Test
    public void m3_removeWithConfigEntries_rejected() throws Exception {
        seedYml(entries(entry("foxtrot", false, "STOPPED")));
        // entry/flow registry 打桩已上移 @Before（评审 Y7）
        when(entryRegistry.hasEntries(coord("foxtrot"))).thenReturn(true);
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.removeIntegration(coord("foxtrot"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("无法卸载：存在配置条目，请先删除所有配置条目", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("foxtrot"), false, false, false, true);
        assertTrue(s.getDependents().isEmpty());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** M4 受理：落盘 PENDING_REMOVED+_deleted，事件 REMOVED/PENDING_RESTART，固定锁定返回。
     *  Z3/H03：实例在则 onRelease() 恰一次（替身钩子观测），且不注销实例。 */
    @Test
    public void m4_removeRegisteredCoordinate_persistsPendingRemoved() throws Exception {
        seedYml(entries(entry("foxtrot", true, "RUNNING")));
        List<String> released = new CopyOnWriteArrayList<>();
        List<String> paused = new CopyOnWriteArrayList<>();
        when(integrationRegistry.getIntegration(coord("foxtrot")))
            .thenReturn(new CharacterizationStubIntegration(null, null, null, released::add));

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.removeIntegration(coord("foxtrot"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.PENDING_REMOVED, s.getState());
        assertEquals("集成已逻辑删除，请重启系统以彻底清理", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("foxtrot"), false, false, false, false);
        assertTrue(s.getDependents().isEmpty());
        assertNull("M4 不带 version", s.getVersion());
        assertEquals("onRelease 恰触发一次（H03 的牙）", 1, released.size());
        assertTrue("卸载不得触发 onPause", paused.isEmpty());
        verify(integrationRegistry, never()).unregister(coord("foxtrot"));
        assertYmlEntry(coord("foxtrot"), mapOf(
            "groupId", GROUP, "artifactId", "foxtrot", "version", VERSION,
            "enabled", false, "state", "PENDING_REMOVED", "_deleted", true));
        assertIntegrationsOnly(coord("foxtrot"));
        assertExactly(triple(coord("foxtrot"),
            IntegrationLifecycleEvent.Action.REMOVED,
            IntegrationLifecycleEvent.Effect.PENDING_RESTART));
    }

    /** M4′ yml 未登记坐标（守卫外路径）：不落盘不 onRelease，REMOVED/PENDING_RESTART 照发，固定返回。 */
    @Test
    public void m4p_removeUnregisteredCoordinate_zeroWriteButEventFired() throws Exception {
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.removeIntegration(coord("foxtrot"));
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.PENDING_REMOVED, s.getState());
        assertEquals("集成已逻辑删除，请重启系统以彻底清理", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("foxtrot"), false, false, false, false);
        assertTrue("M4′ dependents=默认空（评审 J4）", s.getDependents().isEmpty());
        assertNull("M4′ version=默认无（评审 J4）", s.getVersion());
        assertNoWrite(before);
        assertIntegrationsOnly();
        assertExactly(triple(coord("foxtrot"),
            IntegrationLifecycleEvent.Action.REMOVED,
            IntegrationLifecycleEvent.Effect.PENDING_RESTART));
    }

    // ==================== upgrade：U1–U4 ====================

    /** U1 锁定：拒绝文案 + 当前 PENDING 状态，零副作用。 */
    @Test
    public void u1_upgradeLockedCoordinate_rejected() throws Exception {
        seedYml(entries(entry("hotel", true, "PENDING_UPGRADE")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.upgradeIntegration(coord("hotel"), "2.0.0");
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.PENDING_UPGRADE, s.getState());
        assertEquals("集成处于待重启状态，禁止操作", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("hotel"), false, false, false, false);
        assertNoWrite(before);
        assertNoEvent();
    }

    /** U2 未登记：STOPPED「集成不存在」，零副作用。 */
    @Test
    public void u2_upgradeUnregisteredCoordinate_returnsNotFound() throws Exception {
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.upgradeIntegration(coord("hotel"), "2.0.0");
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("集成不存在", s.getMessage());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("hotel"), false, false, false, false);
        assertNull(s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** U3 新 jar 缺：重读状态 + 旧 version + 当前能力位但升级位被清零，零副作用。 */
    @Test
    public void u3_upgradeNewJarMissing_returnsRereadWithOldVersion() throws Exception {
        seedYml(entries(entry("hotel", false, "STOPPED")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.upgradeIntegration(coord("hotel"), "2.0.0");
        long t1 = System.currentTimeMillis();

        String expectedJarPath = System.getProperty("user.home")
            + "/.m2/repository/com/ecat/hotel/2.0.0/hotel-2.0.0.jar";
        assertEquals("新版本 JAR 文件不存在: " + expectedJarPath, s.getMessage());
        assertEquals(IntegrationState.STOPPED, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("hotel"), true, false, true, false);
        assertTrue("U3 dependents=当前空（评审 J4）", s.getDependents().isEmpty());
        assertEquals("响应 version=旧版本", VERSION, s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** U4 受理：落盘 oldVersion/version(新)/pendingVersion/PENDING_UPGRADE（快照改写不走白名单，
     *  enabled 原样保留），事件 UPGRADED/PENDING_RESTART，version=旧 + pendingVersion=新。 */
    @Test
    public void u4_upgradeRegisteredCoordinate_persistsPendingUpgrade() throws Exception {
        seedYml(entries(entry("hotel", false, "STOPPED")));
        fixtureJar("hotel", "2.0.0", true);

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.upgradeIntegration(coord("hotel"), "2.0.0");
        long t1 = System.currentTimeMillis();

        assertEquals(IntegrationState.PENDING_UPGRADE, s.getState());
        assertEquals("版本已更新，旧版本继续运行，请重启系统以加载新版本", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("hotel"), false, false, false, false);
        assertEquals("返回 version=旧版本", VERSION, s.getVersion());
        assertEquals("2.0.0", s.getPendingVersion());
        assertTrue(s.getDependencies().isEmpty());
        assertTrue("U4 dependents=默认空（评审 J4）", s.getDependents().isEmpty());
        assertYmlEntry(coord("hotel"), mapOf(
            "groupId", GROUP, "artifactId", "hotel", "version", "2.0.0",
            "enabled", false, "oldVersion", VERSION, "pendingVersion", "2.0.0",
            "state", "PENDING_UPGRADE"));
        assertIntegrationsOnly(coord("hotel"));
        assertExactly(triple(coord("hotel"),
            IntegrationLifecycleEvent.Action.UPGRADED,
            IntegrationLifecycleEvent.Effect.PENDING_RESTART));
    }

    // ==================== 状态查询：Q1–Q2 ====================

    /** Q1 未登记：STOPPED「集成不存在」+ 全 false 能力位（message 是展示语义非判据）。 */
    @Test
    public void q1_queryUnregisteredCoordinate_returnsNotFoundSentinel() throws Exception {
        YmlStamp before = stampYml();

        IntegrationStatus s = manager.getIntegrationStatus(coord("kilo"));

        assertEquals(coord("kilo"), s.getCoordinate());
        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("集成不存在", s.getMessage());
        assertFalse(s.isLocked());
        assertCaps(s, coord("kilo"), false, false, false, false);
        assertTrue(s.getDependencies().isEmpty());
        assertTrue(s.getDependents().isEmpty());
        assertNull(s.getVersion());
        assertNull(s.getPendingVersion());
        assertFalse(s.isEnabled());
        assertNoWrite(before);
    }

    /** Q2 已登记（boot 建快照后）：字段解析 + 初始依赖者能力位 + enabled 真相值全量断言。 */
    @Test
    public void q2_queryRegisteredCoordinate_computesFullFields() throws Exception {
        bootEchoDependingOnDelta();
        YmlStamp before = stampYml();

        IntegrationStatus s = manager.getIntegrationStatus(coord("delta"));

        assertEquals(coord("delta"), s.getCoordinate());
        assertEquals(IntegrationState.RUNNING, s.getState());
        assertEquals("功能正常运行", s.getMessage());
        assertFalse(s.isLocked());
        assertTrue("enabled 真相值来自 yml", s.isEnabled());
        assertNotNull("lastUpdate 解析失败取当前时刻，恒非空", s.getLastUpdate());
        assertCaps(s, coord("delta"), false, false, false, true);
        assertTrue(s.getDependencies().isEmpty());
        assertEquals("dependents=初始依赖快照", list("com.ecat:echo"), s.getDependents());
        assertEquals(VERSION, s.getVersion());
        assertNull(s.getPendingVersion());
        assertNoWrite(before);
    }

    // ==================== 状态查询三条规则（§4.1，评审 Z4） ====================

    /** Q3a 规则①显示纠正（H08 的牙）：enabled=false ∧ yml 残留 state:RUNNING → 查询显示
     *  STOPPED（纠正不回写——yml 零写）；enabled 真相值不被纠正掩盖。 */
    @Test
    public void q3a_queryEnabledFalseWithRunningState_correctsToStoppedWithoutWrite() throws Exception {
        seedYml(entries(entry("kilo", false, "RUNNING")));
        YmlStamp before = stampYml();

        IntegrationStatus s = manager.getIntegrationStatus(coord("kilo"));

        assertEquals(coord("kilo"), s.getCoordinate());
        assertEquals("显示纠正：enabled=false 不可能 RUNNING", IntegrationState.STOPPED, s.getState());
        assertEquals("暂时停止，可恢复", s.getMessage());
        assertFalse(s.isLocked());
        assertCaps(s, coord("kilo"), true, false, true, true);
        assertFalse("enabled 真相值仍为 false", s.isEnabled());
        assertNoWrite(before);
        assertNoEvent();
    }

    /** Q3b 规则②（H09 的牙）：STOPPED 且有 failureReason → message=failureReason 逐字。 */
    @Test
    public void q3b_queryStoppedWithFailureReason_messageIsFailureReasonVerbatim() throws Exception {
        Map<String, Object> kilo = entry("kilo", false, "STOPPED");
        String reason = "启用失败: onStart 失败: " + coord("kilo");
        kilo.put("failureReason", reason);
        seedYml(entries(kilo));
        YmlStamp before = stampYml();

        IntegrationStatus s = manager.getIntegrationStatus(coord("kilo"));

        assertEquals(coord("kilo"), s.getCoordinate());
        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("message=failureReason 逐字", reason, s.getMessage());
        assertFalse(s.isLocked());
        assertCaps(s, coord("kilo"), true, false, true, true);
        assertNoWrite(before);
        assertNoEvent();
    }

    /** Q3c 规则③：state 键缺省 / 非法值时按 enabled 推导（enabled=true→RUNNING、
     *  enabled=false→STOPPED），能力位与 message 跟随推导态。 */
    @Test
    public void q3c_queryMissingOrIllegalState_derivedFromEnabled() throws Exception {
        Map<String, Object> kilo = entry("kilo", true, null);
        Map<String, Object> lima = entry("lima", false, "NOT_A_REAL_STATE");
        seedYml(entries(kilo, lima));
        YmlStamp before = stampYml();

        IntegrationStatus sKilo = manager.getIntegrationStatus(coord("kilo"));
        assertEquals(coord("kilo"), sKilo.getCoordinate());
        assertEquals("state 缺省 + enabled=true → RUNNING", IntegrationState.RUNNING, sKilo.getState());
        assertEquals("功能正常运行", sKilo.getMessage());
        assertCaps(sKilo, coord("kilo"), false, true, true, true);

        IntegrationStatus sLima = manager.getIntegrationStatus(coord("lima"));
        assertEquals(coord("lima"), sLima.getCoordinate());
        assertEquals("state 非法 + enabled=false → STOPPED", IntegrationState.STOPPED, sLima.getState());
        assertEquals("暂时停止，可恢复", sLima.getMessage());
        assertCaps(sLima, coord("lima"), true, false, true, true);
        assertNoWrite(before);
        assertNoEvent();
    }

    // ==================== 判定源与验证器自证（评审 Y8/Y9） ====================

    /** Y9「需不需要重启」判定读初始快照（§9 #13，H16 的牙）：boot 建立 delta←echo 初始依赖者
     *  后停用 echo（运行时依赖者变空），再启用依赖 delta 的 bravo——若判定改读运行时依赖者
     *  会误判需重启（E4）；现状读初始快照 → 不需重启、走热加载 RUNNING。 */
    @Test
    public void y9_enableAfterInitialDependentDisabled_judgesFromInitialSnapshot() throws Exception {
        seedYml(entries(
            entry("delta", true, "RUNNING"),
            entry("echo", true, "RUNNING"),
            entry("bravo", false, "STOPPED")));
        fixtureJar("delta", true);
        fixtureJar("echo", true, "com.ecat:delta");
        fixtureJar("bravo", true, "com.ecat:delta");
        manager.loadIntegrations();
        manager.disableIntegration(coord("echo"));
        clearCapturedEvents();

        IntegrationStatus s = manager.enableIntegration(coord("bravo"));

        assertEquals(coord("bravo"), s.getCoordinate());
        assertEquals("判定读初始快照（delta 在 boot 时有依赖者）→ 不需重启",
            IntegrationState.RUNNING, s.getState());
        assertEquals("功能正常运行", s.getMessage());
        assertFalse(s.isLocked());
        assertCaps(s, coord("bravo"), false, true, true, true);
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", true, "state", "RUNNING"));
        assertIntegrationsOnly(coord("delta"), coord("echo"), coord("bravo"));
        assertExactly(triple(coord("bravo"),
            IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    // ==================== 副作用序探针（§4.3 三处不易看出的次序） ====================

    /** 序探针①：add 热加载先于 RUNNING 落盘——onStart 回调时 yml 里尚无该坐标条目。 */
    @Test
    public void probe_addHotLoadRunsBeforeRunningPersist() throws Exception {
        fixtureJar("alpha", true);
        List<String> ymlSeenAtStart = new CopyOnWriteArrayList<>();
        manager = new StubbedManager(() -> new CharacterizationStubIntegration(
            stage -> ymlSeenAtStart.add(readRawYml()), null, null));

        manager.addIntegration(coord("alpha"), gav());

        assertEquals("onStart 恰触发一次", 1, ymlSeenAtStart.size());
        String ymlDuringCallback = ymlSeenAtStart.get(0);
        assertFalse("回调时 alpha 条目尚未落盘（热加载先于 RUNNING 落盘）",
            ymlDuringCallback.contains(coord("alpha")));
        String ymlAfter = readRawYml();
        assertTrue("操作完成后 alpha 已落盘", ymlAfter.contains(coord("alpha")));
        assertTrue("落盘状态为 RUNNING", ymlAfter.contains("state: RUNNING"));
    }

    /** 序探针②：disable 先落盘后 onPause——onPause 回调时 yml 已是 STOPPED/enabled=false。 */
    @Test
    public void probe_disablePersistsBeforeOnPause() throws Exception {
        seedYml(entries(entry("golf", true, "RUNNING")));
        List<String> ymlSeenAtPause = new CopyOnWriteArrayList<>();
        when(integrationRegistry.getIntegration(coord("golf")))
            .thenReturn(new CharacterizationStubIntegration(
                null, stage -> ymlSeenAtPause.add(readRawYml()), null));

        manager.disableIntegration(coord("golf"));

        assertEquals("onPause 恰触发一次", 1, ymlSeenAtPause.size());
        String ymlDuringCallback = ymlSeenAtPause.get(0);
        assertTrue("回调时 STOPPED 已落盘（先落盘后 onPause）",
            ymlDuringCallback.contains("state: STOPPED"));
        assertTrue("回调时 enabled 已翻 false", ymlDuringCallback.contains("enabled: false"));
    }

    /** 序探针③：remove 先注销 ConfigFlow 后落盘——unregisterFlow 被调时 yml 尚无 _deleted。
     *  （getFlowRegistry 打桩已上移 @Before，评审 Y7。） */
    @Test
    public void probe_removeUnregistersFlowBeforePersist() throws Exception {
        seedYml(entries(entry("foxtrot", true, "RUNNING")));
        List<String> ymlSeenAtFlowUnregister = new CopyOnWriteArrayList<>();
        doAnswer(inv -> {
            ymlSeenAtFlowUnregister.add(readRawYml());
            return null;
        }).when(flowRegistry).unregisterFlow(coord("foxtrot"));

        manager.removeIntegration(coord("foxtrot"));

        assertEquals("unregisterFlow 恰触发一次", 1, ymlSeenAtFlowUnregister.size());
        String ymlDuringCallback = ymlSeenAtFlowUnregister.get(0);
        assertFalse("回调时 _deleted 尚未落盘（先注销 flow 后落盘）",
            ymlDuringCallback.contains("_deleted"));
        assertTrue("操作完成后 _deleted 已落盘", readRawYml().contains("_deleted: true"));
    }

    // ==================== 入口日志行（5 条逐字，INFO 级不经 WARN/ERROR 限频滤器） ====================

    /** 五个操作的入口日志行文本逐字保留（e2e 以「新增集成: $COORD」作锚点，J1/§9 #16）。 */
    @Test
    public void entryLogLines_arePreservedVerbatim() throws Exception {
        Logger pkgLogger = logbackPackageLogger();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        pkgLogger.addAppender(appender);
        try {
            seedYml(entries(
                entry("alpha", true, "RUNNING"),          // add → R1 早退
                entry("bravo", false, "STOPPED"),          // enable → E6 成功路径（jar 见下）
                entry("charlie", true, "RUNNING"),         // disable → D4
                entry("delta", true, "RUNNING")));         // remove → M4
            fixtureJar("bravo", true);
            when(integrationRegistry.getIntegration(coord("charlie")))
                .thenReturn(new CharacterizationStubIntegration());

            manager.addIntegration(coord("alpha"), gav());
            manager.enableIntegration(coord("bravo"));
            manager.disableIntegration(coord("charlie"));
            manager.removeIntegration(coord("delta"));
            manager.upgradeIntegration(coord("delta"), "2.0.0");
        } finally {
            pkgLogger.detachAppender(appender);
        }

        Set<String> messages = new HashSet<>();
        for (ILoggingEvent event : appender.list) {
            messages.add(event.getFormattedMessage());
        }
        assertTrue("新增集成入口行", messages.contains("新增集成: " + coord("alpha")));
        assertTrue("启用集成入口行", messages.contains("启用集成: " + coord("bravo")));
        assertTrue("停用集成入口行", messages.contains("停用集成: " + coord("charlie")));
        assertTrue("卸载集成入口行", messages.contains("卸载集成: " + coord("delta")));
        assertTrue("升级集成入口行", messages.contains("升级集成: " + coord("delta") + " -> 2.0.0"));
    }

    // ==================== 补充特征批：覆盖缺口收口（all() 多条返回 / failureReason 去留 / 回滚范围 / 依赖者序） ====================

    /**
     * all() 多条返回守卫（§4.1 查询面）：yml 三个登记坐标 → getAllIntegrationStatus()
     * 条数与坐标序列恰等于登记集合，顺序=yml 文档序（ConfigStore 解析与深拷贝均保序，
     * 逐坐标现算 statusOf 的 N+1 形态现状钉死）。「最多返回 1 条」的截断变异与「丢一条 /
     * 换序」在此必红；顺带钉住任一条 PENDING_* 时 hasPendingIntegrations()=true 且
     * 锁定恰为该条（RUNNING/STOPPED 条不锁定）。
     */
    @Test
    public void qa_allStatuses_returnsEveryRegisteredCoordinateInDocumentOrder() throws Exception {
        seedYml(entries(
            entry("delta", true, "RUNNING"),
            entry("echo", true, "PENDING_ADDED"),
            entry("bravo", false, "STOPPED")));

        List<IntegrationStatus> all = manager.getAllIntegrationStatus();

        assertEquals("条数=登记条数（截断到 1 条必红）", 3, all.size());
        List<String> coordinates = new ArrayList<>();
        for (IntegrationStatus s : all) {
            coordinates.add(s.getCoordinate());
        }
        assertEquals("坐标序列=yml 文档序（丢一条或换序必红）",
            list(coord("delta"), coord("echo"), coord("bravo")), coordinates);
        assertEquals("第 1 条现算=RUNNING", IntegrationState.RUNNING, all.get(0).getState());
        assertEquals("第 2 条现算=PENDING_ADDED", IntegrationState.PENDING_ADDED, all.get(1).getState());
        assertEquals("第 3 条现算=STOPPED", IntegrationState.STOPPED, all.get(2).getState());
        assertTrue("任一条 PENDING_* → hasPendingIntegrations()=true", manager.hasPendingIntegrations());
        assertTrue("锁定件恰为 PENDING_ADDED 那条", manager.isIntegrationLocked(coord("echo")));
        assertFalse("RUNNING 条不锁定", manager.isIntegrationLocked(coord("delta")));
        assertFalse("STOPPED 条不锁定", manager.isIntegrationLocked(coord("bravo")));
    }

    /**
     * enable 成功清陈旧失败原因（§4.1 enable 步骤 6 成功分支「重试成功不留旧账」）：
     * yml 条目残留 failureReason 且 STOPPED → 热加载成功后落盘 RUNNING 且 failureReason
     * 键被<b>删除</b>（「清」的形态=remove 键非置空）。查询面规则②只在 STOPPED 态读
     * failureReason，成功后 state=RUNNING，故落盘逐键断言（预期外键扫描）是该行为
     * 唯一可观测面——「不清 failureReason」变异在此必红。
     */
    @Test
    public void e6c_enableSuccessRemovesStaleFailureReasonKey() throws Exception {
        Map<String, Object> bravo = entry("bravo", false, "STOPPED");
        bravo.put("failureReason", "上一轮启用失败的旧账");
        seedYml(entries(bravo));
        fixtureJar("bravo", true);

        IntegrationStatus s = manager.enableIntegration(coord("bravo"));

        assertEquals(IntegrationState.RUNNING, s.getState());
        assertEquals("功能正常运行", s.getMessage());
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", true, "state", "RUNNING"));
        assertIntegrationsOnly(coord("bravo"));
        assertExactly(triple(coord("bravo"),
            IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    /**
     * disable 不清 failureReason（§4.1 D4 行注：停用只翻 enabled/state/update，失败原因
     * 原样保留）：yml 条目带 failureReason 且 RUNNING → 停用成功后落盘保留同文；响应
     * 经状态查询规则②（STOPPED+failureReason → message=failureReason 逐字）反向印证
     * 键保留。「停用顺手清 failureReason」变异在本用例必红（此前无用例带 failureReason
     * 进 disable）。
     */
    @Test
    public void d4b_disableKeepsFailureReasonIntact() throws Exception {
        String staleReason = "上一轮的失败原因，停用不许清";
        Map<String, Object> golf = entry("golf", true, "RUNNING");
        golf.put("failureReason", staleReason);
        seedYml(entries(golf));
        List<String> paused = new CopyOnWriteArrayList<>();
        when(integrationRegistry.getIntegration(coord("golf")))
            .thenReturn(new CharacterizationStubIntegration(null, stage -> paused.add(stage), null));

        IntegrationStatus s = manager.disableIntegration(coord("golf"));

        assertEquals(IntegrationState.STOPPED, s.getState());
        assertEquals("响应 message=failureReason 逐字（规则②，证明键在停用后仍在）",
            staleReason, s.getMessage());
        assertEquals("onPause 恰触发一次", 1, paused.size());
        verify(integrationRegistry, never()).unregister(coord("golf"));
        assertYmlEntry(coord("golf"), mapOf(
            "groupId", GROUP, "artifactId", "golf", "version", VERSION,
            "enabled", false, "state", "STOPPED",
            "failureReason", staleReason));
        assertIntegrationsOnly(coord("golf"));
        assertExactly(triple(coord("golf"),
            IntegrationLifecycleEvent.Action.DISABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    /**
     * enable 回滚只卸载失败目标一件（§4.1 enable 步骤 6 失败分支的回滚范围）：boot 在册
     * 一件 delta 后，热加载 bravo 失败触发回滚——unregister 全程总量恰 1 次（只 bravo）、
     * delta 的 unregister 与 onPause 都不发生、delta 的 yml 条目不受波及；bravo 落
     * STOPPED+failureReason（回滚路径照旧）。此前 unregister 断言只核目标那一次、不核
     * 总量，「回滚多卸一个无辜实例」不红——总量约束补上这只牙。
     */
    @Test
    public void e5c_enableRollbackUnloadsOnlyTheFailedTarget() throws Exception {
        seedYml(entries(
            entry("delta", true, "RUNNING"),
            entry("bravo", false, "STOPPED")));
        fixtureJar("delta", true);
        fixtureJar("bravo", true);
        List<String> deltaPaused = new CopyOnWriteArrayList<>();
        List<CharacterizationStubIntegration> instantiated = new CopyOnWriteArrayList<>();
        RuntimeException failure = new RuntimeException("stub 启动失败");
        // 装载实例分派（按次序，确定性依据：boot 只装 enabled 件——本例仅 delta 入装载
        // 循环，bravo enabled=false 不实例化；enable 热加载 bravo 是第二次实例化）
        manager = new StubbedManager(() -> {
            if (instantiated.isEmpty()) {
                CharacterizationStubIntegration delta =
                    new CharacterizationStubIntegration(null, stage -> deltaPaused.add(stage), null);
                instantiated.add(delta);
                return delta;
            }
            return new CharacterizationStubIntegration(null, null, failure);
        });
        manager.loadIntegrations();
        when(integrationRegistry.getIntegration(coord("delta"))).thenReturn(instantiated.get(0));
        clearCapturedEvents();

        IntegrationStatus s = manager.enableIntegration(coord("bravo"));

        String expectedReason = "启用失败: onStart 失败: " + coord("bravo")
            + " ← RuntimeException: stub 启动失败";
        assertEquals("A(bravo) 回滚路径照旧：STOPPED", IntegrationState.STOPPED, s.getState());
        assertEquals(expectedReason, s.getMessage());
        verify(integrationRegistry).unregister(coord("bravo"));
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", false, "state", "STOPPED", "failureReason", expectedReason));
        verify(integrationRegistry, times(1)).unregister(anyString());
        verify(integrationRegistry, never()).unregister(coord("delta"));
        assertTrue("B(delta) 的 onPause 不得被回滚触发", deltaPaused.isEmpty());
        // B 的 yml 条目不受波及：boot 对已 RUNNING 件零改写（updateLoadedIntegrationsState
        // 只翻非 RUNNING 件），回滚重写全文档时 delta 条目原样透传——恰为种子原键（整条目
        // 恰等同时钉住「无 failureReason 溅落」；boot 侧条目无 update 键，故不走 assertYmlEntry）
        @SuppressWarnings("unchecked")
        Map<String, Object> root = new Yaml().load(readRawYml());
        Map<String, Object> integrationsAfter = (Map<String, Object>) root.get("integrations");
        Object deltaEntryRaw = integrationsAfter.get(coord("delta"));
        assertTrue("yml 应有 com.ecat:delta 条目", deltaEntryRaw instanceof Map);
        @SuppressWarnings("unchecked")
        Map<String, Object> deltaEntry = (Map<String, Object>) deltaEntryRaw;
        assertEquals("B(delta) 的 yml 条目不被回滚波及（恰为种子原键）",
            mapOf("groupId", GROUP, "artifactId", "delta", "version", VERSION,
                "enabled", true, "state", "RUNNING"),
            deltaEntry);
        assertIntegrationsOnly(coord("delta"), coord("bravo"));
        assertNoEvent();
    }

    /**
     * 依赖者列表顺序钉死（两依赖者场景——单依赖者时顺序不可观测）：echo、foxtrot 都
     * 声明依赖 delta 且 yml 文档序 echo 在先。初始依赖快照按文档序追加（查询面
     * dependents 与 D2 停用拒绝文案）、运行时 findDependents 同序扫描启用件（M2 卸载
     * 拒绝文案）——两个来源的列表逐项相等钉死，「逆序副本」变异必红。
     */
    @Test
    public void q4_dependentsListOrder_twoDependentsInYmlDocumentOrder() throws Exception {
        seedYml(entries(
            entry("delta", true, "RUNNING"),
            entry("echo", true, "RUNNING"),
            entry("foxtrot", true, "RUNNING")));
        fixtureJar("delta", true);
        fixtureJar("echo", true, "com.ecat:delta");
        fixtureJar("foxtrot", true, "com.ecat:delta");
        manager.loadIntegrations();
        clearCapturedEvents();

        assertEquals("查询 dependents=初始快照（文档序）",
            list(coord("echo"), coord("foxtrot")),
            manager.getIntegrationStatus(coord("delta")).getDependents());

        IntegrationStatus d = manager.disableIntegration(coord("delta"));
        assertEquals("D2 停用拒绝文案列初始依赖者（两件同序）",
            "无法停用：此集成在初始加载时被其他集成依赖，需要重启后才能停用 - [com.ecat:echo, com.ecat:foxtrot]",
            d.getMessage());
        assertEquals(list(coord("echo"), coord("foxtrot")), d.getDependents());

        IntegrationStatus m = manager.removeIntegration(coord("delta"));
        assertEquals("M2 卸载拒绝文案列运行时依赖者（jar 扫描，两件同序）",
            "无法卸载：有其他集成依赖此集成 - [com.ecat:echo, com.ecat:foxtrot]",
            m.getMessage());
        assertEquals(list(coord("echo"), coord("foxtrot")), m.getDependents());
        assertNoEvent();
    }

    // ==================== 补充特征批：独立评审 S3 六处契约缺口（变异 C-M1/D-M4/H7/H12/H13/H19 的牙） ====================

    /**
     * enable 正常分支的落盘底图 = 执行前读出的 s1 快照、<b>落盘不重读</b>（评审 C-M1 变异的
     * 可观测化，附录 I #1）：在热加载的 onStart 回调（s1 已读、落盘未发生）里旁路改写 yml
     * 的旁路条目 charlie（置 PENDING_ADDED + 塞预期外键）。正确行为：落盘把 s1 快照整份写回，
     * 旁路条目恢复为 s1 原样（窗口写入被冲掉）——这正是设计 §4.3「改写该分支那一次读的
     * 快照，落盘时不得重读」钉住的现状（附录 B #1 丢更新窗口的同一事实，重构不改）。
     * 「落盘前重读」变异：重读到的是窗口写入后的文档，charlie 的 PENDING_ADDED 与
     * sneakedMarker 会留存、bravo 条目缺失——本用例三处断言必红。
     */
    @Test
    public void e6d_enableRunningPersistsFromExecutionPhaseSnapshot_noReread() throws Exception {
        Map<String, Object> charlie = entry("charlie", true, "STOPPED");
        charlie.put("update", "2026-12-08 00:00:00");
        seedYml(entries(entry("bravo", false, "STOPPED"), charlie));
        fixtureJar("bravo", true);
        List<String> sneaked = new CopyOnWriteArrayList<>();
        manager = new StubbedManager(() -> new CharacterizationStubIntegration(stage -> {
            // s1 读出之后、落盘之前的窗口：旁路整份改写 yml——丢掉 bravo、改写 charlie
            Map<String, Object> sneakedCharlie = entry("charlie", true, "PENDING_ADDED");
            sneakedCharlie.put("update", "2026-12-08 00:00:00");
            sneakedCharlie.put("sneakedMarker", "onStart 窗口写入");
            Map<String, Object> sneakedRoot = new LinkedHashMap<>();
            sneakedRoot.put("version", "4.0");
            Map<String, Map<String, Object>> sneakedIntegrations = new LinkedHashMap<>();
            sneakedIntegrations.put(coord("charlie"), sneakedCharlie);
            sneakedRoot.put("integrations", sneakedIntegrations);
            try {
                writeRawYml(new Yaml().dump(sneakedRoot));
            } catch (IOException e) {
                throw new IllegalStateException("onStart 回调旁路改写 yml 失败", e);
            }
            sneaked.add(stage);
        }, null, null));

        IntegrationStatus s = manager.enableIntegration(coord("bravo"));

        assertEquals("onStart 恰触发一次（窗口写入恰发生一次）", 1, sneaked.size());
        assertEquals(IntegrationState.RUNNING, s.getState());
        // 落盘底图 = s1：旁路条目按 s1 原样回写——预期外键扫描抓 sneakedMarker（重读底图必红）
        assertYmlEntry(coord("charlie"), mapOf(
            "groupId", GROUP, "artifactId", "charlie", "version", VERSION,
            "enabled", true, "state", "STOPPED", "update", "2026-12-08 00:00:00"));
        // 目标条目照常落 RUNNING（s1 里被改写的 bravo 原样落盘，窗口丢掉的 bravo 由 s1 带回）
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", true, "state", "RUNNING"));
        assertIntegrationsOnly(coord("bravo"), coord("charlie"));
        assertExactly(triple(coord("bravo"),
            IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    /**
     * enable 正常分支<b>先落盘后发事件</b>（评审 D-M4 变异的可观测化，附录 I #2）：在
     * ENABLED/ACTIVE 的同步订阅回调里读 yml——断言此刻 bravo 已是 enabled=true/state=RUNNING
     * 且 failureReason 键已清（预置旧账使「清」可观测）。与既有 3 条序探针并列的
     * 「发事件时序」第 4 条；「先发事件后落盘」变异在回调读出的仍是 STOPPED+旧账，必红。
     */
    @Test
    public void e6e_enablePersistsRunningBeforePublishingEvent() throws Exception {
        Map<String, Object> bravo = entry("bravo", false, "STOPPED");
        bravo.put("failureReason", "上一轮启用失败的旧账");
        seedYml(entries(bravo));
        fixtureJar("bravo", true);
        List<String> ymlAtPublish = new CopyOnWriteArrayList<>();
        bus.subscribe(BusTopic.INTEGRATION_LIFECYCLE.getTopicName(),
            event -> ymlAtPublish.add(readRawYml()));

        manager.enableIntegration(coord("bravo"));

        assertEquals("ENABLED/ACTIVE 的订阅回调恰触发一次", 1, ymlAtPublish.size());
        Map<String, Object> rootAtPublish = new Yaml().load(ymlAtPublish.get(0));
        Map<String, Object> integrationsAtPublish =
            castIntegrations(rootAtPublish.get("integrations"));
        Object bravoAtPublishRaw = integrationsAtPublish.get(coord("bravo"));
        assertNotNull("发事件时 bravo 条目应已落盘", bravoAtPublishRaw);
        Map<String, Object> bravoAtPublish = castEntry(bravoAtPublishRaw);
        assertEquals("发事件时已落 RUNNING（先落盘后发事件，D-M4 的牙）",
            "RUNNING", bravoAtPublish.get("state"));
        assertEquals("发事件时 enabled 已翻 true", Boolean.TRUE, bravoAtPublish.get("enabled"));
        assertFalse("发事件时 failureReason 键已清", bravoAtPublish.containsKey("failureReason"));
        // 终态照旧（E6 同款）：落盘逐键 + 事件三元组恰一
        assertYmlEntry(coord("bravo"), mapOf(
            "groupId", GROUP, "artifactId", "bravo", "version", VERSION,
            "enabled", true, "state", "RUNNING"));
        assertIntegrationsOnly(coord("bravo"));
        assertExactly(triple(coord("bravo"),
            IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    /**
     * enable 的校验序：E2（非停止态）先于 E3（依赖校验）（评审 H7 变异的钉子，附录 I #3）：
     * 构造「既 RUNNING 又缺依赖」的重叠件——jar 声明依赖 zulu（yml 无登记）。现状先命中
     * E2：「集成不是停止状态，无法启用」+ E2 能力位形态（复制当前、清 canEnable、不携带
     * dependencies）；「E2/E3 对调」变异会命中 E3a 的「缺少依赖」文案与 REMOVE_ONLY 位，必红。
     */
    @Test
    public void h7_enableNonStoppedWithMissingDependency_e2RejectedBeforeDependencyCheck() throws Exception {
        seedYml(entries(entry("bravo", true, "RUNNING")));
        fixtureJar("bravo", true, "com.ecat:zulu");
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.enableIntegration(coord("bravo"));
        long t1 = System.currentTimeMillis();

        assertEquals("E2 先于 E3：非停止态先命中", "集成不是停止状态，无法启用", s.getMessage());
        assertEquals(IntegrationState.RUNNING, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("bravo"), false, true, true, true);
        assertTrue("E2 不带 dependencies（builder 默认空）", s.getDependencies().isEmpty());
        assertTrue(s.getDependents().isEmpty());
        assertNull("E2 不带 version", s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    /**
     * disable 的校验序：D1（锁定）先于 D2（初始依赖者）（评审 H12 变异的钉子，附录 I #3）：
     * 构造「既 PENDING_UPGRADE 又有初始依赖者」的重叠件——boot 建立 delta←[echo] 初始快照后
     * 把 yml 的 delta 改写为 PENDING_UPGRADE。现状先命中 D1：「集成处于待重启状态，禁止操作」
     * + 锁定 + 全 false 位；「D1/D2 对调」变异会命中 D2 的硬编码 RUNNING 依赖者文案，必红。
     */
    @Test
    public void h12_disableLockedWithInitialDependents_d1RejectedBeforeDependentCheck() throws Exception {
        bootEchoDependingOnDelta();
        // boot 后把 delta 改写为锁定态（初始依赖快照在内存里不受影响）：锁定 + 有初始依赖者重叠
        seedYml(entries(entry("delta", true, "PENDING_UPGRADE"), entry("echo", true, "RUNNING")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.disableIntegration(coord("delta"));
        long t1 = System.currentTimeMillis();

        assertEquals("D1 先于 D2：锁定先命中", "集成处于待重启状态，禁止操作", s.getMessage());
        assertEquals(IntegrationState.PENDING_UPGRADE, s.getState());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("delta"), false, false, false, false);
        assertNoWrite(before);
        assertNoEvent();
    }

    /**
     * disable 的 onPause 抛 RuntimeException 被<b>吞</b>（评审 H13 变异的钉子，附录 I #4）：
     * 替身实例的 onPause 先记录「已被调用」再抛——现状 catch(Exception) 只记日志：不抛出、
     * 不回滚、不注销实例、D4 照旧返回（STOPPED/「暂时停止，可恢复」）、yml 已是
     * STOPPED/enabled=false（先落盘后 onPause 的序由既有探针②钉住）、DISABLED/ACTIVE 照发。
     * 「catch 内改重抛」变异让异常逃出 disableIntegration，本用例必红。
     */
    @Test
    public void d4c_disableSucceedsWhenOnPauseThrows_noExceptionEscapes() throws Exception {
        seedYml(entries(entry("golf", true, "RUNNING")));
        List<String> pauseAttempted = new CopyOnWriteArrayList<>();
        when(integrationRegistry.getIntegration(coord("golf"))).thenReturn(
            new CharacterizationStubIntegration(null, stage -> {
                pauseAttempted.add(stage);
                throw new RuntimeException("stub 暂停失败");
            }, null));

        IntegrationStatus s = manager.disableIntegration(coord("golf"));

        assertEquals("onPause 确被调用（异常在其后抛出）", 1, pauseAttempted.size());
        assertEquals("onPause 抛异常被吞：结果照常返回 D4", IntegrationState.STOPPED, s.getState());
        assertEquals("暂时停止，可恢复", s.getMessage());
        assertFalse(s.isLocked());
        assertCaps(s, coord("golf"), true, false, true, true);
        verify(integrationRegistry, never()).unregister(coord("golf"));
        assertYmlEntry(coord("golf"), mapOf(
            "groupId", GROUP, "artifactId", "golf", "version", VERSION,
            "enabled", false, "state", "STOPPED"));
        assertIntegrationsOnly(coord("golf"));
        assertExactly(triple(coord("golf"),
            IntegrationLifecycleEvent.Action.DISABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE));
    }

    /**
     * remove 的 onRelease 抛 RuntimeException 被<b>吞</b>（评审 H13 的 remove 同构面）：
     * 替身实例的 onRelease（模板入口 onReleaseImpl 的钩子）先记录「已被调用」再抛——现状
     * catch(Exception) 只记日志：不抛出、M4 固定返回照旧、落盘 PENDING_REMOVED/_deleted 保持、
     * REMOVED/PENDING_RESTART 照发、不注销实例。「改重抛」变异必红。
     */
    @Test
    public void m4b_removeSucceedsWhenOnReleaseThrows_noExceptionEscapes() throws Exception {
        seedYml(entries(entry("foxtrot", true, "RUNNING")));
        List<String> releaseAttempted = new CopyOnWriteArrayList<>();
        when(integrationRegistry.getIntegration(coord("foxtrot"))).thenReturn(
            new CharacterizationStubIntegration(null, null, null, stage -> {
                releaseAttempted.add(stage);
                throw new RuntimeException("stub 释放失败");
            }));

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.removeIntegration(coord("foxtrot"));
        long t1 = System.currentTimeMillis();

        assertEquals("onRelease 确被调用（异常在其后抛出）", 1, releaseAttempted.size());
        assertEquals("onRelease 抛异常被吞：M4 固定返回照旧", IntegrationState.PENDING_REMOVED, s.getState());
        assertEquals("集成已逻辑删除，请重启系统以彻底清理", s.getMessage());
        assertTrue(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("foxtrot"), false, false, false, false);
        verify(integrationRegistry, never()).unregister(coord("foxtrot"));
        assertYmlEntry(coord("foxtrot"), mapOf(
            "groupId", GROUP, "artifactId", "foxtrot", "version", VERSION,
            "enabled", false, "state", "PENDING_REMOVED", "_deleted", true));
        assertIntegrationsOnly(coord("foxtrot"));
        assertExactly(triple(coord("foxtrot"),
            IntegrationLifecycleEvent.Action.REMOVED,
            IntegrationLifecycleEvent.Effect.PENDING_RESTART));
    }

    /**
     * upgrade 新 jar 缺（U3）在 RUNNING 态的四位能力位逐位断言（评审 H19 变异的钉子，
     * 附录 I #5）：STOPPED 态的既有 u3 中 canEnable 与 canRemove 同为 true、互换不可观测；
     * RUNNING 态（无初始依赖者）canEnable=false、canDisable/canRemove=true——
     * 「复制当前位、只清 canUpgrade」的现状四位 = (F,T,T,F)，工厂 upgradeJarMissing
     * 对调 canEnable 与 canRemove 的变异在此必红。
     */
    @Test
    public void u3b_upgradeJarMissingRunningState_capabilityBitsCopiedNotSwapped() throws Exception {
        seedYml(entries(entry("hotel", true, "RUNNING")));
        YmlStamp before = stampYml();

        long t0 = System.currentTimeMillis();
        IntegrationStatus s = manager.upgradeIntegration(coord("hotel"), "2.0.0");
        long t1 = System.currentTimeMillis();

        String expectedJarPath = System.getProperty("user.home")
            + "/.m2/repository/com/ecat/hotel/2.0.0/hotel-2.0.0.jar";
        assertEquals("新版本 JAR 文件不存在: " + expectedJarPath, s.getMessage());
        assertEquals(IntegrationState.RUNNING, s.getState());
        assertFalse(s.isLocked());
        assertBuilderDefaults(s, t0, t1);
        assertCaps(s, coord("hotel"), false, true, true, false);
        assertTrue(s.getDependencies().isEmpty());
        assertTrue(s.getDependents().isEmpty());
        assertEquals("响应 version=旧版本", VERSION, s.getVersion());
        assertNoWrite(before);
        assertNoEvent();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castIntegrations(Object raw) {
        return (Map<String, Object>) raw;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castEntry(Object raw) {
        return (Map<String, Object>) raw;
    }

    private Logger logbackPackageLogger() {
        LoggerContext context = (LoggerContext) LoggerFactory.getILoggerFactory();
        return context.getLogger(IntegrationManager.class.getPackage().getName());
    }

    // ==================== 场景构造与断言辅助 ====================

    /** D2/M2/Q2 共同场景：yml 预写 delta+echo（echo 声明依赖 delta）→ 最小 boot
     *  → saveInitialDependencySnapshot 自然建立 delta=[echo] 的初始依赖者。 */
    private void bootEchoDependingOnDelta() throws IOException {
        seedYml(entries(
            entry("delta", true, "RUNNING"),
            entry("echo", true, "RUNNING")));
        fixtureJar("delta", true);
        fixtureJar("echo", true, "com.ecat:delta");
        manager.loadIntegrations();
    }

    private String coord(String artifactId) {
        return GROUP + ":" + artifactId;
    }

    private Map<String, Object> gav() {
        Map<String, Object> config = new HashMap<>();
        config.put("groupId", GROUP);
        config.put("artifactId", "alpha");
        config.put("version", VERSION);
        return config;
    }

    /** yml 条目（GAV + enabled + state；state=null 时不写键）。 */
    private Map<String, Object> entry(String artifactId, boolean enabled, String state) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("groupId", GROUP);
        m.put("artifactId", artifactId);
        m.put("version", VERSION);
        m.put("enabled", enabled);
        if (state != null) {
            m.put("state", state);
        }
        return m;
    }

    private Map<String, Map<String, Object>> entries(Map<String, Object>... items) {
        Map<String, Map<String, Object>> entries = new LinkedHashMap<>();
        for (Map<String, Object> item : items) {
            entries.put((String) item.get("groupId") + ":" + item.get("artifactId"), item);
        }
        return entries;
    }

    private void seedYml(Map<String, Map<String, Object>> integrations) throws IOException {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", "4.0");
        root.put("integrations", integrations);
        writeRawYml(new Yaml().dump(root));
    }

    private void writeRawYml(String content) throws IOException {
        Files.write(ymlPath, content.getBytes(StandardCharsets.UTF_8));
    }

    private String readRawYml() {
        try {
            return new String(Files.readAllBytes(ymlPath), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new AssertionError("读 yml 失败", e);
        }
    }

    /**
     * 夹具 jar：ecat-config.yml（requires_core ^4.0.0 + 可选依赖声明）+ 替身入口类 .class，
     * 落位 fake user.home 的 .m2 仓路径（getJarPath 同款拼接）。
     *
     * @param withEntryClass true=嵌入替身入口类 .class（顶层类约束见替身类注释）
     * @param depCoordinates 声明依赖坐标（形态 groupId:artifactId）
     */
    private File fixtureJar(String artifactId, boolean withEntryClass, String... depCoordinates)
            throws IOException {
        StringBuilder yml = new StringBuilder("requires_core: \"^4.0.0\"\n");
        if (depCoordinates.length > 0) {
            yml.append("dependencies:\n");
            for (String dep : depCoordinates) {
                String[] parts = dep.split(":");
                yml.append("  - groupId: ").append(parts[0]).append("\n");
                yml.append("    artifactId: ").append(parts[1]).append("\n");
            }
        }
        File jarFile = new File(testDir,
            ".m2/repository/com/ecat/" + artifactId + "/" + VERSION + "/"
                + artifactId + "-" + VERSION + ".jar");
        jarFile.getParentFile().mkdirs();
        try (JarOutputStream jarOut = new JarOutputStream(new FileOutputStream(jarFile))) {
            jarOut.putNextEntry(new JarEntry("ecat-config.yml"));
            jarOut.write(yml.toString().getBytes(StandardCharsets.UTF_8));
            jarOut.closeEntry();
            if (withEntryClass) {
                copyEntryClass(jarOut);
            }
        }
        return jarFile;
    }

    /** 版本特化重载（U4 的新版本 jar）。 */
    private File fixtureJar(String artifactId, String version, boolean withEntryClass)
            throws IOException {
        File jarFile = new File(testDir,
            ".m2/repository/com/ecat/" + artifactId + "/" + version + "/"
                + artifactId + "-" + version + ".jar");
        jarFile.getParentFile().mkdirs();
        try (JarOutputStream jarOut = new JarOutputStream(new FileOutputStream(jarFile))) {
            jarOut.putNextEntry(new JarEntry("ecat-config.yml"));
            jarOut.write("requires_core: \"^4.0.0\"\n".getBytes(StandardCharsets.UTF_8));
            jarOut.closeEntry();
            if (withEntryClass) {
                copyEntryClass(jarOut);
            }
        }
        return jarFile;
    }

    /** 替身入口类 .class 经资源流拷入夹具 jar（包路径=二进制名，扫描器按路径还原类名加载）。 */
    private static void copyEntryClass(JarOutputStream jarOut) throws IOException {
        Class<?> stub = CharacterizationStubIntegration.class;
        String entryName = stub.getName().replace('.', '/') + ".class";
        try (InputStream in = stub.getResourceAsStream("/" + entryName)) {
            assertNotNull("替身入口类 .class 须在 test-classes", in);
            jarOut.putNextEntry(new JarEntry(entryName));
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) != -1) {
                jarOut.write(buffer, 0, read);
            }
            jarOut.closeEntry();
        }
    }

    // ==================== 零写断言（fileKey+mtime+size；tmp+rename 必换 fileKey） ====================

    /** yml 文件身份戳。 */
    private static final class YmlStamp {
        final Object fileKey;
        final long mtimeMillis;
        final long size;

        YmlStamp(Object fileKey, long mtimeMillis, long size) {
            this.fileKey = fileKey;
            this.mtimeMillis = mtimeMillis;
            this.size = size;
        }
    }

    private YmlStamp stampYml() throws IOException {
        BasicFileAttributes attributes = Files.readAttributes(ymlPath, BasicFileAttributes.class);
        return new YmlStamp(attributes.fileKey(),
            attributes.lastModifiedTime().toMillis(), attributes.size());
    }

    /** 零写断言：fileKey（Linux inode）不变 + mtime/size 不变。 */
    private void assertNoWrite(YmlStamp before) throws IOException {
        YmlStamp after = stampYml();
        assertEquals("fileKey 不变（未发生 tmp+rename 落盘）", before.fileKey, after.fileKey);
        assertEquals("mtime 不变", before.mtimeMillis, after.mtimeMillis);
        assertEquals("size 不变", before.size, after.size);
    }

    /** 零写断言的负向自证（testing.md「验证器须有牙」，评审 Y8/B05）：走一次真实生产写
     *  （tmp+rename）后 fileKey 必变——fileKey 为 null 的文件系统上 assumeTrue 显式跳过并
     *  注明零写断言在该 FS 上退化，不再静默。 */
    @Test
    public void y8_zeroWriteDetectorHasTeeth_fileKeyChangesOnRealWrite() throws Exception {
        seedYml(entries(entry("alpha", true, "RUNNING")));
        YmlStamp before = stampYml();
        Assume.assumeTrue("本文件系统 fileKey 不可用：零写断言退化为 mtime+size，有牙性未知",
            before.fileKey != null);

        manager.saveIntegrationConfig(coord("alpha"), mapOf(
            "groupId", GROUP, "artifactId", "alpha", "version", VERSION,
            "enabled", true, "state", "RUNNING"));

        YmlStamp after = stampYml();
        assertFalse("tmp+rename 落盘必换 fileKey；不变则零写断言没牙",
            before.fileKey.equals(after.fileKey));
    }

    // ==================== yml 全量读回逐键断言 ====================

    @SuppressWarnings("unchecked")
    private void assertYmlEntry(String coordinate, Map<String, Object> expected) throws IOException {
        Map<String, Object> root = new Yaml().load(readRawYml());
        assertEquals("root 键恰为 version+integrations",
            setOf("version", "integrations"), root.keySet());
        assertEquals("version 戳", "4.0", String.valueOf(root.get("version")));
        Map<String, Object> integrations = (Map<String, Object>) root.get("integrations");
        Object raw = integrations.get(coordinate);
        assertNotNull("yml 应有 " + coordinate + " 条目", raw);
        Map<String, Object> actual = (Map<String, Object>) raw;
        for (Map.Entry<String, Object> expectedKey : expected.entrySet()) {
            assertEquals(coordinate + " 的键 " + expectedKey.getKey(),
                expectedKey.getValue(), actual.get(expectedKey.getKey()));
        }
        for (String actualKey : actual.keySet()) {
            assertTrue(coordinate + " 出现预期外键 " + actualKey,
                expected.containsKey(actualKey) || actualKey.equals("update"));
        }
        assertNotNull("update 键恒被写（时间戳）", actual.get("update"));
        // update 戳形态弱校验（评审 H18 的牙，附录 I #6）：expected 未钉 update 的条目，
        // 落盘统一写 new Date().toString()（EEE MMM dd HH:mm:ss zzz yyyy，恒英文）——
        // 「INVALID_STAMP」之类的静默破坏在此必红。expected 钉了 update 的（预置旁路条目
        // 如 e4/e6d 的 charlie）已走逐键相等，不重复校验。
        if (!expected.containsKey("update")) {
            try {
                new SimpleDateFormat("EEE MMM dd HH:mm:ss zzz yyyy", Locale.ENGLISH)
                    .parse(String.valueOf(actual.get("update")));
            } catch (ParseException broken) {
                fail(coordinate + " 的 update 戳须为 Date.toString() 形态，实际: " + actual.get("update"));
            }
        }
    }

    /** integrations 节点的坐标集合恰为给定集合。 */
    @SuppressWarnings("unchecked")
    private void assertIntegrationsOnly(String... coordinates) throws IOException {
        Map<String, Object> root = new Yaml().load(readRawYml());
        Map<String, Object> integrations = (Map<String, Object>) root.get("integrations");
        assertEquals("integrations 坐标集合",
            new HashSet<>(Arrays.asList(coordinates)), integrations.keySet());
    }

    // ==================== 事件断言 ====================

    /** 事件三元组文本（coordinate/action/effect）。 */
    private static String triple(String coordinate, IntegrationLifecycleEvent.Action action,
                                 IntegrationLifecycleEvent.Effect effect) {
        return coordinate + "/" + action + "/" + effect;
    }

    /**
     * 生命周期事件三元组列表<b>恰等于</b>期望（评审 Y1）：坐标、动作、效果逐个全核——
     * 漏发、多发、发错坐标、发错效果都红。旧断言只数「指定 action+effect 的个数」，
     * 不核坐标也不核「没有别的事件」（H05/H06 抓不到）。
     */
    private void assertExactly(String... expectedTriples) {
        List<String> actual = new ArrayList<>();
        for (BusEvent<?> event : lifecycleEvents) {
            if (event.getPayload() instanceof IntegrationLifecycleEvent) {
                IntegrationLifecycleEvent payload = (IntegrationLifecycleEvent) event.getPayload();
                actual.add(triple(payload.getCoordinate(), payload.getAction(), payload.getEffect()));
            }
        }
        assertEquals("生命周期事件三元组列表恰等",
            list(expectedTriples), actual);
    }

    /** 清空已捕获事件：多阶段场景（boot/停用前置）里隔离前置阶段的事件，只断言本阶段。 */
    private void clearCapturedEvents() {
        lifecycleEvents.clear();
    }

    private void assertNoEvent() {
        assertTrue("不应有生命周期事件，实际: " + lifecycleEvents, lifecycleEvents.isEmpty());
    }

    // ==================== 通用小工具 ====================

    /**
     * 能力位四格断言 + coordinate（评审 Y3）：coordinate 并入通用断言后每个返回点必核——
     * 除 r1/q1/q2 外的 28 个返回点旧版不核（H11 抓不到）。coordinate 参数传
     * {@code coord("<artifact>")}，与该用例操作的坐标一致。
     */
    private void assertCaps(IntegrationStatus s, String coordinate, boolean canEnable,
                            boolean canDisable, boolean canRemove, boolean canUpgrade) {
        assertEquals("coordinate", coordinate, s.getCoordinate());
        assertEquals("canEnable", canEnable, s.isCanEnable());
        assertEquals("canDisable", canDisable, s.isCanDisable());
        assertEquals("canRemove", canRemove, s.isCanRemove());
        assertEquals("canUpgrade", canUpgrade, s.isCanUpgrade());
    }

    /**
     * 固定返回点的 builder 默认值（评审 J2 + J5 lead 裁决）：enabled=false、lastUpdate=构建
     * 时刻——按设计 §10 ② 要求保持的 builder 默认值钉「构建时刻」语义：t0=调用操作前的
     * 毫秒取样、t1=调用后的取样，builder 的 new Date() 发生在同线程两取样之间（先后关系），
     * 故 t0 ≤ lastUpdate ≤ t1（闭区间，毫秒精度）。不钉 lastUpdate 与 yml update 字段的
     * 关系（附录 B15 缺陷，修缺陷时再改本断言）。只适用于不走「重读/状态查询」的返回点：
     * 重读点的 lastUpdate 真实来源是 yml update 解析（解析失败取查询时刻），来源不同，
     * 不套本断言（拿不准的点按裁决不加以免钉错）。
     */
    private void assertBuilderDefaults(IntegrationStatus s, long notBeforeMillis, long notAfterMillis) {
        assertFalse("固定返回点 enabled=builder 默认 false", s.isEnabled());
        assertNotNull("固定返回点 lastUpdate=构建时刻（非空）", s.getLastUpdate());
        long builtAt = s.getLastUpdate().getTime();
        assertTrue("lastUpdate=构建时刻（取样区间内）: " + builtAt + " ∈ ["
                + notBeforeMillis + ", " + notAfterMillis + "]",
            builtAt >= notBeforeMillis && builtAt <= notAfterMillis);
    }

    private static List<String> list(String... items) {
        return Arrays.asList(items);
    }

    private static Set<String> setOf(String... items) {
        return new HashSet<>(Arrays.asList(items));
    }

    private static Map<String, Object> mapOf(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    /** 测试目录清理（禁用 shell 删除命令的项目纪律在测试进程内不适用——既有测试同款递归删除）。 */
    private static void deleteRecursively(File file) {
        if (!file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        if (!file.delete() && file.exists()) {
            throw new AssertionError("无法删除测试文件: " + file);
        }
    }
}
