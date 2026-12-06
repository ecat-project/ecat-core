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

import com.ecat.core.EcatCore;

/**
 * 受护形态查询（不可变视图）：当前进程是否处于 supervisor 接管形态、运行中 supervisor
 * 声明的 ABI、当前核版本。core-api 对外只经 {@code IntegrationManager.getSupervisorInfo()}
 * 取用本视图，不直接接触 sidecar 与协议类型（升级发起前的受护在场检测以此为准）。
 *
 * <p>数据来源：{@link CoreSidecar#current()}（纯 core 形态为 null = 非受护）；ABI 来自
 * sidecar 启动时读入的环境变量 {@code ECAT_SUPERVISOR_ABI}（supervisor 启动 core 时写入，
 * 未声明 = 0 = 未知）；版本经 {@link EcatCore#currentVersion()}——fat jar manifest 单源的
 * 包根委托点（ArchUnit 规则三只放行本包依赖 EcatCore 本体）。
 *
 * <p>ABI=0 不是「兼容」，是「不知道」：消费方必须据此 fail-closed（切换请求拒绝），
 * 不许把未知当兼容放行。
 */
public final class SupervisorInfo {

    private final boolean supervised;
    private final int supervisorAbi;
    private final String coreVersion;

    private SupervisorInfo(boolean supervised, int supervisorAbi, String coreVersion) {
        this.supervised = supervised;
        this.supervisorAbi = supervisorAbi;
        this.coreVersion = coreVersion;
    }

    /** 当前进程的受护形态快照（判定时刻现取，不做缓存——形态随进程生死只有一次跃迁）。 */
    public static SupervisorInfo current() {
        CoreSidecar sidecar = CoreSidecar.current();
        return new SupervisorInfo(sidecar != null,
                sidecar != null ? sidecar.supervisorAbi() : 0,
                EcatCore.currentVersion());
    }

    /** 是否处于 supervisor 接管形态（受护）。 */
    public boolean isSupervised() {
        return supervised;
    }

    /**
     * 运行中 supervisor 声明的 ABI；受护但 supervisor 未声明时为 0（= 未知），
     * 非受护形态恒为 0。
     */
    public int getSupervisorAbi() {
        return supervisorAbi;
    }

    /** 当前核版本（fat jar manifest Implementation-Version，{@link EcatCore#currentVersion()} 单源）。 */
    public String getCoreVersion() {
        return coreVersion;
    }

    @Override
    public String toString() {
        return "SupervisorInfo{supervised=" + supervised + ", supervisorAbi=" + supervisorAbi
                + ", coreVersion=" + coreVersion + "}";
    }
}
