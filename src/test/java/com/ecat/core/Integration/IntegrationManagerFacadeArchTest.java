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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import org.junit.Test;

import com.ecat.core.Integration.archprobe.IntegrationManagerSurfaceProbe;
import com.ecat.core.Integration.archprobe.RuleTeethProbe;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.core.domain.JavaCall;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.domain.JavaCodeUnit;
import com.tngtech.archunit.core.domain.JavaConstructor;
import com.tngtech.archunit.core.domain.JavaMethod;
import com.tngtech.archunit.core.domain.JavaField;
import com.tngtech.archunit.core.domain.JavaModifier;
import com.tngtech.archunit.core.domain.ThrowsDeclaration;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;

/**
 * IntegrationManager 门面化重构的公开面立法（设计 §3.5 R5，先例 SupervisorArchTest）。
 *
 * <p>R5 = 本重构唯一的签名门：japicmp 不挂 core（pom 明示），IntegrationManager 的公开
 * 签名破坏只能靠下游集成编译期红暴露——本规则逐字节冻结「public + protected
 * 成员面」（方法的名/参数类型/返回类型/可见性/throws 受检异常 + 2 个 public 构造器），
 * 重构期间任何意外签名变化立即红。包级成员是测试缝、不在冻结面内（由设计 §3.4 缝清单管）；
 * 原 protected {@code instantiateIntegration} 缝已迁 IntegrationLoader 包级虚方法，
 * 并同步移出冻结清单。
 *
 * <p>检查体接收期望集合做精确比对：多出的成员要红、缺失要红、返回类型改掉要红、
 * 可见性变化（public 降 protected）要红、加 throws 要红。探针侧对同一检查体做双向断言：
 * 「期望 = 探针真实面」时绿、「期望 ≠ 探针面」时红且违例内容点名——探针不再只证
 * 「规则非空转」（旧探针面与清单差 32 项，检查体即使不查「多出」也照样红）。
 * R1/R2/R3/R4/R6 各自的演进遵循设计 §3.5「先红后绿、分支上不出现长期红的门」。
 */
public class IntegrationManagerFacadeArchTest {

    private static final String INTEGRATION_MANAGER = "com.ecat.core.Integration.IntegrationManager";

    /** 正式规则的面：只导入 main 类，探针（test-classes）不在其中。 */
    private static final JavaClasses MAIN_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.ecat.core");

    /** 探针类只活在测试源码；单独导入证明规则有牙。 */
    private static final JavaClasses PROBE_CLASSES = new ClassFileImporter()
            .importPackages("com.ecat.core.Integration.archprobe");

    /** R5 规则对象：正式测试与探针测试共用同一检查体，保证「有牙」证明的正是正式规则。 */
    private static ArchRule ruleFor(Class<?> target, Set<String> expectedSurface) {
        return ArchRuleDefinition.classes()
                .that().haveFullyQualifiedName(target.getName())
                .should(haveFrozenPublicSurface(expectedSurface))
                .allowEmptyShould(false);
    }

    /**
     * R5 的检查体：public+protected 成员面（构造器含参数类型；方法含可见性/名/参数/返回
     * 类型/throws 受检异常——评审 Y6+J1：可见性不编码则 public 降 protected 抓不到（H13
     * 实测），throws 不编码则加受检异常破坏下游编译抓不到）与期望集合逐项相等。
     * TreeSet 排序输出，违例时差异可直接读。
     */
    static ArchCondition<JavaClass> haveFrozenPublicSurface(Set<String> expectedSurface) {
        return new ArchCondition<JavaClass>("拥有与期望集合完全一致的 public+protected 成员面（R5）") {
            @Override
            public void check(JavaClass clazz, ConditionEvents events) {
                Set<String> actual = new TreeSet<>();
                for (JavaConstructor constructor : clazz.getConstructors()) {
                    if (constructor.getModifiers().contains(JavaModifier.PUBLIC)) {
                        actual.add("public <init>[" + rawTypes(constructor) + "]");
                    }
                }
                for (JavaMethod method : clazz.getMethods()) {
                    boolean isPublic = method.getModifiers().contains(JavaModifier.PUBLIC);
                    boolean isProtected = method.getModifiers().contains(JavaModifier.PROTECTED);
                    if (isPublic || isProtected) {
                        String signature = (isPublic ? "public " : "protected ")
                            + method.getName() + "(" + rawTypes(method) + ")"
                            + ": " + method.getReturnType().getName();
                        List<String> thrown = new ArrayList<>();
                        for (ThrowsDeclaration<JavaMethod> declaredType : method.getThrowsClause()) {
                            thrown.add(declaredType.getType().getName());
                        }
                        if (!thrown.isEmpty()) {
                            signature += " throws " + String.join(", ", thrown);
                        }
                        actual.add(signature);
                    }
                }
                if (!expectedSurface.equals(actual)) {
                    Set<String> missing = new TreeSet<>(expectedSurface);
                    missing.removeAll(actual);
                    Set<String> extra = new TreeSet<>(actual);
                    extra.removeAll(expectedSurface);
                    events.add(SimpleConditionEvent.violated(clazz, clazz.getName() + " 公开面漂移"
                        + "（缺失=" + missing + ", 多出=" + extra + "）"));
                }
            }

            private String rawTypes(JavaConstructor constructor) {
                StringBuilder names = new StringBuilder();
                constructor.getRawParameterTypes()
                    .forEach(type -> names.append(names.length() == 0 ? "" : ", ").append(type.getName()));
                return names.toString();
            }

            private String rawTypes(JavaMethod method) {
                StringBuilder names = new StringBuilder();
                method.getRawParameterTypes()
                    .forEach(type -> names.append(names.length() == 0 ? "" : ", ").append(type.getName()));
                return names.toString();
            }
        };
    }

    /**
     * 冻结清单（现状实测）：2 个 public 构造器 + 29 个 public 方法。
     * 签名串含可见性修饰符；参数类型为擦除后形态。原 protected {@code instantiateIntegration}
     * 缝已删除、本清单同步移出该条目——缝迁 IntegrationLoader
     * 包级虚方法，测试经门面 newIntegrationLoader 工厂接入。
     */
    private static Set<String> frozenSurface() {
        Set<String> members = new TreeSet<>();
        members.add("public <init>[com.ecat.core.EcatCore, com.ecat.core.Integration.IntegrationRegistry,"
            + " com.ecat.core.State.StateManager]");
        members.add("public <init>[com.ecat.core.EcatCore, com.ecat.core.Integration.IntegrationRegistry,"
            + " com.ecat.core.State.StateManager, java.lang.String, java.lang.String]");
        members.add("public addIntegration(java.lang.String, java.util.Map)"
            + ": com.ecat.core.Integration.IntegrationStatus");
        members.add("public disableIntegration(java.lang.String)"
            + ": com.ecat.core.Integration.IntegrationStatus");
        members.add("public enableIntegration(java.lang.String)"
            + ": com.ecat.core.Integration.IntegrationStatus");
        members.add("public findParentClassloader(java.util.List,"
            + " com.ecat.core.Integration.IntegrationRegistry,"
            + " com.ecat.core.Integration.IntegrationInfo): java.net.URLClassLoader");
        members.add("public getAllIntegrationStatus()"
            + ": java.util.List<com.ecat.core.Integration.IntegrationStatus>");
        members.add("public getEcatClassLoader(): java.lang.ClassLoader");
        members.add("public getIntegrationStatus(java.lang.String)"
            + ": com.ecat.core.Integration.IntegrationStatus");
        members.add("public getLoadJarUtils(): com.ecat.core.Utils.LoadJarUtils");
        members.add("public getSupervisorInfo(): com.ecat.core.Supervision.SupervisorInfo");
        members.add("public getSystemRestarter(): com.ecat.core.Integration.SystemRestarter");
        members.add("public hasPendingIntegrations(): boolean");
        members.add("public isIntegrationLocked(java.lang.String): boolean");
        members.add("public isIntegrationPresent(java.lang.String): boolean");
        members.add("public loadConfig(java.lang.String)"
            + ": java.util.Map<java.lang.String, java.lang.Object>");
        members.add("public loadIntegrations(): void");
        members.add("public loadIntegrationsConfig()"
            + ": java.util.Map<java.lang.String, java.util.Map<java.lang.String, java.lang.Object>>");
        members.add("public setSystemRestarter(com.ecat.core.Integration.SystemRestarter): void");
        members.add("public removeIntegration(java.lang.String)"
            + ": com.ecat.core.Integration.IntegrationStatus");
        members.add("public removeProperty(java.util.Map, java.lang.String): boolean");
        members.add("public restartSystem(int): void");
        members.add("public restartSystem(): void");
        members.add("public restartSystem(com.ecat.core.Supervisor.Protocol.ExitReason, int): void");
        members.add("public saveConfig(java.lang.String, java.util.Map): void");
        members.add("public saveIntegrationConfig(java.lang.String, java.util.Map): void");
        members.add("public setProperty(java.util.Map, java.lang.String, java.lang.Object): void");
        members.add("public switchToCore(java.lang.String): void");
        members.add("public unloadIntegration(java.lang.String): void");
        members.add("public updateIntegrationsConfig(java.util.Map): void");
        members.add("public upgradeIntegration(java.lang.String, java.lang.String)"
            + ": com.ecat.core.Integration.IntegrationStatus");
        return members;
    }

    // ---- 正式规则：对 main 类保持绿（基线） ----

    @Test
    public void integrationManagerPublicSurfaceIsFrozen() {
        ruleFor(IntegrationManager.class, frozenSurface()).check(MAIN_CLASSES);
    }

    // ---- R1：配置 IO 归存储 ----

    private static final String CONFIG_STORE = "com.ecat.core.Integration.IntegrationConfigStore";

    /**
     * R1 的检查体（按类名参数化）：配置读写（snakeyaml 解析、YamlAtomicFileWriter
     * 原子写、java.io 文件流）只归 IntegrationConfigStore，目标类不得依赖。正式规则与
     * archprobe 有牙探针共用同一语句——规则被改弱时探针的「必须红」断言在仓内常驻报警。
     * 先红证据：对迁移前字节码跑同一语句有 23 处违例（configYamlWriter 字段、
     * loadConfig/saveConfig 的 FileInputStream/FileOutputStream、四处 snakeyaml 调用簇），
     * 佐证检查体有真实判别力。
     */
    private static ArchRule noConfigIoRuleFor(String className) {
        return ArchRuleDefinition.noClasses()
            .that().haveFullyQualifiedName(className)
            .should().dependOnClassesThat().resideInAnyPackage("org.yaml.snakeyaml..")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.ecat.core.Utils.YamlAtomicFileWriter")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.io.FileInputStream")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.io.FileOutputStream")
            .allowEmptyShould(false);
    }

    @Test
    public void r1_configIoLivesInConfigStore() {
        // 覆盖自检（archunit README L99/L111 陷阱）：导入集必须真的含门面与新存储两类，
        // 「什么都没扫到」的假绿在此先红。JavaClasses 是 Set<JavaClass>，Collection.contains
        // 对类名字符串恒 false，须按名遍历比对。
        assertTrue("导入集须含 IntegrationManager，否则 R1 空转", containsClass(MAIN_CLASSES, INTEGRATION_MANAGER));
        assertTrue("导入集须含 IntegrationConfigStore，否则 R1 未覆盖新存储",
            containsClass(MAIN_CLASSES, CONFIG_STORE));
        noConfigIoRuleFor(INTEGRATION_MANAGER).check(MAIN_CLASSES);
    }

    // ---- R2：装载机制归装载器 ----

    private static final String INTEGRATION_LOADER = "com.ecat.core.Integration.IntegrationLoader";
    private static final String LOAD_JAR_UTILS = "com.ecat.core.Utils.LoadJarUtils";

    /**
     * LoadJarUtils 的代码单元调用谓词（含构造器）：门面唯一合法的 LoadJarUtils 引用是
     * getLoadJarUtils() 委托的<b>返回类型</b>——返回类型不构成「调用」，故不在本谓词内；
     * 任何实例方法/静态方法/构造调用一律违例（设计 §3.5 R2）。
     */
    private static DescribedPredicate<JavaCall<?>> callsIntoLoadJarUtils() {
        return new DescribedPredicate<JavaCall<?>>("调用 " + LOAD_JAR_UTILS + " 的方法/构造器") {
            @Override
            public boolean test(JavaCall<?> call) {
                return call.getTarget().getOwner().getName().equals(LOAD_JAR_UTILS);
            }
        };
    }

    /**
     * R2 的检查体（按类名参数化）：装载机制（看门狗 GuardedExecutor、jar 依赖
     * 扫描 JarDependencyLoader、启动池线程族 MdcExecutorService/NamedThreadFactory/Executors、
     * 类加载器实现 CustomClassLoader/EcatClassLoader）归 IntegrationLoader，目标类不得依赖；
     * 对 LoadJarUtils 只许返回类型引用、禁一切代码单元调用。正式规则与 archprobe 有牙探针
     * 共用同一语句。先红证据：对迁移前字节码跑同一语句即出现装载机制违例，佐证检查体有真实判别力。
     */
    private static ArchRule noLoadingMechanismRuleFor(String className) {
        return ArchRuleDefinition.noClasses()
            .that().haveFullyQualifiedName(className)
            .should().dependOnClassesThat().haveFullyQualifiedName("com.ecat.core.Task.GuardedExecutor")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.ecat.core.Utils.JarDependencyLoader")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.ecat.core.Utils.Mdc.MdcExecutorService")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.ecat.core.Task.NamedThreadFactory")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("java.util.concurrent.Executors")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.ecat.core.Utils.CustomClassLoader")
            .orShould().dependOnClassesThat().haveFullyQualifiedName("com.ecat.core.Utils.EcatClassLoader")
            .orShould().callCodeUnitWhere(callsIntoLoadJarUtils())
            .allowEmptyShould(false);
    }

    @Test
    public void r2_loadingMechanismLivesInLoader() {
        // 覆盖自检：导入集须同时含门面与装载器，否则规则空转（同 R1 注）。
        assertTrue("导入集须含 IntegrationManager，否则 R2 空转", containsClass(MAIN_CLASSES, INTEGRATION_MANAGER));
        assertTrue("导入集须含 IntegrationLoader，否则 R2 未覆盖装载器",
            containsClass(MAIN_CLASSES, INTEGRATION_LOADER));
        noLoadingMechanismRuleFor(INTEGRATION_MANAGER).check(MAIN_CLASSES);
    }

    // ---- R3：结果对象归工厂 ----

    private static final String INTEGRATION_STATUS = "com.ecat.core.Integration.IntegrationStatus";
    private static final String STATUS_BUILDER = "com.ecat.core.Integration.IntegrationStatus$Builder";

    // ---- 重构新单元 FQN（R3 扩面目标与 R4 矩阵共用，声明须先于 R3_TARGETS 的静态初始化） ----

    private static final String STATUS_QUERY = "com.ecat.core.Integration.IntegrationStatusQuery";
    private static final String STATUS_FACTORY = "com.ecat.core.Integration.IntegrationStatusFactory";
    private static final String LIFECYCLE_OUTCOME = "com.ecat.core.Integration.LifecycleOutcome";
    private static final String LIFECYCLE_PIPELINE = "com.ecat.core.Integration.IntegrationLifecyclePipeline";
    private static final String RESTART_COORDINATOR = "com.ecat.core.Integration.IntegrationRestartCoordinator";

    /**
     * R3 的调用谓词：门面不得调用 {@code IntegrationStatus.builder()} 与
     * {@code IntegrationStatus.Builder.build()}——操作结果到对外状态的字段映射（能力位、
     * 消息文案、锁定推导）只能经 IntegrationStatusFactory 一次成形，分支×状态的展开有唯一
     * 归属（设计 §3.5 R3）。返回类型引用 IntegrationStatus 本身不构成「调用」，不在谓词内。
     */
    private static DescribedPredicate<JavaCall<?>> callsIntegrationStatusBuilder() {
        return new DescribedPredicate<JavaCall<?>>("调用 IntegrationStatus.builder() 或 IntegrationStatus.Builder.build()") {
            @Override
            public boolean test(JavaCall<?> call) {
                String owner = call.getTarget().getOwner().getName();
                String name = call.getTarget().getName();
                return (owner.equals(INTEGRATION_STATUS) && name.equals("builder"))
                    || (owner.equals(STATUS_BUILDER) && name.equals("build"));
            }
        };
    }

    private static ArchRule noInlineResultFormingRuleFor(String className) {
        return ArchRuleDefinition.noClasses()
            .that().haveFullyQualifiedName(className)
            .should().callCodeUnitWhere(callsIntegrationStatusBuilder())
            .allowEmptyShould(false);
    }

    /**
     * R3 的目标类（扩面）：门面 + Pipeline——结果对象成形今后只归工厂，
     * 两处都不得 inline 调 builder/build（Pipeline 若重新散落内联 builder，R3 在此报警）。
     */
    private static final List<String> R3_TARGETS = Collections.unmodifiableList(Arrays.asList(
        INTEGRATION_MANAGER, LIFECYCLE_PIPELINE));

    /**
     * R3 的逐子句点名串：两个被禁调用各自的名字。旧断言只验单一子串
     * {@code "com.ecat.core.Integration.IntegrationStatus"}——{@code IntegrationStatus$Builder}
     * 本身包含它，删 builder 或删 build 任一子句探针照样绿；逐子句点名才让「删子句弱化」
     * 在仓内当场报警。
     */
    private static final String R3_BUILDER_CLAUSE = "IntegrationStatus.builder()";
    private static final String R3_BUILD_CLAUSE = "IntegrationStatus$Builder.build()";

    @Test
    public void r3_resultFormingLivesInFactory() {
        // 覆盖自检（同 R1/R2 注）：导入集须同时含两个目标类与合法归属工厂，否则规则空转。
        assertTrue("导入集须含 IntegrationManager，否则 R3 空转", containsClass(MAIN_CLASSES, INTEGRATION_MANAGER));
        assertTrue("导入集须含 IntegrationLifecyclePipeline，否则 R3 未覆盖扩面目标",
            containsClass(MAIN_CLASSES, LIFECYCLE_PIPELINE));
        assertTrue("导入集须含 IntegrationStatusFactory，否则 R3 未覆盖合法归属类",
            containsClass(MAIN_CLASSES, STATUS_FACTORY));
        for (String target : R3_TARGETS) {
            noInlineResultFormingRuleFor(target).check(MAIN_CLASSES);
        }
    }

    /**
     * R3 红证（常驻）：探针类故意 inline 成形结果，同一语句必须红且<b>逐子句</b>点名——
     * {@code IntegrationStatus.builder()} 与 {@code IntegrationStatus$Builder.build()}
     * 各自被点名；谓词删掉任一子句，缺的那个点名断言立即红。
     */
    @Test
    public void r3_hasTeeth_probeFormingStatusInlineViolates() {
        assertRuleHasTeeth(noInlineResultFormingRuleFor(RuleTeethProbe.class.getName()), PROBE_CLASSES,
            R3_BUILDER_CLAUSE, R3_BUILD_CLAUSE);
    }

    // ---- R4：依赖方向（设计 §3.5 分段表；新单元 FQN 常量见 R3 段上方） ----

    /** 已落地的重构新单元（七个：Store/Loader/StatusQuery/StatusFactory/Outcome/Pipeline/RestartCoordinator）。 */
    private static final List<String> R4_NEW_UNITS = Collections.unmodifiableList(Arrays.asList(
        CONFIG_STORE, INTEGRATION_LOADER, STATUS_QUERY, STATUS_FACTORY, LIFECYCLE_OUTCOME,
        LIFECYCLE_PIPELINE, RESTART_COORDINATOR));

    /**
     * R4 第一段：任何新单元不得反向依赖门面（设计 §2.2「任何新增类型不得依赖
     * IntegrationManager」）。新单元由门面装配、只被门面调用地单向服务，回头调门面
     * 会把装配序变成循环。常驻红证探针见 {@code r4_hasTeeth_…}。
     */
    private static ArchRule noNewUnitDependsOnFacadeRule() {
        return ArchRuleDefinition.noClasses()
            .that(new DescribedPredicate<JavaClass>("是重构新单元（Store/Loader/StatusQuery/StatusFactory/"
                + "LifecycleOutcome/Pipeline/RestartCoordinator）") {
                @Override
                public boolean test(JavaClass clazz) {
                    return R4_NEW_UNITS.contains(clazz.getName());
                }
            })
            .should().dependOnClassesThat().haveFullyQualifiedName(INTEGRATION_MANAGER)
            .allowEmptyShould(false);
    }

    @Test
    public void r4_newUnitsDoNotDependOnFacade() {
        // 覆盖自检：门面 + 全部七个新单元都须在导入集内，否则该段空转。
        assertTrue("导入集须含 IntegrationManager，否则 R4 空转", containsClass(MAIN_CLASSES, INTEGRATION_MANAGER));
        assertTrue("R4 新单元清单须含 IntegrationLifecyclePipeline",
            R4_NEW_UNITS.contains(LIFECYCLE_PIPELINE));
        assertTrue("R4 新单元清单须含 IntegrationRestartCoordinator",
            R4_NEW_UNITS.contains(RESTART_COORDINATOR));
        for (String unit : R4_NEW_UNITS) {
            assertTrue("导入集须含新单元 " + unit + "，否则 R4 未覆盖", containsClass(MAIN_CLASSES, unit));
        }
        noNewUnitDependsOnFacadeRule().check(MAIN_CLASSES);
    }

    /**
     * R4 第二段的允许边全集（设计 §2.2 与代码事实核定）——七个新单元之间的边
     * 只有这 10 条合法，其余 32 条有序对一律违例。逐条出处：
     * Pipeline → Store/Loader/StatusQuery/Factory（五个被持有的协作类中 Pipeline 的四个
     * 依赖）+ Pipeline → Outcome（值对象使用方，§2.2 图「仅 factory 与 pipeline 使用」）；
     * StatusQuery → Store/Loader；Loader → Store/Factory（含静态嵌套 FileStatStamp/stampOf）；
     * Factory → Outcome（of 的形参类型——§2.2「Factory 不依赖本包其他新单元」以图为准
     * 例外放行，禁边清单同样未列它）。RestartCoordinator 不持任何协作类、
     * 无一条出边（§2.2「不依赖本包其他新单元」）。穷举矩阵而非手写禁边样例：今后新增
     * 单元或新边时，漏改允许集即红，不再漏禁。
     */
    private static final Set<String> R4_ALLOWED_UNIT_EDGES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList(
        LIFECYCLE_PIPELINE + "→" + CONFIG_STORE,
        LIFECYCLE_PIPELINE + "→" + INTEGRATION_LOADER,
        LIFECYCLE_PIPELINE + "→" + STATUS_QUERY,
        LIFECYCLE_PIPELINE + "→" + STATUS_FACTORY,
        LIFECYCLE_PIPELINE + "→" + LIFECYCLE_OUTCOME,
        STATUS_QUERY + "→" + CONFIG_STORE,
        STATUS_QUERY + "→" + INTEGRATION_LOADER,
        INTEGRATION_LOADER + "→" + CONFIG_STORE,
        INTEGRATION_LOADER + "→" + STATUS_FACTORY,
        STATUS_FACTORY + "→" + LIFECYCLE_OUTCOME)));

    /**
     * R4 第二段：新单元之间的边只许 §2.2 允许清单——<b>全矩阵穷举</b>实现：
     * 枚举七个新单元的全部有序对（42 对），凡不在 {@link #R4_ALLOWED_UNIT_EDGES} 内的边
     * 逐条建禁边规则检查——「允许边之外的边一律违例」由结构保证，不再依赖手写清单齐全。
     * 门面 → 新单元的边同段执法：五个被持有的协作类 + RestartCoordinator（被门面持有）
     * + 工厂（{@code describeException} 静态转发）为合法，LifecycleOutcome 值对象不许被
     * 门面引用（曾漏禁的入边）。新单元 → 门面的反向边由第一段
     * （{@code r4_newUnitsDoNotDependOnFacade}）全量执法。
     */
    @Test
    public void r4_newUnitEdges_matchAllowedList() {
        // 覆盖自检：七个新单元全部在导入集内——漏一个类，与它相关的 6 条禁边全部空转。
        for (String unit : R4_NEW_UNITS) {
            assertTrue("导入集须含新单元 " + unit + "，否则 R4 矩阵未覆盖", containsClass(MAIN_CLASSES, unit));
        }
        for (String from : R4_NEW_UNITS) {
            for (String to : R4_NEW_UNITS) {
                if (from.equals(to) || R4_ALLOWED_UNIT_EDGES.contains(from + "→" + to)) {
                    continue;
                }
                ArchRuleDefinition.noClasses()
                    .that().haveFullyQualifiedName(from)
                    .should().dependOnClassesThat().haveFullyQualifiedName(to)
                    .allowEmptyShould(false)
                    .check(MAIN_CLASSES);
            }
        }
        // 门面 → LifecycleOutcome 禁边（其余五个门面 → 新单元边为 §2.2 允许边，不检查）。
        ArchRuleDefinition.noClasses()
            .that().haveFullyQualifiedName(INTEGRATION_MANAGER)
            .should().dependOnClassesThat().haveFullyQualifiedName(LIFECYCLE_OUTCOME)
            .allowEmptyShould(false)
            .check(MAIN_CLASSES);
    }

    /** R4 红证（常驻）：探针类反向调门面公开方法，同一条「新单元不得依赖门面」语句必须红且点名门面。 */
    @Test
    public void r4_hasTeeth_probeDependingOnFacadeViolates() {
        ArchRule probeRule = ArchRuleDefinition.noClasses()
            .that().haveFullyQualifiedName(com.ecat.core.Integration.archprobe.FacadeDirectionProbe.class.getName())
            .should().dependOnClassesThat().haveFullyQualifiedName(INTEGRATION_MANAGER)
            .allowEmptyShould(false);
        assertRuleHasTeeth(probeRule, PROBE_CLASSES, INTEGRATION_MANAGER);
    }

    // ---- R6：门面零业务状态 ----

    /**
     * R6 的检查体（设计 §3.5 R6）：IntegrationManager 的<b>实例字段</b>类型 ⊆ 白名单——
     * 五个被持有的协作类 + IntegrationRegistry。门面零业务状态由此得到
     * 字段级执法：任何业务状态（缓存、锁、线程池、可变集合、可变路径）以新字段出现在门面
     * 即红，白名单被改宽时探针的点名断言在仓内报警。static 常量（两个路径默认值）不在
     * 实例字段面内、不受本规则管辖。先红证据：对迁移前字节码跑同一检查体有 22 处违例
     * （两把锁、读缓存、jar 依赖缓存、启动池、初始依赖图、超时集合、两个 static 可变路径等），
     * 佐证检查体有真实判别力。
     */
    private static ArchCondition<JavaField> haveOnlyWhitelistedFieldTypes() {
        Set<String> allowed = new HashSet<>(Arrays.asList(
            CONFIG_STORE, INTEGRATION_LOADER, STATUS_QUERY, LIFECYCLE_PIPELINE, RESTART_COORDINATOR,
            "com.ecat.core.Integration.IntegrationRegistry"));
        return new ArchCondition<JavaField>("实例字段类型 ⊆ 协作类白名单（R6）") {
            @Override
            public void check(JavaField field, ConditionEvents events) {
                if (!allowed.contains(field.getRawType().getName())) {
                    events.add(SimpleConditionEvent.violated(field,
                        field.getFullName() + " : " + field.getRawType().getName()));
                }
            }
        };
    }

    private static ArchRule facadeFieldWhitelistRuleFor(String className) {
        return ArchRuleDefinition.fields()
            .that().areDeclaredInClassesThat().haveFullyQualifiedName(className)
            .and().areNotStatic()
            .should(haveOnlyWhitelistedFieldTypes())
            .allowEmptyShould(false);
    }

    @Test
    public void r6_facadeHoldsOnlyCollaboratorFields() {
        // 覆盖自检（同 R1 注）：导入集须真的含门面，否则规则空转。
        assertTrue("导入集须含 IntegrationManager，否则 R6 空转", containsClass(MAIN_CLASSES, INTEGRATION_MANAGER));
        facadeFieldWhitelistRuleFor(INTEGRATION_MANAGER).check(MAIN_CLASSES);
    }

    /**
     * R6 红证（常驻）：探针类故意持有白名单外类型（SystemRestarter——已随重启簇
     * 归 IntegrationRestartCoordinator 持有，出现在门面实例字段上即违例）的实例字段，
     * 同一检查体必须红且点名字段与类型——白名单日后被改宽（放回 SystemRestarter）时
     * 此断言在仓内报警。
     */
    @Test
    public void r6_hasTeeth_probeWithIllegalFieldTypeViolates() {
        assertRuleHasTeeth(facadeFieldWhitelistRuleFor(RuleTeethProbe.class.getName()), PROBE_CLASSES,
            "SystemRestarter");
    }

    // ---- R1/R2 常驻负向自检：对故意违规的探针类跑同一语句，必须红 ----

    /**
     * 对目标类跑给定规则并断言<b>违例明细行</b>（{@code getFailureReport().getDetails()}，
     * 不含规则描述头）逐条点名 expectedMentions 的<b>每一个</b>子句——「规则有牙」的
     * 常驻证明：探针类对规则的每个被禁依赖各有一个违例源（见 {@link RuleTeethProbe}），
     * 明细漏点名任何一个都说明对应子句被改弱（依赖子句被删、FQN 写错成不存在的类、
     * 谓词改宽恒 false——这些形态下违例减少或消失，但规则描述头自身就含被禁依赖的
     * 字面类名，只查整段消息会被描述头喂成假绿；只查明细行后必红），仓内测试当场报警。
     */
    private static void assertRuleHasTeeth(ArchRule rule, JavaClasses classes, String... expectedMentions) {
        List<String> details = rule.evaluate(classes).getFailureReport().getDetails();
        assertTrue("探针类故意违规，规则必须产生违例明细（否则规则无牙）：" + rule.getDescription(),
            !details.isEmpty());
        for (String expectedMention : expectedMentions) {
            assertTrue("违例明细须点名被禁依赖/成员 " + expectedMention + "；明细=" + details,
                mentions(details, expectedMention));
        }
    }

    /** 违例明细行里是否至少有一行点名了给定依赖/成员。 */
    private static boolean mentions(List<String> details, String expectedMention) {
        for (String detail : details) {
            if (detail.contains(expectedMention)) {
                return true;
            }
        }
        return false;
    }

    /** R1 的四个依赖子句各断言一次点名（snakeyaml / 原子写 / 文件输入流 / 文件输出流）。 */
    @Test
    public void r1_hasTeeth_probeDependingOnSnakeyamlViolates() {
        assertRuleHasTeeth(noConfigIoRuleFor(RuleTeethProbe.class.getName()), PROBE_CLASSES,
            "snakeyaml",
            "com.ecat.core.Utils.YamlAtomicFileWriter",
            "java.io.FileInputStream",
            "java.io.FileOutputStream");
    }

    /** R2 的八个子句各断言一次点名——六个依赖子句 + Executors + LoadJarUtils 调用谓词。 */
    @Test
    public void r2_hasTeeth_probeDependingOnLoadingMechanismsViolates() {
        assertRuleHasTeeth(noLoadingMechanismRuleFor(RuleTeethProbe.class.getName()), PROBE_CLASSES,
            "com.ecat.core.Task.GuardedExecutor",
            "com.ecat.core.Utils.JarDependencyLoader",
            "com.ecat.core.Utils.Mdc.MdcExecutorService",
            "com.ecat.core.Task.NamedThreadFactory",
            "java.util.concurrent.Executors",
            "com.ecat.core.Utils.CustomClassLoader",
            "com.ecat.core.Utils.EcatClassLoader",
            LOAD_JAR_UTILS);
    }

    private static boolean containsClass(JavaClasses classes, String className) {
        for (JavaClass javaClass : classes) {
            if (javaClass.getName().equals(className)) {
                return true;
            }
        }
        return false;
    }

    // ---- 探针：对同一检查体做 1 正 4 负双向断言（评审 Y6） ----

    /** 探针真实面（测试自持的期望）：一个 public 无参方法。 */
    private static final String PROBE_METHOD = "public probeExtraMethod(): void";

    private static Set<String> probeSurface() {
        return new TreeSet<>(Collections.singletonList(PROBE_METHOD));
    }

    /** 期望面 = 探针真实面 → 绿（检查体不是「永红」的空转断言）。 */
    @Test
    public void surfaceRuleAcceptsProbe_whenExpectationEqualsProbeFace() {
        ruleFor(IntegrationManagerSurfaceProbe.class, probeSurface()).check(PROBE_CLASSES);
    }

    /** 检查探针规则的断言必须红，返回违例消息供内容点名断言。 */
    private static String assertProbeViolated(Set<String> expectation) {
        try {
            ruleFor(IntegrationManagerSurfaceProbe.class, expectation).check(PROBE_CLASSES);
        } catch (AssertionError expected) {
            return expected.getMessage();
        }
        fail("期望面与探针真实面不同，规则必须红——绿说明 R5 检查体没有牙");
        return null; // 不可达
    }

    /** 负①：期望多一项（幽灵方法）→ 红且违例点名「缺失=…ghostMethod…」。 */
    @Test
    public void surfaceRuleReportsMissingMember_whenExpectationHasExtraEntry() {
        Set<String> expectation = probeSurface();
        expectation.add("public ghostMethod(): void");
        String message = assertProbeViolated(expectation);
        assertTrue("违例须点名缺失成员：" + message,
            message.contains("缺失") && message.contains("public ghostMethod(): void"));
    }

    /** 负②：期望少一项（空集）→ 红且违例点名「多出=[public probeExtraMethod(): void]」——
     *  证明检查体查「多出」（旧探针对此不可证：探针面与清单差 32 项，不查多出也红）。 */
    @Test
    public void surfaceRuleReportsExtraMember_whenExpectationMissesProbeMember() {
        String message = assertProbeViolated(new TreeSet<>());
        assertTrue("违例须点名多出成员：" + message,
            message.contains("多出=[public probeExtraMethod(): void]"));
    }

    /** 负③：返回类型改掉（void→int）→ 红且新旧签名同时点名（设计 §9 #7 要的违例）。 */
    @Test
    public void surfaceRuleReportsDrift_whenReturnTypeChanged() {
        String message = assertProbeViolated(
            new TreeSet<>(Collections.singletonList("public probeExtraMethod(): int")));
        assertTrue("违例须同时点名实际签名与期望签名：" + message,
            message.contains("public probeExtraMethod(): void")
                && message.contains("public probeExtraMethod(): int"));
    }

    /** 负④：可见性降级（public→protected）→ 红且两形态同时点名——证明签名串编码了
     *  可见性（H13 对探针面的模拟：不编码则两集合相等、检查体绿）。 */
    @Test
    public void surfaceRuleReportsDrift_whenVisibilityDowngraded() {
        String message = assertProbeViolated(
            new TreeSet<>(Collections.singletonList("protected probeExtraMethod(): void")));
        assertTrue("违例须点名可见性差异：" + message,
            message.contains("protected probeExtraMethod(): void")
                && message.contains("public probeExtraMethod(): void"));
    }

    /** 负⑤（原探针测试，保留）：期望 = IntegrationManager 的冻结清单 → 探针面不同必红，
     *  且违例点名多出的探针方法（正式清单与探针的组合自检）。 */
    @Test
    public void surfaceRuleHasTeeth_probeWithExtraPublicMethodViolates() {
        String message = assertProbeViolated(frozenSurface());
        assertTrue("违例须点名探针多出的公开成员：" + message,
            message.contains("多出=[public probeExtraMethod(): void]"));
    }
}
