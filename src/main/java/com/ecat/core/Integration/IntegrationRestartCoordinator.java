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

import com.ecat.core.EcatCore;
import com.ecat.core.Supervision.CoreSidecar;
import com.ecat.core.Supervision.SupervisorInfo;
import com.ecat.core.Supervisor.Protocol.ExitReason;
import com.ecat.core.Upgrade.TargetJarManifest;
import com.ecat.core.Upgrade.UpgradeOrchestrator;
import com.ecat.core.Utils.Log;
import com.ecat.core.Utils.LogFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;

/**
 * 集成重启与 core 换核协调器：进程级动作（排定重启、受护形态查询、core 自升级切换）
 * 的唯一归属，由 IntegrationManager 构造器装配，门面对外只做薄委托。
 *
 * <p>与集成生命周期零共享状态：重启只经 {@link SystemRestarter} 排定退出，不触发任何
 * yml / 事件改动；换核的 fail-closed 校验、准入门与发起段失败作废自成一段（失败语义见
 * {@link #switchToCore}）。重启器生产装配固定在构造器内 new，测试经 {@link #setRestarter}
 * 注入替身。
 *
 * @author coffee
 */
final class IntegrationRestartCoordinator {

    private final EcatCore core;

    private final Log log;

    /** 可替换的重启器：生产装配固定构造器内 new，仅测试经 {@link #setRestarter} 替换。 */
    private SystemRestarter systemRestarter;

    IntegrationRestartCoordinator(EcatCore core) {
        this.core = core;
        this.log = LogFactory.getLogger(getClass());
        this.systemRestarter = new SystemRestarter();
    }

    /** 重启器只读透出（IntegrationManager.getSystemRestarter 的委托落点）。 */
    SystemRestarter getRestarter() {
        return systemRestarter;
    }

    /**
     * 重启器替身注入缝（测试专用）。
     *
     * <p>真实 SystemRestarter 调度的是延迟倒计时后按退出原因配对码退出
     * （System.exit(reason.code())，21=页内重启等）——在 surefire fork 内
     * 被触发会直接杀死 fork（执行队列截断、漏跑类不报错，2026-10-04 core-api 全量首跑
     * 事故根因）。测试经本缝注入记录型替身（重写 scheduleRestart 只记参数、不派生
     * 线程），把重启链与 fork 隔离；生产装配固定走构造器内 new SystemRestarter()，
     * 不得调用本方法。</p>
     *
     * @param systemRestarter 替身重启器
     */
    void setRestarter(SystemRestarter systemRestarter) {
        this.systemRestarter = systemRestarter;
    }

    /**
     * 排定系统重启并带退出原因：重启器先经守护管道宣告原因再按配对码退出，
     * 受护形态下 supervisor 按原因处置（21=立即重起、22=升级切换）。
     *
     * @param reason       退出原因（与码配对，契约见 {@link ExitReason}）
     * @param delaySeconds 延迟秒数
     */
    void restart(ExitReason reason, int delaySeconds) {
        log.info("准备重启系统（{}），延迟 {} 秒", reason.name(), delaySeconds);
        systemRestarter.scheduleRestart(reason, delaySeconds);
    }

    /**
     * 受护形态查询（纯转发）：supervisor 接管形态、运行中 supervisor 声明的 ABI、当前核版本。
     * core-api 升级发起前的受护在场检测以此为准，不直接接触 Supervision 内部件。
     */
    SupervisorInfo supervisorInfo() {
        return SupervisorInfo.current();
    }

    /**
     * 执行 core 自升级切换（平台计划的执行入口，README §4⑧）：对已入队平台计划
     * （目标坐标 = core 自身）做 fail-closed 校验后，把暂存新核托付给 supervisor
     * （SWITCH 协议行）并以 {@code SWITCH_CORE} 宣告重启——supervisor 校验后翻指针
     * 换核，新核启动后在升级判定窗自判 COMPLETE，回退则经 CONTEXT 告知旧核作废计划。
     *
     * <p>fail-closed 五判据（任一不满足抛 {@link IllegalStateException}，消息写明原因）：
     * 非受护形态、暂存核 jar 缺失或 0 字节、sha256 与文件实算不符、目标 jar manifest
     * 的 {@code Implementation-Version} ≠ 计划目标版本（三方校验中 core 侧这一方）、
     * 运行中 supervisor ABI 未知（0）。目标 jar 未声明 {@code Ecat-Supervisor-Abi}
     * 同样拒绝（兼容性无从判定）。
     *
     * <p>发起段任何失败（五判据、准入门、执行前置写、SWITCH 写出、重启排定）都把该
     * 平台计划当场作废（状态 CANCELLED，原因「平台切换发起失败，计划作废：<原因>」入
     * 台账与 state.yml，已终态/回滚中不重复写），异常按原文重抛——队列不留 PENDING/LOADING
     * 孤儿条目拦死后续计划。进程死于发起段中途的崩溃类悬挂由人工作废入口兜底。
     * SWITCH 已写出且重启已排定的成功发起之后不再作废。
     *
     * @param planId 平台计划 id（升级队列中已入队）
     * @throws IllegalArgumentException 计划不存在
     * @throws IllegalStateException 各校验不过或 SWITCH 写出失败
     */
    void switchToCore(String planId) {
        UpgradeOrchestrator orchestrator = core.getUpgradeOrchestrator();
        try {
            switchToCoreInternal(orchestrator, planId);
        } catch (RuntimeException e) {
            orchestrator.voidFailedSwitchInitiation(planId,
                    "平台切换发起失败，计划作废：" + e.getMessage());
            throw e;
        }
    }

    /** 发起段本体（见 {@link #switchToCore}）：先写 state(LOADING)再 SWITCH 再排定重启。 */
    private void switchToCoreInternal(UpgradeOrchestrator orchestrator, String planId) {
        UpgradeOrchestrator.PlatformSwitchPlan payload = orchestrator.preparePlatformSwitch(planId);
        if (CoreSidecar.current() == null) {
            throw new IllegalStateException("非受护形态（无 supervisor 接管），无法执行 core 自升级切换: " + planId);
        }
        Path jarPath = payload.getJarPath();
        if (!Files.isRegularFile(jarPath) || fileSizeOrZero(jarPath) == 0) {
            throw new IllegalStateException("暂存核 jar 缺失或 0 字节: " + jarPath);
        }
        String declaredSha256 = payload.getSha256();
        if (!declaredSha256.matches("[0-9a-f]{64}")) {
            throw new IllegalStateException("计划声明 sha256 非法（须 64 位小写十六进制）: " + declaredSha256);
        }
        String actualSha256 = sha256Hex(jarPath);
        if (!declaredSha256.equalsIgnoreCase(actualSha256)) {
            throw new IllegalStateException("暂存核 jar sha256 与计划声明不符: 文件实算 " + actualSha256
                    + " 声明 " + declaredSha256 + " - " + jarPath);
        }
        String manifestVersion = TargetJarManifest.implementationVersion(jarPath);
        if (!payload.getTargetVersion().equals(manifestVersion)) {
            throw new IllegalStateException("目标 jar manifest Implementation-Version(" + manifestVersion
                    + ")与计划目标版本(" + payload.getTargetVersion() + ")不符,拒绝切换(三方校验): " + jarPath);
        }
        SupervisorInfo supervisor = supervisorInfo();
        if (supervisor.getSupervisorAbi() == 0) {
            throw new IllegalStateException("运行中 supervisor 未声明 ABI(ECAT_SUPERVISOR_ABI 缺失=未知),"
                    + "切换兼容性无从判定,拒绝: " + planId);
        }
        Integer supervisorAbiRequired = null;
        try {
            supervisorAbiRequired = TargetJarManifest.requiredSupervisorAbi(jarPath);
        } catch (IllegalStateException e) {
            throw new IllegalStateException("目标 jar manifest ABI 声明校验拒绝,拒绝切换: "
                    + e.getMessage(), e);
        }
        // B1 同款准入门:入队后直切也必须过混批/禁降级/落盘完整/ABI 声明——不过则
        // 计划已由准入门作废,绝不带病进切换
        List<String> gateFailures = orchestrator.admitPlatformSwitchOrVoid(planId);
        if (!gateFailures.isEmpty()) {
            throw new IllegalStateException("平台切换准入门拒绝(计划已作废): "
                    + String.join("; ", gateFailures) + ": " + planId);
        }
        // 先写 state(LOADING=判定窗交给新核)再执行(SWITCH+重启):切换失败回退的旧核
        // 与成功的新核都按 LOADING 语义在判定窗收敛。发起段在编排器内置「切换在途」标记:
        // 在途则人工回退被拒(换核已托付,supervisor 自动回退兜底)。不可回退点=SWITCH 写出
        // 且重启排定两步都成功:此前任何异常(SWITCH 写失败/排定失败)由外层清标记并当场
        // 作废——supervisor 只在 core 以宣告 SWITCH_CORE(22) 退出时才消费 SWITCH,而 22
        // 只由那次被排定的重启的停机 hook 宣告,排定失败就不会有 22,该 SWITCH 不会被消费,
        // 作废不会造成「计划作废而系统换核」;此为失败分支,无撤回 SWITCH 的接口,也不为此
        // 新增能力。两步都成功之后任何失败(含新核起不来)走 supervisor 自动回退/启动判定
        orchestrator.markSwitchInFlight(planId);
        orchestrator.beginPlatformSwitch(planId);
        CoreSidecar.current().requestSwitch(jarPath.toString(), declaredSha256,
                payload.getTargetVersion(), planId, supervisorAbiRequired);
        restart(ExitReason.SWITCH_CORE, SystemRestarter.getDefaultDelaySeconds());
    }

    /** 文件字节数(不可读按 0 计——0 字节本身就是拒绝判据,读取异常不另设通道)。 */
    private static long fileSizeOrZero(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            return 0;
        }
    }

    /** sha256 十六进制(小写),与编排器 B1 落盘复验同算法。 */
    private static String sha256Hex(Path file) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            StringBuilder hex = new StringBuilder();
            for (byte b : digest.digest(Files.readAllBytes(file))) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception e) {
            throw new IllegalStateException("sha256 计算失败: " + file + " - " + e.getMessage(), e);
        }
    }
}
