/*
 * Copyright (c) 2026 ECAT Team
 */

package com.ecat.core.Upgrade;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 目标核 jar manifest 只读面：supervisorAbi 的宽松/严格两档语义——宽松档（B1 门用）缺失返回
 * null、非整数显式失败；严格档（校验期切换链用）缺失或非正整数都以带明确信息的 ISE 失败
 * （非法值在校验期拒绝，不拖到起核/回退才显形）。
 */
public class TargetJarManifestTest {

    @Rule
    public TemporaryFolder folder = new TemporaryFolder();

    @Test
    public void supervisorAbiReadsDeclaredValue() throws IOException {
        Path jar = stubJar("2");
        assertEquals(Integer.valueOf(2), TargetJarManifest.supervisorAbi(jar));
        assertEquals(2, TargetJarManifest.requiredSupervisorAbi(jar));
    }

    @Test
    public void supervisorAbiMissingReturnsNullButStrictVariantFails() throws IOException {
        Path jar = stubJar(null);
        assertNull("宽松档：缺失 = null（调用方按各自门语义处置）",
                TargetJarManifest.supervisorAbi(jar));
        try {
            TargetJarManifest.requiredSupervisorAbi(jar);
            fail("严格档：缺失必须显式失败");
        } catch (IllegalStateException e) {
            assertTrue("失败信息须点名属性与缺失语义: " + e.getMessage(),
                    e.getMessage().contains("Ecat-Supervisor-Abi") && e.getMessage().contains("缺失"));
        }
    }

    @Test
    public void requiredSupervisorAbiRejectsNonPositiveValues() throws IOException {
        for (String illegal : new String[] {"0", "-1", "abc"}) {
            Path jar = stubJar(illegal);
            try {
                TargetJarManifest.requiredSupervisorAbi(jar);
                fail("严格档必须拒绝非法值: \"" + illegal + "\"");
            } catch (IllegalStateException e) {
                assertTrue("失败信息须点名属性: " + e.getMessage(),
                        e.getMessage().contains("Ecat-Supervisor-Abi"));
            }
        }
    }

    /** 带 manifest 的最小 jar；abi 为 null 时不写该属性。 */
    private Path stubJar(String abi) throws IOException {
        Path jar = folder.newFile("stub-" + System.nanoTime() + ".jar").toPath();
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, "5.0.0");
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
}
