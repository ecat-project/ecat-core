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

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 集成状态查询：yml 登记 + jar 元数据 + 初始依赖快照三源的合成与
 * 能力位规则计算，是「无状态、每次现算」的只读单元——生命周期操作在一个动作里多次取状态
 * （enable 三次），每次都必须读到当下值而非操作中途的过期值，因此本类不缓存任何查询结果。
 *
 * <p>不变量：「初始依赖者」只经 {@link IntegrationLoader#initialDependentsOf} 单一访问器读取
 * （状态面能力位、需不需要重启、能不能停用/卸载三处判定同源，均以启动时快照为据），
 * 禁止改读运行时 {@code findDependents}——ClassLoader 层级只有重启才调整。
 *
 * <p>失败语义：不抛（除 ConfigStore 上透的四类：YAMLException / ClassCastException /
 * ConfigFormatException / 首启建文件 RuntimeException）；未登记坐标返回
 * STOPPED/「集成不存在」/全 false 能力位；{@code all()} 保持逐坐标调 {@link #statusOf}
 * 的 N+1 形态（现状即如此，重构不改）。
 */
final class IntegrationStatusQuery {

    private final IntegrationConfigStore configStore;
    private final IntegrationLoader loader;

    IntegrationStatusQuery(IntegrationConfigStore configStore, IntegrationLoader loader) {
        this.configStore = configStore;
        this.loader = loader;
    }

    /**
     * 集成安装存在性显式查询:yml 登记面(含禁用/停载),_deleted=true 视为不存在。
     * 安装链判重的唯一真相源——禁止以 {@link #statusOf} 结果 getMessage() 的文案串
     * 做存在性推断(哨兵串判据已废除,文案是展示语义不是查询契约)。
     *
     * @param coordinate 集成坐标 (groupId:artifactId)
     * @return true=yml 有该坐标的有效登记(未标记删除)
     */
    boolean isPresent(String coordinate) {
        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        Object entry = integrations.get(coordinate);
        if (!(entry instanceof Map)) {
            return false;
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> item = (Map<String, Object>) entry;
        Boolean deleted = (Boolean) item.get("_deleted");
        return deleted == null || !deleted;
    }

    /**
     * 获取集成状态
     *
     * @param coordinate 集成坐标 (groupId:artifactId)
     * @return 集成状态信息
     *         存在性判定用 {@link #isPresent};message 文案(含「集成不存在」)是展示语义,禁止当判据
     */
    @SuppressWarnings("unchecked")
    IntegrationStatus statusOf(String coordinate) {
        IntegrationStatus.Builder builder = IntegrationStatus.builder()
            .coordinate(coordinate);

        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());
        Map<String, Object> integrationConfig = (Map<String, Object>) integrations.get(coordinate);

        if (integrationConfig == null) {
            return builder
                .state(IntegrationState.STOPPED)
                .message("集成不存在")
                .isLocked(false)
                .canEnable(false)
                .canDisable(false)
                .canRemove(false)
                .canUpgrade(false)
                .build();
        }

        // 读取配置
        Boolean enabled = (Boolean) integrationConfig.get("enabled");
        String stateStr = (String) integrationConfig.get("state");
        String version = (String) integrationConfig.get("version");
        String pendingVersion = (String) integrationConfig.get("pendingVersion");
        String updateStr = (String) integrationConfig.get("update");
        String failureReason = (String) integrationConfig.get("failureReason");

        // 解析状态
        IntegrationState state;
        if (stateStr != null) {
            try {
                state = IntegrationState.valueOf(stateStr);
            } catch (IllegalArgumentException e) {
                state = enabled != null && enabled ? IntegrationState.RUNNING : IntegrationState.STOPPED;
            }
        } else {
            state = enabled != null && enabled ? IntegrationState.RUNNING : IntegrationState.STOPPED;
        }

        // 显示层纠正:enabled==false 时集成未加载,不可能 RUNNING。yml 残留 state:RUNNING(手动改 enabled
        // 不重启等脏数据)时纠正为 STOPPED,避免前端误导;同时使读 state 的 canDisable/canEnable 自动变正确。
        // 仅纠正 RUNNING 这一个不可能态;PENDING_REMOVED 等 enabled==false 的合法态保留。
        if (enabled != null && !enabled && state == IntegrationState.RUNNING) {
            state = IntegrationState.STOPPED;
        }

        // 解析更新时间
        Date lastUpdate = null;
        if (updateStr != null) {
            try {
                // SimpleDateFormat 不是线程安全的，每次创建新实例
                java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss");
                lastUpdate = sdf.parse(updateStr);
            } catch (Exception e) {
                lastUpdate = new Date();
            }
        }

        // 查找依赖和依赖者
        // 注意：依赖者列表使用初始依赖关系快照，而不是运行时依赖关系
        // 这确保 ClassLoader 层级的一致性 - 只有重启后才能调整层级
        List<String> dependencies = loader.findDependencies(coordinate, integrationConfig);
        List<String> initialDependents = loader.initialDependentsOf(coordinate);

        // 判断操作权限
        boolean isLocked = state.isPending();
        boolean hasInitialDependents = !initialDependents.isEmpty();
        boolean canDisable = !isLocked && state.isRunning() && !hasInitialDependents;
        boolean canRemove = !isLocked && !hasInitialDependents;
        boolean canEnable = !isLocked && state.isStopped();
        boolean canUpgrade = !isLocked;
        String message = state.getDescription();
        if (state == IntegrationState.STOPPED && failureReason != null) {
            message = failureReason;
        }

        return builder
            .state(state)
            .message(message)
            .dependencies(dependencies)
            .dependents(initialDependents)
            .version(version)
            .pendingVersion(pendingVersion)
            .lastUpdate(lastUpdate)
            .canDisable(canDisable)
            .canRemove(canRemove)
            .canEnable(canEnable)
            .canUpgrade(canUpgrade)
            .isLocked(isLocked)
            .enabled(enabled != null && enabled)
            .build();
    }

    /**
     * 获取所有集成状态
     *
     * @return 所有集成状态列表
     */
    List<IntegrationStatus> all() {
        List<IntegrationStatus> statusList = new ArrayList<>();

        Map<String, Map<String, Object>> config = configStore.loadIntegrationsConfig();
        Map<String, Object> integrations = config.getOrDefault("integrations", new HashMap<>());

        for (String coordinate : integrations.keySet()) {
            statusList.add(statusOf(coordinate));
        }

        return statusList;
    }

    /**
     * 检查集成是否处于 PENDING_* 状态（锁定）
     *
     * @param coordinate 集成坐标
     * @return 如果处于锁定状态返回 true
     */
    boolean isLocked(String coordinate) {
        IntegrationStatus status = statusOf(coordinate);
        return status.isLocked();
    }

    /**
     * 检查是否有待重启的集成
     *
     * @return 如果有待重启的集成返回 true
     */
    boolean hasPendingIntegrations() {
        List<IntegrationStatus> allStatus = all();
        for (IntegrationStatus status : allStatus) {
            if (status.isLocked()) {
                return true;
            }
        }
        return false;
    }
}
