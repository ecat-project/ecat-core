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

package com.ecat.core.Supervision;

/**
 * 测试专用桥：为跨包测试提供 sidecar 测试缝的受控入口，生产禁用。
 *
 * <p>缝本体保持包级可见（生产面零扩），但 sidecar 的注册/停机用例分布在
 * com.ecat.core 与 com.ecat.core.Integration（重启宣告、启动失败宣告链路），
 * 经本类收口调用。用法=测试 @After 经 {@link #stop(CoreSidecar)} 停掉
 * {@link CoreSidecar#start} 起的实例并撤销登记。先例=Version.CoreVersionsTestAccess
 * （测试树内桥接类，本类与其同布局——生产源码集不放测试设施）。
 */
public final class CoreSidecarTestAccess {

    private CoreSidecarTestAccess() {
    }

    /** 中断 sidecar 守护线程并撤销 current 登记（仅测试收尾用）。 */
    public static void stop(CoreSidecar sidecar) {
        sidecar.stop();
    }
}
