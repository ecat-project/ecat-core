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

import com.ecat.core.EcatCore;
import com.ecat.core.State.StateManager;
import com.ecat.core.Utils.LoadJarUtils;
import com.ecat.core.Utils.LoadOrderResult;
import com.ecat.core.Supervision.SupervisorInfo;
import com.ecat.core.Supervisor.Protocol.ExitReason;

import java.io.File;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Map;

/**
 * IntegrationManager 是集成子系统的对外门面：公开签名只做薄委托，自身零业务流程、
 * 零业务状态。六类职责各归一个协作类（均在本包内；五个实例协作类由构造器装配，
 * IntegrationStatusFactory 为纯静态工具类）：
 *
 * <ul>
 * <li>配置读写（integrations.yml 与单集成 yml、原子写、读缓存）→ {@link IntegrationConfigStore}</li>
 * <li>装载与类加载器、boot 启动编排与失败收敛 → {@link IntegrationLoader}</li>
 * <li>集成状态查询与能力位计算 → {@link IntegrationStatusQuery}</li>
 * <li>生命周期操作（add/enable/disable/remove/upgrade）的步骤编排 → {@link IntegrationLifecyclePipeline}</li>
 * <li>操作结果对象成形与失败文案 → {@link IntegrationStatusFactory}</li>
 * <li>重启、core 换核、受护形态查询 → {@link IntegrationRestartCoordinator}</li>
 * </ul>
 *
 * <p>公开面（29 个 public 方法 + 2 个 public 构造器）由测试树的 R5 规则逐签名冻结；
 * 门面实例字段类型由 R6 规则限定为上述协作类与 integrationRegistry。
 *
 * @author coffee
 */
public class IntegrationManager {

    /** 生产默认路径（原 static 可变字段初值）：3 参构造用默认值，5 参构造注入测试/部署路径。 */
    private static final String DEFAULT_INTEGRATIONS_CONFIG_PATH = ".ecat-data/core/integrations.yml";
    private static final String DEFAULT_INTEGRATION_ITEM_PATH = ".ecat-data/integrations/%s.yml";

    /**
     * 两份 yml 的读写存储：两把锁 + volatile 单槽读缓存 + stat 戳同体迁移，
     * 门面只留薄委托。经包级虚工厂 {@link #newIntegrationConfigStore} 创建——原
     * newYamlAtomicFileWriter 缝随存储外迁，缝的新名分为本工厂（测试子类覆写本工厂，
     * 返回注入形状 writer 或写盘计数的 ConfigStore 子类）。
     */
    private final IntegrationConfigStore configStore;

    /**
     * 集成装载器：装载/卸载、类加载器、装载序、jar 依赖缓存、entry 恢复、
     * boot 编排与三段收敛、初始依赖快照与层级判定谓词、看门狗预算与启动池。经包级虚工厂
     * {@link #newIntegrationLoader} 创建，B/C 类测试缝经 {@link #loader()} 访问。
     */
    private final IntegrationLoader loader;

    /**
     * 集成状态查询：五个状态查询与能力位规则计算，无状态每次现算。
     * 经包级虚工厂 {@link #newIntegrationStatusQuery} 创建，排装载器工厂之后（依赖 loader
     * 实例的依赖查询与初始依赖者访问器）。
     */
    private final IntegrationStatusQuery statusQuery;

    /**
     * 集成生命周期操作管线：add/enable/disable/remove/upgrade 五个操作的
     * 「校验 → 决策 → 执行 → 落盘 → 发事件 → 回滚」编排与 {@code publishLifecycleEvent}。
     * 经包级虚工厂 {@link #newIntegrationLifecyclePipeline} 创建，排状态查询工厂之后（依赖
     * statusQuery 实例做校验与重读）——至此门面不再持有任何业务流程。
     */
    private final IntegrationLifecyclePipeline pipeline;

    /**
     * 集成重启与换核协调器：重启排定、受护形态查询、core 自升级切换与
     * 重启器注入缝。构造器内直接 new（无虚工厂——测试的注入点在重启器替身，经
     * {@link #setSystemRestarter} 委托到达协调器，不需要覆写协调器本身）。
     */
    private final IntegrationRestartCoordinator restart;

    /**
     * 配置存储工厂测试缝（包级非 private，虚方法分派）：构造期间由门面构造体末段调用
     * 一次、子类覆写即生效（原 newYamlAtomicFileWriter 缝随存储外迁，调用时点由
     * 字段初始化期后移到构造体末条——对子类覆写无可观测差别；存储的 writer 字段初始化
     * 发生在存储自身构造期间）。
     */
    IntegrationConfigStore newIntegrationConfigStore(String integrationsConfigPath, String integrationItemPath) {
        return new IntegrationConfigStore(integrationsConfigPath, integrationItemPath);
    }

    /**
     * 装载器工厂测试缝（包级非 private，虚方法分派）：与 {@link #newIntegrationConfigStore}
     * 同为构造体末段各调用一次的构造期虚调用，子类覆写即生效。原 protected
     * instantiateIntegration 缝迁入 {@link IntegrationLoader}（包级虚方法），
     * 测试经覆写本工厂返回 Loader 子类接入替身实例。
     */
    IntegrationLoader newIntegrationLoader(EcatCore core, IntegrationRegistry integrationRegistry,
        IntegrationConfigStore configStore) {
        return new IntegrationLoader(core, integrationRegistry, configStore);
    }

    /**
     * 状态查询工厂测试缝（包级非 private，虚方法分派）：与既有两个工厂同一时序语义——
     * 构造体末段按 存储先、装载器次、查询最后的依赖序各调用一次，子类覆写即生效
     * （查询依赖 loader 实例，故必须排在其后创建）。
     */
    IntegrationStatusQuery newIntegrationStatusQuery(IntegrationConfigStore configStore,
        IntegrationLoader loader) {
        return new IntegrationStatusQuery(configStore, loader);
    }

    /**
     * 生命周期管线工厂测试缝（包级非 private，虚方法分派）：与既有三个工厂同一时序语义——
     * 构造体末段按 存储、装载器、查询、管线 的依赖序各调用一次，子类覆写即生效
     * （管线依赖 statusQuery 实例，故必须排在其后创建）。
     */
    IntegrationLifecyclePipeline newIntegrationLifecyclePipeline(EcatCore core,
        IntegrationRegistry integrationRegistry, IntegrationConfigStore configStore,
        IntegrationLoader loader, IntegrationStatusQuery statusQuery) {
        return new IntegrationLifecyclePipeline(core, integrationRegistry, configStore, loader, statusQuery);
    }

    /**
     * 配置存储访问器（包内测试缝）：configParseCount 等包内字段随存储迁走，测试经
     * {@code manager.store()} 取所属实例后读写（测试迁移配套，设计 §3.4-B）。
     */
    IntegrationConfigStore store() {
        return configStore;
    }

    /**
     * 装载器访问器（包内测试缝）：初始依赖快照、启动池、超时集合、看门狗预算等装载侧
     * 状态随 IntegrationLoader 迁走，测试经 {@code manager.loader()} 取属主实例后读写
     * （测试迁移配套，设计 §3.4-B/C）。
     */
    IntegrationLoader loader() {
        return loader;
    }

    /**
     * 集成注册表（构造注入、向各协作类透传）：本字段是 3 处单测的反射测试缝
     * （BootFailureIsolationTest / CoreRequiresCoreGateTest / RegisteredStartupFailureMigrationTest
     * 按名 {@code getDeclaredField("integrationRegistry")} 只读），删除前须同步改写这三处测试。
     */
    private final IntegrationRegistry integrationRegistry;

    public IntegrationManager(EcatCore core, IntegrationRegistry integrationRegistry, StateManager stateManager,
        String integrationConfigPath, String integrationItemPath) {
        this.integrationRegistry = integrationRegistry;
        // 重启协调器随构造体创建（与原 systemRestarter 字段初始化同一时点、同一
        // 「构造器内 new 生产装配」语义）；重启器替身经 setSystemRestarter 委托替换。
        this.restart = new IntegrationRestartCoordinator(core);
        // 路径注入即存储创建：原 5 参构造写 static 可变路径字段（进程级全局，多实例串台），
        // 现改为按入参路径构造存储实例（3 参构造走默认值）；configStore 为 final，完成构造
        // 逻辑落在本构造器、3 参构造带默认值委托至此。缓存命中判定的路径比对保留为廉价不变量。
        this.configStore = newIntegrationConfigStore(integrationConfigPath, integrationItemPath);
        // 装载器随构造体末段创建（与存储工厂同为构造期虚调用）：TCCL 采集与 LoadJarUtils
        // 构造随装载迁入 IntegrationLoader 构造器，门面不再持有任何装载机制（R2）。
        this.loader = newIntegrationLoader(core, integrationRegistry, configStore);
        this.statusQuery = newIntegrationStatusQuery(configStore, loader);
        this.pipeline = newIntegrationLifecyclePipeline(core, integrationRegistry, configStore, loader, statusQuery);
    }

    public IntegrationManager(EcatCore core, IntegrationRegistry integrationRegistry, StateManager stateManager) {
        this(core, integrationRegistry, stateManager,
            DEFAULT_INTEGRATIONS_CONFIG_PATH, DEFAULT_INTEGRATION_ITEM_PATH);
    }

    // ==================== 装载簇委托与转发（实现归 IntegrationLoader 的迁移配套） ====================
    // A 类包内直调缝：门面保留同名同签名包级转发，测试零改（实现见 IntegrationLoader）。

    /** requires_core 版本门（静态转发）：实现与完整契约见 {@link IntegrationLoader#enforceRequiresCore}。 */
    static void enforceRequiresCore(IntegrationInfo info, String actualCoreVersion) {
        IntegrationLoader.enforceRequiresCore(info, actualCoreVersion);
    }

    /** 失败账「异常自身」描述（静态转发）：实现与格式契约见 {@link IntegrationStatusFactory#describeException}。 */
    static String describeException(Throwable failure) {
        return IntegrationStatusFactory.describeException(failure);
    }

    /** 开机装载总编排（public 委托）：九步编排与 ALL_LOADED 栅栏见 {@link IntegrationLoader#loadIntegrations}。 */
    public void loadIntegrations() {
        loader.loadIntegrations();
    }

    /**
     * 尽力回滚半加载实例（public 委托，安装链回滚也走此入口）：二级异常吞掉仅记日志、
     * 不抛的语义见 {@link IntegrationLoader#unloadIntegration}。
     */
    public void unloadIntegration(String coordinate) {
        loader.unloadIntegration(coordinate);
    }

    /** 重启类加载器只读透出（public 委托）：即 Loader 构造期采集的 TCCL。 */
    public ClassLoader getEcatClassLoader() {
        return loader.getEcatClassLoader();
    }

    /**
     * 装载器注册表单源取用点:安装链 lib 冲突检测件(core-api 组合根装配)经此读取
     * 已加载 jar 名册(LoadJarUtils.listLoadedJarFileNames 只读查询),数据不外泄
     * loader 对象。与本类 getEcatClassLoader 同型只读访问器。
     */
    public LoadJarUtils getLoadJarUtils() {
        return loader.getLoadJarUtils();
    }

    /** 广度优先查找最近父类加载器（public 委托）：BFS 规则见 {@link IntegrationLoader#findParentClassloader}。 */
    public URLClassLoader findParentClassloader(List<IntegrationInfo> loadOrder,
                                              IntegrationRegistry integrationRegistry,
                                              IntegrationInfo info) {
        return loader.findParentClassloader(loadOrder, integrationRegistry, info);
    }

    /** 看门狗下执行 onStart（包级转发，单测直驱）。 */
    void guardedOnStart(IntegrationBase integration, String coordinate, StartupLoadTracker tracker) {
        loader.guardedOnStart(integration, coordinate, tracker);
    }

    /** 开机遍历 registry 恢复 entry（包级转发，单测直驱）。 */
    void loadExistingConfigEntries(StartupLoadTracker tracker) {
        loader.loadExistingConfigEntries(tracker);
    }

    /** 看门狗下单坐标 entry 恢复（包级转发，单测直驱）。 */
    void guardedRestoreEntries(String coordinate, StartupLoadTracker tracker) {
        loader.guardedRestoreEntries(coordinate, tracker);
    }

    /** 运行时单坐标 entry 恢复（包级转发，按名反射缝：getDeclaredMethod 找到的就是本转发声明）。 */
    void loadExistingConfigEntriesForCoordinate(String coordinate, StartupLoadTracker tracker) {
        loader.loadExistingConfigEntriesForCoordinate(coordinate, tracker);
    }

    /** 启动扫描区（包级转发，单测直驱断言三级隔离点账）。 */
    void collectIntegrationInfos(Map<String, Object> itgs, Map<String, List<String>> dependencyMap,
            List<IntegrationInfo> integrationInfoList, StartupLoadTracker tracker) {
        loader.collectIntegrationInfos(itgs, dependencyMap, integrationInfoList, tracker);
    }

    /** 装载序推导（add 入口，包级转发，单测直驱）。 */
    LoadOrderResult deriveLoadOrder(IntegrationInfo candidateInfo, StartupLoadTracker tracker) {
        return loader.deriveLoadOrder(candidateInfo, tracker);
    }

    /** 装载序推导（enable 登记成员入口，包级转发，单测直驱）。 */
    LoadOrderResult deriveLoadOrderForRegisteredTarget(IntegrationInfo targetInfo, StartupLoadTracker tracker) {
        return loader.deriveLoadOrderForRegisteredTarget(targetInfo, tracker);
    }

    /** 启动失败对账（新装件形态，包级转发，单测直驱）。 */
    void migrateFailedPendingAddedIntegrations(StartupLoadTracker tracker) {
        loader.migrateFailedPendingAddedIntegrations(tracker);
    }

    /** 启动失败对账（存量件形态，包级转发，单测直驱）。 */
    void migrateFailedLoadedIntegrations(StartupLoadTracker tracker) {
        loader.migrateFailedLoadedIntegrations(tracker);
    }

    /** jar 依赖坐标扫描缓存入口（包级转发，单测直驱）。 */
    List<String> readJarDependencyCoordinates(File jarFile) {
        return loader.readJarDependencyCoordinates(jarFile);
    }

    /** 显式失效 jar 依赖扫描缓存（包级转发，单测直驱）。 */
    void invalidateJarDependencyCache() {
        loader.invalidateJarDependencyCache();
    }

    /** 运行时单坐标 entry 恢复入口（私有转发）：按名反射测试缝专用（invokePrivateMethod 找到的就是本转发）；实现见 {@link IntegrationLoader#loadExistingConfigEntriesForCoordinate(String)}。 */
    private void loadExistingConfigEntriesForCoordinate(String coordinate) {
        loader.loadExistingConfigEntriesForCoordinate(coordinate);
    }

    // ========== 重启 / 换核簇委托（实现归 IntegrationRestartCoordinator，门面薄委托） ==========

    /** 重启器只读透出（public 委托）：实现见 {@link IntegrationRestartCoordinator#getRestarter}。 */
    public SystemRestarter getSystemRestarter() {
        return restart.getRestarter();
    }

    /**
     * 重启器替身注入缝（public 委托，测试专用）：替身隔离 surefire fork 的理由与
     * 「生产装配固定构造器内 new、不得调用」的纪律见 {@link IntegrationRestartCoordinator#setRestarter}。
     *
     * @param systemRestarter 替身重启器
     */
    public void setSystemRestarter(SystemRestarter systemRestarter) {
        restart.setRestarter(systemRestarter);
    }

    // ========== 状态管理方法（实现归 IntegrationStatusQuery，门面薄委托） ==========

    /**
     * 集成安装存在性显式查询（public 委托）：yml 登记面判定、安装链判重唯一真相源语义
     * 与失败语义见 {@link IntegrationStatusQuery#isPresent}。
     *
     * @param coordinate 集成坐标 (groupId:artifactId)
     * @return true=yml 有该坐标的有效登记(未标记删除)
     */
    public boolean isIntegrationPresent(String coordinate) {
        return statusQuery.isPresent(coordinate);
    }

    /**
     * 获取集成状态（public 委托）：字段解析、显示层纠正与能力位规则见
     * {@link IntegrationStatusQuery#statusOf}。
     *
     * @param coordinate 集成坐标 (groupId:artifactId)
     * @return 集成状态信息
     *         存在性判定用 isIntegrationPresent;message 文案(含「集成不存在」)是展示语义,禁止当判据
     */
    public IntegrationStatus getIntegrationStatus(String coordinate) {
        return statusQuery.statusOf(coordinate);
    }

    /**
     * 获取所有集成状态（public 委托）：逐坐标现算的形态说明见 {@link IntegrationStatusQuery#all}。
     *
     * @return 所有集成状态列表
     */
    public List<IntegrationStatus> getAllIntegrationStatus() {
        return statusQuery.all();
    }

    /**
     * 检查集成是否处于 PENDING_* 状态（锁定）（public 委托）：实现见 {@link IntegrationStatusQuery#isLocked}。
     *
     * @param coordinate 集成坐标
     * @return 如果处于锁定状态返回 true
     */
    public boolean isIntegrationLocked(String coordinate) {
        return statusQuery.isLocked(coordinate);
    }

    /**
     * 检查是否有待重启的集成（public 委托）：实现见 {@link IntegrationStatusQuery#hasPendingIntegrations}。
     *
     * @return 如果有待重启的集成返回 true
     */
    public boolean hasPendingIntegrations() {
        return statusQuery.hasPendingIntegrations();
    }

    // ========== 核心控制方法 ==========

    /**
     * 新增集成（public 委托）：步骤序列、保序铁律（热加载先执行后落盘）与读快照两类底图
     * 规则见 {@link IntegrationLifecyclePipeline#add}。
     *
     * @param coordinate 集成坐标 (groupId:artifactId)
     * @param config 集成配置
     * @return 集成状态（RUNNING 或 PENDING_ADDED）
     */
    public IntegrationStatus addIntegration(String coordinate, Map<String, Object> config) {
        return pipeline.add(coordinate, config);
    }

    /**
     * 启用集成 (STOPPED → RUNNING)（public 委托）：步骤序列、执行段整段同一 try 的回滚
     * 边界与条目缺席守卫外发事件（E7）见 {@link IntegrationLifecyclePipeline#enable}。
     *
     * @param coordinate 集成坐标
     * @return 集成状态
     */
    public IntegrationStatus enableIntegration(String coordinate) {
        return pipeline.enable(coordinate);
    }

    /**
     * 停用集成 (RUNNING → STOPPED)（public 委托）：步骤序列与「先落盘后 onPause、回调异常
     * 不回滚」的保序铁律见 {@link IntegrationLifecyclePipeline#disable}。
     *
     * @param coordinate 集成坐标
     * @return 集成状态
     */
    public IntegrationStatus disableIntegration(String coordinate) {
        return pipeline.disable(coordinate);
    }

    /**
     * 卸载集成 (RUNNING/STOPPED → PENDING_REMOVED)（public 委托）：步骤序列与「先注销
     * ConfigFlow 后落盘、条目缺席守卫外发事件」（M4′）见 {@link IntegrationLifecyclePipeline#remove}。
     *
     * @param coordinate 集成坐标
     * @return 集成状态
     */
    public IntegrationStatus removeIntegration(String coordinate) {
        return pipeline.remove(coordinate);
    }

    /**
     * 升级集成 (→ PENDING_UPGRADE)（public 委托）：步骤序列与「无执行段、版本号当场改新」
     * 的语义见 {@link IntegrationLifecyclePipeline#upgrade}。
     *
     * @param coordinate 集成坐标
     * @param newVersion 新版本号
     * @return 集成状态
     */
    public IntegrationStatus upgradeIntegration(String coordinate, String newVersion) {
        return pipeline.upgrade(coordinate, newVersion);
    }

    /**
     * 重启系统（默认原因 RESTART_REQUESTED：页内重启）（public 委托）。
     *
     * @param delaySeconds 延迟秒数
     */
    public void restartSystem(int delaySeconds) {
        restart.restart(ExitReason.RESTART_REQUESTED, delaySeconds);
    }

    /**
     * 重启系统并带退出原因（public 委托）：守护管道宣告原因与配对码语义见
     * {@link IntegrationRestartCoordinator#restart}。
     *
     * @param reason       退出原因（与码配对，契约见 {@link ExitReason}）
     * @param delaySeconds 延迟秒数
     */
    public void restartSystem(ExitReason reason, int delaySeconds) {
        restart.restart(reason, delaySeconds);
    }

    /**
     * 使用默认延迟（5秒）重启系统（public 委托）
     */
    public void restartSystem() {
        restart.restart(ExitReason.RESTART_REQUESTED, SystemRestarter.getDefaultDelaySeconds());
    }

    /**
     * 受护形态查询（public 委托）：supervisor 接管形态、运行中 supervisor 声明的 ABI、
     * 当前核版本；core-api 升级发起前的受护在场检测以此为准。实现见
     * {@link IntegrationRestartCoordinator#supervisorInfo}。
     */
    public SupervisorInfo getSupervisorInfo() {
        return restart.supervisorInfo();
    }

    /**
     * 执行 core 自升级切换（public 委托）：fail-closed 五判据、准入门、发起段失败当场
     * 作废计划并原文重抛的完整契约见 {@link IntegrationRestartCoordinator#switchToCore}。
     *
     * @param planId 平台计划 id（升级队列中已入队）
     * @throws IllegalArgumentException 计划不存在
     * @throws IllegalStateException 各校验不过或 SWITCH 写出失败
     */
    public void switchToCore(String planId) {
        restart.switchToCore(planId);
    }

    // 加载完整配置（自动创建文件）。读缓存：stat 戳未变直接返回解析快照的深拷贝（实体归 IntegrationConfigStore）。
    public Map<String, Map<String, Object>> loadIntegrationsConfig() {
        return configStore.loadIntegrationsConfig();
    }

    // 保存core/integrations.yml单个集成配置（追加模式）
    public void saveIntegrationConfig(String integrationName, Map<String, Object> integrationConfig) {
        configStore.saveIntegrationConfig(integrationName, integrationConfig);
    }

    // 覆盖更新core/integrations.yml完整配置
    public void updateIntegrationsConfig(Map<String, Map<String, Object>> config) {
        configStore.updateIntegrationsConfig(config);
    }

    // 加载integrations/xx.yml单个集成的配置
    public Map<String, Object> loadConfig(String integrationName) {
        return configStore.loadConfig(integrationName);
    }

    // 保存integrations/xx.yml单个集成的配置
    public void saveConfig(String integrationName, Map<String, Object> config) {
        configStore.saveConfig(integrationName, config);
    }

    /**
     * 添加或修改属性到YAML数据中（支持嵌套路径）
     * 例如：setProperty(config, "parent.child.key", "value")
     * @param config YAML数据Map
     * @param path 键路径，使用点号分隔嵌套层级
     * @param value 要设置的值
     */
    public void setProperty(Map<String, Object> config, String path, Object value) {
        configStore.setProperty(config, path, value);
    }

    /**
     * 删除属性（支持嵌套路径），不会保存到yml文件
     * @param config YAML数据Map
     * @param path 要删除的键路径，例如 "asd.dds.test"
     * @return 是否成功删除（路径不存在或正常删除返回true；路径节点非Map返回false）
     */
    public boolean removeProperty(Map<String, Object> config, String path) {
        return configStore.removeProperty(config, path);
    }

}
