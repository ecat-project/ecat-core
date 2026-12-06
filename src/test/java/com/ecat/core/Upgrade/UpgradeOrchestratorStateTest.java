/*
 * Copyright (c) 2026 ECAT Team
 */

package com.ecat.core.Upgrade;

import com.alibaba.fastjson2.JSONObject;
import com.ecat.core.EcatCore;
import com.ecat.core.Integration.IntegrationBase;
import com.ecat.core.Integration.IntegrationManager;
import com.ecat.core.Integration.IntegrationRegistry;
import com.ecat.core.Upgrade.QueuePlan.PlanState;
import com.ecat.core.Supervision.CoreSidecar;
import com.ecat.core.Supervision.CoreSidecarTestAccess;
import com.ecat.core.Utils.YamlAtomicFileWriter;
import com.ecat.core.Version.CoreVersionsTestAccess;

import java.io.ByteArrayOutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.io.PrintStream;
import java.util.Collections;
import java.util.List;
import java.util.LinkedHashSet;

import org.junit.After;import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * UpgradeOrchestrator 状态机单测:崩溃注入/回滚/多任务串行/人工入口(§7 用例矩阵)。
 *
 * <p>技法:临时 queueRoot/backups/installations 注入;真实 BackupService(夹具核程序缝)
 * + spy(可验证回滚调用面);IntegrationManager mock(内存配置仓+真实 yml 文件
 * 双写同步,终盘 yml 对账有据);崩溃注入=盘面真实推进到中点后改写 state 词(或撕裂文件),
 * 重建编排器实例重放——单测内的「重启」=新实例+同盘面,确定性零真实进程杀;全同步零 sleep。
 * 夹具 jar 用 JarOutputStream 现刻(user.home 重定向 ~/.m2,一次成型保 sha 稳定),
 * requires_core 经 CoreVersionsTestAccess 版本缝判定。</p>
 *
 * <p>负向自检纪律:损坏/乱序用例断言必进回滚/FAILED 而非续推;LOADING_FAILED 断言
 * 零回滚调用(D24 有牙);台账映射钉 RUNNING(误用 finish 即红)。</p>
 *
 * @author coffee
 */
public class UpgradeOrchestratorStateTest {

    private static final String ACTUAL_CORE = "4.0.0";
    private static final String COORD = "com.ecat:app";

    @Rule
    public TemporaryFolder temp = new TemporaryFolder();

    private Path root;
    private Path queueRoot;
    private Path snapshotRoot;
    private Path installationsRoot;
    private Path integrationsYml;
    private Path configEntriesRoot;
    private Path integrationsItemDir;
    private Path coreProgramFixture;
    private String originalUserHome;
    private Supplier<String> originalVersionSource;

    private EcatCore coreMock;
    private IntegrationManager managerMock;
    private IntegrationRegistry registryMock;
    private IntegrationBase loadedInstance;
    /** integrations.yml 内存权威仓(mock 读=深拷贝,写=落仓+真实 yml 文件同步) */
    private Map<String, Map<String, Object>> configStore;
    private InstallationLedgerStore ledgerStore;
    private BackupService backupService;
    private UpgradeOrchestrator orchestrator;

    /** 受护形态夹具(B1/B5 平台分支判定依据):经 CoreSidecar.start 登记 current */
    private CoreSidecar sidecarUnderTest;
    private PipedOutputStream sidecarControlWriter;
    private final ByteArrayOutputStream sidecarWire = new ByteArrayOutputStream(64 * 1024);

    @Before
    public void setUp() throws IOException {
        root = temp.newFolder("ecat-upgrade-test").toPath();
        queueRoot = root.resolve("upgrades");
        snapshotRoot = root.resolve("backups");
        installationsRoot = root.resolve("installations");
        integrationsYml = root.resolve("core").resolve("integrations.yml");
        configEntriesRoot = root.resolve("core").resolve("config_entries");
        integrationsItemDir = root.resolve("integrations");
        coreProgramFixture = root.resolve("ecat-core-fixture.jar");
        Files.createDirectories(integrationsYml.getParent());
        Files.write(coreProgramFixture, "CORE-JAR-BYTES".getBytes(StandardCharsets.UTF_8));

        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", root.toFile().getAbsolutePath());
        originalVersionSource = CoreVersionsTestAccess.currentSource();
        CoreVersionsTestAccess.injectSource(() -> ACTUAL_CORE);

        coreMock = mock(EcatCore.class);
        managerMock = mock(IntegrationManager.class);
        registryMock = mock(IntegrationRegistry.class);
        loadedInstance = mock(IntegrationBase.class);
        when(coreMock.getIntegrationManager()).thenReturn(managerMock);
        when(coreMock.getIntegrationRegistry()).thenReturn(registryMock);

        configStore = new LinkedHashMap<>();
        configStore.put("integrations", new LinkedHashMap<>());
        putEntry(COORD, "1.0.0", true);
        syncYmlFile();

        // 快照 jar 面(snapshotJars 按 yml 坐标硬链接 ~/.m2):现装版本夹具一次成型
        fixtureJar("app", "1.0.0", "*");
        fixtureJar("lib", "1.5.0", "*");

        when(managerMock.loadIntegrationsConfig()).thenAnswer(inv -> deepCopy(configStore));
        doAnswer(inv -> {
            Map<String, Map<String, Object>> doc = typedDoc(inv.getArgument(0));
            configStore.clear();
            configStore.putAll(doc);
            syncYmlFile();
            return null;
        }).when(managerMock).updateIntegrationsConfig(any());

        ledgerStore = new InstallationLedgerStore(installationsRoot, snapshotRoot, Clock.systemUTC());
        // 默认无 BackupHook 参与者(注册表空集);钩子形态用例在用例内注入参与者
        when(registryMock.getAllCoordinates()).thenReturn(new LinkedHashSet<>());
        backupService = spy(new BackupService(snapshotRoot, integrationsYml, configEntriesRoot,
                integrationsItemDir, registryMock, ledgerStore) {
            @Override
            protected Path coreProgramLocation() {
                return coreProgramFixture;
            }
        });
        orchestrator = new UpgradeOrchestrator(coreMock, queueRoot, snapshotRoot,
                integrationsYml, configEntriesRoot, integrationsItemDir, backupService, ledgerStore);
    }

    @After
    public void tearDown() throws Exception {
        System.setProperty("user.home", originalUserHome);
        CoreVersionsTestAccess.injectSource(originalVersionSource);
        if (sidecarUnderTest != null) {
            CoreSidecarTestAccess.stop(sidecarUnderTest);
            sidecarUnderTest = null;
        }
        if (sidecarControlWriter != null) {
            sidecarControlWriter.close();
            sidecarControlWriter = null;
        }
    }

    // ==================== T5 无队列零差异(回归) ====================

    /** 空 queueRoot:两阶段直通毫秒返回;配置零写调用,与现状启动路径无观测差异 */
    @Test
    public void emptyQueue_zeroCostPassthrough_zeroConfigWrites() {
        long start = System.nanoTime();
        orchestrator.runPreLoadPhase();
        orchestrator.runPostLoadPhase();
        long elapsedMillis = (System.nanoTime() - start) / 1_000_000;

        assertTrue("无队列应毫秒返回,实测 " + elapsedMillis + "ms", elapsedMillis < 2000);
        verify(managerMock, never()).updateIntegrationsConfig(any());
        assertFalse("队列目录不存在时两阶段直通不应创建它", Files.exists(queueRoot));
    }

    // ==================== T9 平台条目 B1 门 ====================

    /** manifest 目标=core 自身坐标且非受护形态 → B1 拒绝=整队作废(CANCELLED 良性终态);零变更零提交 */
    @Test
    public void coreCoordinate_notSupervised_b1Failure_voided() throws IOException {
        JSONObject item = platformItem(ACTUAL_CORE, "9.9.9", 1);
        enqueuePlan("plan-core", "2026-10-01T08:30:00Z", item);

        orchestrator.runPreLoadPhase();

        assertEquals("非受护形态 B1 拒绝=整队作废(良性终态,不停队)", PlanState.CANCELLED,
                loadPlan("plan-core").getState());
        assertTrue("拒绝原因应写明需要 supervisor: " + loadPlan("plan-core").getError(),
                loadPlan("plan-core").getError().contains("supervisor"));
        assertTrue("作废原因应标注前提复验失败",
                loadPlan("plan-core").getError().contains("前提复验失败"));
        verify(managerMock, never()).updateIntegrationsConfig(any());
    }

    /** 受护形态:目标>当前+ABI 声明在 → B1 过 → 平台条目跳过 yml 面直达 LOADING(提交面=supervisor 翻指针) */
    @Test
    public void platformPlan_supervised_passesB1ToLoading_thenCompletesWhenVersionMatches() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));

            rebuildOrchestrator().runPreLoadPhase();

            assertEquals("受护+版本升级合法 → LOADING(判定窗=切换后新核)", PlanState.LOADING,
                    loadPlan("plan-core").getState());
            assertNull("平台条目不写 integrations.yml", readYmlEntry("com.ecat:ecat-core"));

            // 新核接管形态:版本源=目标版本 → B5 平台判定 COMPLETE
            CoreVersionsTestAccess.injectSource(() -> "5.0.0");
            rebuildOrchestrator().runPostLoadPhase();

            assertEquals("当前核版本==目标 → COMPLETE(新核自判)", PlanState.COMPLETE,
                    loadPlan("plan-core").getState());
            assertEquals(InstallationLedgerStore.PlanResult.SUCCESS,
                    ledgerStore.read("plan-core").get().getResult());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 受护但目标<=当前:降级与同版本空操作都在 B1 拒绝 */
    @Test
    public void platformPlan_downgradeOrSameVersion_rejected() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-down", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "3.9.9", 1));
            enqueuePlan("plan-same", "2026-10-01T08:31:00Z",
                    platformItem(ACTUAL_CORE, ACTUAL_CORE, 1));

            rebuildOrchestrator().runPreLoadPhase();

            assertTrue("降级应被拒: " + loadPlan("plan-down").getError(),
                    loadPlan("plan-down").getError().contains("禁降级"));
            assertEquals("同版本计划作为余队随整队作废(队首语义,不带自身判据文案)",
                    PlanState.CANCELLED, loadPlan("plan-same").getState());
            assertEquals(PlanState.CANCELLED, loadPlan("plan-down").getState());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 受护但目标 jar 未声明 Ecat-Supervisor-Abi → 视为不兼容,拒绝 */
    @Test
    public void platformPlan_missingAbiAttribute_rejectedAsIncompatible() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-noabi", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", null));

            rebuildOrchestrator().runPreLoadPhase();

            assertTrue("缺 ABI 声明应拒: " + loadPlan("plan-noabi").getError(),
                    loadPlan("plan-noabi").getError().contains("Ecat-Supervisor-Abi"));
            assertEquals(PlanState.CANCELLED, loadPlan("plan-noabi").getState());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    // ==================== T4 多任务串行+首败停队 ====================

    /** 三 plan 入队,首 plan B1 败(sha256 不符)→ 整队作废:三笔 CANCELLED,台账各笔 CANCELLED 留原因 */
    @Test
    public void multiPlan_headB1Failure_voidsWholeQueue() throws IOException {
        JSONObject item = baseItem("com.ecat", "app", "1.0.0", "2.0.0");
        JSONObject file = fixtureFileJson("app", "2.0.0", "deadbeef");   // 故意错 sha256
        item.put("files", new ArrayList<>(Arrays.asList(file)));
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", item);
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());
        enqueuePlan("plan-c", "2026-10-01T08:32:00Z", validUpgradeItem());

        orchestrator.runPreLoadPhase();

        assertEquals("队首作废(良性终态,不停队)", PlanState.CANCELLED, loadPlan("plan-a").getState());
        assertEquals("余队随整队作废", PlanState.CANCELLED, loadPlan("plan-b").getState());
        assertEquals(PlanState.CANCELLED, loadPlan("plan-c").getState());
        assertTrue("队首 error 含 sha256 原文", loadPlan("plan-a").getError().contains("sha256"));
        // 作废留台账:整队三笔各留 CANCELLED 终态(升级页面可见,不再是 RUNNING 永挂)
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-a").get().getResult());
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-b").get().getResult());
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-c").get().getResult());
    }

    // ==================== T1 崩溃注入(逐矩阵行重建重放) ====================

    /** VERIFYING 中杀:重跑 B1(纯读复验,幂等安全)→ 续推全链 → COMPLETE */
    @Test
    public void crashInVerifying_rerunB1_resumeForward() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rewriteState("plan-a", PlanState.VERIFYING);
        loadedCoordinate(COORD);

        rebuildOrchestrator().runPreLoadPhase();
        rebuildOrchestrator().runPostLoadPhase();

        assertEquals("VERIFYING 重放应续推到 COMPLETE", PlanState.COMPLETE, loadPlan("plan-a").getState());
    }

    /** BACKING_UP 中杀:重做 B2(先清半快照;半快照垃圾不残留)→ 续推 */
    @Test
    public void crashInBackingUp_redoB2_halfSnapshotCleared() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rewriteState("plan-a", PlanState.BACKING_UP);
        Path halfSnapshot = snapshotRoot.resolve("plan-a");
        Files.createDirectories(halfSnapshot);
        Files.write(halfSnapshot.resolve("stale-partial.bin"), "GARBAGE".getBytes(StandardCharsets.UTF_8));
        loadedCoordinate(COORD);

        rebuildOrchestrator().runPreLoadPhase();
        rebuildOrchestrator().runPostLoadPhase();

        assertEquals(PlanState.COMPLETE, loadPlan("plan-a").getState());
        assertFalse("重做 B2 应清半快照垃圾", Files.exists(halfSnapshot.resolve("stale-partial.bin")));
    }

    /** BACKED_UP 中杀(快照已成立,B3 未启动):直进 B3 → 续推 */
    @Test
    public void crashAfterBackedUp_directIntoB3() throws IOException {
        // 真实链推到快照成立(registry 空→判定窗前停),再回拨 state=BACKED_UP 模拟「B3 前杀」
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();
        assertEquals(PlanState.LOADING, loadPlan("plan-a").getState());
        rewriteState("plan-a", PlanState.BACKED_UP);
        loadedCoordinate(COORD);

        rebuildOrchestrator().runPreLoadPhase();
        rebuildOrchestrator().runPostLoadPhase();

        assertEquals("BACKED_UP 直进 B3 应续推", PlanState.COMPLETE, loadPlan("plan-a").getState());
    }

    /** PROGRAM_UPGRADING 提交后杀(yml 已新,load 前):B3 幂等重跑→按标记续推 */
    @Test
    public void crashAfterCommitWhileProgramUpgrading_b3IdempotentRerun() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();
        assertEquals("提交已发生(yml 已新)",
                "2.0.0", readYmlEntry(COORD).get("version"));
        rewriteState("plan-a", PlanState.PROGRAM_UPGRADING);
        loadedCoordinate(COORD);

        rebuildOrchestrator().runPreLoadPhase();
        rebuildOrchestrator().runPostLoadPhase();

        assertEquals("B3 幂等重跑后按标记续推", PlanState.COMPLETE, loadPlan("plan-a").getState());
        assertEquals("终盘 yml version=新值(零幽灵态)",
                "2.0.0", readYmlEntry(COORD).get("version"));
    }

    /** LOADING 中杀(registry 半注册,判定未跑):新实例判定窗重开→COMPLETE */
    @Test
    public void crashWhileLoading_judgmentWindowReopens() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();
        assertEquals(PlanState.LOADING, loadPlan("plan-a").getState());
        loadedCoordinate(COORD);

        rebuildOrchestrator().runPostLoadPhase();

        assertEquals(PlanState.COMPLETE, loadPlan("plan-a").getState());
    }

    /** state.yml 撕裂:快照在→保守回滚 ROLLED_BACK;余队 PENDING→CANCELLED;台账 ROLLED_BACK */
    @Test
    public void stateFileTorn_withSnapshot_conservativeRollback() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());
        // 真实链推到快照成立(registry 空),再撕裂 state
        rebuildOrchestrator().runPreLoadPhase();
        Files.write(queueRoot.resolve("plan-a").resolve("state.yml"),
                "state: [torn\n".getBytes(StandardCharsets.UTF_8));

        rebuildOrchestrator().runPreLoadPhase();

        assertEquals("撕裂+快照在=保守回滚", PlanState.ROLLED_BACK, loadPlan("plan-a").getState());
        assertEquals("余队 PENDING 波及作废", PlanState.CANCELLED, loadPlan("plan-b").getState());
        assertEquals(InstallationLedgerStore.PlanResult.ROLLED_BACK,
                ledgerStore.read("plan-a").get().getResult());
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-b").get().getResult());
        // 三面对账:程序面回到升级前
        assertEquals("yml 回到旧值", "1.0.0", readYmlEntry(COORD).get("version"));
    }

    /** state.yml 撕裂且无快照(PENDING 期):计划作废 FAILED+停队;余队冻结不续推 */
    @Test
    public void stateFileTorn_withoutSnapshot_planVoided_queueFrozen() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());
        Files.write(queueRoot.resolve("plan-a").resolve("state.yml"),
                "state: {torn\n".getBytes(StandardCharsets.UTF_8));

        rebuildOrchestrator().runPreLoadPhase();

        assertEquals("撕裂+无快照(零变更段)=作废", PlanState.FAILED, loadPlan("plan-a").getState());
        assertEquals("停队:余队保持 PENDING", PlanState.PENDING, loadPlan("plan-b").getState());
        assertEquals(InstallationLedgerStore.PlanResult.FAILED,
                ledgerStore.read("plan-a").get().getResult());
    }

    /** manifest 撕裂(state 完好):同保守回滚路径(manifest 为 B1 复验依据,不可信即回滚) */
    @Test
    public void manifestTorn_conservativeRollback() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();
        Files.write(queueRoot.resolve("plan-a").resolve("manifest.json"),
                "{torn".getBytes(StandardCharsets.UTF_8));

        rebuildOrchestrator().runPreLoadPhase();

        // manifest 仍撕裂,QueuePlan.load 不可用——终态直读 state.yml 断言
        assertEquals(PlanState.ROLLED_BACK.name(),
                PlanState.fromWire((String) readStateDoc("plan-a").get("state")).name());
        assertEquals("yml 恢复为升级前", "1.0.0", readYmlEntry(COORD).get("version"));
        assertEquals(InstallationLedgerStore.PlanResult.ROLLED_BACK,
                ledgerStore.read("plan-a").get().getResult());
    }

    // ==================== T2 负向:乱序必被抓 ====================

    /** state 声称已提交但 yml 仍旧值(账实冲突):必进保守回滚,不猜续推 */
    @Test
    public void committedStateWithStaleYml_thrownToConservativeRollback() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();
        // 回拨:state 声称已提交(DB_UPGRADING 续推窗),yml 被篡改回旧值(模拟外力/撕裂态)
        rewriteState("plan-a", PlanState.DB_UPGRADING);
        storeEntry(COORD).put("version", "1.0.0");
        syncYmlFile();

        rebuildOrchestrator().runPreLoadPhase();

        assertEquals("账实冲突必须保守回滚而非续推", PlanState.ROLLED_BACK, loadPlan("plan-a").getState());
        assertEquals("yml 恢复为快照值", "1.0.0", readYmlEntry(COORD).get("version"));
    }

    // ==================== B2 备份钩子失败=窗口中止(零变更段) ====================

    /** BackupHook 参与者 backup 抛出:B2 中止→FAILED(零变更段,无回滚动作);账本 FAILED;程序面零动 */
    @Test
    public void backupHookFailure_abortsWindow_planFailed_zeroProgramFaceChange() throws IOException {
        IntegrationBase hookParticipant = mock(IntegrationBase.class,
                Mockito.withSettings().extraInterfaces(BackupHook.class));
        Mockito.doThrow(new IllegalStateException("钩子备份失败")).when((BackupHook) hookParticipant).backup();
        when(registryMock.getAllCoordinates()).thenReturn(new LinkedHashSet<>(Collections.singletonList(COORD)));
        when(registryMock.getIntegration(COORD)).thenReturn(hookParticipant);

        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());

        rebuildOrchestrator().runPreLoadPhase();

        assertEquals("backup 失败=窗口中止,零变更段直 FAILED", PlanState.FAILED, loadPlan("plan-a").getState());
        assertTrue("失败原因应含 B2 备份语义: " + loadPlan("plan-a").getError(),
                loadPlan("plan-a").getError().contains("B2 备份失败"));
        assertEquals("首败停队:余队 PENDING 冻结", PlanState.PENDING, loadPlan("plan-b").getState());
        assertEquals("账本 backup 步 FAILED 且记参与者",
                InstallationLedgerStore.StepState.FAILED,
                stepOfLedger("plan-a", "backup:" + COORD).getState());
        assertEquals("台账 FAILED(真终态,零变更段无回滚义务)",
                InstallationLedgerStore.PlanResult.FAILED, ledgerStore.read("plan-a").get().getResult());
        assertEquals("程序面零动:yml 仍旧值", "1.0.0", readYmlEntry(COORD).get("version"));
        verify(backupService, never()).restoreProgramFace(anyString());
        Mockito.verify((BackupHook) hookParticipant, never()).restore();
    }

    // ==================== T6 LOADING_FAILED 语义(D24) ====================

    /** 目标坐标 registry 空(无 db 块):LOADING_FAILED+attempts=1+零回滚调用;台账钉 RUNNING */
    @Test
    public void targetNotLoaded_loadingFailed_zeroRollback_ledgerStaysRunning() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());

        rebuildOrchestrator().runPreLoadPhase();
        rebuildOrchestrator().runPostLoadPhase();

        assertEquals(PlanState.LOADING_FAILED, loadPlan("plan-a").getState());
        assertEquals("attempts=1(重试可观察)", 1, loadPlan("plan-a").getAttempts());
        assertTrue("失败原因应指认坐标+人读通道", loadPlan("plan-a").getError().contains(COORD));
        verify(backupService, never()).restoreProgramFace(anyString());
        verify(backupService, never()).restoreBackups(anyString());
        // 接缝钉死:LOADING_FAILED 非真终态,台账 RUNNING+recordStep,禁 finish
        assertEquals("台账必须保持 RUNNING(finish-once+保留期双陷阱)",
                InstallationLedgerStore.PlanResult.RUNNING,
                ledgerStore.read("plan-a").get().getResult());
    }

    /** LOADING_FAILED 重建实例→回 LOADING 自动重试(D24);再败 attempts 累加 */
    @Test
    public void loadingFailed_retryOnNextBoot_attemptsAccumulate() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();
        rebuildOrchestrator().runPostLoadPhase();
        assertEquals(1, loadPlan("plan-a").getAttempts());

        rebuildOrchestrator().runPreLoadPhase();   // 下个 boot:B0 分流回 LOADING

        assertEquals("重试 boot 应回到 LOADING", PlanState.LOADING, loadPlan("plan-a").getState());
        rebuildOrchestrator().runPostLoadPhase();
        assertEquals("再败 attempts=2", 2, loadPlan("plan-a").getAttempts());
        assertEquals(PlanState.LOADING_FAILED, loadPlan("plan-a").getState());
    }

    // ==================== T7/T7b 人工入口(异步受理语义,修订轮 6) ====================

    /** manualRollbackAll 受理:回执 ACCEPTED 即返;终态轮询判达;余队由整队语义作废 */
    @Test
    public void manualRollbackAll_acceptsAsync_restCancelledByWholeQueueSemantics() throws Exception {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();          // plan-a 推到 LOADING(registry 空)
        assertEquals(PlanState.LOADING, loadPlan("plan-a").getState());

        UpgradeOrchestrator.RollbackReceipt receipt = rebuildOrchestrator().manualRollbackAll();

        assertEquals("受理回执=ACCEPTED(执行转后台,不阻塞受理线程)",
                UpgradeOrchestrator.ReceiptState.ACCEPTED, receipt.getState());
        assertEquals("回执携带 planId", "plan-a", receipt.getPlanId());
        awaitPlanState("plan-a", PlanState.ROLLED_BACK, "受理后终态轮询");
        awaitPlanState("plan-b", PlanState.CANCELLED, "整队语义余队作废");
        assertEquals("yml 回到升级前", "1.0.0", readYmlEntry(COORD).get("version"));
        assertEquals(InstallationLedgerStore.PlanResult.ROLLED_BACK,
                ledgerStore.read("plan-a").get().getResult());
    }

    /** manualRollbackPlan 受理:仅目标 plan 回滚,余队保持 PENDING(与 All 分工锁);REJECTED 显式拒绝 */
    @Test
    public void manualRollbackPlan_acceptsAsync_singlePlanOnly_restUntouched() throws Exception {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();

        UpgradeOrchestrator.RollbackReceipt receipt = rebuildOrchestrator().manualRollbackPlan("plan-a");

        assertEquals(UpgradeOrchestrator.ReceiptState.ACCEPTED, receipt.getState());
        awaitPlanState("plan-a", PlanState.ROLLED_BACK, "受理后终态轮询");
        assertEquals("单 plan 回退不波及余队(负向锁)", PlanState.PENDING, loadPlan("plan-b").getState());

        assertEquals("PENDING 段 plan=零已提交变更,显式拒绝",
                UpgradeOrchestrator.ReceiptState.REJECTED,
                rebuildOrchestrator().manualRollbackPlan("plan-b").getState());
        assertEquals("被拒 plan 状态不变", PlanState.PENDING, loadPlan("plan-b").getState());
    }

    /** 对称拒绝:ROLLING_BACK 态对 Plan/All 双入口均 IllegalArgumentException(修订轮 6) */
    @Test
    public void rollingBackState_symmetricRejectionOnBothEntries() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rewriteState("plan-a", PlanState.ROLLING_BACK);

        try {
            rebuildOrchestrator().manualRollbackPlan("plan-a");
            fail("Plan 入口对 ROLLING_BACK 应 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 显形即断言目标
        }
        try {
            rebuildOrchestrator().manualRollbackAll();
            fail("All 入口对 ROLLING_BACK 应对称拒绝");
        } catch (IllegalArgumentException expected) {
            // 显形即断言目标
        }
    }

    /** 双执行体互斥红测:受理/执行交错不保证第二次仍 ACCEPTED，但恢复面必须恰执行一次 */
    @Test
    public void concurrentAcceptance_rollbackFaceExecutedExactlyOnce() throws Exception {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        UpgradeOrchestrator orchestrator = rebuildOrchestrator();
        orchestrator.runPreLoadPhase();                   // → LOADING(registry 空)
        // 同一实例(生产=单实例;跨实例锁无共享面,双受理互斥以单实例为断言模型)

        assertEquals(UpgradeOrchestrator.ReceiptState.ACCEPTED,
                orchestrator.manualRollbackPlan("plan-a").getState());
        try {
            UpgradeOrchestrator.ReceiptState second =
                    orchestrator.manualRollbackPlan("plan-a").getState();
            assertEquals("第二受理若赶在后台执行前，应为 ACCEPTED",
                    UpgradeOrchestrator.ReceiptState.ACCEPTED, second);
        } catch (IllegalArgumentException expected) {
            // 异步受理后的合法交错：后台线程可先置 ROLLING_BACK，甚至已完成终态。
            // 除这两种显式拒绝外，任何其它异常都表示并发语义漂移，必须红。
            assertTrue("第二受理只允许状态机显式拒绝，实际=" + expected.getMessage(),
                    expected.getMessage().contains("回滚进行中,拒绝并发回滚")
                            || expected.getMessage().contains("终态 plan 不可回滚"));
        }

        awaitPlanState("plan-a", PlanState.ROLLED_BACK, "受理/执行交错收敛终态");
        verify(backupService, times(1)).restoreProgramFace("plan-a");
        assertEquals(InstallationLedgerStore.PlanResult.ROLLED_BACK,
                ledgerStore.read("plan-a").get().getResult());
    }

    /** 判定窗/回滚执行体互斥:同一实例受理后立即判定,两序终态收敛一致(ROLLED_BACK)且恢复单次 */
    @Test
    public void judgmentAndAcceptedRollback_serializedByStateLock_convergeRolledBack() throws Exception {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        UpgradeOrchestrator orchestrator = rebuildOrchestrator();
        orchestrator.runPreLoadPhase();                   // → LOADING(registry 空)

        assertEquals(UpgradeOrchestrator.ReceiptState.ACCEPTED,
                orchestrator.manualRollbackPlan("plan-a").getState());
        orchestrator.runPostLoadPhase();                  // 与后台回滚抢判定窗(单锁互斥,序不确定)

        awaitPlanState("plan-a", PlanState.ROLLED_BACK, "两序终态收敛");
        verify(backupService, times(1)).restoreProgramFace("plan-a");
        assertEquals("回滚账实一致", InstallationLedgerStore.PlanResult.ROLLED_BACK,
                ledgerStore.read("plan-a").get().getResult());
    }

    /** 受理零变更整队:VOIDED 回执(纯簿记受理线程同步完成),全队列 CANCELLED 留台账 */
    @Test
    public void manualRollbackAll_zeroChangeHead_voidReceipt_queueVoidedSynchronously()
            throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());

        UpgradeOrchestrator.RollbackReceipt receipt = rebuildOrchestrator().manualRollbackAll();

        assertEquals("零已提交变更整队=VOIDED(无可恢复面,停队语义已达成)",
                UpgradeOrchestrator.ReceiptState.VOIDED, receipt.getState());
        assertEquals("簿记受理线程同步完成(无需轮询)", PlanState.CANCELLED, loadPlan("plan-a").getState());
        assertEquals(PlanState.CANCELLED, loadPlan("plan-b").getState());
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-a").get().getResult());
    }

    /** 损坏计划受理:保守处置转后台,回执 ACCEPTED,终态轮询可达(撕裂+快照在→ROLLED_BACK) */
    @Test
    public void corruptPlanAcceptance_conservativeHandlingInBackground() throws Exception {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();          // 真实快照成立
        Files.write(queueRoot.resolve("plan-a").resolve("state.yml"),
                "state: [torn\n".getBytes(StandardCharsets.UTF_8));

        UpgradeOrchestrator.RollbackReceipt receipt = rebuildOrchestrator().manualRollbackPlan("plan-a");

        assertEquals(UpgradeOrchestrator.ReceiptState.ACCEPTED, receipt.getState());
        awaitPlanState("plan-a", PlanState.ROLLED_BACK, "保守处置后台完成轮询");
        assertEquals("yml 回到升级前", "1.0.0", readYmlEntry(COORD).get("version"));
    }

    /** manualRollbackPlan:未知/终态 plan=IllegalArgumentException(与无台账语义同族) */
    @Test
    public void manualRollbackPlan_unknownAndTerminal_rejectedAsIllegalArgument() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();

        try {
            rebuildOrchestrator().manualRollbackPlan("no-such-plan");
            fail("未知 plan 应 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 显形即断言目标
        }
        loadedCoordinate(COORD);
        rebuildOrchestrator().runPostLoadPhase();   // → COMPLETE(终态)
        try {
            rebuildOrchestrator().manualRollbackPlan("plan-a");
            fail("终态 plan 应 IllegalArgumentException");
        } catch (IllegalArgumentException expected) {
            // 显形即断言目标
        }
    }

    // ==================== 平台计划 LOADING 人工回退门(账实一致) ====================

    /**
     * 平台计划切换在途(发起段已置标记)人工回退=显式拒绝:平台计划的回退执行体只有
     * supervisor(新核启动失败自动翻回 previous),「快照还原」式人工回退触不到换核面
     * ——受理会把计划记成回退终态而排定的重启照常执行,账实分裂。拒绝不改状态、
     * 不起后台回退、台账不动;整队回退同门拒绝并点名队首;拒绝后判定窗照常收敛。
     */
    @Test
    public void platformPlan_loading_manualRollbackRejected_accountStaysWithPlannedSwitch()
            throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
            enqueuePlan("plan-next", "2026-10-01T08:31:00Z", validUpgradeItem());
            UpgradeOrchestrator orchestrator = rebuildOrchestrator();
            orchestrator.runPreLoadPhase();
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());
            orchestrator.markSwitchInFlight("plan-core");   // 发起段置位(与 switchToCore 同一生产入口)

            UpgradeOrchestrator.RollbackReceipt receipt = orchestrator.manualRollbackPlan("plan-core");

            assertEquals("平台切换在途 → 单 plan 回退显式拒绝",
                    UpgradeOrchestrator.ReceiptState.REJECTED, receipt.getState());
            assertEquals("拒绝原因随回执透出(队列页可见)",
                    "平台切换已发起，无法人工回退；新核启动失败时系统会自动回退到升级前版本",
                    receipt.getReason());
            assertEquals("拒绝不改计划状态(切换窗语义原样)", PlanState.LOADING,
                    loadPlan("plan-core").getState());
            verify(backupService, never()).restoreProgramFace(anyString());
            verify(backupService, never()).restoreBackups(anyString());
            assertEquals("台账不建回退账(保持 RUNNING)", InstallationLedgerStore.PlanResult.RUNNING,
                    ledgerStore.read("plan-core").get().getResult());

            UpgradeOrchestrator.RollbackReceipt allReceipt = orchestrator.manualRollbackAll();
            assertEquals("队首平台切换在途 → 整队回退显式拒绝",
                    UpgradeOrchestrator.ReceiptState.REJECTED, allReceipt.getState());
            assertEquals("整队拒绝点名队首", "plan-core", allReceipt.getPlanId());
            assertEquals("整队拒绝不波及队首", PlanState.LOADING, loadPlan("plan-core").getState());
            assertEquals("整队拒绝不波及余队", PlanState.PENDING, loadPlan("plan-next").getState());

            CoreVersionsTestAccess.injectSource(() -> "5.0.0");
            rebuildOrchestrator().runPostLoadPhase();
            assertEquals("拒绝后判定窗照常收敛 COMPLETE(升级链未受拒绝影响)", PlanState.COMPLETE,
                    loadPlan("plan-core").getState());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /**
     * 平台计划切换发起前的零已提交变更段维持既有拒绝语义:单 plan 入口 REJECTED
     * (无平台专属文案)、整队入口 VOIDED(纯簿记作废),与集成计划同门。
     */
    @Test
    public void platformPlan_preSwitchStates_keepExistingRejectionSemantics() throws Exception {
        enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
        enqueuePlan("plan-next", "2026-10-01T08:31:00Z", platformItem(ACTUAL_CORE, "5.1.0", 1));

        assertEquals("PENDING 平台计划单 plan 回退=既有零已提交变更拒绝",
                UpgradeOrchestrator.ReceiptState.REJECTED,
                rebuildOrchestrator().manualRollbackPlan("plan-core").getState());
        assertEquals(PlanState.PENDING, loadPlan("plan-core").getState());

        UpgradeOrchestrator.RollbackReceipt allReceipt = rebuildOrchestrator().manualRollbackAll();
        assertEquals("PENDING 队首整队回退=既有 VOIDED 语义",
                UpgradeOrchestrator.ReceiptState.VOIDED, allReceipt.getState());
        assertEquals(PlanState.CANCELLED, loadPlan("plan-core").getState());
        assertEquals(PlanState.CANCELLED, loadPlan("plan-next").getState());
    }

    /**
     * 平台计划悬挂形态(队列链把 PENDING 推成 LOADING,切换从未发起):人工回退=作废放行
     * ——计划 CANCELLED 留台账(state.yml error 同步),不触恢复面,下一轮 boot 队列推进
     * 到后继计划(修前一律拒绝,悬挂计划永冻队列)。
     */
    @Test
    public void platformPlan_hangingLoading_manualRollbackVoidsAndUnblocksQueue() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
            enqueuePlan("plan-next", "2026-10-01T08:31:00Z", validUpgradeItem());
            rebuildOrchestrator().runPreLoadPhase();   // 队列链推 plan-core 到 LOADING(无 SWITCH)
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());

            UpgradeOrchestrator.RollbackReceipt receipt =
                    rebuildOrchestrator().manualRollbackPlan("plan-core");

            assertEquals("悬挂平台计划人工回退=作废受理",
                    UpgradeOrchestrator.ReceiptState.VOIDED, receipt.getState());
            assertEquals("作废原因随回执透出",
                    "切换未实际发生（系统仍在升级前版本），计划已作废；可重新发起平台升级",
                    receipt.getReason());
            assertEquals("计划置作废终态", PlanState.CANCELLED, loadPlan("plan-core").getState());
            assertTrue("作废原因进 state.yml", loadPlan("plan-core").getError().contains("切换未实际发生"));
            assertEquals("台账同步作废终态", InstallationLedgerStore.PlanResult.CANCELLED,
                    ledgerStore.read("plan-core").get().getResult());
            verify(backupService, never()).restoreProgramFace(anyString());
            verify(backupService, never()).restoreBackups(anyString());

            rebuildOrchestrator().runPreLoadPhase();   // 下一轮 boot:良性终态出清,推进后继计划
            assertEquals("作废放行:后继计划获得推进", PlanState.LOADING,
                    loadPlan("plan-next").getState());
            assertEquals("已作废计划保持终态不复活", PlanState.CANCELLED,
                    loadPlan("plan-core").getState());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 整队回退遇悬挂平台计划队首:同门作废——队首与余队全部 CANCELLED 留台账,回执 VOIDED 带原因。 */
    @Test
    public void platformPlan_hangingLoading_rollbackAllVoidsWholeQueue() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
            enqueuePlan("plan-next", "2026-10-01T08:31:00Z", validUpgradeItem());
            rebuildOrchestrator().runPreLoadPhase();   // plan-core → LOADING(无 SWITCH,悬挂)

            UpgradeOrchestrator.RollbackReceipt receipt = rebuildOrchestrator().manualRollbackAll();

            assertEquals("队首悬挂平台计划 → 整队作废受理",
                    UpgradeOrchestrator.ReceiptState.VOIDED, receipt.getState());
            assertEquals("回执点名队首", "plan-core", receipt.getPlanId());
            assertEquals("切换未实际发生（系统仍在升级前版本），计划已作废；可重新发起平台升级",
                    receipt.getReason());
            assertEquals(PlanState.CANCELLED, loadPlan("plan-core").getState());
            assertEquals("余队随整队作废(与零已提交变更队首语义一致)", PlanState.CANCELLED,
                    loadPlan("plan-next").getState());
            assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                    ledgerStore.read("plan-core").get().getResult());
            assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                    ledgerStore.read("plan-next").get().getResult());
            verify(backupService, never()).restoreProgramFace(anyString());
            verify(backupService, never()).restoreBackups(anyString());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /**
     * 新核形态(运行版本==目标版本,启动判定窗尚未收口):作废请求被拒——收口归判定窗,
     * 人工不抢;随后判定窗照常 COMPLETE+台账 SUCCESS,不存在把成功升级记成 CANCELLED 的
     * 「系统仍在升级前版本」错账(复核 Q2)。
     */
    @Test
    public void platformPlan_targetVersionRunning_voidRejected_judgmentCompletes() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
            rebuildOrchestrator().runPreLoadPhase();
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());
            CoreVersionsTestAccess.injectSource(() -> "5.0.0");   // 新核已接管,判定窗未开

            UpgradeOrchestrator.RollbackReceipt receipt =
                    rebuildOrchestrator().manualRollbackPlan("plan-core");

            assertEquals("运行版本已达目标 → 作废被拒(判定窗收口)",
                    UpgradeOrchestrator.ReceiptState.REJECTED, receipt.getState());
            assertEquals("系统已运行目标版本，计划由启动判定收口，不可作废",
                    receipt.getReason());
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());
            assertFalse(ledgerStore.read("plan-core").get().isTerminal());

            rebuildOrchestrator().runPostLoadPhase();
            assertEquals("判定窗照常收口 COMPLETE", PlanState.COMPLETE,
                    loadPlan("plan-core").getState());
            assertEquals("台账 SUCCESS(升级成功不被错记作废)",
                    InstallationLedgerStore.PlanResult.SUCCESS,
                    ledgerStore.read("plan-core").get().getResult());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 整队入口同门:运行版本==目标 → 整队作废被拒(点名队首),判定窗照常收口。 */
    @Test
    public void platformPlan_targetVersionRunning_rollbackAllRejected_judgmentCompletes()
            throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
            enqueuePlan("plan-next", "2026-10-01T08:31:00Z", validUpgradeItem());
            rebuildOrchestrator().runPreLoadPhase();
            CoreVersionsTestAccess.injectSource(() -> "5.0.0");

            UpgradeOrchestrator.RollbackReceipt receipt = rebuildOrchestrator().manualRollbackAll();

            assertEquals("运行版本已达目标 → 整队作废被拒",
                    UpgradeOrchestrator.ReceiptState.REJECTED, receipt.getState());
            assertEquals("回执点名队首", "plan-core", receipt.getPlanId());
            assertEquals("队首 plan-core 系统已运行目标版本，计划由启动判定收口，不可作废",
                    receipt.getReason());
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());
            assertEquals("余队不受波及", PlanState.PENDING, loadPlan("plan-next").getState());

            rebuildOrchestrator().runPostLoadPhase();
            assertEquals(PlanState.COMPLETE, loadPlan("plan-core").getState());
            assertEquals(InstallationLedgerStore.PlanResult.SUCCESS,
                    ledgerStore.read("plan-core").get().getResult());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /**
     * 陈旧实例防翻账(复核 Q6):作废请求先锁外装载(LOADING),判定窗随后写 COMPLETE+SUCCESS,
     * 请求再进锁——以锁内重装的事实判定,COMPLETE 不被翻成 CANCELLED(终态按既有 IAE 语义)。
     * 确定性:作废线程停在锁入口(状态 BLOCKED=已过锁外装载)后,主线程才跑判定窗。
     */
    @Test
    public void platformPlan_voidReloadsUnderLock_notFlippingCompletedPlan() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
            UpgradeOrchestrator orchestrator = rebuildOrchestrator();
            rewriteState("plan-core", PlanState.LOADING);
            rebuildOrchestrator().runPreLoadPhase();   // B0 拾取建账+悬挂续推(不涉切换,判定窗有账可收)
            FutureTask<UpgradeOrchestrator.RollbackReceipt> voidCall =
                    new FutureTask<>(() -> orchestrator.manualRollbackPlan("plan-core"));
            Thread voidThread = new Thread(voidCall, "manual-rollback-q6");

            synchronized (stateLockOf(orchestrator)) {
                voidThread.start();
                awaitThreadBlocked(voidThread);   // 已过锁外装载,停在锁入口
                CoreVersionsTestAccess.injectSource(() -> "5.0.0");
                rebuildOrchestrator().runPostLoadPhase();   // 判定窗收口(另一实例,零锁争用)
            }
            try {
                voidCall.get(5, TimeUnit.SECONDS);
                fail("重装后计划已终态:按既有终态 IAE 语义拒绝");
            } catch (ExecutionException expected) {
                assertTrue("终态拒绝语义: " + expected.getCause(),
                        expected.getCause() instanceof IllegalArgumentException
                                && expected.getCause().getMessage().contains("终态"));
            }

            assertEquals("COMPLETE 不被作废请求翻掉", PlanState.COMPLETE,
                    loadPlan("plan-core").getState());
            assertEquals("台账保持 SUCCESS",
                    InstallationLedgerStore.PlanResult.SUCCESS,
                    ledgerStore.read("plan-core").get().getResult());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /**
     * 执行体重验同口径:受理后执行前系统已达目标版本(判定窗未收口)→ 执行体不作废,
     * 留给判定窗收口 COMPLETE(与悬挂作废分流共用同一谓词)。
     */
    @Test
    public void executorRecheck_skipsVoidWhenTargetVersionRunning() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
            UpgradeOrchestrator orchestrator = rebuildOrchestrator();
            rewriteState("plan-core", PlanState.PROGRAM_UPGRADING);

            Thread worker;
            synchronized (stateLockOf(orchestrator)) {
                assertEquals(UpgradeOrchestrator.ReceiptState.ACCEPTED,
                        orchestrator.manualRollbackPlan("plan-core").getState());
                rewriteState("plan-core", PlanState.LOADING);
                CoreVersionsTestAccess.injectSource(() -> "5.0.0");
                worker = rollbackThreadOf("upgrade-rollback-plan-core");
            }
            worker.join(TimeUnit.SECONDS.toMillis(5));
            assertFalse("回退线程应在 5s 内走完重验", worker.isAlive());

            assertEquals("目标版本运行中 → 执行体不作废,留判定窗收口", PlanState.LOADING,
                    loadPlan("plan-core").getState());
            verify(backupService, never()).restoreProgramFace(anyString());

            rebuildOrchestrator().runPostLoadPhase();
            assertEquals(PlanState.COMPLETE, loadPlan("plan-core").getState());
            assertEquals(InstallationLedgerStore.PlanResult.SUCCESS,
                    ledgerStore.read("plan-core").get().getResult());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /**
     * 执行体重验同门(受理/执行交错窗):受理时计划还在提交段可回退态(PROGRAM_UPGRADING),
     * 回退线程被单锁挡在重验之前,主线程锁内把计划推到 LOADING(无在途标记=悬挂),放行后
     * 执行体按悬挂收口——作废放行,不跑「快照还原」式回滚。
     */
    @Test
    public void executorRecheck_voidsHangingLoadingPlatformPlanOnAcceptanceExecutionInterleave()
            throws Exception {
        enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
        UpgradeOrchestrator orchestrator = rebuildOrchestrator();
        rewriteState("plan-core", PlanState.PROGRAM_UPGRADING);

        Thread worker;
        synchronized (stateLockOf(orchestrator)) {
            assertEquals("提交段瞬态受理=既有语义(平台门只分流 LOADING)",
                    UpgradeOrchestrator.ReceiptState.ACCEPTED,
                    orchestrator.manualRollbackPlan("plan-core").getState());
            rewriteState("plan-core", PlanState.LOADING);
            worker = rollbackThreadOf("upgrade-rollback-plan-core");
        }
        worker.join(TimeUnit.SECONDS.toMillis(5));   // join=确定性完成栅栏(重验已走完)
        assertFalse("回退线程应在 5s 内走完重验", worker.isAlive());

        assertEquals("执行体重验按悬挂作废收口", PlanState.CANCELLED, loadPlan("plan-core").getState());
        verify(backupService, never()).restoreProgramFace(anyString());
        verify(backupService, never()).restoreBackups(anyString());
        assertEquals("台账作废终态", InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-core").get().getResult());
    }

    /**
     * 交错窗(发起先到):主线程持单锁模拟发起段关键节(置在途标记),回退受理线程被挡在
     * 标记判定之前,放行后读到标记在 → 拒绝,计划原样(监视器交接保证判定必读置位后的标记)。
     */
    @Test
    public void voidDecision_seesInFlightMarkerSetUnderStateLock() throws Exception {
        enqueuePlan("plan-core", "2026-10-01T08:30:00Z", platformItem(ACTUAL_CORE, "5.0.0", 1));
        UpgradeOrchestrator orchestrator = rebuildOrchestrator();
        rewriteState("plan-core", PlanState.LOADING);
        ArrayBlockingQueue<UpgradeOrchestrator.RollbackReceipt> receipts =
                new ArrayBlockingQueue<>(1);

        synchronized (stateLockOf(orchestrator)) {
            new Thread(() -> receipts.add(orchestrator.manualRollbackPlan("plan-core")),
                    "manual-rollback-test").start();
            orchestrator.markSwitchInFlight("plan-core");   // 发起段先到(同一锁内置位)
        }
        UpgradeOrchestrator.RollbackReceipt receipt = receipts.poll(5, TimeUnit.SECONDS);

        assertNotNull("受理线程应在 5s 内返回回执", receipt);
        assertEquals("发起先到 → 作废被拒", UpgradeOrchestrator.ReceiptState.REJECTED,
                receipt.getState());
        assertEquals("拒绝不改计划状态", PlanState.LOADING, loadPlan("plan-core").getState());
    }

    // ==================== T8 B3 单批原子提交 ====================

    /** 双 item manifest:updateIntegrationsConfig 恰两次(B3 全批一次+B6 清理一次,非逐坐标分写) */
    @Test
    @SuppressWarnings({"unchecked", "rawtypes"})
    public void twoItemManifest_singleBatchCommit() throws IOException {
        JSONObject itemA = validUpgradeItem();
        JSONObject itemB = baseItem("com.ecat", "lib", "1.5.0", "2.5.0");
        JSONObject fileB = fixtureFileJson("lib", "2.5.0", fixtureJar("lib", "2.5.0", "*"));
        itemB.put("files", new ArrayList<>(Arrays.asList(fileB)));
        putEntry("com.ecat:lib", "1.5.0", true);
        syncYmlFile();
        enqueuePlan("plan-ab", "2026-10-01T08:30:00Z", itemA, itemB);
        loadedCoordinate(COORD);
        loadedCoordinate("com.ecat:lib");

        rebuildOrchestrator().runPreLoadPhase();
        rebuildOrchestrator().runPostLoadPhase();

        assertEquals(PlanState.COMPLETE, loadPlan("plan-ab").getState());
        ArgumentCaptor<Map> captor = ArgumentCaptor.forClass(Map.class);
        verify(managerMock, times(2)).updateIntegrationsConfig(captor.capture());
        Map<?, ?> commitDoc = captor.getAllValues().get(0);
        Map<String, Map<String, Object>> commitItgs =
                (Map<String, Map<String, Object>>) commitDoc.get("integrations");
        assertEquals("B3 单批:B3 提交调用内两坐标齐改",
                "2.0.0", commitItgs.get(COORD).get("version"));
        assertEquals("B3 单批:第二坐标同批翻转",
                "2.5.0", commitItgs.get("com.ecat:lib").get("version"));
    }

    // ==================== F1 读侧零验通道 / F3 PREREQ_FAILED 生命周期(修订轮 7) ====================

    /** 门①降级零验形态(files=[]):跳过 jar 复验直入装载链——B1 不再恒拒,红锁零复验可达 */
    @Test
    public void degradedZeroVerifyForm_b1Passes_reachesLoadingChain() throws IOException {
        JSONObject item = baseItem("com.ecat", "app", "1.0.0", "2.0.0");   // files=[] 门①降级形态
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", item);

        rebuildOrchestrator().runPreLoadPhase();

        assertEquals("零验形态应过 B1 直入装载链(而非 PREREQ_FAILED 恒拒)",
                PlanState.LOADING, loadPlan("plan-a").getState());
    }

    /** 零验 ≠ 零版本门:files=[] 但 requires_core 缺失仍按 fail-closed 显形拒绝(B1 败=整队作废) */
    @Test
    public void zeroVerifyForm_stillEnforcesRequiresCoreGate() throws IOException {
        JSONObject item = baseItem("com.ecat", "app", "1.0.0", "2.0.0");
        item.put("requires_core", null);
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", item);

        rebuildOrchestrator().runPreLoadPhase();

        assertEquals("requires_core 复验不属 jar 复验面,缺失仍拒(B1 败=整队作废)",
                PlanState.CANCELLED, loadPlan("plan-a").getState());
        assertTrue(loadPlan("plan-a").getError().contains("requires_core"));
    }

    /**
     * B1 复验败=记错+整队作废+原因可见:前提失败说明环境相对入队时已变,整队作废让用户
     * 重新发起,不冻队列——队首良性终态(非 FAILED 不停队),次 boot 全队终态零处理,
     * 新入队计划被正常消费(解堵证据)。
     */
    @Test
    public void headB1Failure_voidsQueueWithReasons_nextBootUnblocked() throws IOException {
        JSONObject item = baseItem("com.ecat", "app", "1.0.0", "2.0.0");
        JSONObject file = fixtureFileJson("app", "2.0.0", "deadbeef");   // 故意错 sha256=B1 必败
        item.put("files", new ArrayList<>(Arrays.asList(file)));
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", item);
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());
        enqueuePlan("plan-c", "2026-10-01T08:32:00Z", validUpgradeItem());

        orchestrator.runPreLoadPhase();                   // boot1:队首 B1 败→整队作废

        assertEquals("队首=良性终态 CANCELLED(非 FAILED,不停队挡新计划)",
                PlanState.CANCELLED, loadPlan("plan-a").getState());
        assertTrue("队首 error 含 B1 原文: " + loadPlan("plan-a").getError(),
                loadPlan("plan-a").getError().contains("sha256"));
        assertTrue("队首 error 标注整队作废",
                loadPlan("plan-a").getError().contains("前提复验失败，整队作废"));
        assertEquals("余队 plan-b 作废", PlanState.CANCELLED, loadPlan("plan-b").getState());
        assertTrue("余队 error 点名队首: " + loadPlan("plan-b").getError(),
                loadPlan("plan-b").getError().contains("队首 plan-a 前提复验失败，整队作废"));
        assertEquals(PlanState.CANCELLED, loadPlan("plan-c").getState());
        assertTrue(loadPlan("plan-c").getError().contains("队首 plan-a 前提复验失败，整队作废"));
        // 台账三笔:CANCELLED 终态 + cancel 步带原因(升级页面结果详情的权威载体)
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-a").get().getResult());
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-b").get().getResult());
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-c").get().getResult());
        assertTrue("队首台账 cancel 步带 B1 原文",
                stepOfLedger("plan-a", "cancel").getError().contains("sha256"));
        assertTrue("余队台账 cancel 步点名队首",
                stepOfLedger("plan-b", "cancel").getError().contains("队首 plan-a 前提复验失败"));

        rebuildOrchestrator().runPreLoadPhase();          // boot2:全队已终态=零处理
        assertEquals("次 boot 不翻已定终态", PlanState.CANCELLED, loadPlan("plan-a").getState());
        assertEquals(PlanState.CANCELLED, loadPlan("plan-b").getState());
        assertEquals(PlanState.CANCELLED, loadPlan("plan-c").getState());

        enqueuePlan("plan-d", "2026-10-01T08:40:00Z", validUpgradeItem());   // 用户重新发起
        rebuildOrchestrator().runPreLoadPhase();          // boot3:新计划被正常消费
        assertEquals("新计划不被作废队首挡住(解堵证据)", PlanState.LOADING, loadPlan("plan-d").getState());
    }

    /** 态 3 残留(旧版驻留/崩溃窗瞬态):次 boot 队首重验仍坏 → 整队作废,原因可见(不再跨 boot 冻结) */
    @Test
    public void prereqFailedResidue_rereverifyStillBroken_voidsWholeQueue() throws Exception {
        JSONObject broken = baseItem("com.ecat", "app", "1.0.0", "2.0.0");
        JSONObject badFile = fixtureFileJson("app", "2.0.0", "deadbeef");
        broken.put("files", new ArrayList<>(Arrays.asList(badFile)));
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", broken);
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());
        rewriteState("plan-a", PlanState.PREREQ_FAILED);   // 旧版驻留形态(新代码不再产生)

        rebuildOrchestrator().runPreLoadPhase();

        assertEquals("残留态重验仍坏=整队作废", PlanState.CANCELLED, loadPlan("plan-a").getState());
        assertEquals(PlanState.CANCELLED, loadPlan("plan-b").getState());
        assertTrue("作废原因含前提复验失败: " + loadPlan("plan-a").getError(),
                loadPlan("plan-a").getError().contains("前提复验失败"));
        assertEquals(InstallationLedgerStore.PlanResult.CANCELLED,
                ledgerStore.read("plan-a").get().getResult());
    }

    /** 态 3 残留且环境已修复(写侧重铸 manifest):次 boot 重验过→续推,余队随队首推进(重验过不作废) */
    @Test
    public void prereqFailedResidue_envFixed_rereverifyPasses_continuesAndUnfreezes() throws Exception {
        JSONObject broken = baseItem("com.ecat", "app", "1.0.0", "2.0.0");
        JSONObject badFile = fixtureFileJson("app", "2.0.0", "deadbeef");
        broken.put("files", new ArrayList<>(Arrays.asList(badFile)));
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", broken);
        enqueuePlan("plan-b", "2026-10-01T08:31:00Z", validUpgradeItem());
        rewriteState("plan-a", PlanState.PREREQ_FAILED);   // 旧版驻留形态
        // 环境修复=写侧重铸 manifest(正确 sha256)
        JSONObject fixed = baseItem("com.ecat", "app", "1.0.0", "2.0.0");
        JSONObject goodFile = fixtureFileJson("app", "2.0.0", fixtureJar("app", "2.0.0", "*"));
        fixed.put("files", new ArrayList<>(Arrays.asList(goodFile)));
        Files.write(queueRoot.resolve("plan-a").resolve("manifest.json"),
                new JSONObject(new LinkedHashMap<String, Object>() {{
                    put("schemaVersion", 1);
                    put("planId", "plan-a");
                    put("type", "UPGRADE");
                    put("createdAt", "2026-10-01T08:30:00Z");
                    put("items", new ArrayList<>(Arrays.asList(fixed)));
                }}).toJSONString().getBytes(StandardCharsets.UTF_8));

        UpgradeOrchestrator boot1 = rebuildOrchestrator();
        boot1.runPreLoadPhase();                          // 重验过→续推
        assertEquals("环境修复后重验过续推(不作废)", PlanState.LOADING, loadPlan("plan-a").getState());
        loadedCoordinate(COORD);
        boot1.runPostLoadPhase();
        assertEquals(PlanState.COMPLETE, loadPlan("plan-a").getState());

        rebuildOrchestrator().runPreLoadPhase();          // 队首完成后余队获得推进
        assertEquals("队首完成后余队获得推进", PlanState.LOADING, loadPlan("plan-b").getState());
    }

    // ==================== B6 COMPLETE 终盘对账 ====================

    /** 全链成功:registry 全在→COMPLETE;台账 SUCCESS;pendingVersion/oldVersion 一次写清 */
    @Test
    public void fullChainComplete_ledgerSuccess_pendingFieldsCleared() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();
        assertEquals("preload 后 yml 已翻转+state=LOADING",
                PlanState.LOADING, loadPlan("plan-a").getState());
        assertEquals("B3 已提交新版本", "2.0.0", readYmlEntry(COORD).get("version"));
        assertEquals("pendingVersion 翻转形态与既有升级入口一致",
                "2.0.0", readYmlEntry(COORD).get("pendingVersion"));
        loadedCoordinate(COORD);

        rebuildOrchestrator().runPostLoadPhase();

        assertEquals(PlanState.COMPLETE, loadPlan("plan-a").getState());
        assertNull("pendingVersion 随成功清除", readYmlEntry(COORD).get("pendingVersion"));
        assertNull("oldVersion 随成功清除", readYmlEntry(COORD).get("oldVersion"));
        assertEquals(InstallationLedgerStore.PlanResult.SUCCESS,
                ledgerStore.read("plan-a").get().getResult());
    }

    /** enabled=false 目标坐标豁免加载要求(升级文件已提交、集成保持停用=合法终态) */
    @Test
    public void disabledTarget_exemptFromLoadRequirement_completes() throws IOException {
        enqueuePlan("plan-a", "2026-10-01T08:30:00Z", validUpgradeItem());
        rebuildOrchestrator().runPreLoadPhase();
        // 提交后把该坐标置停用(合法运维形态),registry 不注入
        putEntry(COORD, "2.0.0", false);
        syncYmlFile();

        rebuildOrchestrator().runPostLoadPhase();

        assertEquals("停用豁免应 COMPLETE 而非 LOADING_FAILED",
                PlanState.COMPLETE, loadPlan("plan-a").getState());
    }

    // ==================== B5 平台判定(CONTEXT 回退告知) ====================

    /** 切换回退告知(CONTEXT lastSwitch=FAILED)对上 LOADING 平台计划 → ROLLED_BACK 终态+告知一次性消费 */
    @Test
    public void platformJudge_failedSwitchContext_voidsAsRolledBackAndConsumesContext() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));
            rebuildOrchestrator().runPreLoadPhase();
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());

            // supervisor 回退后起旧核(即本进程),经 stdin 告知「上次切换失败」
            sidecarControlWriter.write("CONTEXT lastSwitch=FAILED planId=plan-core\n"
                    .getBytes(StandardCharsets.UTF_8));
            sidecarControlWriter.flush();
            await().atMost(2, TimeUnit.SECONDS).until(() -> started.lastContext() != null);

            rebuildOrchestrator().runPostLoadPhase();

            assertEquals("回退告知对上 → 回退终态(系统确已回到旧核)", PlanState.ROLLED_BACK,
                    loadPlan("plan-core").getState());
            assertEquals(InstallationLedgerStore.PlanResult.ROLLED_BACK,
                    ledgerStore.read("plan-core").get().getResult());
            assertTrue("收场原因应写明 supervisor 回退: " + loadPlan("plan-core").getError(),
                    loadPlan("plan-core").getError().contains("supervisor"));
            assertNull("回退告知应被一次性消费", started.lastContext());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 当前版本<目标且无告知 → 保持活动(悬挂 warn),不猜测终态 */
    @Test
    public void platformJudge_belowTargetWithoutContext_staysActive() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));
            rebuildOrchestrator().runPreLoadPhase();
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());

            rebuildOrchestrator().runPostLoadPhase();

            assertEquals("版本未达且无告知 → 悬挂(保持 LOADING,待人工或下次切换)", PlanState.LOADING,
                    loadPlan("plan-core").getState());
            assertFalse("台账保持 RUNNING(非终态)", ledgerStore.read("plan-core").get().isTerminal());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 告知的 planId 对不上 LOADING 计划 → 不误作废;告知仍消费(防陈旧告知被后续计划误认领) */
    @Test
    public void platformJudge_contextForOtherPlan_notMisapplied() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));
            rebuildOrchestrator().runPreLoadPhase();
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());

            sidecarControlWriter.write("CONTEXT lastSwitch=FAILED planId=plan-other\n"
                    .getBytes(StandardCharsets.UTF_8));
            sidecarControlWriter.flush();
            await().atMost(2, TimeUnit.SECONDS).until(() -> started.lastContext() != null);

            rebuildOrchestrator().runPostLoadPhase();

            assertEquals("别人家的回退告知不得作废本计划", PlanState.LOADING,
                    loadPlan("plan-core").getState());
            assertNull("陈旧告知消费掉,防后续计划误认领", started.lastContext());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 新核先标 COMPLETE、事后回退——告知按计划号对上 COMPLETE 平台计划 → 改判 ROLLED_BACK */
    @Test
    public void platformJudge_failedContextAfterComplete_retroClassifyRolledBack() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));
            rebuildOrchestrator().runPreLoadPhase();
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());

            // 新核接管：B5 平台判定先标 COMPLETE（回退发生在判定窗之后）
            CoreVersionsTestAccess.injectSource(() -> "5.0.0");
            rebuildOrchestrator().runPostLoadPhase();
            assertEquals(PlanState.COMPLETE, loadPlan("plan-core").getState());

            // 之后系统回退到旧核，supervisor 补发失败告知（留存计划号对账）
            sidecarControlWriter.write("CONTEXT lastSwitch=FAILED planId=plan-core\n"
                    .getBytes(StandardCharsets.UTF_8));
            sidecarControlWriter.flush();
            await().atMost(2, TimeUnit.SECONDS).until(() -> started.lastContext() != null);

            rebuildOrchestrator().runPostLoadPhase();

            assertEquals("COMPLETE 的平台计划按计划号改判 ROLLED_BACK（台账成功≠系统在新版）",
                    PlanState.ROLLED_BACK, loadPlan("plan-core").getState());
            assertTrue("改判原因应写明 supervisor 回退: " + loadPlan("plan-core").getError(),
                    loadPlan("plan-core").getError().contains("supervisor"));
            // 台账必须跟实况：result 改判 ROLLED_BACK，原 SUCCESS 进审计字段（不是留在 SUCCESS）
            InstallationLedgerStore.Ledger amended = ledgerStore.read("plan-core").get();
            assertEquals("台账 result 必须改判", InstallationLedgerStore.PlanResult.ROLLED_BACK,
                    amended.getResult());
            assertEquals("原 SUCCESS 必须留审计痕迹", InstallationLedgerStore.PlanResult.SUCCESS,
                    amended.getPreviousResult());
            assertTrue("改判原因必须入账: " + amended.getAmendReason(),
                    amended.getAmendReason() != null && amended.getAmendReason().contains("supervisor"));
            assertNull("告知一次性消费", started.lastContext());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 准入幂等只指「不重复置态」，不免检：已 LOADING 的悬挂计划同样要过禁降级/混批/sha/ABI——
     *  LOADING 可悬挂多日，期间核版本与盘面都会变。 */
    @Test
    public void gateRechecksLoadingPlansInsteadOfSkipping() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));
            rebuildOrchestrator().beginPlatformSwitch("plan-core");
            assertEquals(PlanState.LOADING, loadPlan("plan-core").getState());

            // 悬挂期间目标被换成降级包：计划条目与暂存 jar 一并改到 3.9.9（sha 一致、
            // manifest 版本一致——排除其他判据，让拒绝原因只能是禁降级）
            JSONObject downgraded = platformItem(ACTUAL_CORE, "3.9.9", 1);
            rewritePlanManifest("plan-core", downgraded);

            List<String> failures = rebuildOrchestrator().admitPlatformSwitchOrVoid("plan-core");

            assertFalse("LOADING 计划不得免检：降级目标必须被拒", failures.isEmpty());
            assertTrue("拒绝原因应写明禁降级: " + failures, failures.get(0).contains("禁降级"));
            assertEquals("不过门 → 计划作废", PlanState.CANCELLED, loadPlan("plan-core").getState());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 台账受控改判只认 SUCCESS：RUNNING 计划误用改判入口必须显式拒绝（不静默当 finish 用）。 */
    @Test
    public void ledgerAmendRejectsNonSuccessResult() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));
            rebuildOrchestrator().beginPlatformSwitch("plan-core");
            assertTrue("台账在建（RUNNING）", ledgerStore.read("plan-core").isPresent());

            try {
                ledgerStore.amendCompleteToRolledBack("plan-core", "误用改判");
                fail("非 SUCCESS 台账必须拒绝改判");
            } catch (IllegalStateException e) {
                assertTrue(e.getMessage().contains("仅限 SUCCESS"));
            }
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 告知计划号对不上 COMPLETE 计划（未知计划）→ 忽略不抛、状态不变 */
    @Test
    public void platformJudge_failedContextUnknownPlan_ignoredWithoutThrow() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));
            rebuildOrchestrator().runPreLoadPhase();
            CoreVersionsTestAccess.injectSource(() -> "5.0.0");
            rebuildOrchestrator().runPostLoadPhase();
            assertEquals(PlanState.COMPLETE, loadPlan("plan-core").getState());

            sidecarControlWriter.write("CONTEXT lastSwitch=FAILED planId=plan-other\n"
                    .getBytes(StandardCharsets.UTF_8));
            sidecarControlWriter.flush();
            await().atMost(2, TimeUnit.SECONDS).until(() -> started.lastContext() != null);

            rebuildOrchestrator().runPostLoadPhase();

            assertEquals("别人家的告知不得改判本计划", PlanState.COMPLETE,
                    loadPlan("plan-core").getState());
            assertNull(started.lastContext());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** B1 拒绝混批——平台件与集成件同批 = 整计划作废，原因写明「平台件须单独成批」 */
    @Test
    public void b1_rejectsMixedPlatformAndIntegrationBatch() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-mixed", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1), validUpgradeItem());

            rebuildOrchestrator().runPreLoadPhase();

            assertEquals("混批必须被 B1 整计划拒绝", PlanState.CANCELLED,
                    loadPlan("plan-mixed").getState());
            assertTrue("原因必须写明平台件单独成批: " + loadPlan("plan-mixed").getError(),
                    loadPlan("plan-mixed").getError().contains("单独成批"));
            verify(managerMock, never()).updateIntegrationsConfig(any());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    /** 补链：计划先经 beginPlatformSwitch 置 LOADING（switchToCore 执行路径，不经 B0 队列），
     *  判定窗按 LOADING 语义消费回退告知收敛（先 LOADING 再进入切换链的完整闭环）。 */
    @Test
    public void planSetLoadingByBeginPlatformSwitch_judgedInPostLoadWindow() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));

            rebuildOrchestrator().beginPlatformSwitch("plan-core");
            assertEquals("执行前置写：计划直接置 LOADING", PlanState.LOADING,
                    loadPlan("plan-core").getState());
            assertTrue("台账已在切换前建账", ledgerStore.read("plan-core").isPresent());

            sidecarControlWriter.write("CONTEXT lastSwitch=FAILED planId=plan-core\n"
                    .getBytes(StandardCharsets.UTF_8));
            sidecarControlWriter.flush();
            await().atMost(2, TimeUnit.SECONDS).until(() -> started.lastContext() != null);

            rebuildOrchestrator().runPostLoadPhase();

            assertEquals("切换失败的回退告知在判定窗收敛为回退终态", PlanState.ROLLED_BACK,
                    loadPlan("plan-core").getState());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }

    // ==================== 夹具与辅助 ====================

    /** 整体替换计划 manifest 的 items（构造「入队后被外力改动」的形态）。 */
    private void rewritePlanManifest(String planId, JSONObject... items) throws IOException {
        Path manifestPath = queueRoot.resolve(planId).resolve("manifest.json");
        JSONObject manifest = JSONObject.parseObject(
                new String(Files.readAllBytes(manifestPath), StandardCharsets.UTF_8));
        manifest.put("items", new ArrayList<>(Arrays.asList(items)));
        Files.write(manifestPath, manifest.toJSONString().getBytes(StandardCharsets.UTF_8));
    }

    private UpgradeOrchestrator rebuildOrchestrator() {
        // 单测内的「重启」=新实例+同盘面(确定性,零真实进程杀)
        return new UpgradeOrchestrator(coreMock, queueRoot, snapshotRoot,
                integrationsYml, configEntriesRoot, integrationsItemDir, backupService, ledgerStore);
    }

    /** 取编排器单锁(类契约:判定窗与回滚执行体以它串行化;测试用它构造确定性交错) */
    private static Object stateLockOf(UpgradeOrchestrator orchestrator) {
        try {
            Field lock = UpgradeOrchestrator.class.getDeclaredField("stateLock");
            lock.setAccessible(true);
            return lock.get(orchestrator);
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("stateLock 取用失败(单锁契约改名须同步测试缝)", e);
        }
    }

    /** 按名取回退执行体线程(命名线程可归属纪律);未在跑=AssertionError 显形 */
    private static Thread rollbackThreadOf(String name) {
        for (Thread thread : Thread.getAllStackTraces().keySet()) {
            if (name.equals(thread.getName())) {
                return thread;
            }
        }
        throw new AssertionError("回退执行体线程未在跑: " + name);
    }

    /** 等线程停在监视器入口(状态 BLOCKED=已执行完锁外装载段);条件到达式轮询,非 sleep 猜测。 */
    private static void awaitThreadBlocked(Thread thread) {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadlineNanos) {
            if (thread.getState() == Thread.State.BLOCKED) {
                return;
            }
            LockSupport.parkNanos(1_000_000);
        }
        fail("线程 5s 内未停在监视器入口: state=" + thread.getState());
    }

    /**
     * 后台执行完成判定(修订轮 6 异步受理):条件到达式轮询——断言**终态已达成**,
     * 非「等固定时间后猜」(测试纪律:确定性同步,禁 sleep 猜测)。轮询期 UpgradeStateException
     * =尚未到达的合法未达态(撕裂文件待后台保守修复重写/原子 rename 后才可读),继续等;
     * atomic rename 保证读侧无半态,读到旧态=执行未到。
     */
    private void awaitPlanState(String planId, PlanState expected, String message) throws IOException {
        long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        String lastState = "unreadable";
        while (System.nanoTime() < deadlineNanos) {
            try {
                PlanState current = QueuePlan.load(queueRoot.resolve(planId)).getState();
                lastState = current.name();
                if (current == expected) {
                    return;
                }
            } catch (UpgradeStateException notYetReached) {
                // 未达态(待后台修复/推进),继续轮询
            }
            LockSupport.parkNanos(5_000_000);
        }
        fail(message + "(5s 内未达 " + expected + ",现态=" + lastState
                + ",ledger=" + ledgerStore.read(planId).map(l -> l.getResult().name()).orElse("none") + ")");
    }

    private void loadedCoordinate(String coordinate) {
        when(registryMock.getIntegration(coordinate)).thenReturn(loadedInstance);
    }

    /** 合法升级条目:夹具 jar(现刻+sha256 实算)+requires_core 满足+条目一致性成立 */
    private JSONObject validUpgradeItem() throws IOException {
        JSONObject item = baseItem("com.ecat", "app", "1.0.0", "2.0.0");
        JSONObject file = fixtureFileJson("app", "2.0.0", fixtureJar("app", "2.0.0", "*"));
        item.put("files", new ArrayList<>(Arrays.asList(file)));
        return item;
    }

    private JSONObject baseItem(String groupId, String artifactId,
                                String installedVersion, String targetVersion) {
        JSONObject item = new JSONObject(new LinkedHashMap<>());
        item.put("group_id", groupId);
        item.put("artifact_id", artifactId);
        item.put("installed_version", installedVersion);
        item.put("target_version", targetVersion);
        item.put("requires_core", "*");
        item.put("files", new ArrayList<>());
        return item;
    }

    private JSONObject fixtureFileJson(String artifactId, String version, String knownSha) {
        JSONObject file = new JSONObject(new LinkedHashMap<>());
        file.put("kind", "jar");
        file.put("group_id", "com.ecat");
        file.put("artifact_id", artifactId);
        file.put("version", version);
        file.put("filename", artifactId + "-" + version + ".jar");
        file.put("sha256", knownSha != null ? knownSha
                : sha256Of(jarPath(artifactId, version)));
        return file;
    }

    private Path jarPath(String artifactId, String version) {
        return root.resolve(".m2/repository/com/ecat/" + artifactId + "/" + version
                + "/" + artifactId + "-" + version + ".jar");
    }

    /** 夹具 jar 一次成型(重复调用幂等,保 sha 稳定);含 ecat-config.yml 供依赖门读取 */
    private String fixtureJar(String artifactId, String version, String requiresCore) throws IOException {
        Path jarPath = jarPath(artifactId, version);
        if (!Files.exists(jarPath)) {
            Files.createDirectories(jarPath.getParent());
            try (JarOutputStream jarOut = new JarOutputStream(Files.newOutputStream(jarPath))) {
                jarOut.putNextEntry(new JarEntry("ecat-config.yml"));
                jarOut.write(("requires_core: \"" + requiresCore + "\"\n").getBytes(StandardCharsets.UTF_8));
                jarOut.closeEntry();
            }
        }
        return sha256Of(jarPath);
    }

    private String sha256Of(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest(Files.readAllBytes(file))) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("sha256 计算失败: " + file, e);
        }
    }

    private void enqueuePlan(String planId, String enqueuedAt, JSONObject... items) throws IOException {
        Path planDir = queueRoot.resolve(planId);
        Files.createDirectories(planDir);
        JSONObject manifest = new JSONObject(new LinkedHashMap<>());
        manifest.put("schemaVersion", 1);
        manifest.put("planId", planId);
        manifest.put("type", "UPGRADE");
        manifest.put("createdAt", enqueuedAt);
        manifest.put("items", new ArrayList<>(Arrays.asList(items)));
        Files.write(planDir.resolve("manifest.json"),
                manifest.toJSONString().getBytes(StandardCharsets.UTF_8));
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("schemaVersion", 1);
        state.put("planId", planId);
        state.put("state", PlanState.PENDING.name());
        state.put("enqueuedAt", enqueuedAt);
        state.put("attempts", 0);
        new YamlAtomicFileWriter().write(state, planDir.resolve("state.yml").toFile());
    }

    private void rewriteState(String planId, PlanState state) throws IOException {
        Map<String, Object> doc = readStateDoc(planId);
        doc.put("state", state.name());
        new YamlAtomicFileWriter().write(doc, queueRoot.resolve(planId).resolve("state.yml").toFile());
    }

    private Map<String, Object> readStateDoc(String planId) throws IOException {
        try (InputStream in = Files.newInputStream(queueRoot.resolve(planId).resolve("state.yml"))) {
            return new Yaml().load(in);
        }
    }

    private QueuePlan loadPlan(String planId) throws IOException {
        return QueuePlan.load(queueRoot.resolve(planId));
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> storeEntry(String coordinate) {
        Map<String, Object> integrations = configStore.get("integrations");
        return ((Map<String, Map<String, Object>>) (Map<?, ?>) integrations).get(coordinate);
    }

    private void putEntry(String coordinate, String version, boolean enabled) {
        String[] parts = coordinate.split(":");
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("groupId", parts[0]);
        entry.put("artifactId", parts[1]);
        entry.put("version", version);
        entry.put("enabled", enabled);
        entry.put("state", "RUNNING");
        configStore.get("integrations").put(coordinate, entry);
    }

    private void syncYmlFile() throws IOException {
        new YamlAtomicFileWriter().write(new LinkedHashMap<>(configStore), integrationsYml.toFile());
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> readYmlEntry(String coordinate) throws IOException {
        Map<String, Object> doc;
        try (InputStream in = Files.newInputStream(integrationsYml)) {
            doc = new Yaml().load(in);
        }
        return ((Map<String, Map<String, Object>>) doc.get("integrations")).get(coordinate);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> typedDoc(Object raw) {
        return (Map<String, Map<String, Object>>) raw;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> deepCopy(Map<String, Map<String, Object>> doc) {
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : doc.entrySet()) {
            if (entry.getValue() instanceof Map) {
                copy.put(entry.getKey(), new LinkedHashMap<>(entry.getValue()));
            } else {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        return copy;
    }

    private Path writeEntryFile(Path file, String content) throws IOException {
        Files.createDirectories(file.getParent());
        Files.write(file, content.getBytes(StandardCharsets.UTF_8));
        return file;
    }

    private void writeItemFile(Path rootDir, String name, String content) throws IOException {
        Files.createDirectories(rootDir);
        Files.write(rootDir.resolve(name + ".yml"), content.getBytes(StandardCharsets.UTF_8));
    }

    /** 台账步骤按名取用(不存在=AssertionError,断言目标显形) */
    private InstallationLedgerStore.Step stepOfLedger(String planId, String name) {
        for (InstallationLedgerStore.Step step : ledgerStore.read(planId).get().getSteps()) {
            if (step.getName().equals(name)) {
                return step;
            }
        }
        throw new AssertionError("步骤不存在: " + name);
    }

    /**
     * 受护形态注册(CoreSidecar.start 登记 current,B1/B5 平台分支据此走受护路径):
     * 协议输出入内存汇,控制通道保持打开(不产生 EOF 副作用),@After 统一收口。
     */
    private CoreSidecar registerSidecar(String abi) throws Exception {
        if (sidecarUnderTest != null) {
            CoreSidecarTestAccess.stop(sidecarUnderTest);
        }
        Map<String, String> env = new LinkedHashMap<>();
        env.put("ECAT_SUPERVISOR", "1");
        env.put("ECAT_RUN_ID", "run-orchestrator");
        if (abi != null) {
            env.put("ECAT_SUPERVISOR_ABI", abi);
        }
        if (sidecarControlWriter != null) {
            sidecarControlWriter.close();
        }
        sidecarControlWriter = new PipedOutputStream();
        PipedInputStream controlIn = new PipedInputStream(sidecarControlWriter, 4096);
        sidecarUnderTest = CoreSidecar.start(env,
                new PrintStream(sidecarWire, true, "UTF-8"), controlIn, 60_000);
        return sidecarUnderTest;
    }

    /** 平台条目夹具:目标核 jar(manifest 带 Implementation-Version 与可选 Ecat-Supervisor-Abi)+实算 sha256 */
    private JSONObject platformItem(String installedVersion, String targetVersion, Integer abi)
            throws IOException {
        JSONObject file = fixtureFileJson("ecat-core", targetVersion,
                fixtureCoreJar(targetVersion, abi));
        JSONObject item = baseItem("com.ecat", "ecat-core", installedVersion, targetVersion);
        item.put("files", new ArrayList<>(Arrays.asList(file)));
        return item;
    }

    /**
     * 目标核夹具 jar 一次成型(重复调用幂等保 sha 稳定):manifest 按参数携带版本与 ABI。
     * manifest 条目按规范文本手工写出——{@code Manifest.write} 在缺 {@code Manifest-Version}
     * 主属性时按规范只产出 2 字节分隔行(与 JVM 无关),夹具手工文本自带主属性,不依赖该 API。
     */
    private String fixtureCoreJar(String version, Integer abi) throws IOException {
        Path jarPath = jarPath("ecat-core", version);
        if (!Files.exists(jarPath)) {
            Files.createDirectories(jarPath.getParent());
            StringBuilder manifestText = new StringBuilder();
            manifestText.append("Manifest-Version: 1.0\r\n");
            manifestText.append("Implementation-Version: ").append(version).append("\r\n");
            if (abi != null) {
                manifestText.append("Ecat-Supervisor-Abi: ").append(abi).append("\r\n");
            }
            manifestText.append("\r\n");
            try (ZipOutputStream zipOut = new ZipOutputStream(Files.newOutputStream(jarPath))) {
                zipOut.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
                zipOut.write(manifestText.toString().getBytes(StandardCharsets.UTF_8));
                zipOut.closeEntry();
                zipOut.putNextEntry(new ZipEntry("placeholder.txt"));
                zipOut.write(("core:" + version + ":abi=" + abi).getBytes(StandardCharsets.UTF_8));
                zipOut.closeEntry();
            }
        }
        return sha256Of(jarPath);
    }

    /** 台账改判是旁路面：读/写失败不得拖垮旧核启动（主结果照常 ROLLED_BACK）；可写恢复后
     *  下次启动由启动期对账补改判，一次性 IO 故障不留永久「台账 SUCCESS、系统在旧版」。 */
    @Test
    public void ledgerAmendFailureKeepsRollbackAndReconcilesAtNextBoot() throws Exception {
        CoreSidecar started = registerSidecar("1");
        try {
            enqueuePlan("plan-core", "2026-10-01T08:30:00Z",
                    platformItem(ACTUAL_CORE, "5.0.0", 1));
            rebuildOrchestrator().runPreLoadPhase();
            CoreVersionsTestAccess.injectSource(() -> "5.0.0");
            rebuildOrchestrator().runPostLoadPhase();
            assertEquals(PlanState.COMPLETE, loadPlan("plan-core").getState());

            // 台账目录转只读：改判写入必败（读照常；账本在 installationsRoot/<planId>/ledger.yml）
            java.io.File ledgerDir = installationsRoot.resolve("plan-core").toFile();
            java.util.Set<java.nio.file.attribute.PosixFilePermission> originalPerms =
                    java.nio.file.Files.getPosixFilePermissions(ledgerDir.toPath());
            try {
                java.nio.file.Files.setPosixFilePermissions(ledgerDir.toPath(),
                        java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                                java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
                sidecarControlWriter.write("CONTEXT lastSwitch=FAILED planId=plan-core\n"
                        .getBytes(StandardCharsets.UTF_8));
                sidecarControlWriter.flush();
                await().atMost(2, TimeUnit.SECONDS).until(() -> started.lastContext() != null);

                rebuildOrchestrator().runPostLoadPhase(); // 不得抛出

                assertEquals("主结果不变：计划照常回退收场", PlanState.ROLLED_BACK,
                        loadPlan("plan-core").getState());
            } finally {
                java.nio.file.Files.setPosixFilePermissions(ledgerDir.toPath(), originalPerms);
            }
            assertEquals("只读窗内台账仍是 SUCCESS（改判失败如实）",
                    InstallationLedgerStore.PlanResult.SUCCESS,
                    ledgerStore.read("plan-core").get().getResult());

            // 可写恢复后下次启动：启动期对账补改判
            rebuildOrchestrator().runPreLoadPhase();
            assertEquals("启动期对账补改判台账", InstallationLedgerStore.PlanResult.ROLLED_BACK,
                    ledgerStore.read("plan-core").get().getResult());
            assertEquals("原 SUCCESS 留审计痕迹", InstallationLedgerStore.PlanResult.SUCCESS,
                    ledgerStore.read("plan-core").get().getPreviousResult());
        } finally {
            CoreSidecarTestAccess.stop(started);
        }
    }
}
