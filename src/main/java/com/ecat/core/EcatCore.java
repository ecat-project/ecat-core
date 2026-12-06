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

package com.ecat.core;

import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.IntConsumer;
import java.util.function.Supplier;

import com.ecat.core.Bus.BusRegistry;
import com.ecat.core.ConfigEntry.ConfigEntryRegistry;
import com.ecat.core.ConfigEntry.YmlConfigEntryPersistence;
import com.ecat.core.ConfigFlow.ConfigFlowRegistry;
import com.ecat.core.ConfigFlow.ConfigFlowService;
import com.ecat.core.Device.DeviceRegistry;
import com.ecat.core.Device.YmlDevicePersistence;
import com.ecat.core.I18n.I18nProxy;
import com.ecat.core.I18n.I18nRegistry;
import com.ecat.core.Integration.IntegrationManager;
import com.ecat.core.Integration.IntegrationRegistry;
import com.ecat.core.Log.LogManager;
import com.ecat.core.Observability.BootTraceContext;
import com.ecat.core.Observability.SystemHealthService;
import com.ecat.core.Shutdown.CoreShutdown;
import com.ecat.core.State.StateManager;
import com.ecat.core.Supervision.CoreSidecar;
import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Task.TaskManager;
import com.ecat.core.Upgrade.UpgradeOrchestrator;
import com.ecat.core.Utils.Log;
import com.ecat.core.Utils.LogFactory;
import com.ecat.core.Startup.StartupEnvironmentException;
import com.ecat.core.Startup.StartupPreflight;
import com.ecat.core.Utils.platform.PlatformInfo;
import com.ecat.core.Version.CoreVersions;

import lombok.Getter;

/**
 * Class for ecat core main 
 * 
 * @author coffee
 * 
 */
public class EcatCore {
    private static final Log log = LogFactory.getLogger(EcatCore.class);

    private static EcatCore instance;

    /** shutdown 只跑一次：hook 与手工调用双入口时幂等（第二次直接返回）。 */
    private final AtomicBoolean shutdownOnce = new AtomicBoolean(false);

    public static EcatCore getInstance() {
        return instance;
    }
    
    public static void setInstance(EcatCore core) {
        instance = core;
    }
    
    private IntegrationRegistry integrationRegistry;
    private BusRegistry busRegistry;
    private StateManager stateManager;
    private IntegrationManager integrationManager;
    private TaskManager taskManager;
    @Getter
    private DeviceRegistry deviceRegistry;
    @Getter
    private I18nRegistry i18nRegistry;

    // core i18n proxy
    @Getter
    private I18nProxy i18nProxy;

    /**
     * ConfigEntry 注册器
     */
    @Getter
    private ConfigEntryRegistry configEntryRegistry;

    /**
     * ConfigFlow 注册器
     */
    @Getter
    private ConfigFlowRegistry configFlowRegistry;

    /**
     * 平台自观测（B2 system_health）：执行指标/总线/线程三层内存指标快照，
     * core-api 的 /core-api/system/health 端点从这里读
     */
    @Getter
    private SystemHealthService systemHealth;

    /**
     * ConfigFlow 服务（flow 推进与管理能力）
     * <p>2026-06-22 下沉自 ecat-core-api：REST（controller）与同进程第三方使用集成（import-flow /
     * mqtt / zeroconf discovery 监听器）都经 {@link #getConfigFlowService()} 调本能力，只依赖 ecat-core。
     */
    @Getter
    private ConfigFlowService configFlowService;

    /** boot 升级状态机(D22):变更收敛到重启后单一窗口;消费面=T-1-9/core-api */
    @Getter
    private UpgradeOrchestrator upgradeOrchestrator;

    /**
     * 平台信息（OS、架构、JavaCPP classifier）
     */
    @Getter
    private PlatformInfo platformInfo;

    public IntegrationRegistry getIntegrationRegistry() {
        return integrationRegistry;
    }

    // public void setIntegrationRegistry(IntegrationRegistry integrationRegistry) {
    //     this.integrationRegistry = integrationRegistry;
    // }

    public BusRegistry getBusRegistry() {
        return busRegistry;
    }

    // public void setBusRegistry(BusRegistry busRegistry) {
    //     this.busRegistry = busRegistry;
    // }

    public StateManager getStateManager() {
        return stateManager;
    }

    // public void setStateManager(StateManager stateManager) {
    //     this.stateManager = stateManager;
    // }

    public IntegrationManager getIntegrationManager() {
        return integrationManager;
    }

    // public void setIntegrationManager(IntegrationManager integrationManager) {
    //     this.integrationManager = integrationManager;
    // }

    public TaskManager getTaskManager() {
        return taskManager;
    }

    /**
     * 获取 ConfigEntry 注册器（便捷方法名）
     */
    public ConfigEntryRegistry getEntryRegistry() {
        return configEntryRegistry;
    }

    /**
     * 获取 ConfigFlow 注册器（便捷方法名）
     */
    public ConfigFlowRegistry getFlowRegistry() {
        return configFlowRegistry;
    }

    // public void setTaskManager(TaskManager taskManager) {
    //     this.taskManager = taskManager;
    // }

    public void init() {
        // boot 作用域（arch-review 25 号杠杆④）：main 线程 MDC 设 boot ULID，
        // 整段启动序列（init + loadIntegrations 的 entry 恢复）共用一个 id，可按代际 grep 分段。
        BootTraceContext.beginBoot();
        // 版本默认真源=fat jar manifest;-dev 且 target/classes 时来自受控开发版本源。
        // 无版本(打包异常/非 assembly 产物/非法 -dev 环境)此处即 fail-fast,boot 死于集成加载之前
        log.info("core 版本: {}", CoreVersions.current());
        platformInfo = PlatformInfo.getInstance();
        i18nProxy = new I18nProxy(Const.CORE_COORDINATE, EcatCore.class, EcatCore.class.getClassLoader());
        integrationRegistry = new IntegrationRegistry();
        busRegistry = new BusRegistry();
        taskManager = new TaskManager();
        systemHealth = new SystemHealthService(busRegistry);
        // StateManager 生产构造：自持 ecat-state-commit 单线程做每秒持久化 commit（IO 型，
        // 见 StateManager 构造注释），不再借道调度引擎
        stateManager = new StateManager(".ecat-data/core/states/");
        configFlowRegistry = new ConfigFlowRegistry();
        configEntryRegistry = new ConfigEntryRegistry(this, new YmlConfigEntryPersistence());
        // flow 推进/管理能力下沉到 core（原在 ecat-core-api）：依赖 integrationRegistry + 两个 registry，均在上方已就绪
        configFlowService = new ConfigFlowService(this);
        integrationManager = new IntegrationManager(this, integrationRegistry, stateManager);
        deviceRegistry = new DeviceRegistry();
        // 00-core：设备持久化 + 启动加载（deviceId 跨重启稳定）。必须在 integrationManager.load（createEntry）之前完成。
        deviceRegistry.setPersistence(new YmlDevicePersistence(".ecat-data/core/devices"));
        deviceRegistry.setBusRegistry(busRegistry);
        deviceRegistry.setEntryRegistry(configEntryRegistry);   // disable 级联 setEnabled(false)（三态承重墙）
        deviceRegistry.load();
        i18nRegistry = I18nRegistry.getInstance();
        
        // 注册 core 日志缓冲区
        LogManager.getInstance().registerIntegration(Const.CORE_COORDINATE, null);

        // 升级窗口(D22):重启后单一变更窗,loadIntegrations 之前的程序面提交在此完成;
        // 无队列=零开销直通,与无编排器时代启动路径无观测差异
        this.upgradeOrchestrator = new UpgradeOrchestrator(this);
        this.upgradeOrchestrator.runPreLoadPhase();
    }

    public void load(){
        integrationManager.loadIntegrations();
    }

    /**
     * 优雅关闭（C2 停机编排）：阶段化收尾——调度引擎停新工作 → 设备型集成 onPause（源先停，
     * 终态事件仍被消费）→ 服务型集成 onPause（总线 drain + 尾批 flush，重启零丢尾主干）→
     * 状态持久化 → onRelease + 线程池收尾。每阶段有界，超时 WARN 不硬等；
     * 顺序依据与预算见 {@link com.ecat.core.Shutdown.CoreShutdown}。
     */
    public void shutdown() {
        if (!shutdownOnce.compareAndSet(false, true)) {
            return;
        }
        // 停机编排段用独立 shutdown ULID 标注（与 boot 段分离），见 BootTraceContext。
        BootTraceContext.runWithShutdownTrace(() ->
            CoreShutdown.forRegistries(taskManager, stateManager, integrationRegistry).run());
    }

    /** 解析启动参数：当前仅支持显式 {@code -dev}；未知/重复参数明确拒绝，禁静默忽略。 */
    static boolean parseDevelopmentMode(String[] args) {
        Objects.requireNonNull(args, "args");
        int devCount = 0;
        for (String arg : args) {
            if ("-dev".equals(arg)) {
                devCount++;
            } else {
                throw new IllegalArgumentException("不支持的 EcatCore 启动参数: " + arg
                        + "（当前仅支持 -dev）");
            }
        }
        if (devCount > 1) {
            throw new IllegalArgumentException("-dev 只能出现一次");
        }
        return devCount == 1;
    }

    /** main 专用装配缝：按启动参数切换受控开发版本源，便于单测锁定参数到版本源的接线。 */
    static void configureDevelopmentVersionSource(String[] args) {
        if (parseDevelopmentMode(args)) {
            CoreVersions.enableDevelopmentVersionSource();
        }
    }

    /**
     * core 版本读取的包根委托点：Supervision 包按分层立法（ArchUnit 规则三）只许依赖
     * 协议类型与本类，受护代理 CoreSidecar 取版本经此转发；权威出口仍是 {@link CoreVersions}
     * （fat jar manifest 单源），本方法零逻辑纯转发。
     */
    public static String currentVersion() {
        return CoreVersions.current();
    }

    /** 启动失败统一退出码（STARTUP_FAILED 配对码，preflight 拒启与启动期异常共用）。 */
    private static final int STARTUP_FAILED_EXIT_CODE = ExitReason.STARTUP_FAILED.code();

    /** 受护模式心跳间隔系统属性：停滞阈值可配（已拍板原则）的同族观测节拍，同样可配。 */
    static final String HB_INTERVAL_PROPERTY = "ecat.sidecar.hbIntervalMs";

    /** 心跳间隔默认值：supervisor 侧 60s 停滞判据的观测节拍（每 10 秒一行 HB）。 */
    private static final long DEFAULT_HB_INTERVAL_MS = 10_000L;

    /**
     * 解析受护模式心跳间隔：未配置回默认 10s；配置非法（非整数 / ≤0）启动即显式失败——
     * 配置错误静默回默认会让人误以为配置已生效（「拍脑袋常数禁进生产」同族纪律：可配≠没验证）。
     */
    static long sidecarHeartbeatIntervalMs() {
        String raw = System.getProperty(HB_INTERVAL_PROPERTY);
        if (raw == null || raw.trim().isEmpty()) {
            return DEFAULT_HB_INTERVAL_MS;
        }
        long parsed;
        try {
            parsed = Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(HB_INTERVAL_PROPERTY + " 不是整数: " + raw, e);
        }
        if (parsed <= 0) {
            throw new IllegalArgumentException(HB_INTERVAL_PROPERTY + " 必须 > 0，实际: " + raw);
        }
        return parsed;
    }

    /**
     * main 的环境变量供给缝：默认 {@code System::getenv}，测试注入受护契约
     * （包内可见 static volatile，用例 @After 还原）。
     */
    static volatile Supplier<Map<String, String>> environmentSource = System::getenv;

    /**
     * 启动失败退出缝：默认 {@code System::exit}，测试替换为记录器
     * （包内可见 static volatile，用例 @After 还原）。
     */
    static volatile IntConsumer startupExiter = System::exit;

    /**
     * 启动失败统一出口：受护形态先经守护管道宣告 STARTUP_FAILED（宣告先于退出，supervisor
     * 据此计入失败并退避重起），再统一退 24；纯 core 形态只退 24。报告写 stderr
     * （日志尚未初始化，与既有 preflight 打印通道一致）。
     *
     * @param sidecar 受护代理，纯 core 形态为 null
     * @param message 失败摘要（调用方保证非 null）
     */
    static void exitStartupFailure(CoreSidecar sidecar, String message) {
        if (sidecar != null) {
            sidecar.declareExit(ExitReason.STARTUP_FAILED, message);
        }
        System.err.println(message);
        startupExiter.accept(STARTUP_FAILED_EXIT_CODE);
    }

    /** 启动期异常摘要：异常类名 + 消息（消息可为 null，组合后必非 null，满足协议值域）。 */
    private static String failureSummary(Throwable failure) {
        return failure.getClass().getSimpleName()
                + (failure.getMessage() != null ? ": " + failure.getMessage() : "");
    }

    public static void main(String[] args) {
        // 受护模式代理最先启动（README §6.1 启动链）：RUN 宣告与守护通道在任何可能失败的
        // 步骤之前就位，preflight 拒启 supervisor 也能知道是谁、为何退。纯 core 形态返回 null，
        // 后续路径与无守护时代一字不差。心跳间隔是受护形态专属配置：只有确认受护才解析——
        // 解析前置曾把「属性非法的纯 core」拖死（退 1 且无任何宣告）；受护形态下解析仍先于
        // RUN 宣告失败（确定性配置错误不带着错配置上路）
        Map<String, String> env = environmentSource.get();
        CoreSidecar sidecar;
        try {
            sidecar = CoreSidecar.start(env, System.out, System.in, CoreSidecar.isSupervised(env)
                    ? sidecarHeartbeatIntervalMs() : DEFAULT_HB_INTERVAL_MS);
        } catch (IllegalStateException e) {
            // 受护但契约不完整（缺 runId）：无 sidecar 可宣告，显式退 24 交壳/人工处置
            exitStartupFailure(null, e.getMessage());
            return; // 退出缝可替换（测试），生产 System::exit 不返回
        }

        // 启动前置检查（检查项在 StartupPreflight 登记）：运行环境不合格拒绝启动。
        // 检查放 sidecar 之后、其他每一步都可能碰文件路径的动作之前。报告直接写 stderr。
        try {
            StartupPreflight.run();
        } catch (StartupEnvironmentException e) {
            exitStartupFailure(sidecar, e.getMessage());
            return;
        }

        // 实例构造在 try 外：构造器只做字段默认装配（无 IO、无注册），下方 hook 与停机链
        // 需要引用同一实例；失败链只覆盖真正可能失败的启动步骤（init/load/runPostLoadPhase 等）
        EcatCore core = new EcatCore();
        try {
            configureDevelopmentVersionSource(args);

            core.init();

            EcatCore.setInstance(core);
            // 例如，加载配置文件、注册服务等
            core.load();

            // 升级窗口判定段(D22):load 完成后逐 flyway 域宿主核验→COMPLETE/回滚/LOADING_FAILED
            core.getUpgradeOrchestrator().runPostLoadPhase();
        } catch (RuntimeException | Error failure) {
            if (sidecar == null) {
                // 纯 core 形态与无守护时代一字不差：异常原样抛出（uncaught handler 打栈、退出码 1）
                throw failure;
            }
            exitStartupFailure(sidecar, failureSummary(failure));
            return;
        }

        System.out.println("EcatCore initialized successfully.");

        // 启动序列走完即 BOOT_OK（supervisor 收到后转 RUNNING，180s 未到按 STARTUP_FAILED）；
        // 纯 core 形态无 sidecar，跳过
        if (sidecar != null) {
            sidecar.markBootOk();
        }

        // 添加关闭钩子，确保优雅退出（具名：ThreadNamingArchTest 规则 3 立法，
        // 无名 shutdown hook 线程在线程普查（system/health threads）中不可归属）
        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("EcatCore is shutting down...");
            core.shutdown();
            // 停机宣告放 shutdown 完成之后：页内重启（21/22）先写的宣告靠首写胜出保留，
            // 本宣告只覆盖「无人先宣告」的正常停机路径（SIGTERM / Ctrl+C / STOP / EOF）
            CoreSidecar.declare(ExitReason.SHUTDOWN_REQUESTED, "shutdown hook");
        }, "ecat-core-shutdown"));

        // 保持运行，直到收到终止信号
        try {
            // 使用 CountDownLatch 保持运行
            java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
            latch.await();
        } catch (InterruptedException e) {
            System.out.println("EcatCore interrupted, shutting down...");
            Thread.currentThread().interrupt();
        }
    }
}
