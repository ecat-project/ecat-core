package com.ecat.core.Supervisor;

import static org.awaitility.Awaitility.await;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermission;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.After;
import org.junit.AfterClass;
import org.junit.BeforeClass;
import org.junit.Test;

/**
 * supervisor 换代与升级切换 × 真 JVM × 真引导层集成测试（S1–S5，设计 §4.5 / §6.6 / §6.7）。
 * 拓扑与生产一致：{@code java -cp <main classes> EcatLauncher --supervisor <core 参数>} 起
 * supervisor 子进程，引导层从指针 current 加载 SupervisorMain（桩 jar 同时携带 Supervisor
 * 实现类与 CoreStub——单 jar 双角色的生产形态），loop 经 {@code java -jar <桩>} 起 core，
 * core 参数经 {@code --supervisor} 透传链原样到达桩。断言面 = 指针文件内容 + supervisor
 * stdout（[supervisor] 事件行 + STUB_STDIN 回显）+ 进程退出码。
 *
 * <p>桩 jar 两个版本（manifest 不同：Implementation-Version / Ecat-Supervisor-Abi），sha256
 * 由本测试实算后编进 SWITCH 行。时间阈值走系统属性压小（boot 超时 3s、hb 陈旧 1.5s），
 * 每场景独立目录（指针 + 标记文件 + 日志），等待一律 Awaitility 有界等真事件，零 sleep。
 */
public class SupervisorSwitchSubprocessIT {

    private static final long TIMEOUT_SECONDS = 60;

    private static Path mainClasses;
    private static Path v1Jar;
    private static Path v2Jar;
    private static Path v2NeverbootJar;
    private static Path v2RollbackJar;
    private static Path v2Abi2Jar;
    private static String v2Sha;
    private static String v2NeverbootSha;
    private static String v2RollbackSha;
    private static String v2Abi2Sha;
    private static String javaExecutable;

    private final List<Process> liveSupervisors = new ArrayList<>();
    private final List<File> sceneDirs = new ArrayList<>();

    // ---- 装配：双角色桩 jar ----

    @BeforeClass
    public static void buildStubJars() throws IOException {
        mainClasses = new File("target/classes").getAbsoluteFile().toPath();
        if (!Files.isDirectory(mainClasses.resolve("com/ecat/core/Supervisor"))) {
            throw new IllegalStateException("target/classes 缺 Supervisor 主类（先跑编译）");
        }
        v1Jar = buildStubJar("stub-v1.jar", "1.0.0", "1", null);
        v2Jar = buildStubJar("stub-v2.jar", "2.0.0", "1", null);
        v2NeverbootJar = buildStubJar("stub-v2-neverboot.jar", "2.0.0", "1", "neverboot");
        v2RollbackJar = buildStubJar("stub-v2-rollback.jar", "2.0.0", "1", "declare:UPGRADE_ROLLBACK:23:0");
        v2Abi2Jar = buildStubJar("stub-v2-abi2.jar", "2.0.0", "2", null);
        v2Sha = UpgradeSwitch.sha256Hex(v2Jar);
        v2NeverbootSha = UpgradeSwitch.sha256Hex(v2NeverbootJar);
        v2RollbackSha = UpgradeSwitch.sha256Hex(v2RollbackJar);
        v2Abi2Sha = UpgradeSwitch.sha256Hex(v2Abi2Jar);
        javaExecutable = System.getProperty("java.home") + File.separator + "bin" + File.separator
                + (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")
                        ? "java.exe" : "java");
        if (!new File(javaExecutable).isFile()) {
            throw new IllegalStateException("java 可执行不存在: " + javaExecutable);
        }
    }

    /** 双角色桩 jar：CoreStub（core 角色 Main-Class）+ Supervisor 全部实现类（supervisor 角色）。 */
    private static Path buildStubJar(String name, String implVersion, String abi,
            String stubBehaviorMode) throws IOException {
        File tempDir = new File(System.getProperty("java.io.tmpdir"));
        Path jar = new File(tempDir, "supervisor-switch-it-" + name).toPath();
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.MAIN_CLASS, CoreStub.class.getName());
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, implVersion);
        manifest.getMainAttributes().put(new Attributes.Name("Ecat-Supervisor-Abi"), abi);
        if (stubBehaviorMode != null) {
            manifest.getMainAttributes().put(new Attributes.Name("Ecat-Stub-Mode"), stubBehaviorMode);
        }
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar.toFile()), manifest)) {
            writeClass(out, CoreStub.class);
            copyClasses(out, mainClasses.resolve("com/ecat/core/Supervisor"),
                    "com/ecat/core/Supervisor");
            copyClasses(out, mainClasses.resolve("com/ecat/core/Supervisor/Protocol"),
                    "com/ecat/core/Supervisor/Protocol");
        }
        jar.toFile().deleteOnExit();
        return jar;
    }

    private static void copyClasses(JarOutputStream out, Path dir, String entryPrefix)
            throws IOException {
        try (DirectoryStream<Path> classes = Files.newDirectoryStream(dir, "*.class")) {
            for (Path classFile : classes) {
                out.putNextEntry(new JarEntry(entryPrefix + "/" + classFile.getFileName().toString()));
                out.write(Files.readAllBytes(classFile));
                out.closeEntry();
            }
        }
    }

    private static void writeClass(JarOutputStream out, Class<?> clazz) throws IOException {
        String entry = clazz.getName().replace('.', '/') + ".class";
        out.putNextEntry(new JarEntry(entry));
        InputStream in = clazz.getClassLoader().getResourceAsStream(entry);
        if (in == null) {
            throw new IOException("找不到类字节: " + entry);
        }
        byte[] buffer = new byte[8192];
        int read;
        while ((read = in.read(buffer)) > 0) {
            out.write(buffer, 0, read);
        }
        in.close();
        out.closeEntry();
    }

    @AfterClass
    public static void nothingToClean() {
        // 桩 jar 已 deleteOnExit；场景目录随各测试的断言完成后由 JVM 退出兜底清理
    }

    @After
    public void stopSupervisors() throws Exception {
        for (Process supervisor : liveSupervisors) {
            if (supervisor.isAlive()) {
                supervisor.destroy();
                if (!supervisor.waitFor(15, TimeUnit.SECONDS)) {
                    supervisor.destroyForcibly();
                }
            }
        }
        liveSupervisors.clear();
        for (File dir : sceneDirs) {
            deleteRecursively(dir);
        }
        sceneDirs.clear();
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
        file.delete();
    }

    // ---- 场景脚手架 ----

    /** 一套场景环境：独立目录 + 种子指针 + supervisor 子进程（真引导层全链）。 */
    private final class Scene {
        final File dir;
        Path pointer;
        final Path opts;
        final Path stdout;
        Process supervisor;

        Scene(String name, String seedCurrent, String seedVersion) throws IOException {
            dir = new File(System.getProperty("java.io.tmpdir"),
                    "sup-switch-" + name + "-" + System.nanoTime());
            if (!dir.mkdirs()) {
                throw new IOException("无法创建场景目录: " + dir);
            }
            sceneDirs.add(dir);
            pointer = dir.toPath().resolve("pointer.properties");
            opts = dir.toPath().resolve("core-java.opts");
            Files.write(opts, new byte[0]);
            stdout = dir.toPath().resolve("supervisor.out");
            SupervisorPointer seed = SupervisorPointer.fresh(pointer);
            seed.setCurrent(seedCurrent);
            seed.setCurrentVersion(seedVersion);
            seed.store();
        }

        /** 起 supervisor：core 参数（桩行为）经 --supervisor 透传链到达桩。 */
        void startSupervisor(String haltAt, String... coreArgs) throws IOException {
            List<String> command = new ArrayList<>(Arrays.asList(
                    javaExecutable, "-Xmx64m",
                    "-Decat.supervisor.pointer=" + pointer,
                    "-Decat.supervisor.hbStaleMs=1500",
                    "-Decat.supervisor.bootOkTimeoutMs=3000",
                    "-Decat.supervisor.stopTimeoutMs=5000",
                    "-Decat.supervisor.killGraceMs=300",
                    "-Decat.supervisor.pollIntervalMs=250",
                    "-Decat.supervisor.rollbackRetryBackoffMs=0,0,0"));
            if (haltAt != null && !haltAt.isEmpty()) {
                command.add("-Decat.supervisor.haltAt=" + haltAt);
            }
            command.addAll(Arrays.asList("-cp", mainClasses.toString(),
                    "com.ecat.core.EcatLauncher", "--supervisor"));
            command.addAll(Arrays.asList(coreArgs));
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(dir);
            builder.environment().put("ECAT_CORE_JAVA_OPTS_FILE", opts.toString());
            builder.redirectOutput(stdout.toFile());
            builder.redirectErrorStream(true);
            supervisor = builder.start();
            liveSupervisors.add(supervisor);
        }

        String logs() throws IOException {
            return new String(Files.readAllBytes(stdout), StandardCharsets.UTF_8);
        }

        SupervisorPointer pointerState() {
            return SupervisorPointer.load(pointer);
        }

        void awaitLog(String needle) {
            await("日志须出现: " + needle).atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .until(() -> logs().contains(needle));
        }

        void awaitPointerCurrent(String expected) {
            await("指针 current 须为 " + expected).atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .until(() -> expected.equals(pointerState().getCurrent()));
        }
    }

    private String switchArg(String marker, String targetJar, String sha, String version,
            String planId, int requiredAbi) {
        return "switch:" + marker + ":" + targetJar + ":" + sha + ":" + version + ":" + planId
                + ":" + requiredAbi;
    }

    private String v1Args(Scene scene, String planId, String targetJar, String sha, int requiredAbi) {
        return switchArg(scene.dir.toPath().resolve(planId + ".invalidated").toString(),
                targetJar, sha, "2.0.0", planId, requiredAbi);
    }

    // ---- 装配期回退阻断：重试耗尽退 0 等人工（退出码的自动化锁，防变异存活）----

    /** 目标换成无 supervisor 实现类的包 + 指针目录只读 → 续验按验证失败回退、落盘重试耗尽 →
     *  进程退出码必须为 0（退 1 会被 NSSM 无限重拉）且日志有 ROLLBACK_BLOCKED 行。 */
    @Test
    public void s6_assemblyRollbackBlockedExitsZeroWithRollbackBlockedLine() throws Exception {
        Scene scene = new Scene("s6asm", v1Jar.toAbsolutePath().normalize().toString(), "1.0.0");
        // 指针放进启动前就只读的子目录（stdout 重定向文件留外层）：落盘必败不靠时序竞速
        // （种子先在可写态落盘，随后目录转只读）
        Path readOnlyDir = scene.dir.toPath().resolve("ro-pointer");
        Files.createDirectories(readOnlyDir);
        scene.pointer = readOnlyDir.resolve("pointer.properties");
        // 自定义指针现场：current=无实现类的包、previous=v1（回退有对象）、VERIFYING+档案三键
        Path noImplJar = buildManifestOnlyJar("target-no-impl.jar", "2.0.0");
        SupervisorPointer seed = SupervisorPointer.fresh(scene.pointer);
        seed.setCurrent(noImplJar.toAbsolutePath().normalize().toString());
        seed.setCurrentVersion("2.0.0");
        seed.setPrevious(v1Jar.toAbsolutePath().normalize().toString());
        seed.setPreviousVersion("1.0.0");
        seed.setSwitchState(SupervisorPointer.SWITCH_STATE_VERIFYING);
        seed.setSwitchTargetVersion("2.0.0");
        seed.setSwitchPlanId("plan-s6asm");
        seed.setSwitchTargetSha256(
                "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        seed.setStartSeq(5);
        seed.store();
        Files.setPosixFilePermissions(readOnlyDir,
                EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_EXECUTE));

        Set<PosixFilePermission> originalPerms =
                Files.getPosixFilePermissions(scene.dir.toPath());
        try {
            scene.startSupervisor(null, "hb=100", "boot=100");

            await("supervisor 以 0 退出（等人工）").atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                    .until(() -> !scene.supervisor.isAlive());
            assertEquals("装配期回退阻断必须退 0（退 1 会被 NSSM 无限重拉）", 0,
                    scene.supervisor.exitValue());
            scene.awaitLog("ROLLBACK_BLOCKED");
            SupervisorPointer pointer = scene.pointerState();
            assertTrue("指针原样（仍指向失败目标，等待人工）", pointer.isVerifying()
                    && noImplJar.toAbsolutePath().normalize().toString().equals(pointer.getCurrent()));
        } finally {
            // 子目录的只读先还原，@After 的场景目录递归删除才能自回收（否则 /tmp 残留）
            Files.setPosixFilePermissions(readOnlyDir,
                    EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE,
                            PosixFilePermission.OWNER_EXECUTE));
            Files.setPosixFilePermissions(scene.dir.toPath(), originalPerms);
        }
    }

    /** 只有 manifest 的最小 jar（无任何类）：supervisor 实现类加载必败的对抗形态。 */
    private static Path buildManifestOnlyJar(String name, String implVersion) throws IOException {
        Path jar = new File(System.getProperty("java.io.tmpdir"),
                "supervisor-switch-it-" + name).toPath();
        java.util.jar.Manifest manifest = new java.util.jar.Manifest();
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(java.util.jar.Attributes.Name.IMPLEMENTATION_VERSION, implVersion);
        try (JarOutputStream out = new JarOutputStream(new FileOutputStream(jar.toFile()), manifest)) {
            out.putNextEntry(new JarEntry("placeholder.txt"));
            out.write("no impl".getBytes(StandardCharsets.UTF_8));
            out.closeEntry();
        }
        jar.toFile().deleteOnExit();
        return jar;
    }

    // ---- S1：v1→v2 成功（指针翻转、BOOT_OK=v2、继续监管、状态清空、loop 不退出）----

    @Test
    public void s1_switchSuccessFlipsPointerAndKeepsSupervising() throws Exception {
        Scene scene = new Scene("s1", v1Jar.toAbsolutePath().normalize().toString(), "1.0.0");
        scene.startSupervisor(null, "hb=100", "boot=100",
                v1Args(scene, "plan-s1", v2Jar.toAbsolutePath().normalize().toString(), v2Sha, 1));

        scene.awaitPointerCurrent(v2Jar.toAbsolutePath().normalize().toString());
        await("验证成功后 switch 状态必须清空").atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .until(() -> !scene.pointerState().isVerifying()
                        && scene.pointerState().getBootOkSeq() >= 1);
        assertEquals("previous 留档", v1Jar.toAbsolutePath().normalize().toString(),
                scene.pointerState().getPrevious());
        scene.awaitLog("切换：指针已翻转");
        scene.awaitLog("切换验证成功");
        scene.awaitLog("BOOT_OK runId=");
        assertTrue("验证成功的 BOOT_OK 必须是新版本", scene.logs().contains("version=2.0.0"));
        assertTrue("继续监管 = supervisor 不退出也不让位", scene.logs().contains("继续监管新核"));
        await("验证成功后 supervisor 必须仍存活（监管已在跑的新核）")
                .during(2, TimeUnit.SECONDS).atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .until(scene.supervisor::isAlive);
    }

    // ---- S2：v2 永不 BOOT_OK → 回退 → v1 重起且收到 CONTEXT 行 → 指针回到 v1 ----

    @Test
    public void s2_verifyTimeoutRollsBackAndOldCoreGetsContextLine() throws Exception {
        Scene scene = new Scene("s2", v1Jar.toAbsolutePath().normalize().toString(), "1.0.0");
        scene.startSupervisor(null, "hb=100", "boot=100",
                v1Args(scene, "plan-s2", v2NeverbootJar.toAbsolutePath().normalize().toString(),
                        v2NeverbootSha, 1));

        scene.awaitPointerCurrent(v1Jar.toAbsolutePath().normalize().toString());
        await("回退后 previous 必须清空且 switch 状态清空").atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .until(() -> scene.pointerState().getPrevious() == null
                        && !scene.pointerState().isVerifying());
        scene.awaitLog("新核在验证期间终止（BOOT_TIMEOUT）");
        scene.awaitLog("已向核 stdin 写入启动上下文");
        scene.awaitLog("STUB_STDIN:CONTEXT lastSwitch=FAILED planId=plan-s2");
        // 旧核第二化身收到 CONTEXT → 计划作废（标记文件）→ 常驻；指针稳定在 v1
        await("旧核必须收到作废告知后放弃升级计划").atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .until(() -> scene.logs().contains("already invalidated"));
        assertTrue(scene.supervisor.isAlive());
    }

    // ---- S3：requiredAbi=2 > 1 → 验证成功后返回 75 ----

    @Test
    public void s3_higherRequiredAbiExits75AfterSuccessfulVerify() throws Exception {
        Scene scene = new Scene("s3", v1Jar.toAbsolutePath().normalize().toString(), "1.0.0");
        scene.startSupervisor(null, "hb=100", "boot=100",
                v1Args(scene, "plan-s3", v2Abi2Jar.toAbsolutePath().normalize().toString(),
                        v2Abi2Sha, 2));

        scene.awaitLog("新核要求 supervisor ABI 2 > 本实现 1");
        await("supervisor 必须以 75 退出交壳重拉").atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .until(() -> !scene.supervisor.isAlive());
        assertEquals(75, scene.supervisor.exitValue());
        assertFalsePointerVerifying(scene);
    }

    private void assertFalsePointerVerifying(Scene scene) {
        await().atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS).until(() -> !scene.pointerState().isVerifying());
        assertEquals("成功后计划档案留存（回退对账用）", "plan-s3", scene.pointerState().getSwitchPlanId());
    }

    // ---- S4：haltAt=SWITCH_AFTER_FLIP 第一个实例 halt → 第二个实例启动续验成功 ----

    @Test
    public void s4_haltAtSwitchAfterFlipIsResumedBySecondInstance() throws Exception {
        Scene scene = new Scene("s4", v1Jar.toAbsolutePath().normalize().toString(), "1.0.0");
        scene.startSupervisor("SWITCH_AFTER_FLIP", "hb=100", "boot=100",
                v1Args(scene, "plan-s4", v2Jar.toAbsolutePath().normalize().toString(), v2Sha, 1));

        await("第一实例必须在翻转后 halt(70)").atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .until(() -> !scene.supervisor.isAlive());
        assertEquals(70, scene.supervisor.exitValue());
        assertTrue("缝命中时指针必须已翻到 v2 且停在 VERIFYING",
                scene.pointerState().isVerifying()
                        && v2Jar.toAbsolutePath().normalize().toString()
                                .equals(scene.pointerState().getCurrent()));

        // 第二实例（无 haltAt）：启动续验 → 验证成功 → 继续监管
        scene.startSupervisor(null, "hb=100", "boot=100",
                v1Args(scene, "plan-s4", v2Jar.toAbsolutePath().normalize().toString(), v2Sha, 1));
        scene.awaitLog("启动续验：指针 switchState=VERIFYING");
        scene.awaitLog("切换验证成功");
        await().atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS).until(() ->
                !scene.pointerState().isVerifying()
                        && v2Jar.toAbsolutePath().normalize().toString()
                                .equals(scene.pointerState().getCurrent()));
        assertTrue(scene.supervisor.isAlive());
    }

    // ---- S5：新核宣告 UPGRADE_ROLLBACK → 回退 ----

    @Test
    public void s5_upgradeRollbackDeclarationRollsBackToPrevious() throws Exception {
        Scene scene = new Scene("s5", v1Jar.toAbsolutePath().normalize().toString(), "1.0.0");
        // poll=250 与 supervisor 侧 pollIntervalMs 同源：declare 模式桩的 BOOT_OK 可见窗按它推导
        scene.startSupervisor(null, "hb=100", "boot=100", "poll=250",
                v1Args(scene, "plan-s5", v2RollbackJar.toAbsolutePath().normalize().toString(),
                        v2RollbackSha, 1));

        scene.awaitPointerCurrent(v1Jar.toAbsolutePath().normalize().toString());
        await().atMost(TIMEOUT_SECONDS, TimeUnit.SECONDS).until(() ->
                scene.pointerState().getPrevious() == null && !scene.pointerState().isVerifying());
        scene.awaitLog("新核自判不可用（UPGRADE_ROLLBACK），执行回退");
        scene.awaitLog("STUB_STDIN:CONTEXT lastSwitch=FAILED planId=plan-s5");
        assertTrue("回退后旧核（第二化身，计划作废）必须常驻", scene.supervisor.isAlive());
    }
}
