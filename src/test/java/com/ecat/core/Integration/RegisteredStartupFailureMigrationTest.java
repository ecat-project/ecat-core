package com.ecat.core.Integration;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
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
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
 * IntegrationManagerTest 先例）；yml 经 INTEGRATIONS_CONFIG_PATH 静态反射指向临时文件，
 * user.home 重定向到临时目录供 jar 扫描（BootFailureIsolationTest 先例）。
 */
public class RegisteredStartupFailureMigrationTest {

    private static final String COORDINATE = "com.ecat:prevloaded";

    private File testDir;
    private String originalUserHome;
    private String originalConfigPath;
    private java.util.function.Supplier<String> originalVersionSource;

    @Before
    public void setUp() throws Exception {
        testDir = new File("target", ".ecat-registered-failure-migration");
        deleteRecursively(testDir);
        assertTrue(testDir.mkdirs());

        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", testDir.getAbsolutePath());
        Field configPathField = IntegrationManager.class.getDeclaredField("INTEGRATIONS_CONFIG_PATH");
        configPathField.setAccessible(true);
        originalConfigPath = (String) configPathField.get(null);
        configPathField.set(null, new File(testDir, "integrations.yml").getPath());

        // 版本缝注值（CoreRequiresCoreGateTest 先例）：单测无 fat jar manifest，
        // 不注值则 requires_core 门在 loadSingleIntegration 入口先杀，桩的 onStart 根本到不了
        originalVersionSource = CoreVersionsTestAccess.currentSource();
        CoreVersionsTestAccess.injectSource(() -> "4.0.0");
    }

    @After
    public void tearDown() throws Exception {
        CoreVersionsTestAccess.injectSource(originalVersionSource);
        System.setProperty("user.home", originalUserHome);
        Field configPathField = IntegrationManager.class.getDeclaredField("INTEGRATIONS_CONFIG_PATH");
        configPathField.setAccessible(true);
        configPathField.set(null, originalConfigPath);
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
        live.loadOption = new IntegrationLoadOption(mock(java.net.URLClassLoader.class));
        live.loadOption.setIntegrationInfo(info);
        registry.register(COORDINATE, live);

        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class), registry,
                mock(StateManager.class));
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
        live.loadOption = new IntegrationLoadOption(mock(java.net.URLClassLoader.class));
        live.loadOption.setIntegrationInfo(info);
        registry.register(COORDINATE, live);

        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class), registry,
                mock(StateManager.class));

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
                new IntegrationRegistry(), mock(StateManager.class));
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
                new IntegrationRegistry(), mock(StateManager.class));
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

    /** 无失败场景：tracker 无失败账 → 对账零写，yml 维持原值（含「保持上次已知值」语义）。 */
    @Test
    public void noFailureAccountLeavesYmlUntouched() throws Exception {
        writeConfig("RUNNING", null);
        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class),
                new IntegrationRegistry(), mock(StateManager.class));

        manager.migrateFailedLoadedIntegrations(new StartupLoadTracker());

        Map<String, Object> node = readYmlNode();
        assertEquals("RUNNING", node.get("state"));
        assertNull(node.get("failureReason"));
    }

    /** 边界：PENDING_UPGRADE 的重启失败语义不同，不由本对账迁移。 */
    @Test
    public void pendingUpgradeNotMigratedByLoadedReconciliation() throws Exception {
        writeConfig("PENDING_UPGRADE", null);
        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class),
                new IntegrationRegistry(), mock(StateManager.class));
        StartupLoadTracker tracker = new StartupLoadTracker();
        tracker.recordFailure(COORDINATE, StartupLoadTracker.STAGE_LOAD, "exception=X, reason=y");

        manager.migrateFailedLoadedIntegrations(tracker);

        assertEquals("PENDING_UPGRADE", readYmlNode().get("state"));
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
        final java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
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

    /** manager：instantiateIntegration 缝隙返回指定桩实例（跳过真实 jar 装载，真实生命周期照走）。 */
    private IntegrationManager managerWithStub(final IntegrationBase stub) {
        return new IntegrationManager(mock(EcatCore.class), new IntegrationRegistry(),
                mock(StateManager.class)) {
            @Override
            protected LoadJarResult instantiateIntegration(IntegrationInfo info, List<IntegrationInfo> loadOrder) {
                return new LoadJarResult(stub, mock(java.net.URLClassLoader.class));
            }
        };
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

    /** 夹具 jar（无依赖、requires_core ^4.0.0 与注入版本缝 4.0.0 配对、入口类占位）落位 fake user.home 本地仓路径。 */
    private void buildFixtureJar() throws IOException {
        String config = "requires_core: \"^4.0.0\"\n";
        File jarFile = new File(testDir,
                ".m2/repository/com/ecat/prevloaded/1.0.0/prevloaded-1.0.0.jar");
        jarFile.getParentFile().mkdirs();
        try (JarOutputStream jarOut = new JarOutputStream(new FileOutputStream(jarFile))) {
            jarOut.putNextEntry(new JarEntry("ecat-config.yml"));
            jarOut.write(config.getBytes(StandardCharsets.UTF_8));
            jarOut.closeEntry();
            copyEntryClass(jarOut);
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
        Method method = IntegrationManager.class.getDeclaredMethod("updateLoadedIntegrationsState");
        method.setAccessible(true);
        method.invoke(manager);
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
