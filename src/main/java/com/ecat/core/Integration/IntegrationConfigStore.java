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

import com.ecat.core.ConfigVersion;
import com.ecat.core.Utils.Log;
import com.ecat.core.Utils.LogFactory;
import com.ecat.core.Utils.YamlAtomicFileWriter;

import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystemException;
import java.nio.file.Files;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TimeZone;
import java.util.concurrent.atomic.AtomicLong;

/**
 * integrations.yml 与单集成 yml 的读写存储：
 * 两份 yml 路径、写-写互斥锁 + 缓存 miss 单飞锁（锁序恒为 configFileSync → configParseLock）、
 * stat 戳单槽读缓存、原子写共用件（经虚工厂注入）、两个 yml 的全部读写方法与私有 helper。
 * 两把锁、volatile 单槽缓存与 stat 戳必须留在同一个对象里——拆开即丢更新/死锁
 * （saveIntegrationConfig 的读-改-写全程持 configFileSync，其内部 load 取 configParseLock）。
 *
 * <p>包内可见、非 final：测试缝靠继承（子类覆写 {@link #newYamlAtomicFileWriter} 注入
 * Windows 替换形状 writer，或覆写写方法包一层写盘计数）。方法失败语义照迁移前代码，
 * 不新增吞异常或抛出。
 *
 * <p>logger 名从 IntegrationManager 变为本类名：迁入日志行的归属单元变了，为设计认可的
 * 显式例外（按名过滤方只到包级，logback 配置未点名 IntegrationManager）。
 */
class IntegrationConfigStore {

    private final String integrationsConfigPath;
    private final String integrationItemPath;

    private final Log log = LogFactory.getLogger(IntegrationConfigStore.class);

    /**
     * integrations.yml 写-写互斥锁：{@code updateIntegrationsConfig}（覆盖写）与
     * {@code saveIntegrationConfig}（读-改-写）经此串行化；{@code loadIntegrationsConfig}（纯读）不加锁
     * ——写方经 tmp+rename 原子替换，读者任意时刻打开的都是完整文件。
     *
     * <p>修并发写竞态：这些方法被 REST 线程（enable/disable/upgrade/add）并发调用，原先无任何互斥——
     * 并发「load 全量 → 内存改 → 覆盖写回」互相抹掉对方的键（丢更新），且读者在写者
     * 「已截断、未写完」窗口读到半截 YAML。低频操作（配置变更），单锁串行化无争用顾虑。
     * 独立锁对象而非 synchronized(this)：避免与本类其他 synchronized 区域（如有）互相影响。
     *
     * <p>包内可见：次序型并发测试经 System.identityHashCode 与 ThreadMXBean 观测锁的
     * 持有/等待关系（验锁序 fileSync → parseLock 无反转）。
     */
    final Object configFileSync = new Object();

    /**
     * integrations.yml 写盘共用件(tmp+回读验证+原子 rename,实体与写强度契约见
     * {@link YamlAtomicFileWriter})。字段初始化经虚工厂 {@link #newYamlAtomicFileWriter()}
     * 调用——子类覆写在构造期间即生效(注入 writer 无状态,不存在「未初始化子类
     * 状态被读」的次序陷阱)。
     */
    private final YamlAtomicFileWriter configYamlWriter = newYamlAtomicFileWriter();

    /**
     * 共用件工厂测试缝(包级非 private,虚方法分派):IntegrationsYmlWindowsReplaceShapeRedTest
     * 经子类覆写本工厂返回注入 Windows 替换形状的 writer。原「子类覆写
     * moveAtomicallyWithRetry」的注入路径随原子写实体外迁 YamlAtomicFileWriter 而改为
     * 工厂缝→writer 缝双虚分派,行为一致。
     */
    YamlAtomicFileWriter newYamlAtomicFileWriter() {
        return new YamlAtomicFileWriter();
    }

    // ==================== integrations.yml 读缓存（F6） ====================

    /**
     * 文件 stat 戳（mtime 毫秒 + 字节数 + fileKey/inode）：两戳相等视为文件未变。
     *
     * <p>选型（如实记录）：{@link BasicFileAttributes#fileKey()} 在 Linux（ext4 等）即 inode，
     * A4-2 写方的 tmp+rename 原子替换必然换 inode——即使新旧文件同毫秒同字节数也必然 miss，
     * 这是读缓存失效判定的主信号；mtime/size 是 fileKey 不可用文件系统（Windows FAT 返回 null）
     * 下的唯一信号。不持 FileChannel stamp 的原因：需要长开句柄，与「读者短开短关、写方随时 rename」
     * 的并发模型冲突（Windows 上还会阻塞 rename 重试路径）。
     *
     * <p>已知边界：fileKey 为 null 且 mtime 毫秒粒度内发生同字节数的外部替换，缓存不可见
     * （本进程写路径无此窗口——写后主动换新缓存，见 {@link #updateIntegrationsConfig}）。
     *
     * <p>包级静态嵌套类：配置读缓存与 Loader 的 jar 依赖缓存共用同一戳类型，
     * 单一归属本类，jar 缓存经 {@link IntegrationConfigStore#stampOf} 取戳。
     */
    static final class FileStatStamp {
        private final long lastModifiedMillis;
        private final long size;
        private final Object fileKey;

        FileStatStamp(long lastModifiedMillis, long size, Object fileKey) {
            this.lastModifiedMillis = lastModifiedMillis;
            this.size = size;
            this.fileKey = fileKey;
        }

        boolean sameAs(FileStatStamp other) {
            return other != null
                && lastModifiedMillis == other.lastModifiedMillis
                && size == other.size
                && Objects.equals(fileKey, other.fileKey);
        }
    }

    /** 读缓存单槽：配置路径 + stat 戳 + 解析快照（读出口一律深拷贝，调用方改坏不回流缓存）。 */
    private static final class ConfigReadCacheEntry {
        private final String path;
        private final FileStatStamp stamp;
        private final Map<String, Map<String, Object>> parsed;

        ConfigReadCacheEntry(String path, FileStatStamp stamp, Map<String, Map<String, Object>> parsed) {
            this.path = path;
            this.stamp = stamp;
            this.parsed = parsed;
        }
    }

    /** 最近一次 integrations.yml 解析快照（volatile 单槽；null = 无缓存）。 */
    private volatile ConfigReadCacheEntry configReadCache;

    /** miss 重解析 single-flight 锁：读命中路径无锁；锁序恒为 configFileSync → 本锁，无反转路径。
     *  包内可见：次序型并发测试经 System.identityHashCode 观测锁持有/等待（同 configFileSync）。 */
    final Object configParseLock = new Object();

    /** integrations.yml 实际 IO+解析次数（仅 miss 递增）：包内可见，单测断言缓存命中。 */
    final AtomicLong configParseCount = new AtomicLong();

    /**
     * 读文件 stat 戳。
     *
     * @return 戳；文件不存在/不可 stat 时返回 null（调用方按必然 miss 处理）
     */
    static FileStatStamp stampOf(File file) {
        try {
            BasicFileAttributes attrs = Files.readAttributes(file.toPath(), BasicFileAttributes.class);
            return new FileStatStamp(
                attrs.lastModifiedTime().toMillis(), attrs.size(), attrs.fileKey());
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * @param integrationsConfigPath integrations.yml 路径（门面 3 参构造传默认值、5 参构造注入测试路径）
     * @param integrationItemPath 单集成 yml 路径模板（{@code %s} = 集成名）
     */
    IntegrationConfigStore(String integrationsConfigPath, String integrationItemPath) {
        this.integrationsConfigPath = integrationsConfigPath;
        this.integrationItemPath = integrationItemPath;
    }

    // 加载完整配置（自动创建文件）。F6 读缓存：stat 戳未变直接返回解析快照的深拷贝，
    // 免去 14 个调用点（状态查询/enable/disable/add/remove/upgrade/findDependents 等）各自的重复 IO+解析。
    Map<String, Map<String, Object>> loadIntegrationsConfig() {
        // 无锁读取是安全的：写方（updateIntegrationsConfig）经 tmp+rename 原子替换，读者任意时刻
        // 打开的都是完整文件（旧版或新版），不存在「已截断、未写完」的中间态窗口。
        // 缓存命中返回的同样是完整旧版或新版的深拷贝，对外语义与重读磁盘一致。
        // 读方不加锁也避免紧循环读者（状态查询等）占住 configFileSync 使写方饥饿。
        // saveIntegrationConfig 的读-改-写原子性由其自身持锁保证（其内部的 load 调用发生在锁内）。
        //
        // Windows 替换窗口治理（bug-record-20260831）：上述「原子替换」前提在 Windows 不完全成立——
        // MoveFileEx(MOVEFILE_REPLACE_EXISTING) 原子性无契约（MSFT 确认 not always atomic），JDK 非原子
        // move 降级路径更是显式 DeleteFile+rename，目标路径存在瞬时不出现/不可开的窗口。旧实现把窗口内
        // 的「文件缺席/open 失败」当作「无配置」：返回空 map（读者静默撕裂）、建空文件（另一读者解析到
        // 空配置；且 createNewFile 命中窗口后 FileWriter 以截断模式打开写方刚替换完成的完整文件，
        // 把整份配置抹成 integrations:{}——写方后续基于空快照写回，键永久丢失。现行建空文件改用
        // Files.newBufferedWriter（显式 UTF-8），默认同为 CREATE+TRUNCATE_EXISTING，此窗口治理仍必要）。
        // 治理：缺席/不可开先与写方在 configFileSync 汇合再复检（见 existsWithNoWriterInFlight），
        // 窗口过境后重读；只有「无在飞写方且文件确不存在」（首启）才建空文件返回空 map。
        File configFile = new File(integrationsConfigPath);

        FileStatStamp stamp = stampOf(configFile);
        ConfigReadCacheEntry cached = configReadCache;
        if (isConfigCacheHit(cached, configFile, stamp)) {
            return deepCopyConfig(cached.parsed);
        }

        FileSystemException transientOpenFailure = null;
        for (int attempt = 0; attempt < 3; attempt++) {
            if (!configFile.exists() && !existsWithNoWriterInFlight(configFile)) {
                // 与写方汇合后文件仍不存在：真首启（无写方动过磁盘），保持既有语义——建空文件返回空 map。
                synchronized (configParseLock) {
                    configReadCache = null; // 文件不存在：废弃缓存，重建后的内容以下一次 miss 重解析为准
                }
                createEmptyConfigFile(configFile);
                return new HashMap<>();
            }
            // 此处文件在（或窗口刚过境已回来）——进入解析；解析仍可能撞上下一个写方的窗口，
            // 撞上则本轮作废，退到循环头重新汇合。

            synchronized (configParseLock) {
                // 锁内复核：等待期间并发 miss 可能已填充。
                stamp = stampOf(configFile);
                cached = configReadCache;
                if (isConfigCacheHit(cached, configFile, stamp)) {
                    return deepCopyConfig(cached.parsed);
                }

                // 锁内缺席不在锁内建空文件（可能是写方窗口）：退到循环头与写方汇合后重试。
                if (!configFile.exists()) {
                    continue;
                }

                // NIO 打开（Files.newInputStream）：Windows 上默认 share 含 FILE_SHARE_DELETE
                // （WindowsChannelFactory.Flags），读者持有句柄不再阻塞写方 rename——java.io 打开
                // 不带该标志（io_util_md.c winFileHandleOpen），会放大写方 move 的 AccessDenied 重试。
                try (InputStream inputStream = Files.newInputStream(configFile.toPath())) {
                    configParseCount.incrementAndGet();
                    Yaml yaml = new Yaml();
                    Map<String, Map<String, Object>> config = yaml.load(inputStream);
                    Map<String, Map<String, Object>> result = config != null ? config : new HashMap<>();
                    // parse 收口 fail-closed：root version 戳校验。本方法的全部调用方（boot 首读+
                    // 运行时状态/enable/add/remove 等）都经此一处取得配置——校验挂收口即全体同门，
                    // 任何读者都不基于不认识的格式行动，更不会把未来格式读-改-写回。唯一读期兼容
                    // 边界是 3.3 存量形态：无戳但必须有 integrations 根；空文件仍无豁免。
                    ConfigVersion.requireLoadable3x(result.get("version"), result.get("integrations"));
                    // 裸 `integrations:` 键（键在值 null，SnakeYAML 对裸键的产物）归一为空 map：
                    // 「带当前戳 + 零集成启用」是已证合法边界（手写最小面/峰值压测裁剪，
                    // bug-record-20261029-091900），而 getOrDefault 对键在值 null 返回存储的
                    // null 而非默认值，16 处调用点直接 entrySet 即 NPE。键缺席形态本就落
                    // getOrDefault 默认空 map——两形态在此对齐为同一「零集成声明」语义；
                    // 归一在版本门之后：3.3 无戳 + 空 root 的 fail-closed 拒绝不受影响。
                    if (result.get("integrations") == null) {
                        result.put("integrations", new HashMap<>());
                    }
                    // 解析前后 stat 一致 → 解析内容确属该戳，可入缓存；不一致说明解析期间文件被原子替换
                    // （读到的是旧或新的完整版本，仍正确），放弃缓存让下一次读重解析，杜绝「戳与内容错配」。
                    FileStatStamp after = stampOf(configFile);
                    if (after != null && after.sameAs(stamp)) {
                        configReadCache = new ConfigReadCacheEntry(configFile.getPath(), after, result);
                    }
                    return deepCopyConfig(result);
                } catch (FileSystemException e) {
                    // 目标缺席（NoSuchFile）或共享冲突（替换在飞）：瞬态窗口，退到循环头汇合重试。
                    transientOpenFailure = e;
                } catch (IOException e) {
                    log.error("读取配置文件失败: " + e.getMessage());
                    return new HashMap<>();
                }
            }
        }

        // 重试穷尽：多轮「汇合后仍撞窗口」在写方有界替换下不该发生，此态=真实 IO 故障
        // （文件不可开且非首启）——按既有 IO 失败语义记日志返空，不建空文件（防把可读故障
        // 转成「空配置+空文件」落盘扩散）。
        log.error("读取配置文件失败（替换窗口重试穷尽）: "
            + (transientOpenFailure != null ? transientOpenFailure.getMessage() : configFile.getPath()));
        return new HashMap<>();
    }

    /**
     * 与写方汇合后复检目标文件存在性：{@code true}=此刻文件在（完整的旧版或新版）。
     *
     * <p>integrations.yml 的替换只发生在写方 {@code configFileSync} 临界区内
     * （{@link #updateIntegrationsConfig} 的 tmp→target 替换全程持锁）——取到该锁即无在飞替换，
     * 「目标路径缺席」这一窗口态此刻必已消散：文件在=完整版本可读；文件不在=真缺失（首启，
     * 无写方动过磁盘）。这是 Windows 替换窗口（MoveFileEx 非契约原子/JDK 降级路径删除+重命名/
     * 杀毒过滤驱动放大）下区分「替换中」与「无配置」的唯一判据。
     *
     * <p>锁序约束：本方法获取 configFileSync，调用方不得已持有 configParseLock——
     * {@code saveIntegrationConfig} 持 configFileSync 调 {@code loadIntegrationsConfig} 取
     * configParseLock，反向嵌套会死锁（本方法在 load 的 parse 锁外调用；写方路径经可重入直接进入）。
     */
    private boolean existsWithNoWriterInFlight(File configFile) {
        synchronized (configFileSync) {
            return configFile.exists();
        }
    }

    /** 缓存命中判定：路径一致（防路径被多实例构造改写后串台）+ stat 戳一致。 */
    private static boolean isConfigCacheHit(ConfigReadCacheEntry cached, File configFile, FileStatStamp stamp) {
        return cached != null && stamp != null
            && cached.path.equals(configFile.getPath())
            && cached.stamp.sameAs(stamp);
    }

    /**
     * 深拷贝配置树（LinkedHashMap 保序，递归拷 Map/List，标量直传）。
     *
     * <p>缓存命中/未命中两路读出口共用：调用方拿到的是私有可变副本（与「每次重读磁盘」的既有
     * 语义一致——saveIntegrationConfig 等读改写路径直接在返回值上改），缓存内快照不被调用方污染。
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Object>> deepCopyConfig(Map<String, Map<String, Object>> source) {
        Map<String, Map<String, Object>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> entry : source.entrySet()) {
            // root 下除 integrations 块外还挂标量键（root version 戳），非 Map 值只深拷贝值树、
            // 不做强转——返回类型里 Map 的泛型实参本就是擦除下的类型虚构，标量键直传与解析读方视图一致。
            Object value = deepCopyValue(entry.getValue());
            if (value instanceof Map) {
                copy.put(entry.getKey(), (Map<String, Object>) value);
            } else {
                @SuppressWarnings({"unchecked", "rawtypes"})
                Map rawCopy = copy;
                rawCopy.put(entry.getKey(), value);
            }
        }
        return copy;
    }

    /** 递归拷贝 yml 值树：Map 拷为 LinkedHashMap、List 逐项拷、标量（String/Boolean/Number/Date）不可变直传。 */
    @SuppressWarnings("unchecked")
    private static Object deepCopyValue(Object value) {
        if (value instanceof Map) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<String, Object> entry : ((Map<String, Object>) value).entrySet()) {
                copy.put(entry.getKey(), deepCopyValue(entry.getValue()));
            }
            return copy;
        }
        if (value instanceof List) {
            List<Object> copy = new ArrayList<>();
            for (Object item : (List<?>) value) {
                copy.add(deepCopyValue(item));
            }
            return copy;
        }
        return value;
    }

    // 保存core/integrations.yml单个集成配置（追加模式）
    void saveIntegrationConfig(String integrationName, Map<String, Object> integrationConfig) {
        // 读-改-写全程持锁：原先三段（load 全量 → 内存改 → 覆盖写回）无互斥，
        // 两个并发 save 各基于旧快照写回，后写者抹掉先写者的键（丢更新）。
        // synchronized 可重入，内部对 load/update 的调用不产生自锁。
        synchronized (configFileSync) {
            Map<String, Map<String, Object>> fullConfig = loadIntegrationsConfig();

            // 初始化integrations节点
            Map<String, Object> integrationsNode = fullConfig.computeIfAbsent(
                "integrations", k -> new LinkedHashMap<>()
            );

            // 只保存必要的字段：
            // 1. 标识字段（用于定位 JAR 包）：groupId, artifactId, version
            // 2. 运行时状态：enabled, state, update, _deleted, pendingVersion
            // 不保存静态依赖（dependencies）等其他配置，这些从 JAR 包读取
            Map<String, Object> runtimeConfig = new LinkedHashMap<>();

            // 保存标识字段（用于定位 JAR 包）
            if (integrationConfig.containsKey("groupId")) {
                runtimeConfig.put("groupId", integrationConfig.get("groupId"));
            }
            if (integrationConfig.containsKey("artifactId")) {
                runtimeConfig.put("artifactId", integrationConfig.get("artifactId"));
            }
            if (integrationConfig.containsKey("version")) {
                runtimeConfig.put("version", integrationConfig.get("version"));
            }

            // 保存运行时状态
            if (integrationConfig.containsKey("enabled")) {
                runtimeConfig.put("enabled", integrationConfig.get("enabled"));
            }
            if (integrationConfig.containsKey("state")) {
                runtimeConfig.put("state", integrationConfig.get("state"));
            }
            if (integrationConfig.containsKey("pendingVersion")) {
                runtimeConfig.put("pendingVersion", integrationConfig.get("pendingVersion"));
            }
            if (integrationConfig.containsKey("_deleted")) {
                runtimeConfig.put("_deleted", integrationConfig.get("_deleted"));
            }

            // 添加时间戳
            runtimeConfig.put("update", new Date().toString());

            // 添加/更新集成配置
            integrationsNode.put(integrationName, runtimeConfig);

            // 写回文件
            updateIntegrationsConfig(fullConfig);
        }
    }

    // 覆盖更新core/integrations.yml完整配置
    void updateIntegrationsConfig(Map<String, Map<String, Object>> config) {
        synchronized (configFileSync) {
            File configFile = new File(integrationsConfigPath);

            // 确保文件存在（不存在则创建空文件）
            if (!configFile.exists()) {
                createEmptyConfigFile(configFile);
            }

            // 原子替换写(修并发写竞态的持久损坏)实体已外迁共用件 YamlAtomicFileWriter:
            // tmp→dump→flush→回读验证→原子 rename(带重试/降级),写强度契约与迁移前逐字一致;
            // 写-写互斥仍由本方法持有 configFileSync 承担(共用件无内置锁,锁语义零变化)。
            boolean written;
            try {
                // dump 侧始终带文件格式版本戳：包装新 map 而非改写入参（入参元素类型容不下
                // String 标量）；戳最后 put = 写侧权威——调用方结构若带着从别处快照来的旧戳，
                // 一律覆盖为当前值，覆盖写永不出无戳/旧戳文件。
                Map<String, Object> docToWrite = new LinkedHashMap<>();
                docToWrite.putAll(config);
                docToWrite.put("version", ConfigVersion.getVersion());
                configYamlWriter.write(docToWrite, configFile);
                written = true;
            } catch (IOException e) {
                log.error("写入配置文件失败: " + e.getMessage());   // 与迁移前行为等价:记日志不上抛
                written = false;
            }

            // 写后主动换新缓存：内容取刚写入的 config（深拷贝防调用方后续改动回流），stat 取自替换后的文件。
            // 好处一：写后读立即可见新配置（下一次读命中缓存而非重解析）；好处二：关闭本进程写路径的
            // 「同戳窗口」——即使环境 stat 粒度撞戳（同毫秒同字节数），缓存内容也已与磁盘一致。
            if (written) {
                FileStatStamp newStamp = stampOf(configFile);
                configReadCache = newStamp != null
                    ? new ConfigReadCacheEntry(configFile.getPath(), newStamp, deepCopyConfig(config))
                    : null; // 写后 stat 不到属异常态：废弃缓存，下次读以磁盘为准
            } else {
                configReadCache = null; // 写失败：磁盘终态未知，废弃缓存，下次读以磁盘为准
            }
        }
    }

    // 测试缝已迁:原 moveAtomicallyWithRetry 实体及其测试缝随原子写外迁共用件
    // YamlAtomicFileWriter(newYamlAtomicFileWriter 工厂缝+writer 虚分派承接),
    // 勿在此原位重刻,防考古误读。

    // 加载integrations/xx.yml单个集成的配置
    Map<String, Object> loadConfig(String integrationName) {
        String filePath = String.format(integrationItemPath, integrationName);
        try {
            Yaml yaml = new Yaml();
            return yaml.load(new FileInputStream(new File(filePath)));
        } catch (IOException e) {
            log.warn("读取{}集成配置失败: {}" , integrationName, e.getMessage());
            // 返回空配置
            return new HashMap<>();
        }
    }

    // 保存integrations/xx.yml单个集成的配置
    void saveConfig(String integrationName, Map<String, Object> config) {
        String filePath = String.format(integrationItemPath, integrationName);
        config.put("update", new Date());

        try (FileOutputStream fos = new FileOutputStream(new File(filePath));
            OutputStreamWriter writer = new OutputStreamWriter(fos, "UTF-8")) {

            // 配置YAML输出格式
            DumperOptions options = new DumperOptions();
            options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
            options.setPrettyFlow(true);
            options.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));  // 东八区

            Yaml yaml = new Yaml(options);
            yaml.dump(config, writer);
        } catch (IOException e) {
            log.error("保存集成配置失败: " + e.getMessage());
            throw new RuntimeException("保存集成配置失败: " + e.getMessage());
        }
    }

    // // 保存integrations/xx.yml单个集成的配置
    // void saveConfig(String integrationName, Map<String, Object> config) {
    //     String filePath = String.format(integrationItemPath, integrationName);
    //     config.put("update", new Date());
    //
    //     try (FileWriter writer = new FileWriter(new File(filePath))) {
    //         // 配置YAML输出格式为块格式（标准缩进）
    //         DumperOptions options = new DumperOptions();
    //         options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
    //         options.setPrettyFlow(true);
    //         // options.setTimeZone(TimeZone.getTimeZone("Asia/Shanghai"));  // 东八区
    //
    //         Yaml yaml = new Yaml(options);
    //         yaml.dump(config, writer);
    //     } catch (IOException e) {
    //         log.error(e.getStackTrace().toString());
    //         throw new RuntimeException("保存集成配置失败: " + e.getMessage());
    //     }
    // }

    /**
     * 添加或修改属性到YAML数据中（支持嵌套路径）
     * 例如：setProperty(config, "parent.child.key", "value")
     * @param config YAML数据Map
     * @param path 键路径，使用点号分隔嵌套层级
     * @param value 要设置的值
     */
    @SuppressWarnings("unchecked")
    void setProperty(Map<String, Object> config, String path, Object value) {
        if (config == null || path == null || path.isEmpty()) {
            return;
        }

        String[] pathParts = path.split("\\.");
        Map<String, Object> currentMap = config;

        // 遍历路径，创建嵌套Map结构
        for (int i = 0; i < pathParts.length - 1; i++) {
            String key = pathParts[i];
            Object existingValue = currentMap.get(key);

            // 如果当前节点不存在，创建新的Map
            if (existingValue == null) {
                Map<String, Object> newMap = new HashMap<>();
                currentMap.put(key, newMap);
                currentMap = newMap;
            }
            // 如果当前节点是Map，继续遍历
            else if (existingValue instanceof Map) {
                currentMap = (Map<String, Object>) existingValue;
            }
            // 如果当前节点不是Map，覆盖为新的Map（可能丢失原有数据）
            else {
                Map<String, Object> newMap = new HashMap<>();
                currentMap.put(key, newMap);
                currentMap = newMap;
            }
        }

        // 设置最终的键值对
        String finalKey = pathParts[pathParts.length - 1];
        currentMap.put(finalKey, value);
    }

    /**
     * 删除属性（支持嵌套路径），不会保存到yml文件
     * @param config YAML数据Map
     * @param path 要删除的键路径，例如 "asd.dds.test"
     * @return 是否成功删除
     *     * 如果路径不存在或正常删除，返回true
     *     * 如果路径中有任何节点不是Map类型，返回false
     */
    @SuppressWarnings("unchecked")
    boolean removeProperty(Map<String, Object> config, String path) {
        if (config == null || path == null || path.isEmpty()) {
            return false;
        }

        String[] pathParts = path.split("\\.");

        // 处理单级路径
        if (pathParts.length == 1) {
            Object  v = config.getOrDefault(path, null);
            return v == null || config.remove(path) != null;
        }

        // 处理多级嵌套路径
        Map<String, Object> currentMap = config;
        for (int i = 0; i < pathParts.length - 1; i++) {
            String key = pathParts[i];
            Object value = currentMap.getOrDefault(key, null);

            // 如果路径中的节点不存在，直接返回失败
            if (value == null) {
                return true;
            }

            // 如果节点不是Map类型，无法继续遍历，返回失败
            if (!(value instanceof Map)) {
                return false;
            }

            currentMap = (Map<String, Object>) value;
        }

        // 删除最后一级的键
        String lastKey = pathParts[pathParts.length - 1];
        Object  v = currentMap.getOrDefault(lastKey, null);
        return v == null || currentMap.remove(lastKey) != null;
    }

    // 创建空配置文件
    private void createEmptyConfigFile(File file) {
        try {
            if (!file.getParentFile().exists()) {
                file.getParentFile().mkdirs();
            }

            if (file.createNewFile()) {
                // 显式 UTF-8：new FileWriter() 走平台默认 charset，中文 Windows（JDK<18）会把骨架写成 GBK 字节
                try (Writer writer = Files.newBufferedWriter(file.toPath(), StandardCharsets.UTF_8)) {
                     DumperOptions options = new DumperOptions();
                    options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK); // 关键配置

                    Yaml yaml = new Yaml(options);
                    // 创建空配置。出生即带文件格式版本戳：首启建出的文件下一次启动就要过
                    // 加载校验门，无戳空文件会令「首启成功、次启自撞无戳异常」。
                    Map<String, Object> emptyConfig = new HashMap<>();
                    emptyConfig.put("version", ConfigVersion.getVersion());
                    emptyConfig.put("integrations", new LinkedHashMap<>());

                    yaml.dump(emptyConfig, writer);
                }
                log.info("已创建空配置文件: " + file.getAbsolutePath());
            }
        } catch (IOException e) {
            log.error("创建配置文件失败: " + e.getStackTrace().toString());
            throw new RuntimeException("创建配置文件失败: " + e.getMessage());
        }
    }
}
