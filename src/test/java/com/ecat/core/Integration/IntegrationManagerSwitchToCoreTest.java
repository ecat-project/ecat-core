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
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.io.UnsupportedEncodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.function.Supplier;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.Mockito;

import com.alibaba.fastjson2.JSONObject;
import com.ecat.core.EcatCore;
import com.ecat.core.State.StateManager;
import com.ecat.core.Supervision.CoreSidecar;
import com.ecat.core.Supervision.CoreSidecarTestAccess;
import com.ecat.core.Supervision.SupervisorInfo;
import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Supervisor.Protocol.Message;
import com.ecat.core.Supervisor.Protocol.ParseResult;
import com.ecat.core.Supervisor.Protocol.ProtocolCodec;
import com.ecat.core.Upgrade.BackupService;
import com.ecat.core.Upgrade.InstallationLedgerStore;
import com.ecat.core.Upgrade.QueuePlan;
import com.ecat.core.Upgrade.UpgradeOrchestrator;
import com.ecat.core.Upgrade.QueuePlan.PlanState;
import com.ecat.core.Utils.YamlAtomicFileWriter;
import com.ecat.core.Version.CoreVersionsTestAccess;

/**
 * switchToCore 契约：fail-closed 五判据各一例 + 正常路径——真实 sidecar 捕获 SWITCH 行
 * （经 ProtocolCodec 解回核对字段）、替身重启器记录 SWITCH_CORE 调度、计划先置 LOADING。
 * 队列/台账用临时目录真实件（与 UpgradeOrchestratorStateTest 同款夹具），不触真实 .ecat-data。
 */
public class IntegrationManagerSwitchToCoreTest {

    private static final String ACTUAL_CORE = "4.0.0";

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Path root;
    private Path queueRoot;
    private Path snapshotRoot;
    private Path installationsRoot;
    private Path integrationsYml;
    private Path configEntriesRoot;
    private Path integrationsItemDir;
    private String originalUserHome;
    private Supplier<String> originalVersionSource;

    private IntegrationManager manager;
    private UpgradeOrchestrator orchestrator;
    private InstallationLedgerStore ledgerStore;
    private final List<String> restartCalls = new ArrayList<>();

    private CoreSidecar sidecar;
    private PipedOutputStream controlWriter;
    private final ByteArrayOutputStream wire = new ByteArrayOutputStream(64 * 1024);
    /** 置位后协议写入抛 IOException(PrintStream 记 trouble)——构造 SWITCH 写失败形态。 */
    private final AtomicBoolean protocolWriteBroken = new AtomicBoolean(false);

    @Before
    public void setUp() throws IOException {
        root = temp.newFolder("switch-core-test").toPath();
        queueRoot = root.resolve("upgrades");
        snapshotRoot = root.resolve("backups");
        installationsRoot = root.resolve("installations");
        integrationsYml = root.resolve("core").resolve("integrations.yml");
        configEntriesRoot = root.resolve("core").resolve("config_entries");
        integrationsItemDir = root.resolve("integrations");
        Files.createDirectories(integrationsYml.getParent());

        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", root.toFile().getAbsolutePath());
        originalVersionSource = CoreVersionsTestAccess.currentSource();
        CoreVersionsTestAccess.injectSource(() -> ACTUAL_CORE);

        EcatCore coreMock = mock(EcatCore.class);
        manager = new IntegrationManager(coreMock,
                Mockito.mock(IntegrationRegistry.class), Mockito.mock(StateManager.class));
        manager.setSystemRestarter(new SystemRestarter() {
            @Override
            public void scheduleRestart(ExitReason reason, int delaySeconds) {
                restartCalls.add(reason.name() + ":" + delaySeconds);
            }
        });

        ledgerStore = new InstallationLedgerStore(installationsRoot, snapshotRoot, Clock.systemUTC());
        IntegrationRegistry registryMock = mock(IntegrationRegistry.class);
        when(registryMock.getAllCoordinates()).thenReturn(new LinkedHashSet<>());
        BackupService backupService = new BackupService(snapshotRoot, integrationsYml,
                configEntriesRoot, integrationsItemDir, registryMock, ledgerStore);
        orchestrator = new UpgradeOrchestrator(coreMock, queueRoot, snapshotRoot,
                integrationsYml, configEntriesRoot, integrationsItemDir, backupService, ledgerStore);
        when(coreMock.getUpgradeOrchestrator()).thenReturn(orchestrator);
        when(coreMock.getIntegrationManager()).thenReturn(manager);   // 判定窗收口写配置面走真 manager
    }

    @After
    public void tearDown() throws Exception {
        if (sidecar != null) {
            CoreSidecarTestAccess.stop(sidecar);
            sidecar = null;
        }
        if (controlWriter != null) {
            controlWriter.close();
            controlWriter = null;
        }
        System.setProperty("user.home", originalUserHome);
        CoreVersionsTestAccess.injectSource(originalVersionSource);
    }

    // ==================== 正常路径 ====================

    /** 受护+校验全过:SWITCH 行落管道(字段可解回核对)+计划先置 LOADING+按 SWITCH_CORE 调度重启 */
    @Test
    public void switchToCoreHappyPathWritesSwitchLoadsPlanAndRestarts() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-core", "5.0.0", 1);

        manager.switchToCore("plan-core");

        // SWITCH 行经协议解析逐字段核对(替身 sidecar 只捕获,不真换核);wire 里另有 RUN 行
        List<Message> messages = protocolMessages();
        Message.Switch sw = firstOfType(messages, Message.Switch.class);
        assertNotNull("管道里应有一条 SWITCH: " + messages, sw);
        assertEquals(coreJarPath("5.0.0").toString(), sw.getTargetJar());
        assertEquals(sha256Of(coreJarPath("5.0.0")), sw.getSha256());
        assertEquals("5.0.0", sw.getVersion());
        assertEquals("plan-core", sw.getPlanId());
        assertEquals("目标 jar manifest 的 ABI 声明", 1, sw.getSupervisorAbiRequired());

        assertEquals("按默认延迟调度 SWITCH_CORE 重启", Arrays.asList("SWITCH_CORE:5"), restartCalls);
        assertEquals("先写 state 再执行:计划已置 LOADING(判定窗交给新核)", PlanState.LOADING,
                QueuePlan.load(queueRoot.resolve("plan-core")).getState());
        assertTrue("台账已在切换前建账", ledgerStore.read("plan-core").isPresent());
        assertFalse(ledgerStore.read("plan-core").get().isTerminal());
    }

    // ==================== fail-closed 五判据 ====================

    /** 非受护形态:拒绝且计划当场作废(不留 PENDING 孤儿拦死队列;不重启、无 SWITCH 行) */
    @Test
    public void switchToCoreWithoutSupervisorRejected() throws Exception {
        enqueuePlatformPlan("plan-core", "5.0.0", 1);

        try {
            manager.switchToCore("plan-core");
            fail("非受护形态必须拒绝(exit 后无人换核)");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("非受护"));
        }
        assertEquals("发起失败不留 PENDING 孤儿", PlanState.CANCELLED,
                QueuePlan.load(queueRoot.resolve("plan-core")).getState());
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-core").get().getResult());
        assertTrue("拒绝路径不得调度重启", restartCalls.isEmpty());
        assertEquals(0, countKind(protocolMessages(), Message.Switch.class));
    }

    /** supervisor 在场但未声明 ABI(0=未知):兼容性无从判定,拒绝且计划当场作废 */
    @Test
    public void switchToCoreWithUnknownSupervisorAbiRejected() throws Exception {
        registerSidecar(null);
        enqueuePlatformPlan("plan-core", "5.0.0", 1);

        try {
            manager.switchToCore("plan-core");
            fail("ABI 未知必须拒绝");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("ABI"));
        }
        assertEquals("发起失败不留 PENDING 孤儿", PlanState.CANCELLED,
                QueuePlan.load(queueRoot.resolve("plan-core")).getState());
        assertTrue(restartCalls.isEmpty());
    }

    /** 暂存核 jar 缺失:拒绝 */
    @Test
    public void switchToCoreWithMissingStagedJarRejected() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-core", "5.0.0", 1);
        Files.delete(coreJarPath("5.0.0"));

        try {
            manager.switchToCore("plan-core");
            fail("暂存 jar 缺失必须拒绝");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("暂存"));
        }
        assertTrue(restartCalls.isEmpty());
    }

    /** 暂存核 jar 0 字节:拒绝 */
    @Test
    public void switchToCoreWithEmptyStagedJarRejected() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-core", "5.0.0", 1);
        Files.write(coreJarPath("5.0.0"), new byte[0]);

        try {
            manager.switchToCore("plan-core");
            fail("0 字节暂存 jar 必须拒绝");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("暂存"));
        }
    }

    /** sha256 与文件实算不符:拒绝(落盘损坏面) */
    @Test
    public void switchToCoreWithShaMismatchRejected() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-core", "5.0.0", 1);
        Files.write(coreJarPath("5.0.0"), "CORRUPTED-BYTES".getBytes(StandardCharsets.UTF_8));

        try {
            manager.switchToCore("plan-core");
            fail("sha256 不符必须拒绝");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("sha256"));
        }
        assertTrue(restartCalls.isEmpty());
    }

    /** 目标 jar manifest Implementation-Version != 计划目标版本:三方校验 core 侧拒绝 */
    @Test
    public void switchToCoreWithManifestVersionMismatchRejected() throws Exception {
        registerSidecar("1");
        // 计划目标 6.0.0,但暂存 jar manifest 声称 5.0.0(错包/错位形态)
        enqueuePlatformPlan("plan-core", "6.0.0", 1, "5.0.0");

        try {
            manager.switchToCore("plan-core");
            fail("manifest 版本与计划不符必须拒绝");
        } catch (IllegalStateException e) {
            assertTrue(e.getMessage().contains("Implementation-Version"));
        }
        assertTrue(restartCalls.isEmpty());
    }

    /** 未知 plan:IAE(与人工回退入口同族语义) */
    @Test
    public void switchToCoreUnknownPlanRejected() throws Exception {
        registerSidecar("1");
        try {
            manager.switchToCore("no-such-plan");
            fail("未知 plan 必须拒绝");
        } catch (IllegalArgumentException expected) {
            assertTrue(expected.getMessage().contains("no-such-plan"));
        }
    }

    // ==================== C6 准入门（B1 同款校验的 core 侧兜底） ====================

    /** PENDING 计划直接 switchToCore:过 B1 同款校验——禁降级不过 → 计划作废(恰一次,不重复写),拒绝切换 */
    @Test
    public void switchToCoreDowngradePlanRejectedByB1Gate() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-down", "3.9.9", 1);   // 目标 3.9.9 < 当前核 4.0.0

        try {
            manager.switchToCore("plan-down");
            fail("降级计划必须被准入门拒绝（switchToCore 自己的五判据不判版本方向）");
        } catch (IllegalStateException e) {
            assertTrue("拒绝原因应写明降级或准入门: " + e.getMessage(),
                    e.getMessage().contains("降级") || e.getMessage().contains("准入门"));
        }
        assertEquals("计划必须置失败态(作废)", PlanState.CANCELLED,
                QueuePlan.load(queueRoot.resolve("plan-down")).getState());
        assertEquals("台账同步作废", InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-down").get().getResult());
        assertEquals("准入门已作废,发起失败作废不重复写(cancel 步恰一)",
                1, cancelStepCount("plan-down"));
        assertFalse("state.yml 保留准入门拒绝原文,不被发起失败作废覆写",
                QueuePlan.load(queueRoot.resolve("plan-down")).getError().contains("平台切换发起失败"));
        assertTrue("拒绝路径不得调度重启", restartCalls.isEmpty());
        assertEquals(0, countKind(protocolMessages(), Message.Switch.class));
    }

    /** 混批计划(平台件+集成件)直接 switchToCore:B1 拒绝——平台件须单独成批 */
    @Test
    public void switchToCoreMixedBatchRejectedByB1Gate() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-mixed", "5.0.0", 1);
        appendIntegrationItem("plan-mixed", "com.ecat:app", "1.0.0", "2.0.0");

        try {
            manager.switchToCore("plan-mixed");
            fail("混批计划必须被准入门拒绝");
        } catch (IllegalStateException e) {
            assertTrue("拒绝原因须写明单独成批: " + e.getMessage(),
                    e.getMessage().contains("单独成批"));
        }
        assertEquals(PlanState.CANCELLED, QueuePlan.load(queueRoot.resolve("plan-mixed")).getState());
        assertTrue(restartCalls.isEmpty());
        assertEquals(0, countKind(protocolMessages(), Message.Switch.class));
    }

    // ==================== 切换发起段与人工回退/作废的互斥 ====================

    /** 发起段置位在途标记:SWITCH 已托付+重启已排定 → 人工回退被拒(新核失败由 supervisor 自动回退兜底);拒绝不波及台账与重启排定。 */
    @Test
    public void switchToCoreInFlight_manualRollbackRejected() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-core", "5.0.0", 1);
        manager.switchToCore("plan-core");

        UpgradeOrchestrator.RollbackReceipt receipt = orchestrator.manualRollbackPlan("plan-core");

        assertEquals("切换在途 → 人工回退显式拒绝", UpgradeOrchestrator.ReceiptState.REJECTED,
                receipt.getState());
        assertEquals("拒绝原因随回执透出",
                "平台切换已发起，无法人工回退；新核启动失败时系统会自动回退到升级前版本",
                receipt.getReason());
        assertEquals("拒绝不改计划状态", PlanState.LOADING,
                QueuePlan.load(queueRoot.resolve("plan-core")).getState());
        assertFalse("台账不动(保持 RUNNING)", ledgerStore.read("plan-core").get().isTerminal());
        assertEquals("拒绝不额外调度重启", Arrays.asList("SWITCH_CORE:5"), restartCalls);

        // 两步都成功后、判定窗收口前:作废被拒(在途),判定窗照常收口 COMPLETE
        CoreVersionsTestAccess.injectSource(() -> "5.0.0");
        orchestrator.runPostLoadPhase();
        assertEquals("判定窗照常收口 COMPLETE(成功发起不作废)", PlanState.COMPLETE,
                QueuePlan.load(queueRoot.resolve("plan-core")).getState());
        assertEquals(InstallationLedgerStore.PlanResult.SUCCESS,
                ledgerStore.read("plan-core").get().getResult());
    }

    /** SWITCH 写失败:计划当场作废(不留 LOADING 悬挂),异常原文重抛,队列无活动平台计划残留。 */
    @Test
    public void switchToCoreSwitchWriteFailure_voidsPlanImmediately() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-core", "5.0.0", 1);
        protocolWriteBroken.set(true);

        try {
            manager.switchToCore("plan-core");
            fail("SWITCH 写失败必须拒绝切换(请求未托付)");
        } catch (IllegalStateException expected) {
            assertTrue("core-api 取异常原文: " + expected.getMessage(),
                    expected.getMessage().contains("SWITCH"));
        }
        assertTrue("写失败路径不得调度重启", restartCalls.isEmpty());
        assertEquals("发起失败计划当场作废(不停 LOADING 悬挂)", PlanState.CANCELLED,
                QueuePlan.load(queueRoot.resolve("plan-core")).getState());
        assertTrue("作废原因进 state.yml",
                QueuePlan.load(queueRoot.resolve("plan-core")).getError().contains("平台切换发起失败"));
        assertEquals("台账同步作废", InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-core").get().getResult());
        assertNull("队列无 PENDING/LOADING 平台计划残留(core-api 前置条件可通过)",
                orchestrator.currentPlanSnapshot());
    }

    /** 重启排定失败(发起段最后一环):计划当场作废,异常按原样重抛。 */
    @Test
    public void switchToCoreRestartScheduleFailure_voidsPlan() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-core", "5.0.0", 1);
        manager.setSystemRestarter(new SystemRestarter() {
            @Override
            public void scheduleRestart(ExitReason reason, int delaySeconds) {
                throw new IllegalStateException("重启排定失败(测试注入)");
            }
        });

        try {
            manager.switchToCore("plan-core");
            fail("重启排定失败必须暴露");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("重启排定失败"));
        }
        assertEquals("发起失败计划当场作废", PlanState.CANCELLED,
                QueuePlan.load(queueRoot.resolve("plan-core")).getState());
        assertEquals("台账同步作废", InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-core").get().getResult());
        assertNull("队列无 PENDING/LOADING 平台计划残留", orchestrator.currentPlanSnapshot());
    }

    /**
     * 边界:SWITCH 已写出但重启排定失败 → 仍作废且清在途标记。依据:supervisor 只在 core
     * 以宣告 SWITCH_CORE(22) 退出时才消费 SWITCH,22 只由那次被排定的重启的停机 hook
     * 宣告——排定失败就不会有 22,该 SWITCH 不会被消费,作废不会造成「计划作废而系统换核」。
     */
    @Test
    public void switchToCoreSwitchDeliveredButScheduleFailed_voidsAndClearsMarker() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-core", "5.0.0", 1);
        manager.setSystemRestarter(new SystemRestarter() {
            @Override
            public void scheduleRestart(ExitReason reason, int delaySeconds) {
                throw new IllegalStateException("重启排定失败(测试注入)");
            }
        });

        try {
            manager.switchToCore("plan-core");
            fail("重启排定失败必须暴露");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("重启排定失败"));
        }
        assertEquals("SWITCH 已写出(协议行在管道)", 1,
                countKind(protocolMessages(), Message.Switch.class));
        assertEquals("排定失败仍当场作废", PlanState.CANCELLED,
                QueuePlan.load(queueRoot.resolve("plan-core")).getState());
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-core").get().getResult());
        try {
            orchestrator.manualRollbackPlan("plan-core");
            fail("已作废计划不可再回退");
        } catch (IllegalArgumentException expected) {
            assertFalse("在途标记已清:不再按「切换在途」拒绝", expected.getMessage().contains("在途"));
        }
    }

    /** 作废先到:悬挂计划作废后 switchToCore 被准入门拒绝——终态计划不复活成 LOADING。 */
    @Test
    public void switchToCoreAfterVoidRefused() throws Exception {
        registerSidecar("1");
        enqueuePlatformPlan("plan-core", "5.0.0", 1);
        rewritePlanState("plan-core", PlanState.LOADING);   // 悬挂形态(boot 队列链/遗留,无发起标记)

        assertEquals(UpgradeOrchestrator.ReceiptState.VOIDED,
                orchestrator.manualRollbackPlan("plan-core").getState());

        try {
            manager.switchToCore("plan-core");
            fail("终态计划必须被准入门拒绝(不得复活成 LOADING)");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("终态"));
        }
        assertEquals("已作废计划保持终态", PlanState.CANCELLED,
                QueuePlan.load(queueRoot.resolve("plan-core")).getState());
        assertTrue("拒绝路径不得调度重启", restartCalls.isEmpty());
        assertEquals(0, countKind(protocolMessages(), Message.Switch.class));
    }

    // ==================== 受护查询转发 ====================

    /** getSupervisorInfo 纯转发:受护+声明 ABI 的形态如实透出 */
    @Test
    public void getSupervisorInfoForwardsCurrentShape() throws Exception {
        registerSidecar("2");

        SupervisorInfo info = manager.getSupervisorInfo();

        assertNotNull(info);
        assertTrue(info.isSupervised());
        assertEquals(2, info.getSupervisorAbi());
        assertEquals(ACTUAL_CORE, info.getCoreVersion());
    }

    // ==================== 夹具与辅助 ====================

    /** 受护形态注册:协议输出入内存汇,控制通道保持打开,@After 统一收口。 */
    private void registerSidecar(String abi) throws Exception {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("ECAT_SUPERVISOR", "1");
        env.put("ECAT_RUN_ID", "run-switch");
        if (abi != null) {
            env.put("ECAT_SUPERVISOR_ABI", abi);
        }
        if (controlWriter != null) {
            controlWriter.close();
        }
        controlWriter = new PipedOutputStream();
        PipedInputStream controlIn = new PipedInputStream(controlWriter, 4096);
        sidecar = CoreSidecar.start(env, protocolOut(), controlIn, 60_000);
    }

    /** 协议输出汇:正常时写入 wire;protocolWriteBroken 置位后写入抛 IOException
     *  (PrintStream 捕获记 trouble → requestSwitch 判写失败并抛 ISE)。 */
    private PrintStream protocolOut() throws UnsupportedEncodingException {
        return new PrintStream(new OutputStream() {
            @Override
            public void write(int b) throws IOException {
                if (protocolWriteBroken.get()) {
                    throw new IOException("测试注入:协议管道已断");
                }
                wire.write(b);
            }
        }, true, "UTF-8");
    }

    /** 平台计划夹具:core 坐标单条目,staged 核 jar(带 manifest)落 ~/.m2,实算 sha256 进 manifest。 */
    private void enqueuePlatformPlan(String planId, String targetVersion, Integer abi) throws IOException {
        enqueuePlatformPlan(planId, targetVersion, abi, targetVersion);
    }

    /** jarManifestVersion 与 targetVersion 可错开:构造「manifest 版本≠计划目标」的错包形态。 */
    private void enqueuePlatformPlan(String planId, String targetVersion, Integer abi,
            String jarManifestVersion) throws IOException {
        String sha = fixtureCoreJar(targetVersion, jarManifestVersion, abi);
        Path planDir = queueRoot.resolve(planId);
        Files.createDirectories(planDir);
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("kind", "jar");
        file.put("group_id", "com.ecat");
        file.put("artifact_id", "ecat-core");
        file.put("version", targetVersion);
        file.put("filename", "ecat-core-" + targetVersion + ".jar");
        file.put("sha256", sha);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("group_id", "com.ecat");
        item.put("artifact_id", "ecat-core");
        item.put("installed_version", ACTUAL_CORE);
        item.put("target_version", targetVersion);
        item.put("files", new ArrayList<>(Arrays.asList(file)));
        Map<String, Object> manifest = new LinkedHashMap<>();
        manifest.put("schemaVersion", 1);
        manifest.put("planId", planId);
        manifest.put("type", "UPGRADE");
        manifest.put("createdAt", "2026-12-06T00:00:00Z");
        manifest.put("items", new ArrayList<>(Arrays.asList(item)));
        Files.write(planDir.resolve("manifest.json"),
                new JSONObject(manifest).toJSONString().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("schemaVersion", 1);
        state.put("planId", planId);
        state.put("state", PlanState.PENDING.name());
        state.put("enqueuedAt", "2026-12-06T00:00:00Z");
        state.put("attempts", 0);
        new YamlAtomicFileWriter().write(state, planDir.resolve("state.yml").toFile());
    }

    /** 在既有平台计划 manifest 里追加一条集成件条目，构造混批形态（准入门在文件面前就整计划拒绝）。 */
    private void appendIntegrationItem(String planId, String coordinate, String installedVersion,
            String targetVersion) throws IOException {
        Path manifestPath = queueRoot.resolve(planId).resolve("manifest.json");
        JSONObject manifest = JSONObject.parseObject(
                new String(Files.readAllBytes(manifestPath), StandardCharsets.UTF_8));
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("group_id", coordinate.split(":")[0]);
        item.put("artifact_id", coordinate.split(":")[1]);
        item.put("installed_version", installedVersion);
        item.put("target_version", targetVersion);
        item.put("files", new ArrayList<>());
        manifest.getJSONArray("items").add(new JSONObject(item));
        Files.write(manifestPath, manifest.toJSONString().getBytes(StandardCharsets.UTF_8));
    }

    /** 直接重写计划状态文件(构造无发起标记的悬挂形态——测试注入专用,字段与入队夹具同源)。 */
    private void rewritePlanState(String planId, PlanState state) throws IOException {
        Map<String, Object> stateDoc = new LinkedHashMap<>();
        stateDoc.put("schemaVersion", 1);
        stateDoc.put("planId", planId);
        stateDoc.put("state", state.name());
        stateDoc.put("enqueuedAt", "2026-12-06T00:00:00Z");
        stateDoc.put("attempts", 0);
        new YamlAtomicFileWriter().write(stateDoc,
                queueRoot.resolve(planId).resolve("state.yml").toFile());
    }

    /** 目标核夹具 jar 一次成型(幂等保 sha 稳定):manifest 携带版本与可选 ABI。 */
    private String fixtureCoreJar(String pathVersion, Integer abi) throws IOException {
        return fixtureCoreJar(pathVersion, pathVersion, abi);
    }

    /** manifest 版本可与路径版本错开(错包形态夹具);manifest 条目手工写出(缺 Manifest-Version 主属性的 Manifest.write 只出分隔行,夹具文本自带主属性)。 */
    private String fixtureCoreJar(String pathVersion, String manifestVersion, Integer abi) throws IOException {
        Path jarPath = coreJarPath(pathVersion);
        if (!Files.exists(jarPath)) {
            Files.createDirectories(jarPath.getParent());
            StringBuilder manifestText = new StringBuilder();
            manifestText.append("Manifest-Version: 1.0\r\n");
            manifestText.append("Implementation-Version: ").append(manifestVersion).append("\r\n");
            if (abi != null) {
                manifestText.append("Ecat-Supervisor-Abi: ").append(abi).append("\r\n");
            }
            manifestText.append("\r\n");
            try (ZipOutputStream zipOut = new ZipOutputStream(Files.newOutputStream(jarPath))) {
                zipOut.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
                zipOut.write(manifestText.toString().getBytes(StandardCharsets.UTF_8));
                zipOut.closeEntry();
                zipOut.putNextEntry(new ZipEntry("placeholder.txt"));
                zipOut.write(("core:" + manifestVersion + ":abi=" + abi).getBytes(StandardCharsets.UTF_8));
                zipOut.closeEntry();
            }
        }
        return sha256Of(jarPath);
    }

    private Path coreJarPath(String version) {
        return root.resolve(".m2/repository/com/ecat/ecat-core/" + version
                + "/ecat-core-" + version + ".jar");
    }

    /** 台账 cancel 步计数(重复作废检测用;无台账/无该步=0,断言自行显形)。 */
    private int cancelStepCount(String planId) {
        int count = 0;
        for (InstallationLedgerStore.Step step : ledgerStore.read(planId).get().getSteps()) {
            if ("cancel".equals(step.getName())) {
                count++;
            }
        }
        return count;
    }

    private String sha256Of(Path file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest(Files.readAllBytes(file))) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IOException("sha256 计算失败: " + file, e);
        }
    }

    private List<Message> protocolMessages() {
        List<Message> messages = new ArrayList<Message>();
        try {
            for (String line : wire.toString("UTF-8").split("\n", -1)) {
                ParseResult<Message> result = ProtocolCodec.tryParse(line);
                if (result.getKind() == ParseResult.Kind.MESSAGE) {
                    messages.add(result.getValue());
                }
            }
        } catch (UnsupportedEncodingException e) {
            throw new IllegalStateException("UTF-8 恒可用", e);
        }
        return messages;
    }

    private static int countKind(List<Message> messages, Class<? extends Message> kind) {
        int count = 0;
        for (Message message : messages) {
            if (kind.isInstance(message)) {
                count++;
            }
        }
        return count;
    }

    /** 首个指定类型消息(不存在=null,断言自行显形)。 */
    private static Message.Switch firstOfType(List<Message> messages, Class<? extends Message> kind) {
        for (Message message : messages) {
            if (kind.isInstance(message)) {
                return (Message.Switch) message;
            }
        }
        return null;
    }
}
