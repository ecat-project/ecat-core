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

package com.ecat.core.Integration.archprobe;

/**
 * R1/R2 常驻负向自检探针：故意依赖两侧规则
 * <b>每一个</b>被禁依赖的替身类。只被 ArchUnit 导入分析字节码、任何方法体都不会执行；
 * 存在意义是「规则有牙」的常驻证明——正式规则语句日后被改弱（某个依赖子句被删、
 * FQN 写错成不存在的类、谓词改宽）时，IntegrationManagerFacadeArchTest 对本类跑同一
 * 语句的「违例明细必须逐子句点名」断言会在仓内报警，而不是只靠一次性先红证据。
 * 子句与违例源的对应关系见各方法注释；字节码面用构造调用 / 静态调用 / 实例方法调用 /
 * 字段类型这些 ArchUnit 判定的依赖形态，保证每个子句都有一个稳定的违例源。
 * public 只为跨包的 ArchTest 类名引用（同包先例 SurfaceProbe）；方法全部私有，无被依赖面。
 */
public class RuleTeethProbe {

    /** R1 违例源：四个子句各一处——snakeyaml 解析、原子写件、文件输入流、文件输出流。 */
    private Object r1Violations() throws java.io.IOException {
        org.yaml.snakeyaml.Yaml yaml = new org.yaml.snakeyaml.Yaml();
        java.io.FileInputStream in = new java.io.FileInputStream("probe-in");
        java.io.FileOutputStream out = new java.io.FileOutputStream("probe-out");
        com.ecat.core.Utils.YamlAtomicFileWriter writer = new com.ecat.core.Utils.YamlAtomicFileWriter();
        return yaml.equals(in) ? out : writer;
    }

    /**
     * R2 违例源：八个子句各一处——看门狗静态调用、jar 依赖扫描静态调用、启动池线程包装、
     * 具名线程工厂构造、Executors 池创建、两个类加载器实现构造、LoadJarUtils 实例方法调用。
     * 形参只收 {@code Object}、方法体内再强转：签名里不得出现 LoadJarUtils FQN，否则
     * 每条违例明细行的「调用方全名」都含它，LoadJarUtils 子句被删时点名断言被签名喂成假绿。
     */
    private Object r2Violations(Object utilsArg) throws Exception {
        com.ecat.core.Utils.LoadJarUtils utils = (com.ecat.core.Utils.LoadJarUtils) utilsArg;
        long watchdogBudget = com.ecat.core.Task.GuardedExecutor.defaultTimeoutMs();
        com.ecat.core.Integration.IntegrationInfo scanned =
                com.ecat.core.Utils.JarDependencyLoader.readPartialIntegrationInfoFromJar(
                        new java.io.File("probe.jar"));
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(1);
        com.ecat.core.Task.NamedThreadFactory namedFactory = new com.ecat.core.Task.NamedThreadFactory("probe");
        com.ecat.core.Utils.CustomClassLoader customLoader =
                new com.ecat.core.Utils.CustomClassLoader(new java.net.URL[0], utils.getEcatDependentClassLoader());
        com.ecat.core.Utils.EcatClassLoader ecatLoader =
                new com.ecat.core.Utils.EcatClassLoader(new java.net.URL[0], utils.getEcatCoreClassLoader());
        java.util.concurrent.ExecutorService wrapped =
                com.ecat.core.Utils.Mdc.MdcExecutorService.wrap(pool);
        return watchdogBudget == pool.hashCode()
                ? namedFactory : (scanned == null ? ecatLoader : wrapped);
    }

    /**
     * R3 违例源：门面禁用的 inline 结果成形调用——{@code IntegrationStatus.builder()} 链式
     * {@code Builder.build()}。方法体永不执行，字节码面有两个稳定违例源（静态 builder 调用 +
     * Builder.build 实例调用），规则被改弱（谓词删 builder 或删 build 子句）时
     * r3_hasTeeth 的逐点名断言在仓内报警。
     */
    private Object r3Violations() {
        com.ecat.core.Integration.IntegrationStatus formed =
                com.ecat.core.Integration.IntegrationStatus.builder().build();
        return formed;
    }

    /**
     * R6 违例源：门面白名单外的实例字段类型。SystemRestarter 已随重启簇归
     * IntegrationRestartCoordinator 持有，出现在门面实例字段上即违例——白名单被改宽
     * （放回 SystemRestarter）时 r6_hasTeeth 的点名断言在仓内报警。字段类型是 ArchUnit
     * 判定的稳定依赖形态，永不执行的读取方法只为防「未使用字段」告警。
     */
    private com.ecat.core.Integration.SystemRestarter r6IllegalFieldType;

    private Object r6FieldReader() {
        return r6IllegalFieldType;
    }
}
