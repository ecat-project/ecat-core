package com.ecat.core.Supervisor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.stream.Stream;

import javax.tools.JavaCompiler;
import javax.tools.ToolProvider;

import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import com.ecat.core.SupervisorBootstrap;

/**
 * 引导层记账与快速失败回退（§4.5）：坏的新 supervisor 实现（测试期用 {@code javax.tools}
 * 现场编译一个 run 即抛的 {@code SupervisorMain}）连续 3 次未 BOOT_OK → 引导层翻回 previous
 * 从旧实现加载；BOOT_OK 后计数归零；60s 窗口边界；previous 缺失不翻；指针损坏/悬空回退
 * 安装件自身。全部走真实文件与真实类加载，不起子进程。
 */
public class SupervisorBootstrapPointerTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    private Path pointerPath;
    private Path selfLocation;
    private String savedPointerProperty;
    private PrintStream originalErr;
    private ByteArrayOutputStream errCapture;

    @Before
    public void setUp() throws IOException {
        pointerPath = new File(folder.getRoot(), "pointer.properties").toPath();
        savedPointerProperty = System.getProperty(SupervisorPointer.PATH_PROPERTY);
        System.setProperty(SupervisorPointer.PATH_PROPERTY, pointerPath.toString());
        selfLocation = new File(folder.getRoot(), "self-classes").toPath();
        Files.createDirectories(selfLocation);
        originalErr = System.err;
        errCapture = new ByteArrayOutputStream();
        System.setErr(new PrintStream(errCapture, true, StandardCharsets.UTF_8.name()));
    }

    @After
    public void tearDown() {
        if (savedPointerProperty == null) {
            System.clearProperty(SupervisorPointer.PATH_PROPERTY);
        } else {
            System.setProperty(SupervisorPointer.PATH_PROPERTY, savedPointerProperty);
        }
        System.setErr(originalErr);
    }

    private String err() {
        return new String(errCapture.toByteArray(), StandardCharsets.UTF_8);
    }

    /** 用当前指针内容推演「实现已 BOOT_OK」的记账（SupervisorMain 生产路径做的事）。 */
    private void markBootOk() throws IOException {
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        pointer.setBootOkSeq(pointer.getStartSeq());
        pointer.store();
    }

    // ---- 首次启动与记账 ----

    @Test
    public void firstBootWithoutPointerAnchorsSelfAndRecordsStartSeq() {
        int rc = SupervisorBootstrap.bootstrap(new String[0], selfLocation);
        assertEquals("空目录无实现（回退也失败）必须退 1", 1, rc);
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertEquals("无指针时 current = 安装件自身", selfLocation.toString(), pointer.getCurrent());
        assertEquals("首次记账 startSeq = 1", 1L, pointer.getStartSeq());
        assertEquals("记账写回了指针", 0L, pointer.getFastFails());
    }

    // ---- 快速失败：3 次翻回 ----

    @Test
    public void threeFastFailuresFlipBackToPreviousAndLoadOldImplementation() throws IOException {
        Path badImpl = compileImpl("bad", true);
        Path goodImpl = compileImpl("good", false);

        // 种子指针：current=坏实现（模拟升级翻转后的现场），previous=好实现（回退目标）
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(badImpl.toString());
        seed.setCurrentVersion("2.0.0-bad");
        seed.setPrevious(goodImpl.toString());
        seed.setPreviousVersion("1.0.0-good");
        seed.store();

        // 第 1 次启动：startSeq 从 0 递增，无从判「上一轮未 BOOT_OK」，不计失败；加载 bad → run 抛 ISE
        try {
            SupervisorBootstrap.bootstrap(new String[0], selfLocation);
            fail("坏实现必须把异常原样上抛");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("bad impl boom"));
        }
        assertEquals(1L, SupervisorPointer.load(pointerPath).getStartSeq());

        // 第 2、3 次启动：上一轮从未 BOOT_OK 且都在 60s 窗口内 → 快速失败 1、2
        for (int expectedFails = 1; expectedFails <= 2; expectedFails++) {
            try {
                SupervisorBootstrap.bootstrap(new String[0], selfLocation);
                fail("坏实现必须把异常原样上抛");
            } catch (IllegalStateException expected) {
                // 连续快速失败记账中
            }
            assertEquals(expectedFails, SupervisorPointer.load(pointerPath).getFastFails());
        }

        // 第 4 次启动：快速失败已达上限 + previous（goodImpl）文件在 → 翻回并从旧实现加载
        int rc = SupervisorBootstrap.bootstrap(new String[0], selfLocation);
        assertEquals("翻回后从旧实现加载，返回其退出码", 42, rc);
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertEquals("current 翻回 previous", goodImpl.toString(), pointer.getCurrent());
        org.junit.Assert.assertNull(pointer.getPrevious());
        assertEquals("翻回后计数清零", 0, pointer.getFastFails());
        assertTrue("翻回必须打 ERROR", err().contains("已翻回 previous"));
    }

    // ---- 坏指针：畸形 UTF-16 转义按「指针坏」回退，不裸崩（B1） ----

    @Test
    public void malformedUnicodeEscapePointerFallsBackToSelfAndQuarantinesFile() throws IOException {
        // 手改路径常见形态：Windows 风格单反斜杠路径里 u 开头的段名撞上 Properties 的 UTF-16 转义解析
        Files.write(pointerPath, "current=C:\\users\\ecat\\core.jar\r\n".getBytes(StandardCharsets.UTF_8));
        int rc = SupervisorBootstrap.bootstrap(new String[0], selfLocation);
        assertEquals("畸形转义必须按「指针坏」回退安装件自身（空目录加载失败退 1），不得裸崩", 1, rc);
        final java.util.List<String> keptNames = new java.util.ArrayList<>();
        try (Stream<Path> listing = Files.list(pointerPath.getParent())) {
            listing.forEach(p -> keptNames.add(p.getFileName().toString()));
        }
        boolean quarantined = false;
        for (String name : keptNames) {
            if (name.startsWith("pointer.properties.corrupt-")) {
                quarantined = true;
                String kept = new String(Files.readAllBytes(
                        pointerPath.getParent().resolve(name)), StandardCharsets.UTF_8);
                assertTrue("留痕文件必须保住损坏现场原文: " + name, kept.contains("C:\\users"));
            }
        }
        assertTrue("坏文件必须改名为 <原名>.corrupt-<millis> 留痕，实际: " + keptNames, quarantined);
        assertTrue(err().contains("指针文件损坏"));
    }

    // ---- 快速失败翻回保留切换档案（B2①） ----

    @Test
    public void fastFailFlipBackKeepsSwitchArchiveAndReturnsToVerifying() throws IOException {
        Path badImpl = compileImpl("badff", true);
        Path goodImpl = compileImpl("goodff", false);
        // 种子 = 「切换已成功后新实现三连败」的现场：current=新实现（正快速失败），previous=旧实现，
        // switchState 空（成功收尾后档案留存），计划号与目标版本留存供旧核对账
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(badImpl.toString());
        seed.setCurrentVersion("2.0.0");
        seed.setPrevious(goodImpl.toString());
        seed.setPreviousVersion("1.0.0");
        seed.setStartSeq(1);
        seed.setStartedAt(System.currentTimeMillis());
        seed.setFastFails(2);
        seed.setSwitchPlanId("plan-ff");
        seed.setSwitchTargetVersion("2.0.0");
        seed.setSwitchTargetSha256(
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        seed.store();

        // 本次启动 = 第 3 次快速失败 → 翻回 previous 并从旧实现加载（run 返回 42）
        int rc = SupervisorBootstrap.bootstrap(new String[0], selfLocation);
        assertEquals("翻回后从旧实现加载", 42, rc);
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertEquals("current 翻回旧实现", goodImpl.toString(), pointer.getCurrent());
        org.junit.Assert.assertNull("previous 清空", pointer.getPrevious());
        assertEquals("计划号必须留存（旧核的升级编排按它对账作废）", "plan-ff", pointer.getSwitchPlanId());
        assertEquals("目标版本必须留存", "2.0.0", pointer.getSwitchTargetVersion());
        assertEquals("切换态置回 VERIFYING（下代实现补发切换失败告知）",
                SupervisorPointer.SWITCH_STATE_VERIFYING, pointer.getSwitchState());
        assertEquals("翻回后快速失败计数清零", 0, pointer.getFastFails());
    }

    // ---- 墙钟回拨不计快速失败（建议项） ----

    @Test
    public void clockRollbackDoesNotCountFastFailAndCorrectsStartedAt() throws IOException {
        Path badImpl = compileImpl("badclk", true);
        seedPointer(badImpl);
        // startedAt 拨到未来（墙钟回拨的现场）：now - startedAt 为负，负差值恒小于窗口是计算伪像
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        pointer.setStartSeq(3);
        pointer.setStartedAt(System.currentTimeMillis() + 3600_000L);
        pointer.store();
        try {
            SupervisorBootstrap.bootstrap(new String[0], selfLocation);
            fail("坏实现必须上抛");
        } catch (IllegalStateException expected) {
            // 回拨不参与快速失败判定，本启动只做记账
        }
        SupervisorPointer after = SupervisorPointer.load(pointerPath);
        assertEquals("回拨不得计快速失败（重新观察）", 0, after.getFastFails());
        long now = System.currentTimeMillis();
        assertTrue("startedAt 必须校正到当前时刻附近: " + after.getStartedAt(),
                Math.abs(after.getStartedAt() - now) < 60_000L);
    }

    // ---- BOOT_OK 归零 ----

    @Test
    public void bootOkResetsFastFailCounting() throws IOException {
        Path badImpl = compileImpl("bad2", true);
        seedPointer(badImpl);
        // 第 1 次启动：seq 0→1，不计失败；第 2 次：计 1
        for (int i = 0; i < 2; i++) {
            try {
                SupervisorBootstrap.bootstrap(new String[0], selfLocation);
                fail("坏实现必须上抛");
            } catch (IllegalStateException expected) {
                // 记账推进中
            }
        }
        assertEquals(1, SupervisorPointer.load(pointerPath).getFastFails());
        markBootOk(); // 实现起来了：bootOkSeq = startSeq
        try {
            SupervisorBootstrap.bootstrap(new String[0], selfLocation);
            fail("坏实现必须上抛");
        } catch (IllegalStateException expected) {
            // 上一轮 BOOT_OK 过 → 快速失败归零重计
        }
        assertEquals("BOOT_OK 后快速失败必须归零", 0,
                SupervisorPointer.load(pointerPath).getFastFails());
    }

    // ---- 60s 窗口边界 ----

    @Test
    public void fastFailWindowBoundaryIsExclusive() throws IOException {
        Path badImpl = compileImpl("bad3", true);
        seedPointer(badImpl);
        try {
            SupervisorBootstrap.bootstrap(new String[0], selfLocation);
            fail("坏实现必须上抛");
        } catch (IllegalStateException expected) {
            // 第 1 次启动：seq 0→1，无从判上一轮，不计失败
        }
        // 第 2 次启动前把 startedAt 拨到恰好 60000ms 之前：窗口判定是严格小于
        // （now - startedAt < 60000），恰好等于窗口长 = 出窗 → 不计失败、计数归零
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        pointer.setStartedAt(System.currentTimeMillis() - SupervisorPointer.FAST_FAIL_WINDOW_MS);
        pointer.store();
        try {
            SupervisorBootstrap.bootstrap(new String[0], selfLocation);
            fail("坏实现必须上抛");
        } catch (IllegalStateException expected) {
            // 出窗后重新观察
        }
        assertEquals("恰好 60s 出窗不计快速失败（边界取等不进窗）", 0,
                SupervisorPointer.load(pointerPath).getFastFails());
    }

    // ---- previous 缺失不翻 ----

    @Test
    public void fastFailsWithoutPreviousKeepFailingWithoutFlip() throws IOException {
        Path badImpl = compileImpl("bad4", true);
        seedPointer(badImpl);
        for (int i = 0; i < 5; i++) {
            try {
                SupervisorBootstrap.bootstrap(new String[0], selfLocation);
                fail("坏实现必须上抛");
            } catch (IllegalStateException expected) {
                // previous 为空，永远没有翻回动作
            }
        }
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertEquals(badImpl.toString(), pointer.getCurrent());
        assertTrue("无 previous 时计数只涨不触发翻回", pointer.getFastFails() >= SupervisorPointer.FAST_FAIL_LIMIT);
        assertTrue("不得出现翻回日志", !err().contains("已翻回 previous"));
    }

    // ---- 指针损坏 / 悬空 → 回退安装件自身 ----

    @Test
    public void corruptPointerFallsBackToSelfWithFreshBookkeeping() throws IOException {
        Files.write(pointerPath, "\u0000\u0001 garbage \\\n".getBytes(StandardCharsets.UTF_8));
        int rc = SupervisorBootstrap.bootstrap(new String[0], selfLocation);
        assertEquals("回退后从安装件自身加载（空目录加载失败）退 1", 1, rc);
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertEquals("损坏指针的底稿锚回安装件自身", selfLocation.toString(), pointer.getCurrent());
        assertEquals(1L, pointer.getStartSeq());
        assertTrue(err().contains("指针文件损坏"));
    }

    @Test
    public void danglingCurrentFallsBackToSelf() throws IOException {
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(folder.getRoot().toPath().resolve("gone.jar").toString());
        seed.setStartSeq(5);
        seed.store();
        int rc = SupervisorBootstrap.bootstrap(new String[0], selfLocation);
        assertEquals(1, rc);
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertEquals(selfLocation.toString(), pointer.getCurrent());
        assertTrue(err().contains("指向的文件不存在"));
    }

    // ---- 脚手架 ----

    private void seedPointer(Path current) throws IOException {
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(current.toString());
        seed.setCurrentVersion("2.0.0-bad");
        seed.store();
    }

    /**
     * 测试期编译一个最小 SupervisorMain：run 即抛（坏实现）或返回 42（好实现）。
     * 输出到独立目录（引导层用父置空类加载器从目录加载，与 jar 同视）。
     */
    private Path compileImpl(String name, boolean shouldThrow) throws IOException {
        // 源文件与输出同目录：public 类名必须与文件名一致（SupervisorMain.java），目录即类来源
        Path outDir = new File(folder.getRoot(), "impl-" + name).toPath();
        Files.createDirectories(outDir);
        Path sourceFile = outDir.resolve("SupervisorMain.java");
        String source = "package com.ecat.core.Supervisor;\n"
                + "public class SupervisorMain {\n"
                + "    public static int run(String[] args) {\n"
                + (shouldThrow
                        ? "        throw new IllegalStateException(\"bad impl boom\");\n"
                        : "        return 42;\n")
                + "    }\n"
                + "}\n";
        Files.write(sourceFile, source.getBytes(StandardCharsets.UTF_8));
        JavaCompiler compiler = ToolProvider.getSystemJavaCompiler();
        if (compiler == null) {
            fail("测试环境必须是 JDK（需要 javax.tools 编译坏实现）");
        }
        ByteArrayOutputStream compileOut = new ByteArrayOutputStream();
        int rc = compiler.run(null, compileOut, compileOut,
                "-d", outDir.toString(), sourceFile.toString());
        assertEquals("坏实现源码必须能编译:\n" + new String(compileOut.toByteArray()), 0, rc);
        assertTrue(Files.exists(outDir.resolve("com/ecat/core/Supervisor/SupervisorMain.class")));
        return outDir;
    }

    // ---- 路径字符串非法的指针（Properties 读得出、文件系统收不下） ----

    @Test
    public void nulInCurrentPathFallsBackToSelfAndQuarantines() throws IOException {
        byte[] content = ("current=/tmp/\u0000core.jar\nstartSeq=0\nbootOkSeq=0\nstartedAt=0\n"
                + "fastFails=0\n").getBytes(StandardCharsets.ISO_8859_1);
        Files.write(pointerPath, content);
        int rc = SupervisorBootstrap.bootstrap(new String[0], selfLocation);
        assertEquals("路径字符串非法必须按「指针坏」回退安装件自身（空目录加载失败退 1），不得裸崩", 1, rc);
        assertTrue(err().contains("路径字符串非法"));
        boolean quarantined = false;
        try (Stream<Path> listing = Files.list(pointerPath.getParent())) {
            quarantined = listing.map(p -> p.getFileName().toString())
                    .anyMatch(n -> n.startsWith("pointer.properties.corrupt-"));
        }
        assertTrue("坏文件必须改名留痕", quarantined);
    }

    /** 档案缺 sha 时的快速失败翻回不得把 VERIFYING 落盘——load 的验证态整体性检查会拒绝
     *  这种指针（下次启动被隔离、档案丢失）。条件与整体性检查对齐：三键齐才置 VERIFYING。 */
    @Test
    public void fastFailFlipWithoutShaDoesNotProduceVerifyingPointer() throws IOException {
        Path badImpl = compileImpl("badsha", true);
        Path goodImpl = compileImpl("goodsha", false);
        SupervisorPointer seed = SupervisorPointer.fresh(pointerPath);
        seed.setCurrent(badImpl.toString());
        seed.setCurrentVersion("2.0.0");
        seed.setPrevious(goodImpl.toString());
        seed.setPreviousVersion("1.0.0");
        seed.setStartSeq(1);
        seed.setStartedAt(System.currentTimeMillis());
        seed.setFastFails(2);
        seed.setSwitchPlanId("plan-sha");
        seed.setSwitchTargetVersion("2.0.0");
        // switchTargetSha256 缺失（旧实现写入的档案形态）
        seed.store();

        int rc = SupervisorBootstrap.bootstrap(new String[0], selfLocation);
        assertEquals("翻回后从旧实现加载", 42, rc);
        // 修前：置 VERIFYING 落盘 → 这里 load 直接抛「验证态…缺失」（指针被自己制造的检查隔离）
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertFalse("缺 sha 不得置 VERIFYING", pointer.isVerifying());
        // 缺 sha 的档案无法支撑续验补发（续验整体性检查会拒收），按死数据清掉，不得留半截档案
        assertNull("缺 sha 的档案随翻回清空（不留不可用的半截档案）", pointer.getSwitchPlanId());
        assertEquals(goodImpl.toString(), pointer.getCurrent());
    }

    // ---- 版本键补齐：退安装件路径写出的指针 currentVersion 非空 ----

    /** current 所指 jar 缺失 → 退安装件（jar 形态）→ 记账落盘的指针 currentVersion 必须按
     *  安装件 manifest 补齐（路径 + 版本成对；空版本会让首次翻转把空抄进 previousVersion）。 */
    @Test
    public void installerAnchorWritesCurrentVersionFromManifest() throws IOException {
        Path installerJar = packageImplAsJar("installer-m6", "1.0.0", false);
        Path gone = folder.getRoot().toPath().resolve("gone-m6.jar");
        Files.write(pointerPath, ("current=" + gone + "\nstartSeq=0\nbootOkSeq=0\nstartedAt=0\n"
                + "fastFails=0\n").getBytes(StandardCharsets.ISO_8859_1));

        int rc = SupervisorBootstrap.bootstrap(new String[0], installerJar);
        assertEquals("从安装件 jar 加载实现（run 返回 42）", 42, rc);
        SupervisorPointer pointer = SupervisorPointer.load(pointerPath);
        assertEquals("current 锚到安装件自身", installerJar.toRealPath().toString(),
                pointer.getCurrent());
        assertEquals("currentVersion 必须按安装件 manifest 补齐",
                "1.0.0", pointer.getCurrentVersion());
    }

    /** 把 compileImpl 产物打包成带 manifest 版本的 jar（supervisor 实现的运行形态）。 */
    private Path packageImplAsJar(String name, String implVersion, boolean shouldThrow) throws IOException {
        Path classesDir = compileImpl(name, shouldThrow);
        Path jar = new File(folder.getRoot(), name + "-impl.jar").toPath();
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.IMPLEMENTATION_VERSION, implVersion);
        try (java.util.jar.JarOutputStream out = new java.util.jar.JarOutputStream(
                new java.io.FileOutputStream(jar.toFile()), manifest)) {
            Files.walk(classesDir).filter(Files::isRegularFile).forEach(file -> {
                try {
                    out.putNextEntry(new java.util.jar.JarEntry(
                            classesDir.relativize(file).toString().replace('\\', '/')));
                    java.io.InputStream in = Files.newInputStream(file);
                    byte[] buffer = new byte[8192];
                    int read;
                    while ((read = in.read(buffer)) > 0) {
                        out.write(buffer, 0, read);
                    }
                    in.close();
                    out.closeEntry();
                } catch (IOException e) {
                    throw new IllegalStateException("打包实现 jar 失败: " + file, e);
                }
            });
        }
        return jar;
    }
}
