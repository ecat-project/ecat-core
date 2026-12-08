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

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.Map;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import com.ecat.core.EcatCore;
import com.ecat.core.State.StateManager;

/**
 * integrations.yml 脏 schema 边界：坐标条目为非 Map 标量时的现状口径。
 * add 是唯一先经 {@code IntegrationStatusQuery.isPresent}（instanceof 判定把标量视为
 * 未登记而放行）再经 {@code integrationsEntry}（强转 Map）的公开通路——标量条目在
 * 强转处抛 {@link ClassCastException}，脏 yml 当场暴露给调用方而非被静默吞成
 * 「集成不存在」。enable/disable/remove/upgrade 的路径前置 statusOf（标量在状态查询
 * 处先抛），本用例只钉 add 这一条到达点。
 */
public class IntegrationNonMapEntryBoundaryTest {

    private File testDir;
    private String originalUserHome;
    private IntegrationManager manager;

    @Before
    public void setUp() throws Exception {
        testDir = new File("target", ".ecat-im-nonmap-boundary");
        deleteRecursively(testDir);
        assertTrue("测试目录创建失败: " + testDir, testDir.mkdirs() || testDir.isDirectory());

        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", testDir.getAbsolutePath());

        // 预置脏文档：YAML 语法合法、坐标条目是标量字符串（schema 非法）
        File ymlFile = new File(testDir, "core/integrations.yml");
        Files.createDirectories(ymlFile.getParentFile().toPath());
        Files.write(ymlFile.toPath(),
            ("version: '4.0'\nintegrations:\n  \"com.ecat:alpha\": \"not-a-map\"\n")
                .getBytes(StandardCharsets.UTF_8));

        manager = new IntegrationManager(Mockito.mock(EcatCore.class),
            Mockito.mock(IntegrationRegistry.class), Mockito.mock(StateManager.class),
            ymlFile.getAbsolutePath(),
            new File(testDir, "integrations/items/%s.yml").getAbsolutePath());
    }

    @After
    public void tearDown() {
        System.setProperty("user.home", originalUserHome);
    }

    /**
     * add 对标量条目：isPresent 放行（instanceof Map 不成立视为未登记）→ 三标识齐全 →
     * jar 存在 → 取条目强转处抛 ClassCastException。取条目处若改为「非 Map 返回空 map
     * 静默吞掉」，本用例红（弱化变异的常驻负向自检）。
     */
    @Test
    public void addWithNonMapScalarEntryThrowsClassCastException() throws Exception {
        stageJarFile();
        Map<String, Object> gav = new HashMap<String, Object>();
        gav.put("groupId", "com.ecat");
        gav.put("artifactId", "alpha");
        gav.put("version", "1.0.0");

        try {
            manager.addIntegration("com.ecat:alpha", gav);
            fail("脏 yml（坐标条目为非 Map 标量）应在取条目强转处抛 ClassCastException（现状口径）");
        } catch (ClassCastException expected) {
            // 现状钉住：脏 schema 当场暴露，不静默降级
        }
    }

    /** 在 user.home 下的 m2 仓库布局造一个只含 ecat-config.yml 的 jar，过 add 的 jar 存在性校验。 */
    private void stageJarFile() throws IOException {
        File jarFile = new File(testDir,
            ".m2/repository/com/ecat/alpha/1.0.0/alpha-1.0.0.jar");
        assertTrue("jar 父目录创建失败", jarFile.getParentFile().mkdirs() || jarFile.getParentFile().isDirectory());
        try (JarOutputStream jarOut = new JarOutputStream(new FileOutputStream(jarFile))) {
            jarOut.putNextEntry(new JarEntry("ecat-config.yml"));
            jarOut.write("requires_core: \"^4.0.0\"\n".getBytes(StandardCharsets.UTF_8));
            jarOut.closeEntry();
        }
    }

    private static void deleteRecursively(File dir) throws IOException {
        if (!dir.exists()) {
            return;
        }
        File[] children = dir.listFiles();
        if (children != null) {
            for (File child : children) {
                deleteRecursively(child);
            }
        }
        Files.delete(dir.toPath());
    }
}
