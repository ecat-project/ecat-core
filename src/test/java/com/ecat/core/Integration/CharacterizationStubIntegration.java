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

import java.util.function.Consumer;

/**
 * IntegrationManager 重构前特征测试的替身入口类（顶层测试类）。
 *
 * <p><b>必须是顶层类，不可改为静态嵌套类</b>：夹具 jar 的入口类扫描器跳过含 {@code $}
 * 的 jar 条目（先例 BootFailureIsolationTest 的 GateStubIntegration 同款约束），嵌套类
 * 编译产物 {@code Outer$…class} 会被无视、装载失败落入「热加载失败」文本，R7/E6 两条
 * 特征结果会被误改写成失败路径。本类 .class 同时承担两个角色：嵌入夹具 jar 供
 * {@code buildIntegrationInfo} 扫描验证继承关系（全程不被真实实例化），以及运行时经
 * 测试适配器直接 new 出真实参与生命周期回调的实例。
 *
 * <p>回调钩子只在实例字段上：嵌入 jar 的 .class 扫描验证不构造实例，钩子行为完全由
 * 创建它的测试用例决定，无静态可变状态、无跨用例串台面。onStart 经看门狗
 * GuardedExecutor 线程执行——钩子只做文件读与观测记录（测试侧 volatile/同步集合），
 * 不做任何等待。
 */
public class CharacterizationStubIntegration extends IntegrationBase {

    /** onStart 回调钩子（参数=阶段名 "onStart"）；null=无观测。 */
    private final Consumer<String> onStartHook;

    /** onPause 回调钩子（参数=阶段名 "onPause"）；null=无观测。 */
    private final Consumer<String> onPauseHook;

    /** 非 null 时 onStart 抛出该异常（R6 热加载失败 / E5 启用失败路径）。 */
    private final RuntimeException onStartFailure;

    /** onRelease 回调钩子（参数=阶段名 "onRelease"）；null=无观测（评审 Z3：remove 的回调）。 */
    private final Consumer<String> onReleaseHook;

    /** 无行为替身：正常回调、无观测（boot 场景与 R7/E6 常规成功路径用）。 */
    public CharacterizationStubIntegration() {
        this(null, null, null);
    }

    public CharacterizationStubIntegration(Consumer<String> onStartHook,
                                           Consumer<String> onPauseHook,
                                           RuntimeException onStartFailure) {
        this(onStartHook, onPauseHook, onStartFailure, null);
    }

    public CharacterizationStubIntegration(Consumer<String> onStartHook,
                                           Consumer<String> onPauseHook,
                                           RuntimeException onStartFailure,
                                           Consumer<String> onReleaseHook) {
        this.onStartHook = onStartHook;
        this.onPauseHook = onPauseHook;
        this.onStartFailure = onStartFailure;
        this.onReleaseHook = onReleaseHook;
    }

    @Override
    public void onInit() {
        // 夹具桩：不参与任何真实生命周期（IntegrationLifecycle 抽象方法必须实现）
    }

    @Override
    public void onStart() {
        if (onStartFailure != null) {
            throw onStartFailure;
        }
        if (onStartHook != null) {
            onStartHook.accept("onStart");
        }
    }

    @Override
    public void onPause() {
        if (onPauseHook != null) {
            onPauseHook.accept("onPause");
        }
    }

    /**
     * onRelease 是 IntegrationBase 的 final 模板入口，子类覆写点是其钩子 onReleaseImpl()；
     * 生产 remove 对实例调 onRelease() → 模板转到这里（评审 Z3 的观测点）。
     */
    @Override
    protected void onReleaseImpl() {
        if (onReleaseHook != null) {
            onReleaseHook.accept("onRelease");
        }
    }
}
