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
 * R5 覆盖自检探针（只在测试源码存在，正式规则经 DO_NOT_INCLUDE_TESTS 不会导入它）：
 * 一个 public 面与 IntegrationManager 冻结清单不同的类——探针测试对它跑同一条
 * 「公开面 == 冻结清单」断言，必须红，证明断言逻辑有牙（规则什么都没扫到=假绿的解药）。
 */
public class IntegrationManagerSurfaceProbe {

    /** 私有构造：探针的公开面恰为下面一个方法——隐式 public 构造器会把「多出=public <init>[]」
     *  混进违例面，干扰负向断言的点名。 */
    private IntegrationManagerSurfaceProbe() {
    }

    /** 故意多出的公开成员：冻结清单不含它，探针断言必红。 */
    public void probeExtraMethod() {
        // 探针桩：仅用于 R5 负向自检
    }
}
