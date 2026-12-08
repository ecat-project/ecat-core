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
 * R4 依赖方向常驻负向自检探针（设计 §3.5 R4：方向规则本身配红证探针）：扮演一个
 * 「反向依赖门面」的新单元——状态查询/工厂等新单元一律不得依赖 IntegrationManager
 * （新类型靠门面装配、不得回头调用门面），本类故意调门面公开查询方法，构成该子句的
 * 稳定违例源。只被 ArchUnit 导入分析字节码、方法体不会执行；R4 语句日后被改弱
 * （ IntegrationManager 依赖子句被删、类名写错）时，IntegrationManagerFacadeArchTest
 * 对本类跑同一语句的「违例消息必须点名门面」断言会在仓内报警。public 只为跨包的
 * ArchTest 类名引用（同包先例 RuleTeethProbe）；方法私有，无被依赖面。
 */
public class FacadeDirectionProbe {

    /** R4 违例源：新单元直调门面公开查询方法（正是「新单元回头依赖门面」的被禁方向）。 */
    private boolean r4Violation() {
        com.ecat.core.Integration.IntegrationManager manager =
                new com.ecat.core.Integration.IntegrationManager(null, null, null);
        return manager.isIntegrationPresent("probe:g:a");
    }
}
