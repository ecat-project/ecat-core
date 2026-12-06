package com.ecat.core.Supervisor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ecat.core.Supervisor.Protocol.ControlLine;
import com.ecat.core.Supervisor.Protocol.Message;

/**
 * 升级切换状态机全分支（§4.2 三方校验 / §6.6）：校验四连（文件 / sha / manifest 版本 / ABI 属性）、
 * 翻转与回退的指针内容、验证成功收尾（清四键 / required &gt; running 返回 75）、两个崩溃缝的
 * 命中时点、启动续验计划。指针走真实文件（临时目录），崩溃缝用记账缝替身（测试 JVM 不能真 halt）。
 */
public class UpgradeSwitchTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path pointerPath;
    private Path targetJar;
    private String targetSha;
    private String savedPointerProperty;
    /** 崩溃缝记账：seam 名列表（真实现是 halt(70)，测试替换为记录）。 */
    private final List<String> halts = new ArrayList<>();
    private final java.io.ByteArrayOutputStream logCapture = new java.io.ByteArrayOutputStream();

    private UpgradeSwitch upgradeSwitch;

    @Before
    public void setUp() throws IOException {
        pointerPath = new File(folder.getRoot(), "pointer.properties").toPath();
        savedPointerProperty = System.getProperty(SupervisorPointer.PATH_PROPERTY);
        System.setProperty(SupervisorPointer.PATH_PROPERTY, pointerPath.toString());
        targetJar = buildStubJar("target-2.0.0.jar", "2.0.0", "1");
        targetSha = UpgradeSwitch.sha256Hex(targetJar);
        upgradeSwitch = new UpgradeSwitch(SupervisorConfig.defaults(), halts::add);
        java.io.PrintStream capture = new java.io.PrintStream(logCapture, true, StandardCharsets.UTF_8.name());
        SupervisorLog.setOutput(capture);
    }

    @After
    public void tearDown() {
        SupervisorLog.setOutput(null);
        if (savedPointerProperty == null) {
            System.clearProperty(SupervisorPointer.PATH_PROPERTY);
        } else {
            System.setProperty(SupervisorPointer.PATH_PROPERTY, savedPointerProperty);
        }
    }

    private void seedPointer(String current, String version) throws IOException {
        // current 必须是真实存在的文件：翻转后它成为 previous，回退资格要求 previous 文件在
        File currentFile = new File(folder.getRoot(), current);
        if (!currentFile.exists() && !currentFile.createNewFile()) {
            throw new IOException("无法创建种子文件: " + currentFile);
        }
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        pointer.setCurrent(currentFile.getAbsolutePath());
        pointer.setCurrentVersion(version);
        pointer.store();
    }

    private Message.Switch switchRequest(int requiredAbi) {
        return new Message.Switch(targetJar.toAbsolutePath().normalize().toString(),
                targetSha, "2.0.0", "plan-7", requiredAbi);
    }

    /** 带 manifest 的最小 jar：Implementation-Version 与 Ecat-Supervisor-Abi 可指定。 */
    private Path buildStubJar(String name, String implVersion, String abi) throws IOException {
        Path jar = new File(folder.getRoot(), name).toPath();
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (implVersion != null) {
            manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, implVersion);
        }
        if (abi != null) {
            manifest.getMainAttributes().put(new Attributes.Name("Ecat-Supervisor-Abi"), abi);
        }
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar.toFile()), manifest)) {
            out.putNextEntry(new JarEntry("placeholder.txt"));
            out.write("stub".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    private SupervisorPointer pointerOnDisk() throws IOException {
        return SupervisorPointer.load(pointerPath);
    }

    // ---- prepare：校验四连 ----

    @Test
    public void prepareFlipsPointerAndPersistsVerifying() throws IOException {
        seedPointer("v1.jar", "1.0.0");
        UpgradeSwitch.PrepareResult result = upgradeSwitch.prepare(switchRequest(1));

        assertTrue("全过必须放行: " + result.reason, result.passed());
        SupervisorPointer pointer = pointerOnDisk();
        assertEquals("current ← 目标", targetJar.toRealPath().toString(), pointer.getCurrent());
        assertEquals("2.0.0", pointer.getCurrentVersion());
        assertEquals("previous ← 原 current", new File(folder.getRoot(), "v1.jar").getAbsolutePath(),
                pointer.getPrevious());
        assertEquals("1.0.0", pointer.getPreviousVersion());
        assertTrue(pointer.isVerifying());
        assertEquals("2.0.0", pointer.getSwitchTargetVersion());
        assertEquals(1, pointer.getSwitchRequiredAbi());
        assertEquals("plan-7", pointer.getSwitchPlanId());
    }

    @Test
    public void prepareRejectsShaMismatchWithoutTouchingPointer() throws IOException {
        seedPointer("v1.jar", "1.0.0");
        Message.Switch badSha = new Message.Switch(targetJar.toString(),
                "0000000000000000000000000000000000000000000000000000000000000000", "2.0.0", "plan-7", 1);
        UpgradeSwitch.PrepareResult result = upgradeSwitch.prepare(badSha);
        assertFalse(result.passed());
        assertTrue("拒绝原因必须写明 sha 不符", result.reason.contains("sha256"));
        SupervisorPointer pointer = pointerOnDisk();
        assertEquals("指针必须未动", new File(folder.getRoot(), "v1.jar").getAbsolutePath(),
                pointer.getCurrent());
        assertFalse(pointer.isVerifying());
    }

    @Test
    public void prepareRejectsManifestVersionMismatch() throws IOException {
        seedPointer("v1.jar", "1.0.0");
        Message.Switch badVersion = new Message.Switch(targetJar.toString(), targetSha,
                "9.9.9", "plan-7", 1);
        UpgradeSwitch.PrepareResult result = upgradeSwitch.prepare(badVersion);
        assertFalse(result.passed());
        assertTrue(result.reason.contains("Implementation-Version"));
        assertFalse(pointerOnDisk().isVerifying());
    }

    @Test
    public void prepareRejectsAbiAttributeMismatch() throws IOException {
        seedPointer("v1.jar", "1.0.0");
        Message.Switch badAbi = new Message.Switch(targetJar.toString(), targetSha, "2.0.0", "plan-7", 2);
        UpgradeSwitch.PrepareResult result = upgradeSwitch.prepare(badAbi);
        assertFalse("manifest ABI=1 而 SWITCH 要求 2，必须拒绝", result.passed());
        assertTrue(result.reason.contains("Ecat-Supervisor-Abi"));
    }

    @Test
    public void prepareRejectsNonPositiveAbiAtValidationTime() throws IOException {
        Path zeroAbiJar = buildStubJar("target-abi0.jar", "2.0.0", "0");
        seedPointer("v1.jar", "1.0.0");
        Message.Switch request = new Message.Switch(zeroAbiJar.toAbsolutePath().normalize().toString(),
                UpgradeSwitch.sha256Hex(zeroAbiJar), "2.0.0", "plan-abi0", 0);
        UpgradeSwitch.PrepareResult result = upgradeSwitch.prepare(request);
        assertFalse("manifest ABI=0（非正整数）必须在校验期拒绝，不得拖到起核/回退", result.passed());
        assertTrue("拒绝原因须点名 ABI 属性: " + result.reason,
                result.reason.contains("Ecat-Supervisor-Abi"));
        assertFalse(pointerOnDisk().isVerifying());
    }

    @Test
    public void prepareRejectsMissingAbiAttributeWithExplicitReason() throws IOException {
        Path noAbiJar = buildStubJar("target-noabi.jar", "2.0.0", null);
        seedPointer("v1.jar", "1.0.0");
        Message.Switch request = new Message.Switch(noAbiJar.toAbsolutePath().normalize().toString(),
                UpgradeSwitch.sha256Hex(noAbiJar), "2.0.0", "plan-noabi", 1);
        UpgradeSwitch.PrepareResult result = upgradeSwitch.prepare(request);
        assertFalse(result.passed());
        assertTrue("缺失必须给出「缺」的明确原因，而非笼统不符: " + result.reason,
                result.reason.contains("缺"));
    }

    @Test
    public void prepareRejectsMissingOrEmptyTarget() throws IOException {
        seedPointer("v1.jar", "1.0.0");
        Path ghost = new File(folder.getRoot(), "ghost.jar").toPath();
        Message.Switch missing = new Message.Switch(ghost.toString(), targetSha, "2.0.0", "plan-7", 1);
        assertFalse(upgradeSwitch.prepare(missing).passed());

        Path empty = new File(folder.getRoot(), "empty.jar").toPath();
        Files.write(empty, new byte[0]);
        Message.Switch emptyRequest = new Message.Switch(empty.toString(),
                UpgradeSwitch.sha256Hex(empty), "2.0.0", "plan-7", 1);
        UpgradeSwitch.PrepareResult result = upgradeSwitch.prepare(emptyRequest);
        assertTrue("空文件必须被拒", result.reason.contains("为空"));
    }

    // ---- 崩溃缝 ----

    @Test
    public void haltAfterFlipFiresAfterPointerPersisted() throws IOException {
        UpgradeSwitch halting = new UpgradeSwitch(haltConfig("SWITCH_AFTER_FLIP"), halts::add);
        seedPointer("v1.jar", "1.0.0");
        halting.prepare(switchRequest(1));
        assertEquals("崩溃缝必须命中", 1, halts.size());
        assertEquals("SWITCH_AFTER_FLIP", halts.get(0));
        assertTrue("缝命中时指针必须已落盘 VERIFYING", pointerOnDisk().isVerifying());
    }

    @Test
    public void haltAfterVerifyFiresBeforeSwitchKeysCleared() throws IOException {
        // 断言在缝处做（清态之前）：缝命中时点指针必须仍是 VERIFYING——等流程走完再断言
        // 只能证明「收尾做完」，证明不了「缝在清态之前」
        List<String> seamTimeVerifying = new ArrayList<>();
        UpgradeSwitch halting = new UpgradeSwitch(haltConfig("SWITCH_AFTER_VERIFY"), seam -> {
            try {
                seamTimeVerifying.add(String.valueOf(pointerOnDisk().isVerifying()));
            } catch (IOException e) {
                throw new IllegalStateException("缝内读盘失败", e);
            }
            halts.add(seam);
        });
        seedPointer("v1.jar", "1.0.0");
        UpgradeSwitch.SwitchPlan plan = halting.prepare(switchRequest(1)).plan;
        halting.onVerifySuccess(plan);
        assertEquals("SWITCH_AFTER_VERIFY", halts.get(0));
        assertEquals("缝命中时点（清态之前）指针必须仍 VERIFYING",
                java.util.Collections.singletonList("true"), seamTimeVerifying);
    }

    private SupervisorConfig haltConfig(String haltAt) {
        java.util.Properties props = new java.util.Properties();
        props.setProperty("haltAt", haltAt);
        return SupervisorConfig.fromProperties(props);
    }

    // ---- 验证轮判定与成功收尾 ----

    @Test
    public void checkBootOkRequiresExactJarAndVersion() {
        UpgradeSwitch.SwitchPlan plan = new UpgradeSwitch.SwitchPlan(
                UpgradeSwitch.normalizeJar(targetJar.toString()), "2.0.0", "plan-7", 1, targetSha);
        assertNull("完全一致必须通过", upgradeSwitch.checkBootOk(plan,
                targetJar.toString(), "2.0.0"));
        assertTrue("jar 不符必须拒绝", upgradeSwitch.checkBootOk(plan, "somewhere-else.jar", "2.0.0")
                .contains("BOOT_OK.jar"));
        assertTrue("版本不符必须拒绝", upgradeSwitch.checkBootOk(plan, targetJar.toString(), "1.0.0")
                .contains("BOOT_OK.version"));
    }

    @Test
    public void verifySuccessSettlesSwitchStateAndRetainsPlanArchive() throws IOException {
        seedPointer("v1.jar", "1.0.0");
        UpgradeSwitch.SwitchPlan plan = upgradeSwitch.prepare(switchRequest(1)).plan;
        Integer exit = upgradeSwitch.onVerifySuccess(plan);
        assertNull("requiredAbi(1) <= 本实现(1)：继续监管，不让位", exit);
        SupervisorPointer pointer = pointerOnDisk();
        assertFalse(pointer.isVerifying());
        assertEquals("switchState 已清空", SupervisorPointer.SWITCH_STATE_NONE, pointer.getSwitchState());
        assertEquals("计划档案留存（事后 ROLLBACK 对账靠它，回退告知的取数源）",
                "plan-7", pointer.getSwitchPlanId());
        assertEquals("2.0.0", pointer.getSwitchTargetVersion());
        assertEquals("requiredAbi 随收尾清零", 0, pointer.getSwitchRequiredAbi());
        assertEquals("previous 保留作回退档案", new File(folder.getRoot(), "v1.jar").getAbsolutePath(),
                pointer.getPrevious());
        assertTrue("必须没有让位日志", !errContains("交壳重拉"));
    }

    @Test
    public void rollbackAfterSuccessUsesRetainedPlanIdAndClearsArchive() throws IOException {
        // 验证已成功（计划档案留存）后新核才宣告 UPGRADE_ROLLBACK 的场景——
        // 回退必须拿得到留存 planId 写 CONTEXT，回退完成后档案清空
        seedPointer("v1.jar", "1.0.0");
        UpgradeSwitch.SwitchPlan plan = upgradeSwitch.prepare(switchRequest(1)).plan;
        upgradeSwitch.onVerifySuccess(plan);
        assertTrue(pointerOnDisk().getCurrent().contains("target-2.0.0.jar"));

        UpgradeSwitch.RollbackResult result = upgradeSwitch.rollbackForDeclaration();
        assertEquals("翻回 previous", UpgradeSwitch.RollbackResult.Kind.ROLLED_BACK, result.kind);
        assertEquals("CONTEXT 带留存的正确 planId", "CONTEXT lastSwitch=FAILED planId=plan-7",
                result.context.encode());
        // 回退写「翻回形态」：档案保留到旧核 BOOT_OK（崩溃窗内重启续验凭档案补发告知）
        SupervisorPointer pointer = pointerOnDisk();
        assertEquals("current 回到旧核", new File(folder.getRoot(), "v1.jar").getAbsolutePath(),
                pointer.getCurrent());
        assertNull(pointer.getPrevious());
        assertTrue("BOOT_OK 前档案保留", pointer.isVerifying());
        assertEquals("plan-7", pointer.getSwitchPlanId());
        assertEquals("2.0.0", pointer.getSwitchTargetVersion());
    }

    @Test
    public void verifySuccessWithHigherRequiredAbiReturns75() throws IOException {
        Path abi2Jar = buildStubJar("target-abi2.jar", "2.0.0", "2");
        seedPointer("v1.jar", "1.0.0");
        Message.Switch request = new Message.Switch(abi2Jar.toAbsolutePath().normalize().toString(),
                UpgradeSwitch.sha256Hex(abi2Jar), "2.0.0", "plan-8", 2);
        UpgradeSwitch.SwitchPlan plan = upgradeSwitch.prepare(request).plan;
        Integer exit = upgradeSwitch.onVerifySuccess(plan);
        assertEquals("requiredAbi(2) > 本实现(1)：退 75 交壳重拉", 75, exit.intValue());
        assertFalse("让位前 switch 状态必须已清空", pointerOnDisk().isVerifying());
        assertTrue(errContains("交壳重拉"));
    }

    // ---- 回退 ----

    @Test
    public void rollbackRestoresPreviousAndReturnsContextLine() throws IOException {
        seedPointer("v1.jar", "1.0.0");
        UpgradeSwitch.SwitchPlan plan = upgradeSwitch.prepare(switchRequest(1)).plan;

        UpgradeSwitch.RollbackResult result = upgradeSwitch.rollback(plan, "新核验证超时");
        assertEquals(UpgradeSwitch.RollbackResult.Kind.ROLLED_BACK, result.kind);
        assertEquals("CONTEXT 行按冻结契约编码", "CONTEXT lastSwitch=FAILED planId=plan-7",
                result.context.encode());
        // 回退写「翻回形态」：档案保留到旧核 BOOT_OK（崩溃窗内重启续验凭档案补发告知）
        SupervisorPointer pointer = pointerOnDisk();
        assertEquals("current 回到旧核", new File(folder.getRoot(), "v1.jar").getAbsolutePath(),
                pointer.getCurrent());
        assertNull(pointer.getPrevious());
        assertTrue("BOOT_OK 前档案保留", pointer.isVerifying());
        assertEquals("plan-7", pointer.getSwitchPlanId());
        assertTrue(errContains("切换失败，执行回退"));
    }

    @Test
    public void rollbackWithDanglingPreviousFallsBackToInstallerAndKeepsArchive() throws IOException {
        // 生产现实的「无 previous」形态：切换后 previous 恒非空，悬空（文件被清）才是真实场景。
        // 退安装件必须直接改写 current，不得经翻回逻辑把悬空路径写回指针（修前指针落到不存在的
        // 路径，起核三连败退 0，CONTEXT 也没送到）
        Path installer = buildStubJar("installer-dangling.jar", "1.0.0", "1");
        System.setProperty("ecat.supervisor.installer", installer.toAbsolutePath().toString());
        try {
            seedPointer("v1.jar", "1.0.0");
            assertTrue("翻转先行（回退面对的是验证中的指针）", upgradeSwitch.prepare(switchRequest(1)).passed());
            assertTrue(pointerOnDisk().isVerifying());
            Files.delete(new File(folder.getRoot(), "v1.jar").toPath()); // previous 悬空

            UpgradeSwitch.RollbackResult result = upgradeSwitch.rollback(upgradeSwitchTestPlan(), "验证超时");
            assertEquals(UpgradeSwitch.RollbackResult.Kind.FELL_BACK_TO_INSTALLER, result.kind);
            assertEquals("指针 current 必须是安装件自身，绝不能是已悬空的 previous",
                    installer.toRealPath().toString(), pointerOnDisk().getCurrent());
            assertTrue("退到安装件也写翻回形态（档案等旧核 BOOT_OK 清）", pointerOnDisk().isVerifying());
            assertEquals("退到安装件仍须给将起的核失败告知", "CONTEXT lastSwitch=FAILED planId=plan-7",
                    result.context.encode());
        } finally {
            System.clearProperty("ecat.supervisor.installer");
        }
    }

    @Test
    public void rollbackWithEmptyPreviousFallsBackToInstallerAndKeepsArchive() throws IOException {
        // previous 为空的形态：退安装件同时必须把验证态清干净——修前 flip 对空 previous 直接
        // return，VERIFYING 残留，与「已清空」的日志自相矛盾
        Path installer = buildStubJar("installer-empty-prev.jar", "1.0.0", "1");
        System.setProperty("ecat.supervisor.installer", installer.toAbsolutePath().toString());
        try {
            seedPointer("v1.jar", "1.0.0");
            assertTrue("翻转先行（回退面对的是验证中的指针）", upgradeSwitch.prepare(switchRequest(1)).passed());
            SupervisorPointer flipped = pointerOnDisk();
            flipped.setPrevious(null);
            flipped.setPreviousVersion(null);
            flipped.store();
            assertTrue(pointerOnDisk().isVerifying());

            UpgradeSwitch.RollbackResult result = upgradeSwitch.rollback(upgradeSwitchTestPlan(), "验证超时");
            assertEquals(UpgradeSwitch.RollbackResult.Kind.FELL_BACK_TO_INSTALLER, result.kind);
            assertEquals(installer.toRealPath().toString(), pointerOnDisk().getCurrent());
            assertTrue("previous 为空也写翻回形态（档案等旧核 BOOT_OK 清）",
                    pointerOnDisk().isVerifying());
            assertEquals("CONTEXT lastSwitch=FAILED planId=plan-7", result.context.encode());
        } finally {
            System.clearProperty("ecat.supervisor.installer");
        }
    }

    @Test
    public void rollbackPointerStoreFailureLeavesPointerUntouched() throws IOException {
        // 注入缝：prepare 落盘成功后把指针目录去掉写权限——读照常、回退写必败（Linux 非 root 确定性）
        seedPointer("v1.jar", "1.0.0");
        assertTrue("翻转先行（回退才有 previous 可退）", upgradeSwitch.prepare(switchRequest(1)).passed());
        java.util.Set<java.nio.file.attribute.PosixFilePermission> original =
                Files.getPosixFilePermissions(folder.getRoot().toPath());
        Files.setPosixFilePermissions(folder.getRoot().toPath(),
                java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                        java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
        try {
            UpgradeSwitch.RollbackResult result = upgradeSwitch.rollback(upgradeSwitchTestPlan(), "回退");
            assertEquals("落盘失败的回退必须显式 BLOCKED（不得伪造成功）",
                    UpgradeSwitch.RollbackResult.Kind.BLOCKED, result.kind);
            SupervisorPointer pointer = pointerOnDisk();
            assertTrue("指针必须保留 VERIFYING 切换态（拒绝在坏目标上静默续跑）", pointer.isVerifying());
            assertEquals("指针 current 必须未动（仍指向失败目标，等待人工/下代处置）",
                    targetJar.toRealPath().toString(), pointer.getCurrent());
        } finally {
            Files.setPosixFilePermissions(folder.getRoot().toPath(), original);
        }
    }

    /** 与 prepare 产物同构的验证计划（回退入参）。 */
    private UpgradeSwitch.SwitchPlan upgradeSwitchTestPlan() {
        return new UpgradeSwitch.SwitchPlan(
                UpgradeSwitch.normalizeJar(targetJar.toString()), "2.0.0", "plan-7", 1, targetSha);
    }

    @Test
    public void rollbackForDeclarationUsesPointerPlanId() throws IOException {
        seedPointer("v1.jar", "1.0.0");
        assertTrue("翻转先行（回退才有 previous 可退）", upgradeSwitch.prepare(switchRequest(1)).passed());
        UpgradeSwitch.RollbackResult result = upgradeSwitch.rollbackForDeclaration();
        assertEquals("CONTEXT lastSwitch=FAILED planId=plan-7", result.context.encode());
        assertEquals("v1 回到位", new File(folder.getRoot(), "v1.jar").getAbsolutePath(),
                pointerOnDisk().getCurrent());
    }

    // ---- 启动续验 ----

    @Test
    public void resumeDecisionReadsVerifyingPointerAsVerificationRound() throws Exception {
        seedPointer("v1.jar", "1.0.0");
        assertTrue("翻转先行（续验才有 VERIFYING 可读）", upgradeSwitch.prepare(switchRequest(1)).passed());

        // 当前实现制品 = 目标 jar（版本 2.0.0 一致）：正常验证轮
        UpgradeSwitch.ResumeDecision resume = upgradeSwitch.resumeDecision(targetJar);
        assertEquals(UpgradeSwitch.ResumeDecision.Kind.VERIFY, resume.kind);
        assertEquals("续验目标 = 指针 current", targetJar.toRealPath().toString(),
                resume.plan.targetJar.toString());
        assertEquals("2.0.0", resume.plan.version);
        assertEquals("plan-7", resume.plan.planId);
        assertEquals(1, resume.plan.requiredAbi);
        assertEquals("续验计划携带指针留存的目标摘要（起核前复核用）", targetSha, resume.plan.expectedSha256);
    }

    @Test
    public void resumeDecisionIsNoneWithoutPendingSwitch() throws Exception {
        seedPointer("v1.jar", "1.0.0");
        assertEquals(UpgradeSwitch.ResumeDecision.Kind.NONE,
                upgradeSwitch.resumeDecision(targetJar).kind);
    }

    /** VERIFYING 但当前实现版本 ≠ 留存目标版本 = 目标已被翻回（引导层快速失败安全网）——
     *  不做验证轮，给将起的核补发失败告知并清切换态。 */
    @Test
    public void resumeDetectsTargetAlreadyRolledBackIssuesFailedContextAndClearsState() throws Exception {
        Path oldImpl = buildStubJar("old-impl.jar", "1.0.0", "1");
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(oldImpl.toString());
        seed.setCurrentVersion("1.0.0");
        seed.setSwitchState(SupervisorPointer.SWITCH_STATE_VERIFYING);
        seed.setSwitchTargetVersion("2.0.0");
        seed.setSwitchPlanId("plan-b2");
        seed.setSwitchTargetSha256(targetSha);
        seed.setStartSeq(5);
        seed.store();

        UpgradeSwitch.ResumeDecision resume = upgradeSwitch.resumeDecision(oldImpl);
        assertEquals("目标已被翻回：不重做验证轮", UpgradeSwitch.ResumeDecision.Kind.TARGET_ROLLED_BACK,
                resume.kind);
        assertEquals("补发告知带留存计划号", "CONTEXT lastSwitch=FAILED planId=plan-b2",
                resume.rollbackNotice.encode());
        // 档案在旧核 BOOT_OK 前保留：告知写入 stdin 而核未读到时 supervisor 崩溃，重启续验
        // 靠它再补发一次（重复告知无害；档案若此刻就清，旧核的计划悬挂无从对账）
        SupervisorPointer pointer = pointerOnDisk();
        assertTrue("告知消费前档案必须保留", pointer.isVerifying());
        assertEquals("plan-b2", pointer.getSwitchPlanId());
    }

    /** [supervisor] 事件行是排障唯一现场：让位 / 回退行必须真的落日志。 */
    private boolean errContains(String needle) {
        return new String(logCapture.toByteArray(), StandardCharsets.UTF_8).contains(needle);
    }

    /** 运行中的实现不是指针 current 所指 = 目标在位但它的 supervisor 实现加载不了（引导层退回
     *  安装件实现）。典型形态：目标 jar 被换成「能当核跑、无 supervisor 实现类」的包。这个目标
     *  没经过本代任何校验，必须先完整性复核再走回退——修前只清态发告知，指针仍指向替换包，
     *  下一轮普通轮把未经校验的替换包拉起来长期运行。 */
    @Test
    public void resumeWithUnverifiableTargetRollsBackInsteadOfNoticeOnly() throws Exception {
        Path installer = buildStubJar("installer-self-z2.jar", "1.0.0", "1");
        Path replacedTarget = buildStubJar("target-replaced-z2.jar", "2.0.0", "1");
        File previousFile = new File(folder.getRoot(), "v1-z2.jar");
        Files.write(previousFile.toPath(), new byte[0]);
        String previousJar = previousFile.getAbsolutePath();
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(replacedTarget.toRealPath().toString());
        seed.setCurrentVersion("2.0.0");
        seed.setPrevious(previousJar);
        seed.setPreviousVersion("1.0.0");
        seed.setSwitchState(SupervisorPointer.SWITCH_STATE_VERIFYING);
        seed.setSwitchTargetVersion("2.0.0");
        seed.setSwitchPlanId("plan-z2");
        seed.setSwitchTargetSha256(targetSha); // 记录的是被换掉前的摘要
        seed.setStartSeq(5);
        seed.store();

        UpgradeSwitch.ResumeDecision resume = upgradeSwitch.resumeDecision(installer);
        assertEquals("运行实现≠指针所指 → 按验证失败回退，不得只发告知",
                UpgradeSwitch.ResumeDecision.Kind.VERIFICATION_FAILED, resume.kind);
        assertEquals("回退告知带留存计划号", "CONTEXT lastSwitch=FAILED planId=plan-z2",
                resume.rollbackNotice.encode());
        SupervisorPointer pointer = pointerOnDisk();
        assertEquals("指针必须翻回 previous，不得仍指向替换包",
                previousJar, pointer.getCurrent());
        assertTrue("回退写翻回形态（档案等旧核 BOOT_OK 清）", pointer.isVerifying());
        assertEquals("plan-z2", pointerOnDisk().getSwitchPlanId());
        assertTrue("回退前先做完整性复核留证", errContains("完整性复核"));
    }

    /** 装配期回退阻断与运行期同口径：首次 + 3 次重试、退避用满 1s/5s/15s，耗尽打
     *  ROLLBACK_BLOCKED 行后退 0（NSSM 无启动限流，退 1 = 约 1.6s 一次无限重拉）。 */
    @Test
    public void assemblyRollbackBlockedRetriesThenReportsBlocked() throws Exception {
        // 现场：目标在位但实现加载不了（运行实现≠指针 current）+ 指针目录只读 → 回退落盘必败
        Path installer = buildStubJar("installer-asm.jar", "1.0.0", "1");
        Path replacedTarget = buildStubJar("target-asm.jar", "2.0.0", "1");
        File previousFile = new File(folder.getRoot(), "v1-asm.jar");
        Files.write(previousFile.toPath(), new byte[0]);
        String previousJar = previousFile.getAbsolutePath();
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(replacedTarget.toRealPath().toString());
        seed.setCurrentVersion("2.0.0");
        seed.setPrevious(previousJar);
        seed.setPreviousVersion("1.0.0");
        seed.setSwitchState(SupervisorPointer.SWITCH_STATE_VERIFYING);
        seed.setSwitchTargetVersion("2.0.0");
        seed.setSwitchPlanId("plan-asm");
        seed.setSwitchTargetSha256(targetSha);
        seed.setStartSeq(5);
        seed.store();

        // 注入缝：指针目录去写权限——回退读照常、落盘必败（Linux 非 root 下确定性）
        java.util.Set<java.nio.file.attribute.PosixFilePermission> originalPerms =
                Files.getPosixFilePermissions(folder.getRoot().toPath());
        java.util.List<Long> backoffs = new ArrayList<>();
        try {
            Files.setPosixFilePermissions(folder.getRoot().toPath(),
                    java.util.EnumSet.of(java.nio.file.attribute.PosixFilePermission.OWNER_READ,
                            java.nio.file.attribute.PosixFilePermission.OWNER_EXECUTE));
            UpgradeSwitch.ResumeDecision resume = upgradeSwitch.resumeDecision(installer,
                    millis -> backoffs.add(millis),
                    new long[] {1000L, 5000L, 15000L});
            assertEquals("重试耗尽后必须如实报 BLOCKED", UpgradeSwitch.ResumeDecision.Kind.BLOCKED,
                    resume.kind);
            assertEquals("首次 + 3 次重试，退避必须用满三档",
                    java.util.Arrays.asList(1000L, 5000L, 15000L), backoffs);
            assertTrue("耗尽必须打 ROLLBACK_BLOCKED 行", errContains("ROLLBACK_BLOCKED"));
            assertTrue("指针原样（仍指向失败目标，等待人工）", pointerOnDisk().isVerifying());
        } finally {
            Files.setPosixFilePermissions(folder.getRoot().toPath(), originalPerms);
        }
    }
}
