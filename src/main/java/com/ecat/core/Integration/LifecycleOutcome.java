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

import java.util.List;

import lombok.Builder;
import lombok.Value;

/**
 * 生命周期操作结果值对象：生命周期管线各返回点的分支×状态展开先落成
 * 本对象，再经 {@link IntegrationStatusFactory#of} 生成对外 {@link IntegrationStatus}。
 * 不可变；未设字段为 null，工厂只在非 null 时调 builder 对应 setter——从而沿用
 * {@link IntegrationStatus.Builder} 的默认值（dependents/dependencies 空列表、
 * lastUpdate=构建时刻、enabled=false），与现行 26 处逐字段构建一致。
 *
 * <p>仅 factory 与 pipeline 使用，不得被门面或其他包内单元依赖（设计 §2.2）。
 */
@Value
@Builder
final class LifecycleOutcome {

    /** 结果状态；null=未设（保持 builder 默认 null）。 */
    IntegrationState state;

    /** 结果消息；null=未设。 */
    String message;

    /** 能力位形态；null=未设（保持 builder 默认全 false）。三个「复制当前能力位再清一位」
     *  的返回点不进本枚举（形状各异，见工厂三个命名方法）。 */
    Capability capability;

    /** 此集成的依赖列表；null=未设（保持 builder 默认空列表）。 */
    List<String> dependencies;

    /** 依赖此集成的集成列表；null=未设（保持 builder 默认空列表）。 */
    List<String> dependents;

    /** 当前版本号；null=未设。 */
    String version;

    /** 待升级版本号（仅 PENDING_UPGRADE 语义）；null=未设。 */
    String pendingVersion;

    /**
     * 能力位形态枚举：26 处 builder 归纳出的全部固定形态（NONE/RETRYABLE/RUNNING/
     * REMOVE_ONLY/UPGRADE_ONLY），每一格都是现行返回点实测的位组合，不是设计愿望——
     * 改任何一格都会被特征测试的逐位断言抓住。
     */
    enum Capability {

        /** 全 false：锁定拒绝、add 已存在/缺字段/jar 缺、upgrade 不存在、全部 PENDING 受理。 */
        NONE(false, false, false, false),

        /** 可重试（停过、能再来）：add 未启用、add 热加载失败、enable 失败。 */
        RETRYABLE(true, false, true, true),

        /** 运行中：add 热加载成功。 */
        RUNNING(false, true, true, true),

        /** 仅可卸载：enable 缺依赖/依赖未启用。 */
        REMOVE_ONLY(false, false, true, false),

        /** 仅可升级：disable/remove 的依赖者拒绝、remove 有配置条目。 */
        UPGRADE_ONLY(false, false, false, true);

        private final boolean canEnable;
        private final boolean canDisable;
        private final boolean canRemove;
        private final boolean canUpgrade;

        Capability(boolean canEnable, boolean canDisable, boolean canRemove, boolean canUpgrade) {
            this.canEnable = canEnable;
            this.canDisable = canDisable;
            this.canRemove = canRemove;
            this.canUpgrade = canUpgrade;
        }

        boolean canEnable() {
            return canEnable;
        }

        boolean canDisable() {
            return canDisable;
        }

        boolean canRemove() {
            return canRemove;
        }

        boolean canUpgrade() {
            return canUpgrade;
        }
    }
}
