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

import java.io.File;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import com.ecat.core.Bus.BusRegistry;
import com.ecat.core.Bus.BusTopic;
import com.ecat.core.Bus.event.BusEvent;
import com.ecat.core.Bus.event.EventContext;
import com.ecat.core.Bus.event.IntegrationLifecycleEvent;
import com.ecat.core.ConfigEntry.ConfigEntryRegistry;
import com.ecat.core.ConfigFlow.ConfigFlowRegistry;
import com.ecat.core.EcatCore;
import com.ecat.core.Utils.LoadOrderResult;
import com.ecat.core.Utils.Log;
import com.ecat.core.Utils.LogFactory;

/**
 * 集成生命周期操作管线：add / enable / disable / remove / upgrade 五个
 * 操作的「校验 → 决策 → 执行 → 落盘 → 发事件 → 回滚」编排。装载是「让一个集成跑起来」的
 * 机制（IntegrationLoader），本类是「要不要、以何种生效方式让它跑起来」的策略；合并会让
 * boot 编排与 HTTP 操作争夺同一个类，故独立成类（设计 §2.4）。
 *
 * <p><b>步骤形态（设计 §4.3）</b>：每个操作方法体自上而下显式列出步骤、每步一个小私有方法
 * （校验步返回 {@code Optional<LifecycleOutcome>}，命中拒绝即非空）；<b>不做通用步骤引擎</b>
 * （不建步骤接口、不注册步骤表）——五个操作的步骤集合与次序各不相同，引擎只会把显式次序
 * 藏进配置。所有返回点经 {@link IntegrationStatusFactory#of} 或三个「复制当前能力位再清
 * 一位」命名方法生成，消息文案与能力位逐字沿用现状（特征测试逐字段断言是验收尺）。
 *
 * <p><b>保序铁律（逐条对齐现状，§4.1 保序表为权威）</b>：add 热加载<b>先执行后落盘</b>（yml
 * 只在实例真实可用后才标 RUNNING，失败态落盘在回滚卸载之后）；enable 正常分支的执行段五步
 * <b>整段在同一 try 内</b>（含「实例已在」的 {@code onStart}，任一步失败走同一回滚）；disable
 * <b>先落盘后 onPause</b>（停用失败可从 yml 断面恢复）；remove <b>先注销 ConfigFlow 后落盘</b>
 * （此后再无失败点）；upgrade 无执行段。enable/remove 的发事件与固定返回在 yml 条目缺席守卫
 * <b>之外</b>（未登记坐标也发事件并返回，yml 零写——现状行为，特征结果 E7/M4′ 钉住）。
 *
 * <p><b>读快照两类底图（复审 Q5/N1）</b>：(i) 走 {@code updateIntegrationsConfig(doc)} 的
 * enable/disable/remove/upgrade——改写该分支那一次读出的快照、落盘时不重读（读与写不同一把
 * 锁内的丢更新窗口是现状，本重构不改）；(ii) add 的落盘走 {@code saveIntegrationConfig}——
 * 只传条目，底图是存储锁内自己那次 load 经白名单重建，add 的读只提供条目初值与 enabled。
 *
 * <p><b>失败语义（§2.3）</b>：五个入口不因装载失败/落盘失败抛出——add/enable 执行段整段
 * catch(Exception)，落盘失败被存储吞掉；会逃出的只有存储上透的四类（YAMLException /
 * ClassCastException / ConfigFormatException / 首启建文件 RuntimeException）。回滚：add/enable
 * 失败 = 卸载半加载实例 + 落盘失败态（add 不写 failureReason、enable 写）；disable/remove 的
 * onPause/onRelease 异常只记日志、不回滚、不注销实例。失败路径不发事件。
 *
 * <p>入口日志行 {@code 新增集成: {} / 启用集成: {} / 停用集成: {} / 卸载集成: {} /
 * 升级集成: {} -> {}} 逐字保留——e2e 以「新增集成: $COORD」作操作日志锚点；logger 类别随
 * 本类名变（设计认可的显式例外，文本不变）。
 */
final class IntegrationLifecyclePipeline {

    private final Log log = LogFactory.getLogger(IntegrationLifecyclePipeline.class);

    private final EcatCore core;
    private final IntegrationRegistry integrationRegistry;
    private final IntegrationConfigStore configStore;
    private final IntegrationLoader loader;
    private final IntegrationStatusQuery statusQuery;

    IntegrationLifecyclePipeline(EcatCore core, IntegrationRegistry integrationRegistry,
        IntegrationConfigStore configStore, IntegrationLoader loader, IntegrationStatusQuery statusQuery) {
        this.core = core;
        this.integrationRegistry = integrationRegistry;
        this.configStore = configStore;
        this.loader = loader;
        this.statusQuery = statusQuery;
    }

    // ==================== add：校验(R1/R2/R3) → 收集依赖 → 决策 → 待重启/仅登记/热加载 ====================

    /**
     * 新增集成。步骤：校验（已存在/缺字段/jar 缺，命中即返回、此前无副作用）→ 扫描声明依赖
     * → 决策（依赖在初始快照里没有依赖者 = 需调整 ClassLoader 层级）→ 分支：①待重启——
     * 落盘 PENDING_ADDED/STOPPED → 发事件 → 返回；②仅登记（未启用）——落盘 STOPPED → 返回；
     * ③热加载——执行（五步整段同一 try）→ 成功：落盘 RUNNING → 发事件 → 返回；失败：卸载
     * + 落盘 STOPPED（不写 failureReason）→ 返回、不发事件。
     *
     * <p>条目 {@code enabled} 取自 yml 而非入参——安装链先 {@code saveIntegrationConfig(…,
     * enabled:true)} 预写再调 add，本方法是安装链的生效通道；落盘走 {@code saveIntegrationConfig}
     * 单条白名单写（底图是存储锁内自己那次 load），本方法的读只提供条目初值。
     *
     * @param coordinate 集成坐标 (groupId:artifactId)
     * @param config     集成配置（groupId/artifactId/version）
     * @return 集成状态（RUNNING 或 PENDING_ADDED）
     */
    IntegrationStatus add(String coordinate, Map<String, Object> config) {
        log.info("新增集成: {}", coordinate);

        // 1. 校验：已存在 = yml 有效登记（存在性）——原复合式（状态非 STOPPED || message 非哨兵串）
        // 的两半在 yml 无登记时恒 false、有登记时第二半恒真,⟺ 存在性查询,无信息损失
        Optional<LifecycleOutcome> rejected = validateAddPresent(coordinate);
        if (rejected.isPresent()) {
            return IntegrationStatusFactory.of(coordinate, rejected.get());
        }

        // 2. 校验：入参三标识字段齐备
        String groupId = (String) config.get("groupId");
        String artifactId = (String) config.get("artifactId");
        String version = (String) config.get("version");
        rejected = validateAddFields(groupId, artifactId, version);
        if (rejected.isPresent()) {
            return IntegrationStatusFactory.of(coordinate, rejected.get());
        }

        // 3. 校验：JAR 文件存在
        String jarPath = loader.getJarPath(groupId, artifactId, version);
        File jarFile = new File(jarPath);
        rejected = validateAddJar(jarFile, jarPath);
        if (rejected.isPresent()) {
            return IntegrationStatusFactory.of(coordinate, rejected.get());
        }

        // 4. 收集依赖（决策输入）：直扫 JAR 不走缓存；扫描异常仅 warn、依赖留空
        List<String> dependencies = scanDeclaredDependencies(jarFile, jarPath);

        // 5. 决策：新集成的依赖若在初始快照里没有依赖者，启用它需要调整 ClassLoader 层级（重启生效）
        boolean needsAdjustment = loader.requiresHierarchyChange(coordinate, dependencies);

        // 6. 准备条目：读 yml 取/建节点、写入三标识字段；enabled 取自 yml（安装链预写通道）
        Map<String, Object> entry = prepareAddEntry(coordinate, groupId, artifactId, version);
        Boolean enabled = (Boolean) entry.getOrDefault("enabled", true);
        // 注意：dependencies 不会保存到配置文件中，而是从 JAR 包的 ecat-config.yml 动态读取

        if (needsAdjustment) {
            // 7a. 待重启：按 enabled 落盘 PENDING_ADDED/STOPPED → 发事件 → 返回
            return addPendingRestartOrRegistered(coordinate, entry, enabled, dependencies, version);
        }
        if (enabled) {
            // 7b. 热加载：先执行后落盘，失败回滚卸载 + 落盘 STOPPED
            return addHotLoad(coordinate, entry, groupId, artifactId, version, dependencies);
        }
        // 7c. 仅登记：落盘 STOPPED、不发事件
        return addRegisteredOnly(coordinate, entry, dependencies, version);
    }

    /** add 校验步 R1：yml 已有有效登记（含 PENDING_* 与 RUNNING 等一切在册形态）即拒绝。 */
    private Optional<LifecycleOutcome> validateAddPresent(String coordinate) {
        if (statusQuery.isPresent(coordinate)) {
            IntegrationStatus existingStatus = statusQuery.statusOf(coordinate);
            return Optional.of(LifecycleOutcome.builder()
                .state(existingStatus.getState())
                .message("集成已存在")
                .capability(LifecycleOutcome.Capability.NONE)
                .build());
        }
        return Optional.empty();
    }

    /** add 校验步 R2：groupId/artifactId/version 任一缺席即拒绝。 */
    private Optional<LifecycleOutcome> validateAddFields(String groupId,
        String artifactId, String version) {
        if (groupId == null || artifactId == null || version == null) {
            return Optional.of(LifecycleOutcome.builder()
                .state(IntegrationState.STOPPED)
                .message("配置缺少必要字段 (groupId, artifactId, version)")
                .capability(LifecycleOutcome.Capability.NONE)
                .build());
        }
        return Optional.empty();
    }

    /** add 校验步 R3：jar 文件不存在即拒绝，消息带完整路径。 */
    private Optional<LifecycleOutcome> validateAddJar(File jarFile, String jarPath) {
        if (!jarFile.exists()) {
            return Optional.of(LifecycleOutcome.builder()
                .state(IntegrationState.STOPPED)
                .message("JAR 文件不存在: " + jarPath)
                .capability(LifecycleOutcome.Capability.NONE)
                .build());
        }
        return Optional.empty();
    }

    /**
     * add 收集依赖步：直调 jar 依赖扫描（不走缓存——add 的扫描结果还要进决策，缓存语义是
     * 装载期的）；扫描失败仅 warn、依赖留空——依赖缺失的后果由决策步「需重启」兜住。
     */
    private List<String> scanDeclaredDependencies(File jarFile, String jarPath) {
        List<String> dependencies = new ArrayList<>();
        try {
            IntegrationInfo info = loader.readPartialIntegrationInfoFromJar(jarFile);
            if (info.getDependencyInfoList() != null) {
                for (DependencyInfo dep : info.getDependencyInfoList()) {
                    dependencies.add(dep.getCoordinate());
                }
            }
        } catch (Exception e) {
            log.warn("扫描 JAR 依赖信息失败: {} - {}", jarPath, e.getMessage());
        }
        return dependencies;
    }

    /**
     * add 准备条目步：读全量配置、取/建该坐标节点、写入三标识字段。节点建在本次读出的
     * 深拷贝文档里——add 的落盘走 saveIntegrationConfig 单条白名单写（存储锁内自取底图），
     * 这份本地文档只承载「取到还是没有」与条目初值，不整量写回。
     */
    private Map<String, Object> prepareAddEntry(String coordinate, String groupId,
        String artifactId, String version) {
        Map<String, Map<String, Object>> configData = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = configData.getOrDefault("integrations", new HashMap<>());
        Map<String, Object> entry = integrationsEntry(integrations, coordinate);

        // 如果集成配置不存在，创建一个新的
        if (entry == null) {
            entry = new HashMap<>();
            integrations.put(coordinate, entry);
        }

        // 确保 groupId, artifactId, version 被保存到配置中
        entry.put("groupId", groupId);
        entry.put("artifactId", artifactId);
        entry.put("version", version);
        return entry;
    }

    /**
     * add 分支①（需调整层级）：落盘在先（enabled:true → PENDING_ADDED；否则 STOPPED）、
     * enabled 时发 ADDED/PENDING_RESTART。本分支无执行段——生效要等重启。
     */
    private IntegrationStatus addPendingRestartOrRegistered(String coordinate, Map<String, Object> entry,
        boolean enabled, List<String> dependencies, String version) {
        // 需要重启 → 根据用户选择的 enabled 状态决定
        if (enabled) {
            entry.put("enabled", true);
            entry.put("state", IntegrationState.PENDING_ADDED.name());
        } else {
            // 用户选择不启用，保存为 STOPPED 状态
            entry.put("enabled", false);
            entry.put("state", IntegrationState.STOPPED.name());
        }
        configStore.saveIntegrationConfig(coordinate, entry);

        if (enabled) {
            // 发布集成生命周期事件：新增但需要重启才能生效
            publishLifecycleEvent(coordinate, IntegrationLifecycleEvent.Action.ADDED,
                IntegrationLifecycleEvent.Effect.PENDING_RESTART);
            return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
                .state(IntegrationState.PENDING_ADDED)
                .message("新集成需要调整类加载器层级，请重启系统以加载")
                .capability(LifecycleOutcome.Capability.NONE)
                .dependencies(dependencies)
                .version(version)
                .build());
        }
        return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
            .state(IntegrationState.STOPPED)
            .message("集成已添加但未启用")
            .capability(LifecycleOutcome.Capability.RETRYABLE)
            .dependencies(dependencies)
            .version(version)
            .build());
    }

    /**
     * add 分支②（不需调整且 enabled）：热加载执行段——buildIntegrationInfo → 全图推导装载序
     * → loadSingleIntegration → 单坐标 entry 恢复 → 初始依赖快照增量补回，五步整段在同一 try
     * 内（任一步失败走同一回滚；entry 恢复放进 try 外会改行为）。成功后<b>先落盘 RUNNING、
     * 后发事件</b>——落盘在执行段之后（yml 只在实例真实可用后才标 RUNNING）；失败回滚 =
     * 先卸载半加载实例、再落盘 STOPPED（不写 failureReason——与 enable 失败不对称是既有行为），
     * 不发事件。
     */
    private IntegrationStatus addHotLoad(String coordinate, Map<String, Object> entry,
        String groupId, String artifactId, String version, List<String> dependencies) {
        // 严格模式：先热加载集成（实例化 + 完整生命周期），成功后再提交 yml 状态；
        // 失败则回滚。修复「集成已成功加载」的假成功（旧逻辑只写 yml 不真正加载，
        // 与 enableIntegration 是同一缺陷）。
        try {
            IntegrationInfo info = loader.buildIntegrationInfo(groupId, artifactId, version);
            // add 热加载与启动共用全图推导；候选尚未写 yml，只能经参数进入闭包。
            // 否则 BFS 会停在“中间依赖未发布 childClassLoader”的族谱断层上。
            LoadOrderResult orderResult = loader.deriveLoadOrder(info, null);
            loader.loadSingleIntegration(info, orderResult.getLoadOrder(), null);
            loader.loadExistingConfigEntriesForCoordinate(coordinate);
            loader.recordLoadedInSnapshot(info);
        } catch (Exception e) {
            log.error("热加载集成失败: {} - {}", coordinate, e.getMessage(), e);
            loader.unloadIntegration(coordinate);
            entry.put("enabled", false);
            entry.put("state", IntegrationState.STOPPED.name());
            configStore.saveIntegrationConfig(coordinate, entry);
            return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
                .state(IntegrationState.STOPPED)
                .message("热加载失败: " + IntegrationStatusFactory.describeReason(e))
                .capability(LifecycleOutcome.Capability.RETRYABLE)
                .dependencies(dependencies)
                .version(version)
                .build());
        }

        // 热加载成功 → RUNNING
        entry.put("enabled", true);
        entry.put("state", IntegrationState.RUNNING.name());
        configStore.saveIntegrationConfig(coordinate, entry);

        // 发布集成生命周期事件：新增并已立即生效（热加载）
        publishLifecycleEvent(coordinate, IntegrationLifecycleEvent.Action.ADDED,
            IntegrationLifecycleEvent.Effect.ACTIVE);

        return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
            .state(IntegrationState.RUNNING)
            .message("集成已成功加载")
            .capability(LifecycleOutcome.Capability.RUNNING)
            .dependencies(dependencies)
            .version(version)
            .build());
    }

    /** add 分支③（不需调整且未启用）：仅登记——落盘 STOPPED、不发事件、无执行段。 */
    private IntegrationStatus addRegisteredOnly(String coordinate, Map<String, Object> entry,
        List<String> dependencies, String version) {
        // 用户选择不启用，保存为 STOPPED 状态
        entry.put("enabled", false);
        entry.put("state", IntegrationState.STOPPED.name());
        configStore.saveIntegrationConfig(coordinate, entry);

        return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
            .state(IntegrationState.STOPPED)
            .message("集成已添加但未启用")
            .capability(LifecycleOutcome.Capability.RETRYABLE)
            .dependencies(dependencies)
            .version(version)
            .build());
    }

    // ==================== enable：校验(E1/E2/E3) → 决策 → 待重启/执行+落盘 → 发事件 → 重读 ====================

    /**
     * 启用集成 (STOPPED → RUNNING)。步骤：校验（锁定/非停止态/依赖缺失或未启用）→ 决策
     * （依赖在初始快照里没有依赖者 = 需重启）→ 分支：①待重启——改写本次读的快照落盘
     * PENDING_ADDED → 发事件 → 返回；②执行+落盘——实例不在走热加载五步、实例在走 onStart +
     * entry 恢复，五步/两步整段同一 try，失败回滚 = 卸载（含原在实例）+ 在同一快照上落盘
     * STOPPED + failureReason（不发事件）；成功在同一快照上落盘 RUNNING 并清 failureReason。
     * 发事件与重读返回在条目缺席守卫<b>之外</b>：yml 未登记坐标也发 ENABLED/ACTIVE 并返回
     * 「集成不存在」（yml 零写——现状行为，特征结果 E7 钉住）。
     *
     * @param coordinate 集成坐标
     * @return 集成状态
     */
    IntegrationStatus enable(String coordinate) {
        log.info("启用集成: {}", coordinate);

        // 1. 校验：锁定（PENDING_* 一律禁止操作）
        Optional<LifecycleOutcome> rejected = validateNotLocked(coordinate);
        if (rejected.isPresent()) {
            return IntegrationStatusFactory.of(coordinate, rejected.get());
        }

        // 2. 校验：当前状态非 STOPPED 即拒绝（「复制当前能力位再清 canEnable」形状，走命名方法）
        IntegrationStatus currentStatus = statusQuery.statusOf(coordinate);
        if (!currentStatus.isStopped()) {
            return IntegrationStatusFactory.enableNotStopped(coordinate, currentStatus);
        }

        // 2.1 校验：依赖是否已安装且启用（依赖面为空则整段跳过）
        rejected = validateEnableDependencies(coordinate, currentStatus);
        if (rejected.isPresent()) {
            return IntegrationStatusFactory.of(coordinate, rejected.get());
        }

        // 3. 决策：检查是否需要调整 ClassLoader 层级
        // 如果被启用的集成有依赖，且这些依赖在初始加载时没有被依赖，
        // 则需要将这些依赖升级为被依赖节点，这需要 ClassLoader 层级调整，必须重启
        if (needsHierarchyChange(coordinate)) {
            return enablePendingRestart(coordinate, currentStatus);
        }

        // 4. 正常启用流程（requiresClassLoaderHierarchyChange=false）
        return enableRunning(coordinate, currentStatus);
    }

    /**
     * 四操作共用的锁定守卫步（E1/D1/M1/U1）：yml 条目 PENDING_* 即拒绝，文案与能力位逐字
     * 相同（现状四处逐字同构，收为一个步实现；序列仍由各操作显式声明）。锁定拒绝不带
     * dependencies/dependents/version——与现状 builder 一致。
     */
    private Optional<LifecycleOutcome> validateNotLocked(String coordinate) {
        if (statusQuery.isLocked(coordinate)) {
            IntegrationStatus status = statusQuery.statusOf(coordinate);
            return Optional.of(LifecycleOutcome.builder()
                .state(status.getState())
                .message("集成处于待重启状态，禁止操作")
                .capability(LifecycleOutcome.Capability.NONE)
                .build());
        }
        return Optional.empty();
    }

    /** enable 校验步 E3：任一依赖未登记（E3a）或登记但未启用（E3b）即拒绝。 */
    @SuppressWarnings("unchecked")
    private Optional<LifecycleOutcome> validateEnableDependencies(String coordinate,
        IntegrationStatus currentStatus) {
        List<String> dependencies = currentStatus.getDependencies();
        if (dependencies != null && !dependencies.isEmpty()) {
            Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
            Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
            List<String> missingDeps = new ArrayList<>();
            List<String> disabledDeps = new ArrayList<>();

            for (String dep : dependencies) {
                if (!integrations.containsKey(dep)) {
                    missingDeps.add(dep);
                } else {
                    // 检查依赖是否已启用
                    Map<String, Object> depConfig = (Map<String, Object>) integrations.get(dep);
                    Boolean depEnabled = (Boolean) depConfig.get("enabled");
                    if (depEnabled == null || !depEnabled) {
                        disabledDeps.add(dep);
                    }
                }
            }

            if (!missingDeps.isEmpty()) {
                log.warn("启用集成 {} 失败：缺少依赖 {}", coordinate, missingDeps);
                return Optional.of(LifecycleOutcome.builder()
                    .state(currentStatus.getState())
                    .message("缺少依赖: " + String.join(", ", missingDeps) + "。请先安装这些依赖。")
                    .capability(LifecycleOutcome.Capability.REMOVE_ONLY)
                    .dependencies(dependencies)
                    .dependents(currentStatus.getDependents())
                    .version(currentStatus.getVersion())
                    .build());
            }

            if (!disabledDeps.isEmpty()) {
                log.warn("启用集成 {} 失败：依赖未启用 {}", coordinate, disabledDeps);
                return Optional.of(LifecycleOutcome.builder()
                    .state(currentStatus.getState())
                    .message("依赖未启用: " + String.join(", ", disabledDeps) + "。请先启用这些依赖。")
                    .capability(LifecycleOutcome.Capability.REMOVE_ONLY)
                    .dependencies(dependencies)
                    .dependents(currentStatus.getDependents())
                    .version(currentStatus.getVersion())
                    .build());
            }
        }
        return Optional.empty();
    }

    /**
     * enable 决策步：层级判定与状态面同源——依赖面经 {@link IntegrationStatusQuery#statusOf}
     * 现算（原 1 参重载的数据面，由 statusQuery 承载），判定用 {@link IntegrationLoader}
     * 的 2 参谓词（读初始依赖快照，禁读运行时 findDependents）。
     */
    private boolean needsHierarchyChange(String coordinate) {
        List<String> dependencies = statusQuery.statusOf(coordinate).getDependencies();
        return loader.requiresHierarchyChange(coordinate, dependencies);
    }

    /**
     * enable 分支①（需重启）：改写<b>本分支这次读出的快照</b>（s0）落盘
     * enabled=true/PENDING_ADDED/update，落盘不重读；条目缺席（yml 未登记）时整段跳过落盘
     * 但事件照发、E4 照回——现状口径。之后发 ENABLED/PENDING_RESTART。
     */
    private IntegrationStatus enablePendingRestart(String coordinate, IntegrationStatus currentStatus) {
        log.warn("启用集成 {} 需要调整 ClassLoader 层级，标记为 PENDING_ADDED", coordinate);

        // 更新配置为启用状态，但标记为待重启
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        Map<String, Object> entry = integrationsEntry(integrations, coordinate);

        if (entry != null) {
            entry.put("enabled", true);
            entry.put("state", IntegrationState.PENDING_ADDED.name());
            entry.put("update", new Date().toString());
            configStore.updateIntegrationsConfig(config);
        }

        // 发布集成生命周期事件：启用但需要重启才能生效
        publishLifecycleEvent(coordinate, IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.PENDING_RESTART);

        return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
            .state(IntegrationState.PENDING_ADDED)
            .message("集成需要调整 ClassLoader 层级，请重启系统以生效")
            .capability(LifecycleOutcome.Capability.NONE)
            .dependents(currentStatus.getDependents())
            .dependencies(currentStatus.getDependencies())
            .version(currentStatus.getVersion())
            .build());
    }

    /**
     * enable 分支②（正常启用）：本分支唯一的一次读（s1）作落盘底图，执行段成败都改写这一份、
     * 落盘不重读。执行段整段在同一 try 内——实例不在走热加载五步（buildIntegrationInfo →
     * 登记成员语义推导 → loadSingleIntegration → entry 恢复 → 快照补回），实例在走
     * {@code onStart()}（不经看门狗 GuardedExecutor——现状口径）+ entry 恢复；任一步失败走
     * 同一回滚：卸载（「实例原在」分支的实例也被卸载）→ 在 s1 快照上落盘 STOPPED +
     * failureReason（带根因链、整账封顶）→ E5、不发事件。成功在 s1 快照上落盘
     * enabled=true/RUNNING 并删 failureReason（重试成功不留旧账）。
     * 发事件与重读返回在条目缺席守卫之外（E6/E7）。
     */
    private IntegrationStatus enableRunning(String coordinate, IntegrationStatus currentStatus) {
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        Map<String, Object> entry = integrationsEntry(integrations, coordinate);

        if (entry != null) {
            // 严格模式：先加载/启动集成，成功后再提交 yml 状态；失败则回滚，
            // 避免「yml 标 RUNNING 但无实例/无 flow」的僵尸态（即本次修复的客户反馈缺陷）。
            IntegrationBase integration = integrationRegistry.getIntegration(coordinate);
            try {
                if (integration == null) {
                    // 启动时未加载（disabled at boot，无实例）→ 运行时完整加载：
                    // 扫描 JAR + 选择 ClassLoader + 实例化 + onLoad/register/registerConfigFlow/onInit/onStart
                    String groupId = (String) entry.get("groupId");
                    String artifactId = (String) entry.get("artifactId");
                    String version = (String) entry.get("version");
                    IntegrationInfo info = loader.buildIntegrationInfo(groupId, artifactId, version);
                    // enable 与 add 同属运行时热加载：多跳依赖也需要全图 BFS 地图。
                    // enable 目标是 yml 登记成员（失败态重试时 enabled=true 已在推导集），
                    // 走登记成员语义，不当 add 候选校验。
                    LoadOrderResult orderResult = loader.deriveLoadOrderForRegisteredTarget(info, null);
                    loader.loadSingleIntegration(info, orderResult.getLoadOrder(), null);
                    // 实例已注册，加载其现有 ConfigEntries 并同步初始依赖快照
                    loader.loadExistingConfigEntriesForCoordinate(coordinate);
                    loader.recordLoadedInSnapshot(info);
                } else {
                    // 已加载（disable→re-enable）→ 仅恢复运行
                    integration.onStart();
                    loader.loadExistingConfigEntriesForCoordinate(coordinate);
                }
            } catch (Exception e) {
                log.error("启用集成失败: {} - {}", coordinate, e.getMessage(), e);
                // 回滚半加载残留，保持 disabled/STOPPED（不写 RUNNING、不发 ACTIVE 事件）
                loader.unloadIntegration(coordinate);
                // 本次失败原因落进登记（「保持失败态并给出原因」对状态接口的读者同样成立）：
                // 状态面读到的是本次启用失败原因，不是上一轮启动/启用的旧账；与响应 message 同因同文；
                // 带根因链——启用重试失败的根因（库连不上等）在 cause 链里
                String enableFailureReason = IntegrationStatusFactory.capFailureReason(
                        IntegrationStatusFactory.appendRootCauseChain("启用失败: " + IntegrationStatusFactory.describeReason(e), e));
                entry.put("state", IntegrationState.STOPPED.name());
                entry.put("failureReason", enableFailureReason);
                entry.put("update", new Date().toString());
                configStore.updateIntegrationsConfig(config);
                return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
                    .state(IntegrationState.STOPPED)
                    .message(enableFailureReason)
                    .capability(LifecycleOutcome.Capability.RETRYABLE)
                    .dependencies(currentStatus.getDependencies())
                    .dependents(currentStatus.getDependents())
                    .version(currentStatus.getVersion())
                    .build());
            }

            // 加载/启动成功 → 提交 yml 状态（清陈旧失败原因：重试成功不留旧账）
            entry.put("enabled", true);
            entry.put("state", IntegrationState.RUNNING.name());
            entry.remove("failureReason");
            entry.put("update", new Date().toString());
            configStore.updateIntegrationsConfig(config);
        }

        // 发布集成生命周期事件：启用并已立即生效（守卫之外——未登记坐标也发）
        publishLifecycleEvent(coordinate, IntegrationLifecycleEvent.Action.ENABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE);

        // E6（已登记）/ E7（未登记）：重读由 StatusQuery 现算，不经工厂
        return statusQuery.statusOf(coordinate);
    }

    // ==================== disable：校验(D1/D2/D3) → 落盘 → onPause → 发事件 → 重读 ====================

    /**
     * 停用集成 (RUNNING → STOPPED)。步骤：校验（锁定 / 有初始依赖者 / 非运行态）→ 落盘
     * enabled=false/STOPPED/update（改写本次读的快照）→ 执行 onPause（异常仅记日志、不回滚、
     * 不注销实例——已落盘的 STOPPED 保持）→ 发事件 → 重读返回。
     * <b>先落盘后 onPause</b>：停用失败可从 yml 断面恢复；依赖者检查先于运行态检查（既有
     * 次序，D2 硬编码 RUNNING 的形态钉在特征测试）。
     *
     * @param coordinate 集成坐标
     * @return 集成状态
     */
    IntegrationStatus disable(String coordinate) {
        log.info("停用集成: {}", coordinate);

        // 1. 校验：锁定
        Optional<LifecycleOutcome> rejected = validateNotLocked(coordinate);
        if (rejected.isPresent()) {
            return IntegrationStatusFactory.of(coordinate, rejected.get());
        }

        // 2. 校验：有依赖者（基于初始依赖关系）——先于运行态检查（既有次序）
        if (!loader.canDisableOrRemove(coordinate)) {
            return disableDependentDenied(coordinate);
        }

        // 3. 校验：当前状态非 RUNNING 即拒绝（「复制当前能力位再清 canDisable」形状，走命名方法）
        IntegrationStatus currentStatus = statusQuery.statusOf(coordinate);
        if (!currentStatus.isRunning()) {
            return IntegrationStatusFactory.disableNotRunning(coordinate, currentStatus);
        }

        // 4. 落盘（先）→ onPause（后，异常不停步）
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        Map<String, Object> entry = integrationsEntry(integrations, coordinate);

        if (entry != null) {
            entry.put("enabled", false);
            entry.put("state", IntegrationState.STOPPED.name());
            entry.put("update", new Date().toString());
            configStore.updateIntegrationsConfig(config);

            // 调用 integration.onPause()
            IntegrationBase integration = integrationRegistry.getIntegration(coordinate);
            if (integration != null) {
                try {
                    integration.onPause();
                } catch (Exception e) {
                    log.error("暂停集成失败: {} - {}", coordinate, e.getMessage());
                }
            }
        }

        // 发布集成生命周期事件：停用并已立即生效（守卫之外）
        publishLifecycleEvent(coordinate, IntegrationLifecycleEvent.Action.DISABLED,
            IntegrationLifecycleEvent.Effect.ACTIVE);

        // D4：重读由 StatusQuery 现算（message=「暂时停止，可恢复」或残留 failureReason）
        return statusQuery.statusOf(coordinate);
    }

    /**
     * disable 校验步 D2：初始快照有依赖者即拒绝——state 硬编码 RUNNING（既有行为，附录 B #9
     * 已立案不改）、dependents=初始依赖者、可升级位保留。
     */
    private IntegrationStatus disableDependentDenied(String coordinate) {
        // 使用初始依赖关系来显示错误信息
        List<String> initialDependents = loader.initialDependentsOf(coordinate);
        return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
            .state(IntegrationState.RUNNING)
            .message("无法停用：此集成在初始加载时被其他集成依赖，需要重启后才能停用 - " + initialDependents)
            .capability(LifecycleOutcome.Capability.UPGRADE_ONLY)
            .dependents(initialDependents)
            .build());
    }

    // ==================== remove：校验(M1/M2/M3) → 注销 flow → 落盘 → onRelease → 发事件 → 固定返回 ====================

    /**
     * 卸载集成 (RUNNING/STOPPED → PENDING_REMOVED)。步骤：校验（锁定 / 初始依赖者 / 配置
     * 条目保护）→ 执行①注销 ConfigFlow（<b>落盘之前</b>；此后再无失败点；对未登记坐标是
     * 空操作）→ 条目在：改写本次读的快照落盘 PENDING_REMOVED/_deleted → 执行②onRelease
     * （异常仅记日志、不回滚、不注销实例）；条目缺席：跳过落盘与 onRelease → 发事件（守卫
     * 之外——未登记坐标也发，yml 零写，特征结果 M4′ 钉住）→ 固定返回 PENDING_REMOVED。
     * 物理删除在下次 boot 的 cleanup（逻辑删除语义）。
     *
     * @param coordinate 集成坐标
     * @return 集成状态
     */
    IntegrationStatus remove(String coordinate) {
        log.info("卸载集成: {}", coordinate);

        // 1. 校验：锁定
        Optional<LifecycleOutcome> rejected = validateNotLocked(coordinate);
        if (rejected.isPresent()) {
            return IntegrationStatusFactory.of(coordinate, rejected.get());
        }

        // 2. 校验：有依赖者（门是初始快照，文案列运行时依赖者——既有口径，附录 B #10 已立案不改）
        if (!loader.canDisableOrRemove(coordinate)) {
            return removeDependentDenied(coordinate);
        }

        // 3. 校验：配置条目保护（卸载保护）
        rejected = validateRemoveEntryGuard(coordinate);
        if (rejected.isPresent()) {
            return IntegrationStatusFactory.of(coordinate, rejected.get());
        }

        // 4. 执行①：注销 ConfigFlow（先于落盘；此后再无失败点）
        ConfigFlowRegistry flowRegistry = flowRegistry();
        if (flowRegistry != null) {
            flowRegistry.unregisterFlow(coordinate);
        }

        // 5. 条目在：改写本次读的快照落盘（enabled=false/PENDING_REMOVED/_deleted）→ 执行②onRelease
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        Map<String, Object> entry = integrationsEntry(integrations, coordinate);

        if (entry != null) {
            entry.put("enabled", false);
            entry.put("state", IntegrationState.PENDING_REMOVED.name());
            entry.put("_deleted", true);
            entry.put("update", new Date().toString());
            configStore.updateIntegrationsConfig(config);

            // 调用 integration.onRelease()
            IntegrationBase integration = integrationRegistry.getIntegration(coordinate);
            if (integration != null) {
                try {
                    integration.onRelease();
                } catch (Exception e) {
                    log.error("释放集成失败: {} - {}", coordinate, e.getMessage());
                }
            }
        }

        // 发布集成生命周期事件：卸载，待重启后彻底清理（守卫之外——未登记坐标也发）
        publishLifecycleEvent(coordinate, IntegrationLifecycleEvent.Action.REMOVED,
            IntegrationLifecycleEvent.Effect.PENDING_RESTART);

        // M4：固定返回（dependents=空；locked 由 PENDING_REMOVED 推导）
        return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
            .state(IntegrationState.PENDING_REMOVED)
            .message("集成已逻辑删除，请重启系统以彻底清理")
            .capability(LifecycleOutcome.Capability.NONE)
            .build());
    }

    /**
     * remove 校验步 M2：初始快照有依赖者即拒绝；dependents=运行时 findDependents（与门
     * 异源是既有口径）、state=重读现算、可升级位保留。
     */
    private IntegrationStatus removeDependentDenied(String coordinate) {
        List<String> dependents = loader.findDependents(coordinate);
        return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
            .state(statusQuery.statusOf(coordinate).getState())
            .message("无法卸载：有其他集成依赖此集成 - " + dependents)
            .capability(LifecycleOutcome.Capability.UPGRADE_ONLY)
            .dependents(dependents)
            .build());
    }

    /** remove 校验步 M3：存在配置条目即拒绝（卸载保护），state=重读现算。 */
    private Optional<LifecycleOutcome> validateRemoveEntryGuard(String coordinate) {
        ConfigEntryRegistry entryRegistry = entryRegistry();
        if (entryRegistry != null && entryRegistry.hasEntries(coordinate)) {
            return Optional.of(LifecycleOutcome.builder()
                .state(statusQuery.statusOf(coordinate).getState())
                .message("无法卸载：存在配置条目，请先删除所有配置条目")
                .capability(LifecycleOutcome.Capability.UPGRADE_ONLY)
                .build());
        }
        return Optional.empty();
    }

    // ==================== upgrade：校验(U1/U2/U3) → 落盘 PENDING_UPGRADE → 发事件 → 固定返回 ====================

    /**
     * 升级集成 (→ PENDING_UPGRADE)。步骤：校验（锁定 / 条目不存在 / 新 jar 未下载）→ 落盘
     * oldVersion=旧、version=新、pendingVersion=新、PENDING_UPGRADE（版本号当场改为新版——
     * 重启按新 jar 装载）→ 发事件 → 固定返回（version=旧、pendingVersion=新）。无执行段、
     * 不碰实例、不校验新旧版本是否相同（既有口径）。
     *
     * @param coordinate 集成坐标
     * @param newVersion 新版本号
     * @return 集成状态
     */
    IntegrationStatus upgrade(String coordinate, String newVersion) {
        log.info("升级集成: {} -> {}", coordinate, newVersion);

        // 1. 校验：锁定
        Optional<LifecycleOutcome> rejected = validateNotLocked(coordinate);
        if (rejected.isPresent()) {
            return IntegrationStatusFactory.of(coordinate, rejected.get());
        }

        // 2. 取当前配置（本次读同时作 U2 判据与落盘底图）
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        Map<String, Object> entry = integrationsEntry(integrations, coordinate);

        if (entry == null) {
            return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
                .state(IntegrationState.STOPPED)
                .message("集成不存在")
                .capability(LifecycleOutcome.Capability.NONE)
                .build());
        }

        String currentVersion = (String) entry.get("version");
        String groupId = (String) entry.get("groupId");
        String artifactId = (String) entry.get("artifactId");

        // 3. 校验：新版本 JAR 是否已下载（「复制当前能力位再清 canUpgrade」形状，走命名方法）
        String newJarPath = loader.getJarPath(groupId, artifactId, newVersion);
        File newJarFile = new File(newJarPath);
        if (!newJarFile.exists()) {
            return IntegrationStatusFactory.upgradeJarMissing(coordinate, statusQuery.statusOf(coordinate),
                currentVersion, newJarPath);
        }

        // 4. 落盘：PENDING_UPGRADE 登记（无执行段）
        entry.put("oldVersion", currentVersion);
        entry.put("version", newVersion);
        entry.put("pendingVersion", newVersion);
        entry.put("state", IntegrationState.PENDING_UPGRADE.name());
        entry.put("update", new Date().toString());
        configStore.updateIntegrationsConfig(config);

        // 发布集成生命周期事件：升级，待重启后加载新版本
        publishLifecycleEvent(coordinate, IntegrationLifecycleEvent.Action.UPGRADED,
            IntegrationLifecycleEvent.Effect.PENDING_RESTART);

        return IntegrationStatusFactory.of(coordinate, LifecycleOutcome.builder()
            .state(IntegrationState.PENDING_UPGRADE)
            .message("版本已更新，旧版本继续运行，请重启系统以加载新版本")
            .capability(LifecycleOutcome.Capability.NONE)
            .version(currentVersion)
            .pendingVersion(newVersion)
            .build());
    }

    // ==================== 事件与 core 注册器便捷访问（自门面迁入，null-safe 语义不变） ====================

    /**
     * 发布集成生命周期事件（null-safe）：core 缺位或总线未装配时静默跳过——事件是增强
     * 通知面，不发不改变操作结果。
     *
     * @param coordinate 集成标识
     * @param action     生命周期动作（ADDED/ENABLED/DISABLED/REMOVED/UPGRADED）
     * @param effect     生命周期效果（ACTIVE/PENDING_RESTART）
     */
    private void publishLifecycleEvent(String coordinate,
                                       IntegrationLifecycleEvent.Action action,
                                       IntegrationLifecycleEvent.Effect effect) {
        BusRegistry busRegistry = busRegistry();
        if (busRegistry != null) {
            busRegistry.publish(BusEvent.of(
                BusTopic.INTEGRATION_LIFECYCLE.getTopicName(),
                new IntegrationLifecycleEvent(coordinate, action, effect),
                EventContext.root(EventContext.Source.SYSTEM, null)));
        }
    }

    /** 配置条目注册器（null-safe）：core 缺位返回 null，调用方各自判空。 */
    private ConfigEntryRegistry entryRegistry() {
        return core != null ? core.getEntryRegistry() : null;
    }

    /** Flow 注册器（null-safe）：core 缺位返回 null，调用方各自判空。 */
    private ConfigFlowRegistry flowRegistry() {
        return core != null ? core.getFlowRegistry() : null;
    }

    /** 事件总线注册器（null-safe）：core 缺位返回 null，调用方各自判空。 */
    private BusRegistry busRegistry() {
        return core != null ? core.getBusRegistry() : null;
    }

    /** yml 文档 integrations 节点取条目（unchecked 强转收口一处，四个操作共用）。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> integrationsEntry(Map<String, Object> integrations, String coordinate) {
        return (Map<String, Object>) integrations.get(coordinate);
    }
}
