package com.ecat.core.Supervisor;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAnyPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideOutsideOfPackage;
import static com.tngtech.archunit.core.domain.JavaClass.Predicates.simpleName;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;

import org.junit.Test;

/**
 * supervisor 分层立法（设计 §12.2 四条，随实现演进持续保持绿）：
 * 依赖方向是一个 V——core 进程（Supervision）与 supervisor 进程（Supervisor）只通过 Protocol 类型耦合，
 * supervisor 进程代码零 core / 日志 / JSON / Spring 依赖（单 jar 双角色，隔离靠规则不靠编译边界）。
 *
 * <p>每条规则配一个探针负向自检：探针类住在测试源码的 archprobe 包里、故意违规，
 * 只被本测试的 {@link #PROBE_CLASSES} 导入——正式规则经 {@code DO_NOT_INCLUDE_TESTS} 只导入 main 类，
 * 不被探针污染；探针测试断言同一条规则对探针真的会红——规则没有牙等于没立法。
 */
public class SupervisorArchTest {

    /** 正式规则的面：只导入 main 类，探针（test-classes）不在其中。 */
    private static final JavaClasses MAIN_CLASSES = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages("com.ecat.core");

    /** 探针类只活在测试源码（三处 archprobe 包）；单独导入证明规则有牙。 */
    private static final JavaClasses PROBE_CLASSES = new ClassFileImporter().importPackages(
            "com.ecat.core.Supervisor.archprobe",
            "com.ecat.core.Supervisor.Protocol.archprobe",
            "com.ecat.core.Supervision.archprobe");

    /** com.ecat.core 里除 Supervisor 自身子树外的其他包——supervisor 进程代码一律不得依赖。 */
    private static final DescribedPredicate<JavaClass> OTHER_CORE_PACKAGES =
            resideInAnyPackage("com.ecat.core..").and(resideOutsideOfPackage("com.ecat.core.Supervisor.."));

    /** Supervisor 里的实现类（Protocol 除外；指针类 SupervisorPointer 是记账契约的共享方，白名单）——
     * 引导层只许按名反射实现类，唯一例外是读写指针（§4.5 记账的另一半契约在指针类身上，
     * 其自身零依赖 java.* 以外任何东西，不会把实现拽进引导层依赖面）。 */
    private static final DescribedPredicate<JavaClass> SUPERVISOR_IMPL_CLASSES =
            resideInAnyPackage("com.ecat.core.Supervisor..")
                    .and(resideOutsideOfPackage("com.ecat.core.Supervisor.Protocol.."))
                    .and(notPointerClass());

    /** 白名单谓词（DescribedPredicate 子类而非 Predicate::negate：规则面要保住描述文本）。 */
    private static DescribedPredicate<JavaClass> notPointerClass() {
        return new DescribedPredicate<JavaClass>("除 SupervisorPointer（指针契约共享方）之外") {
            @Override
            public boolean test(JavaClass input) {
                return !"SupervisorPointer".equals(input.getSimpleName());
            }
        };
    }

    /** com.ecat.core 包根的顶层类（简单名+包 = FQN；目标类可能尚不存在，只能按名定位）。 */
    private static DescribedPredicate<JavaClass> coreTopLevelClass(String simpleName) {
        return resideInAnyPackage("com.ecat.core").and(simpleName(simpleName));
    }

    // ---- 规则构建器：正式测试与探针测试共用同一条规则对象，保证「有牙」证明的正是正式规则 ----

    /** 规则一：Supervisor 非 Protocol 部分不依赖 core 其他包，不依赖日志 / JSON / Spring。 */
    private static ArchRule supervisorNonProtocolRule() {
        return ArchRuleDefinition.noClasses()
                .that().resideInAPackage("com.ecat.core.Supervisor..")
                .and().resideOutsideOfPackage("com.ecat.core.Supervisor.Protocol..")
                .should().dependOnClassesThat(OTHER_CORE_PACKAGES)
                .orShould().dependOnClassesThat().resideInAnyPackage(
                        "org.slf4j..", "ch.qos.logback..", "com.alibaba..", "org.springframework..");
    }

    /** 规则二：Protocol 只依赖 java.* 与自身（Lombok 编译期注解不计——字节码里不存在）。 */
    private static ArchRule protocolOnlyJavaRule() {
        return ArchRuleDefinition.classes()
                .that().resideInAPackage("com.ecat.core.Supervisor.Protocol..")
                .should().onlyDependOnClassesThat().resideInAnyPackage(
                        "java..", "com.ecat.core.Supervisor.Protocol..");
    }

    /** 规则三：Supervision 只依赖 java.*、自身、Protocol 与 EcatCore 本体。 */
    private static ArchRule supervisionRule() {
        DescribedPredicate<JavaClass> allowed =
                resideInAnyPackage("java..", "com.ecat.core.Supervision..", "com.ecat.core.Supervisor.Protocol..")
                        .or(coreTopLevelClass("EcatCore"));
        return ArchRuleDefinition.classes()
                .that().resideInAPackage("com.ecat.core.Supervision..")
                .should().onlyDependOnClassesThat(allowed);
    }

    /** 规则四的 should 面：被点名的引导入口类不得触碰 EcatCore。正式面与探针面共用。 */
    private static ArchRule entryPointsMustNotTouchEcatCore(DescribedPredicate<JavaClass> subjects) {
        return ArchRuleDefinition.noClasses()
                .that(subjects)
                .should().dependOnClassesThat(coreTopLevelClass("EcatCore"));
    }

    /** 规则五的 should 面：被点名的引导类不得直接引用 Supervisor 实现类（只许按名反射）。 */
    private static ArchRule bootstrapMustNotTouchImplClasses(DescribedPredicate<JavaClass> subjects) {
        return ArchRuleDefinition.noClasses()
                .that(subjects)
                .should().dependOnClassesThat(SUPERVISOR_IMPL_CLASSES);
    }

    // ---- 正式规则：对 main 类保持绿 ----

    @Test
    public void supervisorNonProtocolDependsOnlyOnOwnSubtreeAndJava() {
        supervisorNonProtocolRule().check(MAIN_CLASSES);
    }

    @Test
    public void protocolDependsOnlyOnJavaAndItself() {
        protocolOnlyJavaRule().check(MAIN_CLASSES);
    }

    @Test
    public void supervisionDependsOnlyOnProtocolAndEcatCore() {
        // core 进程侧只回调 EcatCore 本体与协议类型；java.* 与自身包是 JVM 现实，一并放行。
        // 不开 allowEmptyShould：Supervision 包已有 CoreSidecar，should 面为空说明类没了，必须当场红
        supervisionRule().check(MAIN_CLASSES);
    }

    @Test
    public void launcherAndBootstrapDoNotTouchEcatCore() {
        // EcatLauncher / SupervisorBootstrap 是 jar 双角色的分流与引导层：碰 EcatCore 就会把
        // core 静态初始化（logback）拽进 supervisor JVM，薄壳前提即破
        entryPointsMustNotTouchEcatCore(
                coreTopLevelClass("EcatLauncher").or(coreTopLevelClass("SupervisorBootstrap")))
                .check(MAIN_CLASSES);
    }

    @Test
    public void bootstrapReferencesSupervisorOnlyByName() {
        // 引导层按名字反射加载实现类：直接引用会把实现类编进引导层的依赖面，实现换代即断。
        // 唯一白名单 = SupervisorPointer（指针键集是引导↔实现的冻结共享契约，§4.5），
        // 探针引用 SupervisorPolicy 仍必须红，证明放宽没有放开实现类的口子
        bootstrapMustNotTouchImplClasses(coreTopLevelClass("SupervisorBootstrap"))
                .check(MAIN_CLASSES);
    }

    // ---- 探针负向自检：同一条规则对故意违规的探针必须变红(规则有牙) ----

    @Test
    public void probeTurnsSupervisorNonProtocolRuleRed() {
        try {
            supervisorNonProtocolRule().check(PROBE_CLASSES);
            fail("NonProtocolProbe 故意依赖 EcatCore 必须让规则变红");
        } catch (AssertionError expected) {
            assertProbeCaught(expected, "NonProtocolProbe");
        }
    }

    @Test
    public void probeTurnsProtocolOnlyJavaRuleRed() {
        try {
            protocolOnlyJavaRule().check(PROBE_CLASSES);
            fail("ProtocolProbe 故意引用 Supervisor 实现类必须让规则变红");
        } catch (AssertionError expected) {
            assertProbeCaught(expected, "ProtocolProbe");
        }
    }

    @Test
    public void probeTurnsSupervisionRuleRed() {
        try {
            supervisionRule().check(PROBE_CLASSES);
            fail("SupervisionProbe 故意引用 Supervisor 实现类必须让规则变红");
        } catch (AssertionError expected) {
            assertProbeCaught(expected, "SupervisionProbe");
        }
    }

    @Test
    public void probeTurnsEntryPointRuleRed() {
        // 探针以 archprobe 包替位「尚未落地的引导入口类」：先证明 should 面（入口→EcatCore）有牙；
        // 正式类落地后正式面按真类名把关，本探针继续作为牙齿常态自证
        try {
            entryPointsMustNotTouchEcatCore(resideInAnyPackage("com.ecat.core.Supervisor.archprobe.."))
                    .check(PROBE_CLASSES);
            fail("EcatLauncherProbe 故意持有 EcatCore 必须让规则变红");
        } catch (AssertionError expected) {
            assertProbeCaught(expected, "EcatLauncherProbe");
        }
    }

    @Test
    public void probeTurnsBootstrapByNameRuleRed() {
        try {
            bootstrapMustNotTouchImplClasses(resideInAnyPackage("com.ecat.core.Supervisor.archprobe.."))
                    .check(PROBE_CLASSES);
            fail("SupervisorBootstrapProbe 故意引用 SupervisorPolicy 必须让规则变红");
        } catch (AssertionError expected) {
            assertProbeCaught(expected, "SupervisorBootstrapProbe");
        }
    }

    /** 探针红的必须是探针自己：防止规则因无关类失败而「假红」。 */
    private static void assertProbeCaught(AssertionError failure, String probeSimpleName) {
        assertTrue("规则失败信息应点名探针 " + probeSimpleName + "，实际：" + failure.getMessage(),
                failure.getMessage().contains(probeSimpleName));
    }
}
