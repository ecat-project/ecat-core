package com.ecat.core.Supervisor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;

import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 指针读写契约（§4.5 / §12.5）：缺省、往返、原子替换、损坏抛错——指针是换代安全网的真相源，
 * 「读不出错误」和「写不原子」都会让回退机制起错 jar。
 */
public class SupervisorPointerTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path pointerPath;

    @Before
    public void setUp() {
        pointerPath = new File(folder.getRoot(), "supervisor-pointer.properties").toPath();
    }

    @Test
    public void loadOnMissingFileReturnsFreshDefaults() {
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertNull(pointer.getCurrent());
        assertNull(pointer.getPrevious());
        assertEquals(0L, pointer.getStartSeq());
        assertEquals(0L, pointer.getBootOkSeq());
        assertFalse(pointer.isVerifying());
        assertEquals(SupervisorPointer.SWITCH_STATE_NONE, pointer.getSwitchState());
        assertEquals("路径必须绑定（记账后可直接 store）", pointerPath, pointer.getPath());
    }

    @Test
    public void storeCreatesParentDirectoryAndRoundTripsAllKeys() throws IOException {
        Path nested = folder.getRoot().toPath().resolve("a/b/pointer.properties");
        SupervisorPointer pointer = SupervisorPointer.fresh(nested);
        pointer.setCurrent("/opt/ecat/ecat-core.jar");
        pointer.setCurrentVersion("4.5.0");
        pointer.setPrevious("/opt/ecat/upgrades/old.jar");
        pointer.setPreviousVersion("4.4.1");
        pointer.setStartSeq(7L);
        pointer.setBootOkSeq(6L);
        pointer.setStartedAt(1234567890L);
        pointer.setFastFails(2);
        pointer.flipForSwitch("/opt/ecat/upgrades/new.jar", "4.6.0", 2, "plan-9",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        pointer.store();

        SupervisorPointer reloaded = SupervisorPointer.load(nested);
        assertEquals("/opt/ecat/upgrades/new.jar", reloaded.getCurrent());
        assertEquals("4.6.0", reloaded.getCurrentVersion());
        assertEquals("翻转把原 current 归档进 previous（原 previous 被覆盖）",
                "/opt/ecat/ecat-core.jar", reloaded.getPrevious());
        assertEquals("4.5.0", reloaded.getPreviousVersion());
        assertEquals(7L, reloaded.getStartSeq());
        assertEquals(6L, reloaded.getBootOkSeq());
        assertEquals(1234567890L, reloaded.getStartedAt());
        assertEquals(2, reloaded.getFastFails());
        assertTrue(reloaded.isVerifying());
        assertEquals("4.6.0", reloaded.getSwitchTargetVersion());
        assertEquals(2, reloaded.getSwitchRequiredAbi());
        assertEquals("plan-9", reloaded.getSwitchPlanId());
    }

    @Test
    public void storeReplacesAtomicallyWithoutResidue() throws IOException {
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        pointer.setCurrent("first.jar");
        pointer.store();
        pointer.setCurrent("second.jar");
        pointer.setStartSeq(1);
        pointer.store();

        assertEquals("second.jar", SupervisorPointer.load(pointerPath).getCurrent());
        try (java.util.stream.Stream<Path> listing = Files.list(pointerPath.getParent())) {
            assertFalse("临时文件必须被原子移走，不留残骸",
                    listing.anyMatch(p -> p.getFileName().toString().endsWith(".tmp")));
        }
    }

    @Test
    public void loadOnGarbageContentThrowsIllegalState() throws IOException {
        Files.write(pointerPath, "这不是一个 Properties 文件: [broken".getBytes(StandardCharsets.UTF_8));
        try {
            SupervisorPointer.load(pointerPath);
            fail("垃圾内容必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue("原因必须带路径", expected.getMessage().contains(pointerPath.toString()));
        }
    }

    @Test
    public void loadOnMissingRequiredKeyThrowsIllegalState() throws IOException {
        Files.write(pointerPath, "current=a.jar\n".getBytes(StandardCharsets.UTF_8));
        try {
            SupervisorPointer.load(pointerPath);
            fail("缺必填键必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains(SupervisorPointer.KEY_START_SEQ));
        }
    }

    @Test
    public void loadOnNonNumericBookkeepingThrowsIllegalState() throws IOException {
        Files.write(pointerPath, ("current=a.jar\n" + SupervisorPointer.KEY_START_SEQ + "=abc\n")
                .getBytes(StandardCharsets.UTF_8));
        try {
            SupervisorPointer.load(pointerPath);
            fail("数字键非数字必须抛 IllegalStateException");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("abc"));
        }
    }

    @Test
    public void loadOnVerifyingWithoutTargetThrowsIllegalState() throws IOException {
        Properties props = new Properties();
        props.setProperty(SupervisorPointer.KEY_CURRENT, "new.jar");
        props.setProperty(SupervisorPointer.KEY_START_SEQ, "1");
        props.setProperty(SupervisorPointer.KEY_BOOT_OK_SEQ, "0");
        props.setProperty(SupervisorPointer.KEY_STARTED_AT, "1");
        props.setProperty(SupervisorPointer.KEY_FAST_FAILS, "0");
        props.setProperty(SupervisorPointer.KEY_SWITCH_STATE, "VERIFYING");
        try (java.io.OutputStream out = Files.newOutputStream(pointerPath)) {
            props.store(out, null);
        }
        try {
            SupervisorPointer.load(pointerPath);
            fail("VERIFYING 而无目标版本/计划 = 指针内部不一致，必须抛错");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains(SupervisorPointer.KEY_SWITCH_TARGET_VERSION));
        }
    }

    @Test
    public void flipForRollbackRestoresPreviousAndKeepsArchiveForRedelivery() throws IOException {
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        Path v1 = new File(folder.getRoot(), "v1.jar").toPath();
        Files.write(v1, new byte[0]);
        pointer.setCurrent(v1.toString());
        pointer.setCurrentVersion("1.0.0");
        pointer.flipForSwitch("v2.jar", "2.0.0", 1, "plan-1",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        pointer.flipForRollback();

        assertEquals("回退目标归一化为绝对路径（与翻转目标同存储形态）", v1.toString(), pointer.getCurrent());
        assertEquals("1.0.0", pointer.getCurrentVersion());
        assertNull(pointer.getPrevious());
        // 翻回形态：档案保留 + VERIFYING（等旧核 BOOT_OK 清），崩溃窗内重启可补发告知
        assertTrue(pointer.isVerifying());
        assertEquals("plan-1", pointer.getSwitchPlanId());
        assertEquals("2.0.0", pointer.getSwitchTargetVersion());
    }

    @Test
    public void settleSwitchSuccessRetainsPlanForRollbackAccounting() throws IOException {
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        pointer.setCurrent("v2.jar");
        pointer.flipForSwitch("v2.jar", "2.0.0", 1, "plan-1",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        pointer.settleSwitchSuccess();

        assertEquals("成功收尾只清验证态", SupervisorPointer.SWITCH_STATE_NONE, pointer.getSwitchState());
        assertEquals("requiredAbi 随收尾清零", 0, pointer.getSwitchRequiredAbi());
        assertEquals("计划 id 留存为最近一次成功切换的档案（事后 ROLLBACK 对账靠它）",
                "plan-1", pointer.getSwitchPlanId());
        assertEquals("目标版本随之留存", "2.0.0", pointer.getSwitchTargetVersion());

        pointer.clearSwitch();
        assertNull("全清后档案清空（回退完成 / 底稿重置）", pointer.getSwitchPlanId());
        assertNull(pointer.getSwitchTargetVersion());
    }

    @Test
    public void canRollbackRequiresPreviousFileToExist() throws IOException {
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        pointer.setCurrent("v1.jar");
        pointer.setPrevious(folder.getRoot().toPath().resolve("ghost.jar").toString());
        assertFalse("previous 文件不存在 = 无可回退", pointer.canRollback());

        Path real = folder.newFile("real.jar").toPath();
        pointer.setPrevious(real.toString());
        assertTrue(pointer.canRollback());
    }

    /** 键只增不改的演进纪律（store 只回写已知键）：文件里本实现不认识的键原样保留，
     * 新实现加的键不被旧实现的 store() 抹掉，反之亦然。 */
    @Test
    public void storePreservesUnknownKeysFromOtherGenerations() throws IOException {
        Files.write(pointerPath, ("current=v2.jar\nstartSeq=1\nbootOkSeq=1\nstartedAt=100\n"
                + "fastFails=0\nsomeFutureKey=future-value\n").getBytes(StandardCharsets.UTF_8));
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        pointer.setStartSeq(2);
        pointer.store();

        String raw = new String(Files.readAllBytes(pointerPath), StandardCharsets.UTF_8);
        assertTrue("未知键必须原样保留（跨代共存）: " + raw, raw.contains("someFutureKey=future-value"));
        assertEquals("已知键照常读写", 2L, SupervisorPointer.load(pointerPath).getStartSeq());
    }

    /** 路径字符串非法（文件系统收不下，如 Linux 的 NUL）必须在读取期折叠进「指针损坏」，
     *  否则会拖到起核/回退的 Paths.get 处以 InvalidPathException 裸崩。 */
    @Test
    public void loadFoldsIllegalPathStringsIntoCorruption() throws IOException {
        byte[] content = ("current=/tmp/\u0000core.jar\nstartSeq=1\nbootOkSeq=0\nstartedAt=0\n"
                + "fastFails=0\n").getBytes(StandardCharsets.ISO_8859_1);
        Files.write(pointerPath, content);
        try {
            SupervisorPointer.load(pointerPath);
            fail("路径字符串非法必须按指针损坏拒绝，不得放行到起核/回退期");
        } catch (IllegalStateException e) {
            assertTrue("损坏信息须写明路径非法并带原值: " + e.getMessage(),
                    e.getMessage().contains("路径字符串非法"));
        }
    }

    /** 绕过 load 构造的实例（测试/未来调用方）遇到非法 previous：按不可回退处理，不裸抛。 */
    @Test
    public void canRollbackToleratesIllegalPreviousPath() {
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        pointer.setCurrent("v2.jar");
        pointer.setPrevious("/tmp/\u0000gone.jar");
        assertFalse("非法路径字符串不可能是现实存在的回退目标", pointer.canRollback());
    }

    // ---- 版本键补齐（路径 + 版本成对契约）----

    private Path versionedJar(String name, String implVersion) throws IOException {
        Path jar = folder.newFile(name).toPath();
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.IMPLEMENTATION_VERSION, implVersion);
        try (java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream(
                new java.io.FileOutputStream(jar.toFile()), manifest)) {
            out.putNextEntry(new java.util.jar.JarEntry("placeholder.txt"));
            out.write("stub".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        return jar;
    }

    /** ①建指针（current 无版本）落盘 → 按 manifest 补齐 currentVersion。 */
    @Test
    public void storeFillsMissingCurrentVersionFromJarManifest() throws IOException {
        Path jar = versionedJar("core-v2.jar", "2.0.0");
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        pointer.setCurrent(jar.toRealPath().toString());
        pointer.store();
        assertEquals("空版本必须按所指 jar 的 manifest 补齐",
                "2.0.0", SupervisorPointer.load(pointerPath).getCurrentVersion());
    }

    /** ②从「current 无版本」翻转 → previousVersion 在落盘时补齐（空版本不得顺着翻转传递）。 */
    @Test
    public void flipPersistsFilledPreviousVersion() throws IOException {
        Path jarA = versionedJar("core-v1.jar", "1.0.0");
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        pointer.setCurrent(jarA.toRealPath().toString());
        pointer.store();
        SupervisorPointer reloaded = SupervisorPointer.load(pointerPath);
        reloaded.flipForSwitch("v2.jar", "2.0.0", 1, "plan-m6",
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        reloaded.store();
        SupervisorPointer after = SupervisorPointer.load(pointerPath);
        assertEquals("previousVersion 必须按被替换 jar 的 manifest 补齐",
                "1.0.0", after.getPreviousVersion());
    }

    /** ③previous 版本为空的回退 → currentVersion 落盘时补齐（回退目标版本非空，对账有据）。 */
    @Test
    public void rollbackFillsCurrentVersionFromRestoredJar() throws IOException {
        Path jarA = versionedJar("core-r1.jar", "1.0.0");
        SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
        pointer.setCurrent("v2.jar");
        pointer.setCurrentVersion("2.0.0");
        pointer.setPrevious(jarA.toRealPath().toString());
        pointer.setPreviousVersion(""); // 旧形态档案：版本空
        pointer.store();
        SupervisorPointer reloaded = SupervisorPointer.load(pointerPath);
        reloaded.flipForRollback();
        reloaded.store();
        assertEquals("回退后的 currentVersion 必须非空（按还原 jar 的 manifest 补齐）",
                "1.0.0", SupervisorPointer.load(pointerPath).getCurrentVersion());
    }

    // ---- 版本补不上时的明确日志（不造值、不拖垮启动）----

    /** jar 可读但缺 Implementation-Version：补齐失败必须有明确 warn（键名 + jar + 原因）。 */
    @Test
    public void missingVersionInManifestWarnsWithReason() throws IOException {
        Path jar = folder.newFile("no-version.jar").toPath();
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        try (java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream(
                new java.io.FileOutputStream(jar.toFile()), manifest)) {
            out.putNextEntry(new java.util.jar.JarEntry("placeholder.txt"));
            out.write("stub".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        ByteArrayOutputStream logCapture = new ByteArrayOutputStream();
        SupervisorLog.setOutput(new java.io.PrintStream(logCapture, true, "UTF-8"));
        try {
            SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
            pointer.setCurrent(jar.toRealPath().toString());
            pointer.store();
            assertTrue("版本未补齐必须打明确 warn: " + logCapture,
                    logCapture.toString(StandardCharsets.UTF_8.name()).contains("版本键 current 未补齐"));
            assertNull("不造值", SupervisorPointer.load(pointerPath).getCurrentVersion());
        } finally {
            SupervisorLog.setOutput(null);
        }
    }

    /** 目录形态（无 manifest 真相源）：warn 按路径去重只打一次，避免每次记账刷屏。 */
    @Test
    public void directoryFormWarnsOnlyOncePerPath() throws IOException {
        ByteArrayOutputStream logCapture = new ByteArrayOutputStream();
        SupervisorLog.setOutput(new java.io.PrintStream(logCapture, true, "UTF-8"));
        try {
            SupervisorPointer pointer = SupervisorPointer.fresh(pointerPath);
            pointer.setCurrent(folder.getRoot().getAbsolutePath());
            pointer.store();
            pointer.store();
            pointer.store();
            String log = logCapture.toString(StandardCharsets.UTF_8.name());
            assertTrue(log.contains("所指位置不是 jar"));
            long hits = log.split("所指位置不是 jar", -1).length - 1;
            assertEquals("同一路径只 warn 一次", 1L, hits);
        } finally {
            SupervisorLog.setOutput(null);
        }
    }
}
