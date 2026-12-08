package com.ecat.core.Integration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import com.ecat.core.EcatCore;
import com.ecat.core.Integration.IntegrationSubInfo.WebPlatformSupport;
import com.ecat.core.State.StateManager;
import com.ecat.core.Utils.LoadJarResult;
import com.ecat.core.Version.CoreVersionsTestAccess;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.net.URLClassLoader;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * 已登记集成（yml state=RUNNING 的存量件）某轮 boot 启动失败的如实落状态契约
 * （2026-11-26 devlane 实测缺陷）：启动失败的集成状态面不得谎报 RUNNING——
 * yml 迁移到失败态（STOPPED + failureReason，enabled 保留=用户启用意图不变），
 * 半加载实例回滚出 registry，状态接口如实（running=false、canEnable=true、message 带原因），
 * 产品的启用接口可对失败态直接重试。
 *
 * <p>技法：子类覆盖 protected instantiateIntegration 缝隙跳过真实 JAR 加载（真实多态，
 * IntegrationManagerTest 先例）；yml 路径经 5 参构造器指向临时文件（自配置存储外迁起 static 反射缝
 * 改构造注入），user.home 重定向到临时目录供 jar 扫描（BootFailureIsolationTest 先例）。
 */
public class RegisteredStartupFailureMigrationTest {

    private static final String COORDINATE = "com.ecat:prevloaded";

    private File testDir;
    private String originalUserHome;
    private Supplier<String> originalVersionSource;

    @Before
    public void setUp() throws Exception {
        testDir = new File("target", ".ecat-registered-failure-migration");
        deleteRecursively(testDir);
        assertTrue(testDir.mkdirs());

        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", testDir.getAbsolutePath());

        // 版本缝注值（CoreRequiresCoreGateTest 先例）：单测无 fat jar manifest，
        // 不注值则 requires_core 门在 loadSingleIntegration 入口先杀，桩的 onStart 根本到不了
        originalVersionSource = CoreVersionsTestAccess.currentSource();
        CoreVersionsTestAccess.injectSource(() -> "4.0.0");
    }

    @After
    public void tearDown() throws Exception {
        CoreVersionsTestAccess.injectSource(originalVersionSource);
        System.setProperty("user.home", originalUserHome);
        deleteRecursively(testDir);
    }

    // ==================== boot 启动失败 → 如实落失败态（先红） ====================

    /**
     * 存量 RUNNING 件本轮 onStart 失败：半加载实例回滚出 registry、yml 迁 STOPPED+failureReason
     * （enabled 保留）、状态接口如实且可启用。boot 本身照常完成（不抛）。
     * 断言锚定「onStart 失败」链路证据与桩实际进入标记——防止被版本门等前置失败假绿。
     */
    @Test
    public void bootOnStartFailure_landsFailureStateAndRollsBackInstance() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        final boolean[] onStartEntered = {false};
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                onStartEntered[0] = true;
                throw new IllegalStateException("嵌套应用启动失败(测试桩)");
            }
            @Override public void onPause() { }
        });

        manager.loadIntegrations();   // 不抛 = boot 照常完成

        assertTrue("桩的 onStart 必须真实执行到（失败来自生命周期而非前置门）", onStartEntered[0]);

        IntegrationRegistry registry = readRegistryField(manager);
        assertNull("启动失败的集成不得残留半加载实例", registry.getIntegration(COORDINATE));

        Map<String, Object> node = readYmlNode();
        assertEquals("失败件 yml 必须迁出 RUNNING", "STOPPED", node.get("state"));
        assertEquals("enabled 保留 = 启用意图不变，下轮 boot 自动重试", Boolean.TRUE, node.get("enabled"));
        String reason = (String) node.get("failureReason");
        assertNotNull("失败原因必须落账", reason);
        assertTrue("失败原因应带结构化分级与 onStart 链路证据: " + reason,
                reason.contains("type=load") && reason.contains("onStart 失败"));

        IntegrationStatus status = manager.getIntegrationStatus(COORDINATE);
        assertEquals(IntegrationState.STOPPED, status.getState());
        assertFalse("失败件不得再报 running", status.isRunning());
        assertTrue("失败态必须可启用（自救路径畅通）", status.isCanEnable());
        assertTrue("接口 message 应携带失败原因: " + status.getMessage(),
                status.getMessage().contains("onStart 失败"));
    }

    // ==================== 失败账可读：空消息异常带抛出点（先红：reason=null、根因里的 NPE 整层消失） ====================

    /**
     * onInit 抛空消息 NPE（2026-11-29 全新安装实测 zkteco 形态：账上只有 reason=null）：
     * 账上须写明 (无消息) 并带抛出点，读账即知去哪个文件哪一行看。
     */
    @Test
    public void bootOnInitNullPointer_failureReasonNamesMissingMessageAndThrowOrigin() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() {
                throw new NullPointerException();
            }
            @Override public void onStart() { }
            @Override public void onPause() { }
        });

        manager.loadIntegrations();

        String reason = (String) readYmlNode().get("failureReason");
        assertNotNull("失败原因必须落账", reason);
        assertTrue(reason, reason.startsWith(
                "type=load; exception=java.lang.NullPointerException, reason=(无消息), at "));
        assertTrue("抛出点须落在桩的 onInit: " + reason,
                reason.contains(".onInit(RegisteredStartupFailureMigrationTest.java:"));
        assertFalse("空消息不得再写成 null: " + reason, reason.contains("reason=null"));
    }

    /**
     * onStart 失败被看门狗包一层「onStart 失败: 坐标」，根因里的空消息 NPE 过去整层被链跳过——
     * 账上看不见 NPE。现在每一层根因都带抛出点留在链上。
     */
    @Test
    public void bootOnStartFailure_nullMessageRootCauseStaysInChainWithOrigin() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                throw new IllegalStateException("嵌套应用启动失败", new NullPointerException());
            }
            @Override public void onPause() { }
        });

        manager.loadIntegrations();

        String reason = (String) readYmlNode().get("failureReason");
        assertNotNull("失败原因必须落账", reason);
        assertTrue(reason, reason.contains("onStart 失败"));
        assertTrue("根因里的空消息 NPE 须带抛出点留在链上: " + reason,
                reason.contains(" ← IllegalStateException: 嵌套应用启动失败")
                        && reason.contains(" ← NullPointerException: (无消息) at "));
        assertFalse("任何层不得写出「: null」尾巴: " + reason, reason.contains(": null"));
    }

    /** 超长消息（HTTP 库把整页响应塞进 message）：消息封顶后其后的根因仍可达，整账不超 500 字。 */
    @Test
    public void bootOnInitLongMessage_cappedSoRootCauseStaysReachable() throws Exception {
        StringBuilder huge = new StringBuilder();
        for (int i = 0; i < 300; i++) {
            huge.append("<html><body>upstream error</body></html>");
        }
        writeConfig("RUNNING", null);
        buildFixtureJar();
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() {
                throw new IllegalStateException(huge.toString(),
                        new IllegalStateException("根因在超长消息之后(测试桩)"));
            }
            @Override public void onStart() { }
            @Override public void onPause() { }
        });

        manager.loadIntegrations();

        String reason = (String) readYmlNode().get("failureReason");
        assertNotNull(reason);
        assertTrue("整账必须封顶: " + reason.length(), reason.length() <= 500);
        assertTrue("消息封顶须带截断标记: " + reason, reason.contains("…(已截断)"));
        assertTrue("超长消息之后的根因必须仍可达: " + reason,
                reason.contains(" ← IllegalStateException: 根因在超长消息之后(测试桩)"));
    }

    /** 启用重试撞空消息 NPE：账上不再是「启用失败: null」，与开机路径同一消息字段写法。 */
    @Test
    public void enableRetryOnNullPointer_failureReasonNamesMissingMessageAndThrowOrigin() throws Exception {
        writeConfig("STOPPED", "type=load; 旧账");
        buildFixtureJar();
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() {
                throw new NullPointerException();
            }
            @Override public void onStart() { }
            @Override public void onPause() { }
        });

        IntegrationStatus status = manager.enableIntegration(COORDINATE);

        assertEquals(IntegrationState.STOPPED, status.getState());
        String reason = (String) readYmlNode().get("failureReason");
        assertTrue(reason, reason.startsWith("启用失败: (无消息), at "));
        assertTrue("抛出点须落在桩的 onInit: " + reason,
                reason.contains(".onInit(RegisteredStartupFailureMigrationTest.java:"));
    }

    // ==================== 产品启用路径重试（先红：成功后残留陈旧 failureReason） ====================

    /**
     * 失败态（STOPPED+failureReason、enabled=true）直接走产品启用接口：全量加载成功 → RUNNING，
     * 陈旧 failureReason 必须清除（重试成功不留旧账）。
     */
    @Test
    public void enableRetryOnFailedIntegration_clearsStaleFailureReasonOnSuccess() throws Exception {
        writeConfig("STOPPED", "type=load; 嵌套应用启动失败(旧账)");
        buildFixtureJar();
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() { }
            @Override public void onPause() { }
        });

        IntegrationStatus status = manager.enableIntegration(COORDINATE);

        assertEquals("重试成功应回运行中", IntegrationState.RUNNING, status.getState());
        Map<String, Object> node = readYmlNode();
        assertEquals("RUNNING", node.get("state"));
        assertNull("重试成功必须清陈旧失败原因", node.get("failureReason"));
    }

    // ==================== 回归锁：成功加载把失败态翻回 RUNNING（既有行为） ====================

    /** 下轮 boot 加载成功（registry 有实例）：STOPPED+failureReason → RUNNING 且清原因。 */
    @Test
    public void successfulBootPromotesFailedStateBackToRunning() throws Exception {
        writeConfig("STOPPED", "type=load; 嵌套应用启动失败(旧账)");
        IntegrationRegistry registry = new IntegrationRegistry();
        IntegrationInfo info = integrationInfo();
        GateStubIntegration live = new GateStubIntegration();
        live.loadOption = new IntegrationLoadOption(mock(URLClassLoader.class));
        live.loadOption.setIntegrationInfo(info);
        registry.register(COORDINATE, live);

        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class), registry,
                mock(StateManager.class), new File(testDir, "integrations.yml").getPath(), new File(testDir, "integrations/%s.yml").getPath());
        invokeUpdateLoadedIntegrationsState(manager);

        Map<String, Object> node = readYmlNode();
        assertEquals("RUNNING", node.get("state"));
        assertNull("成功路径必须清理旧失败原因", node.get("failureReason"));
        assertEquals(IntegrationState.RUNNING, manager.getIntegrationStatus(COORDINATE).getState());
    }

    // ==================== 协同保护：无失败场景 yml 零写 ====================

    /** 存量 RUNNING 件本轮加载成功（registry 有实例、tracker 无失败账）：状态面不动。 */
    @Test
    public void healthyBootLeavesRunningStateUntouched() throws Exception {
        writeConfig("RUNNING", null);
        IntegrationRegistry registry = new IntegrationRegistry();
        IntegrationInfo info = integrationInfo();
        GateStubIntegration live = new GateStubIntegration();
        live.loadOption = new IntegrationLoadOption(mock(URLClassLoader.class));
        live.loadOption.setIntegrationInfo(info);
        registry.register(COORDINATE, live);

        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class), registry,
                mock(StateManager.class), new File(testDir, "integrations.yml").getPath(), new File(testDir, "integrations/%s.yml").getPath());

        IntegrationStatus before = manager.getIntegrationStatus(COORDINATE);
        assertEquals(IntegrationState.RUNNING, before.getState());
        assertTrue(before.isRunning());
        // updateLoadedIntegrationsState 对已 RUNNING 件零写（幂等）：状态与 message 不变
        invokeUpdateLoadedIntegrationsState(manager);
        IntegrationStatus after = manager.getIntegrationStatus(COORDINATE);
        assertEquals(IntegrationState.RUNNING, after.getState());
        assertEquals("功能正常运行", after.getMessage());
    }

    // ==================== 对账方法直调（新对账的谓词边界） ====================

    /** 存量 RUNNING 件 + tracker 失败账 + registry 无实例 → 迁 STOPPED+原因，enabled 保留。 */
    @Test
    public void migrationWritesStoppedReasonAndKeepsEnabled() throws Exception {
        writeConfig("RUNNING", null);
        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class),
                new IntegrationRegistry(), mock(StateManager.class), new File(testDir, "integrations.yml").getPath(), new File(testDir, "integrations/%s.yml").getPath());
        StartupLoadTracker tracker = new StartupLoadTracker();
        tracker.recordFailure(COORDINATE, StartupLoadTracker.STAGE_LOAD,
                "exception=java.lang.IllegalStateException, reason=嵌套应用启动失败(测试桩)");

        manager.migrateFailedLoadedIntegrations(tracker);

        Map<String, Object> node = readYmlNode();
        assertEquals("STOPPED", node.get("state"));
        assertEquals("enabled 保留 = 用户意图不变，下轮 boot 自动重试", Boolean.TRUE, node.get("enabled"));
        assertEquals("type=load; exception=java.lang.IllegalStateException, reason=嵌套应用启动失败(测试桩)",
                node.get("failureReason"));
        IntegrationStatus status = manager.getIntegrationStatus(COORDINATE);
        assertTrue("失败态必须可启用", status.isCanEnable());
        assertEquals(IntegrationState.STOPPED, status.getState());
    }

    /** 重试仍失败：对账可重复执行，新失败账覆盖旧原因（保持失败态并给出原因）。 */
    @Test
    public void reMigrationWithFreshFailureUpdatesReason() throws Exception {
        writeConfig("STOPPED", "type=load; 旧一轮失败");
        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class),
                new IntegrationRegistry(), mock(StateManager.class), new File(testDir, "integrations.yml").getPath(), new File(testDir, "integrations/%s.yml").getPath());
        StartupLoadTracker freshFailure = new StartupLoadTracker();
        freshFailure.recordFailure(COORDINATE, StartupLoadTracker.STAGE_LOAD,
                "exception=java.lang.IllegalStateException, reason=新一轮失败原因");

        manager.migrateFailedLoadedIntegrations(freshFailure);

        Map<String, Object> node = readYmlNode();
        assertEquals("STOPPED", node.get("state"));
        assertEquals(Boolean.TRUE, node.get("enabled"));
        assertTrue("原因应更新为本轮失败账: " + node.get("failureReason"),
                ((String) node.get("failureReason")).contains("新一轮失败原因"));
    }

    /**
     * 无失败场景：tracker 无失败账 → 对账零写盘、yml 维持原值。断言面是写调用计数
     * （覆盖 public updateIntegrationsConfig 的计数缝），不是仅内容不变——
     * 「对账无条件写盘」的变异必须在此变红。
     */
    @Test
    public void noFailureAccountLeavesYmlUntouched() throws Exception {
        writeConfig("RUNNING", null);
        WriteCountingManager manager = new WriteCountingManager(new IntegrationRegistry());

        manager.migrateFailedPendingAddedIntegrations(new StartupLoadTracker());
        assertEquals("无失败对账（PENDING_ADDED 形态）不得写登记文件", 0, manager.configWriteCount);
        manager.migrateFailedLoadedIntegrations(new StartupLoadTracker());
        assertEquals("无失败对账（存量件形态）不得写登记文件", 0, manager.configWriteCount);

        Map<String, Object> node = readYmlNode();
        assertEquals("RUNNING", node.get("state"));
        assertNull(node.get("failureReason"));
    }

    /**
     * 缝有牙（评审 S0 / 设计 §9 #6）：写盘计数缝必须真的装在被门面实际使用的 configStore 上。
     * 既有断言面全是 {@code configWriteCount == 0}（抓「多写」），缝被旁路（评审变异 R10：
     * 门面构造体绕开 newIntegrationConfigStore 工厂缝）时计数恒 0、既有断言恒绿——
     * 本用例正打一次经门面的写盘，计数必须 == 1：旁路变异在此必红。
     */
    @Test
    public void writeCountingSeamIsWired_facadeWriteIncrementsCounter() throws Exception {
        writeConfig("RUNNING", null);
        WriteCountingManager manager = new WriteCountingManager(new IntegrationRegistry());

        Map<String, Map<String, Object>> doc = new LinkedHashMap<>();
        doc.put("integrations", new LinkedHashMap<String, Object>());
        manager.updateIntegrationsConfig(doc);

        assertEquals("缝有牙：经门面写盘一次，计数缝必须被真实经过（==0 断言面抓不到的旁路形态，R10 在此必红）",
                1, manager.configWriteCount);
    }

    /** 边界：PENDING_UPGRADE 的重启失败语义不同，不由本对账迁移。 */
    @Test
    public void pendingUpgradeNotMigratedByLoadedReconciliation() throws Exception {
        writeConfig("PENDING_UPGRADE", null);
        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class),
                new IntegrationRegistry(), mock(StateManager.class), new File(testDir, "integrations.yml").getPath(), new File(testDir, "integrations/%s.yml").getPath());
        StartupLoadTracker tracker = new StartupLoadTracker();
        tracker.recordFailure(COORDINATE, StartupLoadTracker.STAGE_LOAD, "exception=X, reason=y");

        manager.migrateFailedLoadedIntegrations(tracker);

        assertEquals("PENDING_UPGRADE", readYmlNode().get("state"));
    }

    // ==================== 装载序推导的两种已登记处置语义（策略=业务命名枚举） ====================

    /**
     * REJECT_ALREADY_REGISTERED（add 语义）：候选坐标已在 yml/registry 推导集=输入态不合法，
     * 必须拒绝（防 add 双并入同一坐标）。与 enable 的登记成员语义（合法输入、覆盖并入，
     * 由 enableRetryOnFailedIntegration_clearsStaleFailureReasonOnSuccess 锁定）互斥、各归其位。
     */
    @Test
    public void addDerivationRejectsAlreadyRegisteredCandidate() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        IntegrationManager manager = managerWithStub(noopStub());

        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> manager.deriveLoadOrder(integrationInfo(), new StartupLoadTracker()));

        assertTrue("拒绝原因必须指向已登记坐标与 add 语义: " + error.getMessage(),
                error.getMessage().contains("add 输入态不合法") && error.getMessage().contains(COORDINATE));
    }

    // ==================== 六级启动失败对账全覆盖（每级：boot → STOPPED+原因+可启用） ====================

    /**
     * 六级启动失败的共同断言面：boot 不抛、registry 无半加载残留、yml 迁 STOPPED+分级原因、
     * 状态接口如实（running=false、canEnable=true）。期望原因按启动路径的失败级语义推导，
     * 不由实际输出反推。
     */
    private void assertLandsFailureState(IntegrationManager manager, String expectedStage,
            String expectedDetailFragment) throws Exception {
        IntegrationRegistry registry = readRegistryField(manager);
        assertNull("「" + expectedStage + "」级失败不得残留半加载实例", registry.getIntegration(COORDINATE));

        Map<String, Object> node = readYmlNode();
        assertEquals("失败件 yml 必须迁出 RUNNING", "STOPPED", node.get("state"));
        assertEquals("enabled 保留 = 启用意图不变，下轮 boot 自动重试", Boolean.TRUE, node.get("enabled"));
        String reason = (String) node.get("failureReason");
        assertNotNull("失败原因必须落账", reason);
        assertTrue("失败原因应带结构化分级: " + reason, reason.contains("type=" + expectedStage));
        if (expectedDetailFragment != null) {
            assertTrue("失败原因应携带该级明细: " + reason, reason.contains(expectedDetailFragment));
        }

        IntegrationStatus status = manager.getIntegrationStatus(COORDINATE);
        assertEquals(IntegrationState.STOPPED, status.getState());
        assertFalse("失败件不得再报 running", status.isRunning());
        assertTrue("失败态必须可启用（自救路径畅通）", status.isCanEnable());
    }

    /** 分级① jar 缺失（扫描区隔离点账）：已登记 RUNNING 件 → 启动后 STOPPED+原因、可启用。 */
    @Test
    public void bootJarMissingFailure_landsFailureStateAndStaysEnableable() throws Exception {
        writeConfig("RUNNING", null);
        // 不落夹具 jar：user.home 已重定向到测试目录，扫描区找不到 jar 文件
        IntegrationManager manager = managerWithStub(noopStub());

        manager.loadIntegrations();

        assertLandsFailureState(manager, StartupLoadTracker.STAGE_JAR_MISSING, "prevloaded-1.0.0.jar");
    }

    /** 分级② 入口类扫描失败（NO_ENTRY_CLASS 隔离点账）→ 启动后 STOPPED+原因、可启用。 */
    @Test
    public void bootScanFailure_landsFailureStateAndStaysEnableable() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar("requires_core: \"^4.0.0\"\n", false);
        IntegrationManager manager = managerWithStub(noopStub());

        manager.loadIntegrations();

        assertLandsFailureState(manager, StartupLoadTracker.STAGE_SCAN_FAIL, null);
    }

    /** 分级③ ecat-config.yml 解析失败（隔离点账）→ 启动后 STOPPED+原因、可启用。 */
    @Test
    public void bootParseFailure_landsFailureStateAndStaysEnableable() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar("dependencies: [unclosed\n", true);
        IntegrationManager manager = managerWithStub(noopStub());

        manager.loadIntegrations();

        assertLandsFailureState(manager, StartupLoadTracker.STAGE_PARSE_FAIL, null);
    }

    /** requires_core 版本门失败（装载入口执法点账，带版本约束明细）→ 启动后 STOPPED+原因、可启用。 */
    @Test
    public void bootRequiresCoreFailure_landsFailureStateAndStaysEnableable() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar("requires_core: \"^9.0.0\"\n", true);
        IntegrationManager manager = managerWithStub(noopStub());

        manager.loadIntegrations();

        assertLandsFailureState(manager, StartupLoadTracker.STAGE_REQUIRES_CORE, "requires_core=^9.0.0");
    }

    /** 分级④ 依赖缺失闭包隔离（blocked 点账）→ 启动后 STOPPED+原因（含缺失坐标）、可启用。 */
    @Test
    public void bootDepMissingFailure_landsFailureStateAndStaysEnableable() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar("requires_core: \"^4.0.0\"\ndependencies:\n  - artifactId: missingdep\n", true);
        IntegrationManager manager = managerWithStub(noopStub());

        manager.loadIntegrations();

        assertLandsFailureState(manager, StartupLoadTracker.STAGE_DEP_MISSING, "missingdep");
    }

    // ==================== 启用重试仍失败：最新原因必须落进登记（状态面可读） ====================

    /**
     * 需求「仍失败则保持失败态并给出原因」的完整语义：原因不止进启用响应，还要落登记
     * 文件（状态仍 STOPPED）——状态接口的读者（面板/审计/e2e）读到的是本次失败原因，
     * 不是上一轮启动的旧账。
     */
    @Test
    public void enableRetryFailureWritesFreshReasonIntoRegistration() throws Exception {
        writeConfig("STOPPED", "type=load; 上一轮启动失败(旧账)");
        buildFixtureJar();
        final boolean[] onStartEntered = {false};
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                onStartEntered[0] = true;
                throw new IllegalStateException("重试仍失败(测试桩)");
            }
            @Override public void onPause() { }
        });

        IntegrationStatus response = manager.enableIntegration(COORDINATE);

        assertTrue("桩的 onStart 必须真实执行到", onStartEntered[0]);
        assertEquals("重试失败保持失败态", IntegrationState.STOPPED, response.getState());
        assertTrue("启用响应应带本次失败原因: " + response.getMessage(),
                response.getMessage().contains("启用失败: onStart 失败"));

        Map<String, Object> node = readYmlNode();
        assertEquals("STOPPED", node.get("state"));
        String reason = (String) node.get("failureReason");
        assertNotNull(reason);
        assertTrue("登记必须落本次失败原因（与响应同因同文）: " + reason,
                reason.contains("启用失败: onStart 失败"));
        assertFalse("不得残留上一轮旧账: " + reason, reason.contains("旧账"));
        assertEquals("状态接口应读到最新原因", reason,
                manager.getIntegrationStatus(COORDINATE).getMessage());
    }

    // ==================== 失败原因带根因链 ====================

    /**
     * load 级失败原因必须带 cause 链根因：最常见的 onStart 失败（库连不上、端口占用、
     * 设备不可达）根因只在 cause 链里，只取最外层消息时状态面读到的是「onStart 失败: <坐标>」，
     * 排障仍须翻日志——各层按「外层在前、根因在后」接在既有前缀之后。
     */
    @Test
    public void bootFailureReasonCarriesRootCauseChain() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        final boolean[] onStartEntered = {false};
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                onStartEntered[0] = true;
                throw new RuntimeException("外层包装(测试桩)",
                        new IllegalStateException("嵌入应用启动失败(测试桩)",
                                new UnknownHostException("pg(测试桩根因)")));
            }
            @Override public void onPause() { }
        });

        manager.loadIntegrations();

        assertTrue("桩的 onStart 必须真实执行到", onStartEntered[0]);
        String reason = (String) readYmlNode().get("failureReason");
        assertTrue("既有前缀形态保留: " + reason,
                reason.contains("type=load") && reason.contains("onStart 失败"));
        assertTrue("最深层根因必须进入登记原因: " + reason, reason.contains("pg(测试桩根因)"));
        assertTrue("中间层同样有诊断价值: " + reason, reason.contains("嵌入应用启动失败(测试桩)"));
        assertTrue("层序：外层在前、根因在后: " + reason,
                reason.indexOf("外层包装(测试桩)") < reason.indexOf("pg(测试桩根因)"));
        assertFalse("不拼「: null」尾巴: " + reason, reason.contains("null"));
    }

    /** 消息为空的 cause 层写「(无消息) at 抛出点」留痕，且不得挡住它后面的根因、不得出现空分隔或 null 尾巴。 */
    @Test
    public void bootFailureReasonRendersBlankCauseLayerWithoutBlockingDeeperRootCause() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                // 中间层无消息（无参构造的常见形态）：留痕但不挡住它后面的根因
                RuntimeException blankMid = new RuntimeException((String) null,
                        new IllegalStateException("根因在空消息层之后(测试桩)"));
                throw new RuntimeException("外层包装(测试桩)", blankMid);
            }
            @Override public void onPause() { }
        });

        manager.loadIntegrations();

        String reason = (String) readYmlNode().get("failureReason");
        assertTrue("空消息层之后的根因必须仍可达: " + reason,
                reason.contains("根因在空消息层之后(测试桩)"));
        assertTrue("空消息层须留痕并带抛出点: " + reason,
                reason.contains(" ← RuntimeException: (无消息) at "));
        assertFalse("不拼「: null」尾巴: " + reason, reason.contains("null"));
        assertFalse("不得出现空分隔: " + reason, reason.contains("← ←"));
    }

    /**
     * cause 链深度封顶（向下最多 8 层）：被捕获异常的 cause 起逐层计数——本场景桩外层占
     * 第 1 层、合成链占第 2~9 层，第 8 层（合成链「第7层」）是最后可达层；不受信实现可能
     * 构造自引用长链，封顶防止拼出超长原因文本拖死启动。
     */
    @Test
    public void bootFailureReasonTruncatesDeepChainAtDepthLimit() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        Throwable chain = new IllegalStateException("第12层根因(测试桩)");
        for (int i = 11; i >= 1; i--) {
            chain = new RuntimeException("第" + i + "层根因(测试桩)", chain);
        }
        final Throwable deepest = chain;
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                throw new RuntimeException("外层包装(测试桩)", deepest);
            }
            @Override public void onPause() { }
        });

        manager.loadIntegrations();

        String reason = (String) readYmlNode().get("failureReason");
        assertTrue("深度限内最深层应保留: " + reason, reason.contains("第7层根因(测试桩)"));
        assertFalse("超出深度限的层不得出现: " + reason, reason.contains("第8层根因"));
        assertFalse(reason.contains("第12层根因"));
    }

    /** 超长异常消息封顶（整体 ≤500 字符）：截断必须标注，防止坏异常把登记文件撑爆。 */
    @Test
    public void bootFailureReasonCapsLengthWithTruncationMarker() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        StringBuilder giant = new StringBuilder("超大根因:");
        for (int i = 0; i < 2000; i++) {
            giant.append('长');
        }
        final String giantMessage = giant.toString();
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                throw new RuntimeException("外层包装(测试桩)",
                        new IllegalStateException(giantMessage));
            }
            @Override public void onPause() { }
        });

        manager.loadIntegrations();

        String reason = (String) readYmlNode().get("failureReason");
        assertTrue("登记原因必须封顶(len=" + reason.length() + "): " + reason, reason.length() <= 500);
        assertTrue("截断必须标注: " + reason, reason.endsWith("…(已截断)"));
    }

    /** 启用失败原因同样带根因链：登记与启用响应同因同文的既有契约在根因链上延续。 */
    @Test
    public void enableFailureReasonCarriesRootCauseChain() throws Exception {
        writeConfig("STOPPED", "type=load; 上一轮启动失败(旧账)");
        buildFixtureJar();
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                throw new RuntimeException("外层包装(测试桩)",
                        new IllegalStateException("嵌入应用启动失败(测试桩根因)"));
            }
            @Override public void onPause() { }
        });

        IntegrationStatus response = manager.enableIntegration(COORDINATE);

        assertEquals("重试失败保持失败态", IntegrationState.STOPPED, response.getState());
        assertTrue("启用响应应带既有前缀与根因: " + response.getMessage(),
                response.getMessage().contains("启用失败: onStart 失败")
                        && response.getMessage().contains("嵌入应用启动失败(测试桩根因)"));
        String reason = (String) readYmlNode().get("failureReason");
        assertFalse("不得残留上一轮旧账: " + reason, reason.contains("旧账"));
        assertEquals("登记与响应同因同文", reason, response.getMessage());
    }

    /** 无 cause 的失败（装载段直接抛、不经看门狗包装）：原因与既有形态逐字一致。 */
    @Test
    public void bootFailureWithoutCause_keepsExactReasonFormat() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class),
                new IntegrationRegistry(), mock(StateManager.class), new File(testDir, "integrations.yml").getPath(), new File(testDir, "integrations/%s.yml").getPath()) {
            @Override
            IntegrationLoader newIntegrationLoader(EcatCore core, IntegrationRegistry registry, IntegrationConfigStore store) {
                // 覆写缝已随装载机制迁入 Loader：覆写工厂返回 Loader 子类，覆写其包级虚 instantiateIntegration
                return new IntegrationLoader(core, registry, store) {
                    @Override
                    LoadJarResult instantiateIntegration(IntegrationInfo info, List<IntegrationInfo> loadOrder) throws Exception {
                        throw new IllegalStateException("装载失败(测试桩)");
                    }
                };
            }
        };

        manager.loadIntegrations();

        assertEquals("无 cause 时不得多出空根因分隔",
                "type=load; exception=java.lang.IllegalStateException, reason=装载失败(测试桩)",
                readYmlNode().get("failureReason"));
    }

    /** 已加载件恢复运行直接调 onStart（不经看门狗包装）：无 cause 时逐字保持既有形态。 */
    @Test
    public void enableFailureWithoutCause_keepsExactReasonFormat() throws Exception {
        writeConfig("STOPPED", "type=load; 上一轮启动失败(旧账)");
        IntegrationRegistry registry = new IntegrationRegistry();
        IntegrationBase live = new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                throw new IllegalStateException("恢复运行失败(测试桩)");
            }
            @Override public void onPause() { }
        };
        live.loadOption = new IntegrationLoadOption(mock(URLClassLoader.class));
        live.loadOption.setIntegrationInfo(integrationInfo());
        registry.register(COORDINATE, live);
        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class), registry,
                mock(StateManager.class), new File(testDir, "integrations.yml").getPath(), new File(testDir, "integrations/%s.yml").getPath());

        IntegrationStatus response = manager.enableIntegration(COORDINATE);

        assertEquals(IntegrationState.STOPPED, response.getState());
        assertEquals("无 cause 时启用失败原因与既有形态逐字一致",
                "启用失败: 恢复运行失败(测试桩)", response.getMessage());
        assertEquals("启用失败: 恢复运行失败(测试桩)", readYmlNode().get("failureReason"));
    }

    /**
     * 封顶截断不得切在增补平面字符的代理对中间：根因消息含 emoji / CJK 扩展 B 这类
     * 代理对字符且切点压在代理对上时，按 UTF-16 单元硬切会留下孤立高代理项——SnakeYAML
     * 写登记文件即抛 YAMLException 并逃出 loadIntegrations/enableIntegration，坏异常
     * 拖死启动，与根因链装配的防御边界自述相悖。切点奇偶由前缀总长决定，两种垫宽各跑
     * 一遍保证必有一遍压中代理对；截断结果还须能被 SnakeYAML 直接序列化（登记文件
     * 的写入通道就是这个序列化器）。
     */
    @Test
    public void bootFailureReasonTruncationNeverSplitsSurrogatePair() throws Exception {
        for (int pad = 0; pad < 2; pad++) {
            writeConfig("RUNNING", null);
            buildFixtureJar();
            StringBuilder giant = new StringBuilder();
            for (int i = 0; i < 600; i++) {
                giant.appendCodePoint(0x20000); // CJK 扩展 B：增补平面，UTF-16 占一个代理对
            }
            final String giantMessage = giant.toString();
            final String outerMessage = "外层包装(测试桩)" + (pad == 0 ? "" : "垫");
            IntegrationManager manager = managerWithStub(new IntegrationBase() {
                @Override public void onInit() { }
                @Override public void onStart() {
                    throw new RuntimeException(outerMessage, new IllegalStateException(giantMessage));
                }
                @Override public void onPause() { }
            });

            manager.loadIntegrations();

            String reason = (String) readYmlNode().get("failureReason");
            assertTrue("封顶上限不破(pad=" + pad + ", len=" + reason.length() + "): " + reason,
                    reason.length() <= 500);
            assertTrue("截断标注照旧在尾(pad=" + pad + "): " + reason,
                    reason.endsWith("…(已截断)"));
            assertFalse("切点不得落在代理对中间——孤立代理项是非法 UTF-16(pad=" + pad + ")",
                    hasLoneSurrogate(reason));
            assertEquals("UTF-8 往返无损(pad=" + pad + ")", reason,
                    new String(reason.getBytes(StandardCharsets.UTF_8), StandardCharsets.UTF_8));
            new Yaml().dump(reason);
            assertEquals("登记与状态接口同文(pad=" + pad + ")", reason,
                    manager.getIntegrationStatus(COORDINATE).getMessage());
        }
    }

    /**
     * cause 链防环（IdentityHashMap 已访集）：不受信实现可能构造环——JDK 的 initCause
     * 拒绝自指（Self-causation not permitted），但双节点环 A→B→A 可直接构造。防环缺失时
     * 拼接沿环重复填满深度上限，登记原因混入重复垃圾层；断言环上每层消息至多拼接一次
     * （该性质能区分有无防环——仅靠深度上限时环上各层会重复出现多次）。
     */
    @Test(timeout = 20000)
    public void bootFailureReasonCycleGuardKeepsEachCauseLayerOnce() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        final RuntimeException cycleB = new RuntimeException("环B(测试桩)");
        final RuntimeException cycleA = new RuntimeException("环A(测试桩)", cycleB);
        cycleB.initCause(cycleA);
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                throw new RuntimeException("外层包装(测试桩)", cycleA);
            }
            @Override public void onPause() { }
        });

        manager.loadIntegrations();

        String reason = (String) readYmlNode().get("failureReason");
        assertEquals("环上 A 层只拼接一次: " + reason, 1, countOf(reason, "环A(测试桩)"));
        assertEquals("环上 B 层只拼接一次: " + reason, 1, countOf(reason, "环B(测试桩)"));
    }

    /** 启用失败的超长根因同样封顶：封顶施于最终文本的约束在启用出口同等生效，登记与响应同文。 */
    @Test
    public void enableFailureReasonCapsLengthWithTruncationMarker() throws Exception {
        writeConfig("STOPPED", "type=load; 上一轮启动失败(旧账)");
        buildFixtureJar();
        StringBuilder giant = new StringBuilder("超大根因:");
        for (int i = 0; i < 2000; i++) {
            giant.append('长');
        }
        final String giantMessage = giant.toString();
        IntegrationManager manager = managerWithStub(new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() {
                throw new RuntimeException("外层包装(测试桩)",
                        new IllegalStateException(giantMessage));
            }
            @Override public void onPause() { }
        });

        IntegrationStatus response = manager.enableIntegration(COORDINATE);

        assertEquals("重试失败保持失败态", IntegrationState.STOPPED, response.getState());
        assertTrue("启用响应必须封顶(len=" + response.getMessage().length() + "): " + response.getMessage(),
                response.getMessage().length() <= 500);
        assertTrue("启用响应截断必须标注: " + response.getMessage(),
                response.getMessage().endsWith("…(已截断)"));
        assertEquals("登记与响应同因同文", (String) readYmlNode().get("failureReason"),
                response.getMessage());
    }

    /** 文本是否含孤立代理项（高代理后无低代理、或裸低代理）——非法 UTF-16 序列。 */
    private static boolean hasLoneSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isHighSurrogate(text.charAt(i))) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return true;
                }
                i++;
            } else if (Character.isLowSurrogate(text.charAt(i))) {
                return true;
            }
        }
        return false;
    }

    /** 子串出现次数：防环用例据此断言环上每层消息至多拼接一次。 */
    private static int countOf(String text, String needle) {
        int count = 0;
        for (int idx = text.indexOf(needle); idx >= 0; idx = text.indexOf(needle, idx + needle.length())) {
            count++;
        }
        return count;
    }

    // ==================== 看门狗超时边界（不回滚不迁移不翻态，状态面维持原值） ====================

    /**
     * 超时重试件状态面维持原值：上一轮失败态（STOPPED+原因）的件本轮重试 onStart 超时——
     * 实例保留、yml 不被翻 RUNNING、上一轮失败原因保留到出现确定性结果（人工启用重试或
     * 下轮 boot 真成功）。updateLoadedIntegrationsState 对看门狗超时坐标跳过翻 RUNNING：
     * onStart 被硬超时跳过 ≠ 确认健康，不得清失败原因宣布「功能正常运行」。
     * 真超时形态：系统属性给 200ms 看门狗预算，onStart 用 latch 挂住（确定性，非 sleep 猜测）。
     */
    @Test
    public void timeoutRetry_keepsPreviousFailureStateAsKnownLimitation() throws Exception {
        String originalTimeout = System.getProperty("ecat.guarded.timeout-ms");
        System.setProperty("ecat.guarded.timeout-ms", "200");
        final CountDownLatch release = new CountDownLatch(1);
        try {
            writeConfig("STOPPED", "type=load; 上一轮启动失败(旧账)");
            buildFixtureJar();
            // 属性在 manager 构造期读入 guardedTimeoutMs 字段，须先设属性再构造
            IntegrationManager manager = managerWithStub(new IntegrationBase() {
                @Override public void onInit() { }
                @Override public void onStart() {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                @Override public void onPause() { }
            });

            manager.loadIntegrations();

            IntegrationRegistry registry = readRegistryField(manager);
            assertNotNull("超时件不回滚：实例保留（onStart 可能仍在执行）",
                    registry.getIntegration(COORDINATE));
            Map<String, Object> node = readYmlNode();
            assertEquals("超时件状态面维持原值（已知限制）", "STOPPED", node.get("state"));
            assertEquals("上一轮失败原因保留至出现确定性结果",
                    "type=load; 上一轮启动失败(旧账)", node.get("failureReason"));
        } finally {
            release.countDown();
            if (originalTimeout == null) {
                System.clearProperty("ecat.guarded.timeout-ms");
            } else {
                System.setProperty("ecat.guarded.timeout-ms", originalTimeout);
            }
        }
    }

    /**
     * 回滚尽力而为可能残留（unloadIntegration 吞二级异常保原始失败原因）：boot catch 回滚
     * 失败 → registry 仍有实例 + 失败账在场。对账的 registry 在场判据必须挡住迁移
     * （实例尚在不得谎报 STOPPED），且全程零写盘——写调用计数=0 是该判据的直接断言面。
     */
    @Test
    public void rollbackResidueWithLiveInstance_isNotMigratedAndWritesNothing() throws Exception {
        writeConfig("RUNNING", null);
        buildFixtureJar();
        // 缝有牙计数：覆写必须真的被 boot catch 调到（否则覆写静默失效、断言面失真）
        final int[] loaderUnloadCalls = {0};
        WriteCountingManager manager = new WriteCountingManager(new IntegrationRegistry()) {
            @Override
            IntegrationLoader newIntegrationLoader(EcatCore core, IntegrationRegistry registry, IntegrationConfigStore store) {
                // unloadIntegration 覆写缝已随装载机制同迁 Loader 子类（boot catch 的 this. 虚调用点已进 Loader）
                return new IntegrationLoader(core, registry, store) {
                    @Override
                    LoadJarResult instantiateIntegration(IntegrationInfo info, List<IntegrationInfo> loadOrder) {
                        return new LoadJarResult(new IntegrationBase() {
                            @Override public void onInit() { }
                            @Override public void onStart() {
                                throw new IllegalStateException("onStart 失败(测试桩)");
                            }
                            @Override public void onPause() { }
                        }, mock(URLClassLoader.class));
                    }

                    @Override
                    void unloadIntegration(String coordinate) {
                        loaderUnloadCalls[0]++;
                        // 模拟「尽力回滚」失败：实例残留 registry，不出仓
                    }
                };
            }
        };

        manager.loadIntegrations();

        IntegrationRegistry registry = readRegistryField(manager);
        assertNotNull("回滚失败时实例残留 registry（尽力回滚语义）", registry.getIntegration(COORDINATE));
        assertEquals("unload 覆写缝有牙：boot catch 确实经过覆写点", 1, loaderUnloadCalls[0]);
        Map<String, Object> node = readYmlNode();
        assertEquals("实例在场不得谎报 STOPPED", "RUNNING", node.get("state"));
        assertNull(node.get("failureReason"));
        assertEquals("残留件全程不得写登记文件（对账 registry 在场判据 + 翻态幂等）",
                0, manager.configWriteCount);
    }

    // ==================== 看门狗超时边界（显式不回滚不落失败态） ====================

    /**
     * 超时件不回滚：GuardedExecutor 诚实边界下超时 onStart 可能仍在执行，与在跑生命周期
     * 并发拆卸不安全——boot catch 对 startupTimedOutCoordinates 在册坐标跳过回滚，实例与
     * yml 状态均维持原值（已知限制钉为文档化行为，防未来误「顺手修复」）。
     * 真超时形态：系统属性给 200ms 看门狗预算，onStart 用 latch 挂住（确定性，非 sleep 猜测）。
     */
    @Test
    public void timedOutOnStart_keepsInstanceAndStateAsKnownLimitation() throws Exception {
        String originalTimeout = System.getProperty("ecat.guarded.timeout-ms");
        System.setProperty("ecat.guarded.timeout-ms", "200");
        final CountDownLatch release = new CountDownLatch(1);
        try {
            writeConfig("RUNNING", null);
            buildFixtureJar();
            // 属性在 manager 构造期读入 guardedTimeoutMs 字段，须先设属性再构造
            IntegrationManager manager = managerWithStub(new IntegrationBase() {
                @Override public void onInit() { }
                @Override public void onStart() {
                    try {
                        release.await();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }
                @Override public void onPause() { }
            });

            manager.loadIntegrations();

            IntegrationRegistry registry = readRegistryField(manager);
            assertNotNull("超时件不回滚：实例保留（onStart 可能仍在执行）",
                    registry.getIntegration(COORDINATE));
            assertEquals("超时件状态面维持原值（已知限制）", "RUNNING", readYmlNode().get("state"));
        } finally {
            release.countDown();
            if (originalTimeout == null) {
                System.clearProperty("ecat.guarded.timeout-ms");
            } else {
                System.setProperty("ecat.guarded.timeout-ms", originalTimeout);
            }
        }
    }

    // ==================== 夹具 ====================

    /** manager：instantiate 缝返回指定桩实例（跳过真实 jar 装载，真实生命周期照走）——该缝已随装载机制迁入 Loader 工厂。 */
    private IntegrationManager managerWithStub(final IntegrationBase stub) {
        return new IntegrationManager(mock(EcatCore.class), new IntegrationRegistry(),
                mock(StateManager.class), new File(testDir, "integrations.yml").getPath(), new File(testDir, "integrations/%s.yml").getPath()) {
            @Override
            IntegrationLoader newIntegrationLoader(EcatCore core, IntegrationRegistry registry, IntegrationConfigStore store) {
                return new IntegrationLoader(core, registry, store) {
                    @Override
                    LoadJarResult instantiateIntegration(IntegrationInfo info, List<IntegrationInfo> loadOrder) {
                        return new LoadJarResult(stub, mock(URLClassLoader.class));
                    }
                };
            }
        };
    }

    /** 生命周期全空的桩实例：失败在桩之前的分级（扫描区/版本门/闭包隔离）用例复用。 */
    private static IntegrationBase noopStub() {
        return new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() { }
            @Override public void onPause() { }
        };
    }

    /**
     * 写盘计数缝（随配置存储外迁迁移）：门面内部写盘改走 configStore 后，覆写门面 public
     * updateIntegrationsConfig 不再被经过（静默失效风险），改经 newIntegrationConfigStore
     * 工厂缝注入计数子类——覆写点随存储走，「无失败零写」「残留件不写」断言面不变。
     */
    private class WriteCountingManager extends IntegrationManager {
        private int configWriteCount;

        private WriteCountingManager(IntegrationRegistry registry) {
            super(mock(EcatCore.class), registry, mock(StateManager.class),
                new File(testDir, "integrations.yml").getPath(), new File(testDir, "integrations/%s.yml").getPath());
        }

        @Override
        IntegrationConfigStore newIntegrationConfigStore(String integrationsConfigPath, String integrationItemPath) {
            return new IntegrationConfigStore(integrationsConfigPath, integrationItemPath) {
                @Override
                void updateIntegrationsConfig(Map<String, Map<String, Object>> config) {
                    configWriteCount++;
                    super.updateIntegrationsConfig(config);
                }
            };
        }
    }

    private static IntegrationInfo integrationInfo() {
        return new IntegrationInfo("prevloaded", false, new ArrayList<>(), true, "Stub",
                "com.ecat", "1.0.0", new WebPlatformSupport(), "^1.0.0");
    }

    /** yml 登记：enabled=true 恒定；state/failureReason 按场景给定。 */
    private void writeConfig(String state, String failureReason) throws IOException {
        StringBuilder yml = new StringBuilder();
        yml.append("version: \"4.0\"\n")
                .append("integrations:\n")
                .append("  ").append(COORDINATE).append(":\n")
                .append("    groupId: com.ecat\n")
                .append("    artifactId: prevloaded\n")
                .append("    version: \"1.0.0\"\n")
                .append("    enabled: true\n")
                .append("    state: ").append(state).append("\n");
        if (failureReason != null) {
            yml.append("    failureReason: \"").append(failureReason).append("\"\n");
        }
        Files.write(new File(testDir, "integrations.yml").toPath(),
                yml.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** 夹具 jar 默认形态：requires_core ^4.0.0 与注入版本缝 4.0.0 配对、入口类占位。 */
    private void buildFixtureJar() throws IOException {
        buildFixtureJar("requires_core: \"^4.0.0\"\n", true);
    }

    /**
     * 参数化夹具 jar，落位 fake user.home 本地仓路径。ecatConfigYml=jar 内 ecat-config.yml
     * 原文——坏 yaml 即解析失败夹具、requires_core ^9.0.0 即版本门夹具、dependencies 悬空
     * 坐标即闭包隔离夹具；withEntryClass=false 时不含入口类（扫描失败夹具）。
     */
    private void buildFixtureJar(String ecatConfigYml, boolean withEntryClass) throws IOException {
        File jarFile = new File(testDir,
                ".m2/repository/com/ecat/prevloaded/1.0.0/prevloaded-1.0.0.jar");
        jarFile.getParentFile().mkdirs();
        try (JarOutputStream jarOut = new JarOutputStream(new FileOutputStream(jarFile))) {
            jarOut.putNextEntry(new JarEntry("ecat-config.yml"));
            jarOut.write(ecatConfigYml.getBytes(StandardCharsets.UTF_8));
            jarOut.closeEntry();
            if (withEntryClass) {
                copyEntryClass(jarOut);
            }
        }
    }

    private static void copyEntryClass(JarOutputStream jarOut) throws IOException {
        Class<?> stub = GateStubIntegration.class;
        String entryName = stub.getName().replace('.', '/') + ".class";
        try (InputStream input = stub.getResourceAsStream("/" + entryName)) {
            if (input == null) {
                throw new IOException("GateStubIntegration.class 不在 test-classes");
            }
            jarOut.putNextEntry(new JarEntry(entryName));
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) > 0) {
                jarOut.write(buffer, 0, read);
            }
            jarOut.closeEntry();
        }
    }

    private static IntegrationRegistry readRegistryField(IntegrationManager manager) throws Exception {
        Field field = IntegrationManager.class.getDeclaredField("integrationRegistry");
        field.setAccessible(true);
        return (IntegrationRegistry) field.get(manager);
    }

    private void invokeUpdateLoadedIntegrationsState(IntegrationManager manager) throws Exception {
        // updateLoadedIntegrationsState 已随三段收敛迁 IntegrationLoader（包级），去反射改直调
        manager.loader().updateLoadedIntegrationsState();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readYmlNode() throws IOException {
        try (InputStream input = new FileInputStream(new File(testDir, "integrations.yml"))) {
            Map<String, Object> config = new Yaml().load(input);
            return (Map<String, Object>) ((Map<String, Object>) config.get("integrations"))
                    .get(COORDINATE);
        }
    }

    private static void deleteRecursively(File file) {
        if (file == null || !file.exists()) {
            return;
        }
        File[] children = file.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        if (!file.delete()) {
            file.deleteOnExit();
        }
    }
}
