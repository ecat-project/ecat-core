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
import com.ecat.core.Bus.BusRegistry;
import com.ecat.core.Bus.BusTopic;
import com.ecat.core.Bus.event.AllLoadedEvent;
import com.ecat.core.Bus.event.BusEvent;
import com.ecat.core.Bus.event.EventContext;
import com.ecat.core.Observability.StartupReportHolder;
import com.ecat.core.Task.GuardedExecutor;
import com.ecat.core.Task.NamedThreadFactory;
import com.ecat.core.Version.CoreVersionMismatchException;
import com.ecat.core.Version.CoreVersions;
import com.ecat.core.Version.Version;
import com.ecat.core.Version.VersionRange;
import com.ecat.core.Utils.LoadJarUtils;
import com.ecat.core.Utils.MavenDependencyParser;
import com.ecat.core.Utils.CustomClassLoader;
import com.ecat.core.Utils.EcatClassLoader;
import com.ecat.core.Utils.IntegrationConfigParseException;
import com.ecat.core.Utils.JarDependencyLoader;
import com.ecat.core.Utils.JarScanException;
import com.ecat.core.Utils.LoadJarResult;
import com.ecat.core.Utils.LoadOrderResult;
import com.ecat.core.Utils.LogFactory;
import com.ecat.core.Utils.Log;
import com.ecat.core.Utils.Mdc.LogScope;
import com.ecat.core.Utils.Mdc.MdcExecutorService;
import com.ecat.core.ConfigEntry.ConfigEntry;
import com.ecat.core.ConfigEntry.ConfigEntryRegistry;
import com.ecat.core.ConfigFlow.AbstractConfigFlow;
import com.ecat.core.ConfigFlow.ConfigFlowRegistry;

import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 集成装载器：装载/卸载、类加载器选择与父加载器查找、
 * 装载序推导（三入口）、jar 依赖扫描缓存、entry 恢复、boot 装载编排与三段收敛、初始依赖
 * 快照与层级判定谓词、看门狗预算与超时件集合、启动池。
 *
 * <p>包内可见、非 final——测试缝靠继承：子类覆写包级虚方法 {@link #instantiateIntegration}
 * 跳过真实 jar 装载、覆写 {@link #unloadIntegration} 模拟回滚失败（门面经包级虚工厂
 * {@code newIntegrationLoader(...)} 创建本类，测试覆写该工厂接入子类）。方法体自门面
 * 原样迁移，行为面不变；失败文本族静态纯函数归 {@link IntegrationStatusFactory}
 * （boot catch 与启动对账经工厂取文本，且本类不得反向依赖门面）。
 *
 * @author coffee
 */
class IntegrationLoader {

    private final EcatCore core;
    private final IntegrationRegistry integrationRegistry;
    private final IntegrationConfigStore configStore;


    // ==================== jar 依赖扫描缓存（F4） ====================

    /** jar 依赖缓存槽：stat 戳 + 依赖坐标（不可变列表，命中时拷出可变副本）。 */
    private static final class JarDependencyCacheEntry {
        private final IntegrationConfigStore.FileStatStamp stamp;
        private final List<String> dependencyCoordinates;

        JarDependencyCacheEntry(IntegrationConfigStore.FileStatStamp stamp, List<String> dependencyCoordinates) {
            this.stamp = stamp;
            this.dependencyCoordinates = dependencyCoordinates;
        }
    }

    /** jar 依赖坐标缓存（F4）：key = jar 绝对路径。条目随 stat 变化自然失效；重启即清空。 */
    private final ConcurrentHashMap<String, JarDependencyCacheEntry> jarDependencyCache = new ConcurrentHashMap<>();

    /** jar 实际扫描次数（JarFile 开 + ecat-config.yml 解析，仅 miss 递增）：包内可见，单测断言缓存命中。 */
    final AtomicLong jarScanCount = new AtomicLong();

    /**
     * 启动契约：单次 createEntry 的耗时预算（毫秒），超限即 WARN 点名（见 {@link #warnIfCreateEntryBlocking}）。
     * 包内可见供单测收紧预算（默认 5000）。
     */
    long createEntryBudgetMs = 5000L;

    /**
     * 硬超时看门狗预算（毫秒）：启动期 onStart / entry 恢复整段经 GuardedExecutor 执行
     * （arch-review 27 号 W1），超时→该集成被跳过+点账、启动继续完成。
     * 包内可见供单测收紧预算（默认取 {@code ecat.guarded.timeout-ms}，未配置 60s）。
     */
    long guardedTimeoutMs = GuardedExecutor.defaultTimeoutMs();

    /** 启动期被看门狗超时跳过的坐标：其 entry 恢复一并跳过（onStart 挂死的集成不该再喂 entry）。 */
    final Set<String> startupTimedOutCoordinates = java.util.concurrent.ConcurrentHashMap.newKeySet();



    private final URLClassLoader restartClassLoader;
    private final LoadJarUtils loadJarUtils;
    ExecutorService executorService = MdcExecutorService.wrap(Executors.newFixedThreadPool(1, new NamedThreadFactory("integration-manager")));

    // 初始依赖关系快照（系统启动时的依赖关系）
    // 用于判断 ClassLoader 层级是否需要调整
    Map<String, List<String>> initialDependencyGraph;

    Log log;


    IntegrationLoader(EcatCore core, IntegrationRegistry integrationRegistry, IntegrationConfigStore configStore) {
        this.core = core;
        this.integrationRegistry = integrationRegistry;
        this.configStore = configStore;
        this.log = LogFactory.getLogger(getClass());
        ClassLoader classLoader = Thread.currentThread().getContextClassLoader();
        // if classLoader is instance of URLClassLoader, set restartClassLoader to classLoader
        if (classLoader instanceof URLClassLoader) {
            this.restartClassLoader = (URLClassLoader) classLoader;
        }
        else{
            throw new RuntimeException("Thread.currentThread().getContextClassLoader() is not URLClassLoader");
        }
        this.loadJarUtils = new LoadJarUtils(core, restartClassLoader);
    }


    // ==================== ConfigEntry 相关便捷方法 ====================

    /**
     * 获取配置条目注册器
     *
     * @return ConfigEntryRegistry，如果 core 不可用则返回 null
     */
    private ConfigEntryRegistry getEntryRegistry() {
        return core != null ? core.getEntryRegistry() : null;
    }

    /**
     * 获取 Flow 注册器
     *
     * @return ConfigFlowRegistry，如果 core 不可用则返回 null
     */
    private ConfigFlowRegistry getFlowRegistry() {
        return core != null ? core.getFlowRegistry() : null;
    }

    /**
     * 获取事件总线注册器
     *
     * @return BusRegistry，如果 core 不可用则返回 null
     */
    private BusRegistry getBusRegistry() {
        return core != null ? core.getBusRegistry() : null;
    }

    /**
     * 注册集成的 ConfigFlow
     *
     * @param coordinate 集成标识
     * @param integration 集成实例
     */
    private void registerConfigFlow(String coordinate, IntegrationBase integration) {
        ConfigFlowRegistry flowRegistry = getFlowRegistry();
        if (flowRegistry == null) {
            log.warn("ConfigFlowRegistry not available, skip flow registration");
            return;
        }

        // 通过接口方法获取 Flow (无需反射)
        AbstractConfigFlow flow = integration.getConfigFlow();
        if (flow != null) {
            flowRegistry.registerFlow(coordinate, flow);
            log.info("Registered config flow for: {} -> {}", coordinate, flow.getClass().getSimpleName());
        } else {
            log.debug("No config flow provided by: {}", coordinate);
        }
    }

    // ==================== 运行时单集成加载（enable/add 共用）====================

    /**
     * requires_core 加载门：检查集成声明的 core 版本约束是否被当前 core 版本满足。
     * 任何不满足/缺失/无法解析形态都以 CoreVersionMismatchException 拒绝——版本契约
     * fail-closed，解析兜底与默认约束兜底均为禁区。
     *
     * <p>包级静态纯函数（无 IO 无状态）：测试直接驱动，actual 版本由调用方传入，
     * 生产调用点传 {@link CoreVersions#current()}。
     *
     * @param info              集成信息（requiresCore 来自 ecat-config.yml，经 JarDependencyLoader 解析）
     * @param actualCoreVersion 当前 core 版本（CoreVersions.current()，非 null）
     * @throws CoreVersionMismatchException 不满足/缺失/解析失败三种形态，message 自带三要素与修复指引；放行=正常返回
     */
    static void enforceRequiresCore(IntegrationInfo info, String actualCoreVersion) {
        String constraint = info.getRequiresCore();
        if (constraint == null) {
            throw new CoreVersionMismatchException(info.getCoordinate(), null, actualCoreVersion,
                "集成 " + info.getCoordinate() + " 未声明 requires_core(缺失=null)——拒绝加载;"
                    + "修复=在 ecat-config.yml 显式声明 requires_core");
        }
        try {
            VersionRange range = VersionRange.parse(constraint);
            if (!range.satisfies(Version.parse(actualCoreVersion))) {
                throw new CoreVersionMismatchException(info.getCoordinate(), constraint, actualCoreVersion,
                    "集成 " + info.getCoordinate() + " 的 requires_core(" + constraint
                        + ") 与当前 core 版本(" + actualCoreVersion + ")不满足——拒绝加载;"
                        + "修复=升级 core 或刷集成 requires_core(重刻期=归一清单动作)");
            }
        } catch (IllegalArgumentException e) {
            throw new CoreVersionMismatchException(info.getCoordinate(), constraint, actualCoreVersion,
                "集成 " + info.getCoordinate() + " 的 requires_core 约束无法解析: " + constraint
                    + "(core=" + actualCoreVersion + ")——拒绝加载;修复=修正约束语法", e);
        }
    }

    /**
     * 运行时加载单个集成（单参数便捷重载）。
     *
     * <p>应用场景：enableIntegration 启用一个「启动时 disabled、从未加载」的集成时，
     * 需要就地完成与启动期等价的加载（实例化 + onLoad + register + registerConfigFlow + onInit + onStart）。
     *
     * <p>loadOrder 仅含自身即可——前提是已通过 requiresClassLoaderHierarchyChange=false 校验：
     * 它保证该集成的每个直接依赖都是已发布 childClassLoader 的共享节点，
     * findParentClassloader 会从 live registry 直接命中，无需 loadOrder 递归。
     * 若 requiresClassLoaderHierarchyChange=true，调用方必须走 PENDING_ADDED/重启分支，不应进入此处。
     *
     * @param info 集成信息（groupId/artifactId/version/className/dependencies 齐全）
     * @return 加载完成的 IntegrationBase 实例
     */
    IntegrationBase loadSingleIntegration(IntegrationInfo info) throws Exception {
        return loadSingleIntegration(info, Collections.singletonList(info), null);
    }

    /**
     * 加载单个集成的完整生命周期：instantiateIntegration → onLoad → register → registerConfigFlow → onInit → onStart。
     *
     * <p>启动与 add 热加载传入 {@link #deriveLoadOrder(IntegrationInfo, StartupLoadTracker)}
     * 的全图 loadOrder，供 findParentClassloader 递归未注册/未发布的依赖链；enable 的单参数
     * 重载在其前置校验保证直接依赖可直达时才传自身。tracker 仅启动期非 null，用于分集成
     * 健康报告；运行时传 null 不计入启动报告。
     *
     * <p>严格模式：任意环节失败即向上抛出，由调用方（enable/add）负责回滚 yml 状态，
     * 避免出现「yml 标 RUNNING 但无实例/无 flow」的僵尸态。
     *
     * @param info      集成信息
     * @param loadOrder 用于 findParentClassloader 递归的 IntegrationInfo 列表
     * @param tracker   启动耗时追踪器（启动期传入；运行时传 null 不记录）
     * @return 加载完成的 IntegrationBase 实例
     */
    IntegrationBase loadSingleIntegration(IntegrationInfo info, List<IntegrationInfo> loadOrder,
                                                  StartupLoadTracker tracker) throws Exception {
        // requires_core 门：任何 ClassLoader/实例化动作之前执法（三入口咽喉一次插门全覆盖）
        enforceRequiresCore(info, CoreVersions.current());
        long startNanos = System.nanoTime();
        LoadJarResult checkService = instantiateIntegration(info, loadOrder);
        IntegrationBase integration = checkService.getIntegration();
        IntegrationLoadOption loadOption = new IntegrationLoadOption(checkService.getClassLoader());
        loadOption.setIntegrationInfo(info);

        integration.onLoad(core, loadOption);
        integrationRegistry.register(info.getCoordinate(), integration);
        registerConfigFlow(info.getCoordinate(), integration);
        integration.onInit();
        guardedOnStart(integration, info.getCoordinate(), tracker);
        if (tracker != null) {
            tracker.recordLoadNanos(info.getCoordinate(), System.nanoTime() - startNanos);
        }
        return integration;
    }

    /**
     * 看门狗下执行 onStart（arch-review 27 号 W1）：挂死的 onStart 不再拖死整个启动——
     * 超时时刻 future 以 TimeoutException 完成，本方法向上抛出（启动期调用方记 failure 继续
     * 加载他人；运行时 enable 路径维持「任意失败→回滚」契约）。超时坐标记入
     * {@code startupTimedOutCoordinates}，entry 恢复阶段跳过该集成。
     *
     * <p>gate=坐标：同集成 onStart 天然串行，异集成互不阻塞。不可中断的 onStart 在超时后
     * 继续占用 guarded 池槽位直到自然结束（有界隔离，见 GuardedExecutor 诚实边界）。
     */
    void guardedOnStart(IntegrationBase integration, String coordinate, StartupLoadTracker tracker) {
        GuardedExecutor.GuardedFuture<?> future;
        try {
            future = GuardedExecutor.submit(coordinate, "onStart:" + coordinate,
                    () -> {
                        integration.onStart();
                        return null;
                    }, guardedTimeoutMs);
        } catch (RejectedExecutionException e) {
            // 池满：视为该集成本次启动失败（有账：GuardedExecutor stats 已点名）
            throw new RuntimeException("onStart 提交被拒(看门狗池满): " + coordinate, e);
        }
        try {
            future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TimeoutException) {
                startupTimedOutCoordinates.add(coordinate);
                if (tracker != null) {
                    tracker.recordTimeout(coordinate, "onStart");
                }
            }
            throw new RuntimeException("onStart 失败: " + coordinate, cause);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RuntimeException("onStart 等待被中断: " + coordinate, e);
        }
    }

    /**
     * 物理加载：解析 JAR 路径、收集依赖 JAR、选择 ClassLoader、反射构造 IntegrationBase。
     *
     * <p>包级虚方法（原门面 protected 缝迁入本类）：单元测试经门面 newIntegrationLoader
     * 工厂注入本类子类、覆盖此缝隙跳过真实 JAR 加载，仅验证生命周期编排。
     *
     * @param info      集成信息
     * @param loadOrder 用于 ClassLoader 选择的 IntegrationInfo 列表
     * @return LoadJarResult（IntegrationBase 实例 + 其 ClassLoader）
     */
    LoadJarResult instantiateIntegration(IntegrationInfo info, List<IntegrationInfo> loadOrder) throws Exception {
        String groupId = info.getGroupId();
        String artifactId = info.getArtifactId();
        String version = info.getVersion();
        String className = info.getClassName();

        String localRepoPath = System.getProperty("user.home") + "/.m2/repository";
        String jarPath = localRepoPath + "/" + groupId.replace('.', '/') + "/" + artifactId + "/" + version + "/" + artifactId + "-" + version + ".jar";
        File jarFile = new File(jarPath);
        if (!jarFile.exists()) {
            throw new RuntimeException("JAR 文件 " + jarPath + " 不存在，请检查本地 Maven 仓库。");
        }

        // 收集依赖 JAR 路径并透传给 loadJar。
        // 注意：MavenDependencyParser 会解析出部分无效路径（如 junit/null、未解析的 ${project.version} 测试依赖），
        // loadJar 实际只从主 jarPath 解析嵌套 jar、不使用 depJarPath，因此这些无效路径必须容忍——
        // 若在此抛异常会导致几乎所有集成加载失败（历史教训：此处不能做强校验）。
        List<String> pathList = new ArrayList<>();
        for (String djarpath : MavenDependencyParser.getDependencyJarPaths(jarPath)) {
            pathList.add(djarpath);
        }

        URLClassLoader classLoader = selectClassLoader(info, loadOrder);
        return loadJarUtils.loadJar(jarFile.getPath(), pathList.toArray(new String[0]), classLoader, className);
    }

    /**
     * 选择集成的 ClassLoader（与启动期 loadIntegrations 内联逻辑一致）。
     *
     * <p>优先使用被依赖集成的 childClassLoader（findParentClassloader 在 live registry 中 BFS 查找）；
     * 被依赖节点(isDepended) 与叶子节点走不同分支；最后按 isolatedPackages 配置包隔离层。
     */
    private URLClassLoader selectClassLoader(IntegrationInfo info, List<IntegrationInfo> loadOrder) throws IOException {
        URLClassLoader classLoader = null;

        URLClassLoader childClassLoader = findParentClassloader(loadOrder, integrationRegistry, info);

        if (info.isDepended()) {
            if (childClassLoader == null) {
                // find a tree root classloader node, merge to ecat core classloader as child node
                // Ecat Common Dependencies
                // i.e integration-ecat-common
                classLoader = loadJarUtils.getEcatCoreClassLoader();
            } else {
                if (childClassLoader.equals(loadJarUtils.getEcatCoreClassLoader())) {
                    // Ecat Core Dependencies + Ecat Common Dependencies
                    // i.e integration-ecat-core-ruoyi integration-modbus
                    classLoader = loadJarUtils.getEcatDependentClassLoader();
                } else {
                    // method 1
                    // find middle node between parent and other Ecat Dependent integration
                    // i.e integration-env-data-manager
                    // 适用于springboot被架的被依赖集成加载，因为引用关系被springboot的bean处理好了
                    // 如果是一个父节点有多个依赖子节点，且子节点间存在相互依赖，并且被依赖的子节点还依赖第三方jar
                    // 则需要抽取公共依赖jar到common或父节点下新建一个公共依赖集成，在此集成下再挂载子节点，确保依赖关系正确
                    // classLoader = new CustomClassLoader(new URL[0], childClassLoader);

                    // method 2
                    // for common dependencies import using, this integration can be loaded by parent's childClassLoader
                    // other leaf integration which depended this integration will be loaded by parent childClassLoader's CustomClassLoader
                    // i.e integration-env-data-manager
                    classLoader = childClassLoader;
                }
            }
        } else {
            // use parent's childClassLoader first
            // if not found, then use the base class loader as parent class loader or directly using the base class loader
            if (childClassLoader != null) {
                if (childClassLoader.equals(loadJarUtils.getEcatCoreClassLoader())) {
                    // find root classloader leaf node, but root classloader child node must be a trunk for design (like dependent classloader)
                    // this mean this integration is a leaf node and parent don't have childClassLoader,
                    // so change to dependent classloader leaf node
                    // i.e integration-saimosen‘s childClassLoader is found by integration-ecat-common
                    classLoader = new CustomClassLoader(new URL[0], loadJarUtils.getEcatDependentClassLoader());
                } else {
                    // find non root classloader leaf node
                    // i.e env-device-manager's childClassLoader is found by integration-ecat-core-ruoyi
                    // 为了让基于框架如ruoyi的集成内部Controller使用自己Integration内所有代码包括IntegrationBase子类代码，需要将此类场景的集成加载方式交给框架集成自己负责，
                    // 比如springboot框架需要用LaunchedURLClassLoader来处理下属集成的class加载，其他框架不一定。
                    // 因此parent需要控制返回的childClassLoader是LaunchedURLClassLoader还是new CustomClassLoader(new URL[0], launchedURLClassLoader);
                    classLoader = childClassLoader;
                }
            } else {
                // Single Integration without any depended integration, temporarily use the dependent classloader
                // i.e integration-env-device-calibration
                classLoader = loadJarUtils.getEcatDependentClassLoader();
            }
        }

        // 递归查找被依赖集成loadOption是否有childClassloader
        // TODO:注意这里只能串行执行无法并发，如果并发必须确保被依赖集成必须早于当前集成完成加载

        // 隔离包配置：如果集成声明了 isolated_packages，在选定 classloader 外包装隔离层
        URLClassLoader rawSelectedLoader = classLoader;
        classLoader = createIsolatedClassLoader(classLoader, info);
        // 类加载器选路审计（bug-20261010-172827 族谱断链案的常设 debug 痕迹）：
        // 只记决策字段与加载器身份，禁 dump URL 全量（debug 开启时单行可达 KB 级）。
        log.debug("classloader selected coordinate={} isDepended={} parentFound={} rawLoader={} finalLoader={} finalLoaderUrlCount={}",
            info.getCoordinate(), info.isDepended(), childClassLoader != null,
            rawSelectedLoader.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(rawSelectedLoader)),
            classLoader.getClass().getSimpleName() + "@" + Integer.toHexString(System.identityHashCode(classLoader)),
            classLoader.getURLs().length);
        return classLoader;
    }

    /**
     * 为运行时加载构造 IntegrationInfo：扫描 JAR 入口类 + 读取依赖信息 + 计算 isDepended。
     *
     * <p>镜像启动期构造：readPartialIntegrationInfoFromJar + 主配置字段（groupId/artifactId/version/className）。
     * isDepended 复用 {@link #findDependents}（扫描其他已启用集成的 JAR 依赖），与启动期 getLoadOrder 的
     * isDepended 计算（dependencyMap 中是否被任何集成依赖）语义一致。
     *
     * @param groupId    Maven groupId
     * @param artifactId Maven artifactId
     * @param version    Maven version
     * @return 齐备的 IntegrationInfo
     */
    IntegrationInfo buildIntegrationInfo(String groupId, String artifactId, String version) throws Exception {
        String jarPath = getJarPath(groupId, artifactId, version);
        File jarFile = new File(jarPath);
        if (!jarFile.exists()) {
            throw new RuntimeException("JAR 文件不存在: " + jarPath);
        }

        String className = JarDependencyLoader.scanIntegrationEntryClass(jarFile);
        IntegrationInfo info = JarDependencyLoader.readPartialIntegrationInfoFromJar(jarFile);
        info.setArtifactId(artifactId);
        info.setGroupId(groupId);
        info.setVersion(version);
        info.setClassName(className);
        info.setEnabled(true);
        info.setDepended(!findDependents(info.getCoordinate()).isEmpty());
        return info;
    }

    /**
     * 运行时加载新集成后，将其作为新 dependent 同步进初始依赖快照。
     *
     * <p>否则 initialDependencyGraph 会与实际依赖结构漂移，导致后续 enable/remove 的
     * requiresHierarchyChange 判定不准确。
     *
     * @param info 新加载集成的 IntegrationInfo（含其依赖列表）
     */
    void recordLoadedInSnapshot(IntegrationInfo info) {
        if (initialDependencyGraph == null) {
            initialDependencyGraph = new HashMap<>();
        }
        String coordinate = info.getCoordinate();
        List<DependencyInfo> deps = info.getDependencyInfoList();
        if (deps == null || deps.isEmpty()) {
            return;
        }
        for (DependencyInfo dep : deps) {
            String depCoordinate = dep.getCoordinate();
            List<String> dependents = initialDependencyGraph.computeIfAbsent(depCoordinate, k -> new ArrayList<>());
            if (!dependents.contains(coordinate)) {
                dependents.add(coordinate);
            }
        }
        log.info("运行时加载集成 {}，已更新初始依赖快照", coordinate);
    }

    /**
     * 尽力回滚：卸载已部分加载的集成。
     *
     * <p>当 loadSingleIntegration 在 register/registerConfigFlow 之后、onInit/onStart 之前失败时调用，
     * 清除半加载残留（注销实例 + 注销 flow + onPause）。二级异常被吞掉仅记日志，避免掩盖原始失败原因。
     *
     * @param coordinate 集成坐标
     */
    void unloadIntegration(String coordinate) {
        try {
            IntegrationBase integration = integrationRegistry.getIntegration(coordinate);
            if (integration != null) {
                try {
                    integration.onPause();
                } catch (Exception pe) {
                    log.warn("回滚 onPause 失败 {}: {}", coordinate, pe.getMessage());
                }
            }
            integrationRegistry.unregister(coordinate);
            ConfigFlowRegistry flowRegistry = getFlowRegistry();
            if (flowRegistry != null) {
                flowRegistry.unregisterFlow(coordinate);
            }
        } catch (Exception e) {
            log.warn("回滚卸载集成 {} 失败: {}", coordinate, e.getMessage());
        }
    }

    /**
     * 加载所有已加载集成的现有 ConfigEntries
     * <p>
     * 在所有集成启动完成后调用，从持久化条目重新创建设备。
     * 仅启动期调用（运行时 enable 走单坐标 {@link #loadExistingConfigEntriesForCoordinate(String)}）。
     */
    void loadExistingConfigEntries(StartupLoadTracker tracker) {
        ConfigEntryRegistry entryRegistry = getEntryRegistry();
        if (entryRegistry == null) {
            log.debug("ConfigEntryRegistry not available");
            return;
        }

        for (String coordinate : integrationRegistry.getAllCoordinates()) {
            if (startupTimedOutCoordinates.contains(coordinate)) {
                log.warn("集成 {} 的 onStart 已被看门狗超时跳过, entry 恢复一并跳过", coordinate);
                tracker.recordTimeout(coordinate, "entry-restore:skipped");
                tracker.recordFailure(coordinate, "entry-restore:skipped-onStart-timeout");
                continue;
            }
            guardedRestoreEntries(coordinate, tracker);
        }
    }

    /**
     * 看门狗下执行单坐标 entry 恢复（gate=坐标）：挂死的 createEntry/mergeEntries 整段
     * 超时后本坐标被放弃（剩余 entry 跳过、标 FAILED 点账），其他坐标照常恢复，启动永远完成。
     */
    void guardedRestoreEntries(String coordinate, StartupLoadTracker tracker) {
        GuardedExecutor.GuardedFuture<?> future;
        try {
            future = GuardedExecutor.submit(coordinate, "entry-restore:" + coordinate,
                    () -> {
                        loadExistingConfigEntriesForCoordinate(coordinate, tracker);
                        return null;
                    }, guardedTimeoutMs);
        } catch (RejectedExecutionException e) {
            log.error("集成 {} entry 恢复提交被拒(看门狗池满): {}", coordinate, e.getMessage());
            tracker.recordFailure(coordinate, "entry-restore:rejected");
            return;
        }
        try {
            future.get();
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof TimeoutException) {
                log.error("集成 {} entry 恢复超时({}ms), 本集成剩余 entry 跳过, 继续其他集成, stats={}",
                        coordinate, guardedTimeoutMs, GuardedExecutor.getStats());
                tracker.recordTimeout(coordinate, "entry-restore");
                tracker.recordFailure(coordinate, "entry-restore:timeout");
            } else {
                // loadExistingConfigEntriesForCoordinate 内部已 per-entry 容错；到这里的非超时异常
                // 属未预期路径，记失败但不中断启动
                log.error("集成 {} entry 恢复异常", coordinate, cause);
                tracker.recordFailure(coordinate, "entry-restore:" + cause);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("集成 {} entry 恢复等待被中断", coordinate);
            tracker.recordFailure(coordinate, "entry-restore:interrupted");
        }
    }

    /**
     * 加载指定集成的现有 ConfigEntries（运行时 enable 复用入口，不计入启动报告）
     */
    void loadExistingConfigEntriesForCoordinate(String coordinate) {
        loadExistingConfigEntriesForCoordinate(coordinate, null);
    }

    /**
     * 加载指定集成的现有 ConfigEntries
     * <p>
     * 流程：
     * 1. 从 Registry 获取该集成的所有 entries
     * 2. 调用 integration.mergeEntries() 进行版本升级
     * 3. 如果有合并结果，持久化并使用合并后的 entries
     * 4. 对每个启用的 entry 调用 createEntry()
     *
     * <p>包内可见：单测直接驱动（注入假集成断言启动报告内容）。
     *
     * @param coordinate 集成坐标
     * @param tracker    启动耗时追踪器（启动期传入；运行时传 null 不记录）
     */
    void loadExistingConfigEntriesForCoordinate(String coordinate, StartupLoadTracker tracker) {
        ConfigEntryRegistry entryRegistry = getEntryRegistry();
        if (entryRegistry == null) {
            return;
        }

        IntegrationBase integration = integrationRegistry.getIntegration(coordinate);
        if (integration == null) {
            return;
        }

        List<ConfigEntry> entries = entryRegistry.listByCoordinate(coordinate);

        log.info("Loading {} existing entries for {}", entries.size(), coordinate);

        long coordinateStartNanos = System.nanoTime();
        try {
            // 1. 调用 mergeEntries() 进行版本升级
            List<ConfigEntry> mergedEntries = integration.mergeEntries(entries);
            if (mergedEntries != null) {
                // 2. 持久化合并后的 entries
                for (ConfigEntry merged : mergedEntries) {
                    entryRegistry.updateEntry(merged.getEntryId(), merged);
                }
                entries = mergedEntries;
                log.info("Merged {} entries for {}", entries.size(), coordinate);
            }

            // 3. 创建设备
            for (ConfigEntry entry : entries) {
                if (!entry.isEnabled()) {
                    continue;
                }
                // 逐 entry 身份 scope（223801 E3 修复）：循环体（含失败日志）期间 entry.id 入 MDC，
                // 错误限频签名按受害 entry 分窗——同错误点死的多个 entry 各自首条明细放行、汇总行可
                // 说出是谁的。本点位是 core logger，ClassLoaderCoordinateFilter 不写 coordinate，
                // 受害者身份只能来自这里；scope 同时让集成侧回调日志与 CommTrace 白赚 entry.id 归属。
                try (LogScope entryScope = LogScope.entry(entry.getEntryId())) {
                    try {
                        long entryStartNanos = System.nanoTime();
                        integration.createEntry(entry);
                        warnIfCreateEntryBlocking(entry.getEntryId(), coordinate,
                                System.nanoTime() - entryStartNanos);
                        log.info("Loaded entry: {} for {}", entry.getEntryId(), coordinate);
                        if (tracker != null) {
                            tracker.recordEntryRestored();
                        }
                    } catch (UnsupportedOperationException e) {
                        // Integration doesn't support ConfigEntry, skip this integration
                        log.debug("Integration {} doesn't support ConfigEntry", coordinate);
                        break;
                    } catch (Exception e) {
                        log.error("Failed to load entry {}: {}", entry.getEntryId(), e.getMessage());
                        if (tracker != null) {
                            tracker.recordFailure(coordinate, "entry:" + entry.getEntryId());
                        }
                    }
                }
            }

            // 4. 通知集成所有已持久化 entry 加载完毕（即使 entries 为空也必须调用）
            try {
                integration.onAllExistEntriesLoaded(entries);
                log.info("All entries loaded for {}, ready={}", coordinate,
                    integration.isReady());
            } catch (UnsupportedOperationException e) {
                log.debug("Integration {} doesn't support onAllExistEntriesLoaded", coordinate);
            } catch (Exception e) {
                log.error("onAllExistEntriesLoaded failed for {}: {}", coordinate, e.getMessage());
                if (tracker != null) {
                    tracker.recordFailure(coordinate, "onAllExistEntriesLoaded");
                }
            }
        } finally {
            if (tracker != null) {
                tracker.recordEntryRestoreNanos(coordinate, System.nanoTime() - coordinateStartNanos);
            }
        }
    }

    /**
     * 启动契约执法点（C1 立法）：createEntry 禁阻塞。
     *
     * <p>createEntry 只允许做对象构建与注册（毫秒级）；连接建立/健康检查/外部依赖等待必须移到
     * 集成自拥后台线程（参照 vision-analysis 后台拉起改造），设备按 late-ready 收口
     * （markReady 只在真能供数后）。超预算即 WARN 点名——新代码此为契约违规；
     * 存量慢集成（串口首查等）不强制迁移，由 D 阶段轮询骨架统一收编。
     */
    private void warnIfCreateEntryBlocking(String entryId, String coordinate, long nanos) {
        long ms = TimeUnit.NANOSECONDS.toMillis(nanos);
        if (ms > createEntryBudgetMs) {
            log.warn("createEntry 阻塞 {}ms 超出 {}ms 预算: entry={} integration={} "
                    + "——启动契约：createEntry 禁阻塞（存量豁免至 D 阶段骨架收编）",
                    ms, createEntryBudgetMs, entryId, coordinate);
        }
    }

    public void loadIntegrations() {
        // Yaml yaml = new Yaml();
        // InputStream inputStream = this.getClass()
        //        .getClassLoader()
        //        .getResourceAsStream("core-integrations.yml");
        // Map<String, Map<String, Object>> coreIntegrationsConfig = yaml.load(inputStream);
        // Map<String, Object> coreitgs = coreIntegrationsConfig.getOrDefault("integrations", null);

        // TODO: merge coreitgs and itgs for needed

        // 启动健康报告：总耗时从本方法进入（jar 扫描前）计到 ALL_LOADED 发布点；
        // 分集成耗时沿加载/entry 恢复路径埋点（arch-review 02 号 F1：慢集成曾在日志里完全不可见）
        final long startupStartNanos = System.nanoTime();
        final StartupLoadTracker tracker = new StartupLoadTracker();
        // 上一轮运行遗留的超时标记清零（本方法只在启动期调用，逐次启动独立成账）
        startupTimedOutCoordinates.clear();

        Map<String, Map<String, Object>> integrationsConfig = configStore.loadIntegrationsConfig();
        // 清理 PENDING_REMITTED 集成（已标记为删除的集成）
        cleanupPendingRemovedIntegrations(integrationsConfig);

        // 空启用集（零集成声明或全部清理后为空）= 正常启动形态：纯 core 域最小面
        // （headless 压测裁剪即此形态）。一行说明防止「看起来没干活」的误判，
        // 不做任何额外动作——下方加载循环天然空转。
        Map<String, Object> enabledFace = integrationsConfig.getOrDefault("integrations", new HashMap<>());
        if (enabledFace.isEmpty()) {
            log.info("零集成启用（空启用集）——纯 core 域最小面启动，无集成加载");
        }
        
        List<IntegrationInfo> loadOrder;
        try {
            LoadOrderResult orderResult = deriveLoadOrder(null, tracker);
            // 分级④：依赖缺失/未启用的传递闭包隔离点账。blocked 坐标不入 loadOrder → 不进加载
            // 循环、registry 无实例，其 yml 态由紧随的启动失败对账收口：enabled 件迁 STOPPED+
            // 失败原因（存量件 enabled 保留、可经启用路径重试），不再是「悬空仍显示运行中」
            for (Map.Entry<String, String> blocked : orderResult.getBlockedCoordinates().entrySet()) {
                tracker.recordFailure(blocked.getKey(), StartupLoadTracker.STAGE_DEP_MISSING,
                        blocked.getValue());
                log.error("集成 " + blocked.getKey() + " 本轮不加载: " + blocked.getValue());
            }
            loadOrder = orderResult.getLoadOrder();
        } catch (IllegalStateException e) {
            // 环依赖=全局配置结构矛盾，杀 boot 保留
            throw new RuntimeException(e.getMessage());
        }

        // 输出加载顺序（DEBUG 级别，合并为一条日志）
        if (log.isDebugEnabled()) {
            StringBuilder orderInfo = new StringBuilder();
            orderInfo.append("加载顺序 (loaderOrder):\n");
            for (IntegrationInfo info : loadOrder) {
                orderInfo.append("  ").append(info).append("\n");
            }
            log.debug(orderInfo.toString());
        }

        for (IntegrationInfo info : loadOrder) {
            if (info.isEnabled()) {
                executorService.execute(() -> {
                    // 启动期与运行时共用 loadSingleIntegration（ClassLoader 选择 + 实例化 + 完整生命周期）。
                    // 启动期传入完整 loadOrder，供 findParentClassloader 递归未注册的依赖链。
                    // 启动期容忍单个集成加载失败（仅记日志，不中断其他集成加载）。
                    try {
                        loadSingleIntegration(info, loadOrder, tracker);
                    } catch (CoreVersionMismatchException e) {
                        // 版本门失败：单坐标隔离点账。message 三要素已自足，堆栈无诊断增量，
                        // 失败明细经 startup-report 行 failures 列表可见
                        tracker.recordFailure(info.getCoordinate(), StartupLoadTracker.STAGE_REQUIRES_CORE,
                                "requires_core=" + e.getRequiresCore()
                                        + ", actual_core=" + e.getActualCoreVersion()
                                        + ", reason=" + e.getMessage());
                        log.error("集成 " + info.getArtifactId() + " 加载失败(版本门): " + e.getMessage());
                    } catch (Exception e) {
                        // 失败明细带根因链：onStart 失败的根因（库连不上等）在 cause 链里，
                        // 只取最外层消息时登记与状态接口读到的等于「某件启动失败」
                        tracker.recordFailure(info.getCoordinate(), StartupLoadTracker.STAGE_LOAD,
                                IntegrationStatusFactory.appendRootCauseChain(IntegrationStatusFactory.describeException(e), e));
                        log.error("集成 " + info.getArtifactId() + " 加载失败: " + e.getMessage(), e);
                        // 与 enable 路径既有回滚对齐：loadSingleIntegration 先 register 后
                        // onInit/onStart，失败即清半加载残留（实例+flow），registry 缺席才是
                        // 「未在运行」的真值判据——否则状态对账会把残留实例翻回 RUNNING。
                        // 看门狗超时例外：超时的 onStart 可能仍在执行（GuardedExecutor 诚实
                        // 边界：忽略 interrupt 的任务占槽至自然结束），不与在跑生命周期并发
                        // 拆卸——实例保留。超时件同样会带一笔 load 级失败账（超时后
                        // guardedOnStart 抛出，落进本 catch 记账），它不被对账迁移靠的是
                        // registry 在场这一道判据；状态面维持原值另由状态翻回跳过超时坐标
                        // 保证（已知限制）。
                        if (!startupTimedOutCoordinates.contains(info.getCoordinate())) {
                            unloadIntegration(info.getCoordinate());
                        }
                    }
                });

            }

        }

        // 等待所有集成加载完成后，保存初始依赖关系快照
        try {
            executorService.shutdown();
            // 语义修正（修 ALL_LOADED 栅栏竞态）：awaitTermination 返回 false = 池中加载任务仍在执行，
            // 「超时≠全部加载完成」。原实现固定 60s 超时后仅 warn 即照常广播 ALL_LOADED——订阅方
            // （airstation/airdevice 创建逻辑设备、agent-bridge 对账）会面对不完整世界做出错误决策。
            // 现改为阻塞等待到真完成（365 天量级的上限仅为防御 deadline 算术溢出，等价「无限等」），
            // 只有确认全部加载任务结束（返回 true）才发布 ALL_LOADED；false（理论仅异常池可达）不发布。
            boolean allLoaded = executorService.awaitTermination(365, TimeUnit.DAYS);
            if (!allLoaded) {
                log.error("集成加载未完成（awaitTermination=false，仍有加载任务在执行），"
                    + "INTEGRATIONS_ALL_LOADED 不发布：禁止在加载未完成时宣布「全部加载完成」");
            }
            // 重新创建线程池（后续操作可能需要）
            executorService = MdcExecutorService.wrap(Executors.newFixedThreadPool(1, new NamedThreadFactory("integration-manager")));

            // 重启机会已给完：只有全部装载任务结束，才能基于本轮失败账迁移启动失败的 PENDING_ADDED。
            if (allLoaded) {
                migrateFailedPendingAddedIntegrations(tracker);
                // 存量件（此前加载成功）本轮启动失败的对账：如实迁失败态，产品启用路径可重试
                migrateFailedLoadedIntegrations(tracker);
            }

            // 更新所有成功加载的集成状态为 RUNNING（包括之前是 PENDING_ADDED 的）
            updateLoadedIntegrationsState();

            // 保存初始依赖关系快照（用于判断 ClassLoader 层级调整）
            saveInitialDependencySnapshot();

            // 加载所有已加载集成的现有 ConfigEntries
            loadExistingConfigEntries(tracker);

            // 启动健康报告（一行 INFO，`startup-report:` 前缀可 grep）：总耗时 + 慢集成 top5 + 失败数。
            // 输出点=ALL_LOADED 发布处——A4-2 语义下此处已等真完成，报告即最终账；
            // allLoaded=false（理论仅异常池可达）时同样输出，失败清单本身就是诊断线索。
            // 结构化快照留存（25 号 A 项）：core-api 的 boot / integration-load-times 端点从
            // StartupReportHolder 读最近一代；快照与日志行各自渲染、共用同一 totalNanos 同账
            long totalNanos = System.nanoTime() - startupStartNanos;
            StartupReportHolder.record(tracker.toSnapshot(totalNanos));
            log.info(tracker.render(totalNanos));

            // 发布所有集成加载完成事件（同步），通知逻辑设备子集成可以创建逻辑设备。
            // 仅在确认全部加载任务完成后发布（allLoaded=true）：发布时刻订阅方看到的是完整世界。
            if (allLoaded) {
                BusRegistry busRegistry = getBusRegistry();
                if (busRegistry != null) {
                    busRegistry.publish(BusEvent.of(
                        BusTopic.INTEGRATIONS_ALL_LOADED.getTopicName(),
                        new AllLoadedEvent(),
                        EventContext.root(EventContext.Source.SYSTEM, null)));
                    log.info("Published INTEGRATIONS_ALL_LOADED event");
                }
            }

        } catch (InterruptedException e) {
            log.error("等待集成加载完成被中断", e);
            Thread.currentThread().interrupt();
        }
    }

    /**
     * 统一推导集成装载序：真相源只有 integrations.yml 和各 jar 的 ecat-config.yml。
     *
     * <p>启动路径与运行时 add 热加载路径共用同一推导入口。已装载成员优先取 registry
     * 中 {@code IntegrationLoadOption.getIntegrationInfo()} 的装载时快照；未装载成员由
     * 启动扫描区按 yml + jar 现场读取；候选 info 在 add 写盘前由参数显式并入，因此
     * “先装载成功、后提交 yml”的回滚语义不被破坏。{@link LoadOrderResult} 是一次性
     * 派生结果，不在进程内保存全局排序副本。
     *
     * <p>运行时（tracker 为 null）沿用启动扫描的分级记账；若候选坐标因 jar 缺失、
     * jar 元数据不可解析或依赖悬空而进入 blocked，立即以原因失败上抛，交由 add 的
     * 既有回滚链处理。与候选无关的坏坐标仍按隔离结果返回，不扩大失败面。
     *
     * <p>已声明边界：同坐标同版本 jar 在进程内被磁盘替换且未触发重载时，registry
     * 快照可能与磁盘内容不一致。正常升级必须更换版本路径；同版本进程内换装是病态
     * 运维动作，这里不做猜测性合并。
     *
     * @param candidateInfo add 热加载尚未写入 yml 的候选集成；启动推导传 null
     * @param tracker 启动健康报告追踪器；运行时推导传 null
     * @return 本次推导专用的一体化装载序与隔离账
     */
    LoadOrderResult deriveLoadOrder(IntegrationInfo candidateInfo, StartupLoadTracker tracker) {
        return deriveLoadOrder(candidateInfo, ExistingCandidatePolicy.REJECT_ALREADY_REGISTERED, tracker);
    }

    /**
     * enable 路径的装载序推导：目标不是 add 新候选，而是 yml 已登记成员——
     * enabled=false 停用件首载，或 enabled=true 失败态经启用路径重试。后者的坐标
     * 已在 enabled 推导集里，属合法输入（覆盖并入，不抛）；候选 blocked 快速失败
     * 与 add 同款保留。
     */
    LoadOrderResult deriveLoadOrderForRegisteredTarget(IntegrationInfo targetInfo, StartupLoadTracker tracker) {
        return deriveLoadOrder(targetInfo, ExistingCandidatePolicy.OVERWRITE_REGISTERED_TARGET, tracker);
    }

    /**
     * 装载序推导遇「候选坐标已在 yml/registry 推导集」的处置策略。策略参数用业务命名
     * 枚举表达（布尔位读分支点只能靠注释还原语义），判定收进枚举自身，值名=行为真话。
     */
    enum ExistingCandidatePolicy {
        /**
         * add 语义：候选已登记=输入态不合法，抛（防 add 双并入——同一坐标重复入图）。
         */
        REJECT_ALREADY_REGISTERED {
            @Override
            void rejectIfIllegal(IntegrationInfo candidate, Map<String, IntegrationInfo> graphInfos) {
                if (graphInfos.containsKey(candidate.getCoordinate())) {
                    throw new IllegalStateException(
                            "候选集成已出现在 yml/registry 推导集中，add 输入态不合法: "
                                    + candidate.getCoordinate());
                }
            }
        },
        /**
         * enable 语义：目标是 yml 已登记成员（失败态经启用路径重试时坐标已在推导集），
         * 已在集=合法输入，覆盖并入（用例锁：失败态启用重试必须放行）。
         */
        OVERWRITE_REGISTERED_TARGET {
            @Override
            void rejectIfIllegal(IntegrationInfo candidate, Map<String, IntegrationInfo> graphInfos) {
                // 已登记属合法输入：覆盖并入，不校验
            }
        };

        /**
         * 候选入图前的合法性判定。
         *
         * @param candidate  待并入的候选集成信息
         * @param graphInfos 当前推导集（yml 扫描 + registry 快照已并入）
         */
        abstract void rejectIfIllegal(IntegrationInfo candidate, Map<String, IntegrationInfo> graphInfos);
    }

    /**
     * 统一装载序推导（启动 / add 热加载 / enable 重试三入口共用）。
     *
     * @param candidateInfo add 热加载尚未写入 yml 的候选集成、enable 的登记成员目标；启动推导传 null
     * @param policy        候选坐标已在推导集时的处置策略（add=拒绝，enable=覆盖并入）
     * @param tracker       启动健康报告追踪器；运行时推导传 null
     * @return 本次推导专用的一体化装载序与隔离账
     */
    private LoadOrderResult deriveLoadOrder(IntegrationInfo candidateInfo, ExistingCandidatePolicy policy,
            StartupLoadTracker tracker) {
        Map<String, Map<String, Object>> integrationsConfig = configStore.loadIntegrationsConfig();
        Map<String, Object> itgs = integrationsConfig.getOrDefault("integrations", new HashMap<>());

        Map<String, List<String>> dependencyMap = new HashMap<>();
        List<IntegrationInfo> scannedInfos = new ArrayList<>();
        StartupLoadTracker derivationTracker = tracker != null ? tracker : new StartupLoadTracker();
        collectIntegrationInfos(itgs, dependencyMap, scannedInfos, derivationTracker);

        // LinkedHashMap 保证“扫描成功序 + live 快照覆盖 + 候选最后并入”输入稳定，
        // 使同一份 yml/jar 集合在启动与 add 两条路径得到同一拓扑结果。
        Map<String, IntegrationInfo> graphInfos = new LinkedHashMap<>();
        for (IntegrationInfo info : scannedInfos) {
            graphInfos.put(info.getCoordinate(), info);
        }

        for (String coordinate : integrationRegistry.getAllCoordinates()) {
            if (!graphInfos.containsKey(coordinate)) {
                continue;
            }
            IntegrationBase integration = integrationRegistry.getIntegration(coordinate);
            if (integration == null || integration.getLoadOption() == null
                    || integration.getLoadOption().getIntegrationInfo() == null) {
                throw new IllegalStateException(
                    "已装载集成缺少 loadOption.integrationInfo，无法推导装载序: " + coordinate);
            }
            graphInfos.put(coordinate, integration.getLoadOption().getIntegrationInfo());
        }

        if (candidateInfo != null) {
            policy.rejectIfIllegal(candidateInfo, graphInfos);
            graphInfos.put(candidateInfo.getCoordinate(), candidateInfo);
            dependencyMap.put(candidateInfo.getCoordinate(), dependencyCoordinatesOf(candidateInfo));
        }

        LoadOrderResult result = JarDependencyLoader.getLoadOrder(
            new ArrayList<>(graphInfos.values()), dependencyMap);
        if (candidateInfo != null && result.getBlockedCoordinates().containsKey(candidateInfo.getCoordinate())) {
            throw new IllegalStateException("候选集成装载序推导失败: "
                + result.getBlockedCoordinates().get(candidateInfo.getCoordinate()));
        }
        return result;
    }

    private List<String> dependencyCoordinatesOf(IntegrationInfo info) {
        // 候选与未装载 yml 成员统一走 F4 缓存入口：同 stat 命中，文件替换按戳失效。
        return readJarDependencyCoordinates(new File(getJarPath(
            info.getGroupId(), info.getArtifactId(), info.getVersion())));
    }

    /**
     * 启动期扫描区（原 loadIntegrations 内联块整体迁移，行为面=迁移+三处分级改造）。
     *
     * <p>两级分级立法的单坐标侧：jar 缺失 / 入口类扫描失败 / ecat-config.yml 解析失败
     * 一律点账隔离（tracker 记账 + log.error + 该坐标不入列），boot 照常完成——单坐标的
     * 坏 jar 只证明自己坏，不证明全局配置坏。点账键=yml 键（groupId:artifactId 形态，
     * 与既有日志口径一致；此时 info 尚未构建，失败即无 info）。
     *
     * <p>包内可见实例方法：同包单测直驱（隔离分级的可测性是抽取动机）。
     *
     * @param itgs integrations.yml 的 integrations: 节点值
     * @param dependencyMap 出参：坐标 → 声明依赖坐标列表
     * @param integrationInfoList 出参：扫描成功的集成信息（依赖闭包计算/加载序的输入）
     * @param tracker 启动健康报告追踪器（失败分级点账）
     */
    void collectIntegrationInfos(Map<String, Object> itgs, Map<String, List<String>> dependencyMap,
            List<IntegrationInfo> integrationInfoList, StartupLoadTracker tracker) {
        for (Map.Entry<String, Object> entry : itgs.entrySet()) {
            // key 现在是 groupId:artifactId 格式
            String key = entry.getKey();
            Object value = entry.getValue();
            if (value instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> integrationConfig = (Map<String, Object>) value;

                boolean enabled = (boolean) integrationConfig.get("enabled");
                if (enabled) {
                    // 不再从配置读取 className，改为从 JAR 扫描获取
                    String groupId = (String) integrationConfig.get("groupId");
                    String artifactId = (String) integrationConfig.get("artifactId");
                    String version = (String) integrationConfig.get("version");

                    String localRepoPath = System.getProperty("user.home") + "/.m2/repository";
                    String jarPath = localRepoPath + "/" + groupId.replace('.', '/') + "/" + artifactId + "/" + version + "/" + artifactId + "-" + version + ".jar";
                    File jarFile = new File(jarPath);

                    if (!jarFile.exists()) {
                        // 分级①jar 缺失：补点账（现状静默 continue 的另一半不对称在此收口）；
                        // 明细带 jar 路径，供启动失败对账落账（对账拒绝无明细的猜测性迁移）
                        tracker.recordFailure(key, StartupLoadTracker.STAGE_JAR_MISSING,
                                "jarPath=" + jarPath);
                        log.error("JAR 文件不存在: " + jarPath);
                        continue;
                    }

                    // 扫描 JAR 获取入口类 className
                    String className;
                    try {
                        className = JarDependencyLoader.scanIntegrationEntryClass(jarFile);
                    } catch (JarScanException e) {
                        // 分级②扫描失败：从 System.err+RuntimeException 杀 boot 降级为坐标隔离——
                        // 入口类扫不出的 jar 无法安全加载，拒载该集成即可，不支持杀全部；
                        // 明细=扫描异常消息，供启动失败对账落账
                        tracker.recordFailure(key, StartupLoadTracker.STAGE_SCAN_FAIL, e.getMessage());
                        log.error("扫描 JAR 入口类失败 [" + key + "]: " + e.getMessage());
                        continue;
                    }

                    // 读取JAR包中的部分集成信息（已包含dependencies和webPlatform）
                    IntegrationInfo info;
                    try {
                        info = JarDependencyLoader.readPartialIntegrationInfoFromJar(jarFile);
                    } catch (IntegrationConfigParseException e) {
                        // 分级③解析失败：明确异常显形（jarPath+原因链），隔离点账，
                        // 坏 jar 不以「无依赖无 requires_core」默认形态混入加载序；
                        // 明细=解析异常消息，供启动失败对账落账
                        tracker.recordFailure(key, StartupLoadTracker.STAGE_PARSE_FAIL, e.getMessage());
                        log.error("解析 ecat-config.yml 失败 [" + key + "]: " + e.getMessage());
                        continue;
                    }

                    // 用主配置信息完善对象（关键业务字段由主配置决定）
                    info.setArtifactId(artifactId);
                    info.setDepended(false); // 主配置控制是否为被依赖项
                    info.setEnabled(enabled);
                    info.setClassName(className);
                    info.setGroupId(groupId);
                    info.setVersion(version);

                    // 输出依赖信息（用于调试）
                    if (log.isDebugEnabled()) {
                        StringBuilder depInfo = new StringBuilder();
                        depInfo.append("集成依赖信息 [").append(artifactId).append("]: ");
                        depInfo.append("groupId=").append(groupId).append(", ");
                        depInfo.append("version=").append(version).append(", ");
                        depInfo.append("dependencies=[");
                        if (info.getDependencyInfoList() != null && !info.getDependencyInfoList().isEmpty()) {
                            for (com.ecat.core.Integration.DependencyInfo dep : info.getDependencyInfoList()) {
                                depInfo.append(dep.toShortString()).append(", ");
                            }
                        } else {
                            depInfo.append("空");
                        }
                        depInfo.append("]");
                        log.debug(depInfo.toString());
                    }

                    // 添加到依赖映射（使用 getCoordinate() 作为唯一键）
                    // 从 dependencyInfoList 提取 coordinate 列表
                    List<String> depCoordinates = readJarDependencyCoordinates(jarFile);
                    dependencyMap.put(info.getCoordinate(), depCoordinates);
                    integrationInfoList.add(info);
                }
            }
        }
    }


    /** 门面 getEcatClassLoader 委托目标：restartClassLoader 只读透出。 */
    URLClassLoader getEcatClassLoader() {
        return restartClassLoader;
    }

    /**
     * 门面 getLoadJarUtils 委托目标：装载器注册表单源取用点(安装链 lib 冲突检测件经门面
     * 读取已加载 jar 名册,数据不外泄 loader 对象)。
     */
    LoadJarUtils getLoadJarUtils() {
        return loadJarUtils;
    }



    /**
     * add 依赖扫描的声明读取入口（不经 jar 依赖扫描缓存的直读形态）：R2 禁门面依赖
     * JarDependencyLoader，addIntegration 的扫描步骤改经本包装调用，行为与原静态直调一致。
     */
    IntegrationInfo readPartialIntegrationInfoFromJar(File jarFile) throws IntegrationConfigParseException {
        return JarDependencyLoader.readPartialIntegrationInfoFromJar(jarFile);
    }


    /**
     * 检查启用集成是否需要改变 ClassLoader 层级（重载版本，直接传入依赖列表）
     *
     * <p>这个版本用于 addIntegration 等场景，此时已经扫描了依赖列表，
     * 避免重复调用 getIntegrationStatus。
     *
     * @param coordinate 要启用的集成坐标
     * @param dependencies 依赖列表
     * @return true 如果需要调整 ClassLoader 层级
     */
    boolean requiresHierarchyChange(String coordinate, List<String> dependencies) {
        if (dependencies == null || dependencies.isEmpty()) {
            return false;
        }

        // 检查每个依赖是否在初始加载时被其他集成依赖
        for (String depCoordinate : dependencies) {
            // 获取依赖集成的初始依赖者（在系统初始化时的依赖者）
            List<String> initialDependents = initialDependentsOf(depCoordinate);

            if (initialDependents.isEmpty()) {
                // 这个依赖在初始加载时没有被依赖者（使用独立 ClassLoader）
                // 现在要启用的新集成依赖它，所以它需要升级为被依赖节点
                // 这需要 ClassLoader 层级调整
                log.warn("集成 {} 依赖 {}，而 {} 在初始加载时没有依赖者，需要调整 ClassLoader 层级",
                    coordinate, depCoordinate, depCoordinate);
                return true;
            }
        }

        return false;
    }

    /**
     * 获取集成在系统初始化时的依赖者列表
     *
     * <p>这个方法返回集成在系统启动时被哪些其他集成依赖。
     * 与运行时的 findDependents() 不同，这个方法反映的是初始状态，
     * 用于判断 ClassLoader 层级是否需要调整。
     *
     * @param coordinate 集成坐标
     * @return 初始依赖者列表
     */
    List<String> initialDependentsOf(String coordinate) {
        // 从初始依赖关系快照中获取
        if (initialDependencyGraph != null) {
            return initialDependencyGraph.getOrDefault(coordinate, new ArrayList<>());
        }
        // 如果快照不存在，返回空列表
        return new ArrayList<>();
    }

    /**
     * 保存初始依赖关系快照
     *
     * <p>在系统启动完成后，调用此方法保存所有启用集成的依赖关系快照。
     * 这个快照用于判断后续操作是否需要调整 ClassLoader 层级。
     */
    private void saveInitialDependencySnapshot() {
        initialDependencyGraph = new HashMap<>();
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());

        // 遍历所有启用的集成
        for (Map.Entry<String, Object> entry : integrations.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();

            if (value instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> integrationConfig = (Map<String, Object>) value;
                Boolean enabled = (Boolean) integrationConfig.get("enabled");

                // 只处理启用的集成
                if (enabled != null && enabled) {
                    // 获取此集成的依赖列表
                    List<String> dependencies = findDependencies(key, integrationConfig);

                    // 将此集成添加到其所有依赖的依赖者列表中
                    for (String depCoordinate : dependencies) {
                        initialDependencyGraph.computeIfAbsent(depCoordinate, k -> new ArrayList<>()).add(key);
                    }
                }
            }
        }

        log.info("已保存初始依赖关系快照，共 {} 个集成有依赖者", initialDependencyGraph.size());
    }

    /**
     * 更新所有已加载集成的状态为 RUNNING
     *
     * <p>在系统重启后，之前标记为 PENDING_ADDED 的集成现在应该被正常加载，
     * 加载成功后需要将状态更新为 RUNNING。
     */
    void updateLoadedIntegrationsState() {
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        boolean needsUpdate = false;

        for (Map.Entry<String, Object> entry : integrations.entrySet()) {
            String coordinate = entry.getKey();
            Object value = entry.getValue();

            if (value instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> integrationConfig = (Map<String, Object>) value;
                Boolean enabled = (Boolean) integrationConfig.get("enabled");

                // 只处理已启用且当前不是 RUNNING 状态的集成
                if (enabled != null && enabled) {
                    String currentState = (String) integrationConfig.get("state");

                    // 如果状态是 PENDING_ADDED 或其他非 RUNNING 状态，更新为 RUNNING
                    if (!IntegrationState.RUNNING.name().equals(currentState)) {
                        // 看门狗超时件不翻 RUNNING：onStart 被硬超时跳过≠确认健康，实例虽在
                        // 也不清失败原因宣布正常——状态面维持原值，与回滚/对账的排除口径一致，
                        // 等确定性结果（人工启用重试或下轮 boot 真成功）再迁移
                        if (startupTimedOutCoordinates.contains(coordinate)) {
                            log.info("集成 {} onStart 本轮看门狗超时，状态面维持原值 {}（不翻 RUNNING）",
                                    coordinate, currentState);
                            continue;
                        }
                        // 检查集成是否真的已加载
                        if (integrationRegistry.getIntegration(coordinate) != null) {
                            integrationConfig.put("state", IntegrationState.RUNNING.name());
                            integrationConfig.remove("failureReason");
                            integrationConfig.put("update", new Date().toString());
                            needsUpdate = true;
                            log.info("集成 {} 状态已更新为 RUNNING", coordinate);
                        }
                    }
                }
            }
        }

        if (needsUpdate) {
            configStore.updateIntegrationsConfig(config);
            log.info("已完成集成状态更新");
        }
    }

    /**
     * 启动装载失败对账（新装件形态）：把已给过重启机会且本轮装载失败的 PENDING_ADDED 迁回
     * 可操作态——失败即停用待查（enabled 置 false），避免下轮 boot 自动重试坏件。
     */
    void migrateFailedPendingAddedIntegrations(StartupLoadTracker tracker) {
        migrateStartupFailures(tracker, StartupFailureMigrationKind.NEWLY_ADDED);
    }

    /**
     * 启动失败对账（存量件形态）：把「已登记且此前加载成功」的集成在本轮 boot 的启动失败
     * 如实落状态——yml 迁 STOPPED + failureReason，enabled 保留（用户启用意图不变）：
     * 下轮 boot 自动重试自愈，依赖方的启用依赖检查（只看 enabled 字段）不被连带堵死。
     * 恢复路径：失败态 canEnable=true，产品启用接口全量加载重试；重试成功清 failureReason，
     * 下轮 boot 成功则由 {@link #updateLoadedIntegrationsState} 翻回 RUNNING。
     */
    void migrateFailedLoadedIntegrations(StartupLoadTracker tracker) {
        migrateStartupFailures(tracker, StartupFailureMigrationKind.PREVIOUSLY_LOADED);
    }

    /**
     * 启动失败对账的两种迁移形态（策略参数用业务命名枚举区分，替代两份逐行复制的对账循环）。
     */
    private enum StartupFailureMigrationKind {
        /**
         * 新装件：add 后尚未经一次成功 boot（yml state=PENDING_ADDED），首次装载即失败——
         * 从未成功装载过，失败即停用待查。
         */
        NEWLY_ADDED {
            @Override
            boolean matchesYmlState(String state) {
                return IntegrationState.PENDING_ADDED.name().equals(state);
            }

            @Override
            void applyFailureState(Map<String, Object> integrationConfig, String failureReason) {
                integrationConfig.put("enabled", false);
                integrationConfig.put("state", IntegrationState.STOPPED.name());
                integrationConfig.put("failureReason", failureReason);
            }

            @Override
            String logHeadline() {
                return "启动装载失败，PENDING_ADDED 迁移 STOPPED";
            }
        },
        /**
         * 存量件：此前加载成功（yml state=RUNNING/缺省——读侧对 enabled+缺省即按 RUNNING
         * 显示，二者同源——或 STOPPED），本轮 boot 启动失败。enabled 保持 true；上轮已
         * STOPPED 的件重试仍失败时原因刷新为本轮失败账，不留旧账。
         */
        PREVIOUSLY_LOADED {
            @Override
            boolean matchesYmlState(String state) {
                return IntegrationState.RUNNING.name().equals(state)
                        || state == null
                        || IntegrationState.STOPPED.name().equals(state);
            }

            @Override
            void applyFailureState(Map<String, Object> integrationConfig, String failureReason) {
                integrationConfig.put("state", IntegrationState.STOPPED.name());
                integrationConfig.put("failureReason", failureReason);
            }

            @Override
            String logHeadline() {
                return "本轮启动失败，迁移 STOPPED（enabled 保留，可经启用路径重试）";
            }
        };

        /** 该形态认账的 yml state 前置谓词；PENDING_UPGRADE/PENDING_REMOVED 重启失败语义不同，不收。 */
        abstract boolean matchesYmlState(String state);

        /** 把失败态落到单条登记节点（enabled 处理随形态不同：新装件停用待查，存量件保留意图）。 */
        abstract void applyFailureState(Map<String, Object> integrationConfig, String failureReason);

        /** log.error 的事件头（含状态去向与可操作性提示）。 */
        abstract String logHeadline();
    }

    /**
     * 启动失败对账公共循环：把「enabled=true、state 匹配形态谓词、registry 无实例、tracker
     * 有启动失败账」的登记件迁到失败态（STOPPED + 结构化原因），任一条不满足即跳过。
     *
     * <p>registry 有实例不迁：实例在场=失败发生在装载后的恢复段（如超时件）或回滚残留
     * （unloadIntegration 尽力而为、二级异常吞掉保原始失败原因），不属「启动装载失败」，
     * 谎报 STOPPED 会与在跑/残留实例矛盾。
     *
     * <p>认账的失败级=六级全集，各级的实例残留与回滚适用性（以启动路径代码为准）：
     * <ul>
     * <li>dep-missing：装载序推导闭包隔离点账，坐标从未进入加载循环 → 无实例，无需回滚；</li>
     * <li>jar-missing / scan-fail / parse-fail：启动扫描区隔离点账，坐标不入 loadOrder →
     * 无实例，无需回滚；</li>
     * <li>requires-core：版本门在装载入口（任何注册动作之前）上抛 → boot catch 回滚
     * （unloadIntegration 对未注册坐标为空操作）；</li>
     * <li>load：装载/生命周期中途失败 → boot catch 回滚半加载实例。</li>
     * </ul>
     * 看门狗超时件不入本对账：实例保留（不与可能仍在执行的 onStart 并发拆卸），它虽然同样带
     * 一笔 load 级失败账，但「registry 无实例」判据把它排除在外；状态面维持原值另由
     * {@link #updateLoadedIntegrationsState} 跳过超时坐标保证，属已知限制。
     *
     * <p>失败原因取 tracker 的结构化明细（load 级明细由 boot catch 带 cause 链根因），
     * 不解析日志文本；缺明细显式抛（拒绝猜测性迁移）；yml 版本坐标保留，failureReason
     * 采用 {@code type=<stage>; <原始明细>} 形态供 API message 展示，整体封顶
     * （超长异常消息不撑爆登记文件）。
     */
    private void migrateStartupFailures(StartupLoadTracker tracker, StartupFailureMigrationKind kind) {
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        boolean needsUpdate = false;

        for (Map.Entry<String, Object> entry : integrations.entrySet()) {
            String coordinate = entry.getKey();
            if (!(entry.getValue() instanceof Map)) {
                continue;
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> integrationConfig = (Map<String, Object>) entry.getValue();
            Boolean enabled = (Boolean) integrationConfig.get("enabled");
            String currentState = (String) integrationConfig.get("state");
            if (!Boolean.TRUE.equals(enabled)
                    || !kind.matchesYmlState(currentState)
                    || integrationRegistry.getIntegration(coordinate) != null) {
                continue;
            }

            String failureStage = tracker.getFailureStage(coordinate);
            if (!isStartupFailureStage(failureStage)) {
                continue;
            }

            String failureDetail = tracker.getFailureDetail(coordinate);
            if (failureDetail == null || failureDetail.trim().isEmpty()) {
                throw new IllegalStateException(
                        "启动装载失败缺少结构化明细，拒绝猜测性迁移: " + coordinate + ":" + failureStage);
            }

            // 封顶施于最终文本：明细（含 load 级根因链）可能很长，前缀拼上后统一封顶
            String failureReason = IntegrationStatusFactory.capFailureReason("type=" + failureStage + "; " + failureDetail);
            kind.applyFailureState(integrationConfig, failureReason);
            integrationConfig.put("update", new Date().toString());
            needsUpdate = true;
            log.error("集成 {} {}: {}", coordinate, kind.logHeadline(), failureReason);
        }

        if (needsUpdate) {
            configStore.updateIntegrationsConfig(config);
        }
    }

    /**
     * 启动失败对账认账的失败级全集（{@link StartupLoadTracker} 的六级词汇表）。entry-restore
     * 类失败级与运行期失败级不在此列——它们不是「启动装载失败」。
     */
    private static boolean isStartupFailureStage(String failureStage) {
        return StartupLoadTracker.STAGE_DEP_MISSING.equals(failureStage)
                || StartupLoadTracker.STAGE_REQUIRES_CORE.equals(failureStage)
                || StartupLoadTracker.STAGE_JAR_MISSING.equals(failureStage)
                || StartupLoadTracker.STAGE_SCAN_FAIL.equals(failureStage)
                || StartupLoadTracker.STAGE_PARSE_FAIL.equals(failureStage)
                || StartupLoadTracker.STAGE_LOAD.equals(failureStage);
    }

    /**
     * 广度优先查找最近的父类加载器
     * 
     * @param loadOrder 集成信息的加载顺序列表
     * @param integrationRegistry 集成注册表
     * @param info 当前集成信息
     * @return 找到的最近的childClassLoader，若未找到则返回null
     */
    public URLClassLoader findParentClassloader(List<IntegrationInfo> loadOrder, 
                                              IntegrationRegistry integrationRegistry, 
                                              IntegrationInfo info) {
        // 创建队列用于广度优先搜索
        Queue<String> queue = new LinkedList<>();
        // 记录已访问过的artifactId，避免循环依赖导致的无限循环
        Set<String> visited = new HashSet<>();

        // 初始化队列，添加当前info的所有依赖
        List<com.ecat.core.Integration.DependencyInfo> dependencyInfoList = info.getDependencyInfoList();
        if (dependencyInfoList != null) {
            for (com.ecat.core.Integration.DependencyInfo dep : dependencyInfoList) {
                String depCoordinate = dep.getCoordinate();
                if (!visited.contains(depCoordinate)) {
                    queue.add(depCoordinate);
                    visited.add(depCoordinate);
                }
            }
        }

        // 广度优先搜索
        while (!queue.isEmpty()) {
            // 处理当前层级的所有依赖
            String artifactId = queue.poll();
            if (artifactId == null) continue;

            // 查找对应的IntegrationBase
            IntegrationBase integration = integrationRegistry.getIntegration(artifactId);
            if (integration != null && integration.getLoadOption() != null) {
                // 检查是否存在childClassLoader
                URLClassLoader childClassLoader = integration.getLoadOption().getChildClassLoader();
                if (childClassLoader != null) {
                    return childClassLoader;
                }
            }

            // 如果当前依赖没有找到classLoader，查找它的依赖并加入队列（下一层级）
            IntegrationInfo dependencyInfo = findIntegrationInfoByCoordinate(loadOrder, artifactId);
            if (dependencyInfo != null) {
                List<com.ecat.core.Integration.DependencyInfo> nextDependencyInfoList = dependencyInfo.getDependencyInfoList();
                if (nextDependencyInfoList != null) {
                    for (com.ecat.core.Integration.DependencyInfo dep : nextDependencyInfoList) {
                        String nextDepCoordinate = dep.getCoordinate();
                        if (!visited.contains(nextDepCoordinate)) {
                            queue.add(nextDepCoordinate);
                            visited.add(nextDepCoordinate);
                        }
                    }
                }
            }
        }

        // 未找到任何可用的childClassLoader
        return null;
    }

    /**
     * 根据集成的隔离包配置，创建或包装 classloader。
     * 有隔离配置时，创建一个新的 EcatClassLoader 子节点实现包隔离。
     * 无隔离配置时，直接使用传入的基础 classloader（向后兼容）。
     *
     * @param baseLoader 基础 classloader（来自标准选择逻辑）
     * @param info 集成信息（包含 isolatedPackages 配置）
     * @return 最终使用的 classloader
     */
    private URLClassLoader createIsolatedClassLoader(URLClassLoader baseLoader, IntegrationInfo info) {
        if (info.getIsolatedPackages() == null || info.getIsolatedPackages().isEmpty()) {
            return baseLoader;
        }
        try {
            log.info("集成 " + info.getArtifactId() + " 启用包隔离: " + info.getIsolatedPackages());
            return new EcatClassLoader(new URL[0], baseLoader, info.getIsolatedPackages());
        } catch (IOException e) {
            log.error("创建隔离 classloader 失败，回退到标准 classloader: " + e.getMessage(), e);
            return baseLoader;
        }
    }

    /**
     * 根据coordinate从loadOrder列表中查找对应的IntegrationInfo
     *
     * @param loadOrder 集成信息列表
     * @param coordinate 要查找的coordinate (groupId:artifactId)
     * @return 对应的IntegrationInfo，若未找到则返回null
     */
    private IntegrationInfo findIntegrationInfoByCoordinate(List<IntegrationInfo> loadOrder, String coordinate) {
        if (loadOrder == null || coordinate == null) {
            return null;
        }

        for (IntegrationInfo info : loadOrder) {
            if (coordinate.equals(info.getCoordinate())) {
                return info;
            }
        }
        return null;
    }

    // ========== 启动时清理方法 ==========

    /**
     * 清理标记为删除的集成（PENDING_REMOVED）
     *
     * 在系统启动时调用，清理所有标记为 _deleted=true 的集成配置
     */
    private void cleanupPendingRemovedIntegrations(Map<String, Map<String, Object>> integrationsConfig) {
        Map<String, Object> integrations = integrationsConfig.getOrDefault("integrations", new HashMap<>());

        // 找出所有需要清理的集成
        List<String> toRemove = new ArrayList<>();
        for (Map.Entry<String, Object> entry : integrations.entrySet()) {
            String coordinate = entry.getKey();
            if (entry.getValue() instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> config = (Map<String, Object>) entry.getValue();
                Boolean deleted = (Boolean) config.get("_deleted");
                if (deleted != null && deleted) {
                    toRemove.add(coordinate);
                    log.info("清理已卸载的集成: {}", coordinate);
                }
            }
        }

        // 从配置中移除
        for (String coordinate : toRemove) {
            integrations.remove(coordinate);
        }

        // 更新配置文件
        if (!toRemove.isEmpty()) {
            configStore.updateIntegrationsConfig(integrationsConfig);
            log.info("已清理 {} 个已卸载的集成", toRemove.size());
        }
    }

    // ========== 依赖检查辅助方法 ==========

    /**
     * 查找依赖指定集成的所有集成
     *
     * @param coordinate 集成坐标
     * @return 依赖者列表
     */
    List<String> findDependents(String coordinate) {
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        List<String> dependents = new ArrayList<>();

        for (Map.Entry<String, Object> entry : integrations.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();

            if (value instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> integrationConfig = (Map<String, Object>) value;
                Boolean enabled = (Boolean) integrationConfig.get("enabled");

                // 跳过自己和禁用的
                if (key.equals(coordinate) || (enabled != null && !enabled)) {
                    continue;
                }

                // 检查是否依赖
                List<String> deps = findDependencies(key, integrationConfig);
                if (deps.contains(coordinate)) {
                    dependents.add(key);
                }
            }
        }

        return dependents;
    }

    /**
     * 查找指定集成的依赖列表
     *
     * @param coordinate 集成坐标
     * @param integrationConfig 集成配置
     * @return 依赖列表
     */
    List<String> findDependencies(String coordinate, Map<String, Object> integrationConfig) {
        String groupId = (String) integrationConfig.get("groupId");
        String artifactId = (String) integrationConfig.get("artifactId");
        String version = (String) integrationConfig.get("version");

        if (groupId == null || artifactId == null || version == null) {
            return new ArrayList<>();
        }

        File jarFile = new File(getJarPath(groupId, artifactId, version));
        if (!jarFile.exists()) {
            return new ArrayList<>();
        }
        return readJarDependencyCoordinates(jarFile);
    }

    /**
     * 读取 jar 的依赖坐标列表（F4 扫描缓存入口）。
     *
     * <p>重复扫描面（原先每次调用都重新开 JarFile + 解析 ecat-config.yml）：
     * {@code getIntegrationStatus}（每次状态查询）、{@code findDependents}（遍历全部集成的 O(N) 扫描，
     * add/enable/remove 都走）、{@code saveInitialDependencySnapshot}（启动全量）——状态轮询场景下
     * 一次 {@code getAllIntegrationStatus} 即 N 次串行 jar 解析。
     *
     * <p>缓存依据：依赖元数据在同一 (jar 路径, stat 戳) 下不可变——新版本落不同路径（GAV 含 version，
     * 自然 miss），同版本重装/重部署改变 mtime/size/inode（stat 失效）。扫描失败不缓存（坏 jar
     * 修复后应可重扫）。返回可变列表，与既有调用方语义一致。
     *
     * <p>包内可见：单测直接驱动（构造含 ecat-config.yml 的真实 jar 夹具断言命中/失效）。
     *
     * @param jarFile 集成 jar 文件
     * @return 依赖坐标列表（无依赖/读取失败返回空列表）
     */
    List<String> readJarDependencyCoordinates(File jarFile) {
        String cacheKey = jarFile.getAbsolutePath();
        IntegrationConfigStore.FileStatStamp before = IntegrationConfigStore.stampOf(jarFile);
        if (before != null) {
            JarDependencyCacheEntry cached = jarDependencyCache.get(cacheKey);
            if (cached != null && cached.stamp.sameAs(before)) {
                return new ArrayList<>(cached.dependencyCoordinates);
            }
        }

        jarScanCount.incrementAndGet();
        List<String> coordinates = new ArrayList<>();
        try {
            IntegrationInfo info = JarDependencyLoader.readPartialIntegrationInfoFromJar(jarFile);
            if (info.getDependencyInfoList() != null) {
                for (DependencyInfo dep : info.getDependencyInfoList()) {
                    coordinates.add(dep.getCoordinate());
                }
            }
        } catch (Exception e) {
            log.warn("读取 JAR 依赖信息失败: {} - {}", jarFile.getPath(), e.getMessage());
            return new ArrayList<>(); // 与既有行为一致：读失败按无依赖处理，且不缓存失败结果
        }

        // 扫描前后 stat 一致才入缓存（解析期间 jar 被替换则放弃，防戳与内容错配）。
        // 缓存持独立快照（不可变视图包新列表）：miss 路径返回的 coordinates 归调用方所有，
        // 调用方改动不得透过 unmodifiable 视图回流。
        IntegrationConfigStore.FileStatStamp after = IntegrationConfigStore.stampOf(jarFile);
        if (before != null && before.sameAs(after)) {
            jarDependencyCache.put(cacheKey, new JarDependencyCacheEntry(after,
                Collections.unmodifiableList(new ArrayList<>(coordinates))));
        }
        return coordinates;
    }

    /**
     * 显式失效 jar 依赖扫描缓存。
     *
     * <p>当前运行时没有 reload 动作（升级/安装走 PENDING_* + 重启，重启即新进程、缓存天然清空），
     * stat 失效是实际生效机制；本方法留给未来 reload 类动作与单测隔离使用。
     */
    void invalidateJarDependencyCache() {
        jarDependencyCache.clear();
    }

    /**
     * 检查是否可以停用/卸载（无依赖者）
     *
     * <p>关键逻辑：基于初始依赖关系判断，而不是运行时依赖关系。
     * 如果集成在初始加载时被依赖（使用共享 ClassLoader），则不能直接停用/卸载。
     * 只有重启后，ClassLoader 层级才会重新计算，此时才能调整。
     *
     * @param coordinate 集成坐标
     * @return 如果可以停用/卸载返回 true
     */
    boolean canDisableOrRemove(String coordinate) {
        // 使用初始依赖关系快照，而不是运行时依赖关系
        List<String> initialDependents = initialDependentsOf(coordinate);
        return initialDependents.isEmpty();
    }

    /**
     * 获取 JAR 文件路径
     *
     * @param groupId 组 ID
     * @param artifactId 构建 ID
     * @param version 版本
     * @return JAR 文件路径
     */
    String getJarPath(String groupId, String artifactId, String version) {
        String localRepoPath = System.getProperty("user.home") + "/.m2/repository";
        return localRepoPath + "/" + groupId.replace('.', '/') + "/" + artifactId + "/" + version + "/" + artifactId + "-" + version + ".jar";
    }

}
