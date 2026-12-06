package com.ecat.core.Supervisor;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 指针驱动的启动规格（§4.5 每轮规格取自指针）与受护环境注入：forJar 的路径裁决与显式失败、
 * {@code ECAT_SUPERVISOR_ABI} 环境变量（§4.5 三档生效的告知通道）。
 */
public class PointerLaunchWiringTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void forJarBuildsCommandAroundGivenJar() throws IOException {
        java.nio.file.Path jar = folder.newFile("upgraded.jar").toPath();
        java.nio.file.Path opts = folder.newFile("custom.opts").toPath();
        Files.write(opts, Arrays.asList("-Xms8m", "# comment", "-Decat.mode=prod"), StandardCharsets.UTF_8);
        Map<String, String> env = new HashMap<>();
        env.put(CoreLaunchSpec.OPTS_FILE_ENV, opts.toString());

        CoreLaunchSpec spec = CoreLaunchSpec.forJar(jar, env);
        assertEquals("jar 必须取自指针（绝对规范化）", jar.toAbsolutePath().normalize().toString(),
                spec.getJar());
        assertTrue("命令以 -jar 指向该 jar: " + spec.command("run"),
                spec.command("run").containsAll(Arrays.asList("-jar", jar.toAbsolutePath().normalize().toString())));
        assertEquals("选项文件规则与 forCurrentJar 一字不差",
                Arrays.asList("-Xms8m", "-Decat.mode=prod"), spec.getJvmOptions());
    }

    @Test
    public void forJarRejectsMissingAndNonJarTargets() throws IOException {
        java.nio.file.Path ghost = folder.getRoot().toPath().resolve("ghost.jar");
        try {
            CoreLaunchSpec.forJar(ghost, Collections.<String, String>emptyMap());
            fail("指针指向不存在的 jar 必须显式炸");
        } catch (IllegalStateException expected) {
            assertTrue("原因必须带路径", expected.getMessage().contains("ghost.jar"));
        }
        java.nio.file.Path text = folder.newFile("readme.txt").toPath();
        try {
            CoreLaunchSpec.forJar(text, Collections.<String, String>emptyMap());
            fail("非 .jar 的 current 必须显式炸");
        } catch (IllegalStateException expected) {
            assertTrue(expected.getMessage().contains("不是 jar"));
        }
    }

    @Test
    public void supervisorEnvironmentCarriesAbiAndIdentity() {
        Map<String, String> env = new HashMap<>();
        CoreProcess.applySupervisorEnvironment(env, "run-123");
        assertEquals("1", env.get("ECAT_SUPERVISOR"));
        assertEquals("run-123", env.get("ECAT_RUN_ID"));
        assertEquals("ABI 告知 = §4.5 三档生效的标尺（新核据此判断要不要让 supervisor 让位）",
                String.valueOf(SupervisorMain.SUPERVISOR_ABI), env.get("ECAT_SUPERVISOR_ABI"));
    }

    @Test
    public void abiConstantIsDeclaredForManifestSync() {
        assertEquals("SUPERVISOR_ABI 与 pom 属性 ecat.supervisor.abi 同步修改（javadoc 契约）",
                1, SupervisorMain.SUPERVISOR_ABI);
    }

    @Test
    public void configNamespaceToleratesPointerPathProperty() {
        String saved = System.getProperty(SupervisorPointer.PATH_PROPERTY);
        System.setProperty(SupervisorPointer.PATH_PROPERTY, "/tmp/unused-pointer.properties");
        try {
            // -Decat.supervisor.pointer 是引导层/实现层的合法参数（§4.5）：严格未知键检查必须放行
            SupervisorConfig config = SupervisorConfig.fromSystemProperties();
            assertEquals(3, config.getMaxRestarts());
        } finally {
            if (saved == null) {
                System.clearProperty(SupervisorPointer.PATH_PROPERTY);
            } else {
                System.setProperty(SupervisorPointer.PATH_PROPERTY, saved);
            }
        }
    }
}
