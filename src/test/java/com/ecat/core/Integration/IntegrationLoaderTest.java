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

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.ecat.core.EcatCore;
import com.ecat.core.Bus.BusRegistry;
import com.ecat.core.Bus.BusTopic;
import com.ecat.core.Bus.EventSubscriber;
import com.ecat.core.Bus.event.BusEvent;
import com.ecat.core.ConfigFlow.AbstractConfigFlow;
import com.ecat.core.ConfigFlow.ConfigFlowRegistry;
import com.ecat.core.Integration.IntegrationSubInfo.WebPlatformSupport;
import com.ecat.core.Observability.StartupReportHolder;
import com.ecat.core.State.StateManager;
import com.ecat.core.Utils.LoadJarResult;
import com.ecat.core.Utils.LoadJarUtils;
import com.ecat.core.Version.CoreVersionsTestAccess;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;
import org.slf4j.LoggerFactory;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;

/**
 * IntegrationLoader 不变量守卫（独立评审 S3 安全网）：把评审变异表里现有测试族
 * 抓不住的 7 处缺口按现状钉住——M01 启动池单线程串行、M18 版本门先于实例化、
 * M20 register 先于 onInit、M11 boot 等待被中断复位中断位且不收敛不发布、
 * M05 jar 依赖读失败不缓存、M10c unloadIntegration 尽力而为不抛、
 * M07 selectClassLoader 的 isDepended 选路、M06 deriveLoadOrder 候选校验。
 * 每条都经变异重放自证有牙（对应变异还原后回绿）。
 *
 * <p>技法（既有夹具同款）：boot 类用例经 {@code newIntegrationLoader} 工厂缝注入
 * Loader 子类覆写 {@code instantiateIntegration}（RegisteredStartupFailureMigrationTest
 * 先例）；夹具 jar 用 JarOutputStream 嵌 {@code ecat-config.yml} + 顶层入口类
 * {@link GateStubIntegration}（CoreRequiresCoreGateTest 先例，扫描器跳过含 $ 的条目）；
 * user.home 按用例重定向 @After 还原；版本缝经 CoreVersionsTestAccess 注值。
 * 异步同步一律 CountDownLatch（禁 Thread.sleep）；M11 的等待期中断由看门狗线程
 * 对主线程 interrupt，确定性无时序竞争。
 *
 * @author coffee
 */
public class IntegrationLoaderTest {

    private File testDir;
    private String originalUserHome;
    private Supplier<String> originalVersionSource;
    private Logger loaderLogger;
    private ListAppender<ILoggingEvent> appender;

    @Before
    public void setUp() throws Exception {
        testDir = new File("target", ".ecat-loader-invariants");
        deleteRecursively(testDir);
        assertTrue("测试目录创建失败: " + testDir, testDir.mkdirs() || testDir.exists());

        originalUserHome = System.getProperty("user.home");
        System.setProperty("user.home", testDir.getAbsolutePath());

        originalVersionSource = CoreVersionsTestAccess.currentSource();
        CoreVersionsTestAccess.injectSource(() -> "4.0.0");
    }

    @After
    public void tearDown() throws Exception {
        if (loaderLogger != null && appender != null) {
            loaderLogger.detachAppender(appender);
        }
        // M11 断言消费中断位（Thread.interrupted），失败路径也兜底清一次，不污染同线程后续用例
        Thread.interrupted();
        CoreVersionsTestAccess.injectSource(originalVersionSource);
        System.setProperty("user.home", originalUserHome);
        deleteRecursively(testDir);
    }

    // ==================== M01：启动池单线程串行 ====================

    /**
     * 两个桩集成的装载记录执行线程名与先后：必须同一线程且该线程是启动池的
     * {@code integration-manager-0}（线程数唯一决定，不靠时序）。桩 b 的 onInit 等
     * 桩 a 的 onInit 放行——观察到的先后确定，2 线程池下两桩必然落不同线程。
     */
    @Test
    public void startupPoolLoadsIntegrationsSeriallyOnSingleNamedThread() throws Exception {
        writeConfig("version: \"4.0\"\n"
            + "integrations:\n"
            + "  com.ecat:serial-a:\n"
            + "    groupId: com.ecat\n"
            + "    artifactId: serial-a\n"
            + "    version: \"1.0.0\"\n"
            + "    enabled: true\n"
            + "  com.ecat:serial-b:\n"
            + "    groupId: com.ecat\n"
            + "    artifactId: serial-b\n"
            + "    version: \"1.0.0\"\n"
            + "    enabled: true\n");
        buildFixtureJar("serial-a", "*");
        buildFixtureJar("serial-b", "*");

        final CountDownLatch firstOnInitDone = new CountDownLatch(1);
        final Map<String, String> threadNames = new ConcurrentHashMap<>();
        final ConcurrentLinkedQueue<String> recordedOrder = new ConcurrentLinkedQueue<>();
        final IntegrationRegistry registry = new IntegrationRegistry();
        final Map<String, IntegrationBase> stubs = new ConcurrentHashMap<>();
        stubs.put("serial-a", new IntegrationBase() {
            @Override public void onInit() {
                threadNames.put("serial-a", Thread.currentThread().getName());
                recordedOrder.add("serial-a");
                firstOnInitDone.countDown();
            }
            @Override public void onStart() { }
            @Override public void onPause() { }
        });
        stubs.put("serial-b", new IntegrationBase() {
            @Override public void onInit() {
                try {
                    assertTrue("桩 a 的 onInit 应先到（单线程串行保证）",
                        firstOnInitDone.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    throw new IllegalStateException(e);
                }
                threadNames.put("serial-b", Thread.currentThread().getName());
                recordedOrder.add("serial-b");
            }
            @Override public void onStart() { }
            @Override public void onPause() { }
        });
        IntegrationManager manager = managerWithStubLoader(new File(testDir, "integrations.yml"),
            registry, stubs);

        manager.loadIntegrations();   // boot 照常完成

        assertEquals("两件装载都真实执行到 onInit", 2, threadNames.size());
        assertEquals("启动池单线程串行（M01）：两件装载必须同一线程",
            threadNames.get("serial-a"), threadNames.get("serial-b"));
        assertEquals("线程名钉死池身份与线程数（NamedThreadFactory integration-manager，0 号线程）",
            "integration-manager-0", threadNames.get("serial-a"));
        assertEquals("装载顺序确定：a 先 b 后", "serial-a", recordedOrder.poll());
        assertEquals("装载顺序确定：a 先 b 后", "serial-b", recordedOrder.poll());
        assertEquals("两件都装载成功", 2, registry.getAllCoordinates().size());
    }

    // ==================== M18：版本门先于实例化 ====================

    /** requires_core 不满足的件：版本门在任何 ClassLoader/实例化动作之前上抛——
     *  实例化缝的标志位必须保持 false（J2 顺序约束 3 前半），registry 无实例。 */
    @Test
    public void requiresCoreGateRunsBeforeInstantiation_gateFailureLeavesNoInstantiationTrace() throws Exception {
        File cfg = writeConfigFile("version: \"4.0\"\n"
            + "integrations:\n"
            + "  com.ecat:gate-x:\n"
            + "    groupId: com.ecat\n"
            + "    artifactId: gate-x\n"
            + "    version: \"1.0.0\"\n"
            + "    enabled: true\n");
        buildFixtureJar("gate-x", "^999.0.0");

        final boolean[] instantiated = {false};
        final IntegrationRegistry registry = new IntegrationRegistry();
        IntegrationManager manager = new IntegrationManager(mock(EcatCore.class), registry,
            mock(StateManager.class), cfg.getPath(), new File(testDir, "integrations/%s.yml").getPath()) {
            @Override
            IntegrationLoader newIntegrationLoader(EcatCore core, IntegrationRegistry reg,
                IntegrationConfigStore store) {
                return new IntegrationLoader(core, reg, store) {
                    @Override
                    LoadJarResult instantiateIntegration(IntegrationInfo info, List<IntegrationInfo> loadOrder) {
                        instantiated[0] = true;
                        return new LoadJarResult(noopStub(), mock(URLClassLoader.class));
                    }
                };
            }
        };

        manager.loadIntegrations();   // 版本门失败走坐标隔离，boot 不抛

        assertFalse("版本不满足的件不得留下实例化痕迹（M18：版本门先于实例化）", instantiated[0]);
        assertNull("被拒坐标不得入 registry", registry.getIntegration("com.ecat:gate-x"));
    }

    // ==================== M20：register 先于 onInit ====================

    /** onInit 抛异常的件：onInit 执行时实例已在 registry（register 先于 onInit），
     *  失败后走 boot catch 回滚——半加载实例被 onPause、registry 无残留。 */
    @Test
    public void registerHappensBeforeOnInit_onInitFailureRollsBackThroughPause() throws Exception {
        final String coordinate = "com.ecat:reg-order";
        writeConfig("version: \"4.0\"\n"
            + "integrations:\n"
            + "  " + coordinate + ":\n"
            + "    groupId: com.ecat\n"
            + "    artifactId: reg-order\n"
            + "    version: \"1.0.0\"\n"
            + "    enabled: true\n"
            + "    state: RUNNING\n");
        buildFixtureJar("reg-order", "*");

        final boolean[] registeredDuringOnInit = {false};
        final boolean[] onPauseInvoked = {false};
        final IntegrationRegistry registry = new IntegrationRegistry();
        final Map<String, IntegrationBase> stubs = new ConcurrentHashMap<>();
        stubs.put("reg-order", new IntegrationBase() {
            @Override public void onInit() {
                registeredDuringOnInit[0] = registry.getIntegration(coordinate) != null;
                throw new IllegalStateException("onInit 失败(测试桩)");
            }
            @Override public void onStart() { }
            @Override public void onPause() {
                onPauseInvoked[0] = true;
            }
        });
        IntegrationManager manager = managerWithStubLoader(new File(testDir, "integrations.yml"),
            registry, stubs);

        manager.loadIntegrations();   // onInit 失败由 boot catch 隔离，boot 不抛

        assertTrue("register 先于 onInit（M20）：onInit 执行时实例已在 registry",
            registeredDuringOnInit[0]);
        assertTrue("失败件被回滚：半加载实例被 onPause（终态之外的可观测差异面）", onPauseInvoked[0]);
        assertNull("失败后 registry 无该坐标", registry.getIntegration(coordinate));
    }

    // ==================== M11：boot 等待期被中断 ====================

    /**
     * boot 在 awaitTermination 等待期被中断：记 error 日志、复位中断位后静默返回、
     * 三段收敛与 ALL_LOADED 全不执行。等待池换成阻塞桩（awaitTermination 记「已进入」
     * 后永久阻塞，仅中断可破），看门狗线程在该点对主线程 interrupt——确定性无时序竞争。
     */
    @Test
    public void interruptDuringBootAwait_logsErrorRestoresFlagSkipsConvergenceAndAllLoaded() throws Exception {
        File cfg = writeConfigFile("version: \"4.0\"\nintegrations: {}\n");
        BusRegistry bus = new BusRegistry();
        EcatCore core = mock(EcatCore.class);
        when(core.getBusRegistry()).thenReturn(bus);
        final IntegrationRegistry registry = new IntegrationRegistry();
        IntegrationManager manager = new IntegrationManager(core, registry, mock(StateManager.class),
            cfg.getPath(), new File(testDir, "integrations/%s.yml").getPath());

        final CountDownLatch enteredAwait = new CountDownLatch(1);
        manager.loader().executorService = new BlockingWaitingExecutor(enteredAwait);

        attachLogAppender();

        final AtomicInteger published = new AtomicInteger(0);
        bus.subscribe(BusTopic.INTEGRATIONS_ALL_LOADED.getTopicName(), new EventSubscriber() {
            @Override
            public void handleEvent(BusEvent<?> event) {
                published.incrementAndGet();
            }
        });
        StartupReportHolder.Snapshot snapshotBefore = StartupReportHolder.getLatest();

        final Thread mainThread = Thread.currentThread();
        Thread watchdog = new Thread(() -> {
            try {
                // 防挂死护栏：正常路径下 loadIntegrations 数毫秒内进入等待；超时仍 interrupt 兜底
                enteredAwait.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                // 看门狗自身被中断属异常路径，落库即出
            }
            mainThread.interrupt();
        });
        watchdog.start();

        manager.loadIntegrations();   // 静默返回：中断路径不抛

        assertTrue("中断位必须被复位（M11 契约：catch InterruptedException 后 "
                + "Thread.currentThread().interrupt()，上游调用方要能看到中断发生过）",
            Thread.interrupted());
        assertTrue("boot 等待被中断必须记 error 日志", appender.list.stream()
            .map(ILoggingEvent::getFormattedMessage)
            .anyMatch(msg -> msg.contains("等待集成加载完成被中断")));
        assertEquals("中断路径 ALL_LOADED 不得发布", 0, published.get());
        assertSame("三段收敛未执行：启动报告快照未被本 boot 覆盖",
            snapshotBefore, StartupReportHolder.getLatest());

        watchdog.join(10_000);
    }

    // ==================== M05：jar 依赖读失败不缓存 ====================

    /** 同一路径坏 jar 读两次：每次都真实重扫（扫描计数=2）、都返回空列表；
     *  换成好 jar 后立即读出依赖——失败结果没有被缓存。 */
    @Test
    public void jarDependencyReadFailure_notCached_nextReadRetries() throws Exception {
        IntegrationRegistry registry = new IntegrationRegistry();
        IntegrationManager manager = newManager(new File(testDir, "integrations.yml"), registry);
        IntegrationLoader loader = manager.loader();

        File badJar = new File(testDir, "fixture-e-1.0.0.jar");
        writeBytes(badJar, "definitely not a zip archive".getBytes(StandardCharsets.UTF_8));

        assertEquals("坏 jar 第一次读返回空", Collections.emptyList(),
            manager.readJarDependencyCoordinates(badJar));
        assertEquals("坏 jar 第二次读返回空", Collections.emptyList(),
            manager.readJarDependencyCoordinates(badJar));
        assertEquals("两次读失败都真实重扫（M05：失败结果不缓存）", 2, loader.jarScanCount.get());

        buildFixtureJarAt(badJar, "*", "com.ecat:dep-q");
        assertEquals("换成好 jar 立即读出依赖（失败结果未被缓存：stat 失效重扫拿到真依赖）",
            Collections.singletonList("com.ecat:dep-q"), manager.readJarDependencyCoordinates(badJar));
        assertEquals("好 jar 换内容后第三次真实重扫", 3, loader.jarScanCount.get());
    }

    // ==================== M10c：unloadIntegration 尽力而为、不抛 ====================

    /** onPause 抛二级异常：调用方看不到异常，registry 无该坐标、flow 已注销。 */
    @Test
    public void unloadIntegration_onPauseSecondLevelFailure_bestEffortNoThrow() throws Exception {
        final String coordinate = "com.ecat:unload-a";
        final boolean[] onPauseInvoked = {false};
        IntegrationRegistry registry = new IntegrationRegistry();
        ConfigFlowRegistry flowRegistry = new ConfigFlowRegistry();
        EcatCore core = mock(EcatCore.class);
        when(core.getFlowRegistry()).thenReturn(flowRegistry);
        IntegrationManager manager = newManager(new File(testDir, "integrations.yml"), registry, core);
        IntegrationLoader loader = manager.loader();

        IntegrationBase stub = new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() { }
            @Override public void onPause() {
                onPauseInvoked[0] = true;
                throw new IllegalStateException("onPause 二级失败(测试桩)");
            }
        };
        registry.register(coordinate, stub);
        flowRegistry.registerFlow(coordinate, mock(AbstractConfigFlow.class));

        loader.unloadIntegration(coordinate);   // 不抛 = 尽力而为（M10c）

        assertTrue("前置：onPause 确实被调用（二级异常路径真实走到）", onPauseInvoked[0]);
        assertNull("registry 无该坐标", registry.getIntegration(coordinate));
        assertNull("flow 已注销", flowRegistry.createFlow(coordinate));
    }

    /** 卸载流程自身抛二级异常（注销失败）：同样只 warn，调用方看不到异常。 */
    @Test
    public void unloadIntegration_outerUnloadFailure_bestEffortNoThrow() throws Exception {
        final String coordinate = "com.ecat:unload-b";
        IntegrationRegistry registry = mock(IntegrationRegistry.class);
        IntegrationBase stub = noopStub();
        when(registry.getIntegration(coordinate)).thenReturn(stub);
        when(registry.unregister(coordinate)).thenThrow(new RuntimeException("注销二级异常(测试桩)"));
        IntegrationManager manager = newManager(new File(testDir, "integrations.yml"), registry);
        IntegrationLoader loader = manager.loader();

        loader.unloadIntegration(coordinate);   // 不抛 = 外层卸载异常同样吞掉（M10c）

        verify(registry).getIntegration(coordinate);
    }

    // ==================== M07：selectClassLoader 的 isDepended 选路 ====================

    /** 被依赖件、无任何已注册父加载器：落 ecat 核心依赖层（getEcatCoreClassLoader）。 */
    @Test
    public void selectClassLoader_dependedWithoutParent_landsOnEcatCoreClassLoaderLayer() throws Exception {
        IntegrationLoader loader = newManager(new File(testDir, "integrations.yml"), new IntegrationRegistry()).loader();
        IntegrationInfo depended = info("dep-target", true, new ArrayList<DependencyInfo>());

        URLClassLoader selected = invokeSelectClassLoader(loader, depended);

        assertSame("被依赖件且 BFS 无命中 → ecat 核心依赖层（M07 isDepended 真分支）",
            loader.getLoadJarUtils().getEcatCoreClassLoader(), selected);
    }

    /** 不被依赖件（叶子）、无任何已注册父加载器：落 ecat 依赖层（getEcatDependentClassLoader）。 */
    @Test
    public void selectClassLoader_leafWithoutParent_landsOnEcatDependentClassLoaderLayer() throws Exception {
        IntegrationLoader loader = newManager(new File(testDir, "integrations.yml"), new IntegrationRegistry()).loader();
        IntegrationInfo leaf = info("leaf-target", false, new ArrayList<DependencyInfo>());

        URLClassLoader selected = invokeSelectClassLoader(loader, leaf);

        assertSame("叶子件且 BFS 无命中 → ecat 依赖层（M07 isDepended 假分支）",
            loader.getLoadJarUtils().getEcatDependentClassLoader(), selected);
    }

    /** 已注册父件带 childClassLoader：被依赖件经 BFS 命中后复用该 childClassLoader。 */
    @Test
    public void selectClassLoader_registeredParentChildLoader_reusedByDependent() throws Exception {
        IntegrationRegistry registry = new IntegrationRegistry();
        IntegrationLoader loader = newManager(new File(testDir, "integrations.yml"), registry).loader();
        URLClassLoader parentChild = new URLClassLoader(new URL[0]);
        IntegrationBase parentStub = noopStub();
        parentStub.loadOption = new IntegrationLoadOption(mock(URLClassLoader.class));
        // BFS 只认 childClassLoader 层（父件自己的装载 classLoader 不参与选路）
        parentStub.loadOption.setChildClassLoader(parentChild);
        parentStub.loadOption.setIntegrationInfo(info("dep-parent", false, new ArrayList<DependencyInfo>()));
        registry.register("com.ecat:dep-parent", parentStub);

        List<DependencyInfo> deps = new ArrayList<>();
        deps.add(new DependencyInfo("dep-parent"));
        IntegrationInfo depended = info("with-parent", true, deps);

        URLClassLoader selected = invokeSelectClassLoader(loader, depended);

        assertSame("BFS 命中已注册父件的 childClassLoader → 复用（中间节点形态）",
            parentChild, selected);
    }

    // ==================== M06：deriveLoadOrder 候选校验 ====================

    /** 候选坐标已在 yml 推导集（add 双并入输入态）：rejectIfIllegal → IllegalStateException，
     *  message 点名坐标与「add 输入态不合法」。 */
    @Test
    public void deriveLoadOrder_rejectsCandidateAlreadyInDerivationSet() throws Exception {
        writeConfig("version: \"4.0\"\n"
            + "integrations:\n"
            + "  com.ecat:dup:\n"
            + "    groupId: com.ecat\n"
            + "    artifactId: dup\n"
            + "    version: \"1.0.0\"\n"
            + "    enabled: true\n");
        buildFixtureJar("dup", "*");
        IntegrationManager manager = newManager(new File(testDir, "integrations.yml"), new IntegrationRegistry());
        IntegrationLoader loader = manager.loader();

        IntegrationInfo candidate = info("dup", false, new ArrayList<DependencyInfo>());

        IllegalStateException ex = assertThrows(IllegalStateException.class,
            () -> loader.deriveLoadOrder(candidate, null));
        assertTrue("违例须点名坐标与输入态语义: " + ex.getMessage(),
            ex.getMessage().contains("com.ecat:dup") && ex.getMessage().contains("add 输入态不合法"));
    }

    // ==================== 夹具与缝 ====================

    private File writeConfigFile(String content) throws IOException {
        File cfg = new File(testDir, "integrations.yml");
        writeBytes(cfg, content.getBytes(StandardCharsets.UTF_8));
        return cfg;
    }

    private void writeConfig(String content) throws IOException {
        writeBytes(new File(testDir, "integrations.yml"), content.getBytes(StandardCharsets.UTF_8));
    }

    private IntegrationManager newManager(File cfgFile, IntegrationRegistry registry) {
        return newManager(cfgFile, registry, mock(EcatCore.class));
    }

    private IntegrationManager newManager(File cfgFile, IntegrationRegistry registry, EcatCore core) {
        return new IntegrationManager(core, registry, mock(StateManager.class), cfgFile.getPath(),
            new File(testDir, "integrations/%s.yml").getPath());
    }

    /** 工厂缝注入 Loader 子类：按 artifactId 取桩实例，跳过真实 JAR 装载。registry 外传供断言。 */
    private IntegrationManager managerWithStubLoader(File cfgFile, final IntegrationRegistry registry,
        final Map<String, IntegrationBase> stubs) {
        return new IntegrationManager(mock(EcatCore.class), registry, mock(StateManager.class),
            cfgFile.getPath(), new File(testDir, "integrations/%s.yml").getPath()) {
            @Override
            IntegrationLoader newIntegrationLoader(EcatCore core, IntegrationRegistry reg,
                IntegrationConfigStore store) {
                return new IntegrationLoader(core, reg, store) {
                    @Override
                    LoadJarResult instantiateIntegration(IntegrationInfo info, List<IntegrationInfo> loadOrder) {
                        IntegrationBase stub = stubs.get(info.getArtifactId());
                        if (stub == null) {
                            throw new IllegalStateException("夹具缺桩: " + info.getCoordinate());
                        }
                        return new LoadJarResult(stub, mock(URLClassLoader.class));
                    }
                };
            }
        };
    }

    private static IntegrationBase noopStub() {
        return new IntegrationBase() {
            @Override public void onInit() { }
            @Override public void onStart() { }
            @Override public void onPause() { }
        };
    }

    private static IntegrationInfo info(String artifactId, boolean depended, List<DependencyInfo> deps) {
        return new IntegrationInfo(artifactId, depended, deps, true, "Stub", "com.ecat", "1.0.0",
            new WebPlatformSupport(), "*");
    }

    /** 反射直调私有 selectClassLoader（IntegrationManagerTest 按名反射先例）。 */
    private static URLClassLoader invokeSelectClassLoader(IntegrationLoader loader, IntegrationInfo info)
            throws Exception {
        Method method = IntegrationLoader.class.getDeclaredMethod("selectClassLoader",
            IntegrationInfo.class, List.class);
        method.setAccessible(true);
        return (URLClassLoader) method.invoke(loader, info, Collections.singletonList(info));
    }

    private void attachLogAppender() {
        loaderLogger = (Logger) LoggerFactory.getLogger(IntegrationLoader.class);
        appender = new ListAppender<>();
        appender.start();
        loaderLogger.addAppender(appender);
    }

    /** 夹具 jar 落位假 user.home 本地仓路径（ecat-config.yml + 顶层入口类 .class）。 */
    private File buildFixtureJar(String artifactId, String requiresCore) throws IOException {
        File jarFile = new File(testDir,
            ".m2/repository/com/ecat/" + artifactId + "/1.0.0/" + artifactId + "-1.0.0.jar");
        jarFile.getParentFile().mkdirs();
        buildFixtureJarAt(jarFile, requiresCore);
        return jarFile;
    }

    /** 在指定路径构造夹具 jar：ecat-config.yml 带 requires_core 与可选依赖列表 + 顶层入口类字节码。 */
    private static void buildFixtureJarAt(File jarFile, String requiresCore, String... depCoordinates)
            throws IOException {
        StringBuilder ymlBuilder = new StringBuilder("requires_core: \"" + requiresCore + "\"\n");
        if (depCoordinates.length > 0) {
            ymlBuilder.append("dependencies:\n");
            for (String dep : depCoordinates) {
                String[] parts = dep.split(":");
                ymlBuilder.append("  - groupId: ").append(parts[0]).append("\n");
                ymlBuilder.append("    artifactId: ").append(parts[1]).append("\n");
            }
        }
        String yml = ymlBuilder.toString();
        File parent = jarFile.getParentFile();
        if (parent != null) {
            parent.mkdirs();
        }
        try (JarOutputStream jarOut = new JarOutputStream(new FileOutputStream(jarFile))) {
            jarOut.putNextEntry(new JarEntry("ecat-config.yml"));
            jarOut.write(yml.getBytes(StandardCharsets.UTF_8));
            jarOut.closeEntry();

            Class<?> stub = GateStubIntegration.class;
            String entryName = stub.getName().replace('.', '/') + ".class";
            try (InputStream in = stub.getResourceAsStream("/" + entryName)) {
                if (in == null) {
                    throw new IllegalStateException("GateStubIntegration.class 须在 test-classes");
                }
                jarOut.putNextEntry(new JarEntry(entryName));
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    jarOut.write(buffer, 0, read);
                }
                jarOut.closeEntry();
            }
        }
    }

    private static void writeBytes(File file, byte[] bytes) throws IOException {
        try (OutputStream out = new FileOutputStream(file)) {
            out.write(bytes);
        }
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

    /**
     * boot 等待期阻塞桩池（M11 专用）：awaitTermination 报告「已进入等待」后永久阻塞，
     * 仅线程中断可破——与 JDK 真实池被 interrupt 时抛 InterruptedException 的语义一致。
     * 仅实现 loadIntegrations 中断路径走到的 execute/shutdown/awaitTermination 等，
     * 其余入口调用即抛 UnsupportedOperationException 暴露误用。
     */
    private static final class BlockingWaitingExecutor implements ExecutorService {
        private final CountDownLatch enteredAwait;
        private boolean shutdown = false;

        BlockingWaitingExecutor(CountDownLatch enteredAwait) {
            this.enteredAwait = enteredAwait;
        }

        @Override
        public void execute(Runnable command) {
            throw new UnsupportedOperationException("M11 用例为空启用集，装载循环不应提交任务");
        }

        @Override
        public void shutdown() {
            shutdown = true;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
            enteredAwait.countDown();
            new CountDownLatch(1).await();   // 永久阻塞，仅 interrupt 可破
            return true;   // 不可达：await 只经 InterruptedException 出口
        }

        @Override
        public boolean isShutdown() {
            return shutdown;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public List<Runnable> shutdownNow() {
            throw new UnsupportedOperationException("本桩池仅复刻 loadIntegrations 的等待路径");
        }

        @Override
        public <T> Future<T> submit(Callable<T> task) {
            throw new UnsupportedOperationException("本桩池仅复刻 loadIntegrations 的等待路径");
        }

        @Override
        public <T> Future<T> submit(Runnable task, T result) {
            throw new UnsupportedOperationException("本桩池仅复刻 loadIntegrations 的等待路径");
        }

        @Override
        public Future<?> submit(Runnable task) {
            throw new UnsupportedOperationException("本桩池仅复刻 loadIntegrations 的等待路径");
        }

        @Override
        public <T> List<Future<T>> invokeAll(java.util.Collection<? extends Callable<T>> tasks) {
            throw new UnsupportedOperationException("本桩池仅复刻 loadIntegrations 的等待路径");
        }

        @Override
        public <T> List<Future<T>> invokeAll(java.util.Collection<? extends Callable<T>> tasks,
                                             long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException("本桩池仅复刻 loadIntegrations 的等待路径");
        }

        @Override
        public <T> T invokeAny(java.util.Collection<? extends Callable<T>> tasks) {
            throw new UnsupportedOperationException("本桩池仅复刻 loadIntegrations 的等待路径");
        }

        @Override
        public <T> T invokeAny(java.util.Collection<? extends Callable<T>> tasks,
                               long timeout, TimeUnit unit) {
            throw new UnsupportedOperationException("本桩池仅复刻 loadIntegrations 的等待路径");
        }
    }
}
