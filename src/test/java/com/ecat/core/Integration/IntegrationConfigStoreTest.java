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

import com.ecat.core.Utils.YamlAtomicFileWriter;

import org.junit.After;
import org.junit.Assume;
import org.junit.Before;
import org.junit.Test;
import org.mockito.MockedStatic;
import org.mockito.Mockito;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

/**
 * IntegrationConfigStore 失败路径契约测试：按现状钉住读/写失败态的吞抛边界
 * 与缓存可观测状态，逐条配生产变异自证有牙（变异记录见重构验证报告对应节）。
 *
 * <p>钉住的契约（按现状代码实测钉住；与设计 §2.3 契约表的出入见重构验证报告）：
 * <ul>
 *   <li><b>读期 IO 失败</b>（路径是目录：Linux open 目录成功、read 才 EISDIR，SnakeYAML 把
 *       读失败包成 {@code YAMLException} 上抛）：<b>现状是抛不是空 map</b>；失败结果不落缓存
 *       （下一次读重新解析、再抛）。【12-08 契约修正，评审 S4】契约表状态②的「打开期
 *       IO 失败→空 map」与此并非同一形态：目录的失败发生在 read 期（落状态④逃逸通道，
 *       且是 Linux 特有语义——Windows 打开目录即打开期失败，见 C2 平台守卫），状态②本身
 *       已用 mockStatic(Files) 用例单独钉住（见「打开期 IO 失败」两条）。</li>
 *   <li><b>打开期 IO 失败（契约表状态②，评审 S1 补钉）</b>：newInputStream 抛普通
 *       IOException → 不抛、返回<b>不含 integrations 键的空 map</b>、解析计数不增；
 *       FileSystemException（AccessDeniedException）→ 3 轮瞬态重试穷尽后同态且不建空文件。
 *       构造手法：{@code mockStatic(Files.class, CALLS_REAL_METHODS)} 只替身 newInputStream
 *       一个调用，其余 Files 方法走真实实现（mockito-inline 4.11.0 内联 mock maker 支持；
 *       默认 RETURNS_DEFAULTS 会让 readAttributes 返 null → NPE，必须显式 CALLS_REAL_METHODS）。</li>
 *   <li><b>首启建文件失败</b>（文件名超长 ENAMETOOLONG：exists=false 走首启分支，
 *       {@code createNewFile} 抛 IOException）：{@code RuntimeException("创建配置文件失败…")}
 *       上抛（契约表状态④）。注：自指符号链接走不到此路径——createNewFile 对已存在
 *       链接返回 false 静默跳过、load 返回空 map（实测现状，报告记录，不钉）。</li>
 *   <li><b>yml 畸形</b>：SnakeYAML {@code YAMLException} 上抛；失败结果不落缓存。</li>
 *   <li><b>根非 Map</b>：泛型强转 {@code ClassCastException} 上抛。</li>
 *   <li><b>写盘失败</b>（{@code saveIntegrationConfig} 与 {@code updateIntegrationsConfig}
 *       共用同一 catch 实现）：只记日志<b>不抛</b>、磁盘保持旧完整内容、读缓存废弃
 *       （下一次读重解析而非吃写前内存快照）。</li>
 * </ul>
 *
 * <p>断言纪律：以返回值 / 抛出类型 / {@code configParseCount}（缓存命中的可观测代理）为主；
 * 日志行不做断言（ErrorRateLimitFilter 限频会使 ListAppender 随机漏报 WARN/ERROR）。
 * IO 失败构造用「路径是目录 / 文件名超长」手法或 mockStatic 只替身一个 Files 调用，均与
 * 用户身份无关（禁权限位注入——云端 root 下无效）。
 *
 * @author coffee
 */
public class IntegrationConfigStoreTest {

    private static final String SEEDED_YML = "version: \"4.0\"\n"
        + "integrations:\n"
        + "  com.ecat:seeded:\n"
        + "    groupId: com.ecat\n"
        + "    artifactId: seeded\n"
        + "    version: \"1.0.0\"\n"
        + "    enabled: true\n"
        + "    state: RUNNING\n";

    private File testDir;
    private File configFile;

    @Before
    public void setUp() throws Exception {
        testDir = new File("target", ".ecat-config-store-failure");
        deleteRecursively(testDir);
        assertTrue("测试目录创建失败: " + testDir, testDir.mkdirs() || testDir.exists());
        configFile = new File(testDir, "core/integrations.yml");
        assertTrue(configFile.getParentFile().mkdirs() || configFile.getParentFile().exists());
    }

    @After
    public void tearDown() throws Exception {
        deleteRecursively(testDir);
    }

    // ==================== ① 读期 IO 失败（路径是个目录） ====================

    /**
     * integrations.yml 路径上是目录：Linux 下 open(O_RDONLY) 对目录成功、首次 read 才
     * EISDIR——SnakeYAML 把读期 IOException 包装成 {@code YAMLException} 上抛（读失败与
     * 畸形 yml 同通道，均落 parse 块逃逸集合）。按现状钉：抛、计数已增、结果不落缓存
     * （第二次读重新解析、再抛），磁盘零写副作用（目录仍是目录）。
     */
    @Test
    public void readFailureOnDirectoryPath_yamlExceptionEscapes_andDoesNotPoisonCache() throws Exception {
        // 评审 C2（采纳）：本用例钉的是 Linux 特有形态——Windows 打开目录按 JDK
        // WindowsChannelFactory 语义是打开期 AccessDeniedException（归契约表状态②通道），
        // 与本用例断言相反；未在 Windows 实测，先按平台短路，有 Windows 实测证据后再
        // 升级为按 OS 两套断言。
        Assume.assumeTrue("Linux 特有形态（Windows 打开目录=打开期 FileSystemException，归状态②）",
            !System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("windows"));
        assertTrue("前置：目标路径置为目录", configFile.mkdirs());

        IntegrationConfigStore store = newStore();

        assertThrows("读期 IO 失败现状=SnakeYAML 包装 YAMLException 上抛（非空 map）",
            YAMLException.class, store::loadIntegrationsConfig);
        assertEquals("读失败发生在解析计数之后，计数 +1", 1L, store.configParseCount.get());

        assertThrows("失败结果不落缓存：第二次读重新解析、再抛", YAMLException.class,
            store::loadIntegrationsConfig);
        assertEquals("第二次读仍走完整解析（若吃缓存则计数不变）", 2L, store.configParseCount.get());
        assertTrue("磁盘零写副作用：目录未被替换/清空", configFile.isDirectory());
    }

    // ==================== ①-b 首启建文件失败（文件名超长） ====================

    /**
     * 文件名超长（>255 字节，ENAMETOOLONG）：{@code exists()=false} → 走「真首启」分支 →
     * {@code createEmptyConfigFile} 的 {@code createNewFile} 抛 IOException → 现状重抛
     * {@code RuntimeException("创建配置文件失败…")}（契约表状态④：建文件 IO 失败上抛，
     * L3216）；建文件发生在解析之前，解析计数不增。
     */
    @Test
    public void firstBootCreateFailure_runtimeExceptionEscapes() throws Exception {
        char[] filler = new char[300];
        java.util.Arrays.fill(filler, 'a');
        File longNamed = new File(new File(testDir, "core"), new String(filler) + ".yml");

        IntegrationConfigStore store = new IntegrationConfigStore(longNamed.getAbsolutePath(),
            new File(testDir, "integrations/%s.yml").getAbsolutePath());

        RuntimeException ex = assertThrows("首启建文件失败现状=RuntimeException 上抛",
            RuntimeException.class, store::loadIntegrationsConfig);
        assertTrue("异常点名建文件失败: " + ex.getMessage(),
            ex.getMessage() != null && ex.getMessage().contains("创建配置文件失败"));
        assertEquals("建文件在解析之前，解析计数不增", 0L, store.configParseCount.get());
    }

    // ==================== ② 打开期 IO 失败（契约表状态②，评审 S1） ====================

    /**
     * 契约表状态②：打开期 IO 失败 → log.error + 返回<b>不含 integrations 键的空 map</b>、
     * 不上抛。构造手法（评审 S1）：mockStatic 只替身 newInputStream 一个调用
     * 抛普通 IOException，其余 Files 方法（readAttributes 等）走真实实现——与用户身份无关；
     * 普通 IOException 落 {@code catch (IOException)} 直返（不走瞬态重试）。自证：把该 catch
     * 的「返空」变异为「上抛」时本用例必红（MUT-S1a）。
     */
    @Test
    public void openPhaseIoFailure_returnsEmptyMapWithoutIntegrationsKey_noParseConsumed() throws Exception {
        seed(SEEDED_YML);
        IntegrationConfigStore store = newStore();
        String diskBefore = readDisk();

        try (MockedStatic<Files> files = Mockito.mockStatic(Files.class, Mockito.CALLS_REAL_METHODS)) {
            // 替身参数必须与生产调用同形：生产 new File(注入的绝对路径).toPath()——
            // 用相对 Path 当参数会因 Path.equals 不等而拦截不命中（首跑实测教训）
            files.when(() -> Files.newInputStream(new File(configFile.getAbsolutePath()).toPath()))
                .thenThrow(new IOException("注入打开期 IO 失败（契约表状态②）"));

            Map<String, Map<String, Object>> result = store.loadIntegrationsConfig();

            assertNotNull("打开期 IO 失败现状=不抛（log.error + 返空 map）", result);
            assertFalse("返回空 map 不含 integrations 键（与「零集成声明」形态可区分：键不在）",
                result.containsKey("integrations"));
            assertTrue("返回确为空 map", result.isEmpty());
            assertEquals("打开发生在解析之前，解析计数不增", 0L, store.configParseCount.get());
        }
        assertEquals("磁盘零副作用：文件内容保持原样", diskBefore, readDisk());
    }

    /**
     * 契约表状态②的穷尽形态：打开期 {@code FileSystemException}（权限拒绝/共享冲突）连续
     * 3 轮落 {@code catch (FileSystemException)} 瞬态重试 → 穷尽后 log.error + 同样返「不含
     * integrations 键的空 map」、不抛、<b>不建空文件</b>（防把可读故障转成「空配置+空文件」
     * 落盘扩散）。同 ②-a 的 mockStatic 手法；自证：把穷尽段的「返空」变异为「上抛」时
     * 本用例必红（MUT-S1b）。
     */
    @Test
    public void openPhaseFileSystemException_exhaustedRetries_returnEmptyMapWithoutIntegrationsKey_fileNotRebuilt() throws Exception {
        seed(SEEDED_YML);
        IntegrationConfigStore store = newStore();
        String diskBefore = readDisk();

        try (MockedStatic<Files> files = Mockito.mockStatic(Files.class, Mockito.CALLS_REAL_METHODS)) {
            // 同 ②-a：替身参数用与生产调用同形的绝对路径
            files.when(() -> Files.newInputStream(new File(configFile.getAbsolutePath()).toPath()))
                .thenThrow(new AccessDeniedException(configFile.getAbsolutePath()));

            Map<String, Map<String, Object>> result = store.loadIntegrationsConfig();

            assertNotNull("穷尽重试后现状=不抛（log.error + 返空 map）", result);
            assertFalse("穷尽态同样不含 integrations 键", result.containsKey("integrations"));
            assertTrue("穷尽态返回确为空 map", result.isEmpty());
            assertEquals("三次尝试都败在打开，解析计数不增", 0L, store.configParseCount.get());
        }
        assertEquals("穷尽态不建空文件：磁盘保持原内容", diskBefore, readDisk());
    }

    // ==================== ② yml 畸形 → YAMLException 上抛 ====================

    @Test
    public void malformedYml_yamlExceptionEscapes_andDoesNotPoisonCache() throws Exception {
        seed("version: \"4.0\"\nintegrations: [unclosed");

        IntegrationConfigStore store = newStore();

        assertThrows("畸形 yml 按 SnakeYAML YAMLException（RuntimeException）上抛，不吞成空配置",
            YAMLException.class, store::loadIntegrationsConfig);
        assertEquals("解析已发生，计数 +1", 1L, store.configParseCount.get());

        // 失败结果不落缓存：下一次读重新解析、再抛（计数再增），不吃任何陈旧快照
        assertThrows(YAMLException.class, store::loadIntegrationsConfig);
        assertEquals("畸形结果未入缓存（否则第二次读命中不再计数）", 2L, store.configParseCount.get());
    }

    // ==================== ③ 根非 Map → ClassCastException 上抛 ====================

    @Test
    public void nonMapRoot_classCastExceptionEscapes() throws Exception {
        seed("- just\n- a\n- list\n");

        IntegrationConfigStore store = newStore();

        assertThrows("根节点是列表时泛型强转 ClassCastException 上抛（fail-closed，不吞）",
            ClassCastException.class, store::loadIntegrationsConfig);
        assertEquals("强转失败前解析计数已增（解析本身成功）", 1L, store.configParseCount.get());
    }

    // ==================== ④ saveIntegrationConfig 写失败 ====================

    @Test
    public void saveWriteFailure_swallowed_diskKeepsOld_cacheDiscarded() throws Exception {
        seed(SEEDED_YML);
        IntegrationConfigStore store = failingWriterStore();

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("groupId", "com.ecat");
        entry.put("artifactId", "newcomer");
        entry.put("version", "1.0.0");
        entry.put("enabled", true);

        store.saveIntegrationConfig("com.ecat:newcomer", entry);   // 不抛=写失败只记日志

        String disk = readDisk();
        assertTrue("磁盘保持旧完整内容", disk.contains("com.ecat:seeded"));
        assertFalse("写失败不得落盘新条目", disk.contains("com.ecat:newcomer"));

        assertEquals("save 内部 RMW load 已解析一次", 1L, store.configParseCount.get());
        Map<String, Map<String, Object>> after = store.loadIntegrationsConfig();
        assertEquals("写失败废缓存：下一次读重解析（计数再增）而非命中写前内存快照",
            2L, store.configParseCount.get());
        @SuppressWarnings("unchecked")
        Map<String, Object> integrations = (Map<String, Object>) after.get("integrations");
        assertTrue("重解析读回磁盘旧内容", integrations.containsKey("com.ecat:seeded"));
        assertFalse("读回内容不含未落盘的新条目", integrations.containsKey("com.ecat:newcomer"));
    }

    // ==================== ⑤ updateIntegrationsConfig 写失败 ====================

    /**
     * 与 ④ 共用同一 catch 与缓存处置实现（save 的写段即 update 本体）：同为「不抛 +
     * 废缓存 + 磁盘不变」；差异仅 save 会先经 RMW load（计数基线不同）。
     */
    @Test
    public void updateWriteFailure_swallowed_diskKeepsOld_cacheDiscarded() throws Exception {
        seed(SEEDED_YML);
        IntegrationConfigStore store = failingWriterStore();

        Map<String, Map<String, Object>> doc = new LinkedHashMap<>();
        Map<String, Object> integrations = new LinkedHashMap<>();
        integrations.put("com.ecat:replaced", new LinkedHashMap<>());
        doc.put("integrations", integrations);

        store.updateIntegrationsConfig(doc);   // 不抛=写失败只记日志

        assertFalse("写失败磁盘不变", readDisk().contains("com.ecat:replaced"));

        Map<String, Map<String, Object>> after = store.loadIntegrationsConfig();
        assertEquals("写失败废缓存：下一次读重解析（update 本身不 load，基线 0→1）",
            1L, store.configParseCount.get());
        @SuppressWarnings("unchecked")
        Map<String, Object> readBack = (Map<String, Object>) after.get("integrations");
        assertFalse("重解析读回磁盘旧内容，不含未落盘条目", readBack.containsKey("com.ecat:replaced"));
    }

    // ==================== FileStatStamp.sameAs 三字段合取（评审 S3） ====================

    /**
     * sameAs 三字段合取的必要性逐字段钉住：mtime、size、fileKey 任一不同都必须判不等。
     * FileStatStamp javadoc 声明 fileKey 是 Linux 原子替换的失效主信号（tmp+rename 必换
     * inode）、mtime/size 是 fileKey 不可用文件系统（Windows FAT 返 null）上的唯一信号
     * ——少比任一字段即在该信号面上把陈旧缓存当未变。单元级直断言（评审变异 R9a 少比
     * size / R9b 少比 fileKey 在此必红）；缓存命中路径的接线正确性由
     * IntegrationsYmlReadCacheTest 既有用例钉住，此处不重复盘面编排。
     */
    @Test
    public void fileStatStampSameAs_requiresAllThreeFieldsConjunct() {
        IntegrationConfigStore.FileStatStamp base =
            new IntegrationConfigStore.FileStatStamp(1000L, 42L, "inode:7");

        assertTrue("三字段全等 → 同一文件", base.sameAs(
            new IntegrationConfigStore.FileStatStamp(1000L, 42L, "inode:7")));
        assertFalse("other=null 判不等（视为未变=false）", base.sameAs(null));
        assertFalse("mtime 不同 → 不等（fileKey 不可用文件系统的信号之一）", base.sameAs(
            new IntegrationConfigStore.FileStatStamp(1001L, 42L, "inode:7")));
        assertFalse("size 不同 → 不等（评审变异 R9a 少比 size 在此必红）", base.sameAs(
            new IntegrationConfigStore.FileStatStamp(1000L, 43L, "inode:7")));
        assertFalse("fileKey 不同 → 不等（原子替换换 inode 的主信号；评审变异 R9b 少比 fileKey 在此必红）",
            base.sameAs(new IntegrationConfigStore.FileStatStamp(1000L, 42L, "inode:8")));
    }

    // ==================== save 落盘 update 戳形态（评审 R6 / 设计附录 B15 既有缺陷钉现状） ====================

    /**
     * 落盘 update 戳的形态按现状钉住：saveIntegrationConfig 写 {@code new Date().toString()}
     * （英文 {@code EEE MMM dd HH:mm:ss zzz yyyy} 形态字符串）。设计附录 B15 记录的既有缺陷：
     * 读侧按 {@code yyyy-MM-dd HH:mm:ss} 解析恒失败——既有缺陷<b>钉现状不改</b>，不在本刀修。
     * 评审变异 R6（把戳改成毫秒数字串曾全绿）在此必红。
     */
    @Test
    public void saveIntegrationConfig_updateStampShapeIsDateToString() throws Exception {
        seed(SEEDED_YML);
        IntegrationConfigStore store = newStore();

        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("groupId", "com.ecat");
        entry.put("artifactId", "stamped");
        entry.put("version", "1.0.0");
        entry.put("enabled", true);

        store.saveIntegrationConfig("com.ecat:stamped", entry);

        Map<String, Object> node = readSavedNode("com.ecat:stamped");
        Object update = node.get("update");
        assertTrue("update 必须落为字符串（R6 毫秒数字串/Date 对象变异在此必红）: " + update,
            update instanceof String);
        String stamp = ((String) update).trim();
        assertTrue("update 形态=英文 Date.toString()（EEE MMM dd HH:mm:ss zzz yyyy；B15 既有缺陷钉现状）: "
                + stamp,
            stamp.matches("[A-Za-z]{3} [A-Za-z]{3} \\d{2} \\d{2}:\\d{2}:\\d{2} \\S+ \\d{4}"));
    }

    // ==================== 夹具 ====================

    private IntegrationConfigStore newStore() {
        return new IntegrationConfigStore(configFile.getAbsolutePath(),
            new File(testDir, "integrations/%s.yml").getAbsolutePath());
    }

    /** 注入「write 必抛 IOException」writer 的存储子类：④/⑤ 写失败态的构造手法。 */
    private IntegrationConfigStore failingWriterStore() {
        return new IntegrationConfigStore(configFile.getAbsolutePath(),
            new File(testDir, "integrations/%s.yml").getAbsolutePath()) {
            @Override
            YamlAtomicFileWriter newYamlAtomicFileWriter() {
                return new YamlAtomicFileWriter() {
                    @Override
                    public void write(Map<String, Object> doc, File targetFile) throws IOException {
                        throw new IOException("注入写失败（失败路径契约钉住）");
                    }
                };
            }
        };
    }

    private void seed(String content) throws Exception {
        Files.write(configFile.toPath(), content.getBytes(StandardCharsets.UTF_8));
    }

    private String readDisk() throws Exception {
        return new String(Files.readAllBytes(configFile.toPath()), StandardCharsets.UTF_8);
    }

    /** 读盘 yml → 取 integrations 下指定坐标节点（update 戳形态断言用）。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> readSavedNode(String coordinate) throws Exception {
        Yaml yaml = new Yaml();
        Map<String, Object> root = yaml.load(readDisk());
        Map<String, Object> integrations = (Map<String, Object>) root.get("integrations");
        return (Map<String, Object>) integrations.get(coordinate);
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
